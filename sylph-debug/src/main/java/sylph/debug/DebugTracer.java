package sylph.debug;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import sylph.core.DebugHooks;
import sylph.core.Snes;

/**
 * Instrumentation tracer implementing CDL (Code/Data Logger), memory attribution,
 * watchpoints, logpoints, DMA transfer logging, and game-agnostic hardware event detection.
 */
public final class DebugTracer implements DebugHooks {
  public static final byte CDL_EXEC_OPCODE = 0x01;
  public static final byte CDL_EXEC_OPERAND = 0x02;
  public static final byte CDL_READ_DATA = 0x04;
  public static final byte CDL_M_8BIT = 0x08;
  public static final byte CDL_X_8BIT = 0x10;
  public static final byte CDL_DMA_SOURCE = 0x20;
  public static final byte CDL_APU_SOURCE = 0x40;

  public static final class FunctionProfile {
    public final int entryPc24;
    public int callCount;
    public int callsThisFrame;
    public int firstSeenFrame;
    public int lastSeenFrame;
    public final Set<Integer> callers = new LinkedHashSet<>();
    public final Set<Integer> callees = new LinkedHashSet<>();
    public final Set<Integer> wramReads = new LinkedHashSet<>();
    public final Set<Integer> wramWrites = new LinkedHashSet<>();

    public FunctionProfile(int entryPc24, int frame) {
      this.entryPc24 = entryPc24;
      this.firstSeenFrame = frame;
      this.lastSeenFrame = frame;
    }
  }

  public record Watchpoint(String id, String access, int startAddr, int endAddr) {}

  public record WatchHit(
      String id, String access, int addr, int oldVal, int newVal, int pcBank, int pcAddr, int frame) {}

  public record Logpoint(String id, int addr, int maxSamples) {}

  public record LogSample(int frame, int addr, int oldVal, int newVal, int pcBank, int pcAddr) {}

  public record DmaEvent(
      int frame,
      int channel,
      boolean hdma,
      boolean fromB,
      int aBank,
      int aAddr,
      int bAddr,
      int byteCount,
      int vramAddr,
      int cgramAddr,
      int oamAddr) {
    public String sourceFormatted() {
      if (aBank == 0x7e || aBank == 0x7f) {
        return String.format("wram:%05X", ((aBank & 1) << 16) | aAddr);
      }
      if ((aBank < 0x40 || (aBank >= 0x80 && aBank < 0xc0)) && aAddr < 0x2000) {
        return String.format("wram:%04X", aAddr);
      }
      return String.format("rom:%02X:%04X", aBank, aAddr);
    }

    public String destFormatted() {
      return switch (bAddr) {
        case 0x18, 0x19 -> String.format("vram:%04X", (vramAddr * 2) & 0xffff);
        case 0x22 -> String.format("cgram:%03X", (cgramAddr * 2) & 0x1ff);
        case 0x04 -> String.format("oam:%03X", (oamAddr * 2) & 0x1ff);
        default -> String.format("bbus:21%02X", bAddr);
      };
    }
  }

  public record HardwareEvent(String type, int frame, Map<String, Object> details) {}

  public static final class IndexedTableProfile {
    public final int baseWramIdx;
    public int accessCount;
    public boolean saw16BitData;
    public final Set<Integer> indexValues = new LinkedHashSet<>();
    public final Set<Integer> accessorPcs = new LinkedHashSet<>();

    public IndexedTableProfile(int baseWramIdx) {
      this.baseWramIdx = baseWramIdx;
    }
  }

  public record AssetTransfer(
      String kind,
      String source,
      int romFileOffset,
      int upstreamRomStart,
      int upstreamRomEnd,
      String dest,
      int destWordOrIdx,
      int byteCount,
      String callerPc,
      int bgMode,
      int objSize,
      int objTileBaseWord1,
      int objTileBaseWord2,
      int firstSeenFrame,
      int lastSeenFrame,
      int transferCount) {}

  private final Snes snes;
  public byte[] cdl = new byte[0];
  // Last-writer and last-reader attribution for every byte of 128KB WRAM: (bank << 16) | pc, or -1
  public final int[] wramLastWriterPc = new int[0x20000];
  public final int[] wramWriteCount = new int[0x20000];
  public final int[] wramLastReaderPc = new int[0x20000];
  public final int[] wramReadCount = new int[0x20000];
  // Multi-PC cross-references per WRAM offset (capped at 16 unique PCs per address)
  private final Map<Integer, Set<Integer>> wramReadersMap = new LinkedHashMap<>();
  private final Map<Integer, Set<Integer>> wramWritersMap = new LinkedHashMap<>();
  // Per-ROM-byte causal provenance: who read this ROM byte and which WRAM address it flowed into
  public int[] romLastReaderPc = new int[0];
  public int[] romDestWramIdx = new int[0];
  // Upstream ROM offset that populated each WRAM byte (for CPU-decompressed ROM -> WRAM -> VRAM assets)
  public final int[] wramSourceRomOffset = new int[0x20000];
  private int lastReadRomOffset = -1;
  private int lastReadRomFrame = -1;
  private int opcodesSinceLastRomRead = 999;
  // Streaming ROM provenance for direct CPU -> VRAM ($2118/$2119), CGRAM ($2122), and APU ($2140..$2143) loops
  private int streamRomOffset = -1;
  private int opcodesSinceStreamRomRead = 9999;
  private int lastExplicitVmaddWord = 0;
  private int lastExplicitCgadd = 0;
  private int cpuVramStartWord = -1;
  private int cpuVramByteCount = 0;
  private int cpuVramMinRom = Integer.MAX_VALUE;
  private int cpuVramMaxRom = -1;
  private int cpuVramLastRom = -1;
  private int cpuVramDistinctRomReads = 0;
  private int cpuVramCallerPc24 = -1;
  private int cpuCgramStartIdx = -1;
  private int cpuCgramByteCount = 0;
  private int cpuCgramMinRom = Integer.MAX_VALUE;
  private int cpuCgramMaxRom = -1;
  private int cpuCgramLastRom = -1;
  private int cpuCgramDistinctRomReads = 0;
  private int cpuCgramCallerPc24 = -1;
  private int cpuApuByteCount = 0;
  private int cpuApuMinRom = Integer.MAX_VALUE;
  private int cpuApuMaxRom = -1;
  private int cpuApuLastRom = -1;
  private int cpuApuDistinctRomReads = 0;
  private int cpuApuCallerPc24 = -1;
  // Dynamic Function Catalog & Call Graph
  private final Map<Integer, FunctionProfile> functionCatalog = new LinkedHashMap<>();
  private final int[] activeFuncStack = new int[32];
  private int activeFuncDepth = 0;
  // Automated Indexed Array / Struct Table Detector
  private final Map<Integer, IndexedTableProfile> indexedTables = new LinkedHashMap<>();
  private boolean pendingIndexedAccess;
  private int pendingIndexValue;
  private boolean pendingIndex16BitData;

  // Causal WRAM-to-WRAM provenance (tracks which non-scratch WRAM address supplied the value written here)
  public final int[] wramSourceWramIdx = new int[0x20000];
  public int lastOamShadowWramAddr = -1;
  private int lastReadWramIdx = -1;
  private int lastRawReadWramIdx = -1;
  private int lastReadFrame = -1;
  private int opcodesSinceLastWramRead = 999;
  private int currentOpcode = -1;
  private final int[] lastReadWramIdxByVal = new int[256];
  private final int[] lastReadFrameByVal = new int[256];

  // Persistent cumulative DMA / Asset catalog across the session
  private final Map<String, AssetTransfer> assetCatalog = new LinkedHashMap<>();

  private final Map<String, Watchpoint> watchpoints = new LinkedHashMap<>();
  private final Map<String, Logpoint> logpoints = new LinkedHashMap<>();
  private final Map<String, List<LogSample>> logSamples = new LinkedHashMap<>();
  private int nextWatchId = 1;
  private int nextLogId = 1;

  // Per-step / recent buffers
  public final List<DmaEvent> stepDmaEvents = new ArrayList<>();
  public final List<HardwareEvent> stepEvents = new ArrayList<>();
  public final Set<String> stepNewCodePaths = new LinkedHashSet<>();
  public WatchHit activeWatchHit;
  private int dmaBytesThisFrame;
  private boolean joypadPolledThisFrame;

  public DebugTracer(Snes snes) {
    this.snes = snes;
    Arrays.fill(wramLastWriterPc, -1);
    Arrays.fill(wramLastReaderPc, -1);
    Arrays.fill(wramSourceWramIdx, -1);
    Arrays.fill(wramSourceRomOffset, -1);
    reallocateCdl();
  }

  public void reallocateCdl() {
    // CDL / provenance arrays cover only the PHYSICAL dump: power-of-two mirror ("shadow") banks
    // fold onto the bytes they duplicate (Cart.toRomOffset), so they never dilute coverage.
    int phys = snes.cart.physicalRomSize > 0 ? snes.cart.physicalRomSize : snes.cart.romSize;
    int size = Math.max(phys, 0x8000);
    this.cdl = new byte[size];
    this.romLastReaderPc = new int[size];
    this.romDestWramIdx = new int[size];
    Arrays.fill(romLastReaderPc, -1);
    Arrays.fill(romDestWramIdx, -1);
    Arrays.fill(wramLastWriterPc, -1);
    Arrays.fill(wramWriteCount, 0);
    Arrays.fill(wramLastReaderPc, -1);
    Arrays.fill(wramReadCount, 0);
    Arrays.fill(wramSourceWramIdx, -1);
    Arrays.fill(wramSourceRomOffset, -1);
    Arrays.fill(lastReadWramIdxByVal, -1);
    Arrays.fill(lastReadFrameByVal, -1);
    wramReadersMap.clear();
    wramWritersMap.clear();
    functionCatalog.clear();
    indexedTables.clear();
    activeFuncDepth = 0;
    pendingIndexedAccess = false;
    lastOamShadowWramAddr = -1;
    lastReadWramIdx = -1;
    lastReadRomOffset = -1;
    streamRomOffset = -1;
    opcodesSinceStreamRomRead = 9999;
    resetCpuVramBurst();
    resetCpuCgramBurst();
    resetCpuApuBurst();
    assetCatalog.clear();
  }

  private void resetCpuVramBurst() {
    cpuVramStartWord = -1;
    cpuVramByteCount = 0;
    cpuVramMinRom = Integer.MAX_VALUE;
    cpuVramMaxRom = -1;
    cpuVramLastRom = -1;
    cpuVramDistinctRomReads = 0;
    cpuVramCallerPc24 = -1;
  }

  private void resetCpuCgramBurst() {
    cpuCgramStartIdx = -1;
    cpuCgramByteCount = 0;
    cpuCgramMinRom = Integer.MAX_VALUE;
    cpuCgramMaxRom = -1;
    cpuCgramLastRom = -1;
    cpuCgramDistinctRomReads = 0;
    cpuCgramCallerPc24 = -1;
  }

  private void resetCpuApuBurst() {
    cpuApuByteCount = 0;
    cpuApuMinRom = Integer.MAX_VALUE;
    cpuApuMaxRom = -1;
    cpuApuLastRom = -1;
    cpuApuDistinctRomReads = 0;
    cpuApuCallerPc24 = -1;
  }

  private void flushCpuApuBurst() {
    if (cpuApuByteCount >= 32
        && cpuApuDistinctRomReads >= 12
        && cpuApuMaxRom >= cpuApuMinRom
        && (cpuApuMaxRom - cpuApuMinRom) < 0x10000) {
      int spanLen = cpuApuMaxRom - cpuApuMinRom + 1;
      boolean compressed = spanLen < (cpuApuByteCount * 3) / 4;
      // Backfill interior IPL block headers (size/ARAM destination words) inside contiguous APU upload stream
      if (spanLen <= 0x8000) {
        for (int m = cpuApuMinRom; m <= cpuApuMaxRom && m < cdl.length; m++) {
          if ((cdl[m] & (CDL_EXEC_OPCODE | CDL_EXEC_OPERAND)) == 0) {
            cdl[m] |= CDL_APU_SOURCE;
          }
        }
      }
      int srcCpu24 = snes.cart.romOffsetToCpuAddress(cpuApuMinRom);
      String srcStr = compressed
          ? String.format("cpu_stream:%02X:%04X", (srcCpu24 >>> 16) & 0xFF, srcCpu24 & 0xFFFF)
          : String.format("rom:%02X:%04X", (srcCpu24 >>> 16) & 0xFF, srcCpu24 & 0xFFFF);
      String dstStr = "apu:2140";
      String caller = String.format("rom:%02X:%04X", (cpuApuCallerPc24 >>> 16) & 0xff, cpuApuCallerPc24 & 0xffff);
      String key = srcStr + "->" + dstStr + ":" + spanLen;
      AssetTransfer prev = assetCatalog.get(key);
      int firstFrame = prev != null ? prev.firstSeenFrame() : snes.frames;
      int count = prev != null ? prev.transferCount() + 1 : 1;
      assetCatalog.put(
          key,
          new AssetTransfer(
              "spc_audio",
              srcStr,
              compressed ? -1 : cpuApuMinRom,
              compressed ? cpuApuMinRom : -1,
              compressed ? cpuApuMaxRom : -1,
              dstStr,
              0x2140,
              compressed ? cpuApuByteCount : spanLen,
              caller,
              snes.ppu.mode,
              snes.ppu.objSize,
              snes.ppu.objTileAdr1,
              snes.ppu.objTileAdr2,
              firstFrame,
              snes.frames,
              count));
    }
    resetCpuApuBurst();
  }

  private String classifyVramDestKind(int destWordOrIdx) {
    int obj1 = snes.ppu.objTileAdr1;
    int obj2 = snes.ppu.objTileAdr2;
    if (destWordOrIdx == obj1
        || destWordOrIdx == obj2
        || (obj1 > 0 && destWordOrIdx >= obj1 && destWordOrIdx < obj1 + 0x2000)) {
      return "obj_tiles";
    }
    if (destWordOrIdx == snes.ppu.bgLayer[0].tilemapAdr
        || destWordOrIdx == snes.ppu.bgLayer[1].tilemapAdr
        || destWordOrIdx == snes.ppu.bgLayer[2].tilemapAdr) {
      return "bg_tilemap";
    }
    if (destWordOrIdx == snes.ppu.bgLayer[0].tileAdr
        || destWordOrIdx == snes.ppu.bgLayer[1].tileAdr
        || destWordOrIdx == snes.ppu.bgLayer[2].tileAdr) {
      return "bg_tiles";
    }
    return "vram_data";
  }

  private void flushCpuVramBurst() {
    if (cpuVramByteCount >= 32
        && cpuVramDistinctRomReads >= 8
        && cpuVramMaxRom >= cpuVramMinRom
        && (cpuVramMaxRom - cpuVramMinRom) < 0x10000) {
      int spanLen = cpuVramMaxRom - cpuVramMinRom + 1;
      boolean compressed = spanLen < (cpuVramByteCount * 19) / 20 || spanLen > cpuVramByteCount + 16;
      int startWord = cpuVramStartWord & 0x7fff;
      String kind = classifyVramDestKind(startWord);
      int srcCpu24 = snes.cart.romOffsetToCpuAddress(cpuVramMinRom);
      String srcStr = compressed
          ? String.format("cpu_stream:%02X:%04X", (srcCpu24 >>> 16) & 0xFF, srcCpu24 & 0xFFFF)
          : String.format("rom:%02X:%04X", (srcCpu24 >>> 16) & 0xFF, srcCpu24 & 0xFFFF);
      String dstStr = String.format("vram:%04X", (startWord * 2) & 0xffff);
      String caller = String.format("rom:%02X:%04X", (cpuVramCallerPc24 >>> 16) & 0xff, cpuVramCallerPc24 & 0xffff);
      String key = srcStr + "->" + dstStr + ":" + cpuVramByteCount;
      AssetTransfer prev = assetCatalog.get(key);
      int firstFrame = prev != null ? prev.firstSeenFrame() : snes.frames;
      int count = prev != null ? prev.transferCount() + 1 : 1;
      assetCatalog.put(
          key,
          new AssetTransfer(
              kind,
              srcStr,
              compressed ? -1 : cpuVramMinRom,
              compressed ? cpuVramMinRom : -1,
              compressed ? cpuVramMaxRom : -1,
              dstStr,
              startWord,
              cpuVramByteCount,
              caller,
              snes.ppu.mode,
              snes.ppu.objSize,
              snes.ppu.objTileAdr1,
              snes.ppu.objTileAdr2,
              firstFrame,
              snes.frames,
              count));
    }
    resetCpuVramBurst();
  }

  private void flushCpuCgramBurst() {
    if (cpuCgramByteCount >= 16
        && cpuCgramDistinctRomReads >= 6
        && cpuCgramMaxRom >= cpuCgramMinRom
        && (cpuCgramMaxRom - cpuCgramMinRom) <= 1024) {
      int spanLen = cpuCgramMaxRom - cpuCgramMinRom + 1;
      boolean compressed = spanLen < cpuCgramByteCount - 2;
      int startIdx = cpuCgramStartIdx & 0xff;
      String kind = (startIdx >= 0x80) ? "obj_palette" : "bg_palette";
      int srcCpu24 = snes.cart.romOffsetToCpuAddress(cpuCgramMinRom);
      String srcStr = String.format("rom:%02X:%04X", (srcCpu24 >>> 16) & 0xFF, srcCpu24 & 0xFFFF);
      String dstStr = String.format("cgram:%03X", (startIdx * 2) & 0x1ff);
      String caller = String.format("rom:%02X:%04X", (cpuCgramCallerPc24 >>> 16) & 0xff, cpuCgramCallerPc24 & 0xffff);
      String key = srcStr + "->" + dstStr + ":" + cpuCgramByteCount;
      AssetTransfer prev = assetCatalog.get(key);
      int firstFrame = prev != null ? prev.firstSeenFrame() : snes.frames;
      int count = prev != null ? prev.transferCount() + 1 : 1;
      assetCatalog.put(
          key,
          new AssetTransfer(
              kind,
              srcStr,
              compressed ? -1 : cpuCgramMinRom,
              compressed ? cpuCgramMinRom : -1,
              compressed ? cpuCgramMaxRom : -1,
              dstStr,
              startIdx,
              cpuCgramByteCount,
              caller,
              snes.ppu.mode,
              snes.ppu.objSize,
              snes.ppu.objTileAdr1,
              snes.ppu.objTileAdr2,
              firstFrame,
              snes.frames,
              count));
    }
    resetCpuCgramBurst();
  }

  public void mergePersistedCdl(byte[] savedCdl) {
    if (savedCdl == null) return;
    // Older cdl.bin files were sized to the power-of-two bus image; OR-fold any bytes recorded in
    // mirror banks back onto their physical offsets.
    for (int i = 0; i < savedCdl.length; i++) {
      byte b = savedCdl[i];
      if (b == 0) continue;
      int t = i < this.cdl.length ? i : snes.cart.foldToPhysicalOffset(i);
      if (t >= 0 && t < this.cdl.length) {
        this.cdl[t] |= b;
      }
    }
  }

  /** True while any watchpoint or logpoint is armed (these require the memory hooks attached). */
  public boolean hasActiveWatchOrLogpoints() {
    return !watchpoints.isEmpty() || !logpoints.isEmpty();
  }

  private int foldPersistedOffset(int off) {
    if (off < 0 || off < this.cdl.length) return off;
    return snes.cart.foldToPhysicalOffset(off);
  }

  private String canonicalRomSource(String source, int foldedOffset) {
    if (source == null || foldedOffset < 0) return source;
    String prefix = source.startsWith("cpu_stream:") ? "cpu_stream:" : (source.startsWith("rom:") ? "rom:" : null);
    if (prefix == null) return source;
    int cpu24 = snes.cart.romOffsetToCpuAddress(foldedOffset);
    return String.format("%s%02X:%04X", prefix, (cpu24 >>> 16) & 0xFF, cpu24 & 0xFFFF);
  }

  public void mergePersistedAssets(Iterable<AssetTransfer> savedAssets) {
    if (savedAssets == null) return;
    for (AssetTransfer at : savedAssets) {
      if (at == null) continue;
      AssetTransfer eff = at;
      int fo = foldPersistedOffset(at.romFileOffset());
      int fs = foldPersistedOffset(at.upstreamRomStart());
      int fe = foldPersistedOffset(at.upstreamRomEnd());
      if (fo != at.romFileOffset() || fs != at.upstreamRomStart() || fe != at.upstreamRomEnd()) {
        int anchor = fo >= 0 ? fo : fs;
        eff = new AssetTransfer(at.kind(), canonicalRomSource(at.source(), anchor), fo, fs, fe, at.dest(),
            at.destWordOrIdx(), at.byteCount(), at.callerPc(), at.bgMode(), at.objSize(),
            at.objTileBaseWord1(), at.objTileBaseWord2(), at.firstSeenFrame(), at.lastSeenFrame(),
            at.transferCount());
      }
      String key = eff.source() + "->" + eff.dest() + ":" + eff.byteCount();
      if (!assetCatalog.containsKey(key)) {
        assetCatalog.put(key, eff);
      }
    }
  }

  public void beginStep() {
    stepDmaEvents.clear();
    stepEvents.clear();
    stepNewCodePaths.clear();
    activeWatchHit = null;
  }

  public void beginFrame() {
    dmaBytesThisFrame = 0;
    joypadPolledThisFrame = false;
    for (FunctionProfile fp : functionCatalog.values()) {
      fp.callsThisFrame = 0;
    }
  }

  public void endFrame() {
    flushCpuVramBurst();
    flushCpuCgramBurst();
    if (opcodesSinceStreamRomRead > 4096) {
      flushCpuApuBurst();
    }
    if (dmaBytesThisFrame >= 4096) {
      Map<String, Object> details = new LinkedHashMap<>();
      details.put("bytes", dmaBytesThisFrame);
      stepEvents.add(new HardwareEvent("dma_burst", snes.frames, details));
    }
    if (joypadPolledThisFrame) {
      Map<String, Object> details = new LinkedHashMap<>();
      details.put("frame", snes.frames);
      stepEvents.add(new HardwareEvent("awaiting_input", snes.frames, details));
    }
  }

  public String addWatchpoint(String access, int startAddr, int endAddr) {
    String id = "wp_" + (nextWatchId++);
    watchpoints.put(id, new Watchpoint(id, access, startAddr & 0xffffff, endAddr & 0xffffff));
    return id;
  }

  public boolean removeWatchpoint(String id) {
    return watchpoints.remove(id) != null;
  }

  public Map<String, Watchpoint> getWatchpoints() {
    return watchpoints;
  }

  public String addLogpoint(int addr, int maxSamples) {
    String id = "lp_" + (nextLogId++);
    logpoints.put(id, new Logpoint(id, addr & 0xffffff, maxSamples));
    logSamples.put(id, new ArrayList<>());
    return id;
  }

  public List<LogSample> getLogSamples(String id) {
    return logSamples.getOrDefault(id, List.of());
  }

  public void clearWatches() {
    watchpoints.clear();
    activeWatchHit = null;
  }

  public void clearLogpoints() {
    logpoints.clear();
    logSamples.clear();
  }

  public boolean isWatchHitPending() {
    return activeWatchHit != null;
  }

  public List<DmaEvent> getRecentDmas() {
    return stepDmaEvents;
  }

  public Map<String, AssetTransfer> getAssetCatalog() {
    if (cpuApuByteCount > 0) {
      flushCpuApuBurst();
    }
    return assetCatalog;
  }

  public int getOamSourceWram(int oamIndex, int byteOffsetInEntry) {
    if (lastOamShadowWramAddr < 0 || oamIndex < 0 || oamIndex >= 128) {
      return -1;
    }
    int shadowIdx = (lastOamShadowWramAddr + (oamIndex * 4) + (byteOffsetInEntry & 3)) & 0x1ffff;
    return wramSourceWramIdx[shadowIdx];
  }

  public int getUpstreamWramSource(int wramIdx) {
    if (wramIdx < 0 || wramIdx >= wramSourceWramIdx.length) return -1;
    return wramSourceWramIdx[wramIdx];
  }

  private boolean isScratchOrStack(int wramIdx) {
    if (wramIdx < 0x0010) {
      return true; // Direct page compiler virtual registers ($00..$0F)
    }
    if (wramIdx >= 0x0100 && wramIdx <= 0x01ff) {
      return true; // Page 1 hardware stack
    }
    int sp = snes.cpu.sp & 0xffff;
    if (sp >= 0x0100 && sp < 0x2000 && wramIdx >= sp - 32 && wramIdx <= sp + 96) {
      return true; // Active C/CPU stack frame
    }
    if (lastOamShadowWramAddr >= 0
        && wramIdx >= lastOamShadowWramAddr
        && wramIdx < lastOamShadowWramAddr + 544) {
      return true; // Shadow OAM buffer
    }
    return false;
  }

  private boolean isOamShadowPointerValue(int wramIdx) {
    if (lastOamShadowWramAddr < 0x0200) {
      return false;
    }
    int b0 = snes.ram[wramIdx & 0x1ffff] & 0xff;
    int b1 = snes.ram[(wramIdx + 1) & 0x1ffff] & 0xff;
    int bPrev = snes.ram[(wramIdx - 1) & 0x1ffff] & 0xff;
    int w0 = b0 | (b1 << 8);
    int w1 = bPrev | (b0 << 8);
    return (w0 >= lastOamShadowWramAddr && w0 < lastOamShadowWramAddr + 544)
        || (w1 >= lastOamShadowWramAddr && w1 < lastOamShadowWramAddr + 544);
  }

  public int getLastWriterPc(int wramOffset) {
    return wramLastWriterPc[wramOffset & 0x1ffff];
  }

  public int getLastReaderPc(int wramOffset) {
    return wramLastReaderPc[wramOffset & 0x1ffff];
  }

  public String getLastWriterFormatted(int wramOffset) {
    int pc24 = wramLastWriterPc[wramOffset & 0x1ffff];
    if (pc24 < 0) return "unknown";
    return String.format("rom:%02x%04x", (pc24 >>> 16) & 0xff, pc24 & 0xffff);
  }

  public int getWriteCount(int wramOffset) {
    return wramWriteCount[wramOffset & 0x1ffff];
  }

  public int getReadCount(int wramOffset) {
    return wramReadCount[wramOffset & 0x1ffff];
  }

  public Set<Integer> getWramReaderPcs(int wramOffset) {
    int idx = wramOffset & 0x1ffff;
    Set<Integer> s = wramReadersMap.get(idx);
    if (s != null) return s;
    int last = wramLastReaderPc[idx];
    return last >= 0 ? Set.of(last) : Set.of();
  }

  public Set<Integer> getWramWriterPcs(int wramOffset) {
    int idx = wramOffset & 0x1ffff;
    Set<Integer> s = wramWritersMap.get(idx);
    if (s != null) return s;
    int last = wramLastWriterPc[idx];
    return last >= 0 ? Set.of(last) : Set.of();
  }

  public Map<Integer, FunctionProfile> getFunctionCatalog() {
    return functionCatalog;
  }

  public Map<Integer, IndexedTableProfile> getIndexedTables() {
    return indexedTables;
  }

  private static boolean isIndexedXOpcode(int op) {
    return switch (op) {
      case 0x15, 0x1D, 0x1E, 0x1F,
          0x35, 0x3D, 0x3E, 0x3F,
          0x55, 0x5D, 0x5E, 0x5F,
          0x74, 0x75, 0x7D, 0x7E, 0x7F,
          0x94, 0x95, 0x9D, 0x9E, 0x9F,
          0xB4, 0xB5, 0xBC, 0xBD, 0xBF,
          0xD5, 0xD6, 0xDD, 0xDE, 0xDF,
          0xF5, 0xF6, 0xFD, 0xFE, 0xFF -> true;
      default -> false;
    };
  }

  private static boolean isIndexedYOpcode(int op) {
    return switch (op) {
      case 0x19, 0x39, 0x59, 0x79, 0x96, 0x99, 0xB6, 0xB9, 0xBE, 0xD9, 0xF9 -> true;
      default -> false;
    };
  }

  private void recordIndexedWramAccess(int wramIdx, int pc24) {
    if (!pendingIndexedAccess) return;
    pendingIndexedAccess = false;
    int idxVal = pendingIndexValue;
    if (idxVal < 0 || idxVal >= 512) return;
    int baseWram = wramIdx - idxVal;
    if (baseWram < 0 || baseWram >= 0x20000 || isScratchOrStack(baseWram)) return;
    IndexedTableProfile prof = indexedTables.get(baseWram);
    if (prof == null) {
      if (indexedTables.size() >= 1024) return;
      prof = new IndexedTableProfile(baseWram);
      indexedTables.put(baseWram, prof);
    }
    prof.accessCount++;
    if (pendingIndex16BitData) {
      prof.saw16BitData = true;
    }
    if (prof.indexValues.size() < 64) {
      prof.indexValues.add(idxVal);
    }
    if (prof.accessorPcs.size() < 16) {
      prof.accessorPcs.add(pc24);
    }
  }

  private void recordFunctionCall(int callerPc24, int targetPc24) {
    FunctionProfile fp =
        functionCatalog.computeIfAbsent(
            targetPc24, k -> new FunctionProfile(k, snes.frames));
    fp.callCount++;
    fp.callsThisFrame++;
    fp.lastSeenFrame = snes.frames;
    if (fp.callers.size() < 16) {
      fp.callers.add(callerPc24);
    }
    if (activeFuncDepth > 0) {
      int parentEntry = activeFuncStack[activeFuncDepth - 1];
      FunctionProfile parent = functionCatalog.get(parentEntry);
      if (parent != null && parent.callees.size() < 16) {
        parent.callees.add(targetPc24);
      }
    }
    if (activeFuncDepth < activeFuncStack.length) {
      activeFuncStack[activeFuncDepth++] = targetPc24;
    }
  }

  @Override
  public void onOpcodeFetch(int bank, int pc, int opcode, boolean mFlag, boolean xFlag) {
    currentOpcode = opcode & 0xff;
    opcodesSinceLastWramRead++;
    opcodesSinceLastRomRead++;
    opcodesSinceStreamRomRead++;
    if (isIndexedXOpcode(currentOpcode)) {
      pendingIndexedAccess = true;
      pendingIndexValue = xFlag ? (snes.cpu.x & 0xff) : (snes.cpu.x & 0xffff);
      pendingIndex16BitData = !mFlag;
    } else if (isIndexedYOpcode(currentOpcode)) {
      pendingIndexedAccess = true;
      pendingIndexValue = xFlag ? (snes.cpu.y & 0xff) : (snes.cpu.y & 0xffff);
      pendingIndex16BitData = !mFlag;
    } else {
      pendingIndexedAccess = false;
    }
    // Immediate loads or STZ clear any pending register-copy provenance
    if (currentOpcode == 0xa9 || currentOpcode == 0x64 || currentOpcode == 0x74
        || currentOpcode == 0x9c || currentOpcode == 0x9e) {
      lastReadWramIdx = -1;
      lastReadRomOffset = -1;
    }
    int fullPc = ((bank & 0xff) << 16) | (pc & 0xffff);
    // Track subroutine calls and returns for call graph
    if (currentOpcode == 0x20) { // JSR abs
      int b1 = snes.peek((bank << 16) | ((pc + 1) & 0xffff));
      int b2 = snes.peek((bank << 16) | ((pc + 2) & 0xffff));
      int targetPc24 = ((bank & 0xff) << 16) | ((b2 << 8) | b1);
      recordFunctionCall(fullPc, targetPc24);
    } else if (currentOpcode == 0x22) { // JSL abl
      int b1 = snes.peek((bank << 16) | ((pc + 1) & 0xffff));
      int b2 = snes.peek((bank << 16) | ((pc + 2) & 0xffff));
      int b3 = snes.peek((bank << 16) | ((pc + 3) & 0xffff));
      int targetPc24 = ((b3 & 0xff) << 16) | ((b2 << 8) | b1);
      recordFunctionCall(fullPc, targetPc24);
    } else if (currentOpcode == 0x60 || currentOpcode == 0x6b || currentOpcode == 0x40) { // RTS/RTL/RTI
      if (activeFuncDepth > 0) {
        activeFuncDepth--;
      }
    }
    int romOff = snes.cart.toRomOffset(bank, pc);
    if (romOff >= 0 && romOff < cdl.length) {
      boolean wasSeen = (cdl[romOff] & CDL_EXEC_OPCODE) != 0;
      byte flags = CDL_EXEC_OPCODE;
      if (mFlag) flags |= CDL_M_8BIT;
      if (xFlag) flags |= CDL_X_8BIT;
      cdl[romOff] |= flags;
      int len = Disassembler.instructionLength(opcode, mFlag, xFlag);
      for (int i = 1; i < len; i++) {
        int opOff = snes.cart.toRomOffset(bank, (pc + i) & 0xffff);
        if (opOff >= 0 && opOff < cdl.length) {
          cdl[opOff] |= CDL_EXEC_OPERAND;
        }
      }
      if (!wasSeen && stepNewCodePaths.size() < 16) {
        String addrStr = String.format("rom:%02X:%04X", bank, pc);
        if (stepNewCodePaths.isEmpty()) {
          stepNewCodePaths.add(addrStr);
          Map<String, Object> details = new LinkedHashMap<>();
          details.put("entry", addrStr);
          stepEvents.add(new HardwareEvent("new_routine", snes.frames, details));
        } else {
          stepNewCodePaths.add(addrStr);
        }
      }
    }

    if (!watchpoints.isEmpty()) {
      for (Watchpoint wp : watchpoints.values()) {
        if (wp.access.contains("x") && fullPc >= wp.startAddr && fullPc <= wp.endAddr) {
          activeWatchHit = new WatchHit(wp.id, "x", fullPc, opcode, opcode, bank, pc, snes.frames);
          Map<String, Object> details = new LinkedHashMap<>();
          details.put("watch_id", wp.id);
          details.put("addr", String.format("0x%06X", fullPc));
          details.put("pc", String.format("rom:%02X:%04X", bank, pc));
          stepEvents.add(new HardwareEvent("watch_hit", snes.frames, details));
          break;
        }
      }
    }
  }

  @Override
  public void onMemoryRead(int fullAddress, int value, int pcBank, int pcAddr) {
    int bank = (fullAddress >>> 16) & 0xff;
    int offset = fullAddress & 0xffff;
    int pc24 = ((pcBank & 0xff) << 16) | (pcAddr & 0xffff);
    if ((bank < 0x40 || (bank >= 0x80 && bank < 0xc0))
        && (offset == 0x4016 || offset == 0x4017 || (offset >= 0x4218 && offset <= 0x421f))) {
      joypadPolledThisFrame = true;
    }
    int rIdx = toWramIndex(fullAddress);
    if (rIdx >= 0) {
      recordIndexedWramAccess(rIdx, pc24);
      wramLastReaderPc[rIdx] = pc24;
      wramReadCount[rIdx]++;
      if (!isScratchOrStack(rIdx)) {
        Set<Integer> readers = wramReadersMap.get(rIdx);
        if (readers == null && wramReadersMap.size() < 4096) {
          readers = new LinkedHashSet<>(4);
          wramReadersMap.put(rIdx, readers);
        }
        if (readers != null && readers.size() < 16) {
          readers.add(pc24);
        }
        if (activeFuncDepth > 0) {
          FunctionProfile fp = functionCatalog.get(activeFuncStack[activeFuncDepth - 1]);
          if (fp != null && fp.wramReads.size() < 24) {
            fp.wramReads.add(rIdx);
          }
        }
      }
      if (wramSourceRomOffset[rIdx] >= 0) {
        streamRomOffset = wramSourceRomOffset[rIdx];
        opcodesSinceStreamRomRead = 0;
      }
      // Do not overwrite base address when reading high byte of 16-bit word in the same instruction
      if (!(opcodesSinceLastWramRead == 0 && rIdx == lastRawReadWramIdx + 1)) {
        lastRawReadWramIdx = rIdx;
        int v = value & 0xff;
        if (!isScratchOrStack(rIdx) && !isOamShadowPointerValue(rIdx)) {
          lastReadWramIdx = rIdx;
          lastReadFrame = snes.frames;
          opcodesSinceLastWramRead = 0;
          lastReadWramIdxByVal[v] = rIdx;
          lastReadFrameByVal[v] = snes.frames;
        } else if (wramSourceWramIdx[rIdx] >= 0) {
          int src = wramSourceWramIdx[rIdx];
          lastReadWramIdx = src;
          lastReadFrame = snes.frames;
          opcodesSinceLastWramRead = 0;
          lastReadWramIdxByVal[v] = src;
          lastReadFrameByVal[v] = snes.frames;
        }
      }
    }
    // If reading from ROM outside the current PC operand fetch, mark CDL_READ_DATA & track provenance
    if (bank != pcBank || Math.abs(offset - pcAddr) > 3) {
      int romOff = snes.cart.toRomOffset(bank, offset);
      if (romOff >= 0 && romOff < cdl.length) {
        cdl[romOff] |= CDL_READ_DATA;
        romLastReaderPc[romOff] = pc24;
        lastReadRomOffset = romOff;
        lastReadRomFrame = snes.frames;
        opcodesSinceLastRomRead = 0;
        boolean isIndirectJumpFetch = (currentOpcode == 0x7c || currentOpcode == 0xfc
            || currentOpcode == 0x6c || currentOpcode == 0xdc);
        if (!isIndirectJumpFetch && (cdl[romOff] & (CDL_EXEC_OPCODE | CDL_EXEC_OPERAND)) == 0) {
          streamRomOffset = romOff;
          opcodesSinceStreamRomRead = 0;
        }
      }
    }
    int normAddr = normalizeWramAddress(fullAddress);
    if (!watchpoints.isEmpty()) {
      for (Watchpoint wp : watchpoints.values()) {
        if (wp.access.contains("r")
            && ((fullAddress >= wp.startAddr && fullAddress <= wp.endAddr)
                || (normAddr >= wp.startAddr && normAddr <= wp.endAddr))) {
          activeWatchHit =
              new WatchHit(wp.id, "r", fullAddress, value, value, pcBank, pcAddr, snes.frames);
          Map<String, Object> details = new LinkedHashMap<>();
          details.put("watch_id", wp.id);
          details.put("addr", String.format("0x%06X", fullAddress));
          details.put("val", value);
          details.put("pc", String.format("rom:%02X:%04X", pcBank, pcAddr));
          stepEvents.add(new HardwareEvent("watch_hit", snes.frames, details));
          break;
        }
      }
    }
  }

  @Override
  public void onMemoryWrite(int fullAddress, int oldValue, int newValue, int pcBank, int pcAddr) {
    int bank = (fullAddress >>> 16) & 0xff;
    int offset = fullAddress & 0xffff;
    int pc24 = ((pcBank & 0xff) << 16) | (pcAddr & 0xffff);
    // Track PPU VMADD/VMDATA, CGADD/CGDATA, and APU SPC700 audio uploads ($2140..$2143)
    if (bank < 0x40 || (bank >= 0x80 && bank < 0xc0)) {
      if (offset == 0x2116 || offset == 0x2117) {
        lastExplicitVmaddWord = snes.ppu.vramPointer & 0x7fff;
      } else if ((offset == 0x2118 || offset == 0x2119)
          && streamRomOffset >= 0
          && opcodesSinceStreamRomRead <= 128) {
        if (cpuVramByteCount > 0
            && (streamRomOffset < cpuVramMinRom - 64
                || streamRomOffset > cpuVramMaxRom + 256
                || ((pc24 >>> 16) != (cpuVramCallerPc24 >>> 16))
                || Math.abs((pc24 & 0xffff) - (cpuVramCallerPc24 & 0xffff)) > 0x0180)) {
          flushCpuVramBurst();
        }
        if (cpuVramByteCount == 0) {
          cpuVramStartWord = lastExplicitVmaddWord;
          cpuVramCallerPc24 = pc24;
        }
        cpuVramByteCount++;
        if (streamRomOffset != cpuVramLastRom) {
          cpuVramDistinctRomReads++;
          cpuVramLastRom = streamRomOffset;
        }
        if (streamRomOffset < cpuVramMinRom) cpuVramMinRom = streamRomOffset;
        if (streamRomOffset > cpuVramMaxRom) cpuVramMaxRom = streamRomOffset;
        if (streamRomOffset < cdl.length) {
          cdl[streamRomOffset] |= CDL_DMA_SOURCE;
        }
      } else if (offset == 0x2121) {
        flushCpuCgramBurst();
        lastExplicitCgadd = snes.ppu.cgramPointer & 0xff;
      } else if (offset == 0x2122
          && streamRomOffset >= 0
          && opcodesSinceStreamRomRead <= 128) {
        if (cpuCgramByteCount > 0
            && (streamRomOffset < cpuCgramMinRom - 32
                || streamRomOffset > cpuCgramMaxRom + 128)) {
          flushCpuCgramBurst();
        }
        if (cpuCgramByteCount == 0) {
          cpuCgramStartIdx = lastExplicitCgadd;
          cpuCgramCallerPc24 = pc24;
        }
        cpuCgramByteCount++;
        if (streamRomOffset != cpuCgramLastRom) {
          cpuCgramDistinctRomReads++;
          cpuCgramLastRom = streamRomOffset;
        }
        if (streamRomOffset < cpuCgramMinRom) cpuCgramMinRom = streamRomOffset;
        if (streamRomOffset > cpuCgramMaxRom) cpuCgramMaxRom = streamRomOffset;
        if (streamRomOffset < cdl.length) {
          cdl[streamRomOffset] |= CDL_DMA_SOURCE;
        }
      } else if (offset >= 0x2140 && offset <= 0x2143) {
        int apuRomOff = (lastReadRomOffset >= 0 && lastReadRomFrame == snes.frames && opcodesSinceLastRomRead <= 256)
            ? lastReadRomOffset
            : (opcodesSinceStreamRomRead <= 4096 ? streamRomOffset : -1);
        if (apuRomOff >= 0 && apuRomOff < cdl.length) {
          if (cpuApuByteCount > 0
              && (apuRomOff < cpuApuMinRom - 128
                  || apuRomOff > cpuApuMaxRom + 512
                  || ((pc24 >>> 16) != (cpuApuCallerPc24 >>> 16)))) {
            flushCpuApuBurst();
          }
          if (cpuApuByteCount == 0) {
            cpuApuCallerPc24 = pc24;
          }
          cpuApuByteCount++;
          if (apuRomOff != cpuApuLastRom) {
            cpuApuDistinctRomReads++;
            cpuApuLastRom = apuRomOff;
          }
          if (apuRomOff < cpuApuMinRom) cpuApuMinRom = apuRomOff;
          if (apuRomOff > cpuApuMaxRom) cpuApuMaxRom = apuRomOff;
          cdl[apuRomOff] |= CDL_APU_SOURCE;
          if (apuRomOff > 0 && (cdl[apuRomOff - 1] & CDL_READ_DATA) != 0) {
            cdl[apuRomOff - 1] |= CDL_APU_SOURCE;
          }
        }
      }
    }
    int wramIdx = toWramIndex(fullAddress);
    if (wramIdx >= 0) {
      recordIndexedWramAccess(wramIdx, pc24);
      wramLastWriterPc[wramIdx] = pc24;
      wramWriteCount[wramIdx]++;
      if (lastReadRomOffset >= 0
          && lastReadRomFrame == snes.frames
          && opcodesSinceLastRomRead <= 48) {
        wramSourceRomOffset[wramIdx] = lastReadRomOffset;
      } else if (lastReadWramIdx >= 0
          && lastReadFrame == snes.frames
          && opcodesSinceLastWramRead <= 48
          && wramSourceRomOffset[lastReadWramIdx] >= 0) {
        wramSourceRomOffset[wramIdx] = wramSourceRomOffset[lastReadWramIdx];
      }
      if (!isScratchOrStack(wramIdx)) {
        Set<Integer> writers = wramWritersMap.get(wramIdx);
        if (writers == null && wramWritersMap.size() < 4096) {
          writers = new LinkedHashSet<>(4);
          wramWritersMap.put(wramIdx, writers);
        }
        if (writers != null && writers.size() < 16) {
          writers.add(pc24);
        }
        if (activeFuncDepth > 0) {
          FunctionProfile fp = functionCatalog.get(activeFuncStack[activeFuncDepth - 1]);
          if (fp != null && fp.wramWrites.size() < 24) {
            fp.wramWrites.add(wramIdx);
          }
        }
        if (lastReadRomOffset >= 0
            && lastReadRomFrame == snes.frames
            && opcodesSinceLastRomRead <= 28
            && lastReadRomOffset < romDestWramIdx.length) {
          romDestWramIdx[lastReadRomOffset] = wramIdx;
          if (lastReadRomOffset > 0
              && romDestWramIdx[lastReadRomOffset - 1] < 0
              && (cdl[lastReadRomOffset - 1] & CDL_READ_DATA) != 0) {
            romDestWramIdx[lastReadRomOffset - 1] = wramIdx;
          }
        }
      }
      int nv = newValue & 0xff;
      boolean isOamShadowXY = lastOamShadowWramAddr >= 0
          && wramIdx >= lastOamShadowWramAddr
          && wramIdx < lastOamShadowWramAddr + 512
          && ((wramIdx - lastOamShadowWramAddr) & 3) <= 1;
      if (isOamShadowXY && lastReadFrameByVal[nv] == snes.frames && lastReadWramIdxByVal[nv] >= 0) {
        wramSourceWramIdx[wramIdx] = lastReadWramIdxByVal[nv];
      } else if (isOamShadowXY
          && lastReadFrameByVal[(nv + 1) & 0xff] == snes.frames
          && lastReadWramIdxByVal[(nv + 1) & 0xff] >= 0) {
        wramSourceWramIdx[wramIdx] = lastReadWramIdxByVal[(nv + 1) & 0xff];
      } else if (lastReadFrameByVal[nv] == snes.frames
          && lastReadWramIdxByVal[nv] >= 0
          && opcodesSinceLastWramRead <= 28
          && wramIdx != lastReadWramIdxByVal[nv]) {
        wramSourceWramIdx[wramIdx] = lastReadWramIdxByVal[nv];
      } else if (lastReadFrameByVal[(nv + 1) & 0xff] == snes.frames
          && lastReadWramIdxByVal[(nv + 1) & 0xff] >= 0
          && opcodesSinceLastWramRead <= 28
          && wramIdx != lastReadWramIdxByVal[(nv + 1) & 0xff]) {
        wramSourceWramIdx[wramIdx] = lastReadWramIdxByVal[(nv + 1) & 0xff];
      } else if (lastReadFrameByVal[(nv + 2) & 0xff] == snes.frames
          && lastReadWramIdxByVal[(nv + 2) & 0xff] >= 0
          && opcodesSinceLastWramRead <= 28
          && wramIdx != lastReadWramIdxByVal[(nv + 2) & 0xff]) {
        wramSourceWramIdx[wramIdx] = lastReadWramIdxByVal[(nv + 2) & 0xff];
      } else if (lastReadWramIdx >= 0
          && lastReadFrame == snes.frames
          && opcodesSinceLastWramRead <= 28
          && wramIdx != lastReadWramIdx) {
        wramSourceWramIdx[wramIdx] = lastReadWramIdx;
      }
    }
    int normAddr = normalizeWramAddress(fullAddress);
    if (!logpoints.isEmpty()) {
      for (Logpoint lp : logpoints.values()) {
        if (lp.addr == fullAddress || lp.addr == normAddr) {
          List<LogSample> list = logSamples.get(lp.id);
          if (list != null && list.size() < lp.maxSamples) {
            list.add(new LogSample(snes.frames, normAddr, oldValue, newValue, pcBank, pcAddr));
          }
        }
      }
    }
    if (!watchpoints.isEmpty()) {
      for (Watchpoint wp : watchpoints.values()) {
        if (wp.access.contains("w")
            && ((fullAddress >= wp.startAddr && fullAddress <= wp.endAddr)
                || (normAddr >= wp.startAddr && normAddr <= wp.endAddr))) {
          activeWatchHit =
              new WatchHit(
                  wp.id, "w", normAddr, oldValue, newValue, pcBank, pcAddr, snes.frames);
          Map<String, Object> details = new LinkedHashMap<>();
          details.put("watch_id", wp.id);
          details.put("addr", String.format("0x%06X", normAddr));
          details.put("old_val", oldValue);
          details.put("new_val", newValue);
          details.put("pc", String.format("rom:%02X:%04X", pcBank, pcAddr));
          stepEvents.add(new HardwareEvent("watch_hit", snes.frames, details));
          break;
        }
      }
    }
  }

  @Override
  public void onDmaTransfer(
      int channel,
      boolean hdma,
      boolean fromB,
      int aBank,
      int aAddr,
      int bAddr,
      int byteCount,
      int vramAddr,
      int cgramAddr,
      int oamAddr) {
    dmaBytesThisFrame += byteCount;
    boolean fixedSource = channel >= 0 && channel < 8 && snes.dma.channel[channel].fixed;
    int wramIdx = toWramIndex((aBank << 16) | aAddr);
    int romOff = wramIdx >= 0 ? -1 : snes.cart.toRomOffset(aBank, aAddr);
    int callerPc24 = ((snes.cpu.lastOpcodeBank & 0xff) << 16) | (snes.cpu.lastOpcodePc & 0xffff);
    int wmaddStart = (!fromB && bAddr == 0x80) ? ((snes.ramAdr - byteCount) & 0x1ffff) : -1;
    if (fixedSource) {
      if (wmaddStart >= 0) {
        for (int i = 0; i < byteCount; i++) {
          wramSourceRomOffset[(wmaddStart + i) & 0x1ffff] = -1;
        }
      }
      if (romOff >= 0 && romOff < cdl.length) {
        cdl[romOff] |= CDL_READ_DATA;
      }
      return;
    }
    if (romOff >= 0 && romOff < cdl.length) {
      if (wmaddStart >= 0) {
        for (int i = 0; i < byteCount && (romOff + i) < cdl.length; i++) {
          int dstW = (wmaddStart + i) & 0x1ffff;
          cdl[romOff + i] |= CDL_READ_DATA;
          romLastReaderPc[romOff + i] = callerPc24;
          romDestWramIdx[romOff + i] = dstW;
          wramSourceRomOffset[dstW] = romOff + i;
        }
      } else {
        for (int i = 0; i < byteCount && (romOff + i) < cdl.length; i++) {
          cdl[romOff + i] |= CDL_DMA_SOURCE;
        }
      }
    }
    int upstreamStart = -1;
    int upstreamEnd = -1;
    if (wramIdx >= 0 && bAddr != 0x04 && byteCount > 0) {
      int minOff = Integer.MAX_VALUE;
      int maxOff = -1;
      int hits = 0;
      for (int i = 0; i < byteCount && (wramIdx + i) < wramSourceRomOffset.length; i++) {
        int ro = wramSourceRomOffset[wramIdx + i];
        if (ro >= 0) {
          hits++;
          if (ro < minOff) minOff = ro;
          if (ro > maxOff) maxOff = ro;
        }
      }
      if (hits >= Math.min(8, byteCount) && maxOff >= minOff && (maxOff - minOff) < 0x10000) {
        upstreamStart = minOff;
        upstreamEnd = maxOff;
      }
    }
    if (bAddr == 0x04 && byteCount >= 128 && wramIdx >= 0) {
      lastOamShadowWramAddr = wramIdx;
    }
    DmaEvent ev =
        new DmaEvent(
            snes.frames,
            channel,
            hdma,
            fromB,
            aBank,
            aAddr,
            bAddr,
            byteCount,
            vramAddr,
            cgramAddr,
            oamAddr);
    stepDmaEvents.add(ev);

    if (!hdma && byteCount > 0) {
      String srcStr = ev.sourceFormatted();
      String dstStr = ev.destFormatted();
      String kind;
      int destWordOrIdx;
      if (bAddr == 0x18 || bAddr == 0x19) {
        destWordOrIdx = vramAddr & 0x7fff;
        int obj1 = snes.ppu.objTileAdr1;
        int obj2 = snes.ppu.objTileAdr2;
        if (destWordOrIdx == obj1
            || destWordOrIdx == obj2
            || (obj1 > 0 && destWordOrIdx >= obj1 && destWordOrIdx < obj1 + 0x2000)) {
          kind = "obj_tiles";
        } else if (destWordOrIdx == snes.ppu.bgLayer[0].tilemapAdr
            || destWordOrIdx == snes.ppu.bgLayer[1].tilemapAdr
            || destWordOrIdx == snes.ppu.bgLayer[2].tilemapAdr) {
          kind = "bg_tilemap";
        } else if (destWordOrIdx == snes.ppu.bgLayer[0].tileAdr
            || destWordOrIdx == snes.ppu.bgLayer[1].tileAdr
            || destWordOrIdx == snes.ppu.bgLayer[2].tileAdr) {
          kind = "bg_tiles";
        } else {
          kind = "vram_data";
        }
      } else if (bAddr == 0x22) {
        destWordOrIdx = cgramAddr & 0xff;
        kind = (destWordOrIdx >= 0x80) ? "obj_palette" : "bg_palette";
      } else if (bAddr == 0x04) {
        destWordOrIdx = oamAddr & 0x1ff;
        kind = "oam_shadow";
      } else if (bAddr == 0x80 && !fromB) {
        destWordOrIdx = wmaddStart >= 0 ? wmaddStart : 0;
        dstStr = String.format("wram:%05X", destWordOrIdx);
        kind = "wram_dma";
      } else {
        destWordOrIdx = bAddr & 0xff;
        kind = "bbus_dma";
      }
      String caller = String.format("rom:%02X:%04X", snes.cpu.lastOpcodeBank, snes.cpu.lastOpcodePc);
      String key = srcStr + "->" + dstStr + ":" + byteCount;
      AssetTransfer prev = assetCatalog.get(key);
      int firstFrame = prev != null ? prev.firstSeenFrame() : snes.frames;
      int count = prev != null ? prev.transferCount() + 1 : 1;
      int effUpStart = upstreamStart >= 0 ? upstreamStart : (prev != null ? prev.upstreamRomStart() : -1);
      int effUpEnd = upstreamEnd >= 0 ? upstreamEnd : (prev != null ? prev.upstreamRomEnd() : -1);
      assetCatalog.put(
          key,
          new AssetTransfer(
              kind,
              srcStr,
              romOff,
              effUpStart,
              effUpEnd,
              dstStr,
              destWordOrIdx,
              byteCount,
              caller,
              snes.ppu.mode,
              snes.ppu.objSize,
              snes.ppu.objTileAdr1,
              snes.ppu.objTileAdr2,
              firstFrame,
              snes.frames,
              count));
    }
  }

  @Override
  public void onPpuModeChange(int oldMode, int newMode, int frame, int vPos) {
    Map<String, Object> details = new LinkedHashMap<>();
    details.put("old_mode", oldMode);
    details.put("new_mode", newMode);
    details.put("scanline", vPos);
    stepEvents.add(new HardwareEvent("mode_change", frame, details));
  }

  @Override
  public void onBrightnessChange(
      int oldBrightness, int newBrightness, boolean forcedBlank, int frame) {
    if (oldBrightness == 0 && newBrightness > 0 && !forcedBlank) {
      Map<String, Object> details = new LinkedHashMap<>();
      details.put("brightness", newBrightness);
      stepEvents.add(new HardwareEvent("fade_in", frame, details));
    } else if (oldBrightness > 0 && (newBrightness == 0 || forcedBlank)) {
      Map<String, Object> details = new LinkedHashMap<>();
      details.put("brightness", newBrightness);
      stepEvents.add(new HardwareEvent("fade_out", frame, details));
    }
  }

  public static int toWramIndex(int fullAddress) {
    int bank = (fullAddress >>> 16) & 0xff;
    int offset = fullAddress & 0xffff;
    if (bank == 0x7e || bank == 0x7f) {
      return ((bank & 1) << 16) | offset;
    }
    if ((bank < 0x40 || (bank >= 0x80 && bank < 0xc0)) && offset < 0x2000) {
      return offset;
    }
    return -1;
  }

  public static int normalizeWramAddress(int fullAddress) {
    int wramIdx = toWramIndex(fullAddress);
    return wramIdx >= 0 ? (0x7e0000 | wramIdx) : (fullAddress & 0xffffff);
  }

  public static String formatPc24(int pc24) {
    return String.format("%02X:%04X", (pc24 >>> 16) & 0xFF, pc24 & 0xFFFF);
  }

  public record CoverageStats(
      int romSize, int execBytes, int dataBytes, int dmaBytes, int unseenBytes, double percentCovered) {}

  public CoverageStats getCoverageStats() {
    int exec = 0;
    int data = 0;
    int dma = 0;
    int unseen = 0;
    for (byte b : cdl) {
      if ((b & (CDL_EXEC_OPCODE | CDL_EXEC_OPERAND)) != 0) {
        exec++;
      } else if ((b & CDL_READ_DATA) != 0) {
        data++;
      } else if ((b & CDL_DMA_SOURCE) != 0) {
        dma++;
      } else {
        unseen++;
      }
    }
    int covered = exec + data + dma;
    double pct = cdl.length == 0 ? 0.0 : (covered * 100.0) / cdl.length;
    return new CoverageStats(cdl.length, exec, data, dma, unseen, pct);
  }
}
