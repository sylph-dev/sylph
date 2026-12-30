package sylph.web;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import sylph.agent.AgentSession;

/**
 * Lock-free, wall-clock throttled Viewer Tap ({@code docs/09-web-viewer.md}).
 *
 * Performance & Determinism Guarantees:
 * 1. When `connectedClients == 0`, `onFrameCompleted()` is a single integer load (~1 ns).
 * 2. When `connectedClients > 0`, throttles copies by wall-clock interval (`minIntervalNanos`,
 *    default 100 ms = 10 Hz) so 5,000 FPS headless runs sample at most 10 frames/sec.
 * 3. Reuses a pre-allocated 3-slot ring of `256x224` pixel buffers via `AtomicReference.setRelease()`.
 * 4. Read-only access to emulator state: zero effect on deterministic state hashes.
 */
public final class ViewerTap {

  public static final class Snapshot {
    public final int[] argbPixels = new int[256 * 224];
    public volatile long publishSeq;
    public volatile long publishNanos;
    public volatile int frameNumber;
    public volatile String sessionName = "main";
    public volatile String mode = "play";
    public volatile boolean tainted;
    public volatile int p1Mask;
    public volatile int p2Mask;
    public volatile String lastInputSummary = "-";
    public volatile Map<String, Object> observation = Map.of();
    /** Visible plugin panels: key -> {rev, title, slot, data}. */
    public volatile Map<String, Object> panels = Map.of();
    /** Turbo summary (render, trace, last_step_emu_fps). */
    public volatile Map<String, Object> perf = Map.of();
  }

  private final Snapshot[] pool = {new Snapshot(), new Snapshot(), new Snapshot()};
  private int writeIndex = 0;

  private final AtomicReference<Snapshot> latest = new AtomicReference<>(null);
  private final AtomicInteger connectedClients = new AtomicInteger(0);
  private final AtomicLong publishedFrames = new AtomicLong(0);
  private final AtomicLong skippedFrames = new AtomicLong(0);

  private final long minIntervalNanos;
  private long lastSampleWallNanos = 0L;

  public ViewerTap(int maxFps) {
    int fps = Math.max(1, Math.min(60, maxFps));
    this.minIntervalNanos = 1_000_000_000L / fps;
  }

  public void onClientConnected() {
    connectedClients.incrementAndGet();
  }

  public void onClientDisconnected() {
    connectedClients.updateAndGet(v -> Math.max(0, v - 1));
  }

  public int connectedClients() {
    return connectedClients.get();
  }

  public long publishedFrames() {
    return publishedFrames.get();
  }

  public long skippedFrames() {
    return skippedFrames.get();
  }

  /**
   * Called by the emulation thread at the end of a frame.
   * Force-publishes if `forcePublish` is true, otherwise obeys wall-clock sampling interval.
   */
  public void onFrameCompleted(AgentSession session) {
    onFrameCompleted(session, false);
  }

  public void onFrameCompleted(AgentSession session, boolean forcePublish) {
    if (!forcePublish && connectedClients.getOpaque() == 0 && latest.getOpaque() != null) {
      skippedFrames.incrementAndGet();
      return;
    }
    // Turbo (render=auto): frames whose pixels were not composed are never published; the session
    // renders the next frame because wantsFrame() keeps returning true until a sample is taken.
    if (!forcePublish && !session.isFramebufferFresh()) {
      skippedFrames.incrementAndGet();
      return;
    }

    long now = System.nanoTime();
    if (!forcePublish && latest.getOpaque() != null && (now - lastSampleWallNanos) < minIntervalNanos) {
      skippedFrames.incrementAndGet();
      return;
    }
    lastSampleWallNanos = now;

    Snapshot slot = pool[writeIndex];
    writeIndex = (writeIndex + 1) % pool.length;

    System.arraycopy(session.snes().ppu.argbFrameBuffer, 0, slot.argbPixels, 0, 256 * 224);
    slot.frameNumber = session.snes().frames;
    slot.sessionName = session.currentSessionName();
    slot.mode = session.mode();
    slot.tainted = session.isTainted();
    slot.p1Mask = session.snes().input1.currentState;
    slot.p2Mask = session.snes().input2.currentState;
    slot.lastInputSummary = session.lastInputSummary();
    slot.observation = session.observe("compact");
    try {
      slot.panels = session.renderPluginPanelsForViewer();
    } catch (RuntimeException e) {
      slot.panels = Map.of();
    }
    slot.perf = session.perfBrief();
    slot.publishNanos = now;
    slot.publishSeq = publishedFrames.incrementAndGet();

    latest.setRelease(slot);
  }

  public Snapshot latestSnapshot() {
    return latest.getAcquire();
  }

  /**
   * Render-demand hint for turbo mode (called by the emulation thread before each frame): true when
   * a connected viewer is due for its next wall-clock sample, so only those frames compose pixels.
   */
  public boolean wantsFrame() {
    if (latest.getOpaque() == null) {
      return true;
    }
    if (connectedClients.getOpaque() == 0) {
      return false;
    }
    return (System.nanoTime() - lastSampleWallNanos) >= minIntervalNanos;
  }
}
