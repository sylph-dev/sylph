const urlParams = new URLSearchParams(location.search);
let activeRegion = (urlParams.get('region') || '').trim().toLowerCase() || null;
let primaryRegionId = 'main';
let loadedRegions = [];
let lockstepEnabled = false;
let lockstepMembers = [];

function withRegionQuery(url, regionOverride) {
  const reg = regionOverride !== undefined ? regionOverride : activeRegion;
  if (!reg || /(?:[?&])region=/.test(url)) return url;
  return url + (url.includes('?') ? '&' : '?') + 'region=' + encodeURIComponent(reg);
}

function fetchApi(url, init) {
  if (url === '/api/tool' && activeRegion && init && typeof init.body === 'string') {
    try {
      const parsed = JSON.parse(init.body);
      if (parsed && typeof parsed === 'object' && parsed.region === undefined && parsed.tool !== 'sylph_lockstep') {
        parsed.region = activeRegion;
        return fetch(url, Object.assign({}, init, { body: JSON.stringify(parsed) }));
      }
    } catch (e) { /* leave body unchanged */ }
  }
  return fetch(withRegionQuery(url), init);
}

const canvas = document.getElementById('screen');
const ctx = canvas.getContext('2d');
const overlayCanvas = document.getElementById('overlayCanvas');
const octx = overlayCanvas.getContext('2d');
const sheetCanvas = document.getElementById('vramSheetCanvas');
const sctx = sheetCanvas.getContext('2d');
const col3dCanvas = document.getElementById('canvas3DCol');
const col3dCtx = col3dCanvas.getContext('2d');

let screenMode = 'composite';
let showHitboxOverlay = false;
let showTrajectoryArc = false;
let selectedObjPal = 0;
let romKindFilter = 'ALL';
let symCategoryFilter = 'ALL';
let codeViewMode = 'disasm'; // Default to ASM+Docs so static 8/16b & opcode docs shine immediately!
let disasmMOverride = null;  // null = Auto (Static + CDL), true = Force 8b, false = Force 16b
let disasmXOverride = null;
let currentDisasmAddr = null;
let cachedDisasmRes = null;
let cachedDecompRes = null;
let clickedCrosshair = null;
let latestInspect = null;
let symbolLookup = {};
let routineLookupByName = {};
let lastInspectFetchMs = 0;
let inspectInFlight = false;
let inspectPendingFull = false;
let inspectPendingFast = false;
let inspectTrailingTimer = null;
let initialCodeLoaded = false;

const KIND_COLORS = {
  CODE: '#2ea043',
  GFX_TILES: '#1f6feb',
  COMPRESSED_GFX: '#58a6ff',
  TILEMAP: '#388bfd',
  COMPRESSED_TILEMAP: '#79c0ff',
  PALETTE: '#2dd4bf',
  AUDIO_SPC: '#e06c9f',
  COMPRESSED_AUDIO: '#f778ba',
  LEVEL_DATA: '#d29922',
  COMPRESSED_LEVEL_DATA: '#f0883e',
  COMPRESSED_LV_MAP_DATA: '#f0883e',
  SCRIPT_TEXT: '#a371f7',
  CPU_DATA: '#e3b341',
  POINTER_TABLE: '#3fb950',
  HEADER: '#f85149',
  UNMAPPED: '#484f58',
  PADDING: '#161b22'
};

const KIND_HELP = {
  CODE: 'Executed 65C816 machine instructions recorded by CDL or registered in code/routines.toml. Click to disassemble.',
  GFX_TILES: '2bpp/4bpp/8bpp character graphics transferred to PPU VRAM via DMA.',
  COMPRESSED_GFX: 'Compressed character/sprite graphics unpacked via CPU into WRAM before VRAM DMA.',
  TILEMAP: '32×32 / 64×64 BG nametable word arrays transferred to PPU VRAM defining tile IDs, palettes, and H/V flips.',
  COMPRESSED_TILEMAP: 'Compressed BG nametable or metatile map unpacked via CPU into WRAM before VRAM DMA.',
  PALETTE: '15-bit BGR555 color palettes transferred to PPU CGRAM ($2122).',
  AUDIO_SPC: 'SPC700 driver code, BRR ADPCM sound samples, or music sequence data streamed over APU ports $2140..$2143.',
  COMPRESSED_AUDIO: 'Compressed SPC700 audio driver, sequence pack, or BRR sample archive unpacked before APU upload.',
  LEVEL_DATA: 'Room/stage headers, layouts, collision maps, or entity spawn scripts read by the game engine.',
  COMPRESSED_LEVEL_DATA: 'Compressed stage/room layout, metatile map, or collision container (e.g. LZ4/LZSS/RLE LV map data).',
  COMPRESSED_LV_MAP_DATA: 'Compressed stage/room layout, metatile map, or collision container (e.g. LZ4/LZSS/RLE LV map data).',
  SCRIPT_TEXT: 'Dialogue strings, event scripts, HUD text tables, or debug messages.',
  CPU_DATA: 'Lookup tables, physics constants, hitboxes, or metasprite frame descriptors read by 65C816 data instructions.',
  POINTER_TABLE: '16-bit or 24-bit jump/class/asset pointer directory (such as 0xFACE OOP class tables or stage tables).',
  HEADER: 'Internal SNES Cartridge Header ($FFB0..$FFDF) and 65C816 Hardware Interrupt Vector Table ($FFE0..$FFFF).',
  UNMAPPED: 'Active non-blank ROM bytes not yet executed or read during the current session. Click to assign a custom mapping label!',
  PADDING: '0x00 or 0xFF unused bank tail padding.'
};

const CUSTOM_KIND_PALETTE = [
  '#f0883e', '#a371f7', '#db61a2', '#2dd4bf', '#79c0ff',
  '#ffa657', '#d2a8ff', '#56d364', '#ff7b72', '#eab308'
];

function getRomKindColor(kind, explicitColor, customColorsMap) {
  if (explicitColor && typeof explicitColor === 'string' && explicitColor.startsWith('#')) {
    return explicitColor;
  }
  if (customColorsMap && customColorsMap[kind]) {
    return customColorsMap[kind];
  }
  if (KIND_COLORS[kind]) {
    return KIND_COLORS[kind];
  }
  let h = 2166136261;
  const s = String(kind || 'CUSTOM');
  for (let i = 0; i < s.length; i++) {
    h ^= s.charCodeAt(i);
    h = Math.imul(h, 16777619);
  }
  return CUSTOM_KIND_PALETTE[(h >>> 0) % CUSTOM_KIND_PALETTE.length];
}

const FLAG_HELP = {
  N: { name: 'Negative Flag (Bit 7)', desc: 'Set when the MSB of the result (bit 7 in 8-bit mode, bit 15 in 16-bit mode) is 1. Tested by BMI / BPL (also receives bit 7 in BIT).' },
  V: { name: 'Overflow Flag (Bit 6)', desc: 'Set on signed two\'s-complement overflow in ADC/SBC, or bit 6/14 in BIT (used to poll HBlank on $4212!). Tested by BVS / BVC.' },
  M: { name: 'Accumulator / Memory Width Flag (Bit 5)', desc: 'CRITICAL 65C816 WIDTH BIT: M=1 -> 8-bit Accumulator A (#$xx 1-byte immediates); M=0 -> 16-bit Accumulator C (#$xxxx 2-byte immediates). Cleared by REP #$20, set by SEP #$20.' },
  X: { name: 'Index Register Width Flag (Bit 4)', desc: 'CRITICAL 65C816 WIDTH BIT: X=1 -> 8-bit X & Y (truncates XH=0, YH=0!); X=0 -> 16-bit X & Y. Cleared by REP #$10, set by SEP #$10.' },
  D: { name: 'Decimal BCD Mode Flag (Bit 3)', desc: 'D=0 -> standard binary ADC/SBC; D=1 -> Binary-Coded Decimal (00..99 per byte). Controlled by CLD / SED.' },
  I: { name: 'IRQ Disable Flag (Bit 2)', desc: 'I=1 masks H/V-Timer hardware IRQs; I=0 allows IRQs. Controlled by SEI / CLI. (Does NOT mask VBlank NMI, which uses $4200 bit 7.)' },
  Z: { name: 'Zero Flag (Bit 1)', desc: 'Set to 1 when an operation produces 0 or when CMP/CPX/CPY operands are equal. Tested by BEQ (Z=1) and BNE (Z=0).' },
  C: { name: 'Carry / Borrow & Emulation Swap Flag (Bit 0)', desc: 'Unsigned carry out of ADC/ASL/ROL, inverted borrow for SBC/CMP (C=1 means >=), and swapped with Emulation bit E by XCE!' }
};

const PAD_HW_HELP = {
  B: 'JOY1H Bit 7 ($8000) — Yellow bottom face button (often Jump / Confirm).',
  Y: 'JOY1H Bit 6 ($4000) — Green left face button (often Attack / Grab / Run).',
  Select: 'JOY1H Bit 5 ($2000) — Mode / Secondary menu select.',
  Start: 'JOY1H Bit 4 ($1000) — Pause / Confirm / Start game.',
  Up: 'JOY1H Bit 3 ($0800) — D-Pad Up (Doors, Ladders, Up+Attack).',
  Down: 'JOY1H Bit 2 ($0400) — D-Pad Down (Crouch, Drop Platform).',
  Left: 'JOY1H Bit 1 ($0200) — D-Pad Left.',
  Right: 'JOY1H Bit 0 ($0100) — D-Pad Right.',
  A: 'JOY1L Bit 7 ($0080) — Red right face button (Special / Melee / Confirm).',
  X: 'JOY1L Bit 6 ($0040) — Blue top face button (Secondary Action).',
  L: 'JOY1L Bit 5 ($0020) — Left shoulder trigger.',
  R: 'JOY1L Bit 4 ($0010) — Right shoulder trigger.'
};

const ISA_QUICK_REF = [
  ['RTS', 'Return from Subroutine (Near 16-bit)', 'PC ← Pull16() + 1', 'Returns to caller in SAME bank (pairs with JSR). Also used for stack jump tables (PEA/PHA + RTS).'],
  ['RTL', 'Return from Subroutine Long (24-bit)', 'PC ← Pull16() + 1; K ← Pull8()', 'Returns across ROM banks (pairs with JSL).'],
  ['RTI', 'Return from Interrupt', 'P ← Pull8(); PC ← Pull16(); K ← Pull8()', 'Exits VBlank NMI or Timer IRQ, restoring saved flags P (including 8/16b M/X!).'],
  ['CLC', 'Clear Carry Flag', 'C ← 0', 'Clears Carry before ADC addition, or paired as CLC + XCE at RESET to enter 65C816 16-bit Native Mode!'],
  ['SEC', 'Set Carry Flag', 'C ← 1', 'Sets Carry (no borrow) before SBC subtraction, or SEC + XCE to enter 8-bit Emulation Mode.'],
  ['XCE', 'Exchange Carry & Emulation Bits', 'C ↔ E', 'Switches CPU between 6502 Emulation Mode (E=1, forced 8-bit) and 65C816 Native Mode (E=0).'],
  ['REP', 'Reset Processor Status Bits (-> 16-bit!)', 'P ← P & ~imm8', 'REP #$20 -> 16-bit Accumulator (M=0); REP #$10 -> 16-bit X/Y (X=0); REP #$30 -> Both 16-bit!'],
  ['SEP', 'Set Processor Status Bits (-> 8-bit!)', 'P ← P | imm8', 'SEP #$20 -> 8-bit Accumulator (M=1); SEP #$10 -> 8-bit X/Y (X=1, zeroes high bytes!); SEP #$30 -> Both 8-bit!'],
  ['TCD / TDC', 'Transfer C ↔ Direct Page D', 'D ← C / C ← D (always 16-bit)', 'Binds Direct Page base D to an OOP object struct in WRAM so $xx accesses become fast fields!'],
  ['PHK / PLB', 'Align Data Bank with Program Bank', 'Push8(K); DB ← Pull8()', 'Classic SNES idiom setting DB = K so 16-bit $xxxx reads come from the current ROM bank.'],
  ['JSR / JSL', 'Call Subroutine (16-bit Near / 24-bit Long)', 'Push return-1; Jump', 'JSR stays in bank K (use RTS); JSL jumps to any bank $00..$FF (use RTL).'],
  ['JMP / JML', 'Unconditional Jump (Near / 24-bit Long)', 'PC ← tgt / K:PC ← tgt24', 'JML $80xxxx jumps into 3.58 MHz FastROM mirror ($80..$FF) or unwraps Bank $00 NMI vectors.'],
  ['LDA / STA', 'Load / Store Accumulator', 'A ↔ [ea] (8b if M=1, 16b if M=0)', 'Width depends on M flag! Immediate #imm is 2 bytes when M=1, 3 bytes when M=0.'],
  ['LDX / LDY', 'Load Index X / Y', 'X/Y ← [ea] (8b if X=1, 16b if X=0)', 'Width depends on X flag! Immediate #imm is 2 bytes when X=1, 3 bytes when X=0.'],
  ['ADC / SBC', 'Add with Carry / Subtract with Borrow', 'A ± [ea] ± C', '8-bit (M=1) or 16-bit (M=0) math; updates N, V, Z, C.'],
  ['CMP / CPX / CPY', 'Compare Register with Memory', 'Reg - [ea] -> N, Z, C', 'Sets Z=1 if equal, C=1 if Reg >= [ea] (unsigned). Followed by BEQ/BNE/BCC/BCS.'],
  ['BIT', 'Bit Test Memory without Changing A', 'Z ← (A & [ea])==0; N←b7/15; V←b6/14', 'BIT $4212 tests VBlank (N) and HBlank (V) without clobbering A!'],
  ['ASL / LSR / ROL / ROR', 'Bit Shifts & Carry Rotates', 'Shift <<1 or >>1', 'ASL multiplies by 2 (often before TAX for 16-bit jump tables); LSR divides unsigned by 2.'],
  ['PHA/PLA/PHP/PLP', 'Stack Push & Pull', '[SP] ↔ Reg', 'PHP/PLP saves & restores Processor Status P (including caller 8/16-bit M/X flags!).'],
  ['WAI', 'Wait for Interrupt', 'Halt CPU until NMI/IRQ', 'Cleanly sleeps CPU until next 60 Hz VBlank NMI or scanline IRQ.'],
  ['MVN / MVP', 'Hardware Block Memory Copy', 'Copy C+1 bytes srcBank:X -> dstBank:Y', 'Fast 65C816 memcpy instruction; Note: overwrites Data Bank DB with dstBank!'],
  ['$420D (MEMSEL)', 'FastROM Bus Speed Register', 'Write $01 -> 3.58 MHz', 'Enables 3.58 MHz zero-waitstate ROM reads when executing/reading in Banks $80..$FF!'],
  ['$2100 / $2105 / $212C', 'Core PPU Display Registers', 'INIDISP / BGMODE / TM', '$2100 controls Forced Blank (bit 7) & Brightness (0..15); $2105 sets BG Mode 0..7; $212C enables BG1..4 & OBJ.'],
  ['$4200 / $4210 / $4212', 'Interrupt & VBlank Status', 'NMITIMEN / RDNMI / HVBJOY', '$4200 bit 7 enables VBlank NMI, bit 0 enables Auto-Joypad read ($4218..$421F).']
];

const compImg = new Image();
compImg.onload = () => { if (screenMode === 'composite') { ctx.clearRect(0, 0, 256, 224); ctx.drawImage(compImg, 0, 0); if (recActive) recCaptureFrameFromCanvas(); } };
const sprLayerImg = new Image();
sprLayerImg.onload = () => { if (screenMode === 'sprite_only') { ctx.clearRect(0, 0, 256, 224); ctx.drawImage(sprLayerImg, 0, 0); if (recActive) recCaptureFrameFromCanvas(); } };
const sheetImg = new Image();
sheetImg.onload = () => { sctx.clearRect(0, 0, 128, 256); sctx.drawImage(sheetImg, 0, 0); };

function escapeHtml(s) {
  if (s === null || s === undefined) return '';
  return String(s).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
}

/* ================= UNIVERSAL HOVER TOOLTIP ENGINE ================= */
const richTipEl = document.getElementById('richTooltip');

function positionRichTooltip(ev) {
  if (!richTipEl || richTipEl.style.display === 'none') return;
  const pad = 14;
  const w = richTipEl.offsetWidth || 340;
  const h = richTipEl.offsetHeight || 110;
  let x = ev.clientX + pad;
  let y = ev.clientY + pad;
  if (x + w > window.innerWidth - 10) x = Math.max(8, ev.clientX - w - 10);
  if (y + h > window.innerHeight - 10) y = Math.max(8, ev.clientY - h - 10);
  richTipEl.style.left = x + 'px';
  richTipEl.style.top = y + 'px';
}

function showRichTooltip(ev, title, tag, bodyHtml, metaHtml) {
  if (!richTipEl) return;
  richTipEl.innerHTML = `
    <div class="rt-hdr">
      <span class="rt-title">${title}</span>
      ${tag ? `<span class="rt-tag">${escapeHtml(tag)}</span>` : ''}
    </div>
    <div class="rt-body">${bodyHtml}</div>
    ${metaHtml ? `<div class="rt-meta">${metaHtml}</div>` : ''}
  `;
  richTipEl.style.display = 'block';
  positionRichTooltip(ev);
}

function hideRichTooltip() {
  if (richTipEl) richTipEl.style.display = 'none';
}

document.addEventListener('mouseover', (ev) => {
  const target = ev.target.closest('[data-help-title], [data-help]');
  if (!target) return;
  const t = target.getAttribute('data-help-title') || 'Workbench Help';
  const tag = target.getAttribute('data-help-tag') || '';
  const b = target.getAttribute('data-help') || '';
  const m = target.getAttribute('data-help-meta') || '';
  showRichTooltip(ev, escapeHtml(t), tag, escapeHtml(b), escapeHtml(m));
});
document.addEventListener('mousemove', (ev) => {
  if (richTipEl && richTipEl.style.display === 'block') positionRichTooltip(ev);
});
document.addEventListener('mouseout', (ev) => {
  const fromEl = ev.target.closest('[data-help-title], [data-help]');
  if (fromEl && (!ev.relatedTarget || !fromEl.contains(ev.relatedTarget))) {
    hideRichTooltip();
  }
});

function showSymTooltip(ev, symName) {
  ev.stopPropagation();
  const s = symbolLookup[symName];
  if (!s) return;
  const writerInfo = s.last_writer_pc
    ? `Last Writer: ${s.last_writer_routine || s.last_writer_pc} (${s.write_count || 0}W / ${s.read_count || 0}R)`
    : `${s.category || 'Symbol'} • Click to inspect Reader/Writer PCs`;
  showRichTooltip(
    ev,
    escapeHtml(s.name),
    `${s.wram_hex} (${s.type})`,
    `<div style="color:var(--accent-green);font-weight:700;margin-bottom:3px;">Live: ${escapeHtml(s.formatted_value)}</div>` +
    `<div>${escapeHtml(s.description || 'Confirmed WRAM symbol.')}</div>`,
    escapeHtml(writerInfo)
  );
}

function showAsmTooltip(ev, idx) {
  ev.stopPropagation();
  const meta = (cachedDisasmRes && cachedDisasmRes.lines_meta) || [];
  const m = meta[idx];
  if (!m) return;
  const title = `${escapeHtml(m.mnem)} — ${escapeHtml(m.opcode_title || '65C816 Instruction')}`;
  const tag = `${m.addr} • ${m.bytes}`;
  let body = '';
  if (m.opcode_op) {
    body += `<div style="margin-bottom:4px;"><b style="color:var(--accent-amber);">Operation:</b> <code>${escapeHtml(m.opcode_op)}</code> &bull; <b>Flags:</b> <code>${escapeHtml(m.opcode_flags || 'None')}</code></div>`;
  }
  if (m.opcode_notes) {
    body += `<div style="margin-bottom:5px;">${escapeHtml(m.opcode_notes)}</div>`;
  }
  body += `<div style="background:var(--bg-elevated);padding:4px 6px;border-radius:4px;margin-bottom:5px;font-size:10.5px;">` +
    `<b style="color:var(--accent-cyan);">Addressing Mode:</b> ${escapeHtml(m.mode_name || m.mode_code)}<br>` +
    `<span style="color:var(--txt-muted);">${escapeHtml(m.mode_doc || '')}</span></div>`;
  body += `<div style="font-size:10.5px;line-height:1.38;">` +
    `<div><b style="color:#7ee787;">A Width (M=${m.m_bits === 8 ? 1 : 0} &rarr; ${m.m_bits}-bit):</b> ${escapeHtml(m.m_reason || '')}</div>` +
    `<div style="margin-top:2px;"><b style="color:var(--accent-teal);">X/Y Width (X=${m.x_bits === 8 ? 1 : 0} &rarr; ${m.x_bits}-bit):</b> ${escapeHtml(m.x_reason || '')}</div>` +
    `</div>`;
  const metaFoot = `Basic Block BB${m.block_id} (${m.block_span}) • ${m.cdl_executed ? '✓ Executed at runtime (CDL)' : 'Not yet executed this session'}`;
  showRichTooltip(ev, title, tag, body, escapeHtml(metaFoot));
}

/* ================= NAVIGATION, 3D STACK & PIXEL INSPECTOR ================= */
function switchTab(name) {
  for (const id of ['code', 'state', 'sprites', 'rom', 'audio']) {
    const pane = document.getElementById('tab-' + id);
    const btn = document.getElementById('tabBtn-' + id);
    if (pane) pane.classList.toggle('active', id === name);
    if (btn) btn.classList.toggle('active', id === name);
  }
}

function setCodeView(mode) {
  codeViewMode = mode;
  document.getElementById('btnViewJava').classList.toggle('active', mode === 'java');
  document.getElementById('btnViewDecomp').classList.toggle('active', mode === 'decomp');
  document.getElementById('btnViewDisasm').classList.toggle('active', mode === 'disasm');
  const leg = document.getElementById('asmStaticLegend');
  const tb = document.getElementById('asmWidthToolbar');
  if (leg) leg.style.display = mode === 'disasm' ? 'flex' : 'none';
  if (tb) tb.style.display = mode === 'disasm' ? 'flex' : 'none';
  renderActiveCodeBox();
}

function setWidthOverride(axis, val) {
  if (axis === 'm') {
    disasmMOverride = val;
    document.getElementById('btnMAuto').classList.toggle('active', val === null);
    document.getElementById('btnM8').classList.toggle('active', val === true);
    document.getElementById('btnM16').classList.toggle('active', val === false);
  } else {
    disasmXOverride = val;
    document.getElementById('btnXAuto').classList.toggle('active', val === null);
    document.getElementById('btnX8').classList.toggle('active', val === true);
    document.getElementById('btnX16').classList.toggle('active', val === false);
  }
  if (currentDisasmAddr) disassembleAt(currentDisasmAddr, true);
}

function setScreenMode(mode) {
  screenMode = mode;
  document.getElementById('btnModeComp').classList.toggle('active', mode === 'composite');
  document.getElementById('btnModeSpr').classList.toggle('active', mode === 'sprite_only');
  document.getElementById('btnMode3D').classList.toggle('active', mode === 'tilted_3d');
  document.getElementById('screenWrap').style.display = mode === 'tilted_3d' ? 'none' : 'block';
  document.getElementById('stage3DWrap').classList.toggle('active', mode === 'tilted_3d');
  document.getElementById('screenWrap').classList.toggle('checker', mode === 'sprite_only');
  if (mode === 'tilted_3d') {
    update3DTransform();
    render3DLayers(latestInspect);
    scheduleInspectRefresh(false);
  } else {
    ctx.clearRect(0, 0, 256, 224);
    if (mode === 'sprite_only' && sprLayerImg.src) ctx.drawImage(sprLayerImg, 0, 0);
    else if (compImg.src) ctx.drawImage(compImg, 0, 0);
    if (mode === 'sprite_only') scheduleInspectRefresh(true);
  }
}

function update3DTransform() {
  const tx = Number(document.getElementById('sliderTiltX').value || 50);
  const rz = Number(document.getElementById('sliderRotZ').value || -26);
  const sp = Number(document.getElementById('sliderSpreadZ').value || 34);
  document.getElementById('stack3D').style.transform = `scale(1.22) rotateX(${tx}deg) rotateZ(${rz}deg)`;
  const bg3Top = !latestInspect || !latestInspect.ppu_hw || latestInspect.ppu_hw.bg3_priority !== false;
  const order = bg3Top
    ? ['planeCol', 'planeBg2', 'planeBg1', 'planeSpr01', 'planeSpr2', 'planeSpr3', 'planeBg3']
    : ['planeCol', 'planeBg3', 'planeBg2', 'planeBg1', 'planeSpr01', 'planeSpr2', 'planeSpr3'];
  order.forEach((id, idx) => {
    const el = document.getElementById(id);
    if (el) el.style.transform = `translateZ(${(idx - 2.8) * sp}px)`;
  });
}

function reset3DView() {
  document.getElementById('sliderTiltX').value = 50;
  document.getElementById('sliderRotZ').value = -26;
  document.getElementById('sliderSpreadZ').value = 34;
  update3DTransform();
}

function render3DLayers(d) {
  if (!d) return;
  if (d.bg1_layer_png_b64) document.getElementById('img3DBg1').src = 'data:image/png;base64,' + d.bg1_layer_png_b64;
  if (d.bg2_layer_png_b64) document.getElementById('img3DBg2').src = 'data:image/png;base64,' + d.bg2_layer_png_b64;
  if (d.bg3_layer_png_b64) {
    const img3 = document.getElementById('img3DBg3');
    if (img3) img3.src = 'data:image/png;base64,' + d.bg3_layer_png_b64;
  }
  if (d.sprite_p3_png_b64) document.getElementById('img3DSpr3').src = 'data:image/png;base64,' + d.sprite_p3_png_b64;
  if (d.sprite_p2_png_b64) document.getElementById('img3DSpr2').src = 'data:image/png;base64,' + d.sprite_p2_png_b64;
  const p01 = d.sprite_p01_png_b64 || d.sprite_p1_png_b64 || d.sprite_p0_png_b64;
  if (p01) {
    document.getElementById('img3DSpr01').src = 'data:image/png;base64,' + p01;
  }
  const bg3Lbl = document.getElementById('planeBg3Label');
  if (bg3Lbl && d.ppu_hw) {
    bg3Lbl.textContent = d.ppu_hw.bg3_priority
      ? 'Z6: PPU BG3 (HUD/Text Top)'
      : 'Z1: PPU BG3 (Backdrop)';
  }
  update3DTransform();
  const mf = (d.ui_extension && d.ui_extension.manifest) || {};
  const mapBase = (d.map && (d.map.base || d.map.source)) || 'auto';
  document.getElementById('planeColLabel').textContent = mf.collision_label || `Z0: Collision Grid (${mapBase})`;

  col3dCtx.clearRect(0, 0, 256, 224);
  if (d.map && d.map.rows) {
    for (let ty = 0; ty < d.map.rows.length; ty++) {
      const rStr = d.map.rows[ty];
      const gridPart = rStr.includes(': ') ? rStr.split(': ')[1] : rStr;
      for (let tx = 0; tx < gridPart.length; tx++) {
        if (gridPart[tx] === '#') {
          col3dCtx.fillStyle = 'rgba(88,166,255,0.42)';
          col3dCtx.fillRect(tx * 8, ty * 8, 7, 7);
        }
      }
    }
  }
  const boxContainer = document.getElementById('boxes3DSpr3');
  if (boxContainer && d.sprites) {
    boxContainer.innerHTML = d.sprites.filter(sp => sp.y < 224 && sp.x > -16 && sp.x < 256).map(sp => {
      const sz = typeof sp.size === 'number' ? sp.size : 8;
      const sym = sp.src_x_sym || sp.src_x || '';
      let col = '#58a6ff';
      if (sym.includes('player') || sym.includes('hero')) col = '#3fb950';
      else if (sym.includes('enemy') || sym.includes('boss')) col = '#f85149';
      return `<div class="sprite-box-3d" onclick="inspectXref('${escapeHtml(sym.split('[')[0])}')"
        data-help-title="OAM Sprite #${sp.oam_index}"
        data-help="Size: ${sz}×${sz}px | Priority: ${sp.priority} | Palette: ${sp.palette} | Tile: ${sp.tile} | Source X: ${sym || 'OAM'}"
        style="left:${sp.x}px;top:${sp.y}px;width:${sz}px;height:${sz}px;border-color:${col};"></div>`;
    }).join('');
  }
}

function toggleHitboxOverlay() {
  showHitboxOverlay = !showHitboxOverlay;
  document.getElementById('btnOverlay').classList.toggle('active', showHitboxOverlay);
  drawHitboxOverlay();
}

function toggleTrajectoryArc() {
  showTrajectoryArc = !showTrajectoryArc;
  document.getElementById('btnTrajArc').classList.toggle('active', showTrajectoryArc);
  drawHitboxOverlay();
}

function selectObjPalette(p) {
  selectedObjPal = p;
  for (let i = 0; i < 8; i++) document.getElementById('palBtn' + i).classList.toggle('active', i === p);
  document.getElementById('objPalLabel').textContent = 'OBJ Pal ' + p;
  refreshInspect();
}

function drawHitboxOverlay() {
  octx.clearRect(0, 0, 256, 224);
  if (showTrajectoryArc && latestInspect && latestInspect.timetravel) {
    const tt = latestInspect.timetravel;
    const trail = tt.past_trail || [];
    if (trail.length > 1) {
      octx.save();
      octx.strokeStyle = 'rgba(88, 166, 255, 0.78)';
      octx.lineWidth = 1.5;
      octx.beginPath();
      trail.forEach((pt, i) => {
        const px = (Array.isArray(pt) ? pt[0] : (pt.x ?? 0)) + 8;
        const py = (Array.isArray(pt) ? pt[1] : (pt.y ?? 0)) + 8;
        if (i === 0) octx.moveTo(px, py); else octx.lineTo(px, py);
      });
      octx.stroke();
      octx.restore();
    }
    const arc = tt.predicted_arc || [];
    if (arc.length > 0) {
      octx.save();
      octx.strokeStyle = 'rgba(255, 223, 93, 0.92)';
      octx.setLineDash([2, 2]);
      octx.lineWidth = 1.4;
      octx.beginPath();
      arc.forEach((pt, i) => {
        const px = (Array.isArray(pt) ? pt[0] : (pt.x ?? 0)) + 8;
        const py = (Array.isArray(pt) ? pt[1] : (pt.y ?? 0)) + 8;
        if (i === 0) octx.moveTo(px, py); else octx.lineTo(px, py);
      });
      octx.stroke();
      octx.restore();
    }
  }
  if (showHitboxOverlay && latestInspect && latestInspect.sprites) {
    octx.font = '6px monospace';
    for (const sp of latestInspect.sprites) {
      if (sp.y >= 224) continue;
      const sz = typeof sp.size === 'number' ? sp.size : 8;
      const sym = sp.src_x_sym || sp.src_x || '';
      let color = '#58a6ff';
      if (sym.includes('player') || sym.includes('hero')) color = '#3fb950';
      else if (sym.includes('enemy') || sym.includes('boss')) color = '#f85149';
      octx.strokeStyle = color;
      octx.lineWidth = 1;
      octx.strokeRect(sp.x + 0.5, sp.y + 0.5, sz - 1, sz - 1);
      if (sym) {
        const shortSym = sym.replace('_x', '') + ` P${sp.priority ?? 3}`;
        octx.fillStyle = 'rgba(11,15,21,0.85)';
        octx.fillRect(sp.x, Math.max(0, sp.y - 7), Math.min(62, shortSym.length * 4 + 2), 7);
        octx.fillStyle = color;
        octx.fillText(shortSym, sp.x + 1, Math.max(6, sp.y - 1));
      }
    }
  }
  if (clickedCrosshair) {
    octx.strokeStyle = '#ffdf5d';
    octx.lineWidth = 1;
    octx.strokeRect((clickedCrosshair.x & ~7) + 0.5, (clickedCrosshair.y & ~7) + 0.5, 8, 8);
    octx.beginPath();
    octx.moveTo(clickedCrosshair.x - 4, clickedCrosshair.y + 0.5);
    octx.lineTo(clickedCrosshair.x + 5, clickedCrosshair.y + 0.5);
    octx.moveTo(clickedCrosshair.x + 0.5, clickedCrosshair.y - 4);
    octx.lineTo(clickedCrosshair.x + 0.5, clickedCrosshair.y + 5);
    octx.stroke();
  }
}

canvas.addEventListener('click', async (ev) => {
  if (typeof playModeActive !== 'undefined' && playModeActive) {
    ensurePlayAudioContext();
    if (!playRunning) toggleLivePlay();
    return;
  }
  const rect = canvas.getBoundingClientRect();
  const x = Math.max(0, Math.min(255, Math.floor((ev.clientX - rect.left) * (256 / rect.width))));
  const y = Math.max(0, Math.min(223, Math.floor((ev.clientY - rect.top) * (224 / rect.height))));
  clickedCrosshair = { x, y };
  drawHitboxOverlay();
  const r = await fetchApi(`/api/inspect?x=${x}&y=${y}`);
  renderClickInspection(await r.json());
});

function renderClickInspection(pt) {
  const el = document.getElementById('clickInspectCard');
  if (!pt || pt.x === undefined) return;
  const sps = (pt.hit_sprites || []).map(sp => {
    const sym = sp.symbol_x || sp.src_x || 'unmapped';
    const wrt = sp.writer_pc ? `<a href="#" onclick="disassembleAt('${sp.writer_pc}');return false;" class="fn-ref">${escapeHtml(sp.writer_routine || sp.writer_pc)}</a>` : '-';
    return `<b style="color:var(--accent-green);">OAM #${sp.oam_index}</b> (Tile <code>${sp.tile}</code>, <a href="#" onclick="inspectXref('${escapeHtml(sym.split('[')[0])}');return false;" class="sym-ref">${escapeHtml(sym)}</a>, writer: ${wrt})`;
  }).join(' | ') || '<span style="color:var(--txt-muted);">None</span>';
  const bg = pt.bg_tiles || {};
  const col = pt.collision_cell
    ? `<code>${pt.collision_cell.value_hex}</code> @ <code>${pt.collision_cell.wram_address}</code>` +
      (pt.collision_cell.writer_pc ? ` (writer: <a href="#" onclick="disassembleAt('${pt.collision_cell.writer_pc}');return false;" class="fn-ref">${escapeHtml(pt.collision_cell.writer_routine || pt.collision_cell.writer_pc)}</a>)` : '')
    : 'N/A';
  el.innerHTML = `<div style="display:flex;justify-content:space-between;flex-wrap:wrap;gap:6px;margin-bottom:4px;">
      <span><b>Pixel:</b> <code>(${pt.x}, ${pt.y})</code> &bull; <b>8&times;8 Tile:</b> <code>(${pt.tx}, ${pt.ty})</code> &bull; <span style="display:inline-block;width:10px;height:10px;background:${pt.pixel_hex};border:1px solid #fff;vertical-align:middle;"></span> <code>${pt.pixel_hex}</code></span>
      <span><b>BG1:</b> <code>${bg.bg1_tile_id || '-'}</code> (Pal ${bg.bg1_palette ?? 0}) &bull; <b>BG2:</b> <code>${bg.bg2_tile_id || '-'}</code></span>
    </div>
    <div><b>Sprites Hit:</b> ${sps} &bull; <b>WRAM Collision:</b> ${col}</div>`;
}

/* ================= MASTER INSPECT SYNC & BOOT VECTOR BAR ================= */
function scheduleInspectRefresh(preferFast = false) {
  const minInterval = (screenMode === 'tilted_3d' || screenMode === 'sprite_only') ? 180 : 380;
  const now = performance.now();
  const elapsed = now - lastInspectFetchMs;

  if (inspectInFlight) {
    if (preferFast) inspectPendingFast = true;
    else inspectPendingFull = true;
    return;
  }

  if (elapsed >= minInterval) {
    if (inspectTrailingTimer) {
      clearTimeout(inspectTrailingTimer);
      inspectTrailingTimer = null;
    }
    refreshInspect(preferFast && latestInspect !== null);
  } else {
    if (!preferFast) inspectPendingFull = true;
    else inspectPendingFast = true;
    if (!inspectTrailingTimer) {
      inspectTrailingTimer = setTimeout(() => {
        inspectTrailingTimer = null;
        // Always perform a FULL sync on the trailing edge so ROM Map, Sprites, and 3D Stack settle 100%!
        inspectPendingFull = false;
        inspectPendingFast = false;
        refreshInspect(false);
      }, Math.max(30, minInterval - elapsed));
    }
  }
}

async function refreshInspect(fastOnly = false) {
  if (inspectInFlight) {
    if (fastOnly) inspectPendingFast = true;
    else inspectPendingFull = true;
    return;
  }
  inspectInFlight = true;
  lastInspectFetchMs = performance.now();
  try {
    const url = '/api/inspect?palette=' + selectedObjPal + (fastOnly ? '&fast=1' : '');
    const r = await fetchApi(url);
    const incoming = await r.json();
    // Preserve cached heavy fields (rom_map, functions, structs, assets, cart_boot, cgram_palettes, vram sheet) when fastOnly=true
    const d = (fastOnly && latestInspect) ? Object.assign({}, latestInspect, incoming) : incoming;
    if (fastOnly && latestInspect && Array.isArray(latestInspect.sprites) && Array.isArray(d.sprites)) {
      const prevThumbByOam = {};
      for (const sp of latestInspect.sprites) {
        if (sp.thumb_png_b64) prevThumbByOam[sp.oam_index + ':' + sp.tile + ':' + sp.palette] = sp.thumb_png_b64;
      }
      for (const sp of d.sprites) {
        const k = sp.oam_index + ':' + sp.tile + ':' + sp.palette;
        if (!sp.thumb_png_b64 && prevThumbByOam[k]) sp.thumb_png_b64 = prevThumbByOam[k];
      }
    }
    latestInspect = d;

    symbolLookup = {};
    for (const sm of (d.symbols_meta || [])) symbolLookup[sm.name] = sm;
    routineLookupByName = {};
    for (const fn of ((d.functions && d.functions.functions) || [])) {
      if (fn.name) routineLookupByName[fn.name] = fn;
    }

    if (d.frame !== undefined) document.getElementById('frameBadge').textContent = 'frame: ' + d.frame;
    document.getElementById('activeSlotBadge').textContent = 'branch: ' + (d.active_slot || 'live');
    if (d.frame_png_b64 && !(typeof playModeActive !== 'undefined' && playModeActive && playStreamConnected)) {
    compImg.src = 'data:image/png;base64,' + d.frame_png_b64;
  }
    if (d.sprite_layer_png_b64) sprLayerImg.src = 'data:image/png;base64,' + d.sprite_layer_png_b64;
    if (d.vram_obj_sheet_png_b64) sheetImg.src = 'data:image/png;base64,' + d.vram_obj_sheet_png_b64;

    if (!fastOnly && d.cart_boot) renderBootAndVectors(d.cart_boot);
    renderPpuHardwareStrip(d.ppu_hw);
    renderSaveStateTree(d.saved_slots || [], d.active_slot);
    renderTimeTravelBar(d.timetravel);
    renderDynamicHudAndController(d);
    renderCpuBanner(d.cpu);
    drawHitboxOverlay();
    if (screenMode === 'tilted_3d') render3DLayers(d);
    renderMapGrid(d.map);
    if (!fastOnly) {
      renderSpritesTab(d);
      renderRomMapTab(d.rom_map);
      renderCodeTab(d.functions, d.assets);
    }
    renderStateTabFromCache();
    renderAudioTab(d.audio_dsp);

    if (!initialCodeLoaded && !fastOnly) {
      initialCodeLoaded = true;
      const mf = (d.ui_extension && d.ui_extension.manifest) || {};
      const fns = (d.functions && d.functions.functions) || [];
      const annotatedFn = fns.find(f => f.has_java) || fns[0];
      const bootPc = d.cart_boot && (d.cart_boot.boot_entry_pc || (d.cart_boot.vectors && d.cart_boot.vectors[0] && d.cart_boot.vectors[0].raw_target));
      const startTarget = mf.default_routine || (annotatedFn && annotatedFn.entry) || bootPc || (d.cpu && d.cpu.pc) || '00:8000';
      disassembleAt(startTarget, true);
    } else if (document.getElementById('chkFollowPc').checked && d.cpu && d.cpu.pc) {
      disassembleAt(d.cpu.enclosing_entry || d.cpu.pc, true);
    } else if (!fastOnly && (cachedDecompRes || cachedDisasmRes)) {
      renderActiveCodeBox();
    }
  } catch (e) {
    console.error(e);
  } finally {
    inspectInFlight = false;
    if (inspectPendingFull || inspectPendingFast) {
      const needFull = inspectPendingFull;
      inspectPendingFull = false;
      inspectPendingFast = false;
      scheduleInspectRefresh(!needFull);
    }
  }
}

function renderBootAndVectors(cb) {
  if (!cb) return;
  const titleBadge = document.getElementById('cartTitleBadge');
  const romKb = cb.rom_size_bytes ? (cb.rom_size_bytes / 1024).toFixed(0) + ' KB' : '';
  titleBadge.textContent = `${cb.title || 'SNES ROM'} • ${cb.mapper || ''} ${romKb}`;
  titleBadge.setAttribute('data-help-title', `Cartridge Header: ${cb.title || 'SNES ROM'}`);
  titleBadge.setAttribute('data-help-tag', `${cb.mapper} • ${cb.region || 'NTSC'}`);
  titleBadge.setAttribute('data-help',
    `Header at ROM ${cb.header_rom_offset} (SNES ${cb.header_snes_span}) | CPU Clock: ${cb.cpu_clock_mhz} | SRAM: ${cb.sram_size_bytes || 0} B | Checksum: ${cb.checksum_hex} (${cb.checksum_valid ? 'VALID' : 'MISMATCH'}) | CRC32: ${cb.crc32}`);

  const vecs = cb.vectors || [];
  const keyVecs = vecs.slice(0, 3); // RESET, Native NMI, Native IRQ
  const leftBox = document.getElementById('bootVectorsLeft');
  leftBox.innerHTML = `<b style="color:var(--accent-amber);font-size:11px;" data-help-title="Where the SNES Enters the ROM" data-help="Hardware interrupt vectors in Bank $00 ($FFE4..$FFFF) define the exact entry addresses for Power-On RESET, 60 Hz VBlank NMI, and H/V Scanline Timer IRQ. Sylph automatically traces Bank $00 JML/JMP trampolines to show the real FastROM/HiROM entry routine!">⚡ SNES Boot &amp; Vectors:</b>` +
    keyVecs.map(v => {
      const jumped = v.effective_target && v.effective_target !== v.raw_target
        ? `<code>${v.raw_target}</code> &rarr; <code style="color:var(--accent-cyan);font-weight:700;">${v.effective_target}</code>`
        : `<code style="color:var(--accent-cyan);font-weight:700;">${v.raw_target}</code>`;
      const rtSpan = v.routine_name ? ` <span style="color:var(--accent-green);">(${escapeHtml(v.routine_name)})</span>` : '';
      return `<span class="vec-chip ${v.executed ? 'exec' : ''}" onclick="disassembleAt('${v.effective_target || v.raw_target}')"
        data-help-title="${escapeHtml(v.name)} Vector [${v.vector_address}]"
        data-help-tag="${v.cpu_mode}"
        data-help="Boot/Entry Trace: ${escapeHtml(v.chain_summary)}"
        data-help-meta="Click to disassemble ${v.effective_target} • Raw Vector @ ${v.vector_address} = ${v.raw_target}">
        <b style="color:var(--txt-primary);">${escapeHtml(v.name)}:</b> ${jumped}${rtSpan}
      </span>`;
    }).join('') +
    (vecs[0] ? `<button class="btn sm" onclick="disassembleAt('${vecs[0].raw_target}')" data-help-title="Inspect Raw Power-On RESET Stub (${vecs[0].raw_target})" data-help="Disassembles the exact first instruction executed at power-on in 8-bit 6502 Emulation Mode (SEI, CLC+XCE, FastROM $420D init).">🔍 Raw RESET (${vecs[0].raw_target})</button>` : '');

  document.getElementById('bootCartMetaRight').innerHTML = `
    <span class="badge ${cb.fastrom_active ? 'green' : ''}" data-help-title="CPU Memory Speed ($420D MEMSEL)" data-help="FastROM cartridges set $420D=1 and jump to Banks $80..$FF via JML to run at 3.58 MHz instead of 2.68 MHz.">${escapeHtml(cb.cpu_clock_mhz || '')}</span>
    <span class="badge" onclick="switchTab('rom')" style="cursor:pointer;" data-help-title="View All 7 Hardware Vectors" data-help="Click to open Tab 4 (Boot Vectors &amp; ROM Map) showing COP, BRK, ABORT, Native &amp; Emulation vectors.">All Vectors &rarr;</span>
  `;

  const tbody = document.getElementById('vectorTableRows');
  if (tbody) {
    tbody.innerHTML = vecs.map(v => `
      <tr>
        <td><b>${escapeHtml(v.name)}</b></td>
        <td><span class="pill" style="background:var(--bg-elevated);color:var(--txt-secondary);">${escapeHtml(v.cpu_mode)}</span></td>
        <td><code>$${v.vector_address}</code></td>
        <td><a href="#" onclick="disassembleAt('${v.raw_target}');return false;" class="fn-ref">${v.raw_target}</a></td>
        <td style="font-size:10.5px;"><code>${escapeHtml(v.chain_summary)}</code></td>
        <td>${v.executed ? '<span class="pill" style="background:hsla(140,56%,38%,0.25);color:#7ee787;">✓ EXECUTED</span>' : '<span style="color:var(--txt-muted);">Idle</span>'}</td>
        <td><button class="btn sm" onclick="disassembleAt('${v.effective_target || v.raw_target}')">Disassemble</button></td>
      </tr>
    `).join('');
  }
}

function renderPpuHardwareStrip(hw) {
  const el = document.getElementById('ppuHwStrip');
  if (!el || !hw) return;
  const bgs = (hw.bg_layers || []).filter(b => b.bpp > 0).map(b =>
    `<span class="badge ${b.main_enabled ? 'blue' : ''}"
      data-help-title="PPU ${b.layer} (${b.bpp}bpp, ${b.tile_size} tiles)"
      data-help="Main Screen: ${b.main_enabled ? 'ENABLED' : 'OFF'} | Sub Screen: ${b.sub_enabled ? 'ENABLED' : 'OFF'} | Tile Chr Base: VRAM ${b.tile_vram} | Tilemap Base: VRAM ${b.map_vram} | Hardware Scroll: (${b.h_scroll}, ${b.v_scroll})">
      ${b.layer}:${b.main_enabled ? 'ON' : 'off'} (${b.h_scroll},${b.v_scroll})
    </span>`
  ).join('');
  el.innerHTML = `
    <b style="color:var(--txt-secondary);" data-help-title="Live SNES PPU Registers ($2100..$212C)" data-help="Real-time hardware video state independent of game WRAM symbols.">📺 PPU:</b>
    <span class="badge" data-help-title="PPU BGMODE ($2105)" data-help="SNES Background Mode ${hw.bg_mode} (BG3 high-priority HUD bit: ${hw.bg3_priority ? 'ON' : 'OFF'}).">Mode ${hw.bg_mode}</span>
    <span class="badge" data-help-title="INIDISP ($2100)" data-help="${hw.forced_blank ? 'Forced Blank ACTIVE (screen black, VRAM unlocked for DMA)' : 'Active Display, Brightness ' + hw.brightness + '/15'}.">${hw.forced_blank ? 'BLANKED' : 'Bright ' + hw.brightness + '/15'}</span>
    <span class="badge" data-help-title="OBSEL ($2101) Sprite Sizes" data-help="Hardware OAM sprite dimensions: ${hw.obj_sizes} | Chr Bases: ${hw.obj_vram_base1} / ${hw.obj_vram_base2}.">OBJ ${escapeHtml(hw.obj_sizes)}</span>
    ${bgs}
  `;
}

/* ================= GAME-AGNOSTIC + UI PROTOCOL (`ui/workbench.json`) ENGINE ================= */
function renderDynamicHudAndController(d) {
  const obs = (d && d.observation) || {};
  const syms = obs.symbols || {};
  const uiExt = (d && d.ui_extension) || {};
  const mf = (uiExt.has_manifest && uiExt.manifest) ? uiExt.manifest : null;
  const enumsMap = (d && d.enums) || {};

  // 1. Update Subtitle & Joypad Button Hover Bindings
  const subEl = document.getElementById('gameSubtitleBanner');
  if (mf && mf.subtitle) subEl.textContent = mf.subtitle;

  const padBindings = (mf && mf.joypad_bindings) || {};
  for (const [btn, hwDesc] of Object.entries(PAD_HW_HELP)) {
    const svgBtn = document.getElementById('padBtn-' + btn);
    if (svgBtn) {
      const gameAct = padBindings[btn];
      svgBtn.setAttribute('data-help-title', `SNES ${btn} Button${gameAct ? ' — ' + gameAct : ''}`);
      svgBtn.setAttribute('data-help', (gameAct ? `Game Action: ${gameAct} • ` : '') + hwDesc + ' Click to step!');
    }
  }

  // 2. Render Quick-Action Macro Buttons (Protocol or Generic)
  const qaBar = document.getElementById('pluginQuickActionsBar');
  const memLabBar = document.getElementById('memoryQuickLabBar');
  const qActions = (mf && Array.isArray(mf.quick_actions)) ? mf.quick_actions : [];
  if (qActions.length) {
    const btnsHtml = qActions.map((qa, idx) =>
      `<button class="btn sm ${idx === 0 ? 'teal' : ''}" onclick="runManifestQuickAction(${idx})"
        data-help-title="${escapeHtml(qa.label)}"
        data-help="${escapeHtml(qa.help || 'Executes declarative game UI macro.')}">${escapeHtml(qa.icon ? qa.icon + ' ' + qa.label : qa.label)}</button>`
    ).join('');
    qaBar.innerHTML = btnsHtml.slice(0, 1800);
    memLabBar.innerHTML = `<span style="font-weight:700;color:var(--accent-teal);">🧪 ${escapeHtml(mf.title || 'Game')} What-If Mods:</span>` + btnsHtml;
  } else {
    qaBar.innerHTML = '';
    const autoFreezeSyms = (d.symbols_meta || []).filter(s =>
      s.role === 'hud_stat' || s.role === 'physics_const' || s.role === 'combat_stat'
    ).slice(0, 5);
    memLabBar.innerHTML = `<span style="font-weight:700;color:var(--accent-teal);">🧪 Quick Symbol Lock:</span>` +
      (autoFreezeSyms.length
        ? autoFreezeSyms.map(s => `<button class="btn sm" onclick="toggleFreezeSymbol('${escapeHtml(s.name)}', ${Boolean(s.is_frozen)}, ${s.current_value ?? 0})"
            data-help-title="${s.is_frozen ? 'Unfreeze' : 'Freeze'} ${escapeHtml(s.name)} (${escapeHtml(s.wram_hex)})"
            data-help="${escapeHtml(s.description || '')}">${s.is_frozen ? '🔓' : '🔒'} ${escapeHtml(s.name)}=${s.current_value ?? 0}</button>`).join('')
        : `<span style="color:var(--txt-muted);font-size:11px;">Use Poke/🔒 on any symbol card below, or configure presets in 🧩 Game UI Plugin.</span>`);
  }

  // 3. Render HUD Strip: Protocol Widgets -> Discovered KB Symbols -> Hardware Telemetry Fallback
  const hudStrip = document.getElementById('dynamicHudStrip');
  const hudLbl = document.getElementById('hudSectionLabel');
  if (mf && Array.isArray(mf.hud_widgets) && mf.hud_widgets.length > 0) {
    hudLbl.textContent = `${mf.title || 'Game'} Live HUD (${mf.hud_widgets.length} Protocol Widgets)`;
    hudStrip.innerHTML = mf.hud_widgets.map(w => renderProtocolHudWidget(w, syms, enumsMap)).join('');
  } else {
    const statSyms = (d.symbols_meta || []).filter(s =>
      ['hud_stat', 'progression', 'combat_stat', 'player_state'].includes(s.role) && typeof s.current_value === 'number'
    ).slice(0, 4);
    if (statSyms.length > 0) {
      hudLbl.textContent = 'Discovered KB Game State';
      hudStrip.innerHTML = statSyms.map(s => `
        <div class="hud-pill" onclick="inspectXref('${escapeHtml(s.name)}')" style="cursor:pointer;"
          data-help-title="${escapeHtml(s.name)} (${escapeHtml(s.wram_hex)})"
          data-help="${escapeHtml(s.description || 'Click to inspect 65C816 Reader/Writer PCs.')}">
          <div class="hud-top"><span class="hud-lbl">${escapeHtml(s.name)}</span><code style="font-size:9.5px;color:var(--txt-muted);">${escapeHtml(s.wram_hex)}</code></div>
          <div class="hud-val">${escapeHtml(s.formatted_value)}</div>
        </div>
      `).join('');
    } else {
      hudLbl.textContent = 'Hardware Frame Telemetry (No Game Symbols Mapped Yet)';
      const sprCount = (d.sprites || []).filter(sp => sp.y < 224).length;
      const activeVoices = ((d.audio_dsp && d.audio_dsp.voices) || []).filter(v => v.active).length;
      const fnCount = (d.functions && d.functions.total_discovered_functions) || 0;
      const covPct = (d.rom_map && d.rom_map.coverage && d.rom_map.coverage.active_coverage_pct) || 0;
      hudStrip.innerHTML = `
        <div class="hud-pill" data-help-title="Visible OAM Hardware Sprites" data-help="Count of active sprites currently on screen (Y < 224)."><span class="hud-lbl">Visible Sprites</span><span class="hud-val">${sprCount} / 128</span></div>
        <div class="hud-pill" data-help-title="Discovered 65C816 Subroutines" data-help="Unique JSR/JSL subroutine entry points profiled so far."><span class="hud-lbl">Subroutines</span><span class="hud-val">${fnCount}</span></div>
        <div class="hud-pill" data-help-title="Active ROM Coverage" data-help="Percentage of non-padding ROM classified as Code, Graphics, Audio, or Data."><span class="hud-lbl">ROM Mapped</span><span class="hud-val">${covPct}%</span></div>
        <div class="hud-pill" data-help-title="Active S-DSP Audio Voices" data-help="Count of BRR audio channels currently playing sound."><span class="hud-lbl">S-DSP Voices</span><span class="hud-val">${activeVoices} / 8</span></div>
      `;
    }
  }

  // 4. Render Motion / Vector Radar (Protocol Radar -> Generic KB Pos/Vel -> Hardware BG1 Scroll)
  renderAdaptiveRadar(d, syms, mf);

  // 5. Highlight Pressed SNES Controller Buttons
  const activeBtns = new Set(obs.p1_held || []);
  for (const btn of ['Up', 'Down', 'Left', 'Right', 'A', 'B', 'X', 'Y', 'L', 'R', 'Start', 'Select']) {
    const el = document.getElementById('padBtn-' + btn);
    if (el) el.classList.toggle('pressed', activeBtns.has(btn));
  }
}

function renderProtocolHudWidget(w, syms, enumsMap) {
  const val = Number(syms[w.symbol] ?? 0);
  const sm = symbolLookup[w.symbol] || {};
  const helpTitle = `${w.label} (${sm.wram_hex || w.symbol})`;
  const helpBody = w.help || sm.description || 'Game-specific UI widget defined in ui/workbench.json.';

  if (w.kind === 'gauge') {
    const min = Number(w.min ?? 0);
    const max = Math.max(min + 1, Number(w.max ?? 100));
    const pct = Math.max(0, Math.min(100, ((val - min) * 100) / (max - min)));
    const alertActive = w.alert_symbol && Number(syms[w.alert_symbol] ?? 0) !== 0;
    const barCol = alertActive ? 'var(--accent-amber)' : (pct < 20 ? 'var(--accent-red)' : 'var(--accent-green)');
    const badgeTxt = alertActive && w.alert_label ? ` <span class="pill" style="background:var(--accent-amber);color:#000;">${escapeHtml(w.alert_label)}</span>` : '';
    return `<div class="hud-pill" onclick="inspectXref('${escapeHtml(w.symbol)}')" style="cursor:pointer;${alertActive ? 'border-color:var(--accent-amber);' : ''}"
      data-help-title="${escapeHtml(helpTitle)}" data-help="${escapeHtml(helpBody)}">
      <div class="hud-top"><span class="hud-lbl">${escapeHtml((w.icon ? w.icon + ' ' : '') + w.label)}</span>${badgeTxt}</div>
      <div class="hud-val">${val} / ${max}${w.unit ? ' ' + escapeHtml(w.unit) : ''}</div>
      <div class="hud-bar-bg"><div class="hud-bar-fill" style="width:${pct.toFixed(1)}%;background:${barCol};"></div></div>
    </div>`;
  }

  if (w.kind === 'bitflags' && Array.isArray(w.flags)) {
    const activeTags = w.flags.filter(f => (val & Number(f.mask)) !== 0)
      .map(f => `<span class="pill" style="background:${f.color || 'var(--bg-elevated)'};color:#fff;margin-right:2px;">${escapeHtml(f.label)}</span>`).join('');
    return `<div class="hud-pill" onclick="inspectXref('${escapeHtml(w.symbol)}')" style="cursor:pointer;"
      data-help-title="${escapeHtml(helpTitle)}" data-help="${escapeHtml(helpBody)}">
      <div class="hud-top"><span class="hud-lbl">${escapeHtml((w.icon ? w.icon + ' ' : '') + w.label)}</span><code style="font-size:10px;color:var(--txt-muted);">0x${(val & 0xFF).toString(16).toUpperCase().padStart(2, '0')}</code></div>
      <div class="hud-val" style="font-size:10.5px;">${activeTags || `<span style="color:var(--txt-muted);">${escapeHtml(w.empty_label || 'Normal')}</span>`}</div>
    </div>`;
  }

  let disp = sm.formatted_value || String(val);
  if (w.enum && enumsMap[w.enum] && enumsMap[w.enum][String(val)] !== undefined) {
    disp = `${enumsMap[w.enum][String(val)]} (${val})`;
  } else if (w.sub_symbol && syms[w.sub_symbol] !== undefined) {
    disp = `${val} ${w.sub_prefix || '•'} ${syms[w.sub_symbol]}${w.sub_suffix || ''}`;
  }
  return `<div class="hud-pill" onclick="inspectXref('${escapeHtml(w.symbol)}')" style="cursor:pointer;"
    data-help-title="${escapeHtml(helpTitle)}" data-help="${escapeHtml(helpBody)}">
    <div class="hud-top"><span class="hud-lbl">${escapeHtml((w.icon ? w.icon + ' ' : '') + w.label)}</span></div>
    <div class="hud-val">${escapeHtml(disp)}</div>
  </div>`;
}

function renderAdaptiveRadar(d, syms, mf) {
  const rCfg = (mf && mf.radar) || {};
  const xSym = rCfg.x_symbol || (syms.player_world_x !== undefined ? 'player_world_x' : (syms.player_x !== undefined ? 'player_x' : null));
  const ySym = rCfg.y_symbol || (syms.player_world_y !== undefined ? 'player_world_y' : (syms.player_y !== undefined ? 'player_y' : null));
  const vxSym = rCfg.vx_symbol || (syms.player_vx !== undefined ? 'player_vx' : null);
  const vySym = rCfg.vy_symbol || (syms.player_vy !== undefined ? 'player_vy' : null);

  const vLine = document.getElementById('velVectorLine');
  const vTip = document.getElementById('velVectorTip');
  const gb = document.getElementById('groundStateBadge');
  const box = document.getElementById('radarReadoutBox');

  if (xSym && ySym) {
    document.getElementById('radarTitleTxt').textContent = rCfg.title || 'Player Motion & Vector Radar';
    const px = Number(syms[xSym] ?? 0);
    const py = Number(syms[ySym] ?? 0);
    const vx = vxSym ? Number(syms[vxSym] ?? 0) : 0;
    const vy = vySym ? Number(syms[vySym] ?? 0) : 0;
    const vxScale = Number(rCfg.vx_scale || ((symbolLookup[vxSym] && (symbolLookup[vxSym].unit || '').includes('8.8')) ? 768 : 128));
    const vyScale = Number(rCfg.vy_scale || ((symbolLookup[vySym] && (symbolLookup[vySym].unit || '').includes('8.8')) ? 768 : 256));

    const endX = Math.max(8, Math.min(80, 44 + (vx / vxScale) * 32));
    const endY = Math.max(8, Math.min(80, 44 + (vy / vyScale) * 32));
    vLine.setAttribute('x2', endX); vLine.setAttribute('y2', endY);
    vTip.setAttribute('cx', endX); vTip.setAttribute('cy', endY);

    let grounded = null;
    if (rCfg.ground_symbol && syms[rCfg.ground_symbol] !== undefined) {
      const gv = Number(syms[rCfg.ground_symbol]);
      grounded = rCfg.ground_when_zero ? (gv === 0) : (gv !== 0);
    } else if (syms.on_ground !== undefined) {
      grounded = Number(syms.on_ground) !== 0;
    } else if (syms.player_vertical_state !== undefined) {
      grounded = Number(syms.player_vertical_state) === 0;
    }
    if (grounded !== null) {
      gb.textContent = grounded ? 'GROUNDED' : (vy < 0 ? 'RISING ▲' : 'AIRBORNE ▼');
      gb.style.background = grounded ? 'var(--accent-green)' : (vy < 0 ? 'var(--accent-blue)' : 'var(--accent-amber)');
      gb.style.color = '#061209';
    }

    let meterHtml = '';
    if (rCfg.meter_symbol && syms[rCfg.meter_symbol] !== undefined) {
      const mv = Number(syms[rCfg.meter_symbol] ?? 0);
      const mmax = Math.max(1, Number(rCfg.meter_max || 6));
      let cells = '';
      for (let i = 0; i < mmax; i++) {
        cells += `<div style="height:6px;background:${i < mv ? 'var(--accent-amber)' : 'var(--bg-elevated)'};border-radius:1px;"></div>`;
      }
      meterHtml = `<div style="margin-top:4px;font-size:9.5px;color:var(--txt-muted);">${escapeHtml(rCfg.meter_label || rCfg.meter_symbol)} (${mv}/${mmax}):</div>
        <div style="display:grid;grid-template-columns:repeat(${mmax},1fr);gap:2px;margin-top:2px;">${cells}</div>`;
    }
    box.innerHTML = `
      <div>Pos: <code style="color:var(--accent-cyan);">(${px}, ${py}) px</code></div>
      <div>Vel: <code style="color:var(--accent-green);">vx:${vx >= 0 ? '+' + vx : vx}, vy:${vy >= 0 ? '+' + vy : vy}</code></div>
      ${meterHtml}
    `;
  } else {
    document.getElementById('radarTitleTxt').textContent = 'PPU Scroll & OAM Radar';
    const bg1 = (d.ppu_hw && d.ppu_hw.bg_layers && d.ppu_hw.bg_layers[0]) || { h_scroll: 0, v_scroll: 0 };
    gb.textContent = 'PPU SCROLL';
    gb.style.background = 'var(--bg-elevated)';
    gb.style.color = 'var(--txt-secondary)';
    vLine.setAttribute('x2', 44); vLine.setAttribute('y2', 44);
    vTip.setAttribute('cx', 44); vTip.setAttribute('cy', 44);
    box.innerHTML = `
      <div>BG1 Scroll: <code style="color:var(--accent-cyan);">(${bg1.h_scroll}, ${bg1.v_scroll})</code></div>
      <div style="color:var(--txt-muted);font-size:10px;margin-top:4px;">Annotate <code>player_x</code> / <code>player_vx</code> in Memory tab to track actor vectors.</div>
    `;
  }
}

async function runManifestQuickAction(idx) {
  const mf = (latestInspect && latestInspect.ui_extension && latestInspect.ui_extension.manifest) || {};
  const qa = (mf.quick_actions || [])[idx];
  if (!qa || !Array.isArray(qa.ops)) return;
  for (const op of qa.ops) {
    if (op.type === 'poke') {
      await fetchApi('/api/tool', { method: 'POST', body: JSON.stringify({ tool: 'sylph_poke', args: { op: 'poke', symbol: op.symbol, value: Number(op.value) } }) });
    } else if (op.type === 'freeze') {
      await fetchApi('/api/tool', { method: 'POST', body: JSON.stringify({ tool: 'sylph_poke', args: { op: 'freeze', symbol: op.symbol, value: Number(op.value) } }) });
    } else if (op.type === 'step') {
      document.getElementById('timelineInput').value = op.timeline;
      await fetchApi('/api/tool', { method: 'POST', body: JSON.stringify({ tool: 'sylph_step', args: { timeline: op.timeline, pace_ms: 8 } }) });
    }
  }
  refreshInspect();
}

/* ================= SAVE STATE TREE, DIFF & TIME-TRAVEL ================= */
function toggleStateTreePanel() {
  const el = document.getElementById('stateTreeContainer');
  el.style.display = el.style.display === 'none' ? 'block' : 'none';
}

function renderSaveStateTree(slots, activeSlot) {
  document.getElementById('slotCountLabel').textContent = slots.length;
  const sel = document.getElementById('parentSlotSelect');
  const prevParent = sel.value;
  sel.innerHTML = `<option value="">Branch from Active (${escapeHtml(activeSlot || 'root')})</option><option value="">-- Top-Level Root --</option>` +
    slots.map(s => `<option value="${escapeHtml(s.slot)}">${escapeHtml(s.slot)} — ${escapeHtml(s.title || s.slot)}</option>`).join('');
  if (prevParent) sel.value = prevParent;

  const selA = document.getElementById('diffSlotASelect');
  const selB = document.getElementById('diffSlotBSelect');
  if (selA && selB && slots.length) {
    const prevA = selA.value, prevB = selB.value;
    const opts = slots.map(s => `<option value="${escapeHtml(s.slot)}">${escapeHtml(s.slot)} (f:${s.frame})</option>`).join('');
    selA.innerHTML = opts; selB.innerHTML = opts;
    selA.value = (prevA && slots.some(s => s.slot === prevA)) ? prevA : slots[0].slot;
    selB.value = (prevB && slots.some(s => s.slot === prevB)) ? prevB : slots[Math.max(0, slots.length - 1)].slot;
  }

  const container = document.getElementById('stateTreeContainer');
  if (!slots || !slots.length) {
    container.innerHTML = '<div style="color:var(--txt-muted);padding:6px;">No save states yet. Enter a slot_id above and click + Save.</div>';
    return;
  }
  const byName = {}, childrenMap = { '': [] };
  slots.forEach(s => { byName[s.slot] = s; childrenMap[s.slot] = []; });
  slots.forEach(s => {
    const p = (s.parent_slot && byName[s.parent_slot] && s.parent_slot !== s.slot) ? s.parent_slot : '';
    childrenMap[p].push(s);
  });

  const rows = [];
  function walk(parentKey, depth) {
    const kids = childrenMap[parentKey] || [];
    kids.forEach((node, idx) => {
      const isLast = idx === kids.length - 1;
      const branchChar = depth === 0 ? '●' : (isLast ? '└─▸' : '├─▸');
      const isActive = node.is_active || node.slot === activeSlot;
      const tagsHtml = (node.tags || '').split(',').filter(Boolean).map(t =>
        `<span class="pill" style="background:var(--bg-elevated);color:var(--txt-muted);border:1px solid var(--border-subtle);">${escapeHtml(t.trim())}</span>`
      ).join(' ');
      rows.push(`
        <div class="tree-node ${isActive ? 'active-slot' : ''}" style="margin-left:${depth * 20}px;">
          <div style="min-width:0;flex:1;">
            <div style="display:flex;align-items:center;gap:6px;flex-wrap:wrap;">
              <span class="tree-branch-guide">${branchChar}</span>
              <span class="tree-title">${escapeHtml(node.title || node.slot)}</span>
              <code class="tree-slot-id">${escapeHtml(node.slot)}</code>
              <span class="badge" style="padding:1px 6px;font-size:10px;">f:${node.frame}</span>
              ${isActive ? '<span class="pill" style="background:var(--accent-green);color:#041307;">● ACTIVE</span>' : ''}
              ${tagsHtml}
            </div>
            ${node.description ? `<div class="tree-desc">${escapeHtml(node.description)}</div>` : ''}
            ${node.summary_stats ? `<div class="tree-stats">${escapeHtml(node.summary_stats)}</div>` : ''}
          </div>
          <div style="display:flex;gap:4px;flex-shrink:0;">
            <button class="btn sm active" onclick="loadSlotFromUi('${escapeHtml(node.slot)}')" data-help-title="Load Checkpoint ${escapeHtml(node.slot)}" data-help="Restores emulator CPU, WRAM, VRAM, and SPC700 audio to Frame ${node.frame}.">▶ Load</button>
            <button class="btn sm" onclick="prepareBranchFromSlot('${escapeHtml(node.slot)}')" data-help-title="Branch New Run From Here" data-help="Loads this state and sets it as the parent for your next save.">⑂ Branch</button>
            <button class="btn sm" onclick="prefillEditSlot('${escapeHtml(node.slot)}')" data-help-title="Edit Checkpoint Metadata" data-help="Updates title or notes in states/state_tree.toml.">✎</button>
          </div>
        </div>
      `);
      walk(node.slot, depth + 1);
    });
  }
  walk('', 0);
  container.innerHTML = rows.join('');
}

async function loadSlotFromUi(slotName) {
  await fetchApi('/api/tool', { method: 'POST', body: JSON.stringify({ tool: 'sylph_state', args: { op: 'load', slot: slotName } }) });
  refreshInspect();
}

async function prepareBranchFromSlot(slotName) {
  await loadSlotFromUi(slotName);
  document.getElementById('parentSlotSelect').value = slotName;
  document.getElementById('stateTreeContainer').style.display = 'block';
  const inp = document.getElementById('newSlotInput');
  inp.value = slotName + '_b1';
  inp.focus();
}

function prefillEditSlot(slotName) {
  const found = ((latestInspect && latestInspect.saved_slots) || []).find(s => s.slot === slotName);
  if (!found) return;
  document.getElementById('newSlotInput').value = found.slot;
  document.getElementById('parentSlotSelect').value = found.parent_slot || '';
  document.getElementById('newSlotTitleInput').value = found.title || '';
  document.getElementById('newSlotDescInput').value = found.description || '';
}

async function saveSlotFromUi() {
  const slotInp = document.getElementById('newSlotInput');
  const parentSel = document.getElementById('parentSlotSelect');
  const titleInp = document.getElementById('newSlotTitleInput');
  const descInp = document.getElementById('newSlotDescInput');
  const name = (slotInp.value || '').trim();
  if (!name) return;
  const exists = ((latestInspect && latestInspect.saved_slots) || []).some(s => s.slot === name);
  const args = {
    op: exists && titleInp.value.trim() ? 'describe' : 'save',
    slot: name,
    title: titleInp.value.trim() || name,
    description: descInp.value.trim()
  };
  if (parentSel.value !== '') args.parent_slot = parentSel.value;
  await fetchApi('/api/tool', { method: 'POST', body: JSON.stringify({ tool: 'sylph_state', args }) });
  slotInp.value = ''; titleInp.value = ''; descInp.value = '';
  refreshInspect();
}

async function runBranchDiffFromUi() {
  const panel = document.getElementById('branchDiffPanel');
  panel.style.display = 'block';
  const slotA = document.getElementById('diffSlotASelect').value;
  const slotB = document.getElementById('diffSlotBSelect').value;
  if (!slotA || !slotB) return;
  const r = await fetchApi('/api/tool', { method: 'POST', body: JSON.stringify({ tool: 'sylph_diff', args: { slot_a: slotA, slot_b: slotB, max_results: 40 } }) });
  const res = (await r.json()).result || {};
  const symDiffs = res.symbol_diffs || [];
  const rawDiffs = res.diffs || [];
  const imgA = res.screenshot_a_b64 ? `<img src="data:image/png;base64,${res.screenshot_a_b64}" style="width:154px;height:135px;image-rendering:pixelated;border:1px solid var(--border-subtle);border-radius:4px;">` : '';
  const imgB = res.screenshot_b_b64 ? `<img src="data:image/png;base64,${res.screenshot_b_b64}" style="width:154px;height:135px;image-rendering:pixelated;border:1px solid var(--border-subtle);border-radius:4px;">` : '';
  const rowsHtml = symDiffs.map(sd => `
    <tr>
      <td><b style="color:var(--accent-cyan);cursor:pointer;" onclick="inspectXref('${escapeHtml(sd.symbol)}')">${escapeHtml(sd.symbol)}</b></td>
      <td><code>${escapeHtml(sd.wram_hex)}</code></td>
      <td>${escapeHtml(sd.category || '')}</td>
      <td class="mono" style="color:var(--accent-red);">${sd.val_a}</td>
      <td class="mono" style="color:var(--accent-green);">${sd.val_b}</td>
      <td class="mono" style="font-weight:700;color:var(--accent-amber);">${sd.delta > 0 ? '+' + sd.delta : sd.delta}</td>
      <td>${sd.writer_pc ? `<a href="#" onclick="disassembleAt('${sd.writer_pc}');return false;" class="fn-ref">${escapeHtml(sd.writer_routine || sd.writer_pc)}</a>` : '-'}</td>
    </tr>
  `).join('') || '<tr><td colspan="7" style="color:var(--txt-muted);">All annotated WRAM symbols match between these two checkpoints.</td></tr>';

  document.getElementById('branchDiffContent').innerHTML = `
    <div style="display:grid;grid-template-columns:auto 1fr;gap:12px;align-items:start;">
      <div style="display:flex;gap:8px;align-items:center;">
        <div style="text-align:center;"><div style="font-size:10px;color:var(--accent-red);font-weight:700;margin-bottom:3px;">${escapeHtml(slotA)}</div>${imgA}</div>
        <div style="font-size:15px;color:var(--txt-muted);">&rarr;</div>
        <div style="text-align:center;"><div style="font-size:10px;color:var(--accent-green);font-weight:700;margin-bottom:3px;">${escapeHtml(slotB)}</div>${imgB}</div>
      </div>
      <div class="scroll-box" style="max-height:175px;">
        <div style="padding:4px 8px;font-size:11px;color:var(--txt-muted);"><b>${symDiffs.length}</b> KB symbols changed (${res.total_changed_bytes || rawDiffs.length} raw WRAM bytes differ)</div>
        <table class="data-table">
          <thead><tr><th>Symbol</th><th>WRAM</th><th>Category</th><th>State A</th><th>State B</th><th>Delta</th><th>Last Writer</th></tr></thead>
          <tbody>${rowsHtml}</tbody>
        </table>
      </div>
    </div>`;
}

function renderTimeTravelBar(tt) {
  if (!tt) return;
  const slider = document.getElementById('timeTravelSlider');
  const lbl = document.getElementById('timeTravelLabel');
  const evBar = document.getElementById('timeTravelEventsBar');
  const total = tt.history_count ?? tt.history_size ?? 1;
  const sz = Math.max(0, total - 1);
  const cur = tt.cursor_index ?? tt.history_cursor ?? sz;
  if (slider) { slider.max = sz; slider.value = cur; }
  if (lbl) lbl.textContent = `${cur + 1}/${total} (f:${tt.min_frame ?? 0}..${tt.max_frame ?? 0})`;
  if (evBar) {
    evBar.innerHTML = (tt.events || []).slice(-6).map(e =>
      `<span class="pill" style="cursor:pointer;background:var(--bg-elevated);color:var(--accent-amber);border:1px solid var(--border-subtle);" onclick="scrubHistoryIndex(${e.index})" data-help-title="Hardware/State Milestone @ Frame ${e.frame}" data-help="Click to jump rewind buffer directly to Frame ${e.frame}.">⚡ f${e.frame}: ${escapeHtml(e.tag || e.event)}</span>`
    ).join('');
  }
}

async function scrubHistoryDelta(delta) {
  await fetchApi('/api/tool', { method: 'POST', body: JSON.stringify({ tool: 'sylph_state', args: { op: 'scrub', delta } }) });
  refreshInspect();
}
async function scrubHistoryIndex(idx) {
  await fetchApi('/api/tool', { method: 'POST', body: JSON.stringify({ tool: 'sylph_state', args: { op: 'scrub', index: Number(idx) } }) });
  refreshInspect();
}
async function quickStepInput(btnExpr, framesCount) {
  const tl = `${btnExpr}*${framesCount || 6}`;
  document.getElementById('timelineInput').value = tl;
  await fetchApi('/api/tool', { method: 'POST', body: JSON.stringify({ tool: 'sylph_step', args: { timeline: tl, pace_ms: 8 } }) });
  refreshInspect();
}
async function runTimelineFromUi() {
  const tl = (document.getElementById('timelineInput').value || '').trim();
  if (!tl) return;
  await fetchApi('/api/tool', { method: 'POST', body: JSON.stringify({ tool: 'sylph_step', args: { timeline: tl, pace_ms: 10 } }) });
  refreshInspect();
}
async function runPlannerFromUi() {
  const raw = (document.getElementById('planTargetInput').value || '').trim();
  if (!raw) return;
  const parts = raw.split(',');
  const tx = parseInt(parts[0], 10), ty = parts.length > 1 ? parseInt(parts[1], 10) : null;
  if (isNaN(tx)) return;
  const args = { target_x: tx, commit: true, pace_ms: 10, step_frames: 8, max_depth: 12 };
  if (ty !== null && !isNaN(ty)) args.target_y = ty;
  const r = await fetchApi('/api/tool', { method: 'POST', body: JSON.stringify({ tool: 'sylph_plan', args }) });
  const d = await r.json();
  if (d.result && d.result.best_timeline) document.getElementById('timelineInput').value = d.result.best_timeline;
  refreshInspect();
}

/* ================= CPU BANNER & TAB 1 STATIC-WIDTH 65C816 DISASSEMBLER ================= */
function renderCpuBanner(cpu) {
  if (!cpu) return;
  document.getElementById('cpuPcVal').textContent = cpu.pc || '00:8000';
  document.getElementById('cpuRtVal').textContent = cpu.current_routine ? `(${cpu.current_routine})` : '';
  document.getElementById('cpuAVal').textContent = cpu.a || '0x0000';
  document.getElementById('cpuXVal').textContent = cpu.x || '0x0000';
  document.getElementById('cpuYVal').textContent = cpu.y || '0x0000';
  document.getElementById('cpuDpVal').textContent = cpu.dp || '0x0000';
  document.getElementById('cpuSpVal').textContent = cpu.sp || '0x01FF';
  document.getElementById('cpuDbVal').textContent = cpu.db || '0x00';

  const fStr = cpu.flags_str || 'nvmxdizc';
  const names = ['N', 'V', 'M', 'X', 'D', 'I', 'Z', 'C'];
  document.getElementById('cpuFlagsLeds').innerHTML = names.map((n, i) => {
    const isSet = fStr[i] === n;
    const fh = FLAG_HELP[n];
    const stateMeaning = n === 'M'
      ? (isSet ? 'M=1 (8-bit Accumulator A)' : 'M=0 (16-bit Accumulator C)')
      : (n === 'X' ? (isSet ? 'X=1 (8-bit X/Y Index)' : 'X=0 (16-bit X/Y Index)') : `${n}=${isSet ? 1 : 0}`);
    return `<span class="flag-led ${isSet ? 'flag-on' : 'flag-off'}"
      data-help-title="65C816 Status Flag ${n}: ${fh.name}"
      data-help-tag="${stateMeaning}"
      data-help="${escapeHtml(fh.desc)}">${n}</span>`;
  }).join('');
}

function jumpToCurrentPc() {
  const cpu = (latestInspect && latestInspect.cpu) || {};
  const target = cpu.enclosing_entry || cpu.pc || '00:8000';
  setCodeView('disasm');
  disassembleAt(target);
}

function renderCodeTab(funcData, assetsData) {
  renderFunctionsTable();
  if (document.getElementById('callGraphPanel').style.display !== 'none') {
    renderCallGraphHeatmap(funcData);
  }
  const transfers = assetsData && (assetsData.transfers || assetsData.assets);
  if (Array.isArray(transfers)) {
    document.getElementById('dmaRows').innerHTML = transfers.map(a => {
      const romSpan = a.rom_file_offset
        ? `${a.rom_file_offset}..${a.rom_file_end || ''}`
        : (a.upstream_rom_offset ? `Compressed ${a.upstream_rom_offset}..${a.upstream_rom_end}` : '-');
      return `<tr data-help-title="DMA Transfer: ${escapeHtml(a.kind)}" data-help="Source ${a.source} -> ${a.dest} (${a.byte_count} bytes), triggered at 65C816 PC ${a.caller_pc}.">
        <td><b>${escapeHtml(a.kind)}</b></td>
        <td><code>${escapeHtml(romSpan)}</code></td>
        <td><code>${escapeHtml(a.source)}</code></td>
        <td>${escapeHtml(a.dest)} (<code>${escapeHtml(a.dest_word_or_idx)}</code>)</td>
        <td>${a.byte_count} B</td>
        <td>${a.first_frame}..${a.last_frame} (&times;${a.transfer_count})</td>
        <td><code onclick="disassembleAt('${a.caller_pc}')" style="cursor:pointer;color:var(--accent-cyan);">${escapeHtml(a.caller_pc)}</code></td>
      </tr>`;
    }).join('');
  }
}

function renderFunctionsTable() {
  if (!latestInspect || !latestInspect.functions || !latestInspect.functions.functions) return;
  const allFuncs = latestInspect.functions.functions;
  const q = (document.getElementById('funcSearchInput').value || '').trim().toLowerCase();
  const funcs = allFuncs.filter(f => {
    if (!q) return true;
    return (f.name || '').toLowerCase().includes(q)
      || (f.entry || '').toLowerCase().includes(q)
      || (f.category || '').toLowerCase().includes(q)
      || (f.summary || '').toLowerCase().includes(q)
      || (f.reads_symbols || []).some(s => s.toLowerCase().includes(q))
      || (f.writes_symbols || []).some(s => s.toLowerCase().includes(q));
  });
  document.getElementById('funcCountBadge').textContent = funcs.length;
  document.getElementById('funcRows').innerHTML = funcs.map(f => {
    const isSel = f.entry === currentDisasmAddr;
    const cat = f.category || f.role || 'Subroutine';
    const rw = [...(f.writes_symbols || []).slice(0, 3), ...(f.reads_symbols || []).slice(0, 3)].join(', ');
    const hotThisFrame = (f.calls_this_frame || 0) > 0;
    return `<tr class="${isSel ? 'selected-row' : ''}" onclick="disassembleAt('${f.entry}')" style="cursor:pointer;"
      data-help-title="Routine ${escapeHtml(f.name || f.entry)} (${f.entry})"
      data-help-tag="${escapeHtml(cat)}"
      data-help="${escapeHtml(f.summary || ('Reads/Writes: ' + (rw || 'unmapped')))}">
      <td><code style="color:var(--accent-cyan);font-weight:700;">${f.entry}</code></td>
      <td>
        <div style="display:flex;align-items:center;gap:5px;flex-wrap:wrap;">
          <b style="color:var(--txt-primary);">${escapeHtml(f.name || 'sub_' + f.entry.replace(':', ''))}</b>
          <span class="pill" style="background:var(--bg-elevated);color:var(--accent-cyan);border:1px solid var(--border-subtle);">${escapeHtml(cat)}</span>
          ${f.has_java ? '<span class="pill" style="background:hsla(140,56%,38%,0.22);color:#7ee787;">☕ Java</span>' : ''}
          ${hotThisFrame ? `<span class="pill" style="background:hsla(42,88%,50%,0.24);color:var(--accent-amber);">🔥 ${f.calls_this_frame}f</span>` : ''}
        </div>
        <div style="font-size:10px;color:var(--txt-muted);margin-top:2px;display:-webkit-box;-webkit-line-clamp:2;-webkit-box-orient:vertical;overflow:hidden;">${escapeHtml(f.summary || rw || '')}</div>
      </td>
      <td class="mono" style="color:var(--txt-muted);">${f.call_count || '-'}</td>
    </tr>`;
  }).join('');
}

function toggleCallGraphPanel() {
  const p = document.getElementById('callGraphPanel');
  const b = document.getElementById('btnCallGraph');
  const show = p.style.display === 'none';
  p.style.display = show ? 'block' : 'none';
  if (b) b.classList.toggle('active', show);
  if (show && latestInspect) renderCallGraphHeatmap(latestInspect.functions);
}

function renderCallGraphHeatmap(funcData) {
  const box = document.getElementById('callGraphNodes');
  if (!box || !funcData || !funcData.functions) return;
  const fns = funcData.functions;
  const byEntry = {};
  fns.forEach(f => { byEntry[f.entry] = f; });

  const cb = (latestInspect && latestInspect.cart_boot) || {};
  const seedRoots = [cb.boot_entry_pc, cb.nmi_entry_pc].filter(e => e && byEntry[e]);
  fns.filter(f => (!f.callers || f.callers.length === 0) && ((f.calls_this_frame || 0) > 0 || f.has_java)).slice(0, 4).forEach(f => {
    if (!seedRoots.includes(f.entry)) seedRoots.push(f.entry);
  });
  if (!seedRoots.length && fns.length) seedRoots.push(fns[0].entry);

  const visited = new Set();
  function renderNode(entry, depth) {
    const f = byEntry[entry];
    if (!f || visited.has(entry)) return '';
    visited.add(entry);
    const hot = (f.calls_this_frame || 0) > 0;
    const borderCol = hot ? 'var(--accent-amber)' : (f.has_java ? 'var(--accent-green)' : 'var(--border-subtle)');
    const callees = (f.callees || []).filter(c => byEntry[c] && !visited.has(c)).slice(0, 6);
    const kidsHtml = depth < 2 && callees.length
      ? `<div style="margin-left:12px;margin-top:4px;border-left:1px dashed var(--border-strong);padding-left:7px;display:flex;flex-wrap:wrap;gap:4px;">${callees.map(c => renderNode(c, depth + 1)).join('')}</div>`
      : '';
    return `<div style="background:var(--bg-surface);border:1px solid ${borderCol};border-radius:5px;padding:4px 7px;font-size:10.5px;">
      <div style="display:flex;align-items:center;gap:5px;cursor:pointer;" onclick="disassembleAt('${f.entry}')">
        <code style="color:var(--accent-cyan);font-weight:700;">${f.entry}</code>
        <b>${escapeHtml(f.name || f.entry)}</b>
        ${hot ? `<span class="pill" style="background:var(--accent-amber);color:#000;">🔥 ${f.calls_this_frame}f</span>` : `<span style="color:var(--txt-muted);font-size:9px;">(${f.call_count || 0})</span>`}
      </div>
      ${kidsHtml}
    </div>`;
  }
  const cards = seedRoots.map(r => renderNode(r, 0));
  fns.filter(f => !visited.has(f.entry) && ((f.calls_this_frame || 0) > 0 || f.has_java)).slice(0, 8).forEach(f => cards.push(renderNode(f.entry, 2)));
  box.innerHTML = cards.join('');
}

function decorateTextWithSymbolAndFunctionLinks(rawText, isCode) {
  if (!rawText) return '';
  let safe = escapeHtml(rawText);
  if (isCode) {
    return safe.split('\n').map(line => {
      const cIdx = line.indexOf('//');
      const codePart = cIdx >= 0 ? line.slice(0, cIdx) : line;
      const cmtPart = cIdx >= 0 ? `<span class="cmt">${line.slice(cIdx)}</span>` : '';
      return linkifyTokensInSegment(codePart, true) + (cmtPart ? linkifyTokensInSegment(cmtPart, false) : '');
    }).join('\n');
  }
  return linkifyTokensInSegment(safe, false);
}

function linkifyTokensInSegment(segmentHtml, highlightJavaKeywords) {
  const JAVA_KEYWORDS = new Set(['public', 'private', 'void', 'int', 'short', 'byte', 'boolean', 'if', 'else', 'for', 'while', 'do', 'return', 'break', 'continue', 'true', 'false']);
  return segmentHtml.replace(/\b([A-Za-z_][A-Za-z0-9_]*)\b/g, (match, ident) => {
    if (symbolLookup[ident]) {
      return `<span class="sym-ref" onmouseenter="showSymTooltip(event, '${ident}')" onmouseleave="hideRichTooltip()" onclick="inspectXref('${ident}')">${ident}</span>`;
    }
    if (routineLookupByName[ident]) {
      const entry = routineLookupByName[ident].entry;
      return `<span class="fn-ref" onclick="disassembleAt('${entry}')" data-help-title="Jump to ${ident} (${entry})" data-help="Click to inspect subroutine at ${entry}.">${ident}</span>`;
    }
    if (highlightJavaKeywords && JAVA_KEYWORDS.has(ident)) return `<span class="kw">${ident}</span>`;
    return match;
  });
}

async function disassembleAt(addr, quietRefresh) {
  if (!addr) return;
  if (!quietRefresh) switchTab('code');
  const disArgs = { address: addr, count: 52 };
  if (disasmMOverride !== null) disArgs.m = disasmMOverride;
  if (disasmXOverride !== null) disArgs.x = disasmXOverride;

  const [disR, decR] = await Promise.all([
    fetchApi('/api/tool', { method: 'POST', body: JSON.stringify({ tool: 'sylph_disasm', args: disArgs }) }),
    fetchApi('/api/tool', { method: 'POST', body: JSON.stringify({ tool: 'sylph_decompile', args: { address: addr, max_instructions: 64 } }) })
  ]);
  const disD = await disR.json();
  const decD = await decR.json();
  cachedDisasmRes = disD.result || {};
  cachedDecompRes = decD.result || {};

  const resolvedAddr = cachedDecompRes.address || cachedDisasmRes.address || addr;
  currentDisasmAddr = resolvedAddr;
  document.getElementById('disasmAddrLabel').textContent =
    cachedDecompRes.requested_address && cachedDecompRes.requested_address !== resolvedAddr
      ? `${resolvedAddr} (enclosing ${cachedDecompRes.requested_address})`
      : resolvedAddr;

  if (resolvedAddr !== addr && disD.ok) {
    const entryArgs = { address: resolvedAddr, count: 52 };
    if (disasmMOverride !== null) entryArgs.m = disasmMOverride;
    if (disasmXOverride !== null) entryArgs.x = disasmXOverride;
    const entryDisR = await fetchApi('/api/tool', { method: 'POST', body: JSON.stringify({ tool: 'sylph_disasm', args: entryArgs }) });
    const entryDisD = await entryDisR.json();
    if (entryDisD && entryDisD.result) cachedDisasmRes = entryDisD.result;
  }

  renderFunctionsTable();
  if (cachedDecompRes.symbol_details) {
    for (const [k, v] of Object.entries(cachedDecompRes.symbol_details)) symbolLookup[k] = v;
  }
  renderFunctionHeaderCard(cachedDecompRes, cachedDisasmRes);
  renderActiveCodeBox();
}

function renderFunctionHeaderCard(dec, dis) {
  const cat = dec.category || dis.category || '65C816 Subroutine';
  const sig = dec.signature || dis.signature || `void ${dec.routine || dis.routine || ('sub_' + (currentDisasmAddr || '').replace(':', ''))}()`;
  const desc = dec.human_description || dis.human_description || dec.summary || dis.summary || 'Hover any instruction below for full WDC 65C816 opcode documentation and static 8/16-bit M/X width proof.';
  document.getElementById('fnCardCategory').textContent = cat;
  document.getElementById('fnCardSig').textContent = sig;
  document.getElementById('fnCardHumanDesc').innerHTML = decorateTextWithSymbolAndFunctionLinks(desc, false);

  const syms = dec.symbols_referenced || [];
  document.getElementById('fnCardSymbolsBar').innerHTML = syms.map(sym => {
    const base = sym.split('[')[0].split('.')[0];
    const meta = symbolLookup[base];
    const valTxt = meta && meta.current_value !== undefined ? `: <b style="color:var(--accent-green);">${meta.current_value}</b>` : '';
    return `<span class="sym-ref" onmouseenter="showSymTooltip(event, '${escapeHtml(base)}')" onmouseleave="hideRichTooltip()" onclick="inspectXref('${escapeHtml(base)}')">${escapeHtml(base)}${valTxt}</span>`;
  }).join('');
}

function widthBadgeClass(provM, provX) {
  if (provM === 'CONFLICT' || provX === 'CONFLICT') return 'w-conflict';
  if (provM === 'OVERRIDE' || provX === 'OVERRIDE') return 'w-override';
  if (provM === 'STATIC' && provX === 'STATIC') return 'w-static';
  if (provM === 'STATIC' || provX === 'STATIC' || provM === 'CDL_RUNTIME' || provX === 'CDL_RUNTIME') return 'w-cdl';
  return 'w-cpu';
}

function renderActiveCodeBox() {
  const box = document.getElementById('disasmBox');
  if (!cachedDecompRes && !cachedDisasmRes) {
    box.textContent = 'Select a routine on the left or click a Boot Vector above.';
    return;
  }
  if (codeViewMode === 'java') {
    const jCode = cachedDecompRes.java_code || cachedDecompRes.auto_java_code || '// No Java translation available; switch to 65C816 ASM or Pseudo-C.';
    box.innerHTML = decorateTextWithSymbolAndFunctionLinks(jCode, true);
    return;
  }
  if (codeViewMode === 'decomp') {
    box.innerHTML = decorateTextWithSymbolAndFunctionLinks(cachedDecompRes.code || '', true);
    return;
  }

  // Static 8/16-Bit Basic-Block + Built-In Opcode Documentation Assembly View!
  const meta = (cachedDisasmRes && cachedDisasmRes.lines_meta) || [];
  const blocks = (cachedDisasmRes && cachedDisasmRes.basic_blocks) || [];
  const blockMap = {};
  blocks.forEach(b => { blockMap[b.block_id] = b; });
  const livePc = (latestInspect && latestInspect.cpu && latestInspect.cpu.pc) || cachedDisasmRes.live_pc || '';
  const showDocs = document.getElementById('chkInlineAsmDocs').checked;

  if (!meta.length) {
    box.textContent = ((cachedDisasmRes && cachedDisasmRes.disassembly) || []).join('\n');
    return;
  }

  const outHtml = [];
  meta.forEach((m, idx) => {
    if (m.is_block_start && blockMap[m.block_id]) {
      const bb = blockMap[m.block_id];
      const wCls = widthBadgeClass(bb.m_provenance, bb.x_provenance);
      outHtml.push(`<div class="bb-hdr">
        <span><b>Basic Block BB${bb.block_id}</b> (<code>${bb.start_addr}..${bb.end_addr}</code>, ${bb.insn_count} insns)</span>
        <span class="w-badge ${wCls}">${escapeHtml(bb.summary_label)}</span>
      </div>`);
    }

    const isLive = m.addr === livePc || m.is_live_pc;
    const isWidthSwitch = Boolean(m.width_transition);
    const ptrHtml = isLive ? '<span style="color:var(--accent-amber);font-weight:700;font-size:10px;">▶ PC</span>' : (m.cdl_executed ? '<span style="color:var(--accent-green);font-size:9px;">●</span>' : '');
    const mMark = m.m_provenance === 'STATIC' ? '' : (m.m_provenance === 'CDL_RUNTIME' ? '·' : '?');
    const xMark = m.x_provenance === 'STATIC' ? '' : (m.x_provenance === 'CDL_RUNTIME' ? '·' : '?');
    const wCls = widthBadgeClass(m.m_provenance, m.x_provenance);
    const widthPill = `<span class="w-badge ${wCls}">A${m.m_bits}${mMark} X${m.x_bits}${xMark}</span>`;

    const opndHtml = m.target_addr
      ? `<a href="#" onclick="disassembleAt('${m.target_addr}');return false;" class="fn-ref">${escapeHtml(m.text)} &rarr; ${m.target_addr}</a>`
      : `<b style="color:var(--txt-primary);">${escapeHtml(m.mnem)}</b> <span style="color:#a5d6ff;">${escapeHtml(m.opnd || '')}</span>`;

    const noteParts = [];
    if (m.width_transition) noteParts.push(`<b style="color:var(--accent-amber);">⚡ ${escapeHtml(m.width_transition)}</b>`);
    if (m.comment) noteParts.push(`<span style="color:var(--accent-green);">${decorateTextWithSymbolAndFunctionLinks('; ' + m.comment, false)}</span>`);
    if (showDocs && m.opcode_title) {
      noteParts.push(`<span style="color:var(--txt-muted);font-size:10px;">— ${escapeHtml(m.opcode_title)}${m.opcode_op ? ' (' + escapeHtml(m.opcode_op) + ')' : ''}</span>`);
    }

    outHtml.push(`<div class="asm-row ${isLive ? 'live-pc' : ''} ${isWidthSwitch ? 'width-op' : ''}"
      onmouseenter="showAsmTooltip(event, ${idx})" onmouseleave="hideRichTooltip()">
      <span>${ptrHtml}</span>
      <code style="color:var(--accent-cyan);">${escapeHtml(m.addr)}</code>
      <code style="color:var(--txt-muted);font-size:10px;">${escapeHtml(m.bytes)}</code>
      <span>${widthPill}</span>
      <span>${opndHtml}</span>
      <span style="overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${noteParts.join(' ')}</span>
    </div>`);
  });
  box.innerHTML = outHtml.join('');
}

/* ================= ANNOTATIONS, MEMORY TAB, SPRITES, ROM MAP, AUDIO & MODALS ================= */
function toggleEditFunctionModal() {
  const box = document.getElementById('editFunctionBox');
  const show = box.style.display === 'none';
  box.style.display = show ? 'block' : 'none';
  if (show && cachedDecompRes) {
    document.getElementById('editFnName').value = cachedDecompRes.routine || '';
    document.getElementById('editFnCategory').value = cachedDecompRes.category || '';
    document.getElementById('editFnSig').value = cachedDecompRes.signature || '';
    document.getElementById('editFnHumanDesc').value = cachedDecompRes.human_description || cachedDecompRes.summary || '';
    document.getElementById('editFnJavaCode').value = cachedDecompRes.java_code || cachedDecompRes.auto_java_code || '';
  }
}

async function saveFunctionAnnotationFromUi() {
  if (!cachedDecompRes || !cachedDecompRes.address) return;
  await fetchApi('/api/tool', {
    method: 'POST',
    body: JSON.stringify({
      tool: 'sylph_kb',
      args: {
        op: 'annotate_routine',
        address: 'rom:' + cachedDecompRes.address.replace(':', ''),
        name: document.getElementById('editFnName').value.trim(),
        category: document.getElementById('editFnCategory').value.trim(),
        signature: document.getElementById('editFnSig').value.trim(),
        human_description: document.getElementById('editFnHumanDesc').value.trim(),
        summary: document.getElementById('editFnHumanDesc').value.trim(),
        java_code: document.getElementById('editFnJavaCode').value,
        confirm: true
      }
    })
  });
  document.getElementById('editFunctionBox').style.display = 'none';
  await refreshInspect();
  disassembleAt(cachedDecompRes.address, true);
}

function renderMapGrid(mapData) {
  const container = document.getElementById('mapGrid');
  if (!mapData || !mapData.rows) return;
  document.getElementById('mapSourceBadge').textContent = 'source: ' + (mapData.base || mapData.source);
  let html = '';
  for (let y = 0; y < mapData.rows.length; y++) {
    const rowStr = mapData.rows[y];
    const gridPart = rowStr.includes(': ') ? rowStr.split(': ')[1] : rowStr;
    for (let x = 0; x < gridPart.length; x++) {
      const ch = gridPart[x];
      let cls = 'mc-empty', txt = '', label = 'Empty Tile';
      if (ch === '#') { cls = 'mc-solid'; label = 'Solid Collision Tile'; }
      else if (ch === 'P') { cls = 'mc-player'; txt = 'P'; label = 'Player Position'; }
      else if (ch === 'E') { cls = 'mc-enemy'; txt = 'E'; label = 'Enemy / Hazard'; }
      else if (ch === 'C') { cls = 'mc-coin'; txt = 'C'; label = 'Collectible / Prop'; }
      else if (ch !== '.') { cls = 'mc-sprite'; txt = ch; label = 'Active OAM Sprite'; }
      html += `<div class="map-cell ${cls}" data-help-title="Grid Cell (${x}, ${y}) — px (${x * 8}, ${y * 8})" data-help="${label}">${txt}</div>`;
    }
  }
  container.innerHTML = html;
}

function setSymCategoryFilter(cat) {
  symCategoryFilter = cat;
  renderStateTabFromCache();
}

function renderStateTabFromCache() {
  if (!latestInspect) return;
  const symsMeta = latestInspect.symbols_meta || [];
  const obs = latestInspect.observation || {};
  const structsData = latestInspect.structs || {};
  const uiExt = latestInspect.ui_extension || {};
  const q = (document.getElementById('symSearchInput').value || '').trim().toLowerCase();

  const categories = ['ALL', ...new Set(symsMeta.map(s => s.category || 'Other'))];
  document.getElementById('symCategoryBar').innerHTML = categories.map(c =>
    `<button class="btn sm ${symCategoryFilter === c ? 'active' : ''}" onclick="setSymCategoryFilter('${escapeHtml(c)}')">${escapeHtml(c)}</button>`
  ).join('');

  const filtered = symsMeta.filter(s => {
    if (symCategoryFilter !== 'ALL' && s.category !== symCategoryFilter) return false;
    if (!q) return true;
    return s.name.toLowerCase().includes(q)
      || (s.wram_hex || '').toLowerCase().includes(q)
      || (s.description || '').toLowerCase().includes(q);
  });

  const frozenCount = symsMeta.filter(s => s.is_frozen).length;
  const fBadge = document.getElementById('frozenCountBadge');
  if (fBadge) {
    fBadge.textContent = `${frozenCount} Frozen`;
    fBadge.style.borderColor = frozenCount > 0 ? 'var(--accent-amber)' : 'var(--border-strong)';
  }

  document.getElementById('symGrid').innerHTML = filtered.map(s => `
    <div class="sym-card" id="symCard-${escapeHtml(s.name)}" onclick="inspectXref('${escapeHtml(s.name)}')"
      onmouseenter="showSymTooltip(event, '${escapeHtml(s.name)}')" onmouseleave="hideRichTooltip()"
      style="${s.is_frozen ? 'border-color:var(--accent-amber);' : ''}">
      <div class="sym-name">
        <span>${escapeHtml(s.name)} ${s.is_frozen ? '<span class="pill" style="background:var(--accent-amber);color:#000;font-size:9px;">🔒 FROZEN</span>' : ''}</span>
        <code style="color:var(--txt-muted);font-size:10px;">${escapeHtml(s.wram_hex)}</code>
      </div>
      <div class="sym-val" style="display:flex;justify-content:space-between;align-items:center;gap:6px;">
        <span>${escapeHtml(s.formatted_value)}</span>
        <span style="display:flex;gap:3px;align-items:center;" onclick="event.stopPropagation();">
          <input id="pokeInp-${escapeHtml(s.name)}" class="input-txt" type="number" value="${typeof s.current_value === 'number' ? s.current_value : 0}" style="width:58px;padding:1px 4px;font-size:10px;" data-help-title="Poke ${escapeHtml(s.name)}" data-help="Enter value to write directly into WRAM ${escapeHtml(s.wram_hex)}.">
          <button class="btn sm" style="padding:1px 5px;font-size:9.5px;" onclick="pokeSymbolFromCard('${escapeHtml(s.name)}')" data-help-title="Write Once to WRAM" data-help="Pokes ${escapeHtml(s.wram_hex)} immediately.">Poke</button>
          <button class="btn sm ${s.is_frozen ? 'active' : ''}" style="padding:1px 5px;font-size:9.5px;" onclick="toggleFreezeSymbol('${escapeHtml(s.name)}', ${Boolean(s.is_frozen)}, ${typeof s.current_value === 'number' ? s.current_value : 0})" data-help-title="${s.is_frozen ? 'Unfreeze' : 'Freeze Every Frame'}" data-help="Locks ${escapeHtml(s.wram_hex)} to this value after each emulated frame.">${s.is_frozen ? '🔓' : '🔒'}</button>
        </span>
      </div>
      <div class="sym-desc">${escapeHtml(s.description)}</div>
      <div class="sym-meta">
        <span>${escapeHtml(s.category)} &bull; <code>${escapeHtml(s.type)}</code></span>
        <a href="#" onclick="event.stopPropagation();prefillSymbolAnnotation('${escapeHtml(s.name)}');return false;" style="color:var(--accent-cyan);">✎ Edit</a>
      </div>
    </div>
  `).join('') || '<div style="color:var(--txt-muted);padding:6px;">No matching symbols in state/memory.toml yet. Click + Annotate Memory to add one!</div>';

  // Render Protocol Evaluated Tables OR KB Entity Struct Tables (100% Generic!)
  const evalTables = uiExt.evaluated_tables || [];
  const kbEntities = obs.entities || {};
  const kbKeys = Object.keys(kbEntities);
  const allTableChoices = [
    ...evalTables.map((t, i) => ({ key: 'ext:' + i, title: `${t.title} (${t.active_count}/${t.total_slots} active)`, ext: t })),
    ...kbKeys.map(k => ({ key: 'kb:' + k, title: `KB Struct: ${k} (${kbEntities[k].length} slots)`, kbRows: kbEntities[k] }))
  ];

  const tSel = document.getElementById('entityTableSelect');
  const tTitle = document.getElementById('entityTableTitle');
  const tHead = document.getElementById('structTableHead');
  const tBody = document.getElementById('structTableRows');

  if (allTableChoices.length > 0) {
    const prevChoice = tSel.value;
    tSel.style.display = allTableChoices.length > 1 ? 'inline-block' : 'none';
    tSel.innerHTML = allTableChoices.map(c => `<option value="${escapeHtml(c.key)}">${escapeHtml(c.title)}</option>`).join('');
    if (prevChoice && allTableChoices.some(c => c.key === prevChoice)) tSel.value = prevChoice;
    const chosen = allTableChoices.find(c => c.key === tSel.value) || allTableChoices[0];
    tTitle.textContent = chosen.title;

    if (chosen.ext) {
      tHead.innerHTML = `<tr>${(chosen.ext.headers || []).map(h => `<th>${escapeHtml(h)}</th>`).join('')}</tr>`;
      tBody.innerHTML = (chosen.ext.rows || []).map(r => `<tr>${r.map((cell, ci) => `<td class="mono" style="${ci === 0 ? 'color:var(--accent-cyan);font-weight:700;' : ''}">${escapeHtml(cell)}</td>`).join('')}</tr>`).join('')
        || '<tr><td colspan="6" style="color:var(--txt-muted);">No active slots match filter at this frame.</td></tr>';
    } else if (Array.isArray(chosen.kbRows) && chosen.kbRows.length) {
      const cols = Object.keys(chosen.kbRows[0]);
      tHead.innerHTML = `<tr>${cols.map(c => `<th>${escapeHtml(c)}</th>`).join('')}</tr>`;
      tBody.innerHTML = chosen.kbRows.map(row => `<tr>${cols.map(c => `<td class="mono">${escapeHtml(row[c])}</td>`).join('')}</tr>`).join('');
    }
  } else {
    tSel.style.display = 'none';
    tTitle.textContent = 'Structured Entity / Object Pool Tables';
    tHead.innerHTML = '<tr><th>Info</th></tr>';
    tBody.innerHTML = '<tr><td style="color:var(--txt-muted);">Define a <code>struct[NxM]</code> symbol in <code>state/memory.toml</code> or a <code>custom_tables</code> entry in <code>🧩 Game UI Plugin</code> to decode live entity pools here.</td></tr>';
  }

  const arrs = structsData.arrays || [];
  document.getElementById('autoStructRows').innerHTML = arrs.map(a => {
    const rts = (a.accessor_routines && a.accessor_routines.length) ? a.accessor_routines.join(', ') : (a.accessor_pcs || []).join(', ');
    const firstPc = (a.accessor_pcs && a.accessor_pcs[0]) || '';
    return `<tr onclick="${firstPc ? `disassembleAt('${firstPc}')` : ''}" style="cursor:pointer;"
      data-help-title="Indexed WRAM Array @ ${a.base_address}"
      data-help="Observed ${a.element_count} elements × ${a.stride} bytes (${a.span_bytes} B total). Click to disassemble accessor ${firstPc || ''}!">
      <td><code>${escapeHtml(a.base_address)}</code></td>
      <td><b style="color:var(--accent-cyan);">${escapeHtml(a.kb_symbol || '-')}</b></td>
      <td><code>${a.element_count} &times; ${a.stride} B</code> (${a.span_bytes} B)</td>
      <td><code>${escapeHtml(a.element_type)}</code></td>
      <td class="mono" style="font-size:10px;color:var(--txt-muted);">[${(a.sample_values || []).slice(0, 8).join(', ')}]</td>
      <td class="mono" style="font-size:10px;color:var(--accent-green);">${escapeHtml(rts)}</td>
    </tr>`;
  }).join('') || '<tr><td colspan="6" style="color:var(--txt-muted);">Step through gameplay to auto-detect indexed WRAM arrays.</td></tr>';
}

function toggleAnnotateSymbolBox() {
  const el = document.getElementById('annotateSymbolBox');
  el.style.display = el.style.display === 'none' ? 'block' : 'none';
}

function prefillSymbolAnnotation(symName) {
  const s = symbolLookup[symName];
  if (!s) return;
  document.getElementById('annotateSymbolBox').style.display = 'block';
  document.getElementById('editSymAddr').value = s.address || s.wram_hex;
  document.getElementById('editSymName').value = s.name || '';
  document.getElementById('editSymType').value = s.type || 'u8';
  document.getElementById('editSymCategory').value = s.category || '';
  document.getElementById('editSymUnit').value = s.unit || '';
  document.getElementById('editSymDesc').value = s.description || '';
}

async function saveSymbolAnnotationFromUi() {
  const address = document.getElementById('editSymAddr').value.trim();
  const name = document.getElementById('editSymName').value.trim();
  if (!address || !name) return;
  await fetchApi('/api/tool', {
    method: 'POST',
    body: JSON.stringify({
      tool: 'sylph_kb',
      args: {
        op: 'annotate_symbol', address, name,
        type: document.getElementById('editSymType').value.trim() || 'u8',
        category: document.getElementById('editSymCategory').value.trim(),
        unit: document.getElementById('editSymUnit').value.trim(),
        description: document.getElementById('editSymDesc').value.trim(),
        confirm: true
      }
    })
  });
  document.getElementById('annotateSymbolBox').style.display = 'none';
  await refreshInspect();
  if (currentDisasmAddr) disassembleAt(currentDisasmAddr, true);
}

async function inspectXref(symbolName) {
  if (!symbolName || symbolName === 'unmapped') return;
  const baseSym = symbolName.split('[')[0].split('.')[0];
  switchTab('state');
  document.querySelectorAll('.sym-card').forEach(el => el.classList.remove('selected'));
  const card = document.getElementById('symCard-' + baseSym);
  if (card) { card.classList.add('selected'); card.scrollIntoView({ behavior: 'smooth', block: 'nearest' }); }
  document.getElementById('xrefSymLabel').textContent = baseSym;
  const r = await fetchApi('/api/tool', { method: 'POST', body: JSON.stringify({ tool: 'sylph_xrefs', args: { symbol: baseSym } }) });
  const res = (await r.json()).result || {};
  const writers = (res.writers || []).map(w => `<a href="#" onclick="disassembleAt('${w.pc}');return false;" class="fn-ref">${w.pc}${w.routine ? ' (' + escapeHtml(w.routine) + ')' : ''}</a>`).join(', ') || 'None recorded yet';
  const readers = (res.readers || []).map(rd => `<a href="#" onclick="disassembleAt('${rd.pc}');return false;" class="fn-ref">${rd.pc}${rd.routine ? ' (' + escapeHtml(rd.routine) + ')' : ''}</a>`).join(', ') || 'None recorded yet';
  const sm = symbolLookup[baseSym] || {};
  document.getElementById('xrefBox').innerHTML = `
    <div><b style="color:var(--accent-cyan);">Symbol:</b> <code>${escapeHtml(baseSym)}</code> @ <code>${escapeHtml(res.wram_address || sm.wram_hex || '')}</code> &bull; <b>Live:</b> <span style="color:var(--accent-green);font-weight:700;">${escapeHtml(sm.formatted_value ?? res.current_value ?? '')}</span></div>
    <div style="margin-top:4px;color:var(--txt-secondary);">${escapeHtml(sm.description || '')}</div>
    <div style="margin-top:6px;"><b>65C816 Writers (${res.write_count || 0} writes):</b> ${writers}</div>
    <div style="margin-top:4px;"><b>65C816 Readers (${res.read_count || 0} reads):</b> ${readers}</div>`;
}

async function pokeSymbolFromCard(symName) {
  const inp = document.getElementById('pokeInp-' + symName);
  if (inp) await pokeSymbolValue(symName, Number(inp.value));
}
async function pokeSymbolValue(symName, val) {
  await fetchApi('/api/tool', { method: 'POST', body: JSON.stringify({ tool: 'sylph_poke', args: { op: 'poke', symbol: symName, value: Number(val) } }) });
  refreshInspect();
}
async function toggleFreezeSymbol(symName, currentlyFrozen, val) {
  const inp = document.getElementById('pokeInp-' + symName);
  const useVal = inp ? Number(inp.value) : Number(val);
  await fetchApi('/api/tool', { method: 'POST', body: JSON.stringify({ tool: 'sylph_poke', args: { op: currentlyFrozen ? 'unfreeze' : 'freeze', symbol: symName, value: useVal } }) });
  refreshInspect();
}
async function unfreezeAllSymbols() {
  await fetchApi('/api/tool', { method: 'POST', body: JSON.stringify({ tool: 'sylph_poke', args: { op: 'unfreeze_all' } }) });
  refreshInspect();
}

function renderSpritesTab(d) {
  const sprites = d.sprites || [];
  if (d.oam_shadow) document.getElementById('oamShadowLabel').textContent = 'OAM Shadow WRAM: ' + d.oam_shadow;
  const prioColors = { 3: '#238636', 2: '#d29922', 1: '#0ea5e9', 0: '#484f58' };
  document.getElementById('oamCards').innerHTML = sprites.map(sp => {
    const sym = sp.src_x_sym || sp.src_x || 'unmapped';
    const srcY = sp.src_y_sym || sp.src_y || '';
    const flips = (sp.hflip ? 'H ' : '') + (sp.vflip ? 'V' : '');
    const sz = typeof sp.size === 'number' ? `${sp.size}×${sp.size}` : sp.size;
    const prio = sp.priority ?? 3;
    return `<div class="oam-card" onclick="inspectXref('${escapeHtml(sym.split('[')[0])}')" style="cursor:pointer;"
      data-help-title="Hardware OAM Slot #${sp.oam_index} @ (${sp.x}, ${sp.y})"
      data-help="Size: ${sz} | Tile: ${sp.tile} | OBJ Palette: ${sp.palette} (CGRAM row ${8 + (sp.palette || 0)}) | Priority: ${prio} | Causal X: ${sym} | Causal Y: ${srcY}">
      <img class="oam-thumb" src="data:image/png;base64,${sp.thumb_png_b64 || ''}" alt="OAM ${sp.oam_index}">
      <div style="min-width:0;flex:1;">
        <div style="display:flex;justify-content:space-between;align-items:center;">
          <span class="mono" style="font-weight:700;">#${sp.oam_index} <span style="color:var(--accent-cyan);">(${sp.x}, ${sp.y})</span></span>
          <span class="pill" style="background:${prioColors[prio] || '#1f6feb'};color:#fff;">Prio ${prio}</span>
        </div>
        <div style="color:var(--txt-muted);font-size:10px;">Tile <code>${sp.tile}</code> &bull; Pal ${sp.palette} &bull; ${sz} ${flips ? '&bull; Flip:' + flips : ''}</div>
        <div class="mono" style="color:var(--accent-green);font-size:10px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;">X &larr; ${escapeHtml(sym)}</div>
        <div class="mono" style="color:var(--txt-muted);font-size:9px;">Y &larr; ${escapeHtml(srcY)}</div>
      </div>
    </div>`;
  }).join('') || '<div style="color:var(--txt-muted);">No visible OAM sprites on this scanline frame.</div>';

  if (d.cgram_palettes) {
    document.getElementById('cgramSwatches').innerHTML = d.cgram_palettes.map((rowColors, rIdx) => {
      const label = rIdx < 8 ? `BG Pal ${rIdx}` : `OBJ Pal ${rIdx - 8}`;
      return `<div class="pal-grid"><span style="font-size:10px;color:var(--txt-muted);">${label}</span>` +
        rowColors.map((hex, cIdx) => {
          const cgIdx = rIdx * 16 + cIdx;
          return `<div class="pal-swatch" style="background:${hex};" data-help-title="${label}, Color #${cIdx} (CGRAM $${cgIdx.toString(16).toUpperCase().padStart(2, '0')})" data-help="RGB Hex: ${hex}${cIdx === 0 ? ' (Index 0 = Transparent color key for sprites/layers)' : ''}"></div>`;
        }).join('') + `</div>`;
    }).join('');
  }
}

let latestFilteredRomRegions = [];
let latestAllBankSegments = [];

function filterRomKind(kind) {
  romKindFilter = kind;
  if (latestInspect && latestInspect.rom_map) renderRomMapTab(latestInspect.rom_map);
}

function renderRomMapTab(rm) {
  if (!rm || !rm.coverage) return;
  const cov = rm.coverage;
  const customColors = cov.custom_colors || {};
  document.getElementById('romCovHeadline').textContent =
    `Active ROM Mapped: ${cov.active_coverage_pct}% (${(cov.mapped_active_bytes / 1024).toFixed(1)} KB / ${(cov.active_rom_bytes / 1024).toFixed(1)} KB non-padding)`;
  const manualSummary = cov.manual_mapped_bytes > 0
    ? ` | Custom Labeled: ${(cov.manual_mapped_bytes / 1024).toFixed(1)} KB (${cov.manual_regions_count || 0} manual)`
    : '';
  document.getElementById('romCovSub').textContent =
    `Total: ${(cov.rom_size_bytes / 1024).toFixed(0)} KB (${rm.mapper}, ${rm.bank_count} banks) | Padding: ${(cov.padding_bytes / 1024).toFixed(1)} KB${manualSummary}`;
  const banner = document.getElementById('romPrescanBanner');
  if (banner) {
    banner.style.display = (Number(cov.active_coverage_pct || 0) < 25) ? 'flex' : 'none';
  }

  const byKind = cov.by_kind_bytes || {};
  let legHtml = `<div class="legend-item" onclick="filterRomKind('ALL')" data-help-title="Show All ROM Regions" data-help="Clears region kind filter."><b>[All]</b></div>`;
  for (const [k, bytes] of Object.entries(byKind)) {
    const color = getRomKindColor(k, null, customColors);
    legHtml += `<div class="legend-item" onclick="filterRomKind('${escapeHtml(k)}')" data-help-title="ROM Classification: ${escapeHtml(k)}" data-help="${escapeHtml(KIND_HELP[k] || 'Custom ROM mapping classification.')} Click to filter table below to ${escapeHtml(k)}.">
      <span class="legend-dot" style="background:${color};"></span>
      <span>${escapeHtml(k)}: <b>${(bytes / 1024).toFixed(1)} KB</b></span>
    </div>`;
  }
  document.getElementById('romKindLegend').innerHTML = legHtml;

  latestAllBankSegments = [];
  document.getElementById('romBankBars').innerHTML = (rm.banks || []).map(b => {
    const segs = (b.segments || []).map(seg => {
      const segIdx = latestAllBankSegments.length;
      latestAllBankSegments.push(seg);
      const col = getRomKindColor(seg.kind, seg.color, customColors);
      const wPct = Math.max(0.35, (seg.size_bytes * 100.0) / b.size_bytes);
      const startCpu = (seg.snes_span || '').split('..')[0] || '';
      const isManual = seg.status === 'manual';
      let clickAct;
      let clickMeta;
      if (seg.kind === 'CODE' && startCpu) {
        clickAct = `disassembleAt('${startCpu}')`;
        clickMeta = `Click to disassemble ${startCpu}`;
      } else if (seg.kind === 'UNMAPPED' || isManual) {
        clickAct = `openRomLabelModalBySegIndex(${segIdx})`;
        clickMeta = seg.kind === 'UNMAPPED'
          ? `Click to assign custom mapping label to ${seg.snes_span}`
          : `Click to edit custom mapping (${seg.custom_label || seg.kind})`;
      } else {
        clickAct = `filterRomKind('${escapeHtml(seg.kind)}')`;
        clickMeta = `Click to filter by ${seg.kind}`;
      }
      const rtNote = seg.routines && seg.routines.length ? ` | Routines: ${seg.routines.slice(0, 5).join(', ')}` : '';
      const dispKind = seg.custom_label ? `${seg.custom_label} [${seg.kind}]` : seg.kind;
      const compNote = seg.compression ? ` • Compression: ${seg.compression}` : '';
      const descNote = seg.description ? ` • ${seg.description}` : '';
      return `<div class="bank-seg" style="width:${wPct}%;background:${col};${isManual ? 'box-shadow:inset 0 0 0 1px rgba(255,255,255,0.45);' : ''}" onclick="${clickAct}"
        data-help-title="${escapeHtml(dispKind)}: ${escapeHtml(seg.name || seg.kind)}"
        data-help-tag="${seg.snes_span} (${seg.size_bytes} B${isManual ? ' • MANUAL' : ''})"
        data-help="ROM Offset: ${seg.start_offset}..${seg.end_offset} (${seg.pct_of_bank}% of Bank ${b.bank_hex})${escapeHtml(compNote)}${seg.dest_target ? ' • Target: ' + escapeHtml(seg.dest_target) : ''}${seg.actor_pc ? ' • Trigger PC: ' + escapeHtml(seg.actor_pc) : ''}${escapeHtml(descNote)}${escapeHtml(rtNote)}"
        data-help-meta="${escapeHtml(clickMeta)}"></div>`;
    }).join('');
    return `<div class="bank-row">
      <div class="bank-hdr">
        <span><b>Bank ${b.bank_hex}</b> (<code>${b.start_offset}..${b.end_offset}</code>)</span>
        <span>Mapped: <b>${b.active_coverage_pct}%</b> (${(b.mapped_active_bytes / 1024).toFixed(1)} / ${(b.active_bytes / 1024).toFixed(1)} KB active)</span>
      </div>
      <div class="bank-bar">${segs}</div>
    </div>`;
  }).join('');

  const regions = (rm.regions || []).filter(r => romKindFilter === 'ALL' || r.kind === romKindFilter);
  latestFilteredRomRegions = regions;
  document.getElementById('romRegionCount').textContent = `${regions.length} regions (filter: ${romKindFilter})`;
  document.getElementById('romRegionRows').innerHTML = regions.map((r, idx) => {
    const col = getRomKindColor(r.kind, r.color, customColors);
    const startCpu = (r.snes_span || '').split('..')[0] || '';
    const isManual = r.status === 'manual';
    const dispLabel = r.custom_label || r.kind;
    const compBadge = r.compression
      ? ` <span class="pill" style="background:var(--bg-elevated);color:var(--accent-cyan);border:1px solid var(--border-subtle);">${escapeHtml(r.compression)}</span>`
      : '';
    const manBadge = isManual
      ? ` <span class="pill" style="background:rgba(240,136,62,0.2);color:#f0883e;border:1px solid rgba(240,136,62,0.45);">CUSTOM</span>`
      : '';
    const rts = r.routines && r.routines.length ? `<div style="color:var(--accent-cyan);font-size:10px;">Routines: ${escapeHtml(r.routines.join(', '))}</div>` : '';
    const descSub = r.description ? `<div style="color:var(--txt-muted);font-size:10.5px;margin-top:2px;">${escapeHtml(r.description)}</div>` : '';
    const btnText = isManual ? '✎ Edit' : (r.kind === 'UNMAPPED' ? '+ Label' : '🏷 Label');
    return `<tr onclick="${r.kind === 'CODE' && startCpu ? `disassembleAt('${startCpu}')` : ''}" style="${r.kind === 'CODE' ? 'cursor:pointer;' : ''}"
      data-help-title="${escapeHtml(dispLabel)} Region (${r.snes_span})"
      data-help="${escapeHtml(r.description || KIND_HELP[r.kind] || 'Custom labeled ROM region.')}">
      <td><code>${r.start_offset}..${r.end_offset}</code></td>
      <td><code>${r.snes_span}</code></td>
      <td>${r.size_bytes} B</td>
      <td><span class="pill" style="background:${col};color:#fff;">${escapeHtml(dispLabel)}</span>${compBadge}${manBadge}</td>
      <td><b>${escapeHtml(r.name || '')}</b>${descSub}${rts}</td>
      <td>${escapeHtml(r.dest_target || '-')}</td>
      <td>${r.actor_pc ? `<a href="#" onclick="event.stopPropagation();disassembleAt('${r.actor_pc}');return false;" class="fn-ref">${escapeHtml(r.actor_pc)}</a>` : '-'}</td>
      <td><button class="btn sm" onclick="event.stopPropagation();openRomLabelModalByRowIndex(${idx});">${btnText}</button></td>
    </tr>`;
  }).join('');
}

async function saveRomMapToKb() {
  const r = await fetchApi('/api/tool', { method: 'POST', body: JSON.stringify({ tool: 'sylph_rom_map', args: { op: 'save' } }) });
  if ((await r.json()).ok) refreshInspect();
}

const ROM_LABEL_PRESETS = {
  COMPRESSED_LV_MAP: { label: 'Compressed LV Map Data', kind: 'COMPRESSED_LEVEL_DATA', compression: 'LZ4', color: '#f0883e' },
  LEVEL_DATA: { label: 'Level Data', kind: 'LEVEL_DATA', compression: '', color: '#d29922' },
  COMPRESSED_GFX: { label: 'Compressed GFX', kind: 'COMPRESSED_GFX', compression: 'LZ4', color: '#58a6ff' },
  COMPRESSED_TILEMAP: { label: 'Compressed Tilemap', kind: 'COMPRESSED_TILEMAP', compression: 'LZ4', color: '#79c0ff' },
  COMPRESSED_AUDIO: { label: 'Compressed Audio / SPC Pack', kind: 'COMPRESSED_AUDIO', compression: 'LZ4', color: '#f778ba' },
  SCRIPT_TEXT: { label: 'Dialogue / Script Text', kind: 'SCRIPT_TEXT', compression: '', color: '#a371f7' },
  POINTER_TABLE: { label: 'Pointer Table', kind: 'POINTER_TABLE', compression: '', color: '#3fb950' }
};

function applyRomLabelPreset(key) {
  const p = ROM_LABEL_PRESETS[key];
  if (!p) return;
  document.getElementById('romLblCustomLabel').value = p.label;
  document.getElementById('romLblKind').value = p.kind;
  document.getElementById('romLblCompression').value = p.compression;
  document.getElementById('romLblColor').value = p.color;
  if (!document.getElementById('romLblName').value.trim()) {
    const span = document.getElementById('romLblSnesSpan').value.trim();
    document.getElementById('romLblName').value = span ? `${p.label} (${span})` : p.label;
  }
}

function openRomLabelModalBySegIndex(idx) {
  openRomLabelModal(latestAllBankSegments[idx] || null);
}

function openRomLabelModalByRowIndex(idx) {
  openRomLabelModal(latestFilteredRomRegions[idx] || null);
}

function openRomLabelModal(seg) {
  const statusEl = document.getElementById('romLblStatus');
  statusEl.textContent = '';
  const customColors = (latestInspect && latestInspect.rom_map && latestInspect.rom_map.coverage && latestInspect.rom_map.coverage.custom_colors) || {};
  if (seg) {
    document.getElementById('romLblSnesSpan').value = seg.snes_span || '';
    document.getElementById('romLblStartOff').value = seg.start_offset || '';
    document.getElementById('romLblEndOff').value = seg.end_offset || '';
    const isUnmapped = seg.kind === 'UNMAPPED';
    document.getElementById('romLblCustomLabel').value = isUnmapped ? 'Compressed LV Map Data' : (seg.custom_label || seg.kind || '');
    document.getElementById('romLblKind').value = isUnmapped ? 'COMPRESSED_LEVEL_DATA' : (seg.kind || '');
    document.getElementById('romLblCompression').value = seg.compression || (isUnmapped ? 'LZ4' : '');
    const defaultCol = isUnmapped ? '#f0883e' : getRomKindColor(seg.kind, seg.color, customColors);
    document.getElementById('romLblColor').value = defaultCol.startsWith('#') && defaultCol.length === 7 ? defaultCol : '#f0883e';
    document.getElementById('romLblName').value = isUnmapped ? '' : (seg.name || '');
    document.getElementById('romLblTarget').value = seg.dest_target || '';
    document.getElementById('romLblActorPc').value = seg.actor_pc || '';
    document.getElementById('romLblDesc').value = seg.description || '';
  } else {
    document.getElementById('romLblSnesSpan').value = '';
    document.getElementById('romLblStartOff').value = '';
    document.getElementById('romLblEndOff').value = '';
    document.getElementById('romLblCustomLabel').value = 'Compressed LV Map Data';
    document.getElementById('romLblKind').value = 'COMPRESSED_LEVEL_DATA';
    document.getElementById('romLblCompression').value = 'LZ4';
    document.getElementById('romLblColor').value = '#f0883e';
    document.getElementById('romLblName').value = '';
    document.getElementById('romLblTarget').value = '';
    document.getElementById('romLblActorPc').value = '';
    document.getElementById('romLblDesc').value = '';
  }
  document.getElementById('romLabelModal').classList.add('open');
}

async function saveRomLabelFromModal() {
  const statusEl = document.getElementById('romLblStatus');
  const startOff = document.getElementById('romLblStartOff').value.trim();
  const endOff = document.getElementById('romLblEndOff').value.trim();
  const snesSpan = document.getElementById('romLblSnesSpan').value.trim();
  const customLabel = document.getElementById('romLblCustomLabel').value.trim();
  const kind = document.getElementById('romLblKind').value.trim();
  const compression = document.getElementById('romLblCompression').value.trim();
  const color = document.getElementById('romLblColor').value.trim();
  const name = document.getElementById('romLblName').value.trim();
  const destTarget = document.getElementById('romLblTarget').value.trim();
  const actorPc = document.getElementById('romLblActorPc').value.trim();
  const description = document.getElementById('romLblDesc').value.trim();

  if (!startOff && !snesSpan) {
    statusEl.style.color = '#f85149';
    statusEl.textContent = 'Specify either SNES Bus Span (e.g. 84:B4D5..84:DD84) or Start/End File Offset.';
    return;
  }
  if (!customLabel && !kind) {
    statusEl.style.color = '#f85149';
    statusEl.textContent = 'Enter a Custom Display Label (e.g. Compressed LV Map Data) or Kind.';
    return;
  }

  const args = { op: 'annotate' };
  if (startOff && endOff) {
    args.start_offset = startOff;
    args.end_offset = endOff;
  } else if (snesSpan) {
    args.snes_span = snesSpan;
  } else {
    args.start_offset = startOff;
  }
  if (customLabel) args.custom_label = customLabel;
  if (kind) args.kind = kind;
  if (compression) args.compression = compression;
  if (color) args.color = color;
  if (name) args.name = name;
  if (destTarget) args.dest_target = destTarget;
  if (actorPc) args.actor_pc = actorPc;
  if (description) args.description = description;

  statusEl.style.color = 'var(--accent-cyan)';
  statusEl.textContent = 'Saving custom ROM mapping...';
  const resp = await fetchApi('/api/tool', {
    method: 'POST',
    body: JSON.stringify({ tool: 'sylph_rom_map', args })
  });
  const json = await resp.json();
  if (!json.ok) {
    statusEl.style.color = '#f85149';
    statusEl.textContent = 'Error: ' + (json.error || 'Failed to save mapping');
    return;
  }
  statusEl.style.color = 'var(--accent-green)';
  statusEl.textContent = 'Saved to world/rom_map.toml!';
  await refreshInspect();
  setTimeout(() => closeModals(), 350);
}

async function removeRomLabelFromModal() {
  const statusEl = document.getElementById('romLblStatus');
  const startOff = document.getElementById('romLblStartOff').value.trim();
  const endOff = document.getElementById('romLblEndOff').value.trim();
  const snesSpan = document.getElementById('romLblSnesSpan').value.trim();
  const args = { op: 'remove' };
  if (startOff && endOff) {
    args.start_offset = startOff;
    args.end_offset = endOff;
  } else if (snesSpan) {
    args.snes_span = snesSpan;
  } else {
    statusEl.style.color = '#f85149';
    statusEl.textContent = 'Specify range to remove.';
    return;
  }
  const resp = await fetchApi('/api/tool', {
    method: 'POST',
    body: JSON.stringify({ tool: 'sylph_rom_map', args })
  });
  const json = await resp.json();
  if (!json.ok) {
    statusEl.style.color = '#f85149';
    statusEl.textContent = 'Error: ' + (json.error || 'Failed to remove label');
    return;
  }
  statusEl.style.color = 'var(--accent-amber)';
  statusEl.textContent = `Removed ${json.result?.removed_or_trimmed_regions ?? 0} manual region(s).`;
  await refreshInspect();
  setTimeout(() => closeModals(), 350);
}

async function scanAndApplyRomContainers() {
  document.getElementById('romCovSub').textContent = 'Scanning multi-codec compressed containers & BRR audio banks...';
  const resp = await fetchApi('/api/tool', {
    method: 'POST',
    body: JSON.stringify({ tool: 'sylph_rom_map', args: { op: 'scan_containers', apply: true, only_unmapped: true } })
  });
  const json = await resp.json();
  if (json.ok) {
    const found = (json.result && json.result.scanned_containers) ? json.result.scanned_containers.length : 0;
    const pct = json.result?.active_coverage_pct ?? '--';
    document.getElementById('romCovSub').textContent = `Auto-scanned & labeled ${found} containers (${pct}% active mapped)! Refreshing...`;
    await refreshInspect();
  }
}

async function prescanRomAndApply() {
  document.getElementById('romCovSub').textContent = 'Running Frame-0 Static Pre-Scan (65C816 call-graph, SNES codecs, BRR audio, stage tables & 4bpp GFX)...';
  const resp = await fetchApi('/api/tool', {
    method: 'POST',
    body: JSON.stringify({ tool: 'sylph_rom_map', args: { op: 'prescan', apply: true, only_unmapped: true } })
  });
  const json = await resp.json();
  if (json.ok) {
    const ps = json.result?.prescan_summary || {};
    const found = ps.containers_found ?? ((json.result?.scanned_containers || []).length);
    const rCount = Array.isArray(ps.routines_discovered) ? ps.routines_discovered.length : 0;
    const pct = json.result?.active_coverage_pct ?? '--';
    document.getElementById('romCovSub').textContent =
      `Static Pre-Scan mapped ${pct}% active ROM (${found} regions, ${rCount} seed routines)! Refreshing...`;
    await refreshInspect();
  }
}

function renderAudioTab(ad) {
  if (!ad) return;
  document.getElementById('spcStatusHeadline').textContent =
    `SPC PC: ${ad.spc_pc || '--'} | Master Vol L:${ad.master_vol_l ?? 0} R:${ad.master_vol_r ?? 0} | Echo: ${ad.echo_delay_ms ?? 0} ms`;

  const mf = (latestInspect && latestInspect.ui_extension && latestInspect.ui_extension.manifest) || {};
  const sfxBar = document.getElementById('audioCustomTriggersBar');
  if (Array.isArray(mf.sfx_triggers) && mf.sfx_triggers.length) {
    sfxBar.innerHTML = `<span style="color:var(--txt-muted);font-size:11px;">Audition Game SFX:</span>` +
      mf.sfx_triggers.map(t => `<button class="btn sm" onclick="pokeSymbolValue('${escapeHtml(t.symbol)}', ${Number(t.value)});quickStepInput('Idle', 4);"
        data-help-title="Audition SFX: ${escapeHtml(t.label)}" data-help="Pokes ${escapeHtml(t.symbol)}=${t.value} and steps 4 frames.">${escapeHtml(t.label)}</button>`).join('');
  } else {
    sfxBar.innerHTML = `<span style="color:var(--txt-muted);font-size:11px;">Live 8-Channel Hardware S-DSP Telemetry</span>`;
  }

  document.getElementById('dspVoicesGrid').innerHTML = (ad.voices || []).map(v => {
    const act = v.active;
    const gainPct = Math.max(0, Math.min(100, v.gain_pct || 0));
    const pitchHex = '0x' + Number(v.pitch_raw || 0).toString(16).toUpperCase().padStart(4, '0');
    return `<div style="background:var(--bg-canvas);border:1px solid ${act ? 'var(--accent-green)' : 'var(--border-subtle)'};border-radius:6px;padding:8px;"
      data-help-title="S-DSP Hardware Voice #${v.voice}"
      data-help="BRR Sample #${v.srcn} | Pitch Reg: ${pitchHex} (${v.freq_hz || 0} Hz, ${v.note || 'Rest'}) | Envelope: ${v.adsr_state} (${gainPct}%).">
      <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:4px;">
        <b>Voice #${v.voice}</b>
        <span class="pill" style="background:${act ? 'var(--accent-green)' : 'var(--bg-elevated)'};color:${act ? '#041307' : 'var(--txt-muted)'};">${escapeHtml(v.adsr_state || 'Off')}</span>
      </div>
      <div class="mono" style="font-size:14px;font-weight:700;color:${act ? 'var(--accent-amber)' : 'var(--txt-muted)'};margin-bottom:4px;">
        ${escapeHtml(v.note || 'Rest')} <span style="font-size:11px;color:var(--accent-cyan);">(${v.freq_hz || 0} Hz)</span>
      </div>
      <div style="font-size:10px;color:var(--txt-muted);margin-bottom:5px;">Sample <code>#${v.srcn}</code> &bull; Pitch <code>${pitchHex}</code> &bull; L:<b>${v.vol_l}</b> R:<b>${v.vol_r}</b></div>
      <div class="hud-bar-bg"><div class="hud-bar-fill" style="width:${gainPct}%;background:linear-gradient(90deg,var(--accent-green),var(--accent-amber));"></div></div>
    </div>`;
  }).join('');

  document.getElementById('apuPortsBox').innerHTML = `
    <div><b>CPU &rarr; SPC700 Ports (<code>$2140..$2143</code>):</b> <code>[${(ad.apu_in_ports || []).join(', ')}]</code></div>
    <div><b>SPC700 &rarr; CPU Ports (<code>$2140..$2143</code>):</b> <code>[${(ad.apu_out_ports || []).join(', ')}]</code></div>
    <div style="color:var(--txt-muted);margin-top:4px;">The 65C816 communicates with the Sony SPC700 sound driver exclusively via these four 8-bit I/O latches.</div>`;
  document.getElementById('dspGlobalsBox').innerHTML = `
    <div><b>BRR Sample Directory (<code>DIR $5D</code>):</b> ARAM <code>${ad.dir_page_aram || '0x0000'}</code></div>
    <div><b>Master Volume L/R:</b> <code>${ad.master_vol_l ?? 0} / ${ad.master_vol_r ?? 0}</code></div>
    <div><b>Echo Volume L/R:</b> <code>${ad.echo_vol_l ?? 0} / ${ad.echo_vol_r ?? 0}</code> &bull; <b>Feedback:</b> <code>${ad.feedback_vol ?? 0}</code></div>
    <div><b>FIR Echo Buffer Delay:</b> <code>${ad.echo_delay_ms ?? 0} ms</code></div>`;
}

/* ================= MODALS & EXPORTERS ================= */
function closeModals() {
  document.getElementById('isaModal').classList.remove('open');
  document.getElementById('pluginModal').classList.remove('open');
  const romModal = document.getElementById('romLabelModal');
  if (romModal) romModal.classList.remove('open');
}

function openIsaGuideModal() {
  document.getElementById('isaModal').classList.add('open');
  renderIsaGuideList();
}

function renderIsaGuideList() {
  const q = (document.getElementById('isaSearchInput').value || '').trim().toLowerCase();
  const rows = ISA_QUICK_REF.filter(r => !q || r.some(col => col.toLowerCase().includes(q)));
  document.getElementById('isaGuideContent').innerHTML = `<table class="data-table">
    <thead><tr><th>Mnemonic / Reg</th><th>Full Name</th><th>RTL Operation</th><th>Analysis &amp; 8/16-Bit Notes</th></tr></thead>
    <tbody>${rows.map(r => `<tr>
      <td><code style="color:var(--accent-cyan);font-weight:700;">${escapeHtml(r[0])}</code></td>
      <td><b>${escapeHtml(r[1])}</b></td>
      <td><code>${escapeHtml(r[2])}</code></td>
      <td style="color:var(--txt-secondary);">${escapeHtml(r[3])}</td>
    </tr>`).join('')}</tbody>
  </table>`;
}

function openGamePluginModal() {
  document.getElementById('pluginModal').classList.add('open');
  document.getElementById('pluginSaveStatus').textContent = '';
  const uiExt = (latestInspect && latestInspect.ui_extension) || {};
  if (uiExt.has_manifest && uiExt.manifest) {
    document.getElementById('pluginManifestEditor').value = JSON.stringify(uiExt.manifest, null, 2);
  } else {
    loadTemplateManifest();
  }
}

function loadTemplateManifest() {
  const tpl = {
    schema_version: 1,
    title: (latestInspect && latestInspect.cart_boot && latestInspect.cart_boot.title) || 'Custom Game UI',
    subtitle: 'Custom Game HUD • Move Bindings • Live Entity Pool',
    default_routine: currentDisasmAddr || '00:8000',
    joypad_bindings: { B: 'Jump', A: 'Primary Action', Y: 'Secondary Action', Start: 'Pause' },
    hud_widgets: [],
    radar: { title: 'Player Motion Radar', x_symbol: 'player_x', y_symbol: 'player_y', vx_symbol: 'player_vx', vy_symbol: 'player_vy' },
    quick_actions: [],
    custom_tables: []
  };
  document.getElementById('pluginManifestEditor').value = JSON.stringify(tpl, null, 2);
}

async function savePluginManifestFromModal() {
  const raw = document.getElementById('pluginManifestEditor').value;
  const st = document.getElementById('pluginSaveStatus');
  try {
    JSON.parse(raw);
  } catch (err) {
    st.style.color = 'var(--accent-red)';
    st.textContent = 'Invalid JSON: ' + err.message;
    return;
  }
  const r = await fetchApi('/api/tool', {
    method: 'POST',
    body: JSON.stringify({ tool: 'sylph_kb', args: { op: 'set_ui', manifest: raw } })
  });
  const d = await r.json();
  if (d.ok) {
    st.style.color = 'var(--accent-green)';
    st.textContent = '✓ Saved ui/workbench.json and applied live!';
    await refreshInspect();
  } else {
    st.style.color = 'var(--accent-red)';
    st.textContent = 'Error: ' + (d.error || 'Failed saving manifest');
  }
}

async function exportJavaEngineFromUi() {
  const r = await fetchApi('/api/tool', { method: 'POST', body: JSON.stringify({ tool: 'sylph_export_java', args: {} }) });
  const d = await r.json();
  if (d.result && d.result.output_file) {
    alert(`☕ Exported compilable Java Engine!\n\nClass: ${d.result.class_name}\nFields: ${d.result.symbols_exported} WRAM symbols\nMethods: ${d.result.routines_exported} routines (${d.result.lines_of_code} LOC)\n\nSaved to:\n${d.result.output_file}`);
  }
}

async function exportAllAssets() {
  const r = await fetchApi('/api/tool', { method: 'POST', body: JSON.stringify({ tool: 'sylph_extract', args: {} }) });
  const d = await r.json();
  if (d.result && d.result.output_dir) {
    alert(`Exported ${d.result.files_count} asset files (${(d.result.total_bytes / 1024).toFixed(1)} KB) to:\n${d.result.output_dir}`);
  }
}

let es = null;

function connectSse() {
  if (es || (typeof playModeActive !== 'undefined' && playModeActive)) return;
  es = activeRegion ? new EventSource(withRegionQuery('/events')) : new EventSource('/events');
  es.addEventListener('state', onSseState);
}

function disconnectSse() {
  if (es) {
    try { es.close(); } catch (e) { /* ignore */ }
    es = null;
  }
}

function onSseState(ev) {
  if (typeof playModeActive !== 'undefined' && playModeActive) return;
  const d = JSON.parse(ev.data);
  document.getElementById('sessionBadge').textContent = 'session: ' + d.session;
  const mb = document.getElementById('modeBadge');
  mb.textContent = 'mode: ' + d.mode + (d.tainted ? ' [TAINTED]' : '');
  mb.className = d.tainted ? 'badge tainted' : 'badge green';
  document.getElementById('frameBadge').textContent = 'frame: ' + d.frame;
  if (d.frame_png_b64) {
    compImg.src = 'data:image/png;base64,' + d.frame_png_b64;
  }
  if (d.panels) applyPanelUpdates(d.panels);
  if (d.perf) renderTurboBadge(d.perf);
  if (leanMode) {
    // Lean view: the SSE stream (screen + plugin panels) is all we need; heavy workbench sync only
    // runs for built-in views the user explicitly enabled.
    if (leanNeedsInspect()) scheduleInspectRefresh(true);
    return;
  }
  document.getElementById('obsJson').textContent = JSON.stringify(d.observation, null, 2);
  if (latestInspect) {
    latestInspect.observation = d.observation;
    renderDynamicHudAndController(latestInspect);
  }
  scheduleInspectRefresh(screenMode === 'tilted_3d' || screenMode === 'sprite_only');
}

// (startup: initGameDock() + first refreshInspect() run at the end of this file, after lean-view state is declared)


// =====================================================================================
// Lean Game view + plugin panels (Panels menu, HUD strip, opt-in cards)
// Panels are contributed by Sylph plugins (sylph.plugin.PluginPanel) and streamed over SSE;
// hidden panels are never rendered server-side.
// =====================================================================================
if (urlParams.get('view')) localStorage.setItem('sylph.lean', urlParams.get('view') === 'workbench' ? '0' : '1');
let leanMode = localStorage.getItem('sylph.lean') !== '0';
let panelDefs = [];            // [{key, plugin, id, title, slot, default_visible, refresh_ms}]
let panelVisible = new Set();  // keys of visible plugin panels
const panelCache = {};         // key -> last envelope {rev, title, slot, data}
const BUILTIN_LEAN_VIEWS = [
  { key: 'timetravel', title: 'Time-travel scrubber', inspect: true },
  { key: 'telemetry', title: 'Live telemetry pills', inspect: true },
  { key: 'radar', title: 'Motion radar', inspect: true },
  { key: 'ppu', title: 'PPU hardware strip', inspect: true },
  { key: 'grid', title: 'Collision grid (map)', inspect: true },
];
let leanBuiltins = new Set(JSON.parse(localStorage.getItem('sylph.lean.builtins') || '[]'));
const PANEL_COLORS = {
  green: 'var(--accent-green)', blue: 'var(--accent-blue)', red: 'var(--accent-red)', amber: 'var(--accent-amber)',
  cyan: 'var(--accent-cyan)', teal: 'var(--accent-teal)', purple: 'hsl(270, 70%, 66%)', gray: 'hsl(215, 10%, 45%)',
  lime: 'hsl(90, 80%, 55%)', orange: 'hsl(28, 92%, 58%)'
};
function panelColor(c) { return PANEL_COLORS[c] || c || 'var(--accent-green)'; }

function applyLeanClasses() {
  document.body.classList.toggle('lean', leanMode);
  for (const b of BUILTIN_LEAN_VIEWS) document.body.classList.toggle('lean-show-' + b.key, leanBuiltins.has(b.key));
  const btn = document.getElementById('btnViewToggle');
  if (btn) {
    btn.textContent = leanMode ? '🔬 Workbench' : '🎮 Game view';
    btn.classList.toggle('active', !leanMode);
  }
}

function leanNeedsInspect() {
  for (const b of BUILTIN_LEAN_VIEWS) if (b.inspect && leanBuiltins.has(b.key)) return true;
  return false;
}

function toggleWorkbenchView() {
  if (typeof playModeActive !== 'undefined' && playModeActive) {
    leanMode = false;
    localStorage.setItem('sylph.lean', '0');
    setPlayMode(false);
    return;
  }
  leanMode = !leanMode;
  localStorage.setItem('sylph.lean', leanMode ? '1' : '0');
  applyLeanClasses();
  if (!leanMode) refreshInspect(false);
}

async function initGameDock() {
  const qMode = urlParams.get('mode');
  if (qMode === 'composite' || qMode === 'sprite_only' || qMode === 'tilted_3d') {
    setScreenMode(qMode);
  }
  const qOverlay = urlParams.get('overlay');
  if (qOverlay === '1' || qOverlay === 'true') {
    showHitboxOverlay = true;
    document.getElementById('btnOverlay')?.classList.add('active');
  } else if (qOverlay === '0' || qOverlay === 'false') {
    showHitboxOverlay = false;
    document.getElementById('btnOverlay')?.classList.remove('active');
  }
  const qTrail = urlParams.get('trail');
  if (qTrail === '1' || qTrail === 'true') {
    showTrajectoryArc = true;
    document.getElementById('btnTrajArc')?.classList.add('active');
  } else if (qTrail === '0' || qTrail === 'false') {
    showTrajectoryArc = false;
    document.getElementById('btnTrajArc')?.classList.remove('active');
  }
  applyLeanClasses();
  document.addEventListener('click', (ev) => {
    const menu = document.getElementById('panelsMenu');
    if (menu && !menu.hidden && !ev.target.closest('.panels-menu-wrap')) menu.hidden = true;
  });
  await reloadPanelDefs();
}

async function reloadPanelDefs() {
  try {
    const r = await fetchApi('/api/panels');
    const d = await r.json();
    panelDefs = d.panels || [];
    if (d.rom_title) {
      const cb = document.getElementById('cartTitleBadge');
      if (cb && (cb.textContent === 'ROM: --' || leanMode)) cb.textContent = 'ROM: ' + d.rom_title;
    }
  } catch (e) {
    panelDefs = [];
  }
  if (urlParams.get('panels') !== null) {
    // Shareable links: ?panels=myplugin.hero,myplugin.map (comma-separated panel keys) overrides the saved selection once.
    localStorage.setItem('sylph.panels.visible', JSON.stringify(urlParams.get('panels').split(',').filter(Boolean)));
    localStorage.setItem('sylph.panels.known', JSON.stringify(panelDefs.map(p => p.key)));
  }
  const saved = localStorage.getItem('sylph.panels.visible');
  const savedSet = saved ? new Set(JSON.parse(saved)) : null;
  const known = new Set(JSON.parse(localStorage.getItem('sylph.panels.known') || '[]'));
  panelVisible = new Set();
  for (const p of panelDefs) {
    if (savedSet && known.has(p.key)) {
      if (savedSet.has(p.key)) panelVisible.add(p.key);
    } else if (p.default_visible) {
      panelVisible.add(p.key);  // new panel: honour its default (HUD on, cards off)
    }
  }
  localStorage.setItem('sylph.panels.known', JSON.stringify(panelDefs.map(p => p.key)));
  renderPanelsMenu();
  await pushPanelVisibility();
  layoutPanels();
}

async function pushPanelVisibility() {
  localStorage.setItem('sylph.panels.visible', JSON.stringify([...panelVisible]));
  try {
    await fetchApi('/api/panels', { method: 'POST', body: JSON.stringify({ visible: [...panelVisible] }) });
  } catch (e) { /* server restarting */ }
}

function togglePanelsMenu(ev) {
  if (ev) ev.stopPropagation();
  const menu = document.getElementById('panelsMenu');
  menu.hidden = !menu.hidden;
  if (!menu.hidden) reloadPanelDefs();
}

function renderPanelsMenu() {
  const menu = document.getElementById('panelsMenu');
  if (!menu) return;
  let html = '<h4>Game panels (plugins)</h4>';
  if (!panelDefs.length) {
    html += '<div class="hint">No plugin panels loaded. Drop a plugin jar into kb/&lt;game&gt;/plugins/ or build one with sylph_plugin(op="build").</div>';
  }
  let lastPlugin = null;
  for (const p of panelDefs) {
    if (p.plugin !== lastPlugin && panelDefs.some(q => q.plugin !== p.plugin)) {
      html += `<div class="hint" style="margin-top:4px;">plugin <b>${escapeHtml(p.plugin)}</b></div>`;
    }
    lastPlugin = p.plugin;
    html += `<label><input type="checkbox" data-pkey="${escapeHtml(p.key)}" ${panelVisible.has(p.key) ? 'checked' : ''}>`
      + `${escapeHtml(p.title)}<span class="slot-tag">${p.slot === 'hud' ? 'HUD' : 'card'}</span></label>`;
  }
  html += '<h4>Built-in views (lean mode)</h4>';
  for (const b of BUILTIN_LEAN_VIEWS) {
    html += `<label><input type="checkbox" data-bkey="${b.key}" ${leanBuiltins.has(b.key) ? 'checked' : ''}>`
      + `${escapeHtml(b.title)}<span class="slot-tag">heavy</span></label>`;
  }
  html += '<div class="hint">Unchecked panels are never rendered. "heavy" views poll the full workbench while enabled. '
    + 'Use 🔬 Workbench for every analysis tool.</div>';
  menu.innerHTML = html;
  menu.querySelectorAll('input[data-pkey]').forEach(cb => cb.addEventListener('change', () => {
    if (cb.checked) panelVisible.add(cb.dataset.pkey); else panelVisible.delete(cb.dataset.pkey);
    pushPanelVisibility();
    layoutPanels();
  }));
  menu.querySelectorAll('input[data-bkey]').forEach(cb => cb.addEventListener('change', () => {
    if (cb.checked) leanBuiltins.add(cb.dataset.bkey); else leanBuiltins.delete(cb.dataset.bkey);
    localStorage.setItem('sylph.lean.builtins', JSON.stringify([...leanBuiltins]));
    applyLeanClasses();
    if (cb.checked) refreshInspect(true);
  }));
}

function hidePanel(key) {
  panelVisible.delete(key);
  pushPanelVisibility();
  layoutPanels();
  renderPanelsMenu();
}

function applyPanelUpdates(panels) {
  for (const [key, env] of Object.entries(panels)) {
    panelCache[key] = env;
    if (panelVisible.has(key)) renderPanelCard(key, env);
  }
}

function layoutPanels() {
  const hud = document.getElementById('pluginHudStrip');
  const dock = document.getElementById('pluginDock');
  if (!hud || !dock) return;
  for (const el of [...hud.children, ...dock.children]) {
    if (!panelVisible.has(el.dataset.pkey)) el.remove();
  }
  for (const p of panelDefs) {
    if (!panelVisible.has(p.key)) continue;
    const env = panelCache[p.key] || { title: p.title, slot: p.slot, data: null };
    renderPanelCard(p.key, env);
  }
}

function renderPanelCard(key, env) {
  const def = panelDefs.find(p => p.key === key) || {};
  const slot = env.slot || def.slot || 'card';
  const container = document.getElementById(slot === 'hud' ? 'pluginHudStrip' : 'pluginDock');
  if (!container) return;
  let card = container.querySelector(`[data-pkey="${CSS.escape(key)}"]`);
  if (!card) {
    card = document.createElement('div');
    card.className = 'pcard ' + (slot === 'hud' ? 'hud' : 'card');
    card.dataset.pkey = key;
    container.appendChild(card);
  }
  const data = env.data;
  const title = env.title || def.title || key;
  let html = `<div class="pcard-head"><span class="pcard-title">${escapeHtml(title)}</span>`
    + `<span class="pcard-sub">${escapeHtml((data && data.subtitle) || '')}</span>`
    + `<button class="pcard-close" title="Hide panel" onclick="hidePanel('${escapeHtml(key)}')">✕</button></div>`;
  if (!data) {
    html += '<div class="ptext">waiting for next frame sample…</div>';
  } else if (data.error) {
    html += `<div class="pcard-err">${escapeHtml(String(data.error))}</div>`;
  } else {
    let wide = false;
    for (const sec of (data.sections || [])) {
      html += '<div class="psec">' + renderPanelSection(sec) + '</div>';
      if (sec.type === 'image' && (sec.width || 0) > 300) wide = true;
      if (sec.type === 'table' && (sec.headers || []).length > 4) wide = true;
    }
    card.classList.toggle('wide', wide);
  }
  card.innerHTML = html;
}

function renderPanelSection(sec) {
  switch (sec.type) {
    case 'bars':
      return (sec.items || []).map(b => {
        const max = Math.max(1, Number(b.max) || 1);
        const val = Number(b.value) || 0;
        const pct = Math.max(0, Math.min(100, (val / max) * 100));
        return `<div class="pbar"><span class="pbar-label">${escapeHtml(b.label)}</span>`
          + `<div class="pbar-track"><div class="pbar-fill" style="width:${pct.toFixed(1)}%;background:${panelColor(b.color)}"></div></div>`
          + `<span class="pbar-val">${val} / ${max}</span></div>`;
      }).join('');
    case 'kv':
      return '<div class="pkv">' + (sec.items || []).map(([k, v]) =>
        `<div><span>${escapeHtml(k)}</span><span title="${escapeHtml(v)}">${escapeHtml(v)}</span></div>`).join('') + '</div>';
    case 'table': {
      const head = (sec.headers || []).map(h => `<th>${escapeHtml(h)}</th>`).join('');
      const rows = (sec.rows || []).map(r => '<tr>' + r.map(c => `<td>${escapeHtml(c)}</td>`).join('') + '</tr>').join('');
      return `<div class="ptable-wrap"><table class="ptable"><thead><tr>${head}</tr></thead><tbody>${rows}</tbody></table></div>`;
    }
    case 'badges':
      return '<div class="pbadges">' + (sec.items || []).map(b =>
        `<span class="pbadge" style="color:${panelColor(b.color)}">${escapeHtml(b.text)}</span>`).join('') + '</div>';
    case 'text':
      return `<div class="ptext${sec.mono ? ' mono' : ''}">${escapeHtml(sec.text || '')}</div>`;
    case 'image': {
      const w = Number(sec.width) || 1;
      const h = Number(sec.height) || 1;
      const markers = (sec.markers || []).map(m => {
        const left = (100 * (Number(m.x) || 0) / w).toFixed(2);
        const top = (100 * (Number(m.y) || 0) / h).toFixed(2);
        return `<span class="pmarker" style="left:${left}%;top:${top}%;background:${panelColor(m.color)}"></span>`
          + (m.label ? `<span class="pmarker-label" style="left:${left}%;top:${top}%">${escapeHtml(m.label)}</span>` : '');
      }).join('');
      return `<div class="pimg-wrap"><img src="data:image/png;base64,${sec.png_base64}" width="${w}" height="${h}" alt="">${markers}</div>`
        + (sec.caption ? `<div class="pimg-caption">${escapeHtml(sec.caption)}</div>` : '');
    }
    case 'actions':
      return '<div class="pactions">' + (sec.items || []).map((a, i) =>
        `<button class="btn sm" onclick='runPanelAction(${JSON.stringify(a.tool)}, ${JSON.stringify(JSON.stringify(a.args || {}))})'>${escapeHtml(a.label)}</button>`).join('') + '</div>';
    default:
      return `<div class="ptext mono">${escapeHtml(JSON.stringify(sec))}</div>`;
  }
}

async function runPanelAction(tool, argsJson) {
  try {
    const r = await fetchApi('/api/tool', { method: 'POST', body: JSON.stringify({ tool, args: JSON.parse(argsJson) }) });
    const d = await r.json();
    if (!d.ok) alert(`${tool} failed: ${d.error}`);
  } catch (e) {
    alert(`${tool} failed: ${e}`);
  }
}

async function cancelRunningCall() {
  try {
    await fetchApi('/api/cancel', { method: 'POST' });
  } catch (e) { /* ignore */ }
}

function renderTurboBadge(perf) {
  const el = document.getElementById('turboBadge');
  if (!el) return;
  const fps = perf.last_step_emu_fps ? `${perf.last_step_emu_fps} fps` : '';
  const turbo = perf.render === 'auto';
  el.textContent = (turbo ? '⚡ turbo ' : '🐢 ') + fps + (perf.trace === 'off' ? ' · trace off' : '');
  el.className = 'badge' + (turbo ? ' amber' : '');
}

// =====================================================================================
// Human Play Mode: 60 FPS RGB555+RLE binary stream, Web Audio S-DSP, ESDF/IJKL controls
// =====================================================================================
// Exact bitmask matches sylph.core.Input.buttonBitIndex:
//   B=0, Y=1, Select=2, Start=3, Up=4, Down=5, Left=6, Right=7, A=8, X=9, L=10, R=11
const PLAY_BTN_BIT = {
  B: 0, Y: 1, Select: 2, Start: 3, Up: 4, Down: 5, Left: 6, Right: 7, A: 8, X: 9, L: 10, R: 11
};
// User ergonomic mapping: ESDF (D-pad), IJKL (X/Y/B/A), A/; (L/R), V/N (Select/Start), plus Arrow fallback
const PLAY_KEY_TO_BTN = {
  KeyE: 'Up',
  KeyS: 'Left',
  KeyD: 'Down',
  KeyF: 'Right',
  ArrowUp: 'Up',
  ArrowLeft: 'Left',
  ArrowDown: 'Down',
  ArrowRight: 'Right',
  KeyI: 'X',
  KeyJ: 'Y',
  KeyK: 'B',
  KeyL: 'A',
  KeyA: 'L',
  Semicolon: 'R',
  KeyV: 'Select',
  KeyN: 'Start'
};

const RGB555_LUT = new Uint32Array(32768);
for (let px = 0; px < 32768; px++) {
  const r5 = (px >> 10) & 31, g5 = (px >> 5) & 31, b5 = px & 31;
  const r = (r5 << 3) | (r5 >> 2);
  const g = (g5 << 3) | (g5 >> 2);
  const b = (b5 << 3) | (b5 >> 2);
  RGB555_LUT[px] = (255 << 24) | (b << 16) | (g << 8) | r;
}

const playFrameImageData = ctx.createImageData(256, 224);
const playFrameU32 = new Uint32Array(playFrameImageData.data.buffer);
const playIdxBuf = new Uint8Array(57344);
const playXorScratch = new Uint8Array(57344);
const playRgb555Scratch = new Uint8Array(57344 * 2);
const playPalU32 = new Uint32Array(256);

let playModeActive = false;
let playRunning = false;
let playControlPending = 0;
let playStreamConnected = false;
let playStreamAbort = null;
let playAudioOn = localStorage.getItem('sylph.play.audio') !== '0';
let playBaseFps = Number(localStorage.getItem('sylph.play.fps') || '60') || 60;
let playVideoFps = Number(localStorage.getItem('sylph.play.vfps') || '60') || 60;
let playTurboHeld = false;
let playScale = localStorage.getItem('sylph.play.scale') || '3';
let playHeldCodes = new Set();
let playMouseHeldBtns = new Set();
let playLastSentMask = -1;
let playInputInFlight = false;
let playInputQueuedMask = null;
let playLastHighlightedMask = -1;
const playKeyCapEls = {};
const playPadSvgEls = {};
let playAudioCtx = null;
let playNextAudioTime = 0;
let playFpsWindowStart = performance.now();
let playFpsWindowCount = 0;
let playFpsWindowBytes = 0;
let playMeasuredFps = 0;
let playMeasuredAvgKb = 0;
let playLatestFrameNo = 0;
let playGamepadRaf = null;
let playGamepadMask = 0;
let playExternalMask = 0;
let embedMode = false;

function isTypingTarget(el) {
  if (!el) return false;
  const tag = (el.tagName || '').toUpperCase();
  return tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || el.isContentEditable;
}

function initPlayMode() {
  const qView = urlParams.get('view');
  const qPlay = urlParams.get('play');
  const qEmbed = urlParams.get('embed');
  const qMuted = urlParams.get('muted');
  embedMode = qEmbed === '1' || qEmbed === 'true';
  if (qMuted === '1' || qMuted === 'true') {
    playAudioOn = false;
  }
  if (embedMode) {
    document.body.classList.add('embed-mode');
  }
  const wantPlay = qView === 'play' || qPlay === '1' || qPlay === 'true' || embedMode;

  const sp = document.getElementById('playSpeedSelect');
  if (sp) sp.value = String(playBaseFps);
  const sc = document.getElementById('playScaleSelect');
  if (sc) sc.value = playScale;
  const vf = document.getElementById('playVfpsSelect');
  if (vf) vf.value = String(playVideoFps);

  // Cache keycap & SVG controller element references once (zero per-frame DOM lookups).
  document.querySelectorAll('#playKeyHud .kcap[data-btn]').forEach((el) => {
    const btn = el.dataset.btn;
    playKeyCapEls[btn] = el;
    const down = (ev) => {
      ev.preventDefault();
      ensurePlayAudioContext();
      playMouseHeldBtns.add(btn);
      syncPlayInputMask();
      if (!playRunning) setLivePlayRunning(true);
    };
    const up = () => {
      if (playMouseHeldBtns.delete(btn)) syncPlayInputMask();
    };
    el.addEventListener('pointerdown', down);
    el.addEventListener('pointerup', up);
    el.addEventListener('pointerleave', up);
    el.addEventListener('pointercancel', up);
  });
  for (const btn of Object.keys(PLAY_BTN_BIT)) {
    const svgEl = document.getElementById('padBtn-' + btn);
    if (svgEl) playPadSvgEls[btn] = svgEl;
  }

  window.addEventListener('keydown', onPlayKeyDown, { passive: false });
  window.addEventListener('keyup', onPlayKeyUp, { passive: false });
  window.addEventListener('message', onSylphPostMessage);
  window.addEventListener('blur', () => {
    if (!embedMode) releaseAllPlayInputs();
  });
  document.addEventListener('visibilitychange', () => {
    if (document.hidden) {
      releaseAllPlayInputs();
      stopLockstepPairedPreview();
      if (playModeActive && playRunning) {
        setLivePlayRunning(false);
      }
    } else {
      syncLockstepPairedPreview();
    }
  });
  window.addEventListener('pagehide', () => {
    stopLockstepPairedPreview();
    if (playModeActive) {
      releaseAllPlayInputs();
      stopPlayStream();
    }
  });

  updatePlayUiControls();
  if (wantPlay) {
    setPlayMode(true);
  }
  if (embedMode) {
    const sw = document.getElementById('screenWrap');
    if (sw) {
      sw.addEventListener('pointerdown', () => {
        try { window.focus(); } catch (e) { /* ignore */ }
      });
    }
  }
  if (window.parent && window.parent !== window) {
    window.parent.postMessage({ type: 'sylph:ready', embed: embedMode, muted: !playAudioOn, region: activeRegion || primaryRegionId }, '*');
  }
}

async function onSylphPostMessage(ev) {
  const d = ev.data;
  if (!d || typeof d !== 'object' || typeof d.type !== 'string') return;
  if (d.type === 'sylph:auth' && typeof d.password === 'string') {
    try {
      const r = await fetch('/api/login', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ password: d.password })
      });
      const ok = r.ok;
      if (ev.source && ev.source.postMessage) {
        ev.source.postMessage({ type: 'sylph:auth:ack', ok }, '*');
      }
      if (ok && playModeActive && !playStreamConnected) {
        startPlayStream(true);
      }
    } catch (e) { /* ignore */ }
    return;
  }
  if (d.type === 'sylph:joypad') {
    if (!playModeActive) setPlayMode(true);
    const m = (Number(d.mask) || 0) & 0x0FFF;
    if (m !== playExternalMask) {
      playExternalMask = m;
      syncPlayInputMask();
    }
    if (m !== 0 && !playRunning && d.autoStart !== false) {
      ensurePlayAudioContext();
      setLivePlayRunning(true);
    }
    return;
  }
  if (d.type === 'sylph:release') {
    releaseAllPlayInputs();
    return;
  }
  if (d.type === 'sylph:key' && typeof d.code === 'string') {
    if (!playModeActive) setPlayMode(true);
    const isDown = !!d.down;
    if (d.code === 'Space') {
      if (isDown && !d.repeat) {
        ensurePlayAudioContext();
        toggleLivePlay();
      }
      return;
    }
    if (d.code === 'Tab') {
      if (isDown) {
        if (!playTurboHeld) {
          playTurboHeld = true;
          pushPlayFpsAndAudio();
        }
      } else if (playTurboHeld) {
        playTurboHeld = false;
        pushPlayFpsAndAudio();
      }
      return;
    }
    if (d.code === 'Backspace') {
      if (isDown && !d.repeat) {
        playRewindStep();
      }
      return;
    }
    const btn = PLAY_KEY_TO_BTN[d.code];
    if (!btn) return;
    if (isDown) {
      if (!playHeldCodes.has(d.code)) {
        playHeldCodes.add(d.code);
        syncPlayInputMask();
      }
      if (!playRunning && d.autoStart !== false) {
        ensurePlayAudioContext();
        setLivePlayRunning(true);
      }
    } else if (playHeldCodes.delete(d.code)) {
      syncPlayInputMask();
    }
    return;
  }
  if (d.type === 'sylph:control') {
    if (!playModeActive) setPlayMode(true);
    if (typeof d.muted === 'boolean') {
      playAudioOn = !d.muted;
      if (!playAudioOn) playNextAudioTime = 0;
      else ensurePlayAudioContext();
      pushPlayFpsAndAudio();
    }
    if (typeof d.fps === 'number' && d.fps > 0) {
      playBaseFps = d.fps;
      pushPlayFpsAndAudio();
    }
    if (typeof d.running === 'boolean') {
      if (d.running) ensurePlayAudioContext();
      setLivePlayRunning(d.running);
    }
    updatePlayUiControls();
  }
}

function togglePlayMode() {
  setPlayMode(!playModeActive);
}

function setPlayMode(active) {
  playModeActive = !!active;
  document.body.classList.toggle('play-mode', playModeActive);
  applyPlayScaleClass();
  const btn = document.getElementById('btnPlayModeToggle');
  if (btn) {
    btn.textContent = playModeActive ? '🔬 Exit Play' : '🕹 Play Mode';
    btn.classList.toggle('active', playModeActive);
  }
  if (playModeActive) {
    disconnectSse();
    setScreenMode('composite');
    startPlayStream();
    refreshPlaySlots();
    startGamepadPoll();
    syncPlayControlFromServer();
  } else {
    stopGamepadPoll();
    releaseAllPlayInputs();
    if (playRunning) setLivePlayRunning(false);
    stopPlayStream();
    applyLeanClasses();
    connectSse();
    refreshInspect(leanMode);
  }
  updatePlayUiControls();
}

function applyPlayScaleClass() {
  document.body.classList.remove('play-scale-2', 'play-scale-3', 'play-scale-fit');
  if (playModeActive) {
    document.body.classList.add('play-scale-' + (playScale === 'fit' ? 'fit' : playScale));
  }
}

function setPlayScale(val) {
  playScale = val || '3';
  localStorage.setItem('sylph.play.scale', playScale);
  applyPlayScaleClass();
}

function setPlayVideoFps(val) {
  playVideoFps = Math.max(15, Math.min(60, Number(val) || 60));
  localStorage.setItem('sylph.play.vfps', String(playVideoFps));
  if (playModeActive) {
    startPlayStream();
  }
}

function updatePlayUiControls() {
  document.body.classList.toggle('play-running', playRunning);
  const pp = document.getElementById('btnPlayPause');
  if (pp) {
    pp.textContent = playRunning ? '⏸ Pause' : '▶ Play';
    pp.classList.toggle('green', !playRunning);
    pp.classList.toggle('active', playRunning);
  }
  const au = document.getElementById('btnPlayAudio');
  if (au) {
    au.textContent = playAudioOn ? '🔊 Audio' : '🔇 Muted';
    au.classList.toggle('teal', playAudioOn);
  }
  const badge = document.getElementById('playFpsBadge');
  if (badge) {
    if (!playRunning) {
      badge.textContent = `PAUSED · f${playLatestFrameNo}`;
      badge.className = 'badge amber';
    } else {
      const fpsTxt = playMeasuredFps > 0 ? playMeasuredFps.toFixed(1) : String(effectivePlayFps());
      const kbTxt = playMeasuredAvgKb > 0 ? ` · ${playMeasuredAvgKb.toFixed(1)}KB` : '';
      badge.textContent = `${fpsTxt} fps${playTurboHeld ? ' 2×' : ''}${kbTxt} · f${playLatestFrameNo}`;
      badge.className = 'badge green';
    }
  }
  const fb = document.getElementById('frameBadge');
  if (fb && typeof playLatestFrameNo === 'number' && playLatestFrameNo >= 0) fb.textContent = 'frame: ' + playLatestFrameNo;
}

function effectivePlayFps() {
  return playTurboHeld ? 120 : playBaseFps;
}

async function syncPlayControlFromServer() {
  try {
    const r = await fetchApi('/api/play/control');
    const d = await r.json();
    if (d.ok) {
      playRunning = !!d.running;
      if (d.frame !== undefined) playLatestFrameNo = d.frame;
      if (d.rom_name) updateCurrentRomNameUi(d.rom_name);
      updatePlayUiControls();
    }
  } catch (e) { /* ignore */ }
}

async function toggleLivePlay() {
  ensurePlayAudioContext();
  await setLivePlayRunning(!playRunning);
}

async function setLivePlayRunning(running) {
  playRunning = !!running;
  if (!playRunning) {
    playHeldCodes.clear();
    playMouseHeldBtns.clear();
    playGamepadMask = 0;
    playTurboHeld = false;
    playNextAudioTime = 0;
    highlightPlayButtons(0);
  } else {
    ensurePlayAudioContext();
  }
  updatePlayUiControls();
  const payload = {
    running: playRunning,
    fps: effectivePlayFps(),
    audio: playAudioOn
  };
  // Never overwrite live /api/play/input from an async start request (avoids stuck buttons on
  // quick key tap-release); only force p1_mask: 0 explicitly when pausing.
  if (!playRunning) {
    payload.p1_mask = 0;
  }
  playControlPending++;
  try {
    const r = await fetchApi('/api/play/control', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload)
    });
    const d = await r.json();
    if (d.ok) {
      playRunning = !!d.running;
      if (playRunning) {
        const wantMask = computePlayMask();
        if (wantMask !== (d.p1_mask || 0)) {
          playLastSentMask = -1;
          syncPlayInputMask();
        } else {
          playLastSentMask = wantMask;
        }
      } else {
        playLastSentMask = 0;
      }
    }
  } catch (e) { /* ignore */ } finally {
    playControlPending = Math.max(0, playControlPending - 1);
  }
  updatePlayUiControls();
}

async function setPlaySpeed(fpsVal) {
  playBaseFps = Math.max(15, Math.min(120, Number(fpsVal) || 60));
  localStorage.setItem('sylph.play.fps', String(playBaseFps));
  await pushPlayFpsAndAudio();
}

async function togglePlayAudio() {
  playAudioOn = !playAudioOn;
  localStorage.setItem('sylph.play.audio', playAudioOn ? '1' : '0');
  if (playAudioOn) ensurePlayAudioContext();
  playNextAudioTime = 0;
  updatePlayUiControls();
  await pushPlayFpsAndAudio();
}

async function pushPlayFpsAndAudio() {
  try {
    await fetchApi('/api/play/control', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ fps: effectivePlayFps(), audio: playAudioOn })
    });
  } catch (e) { /* ignore */ }
  updatePlayUiControls();
}

function ensurePlayAudioContext() {
  if (!playAudioOn) return;
  try {
    if (!playAudioCtx) {
      const AC = window.AudioContext || window.webkitAudioContext;
      if (AC) playAudioCtx = new AC();
    }
    if (playAudioCtx && playAudioCtx.state === 'suspended') {
      playAudioCtx.resume().catch(() => {});
    }
  } catch (e) { /* ignore */ }
}

function schedulePcmAudio(bytes, byteOffset, byteLen) {
  if (!playAudioOn || !playAudioCtx || playAudioCtx.state !== 'running') return;
  if (effectivePlayFps() !== 60 || byteLen < 4) return;
  const pairs = byteLen >> 2;
  const buf = playAudioCtx.createBuffer(2, pairs, 32040);
  const chL = buf.getChannelData(0);
  const chR = buf.getChannelData(1);
  const view = new DataView(bytes.buffer, bytes.byteOffset + byteOffset, byteLen);
  for (let i = 0; i < pairs; i++) {
    chL[i] = view.getInt16(i * 4, true) / 32768.0;
    chR[i] = view.getInt16(i * 4 + 2, true) / 32768.0;
  }
  const now = playAudioCtx.currentTime;
  if (playNextAudioTime < now + 0.012 || playNextAudioTime > now + 0.18) {
    playNextAudioTime = now + 0.045;
  }
  const src = playAudioCtx.createBufferSource();
  src.buffer = buf;
  src.connect(playAudioCtx.destination);
  if (recAudioDest) src.connect(recAudioDest);
  src.start(playNextAudioTime);
  playNextAudioTime += buf.duration;
}

function computePlayMask() {
  let mask = playGamepadMask | playExternalMask;
  for (const code of playHeldCodes) {
    const btn = PLAY_KEY_TO_BTN[code];
    if (btn !== undefined) mask |= (1 << PLAY_BTN_BIT[btn]);
  }
  for (const btn of playMouseHeldBtns) {
    if (PLAY_BTN_BIT[btn] !== undefined) mask |= (1 << PLAY_BTN_BIT[btn]);
  }
  return mask & 0x0FFF;
}

function highlightPlayButtons(mask) {
  if (mask === playLastHighlightedMask) return;
  const changed = mask ^ playLastHighlightedMask;
  playLastHighlightedMask = mask;
  for (const [btn, bit] of Object.entries(PLAY_BTN_BIT)) {
    const bitMask = 1 << bit;
    if ((changed & bitMask) === 0) continue;
    const on = (mask & bitMask) !== 0;
    const cap = playKeyCapEls[btn];
    if (cap) cap.classList.toggle('pressed', on);
    const svgEl = playPadSvgEls[btn];
    if (svgEl) svgEl.classList.toggle('pressed', on);
  }
}

function flushPlayInputQueue() {
  if (playInputInFlight || playInputQueuedMask === null) return;
  const maskToSend = playInputQueuedMask;
  playInputQueuedMask = null;
  playInputInFlight = true;
  fetchApi('/api/play/input', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ p1_mask: maskToSend })
  }).catch(() => {}).finally(() => {
    playInputInFlight = false;
    if (playInputQueuedMask !== null) flushPlayInputQueue();
  });
}

function syncPlayInputMask() {
  const mask = computePlayMask();
  highlightPlayButtons(mask);
  if (mask === playLastSentMask) return;
  playLastSentMask = mask;
  playInputQueuedMask = mask;
  flushPlayInputQueue();
}

function releaseAllPlayInputs() {
  playHeldCodes.clear();
  playMouseHeldBtns.clear();
  playGamepadMask = 0;
  playExternalMask = 0;
  if (playTurboHeld) {
    playTurboHeld = false;
    pushPlayFpsAndAudio();
  }
  highlightPlayButtons(0);
  if (playLastSentMask !== 0 || playInputInFlight || playInputQueuedMask !== null) {
    playLastSentMask = 0;
    playInputQueuedMask = 0;
    flushPlayInputQueue();
  }
}

function onPlayKeyDown(ev) {
  if (!playModeActive) return;
  if (isRomSwapModalOpen()) {
    if (ev.code === 'Escape') closeRomSwapModal();
    return;
  }
  if (isTypingTarget(ev.target)) return;
  if (ev.ctrlKey || ev.metaKey || ev.altKey) return;

  if (ev.code === 'Space') {
    ev.preventDefault();
    if (!ev.repeat) toggleLivePlay();
    return;
  }
  if (ev.code === 'Tab') {
    ev.preventDefault();
    if (!playTurboHeld) {
      playTurboHeld = true;
      pushPlayFpsAndAudio();
    }
    return;
  }
  if (ev.code === 'Backspace') {
    ev.preventDefault();
    if (!ev.repeat) playRewindStep();
    return;
  }

  const btn = PLAY_KEY_TO_BTN[ev.code];
  if (!btn) return;
  ev.preventDefault();
  ensurePlayAudioContext();
  if (!playHeldCodes.has(ev.code)) {
    playHeldCodes.add(ev.code);
    syncPlayInputMask();
    if (!playRunning) {
      setLivePlayRunning(true);
    }
  }
}

function onPlayKeyUp(ev) {
  if (!playModeActive) return;
  if (ev.code === 'Tab') {
    ev.preventDefault();
    if (playTurboHeld) {
      playTurboHeld = false;
      pushPlayFpsAndAudio();
    }
    return;
  }
  if (playHeldCodes.delete(ev.code)) {
    ev.preventDefault();
    syncPlayInputMask();
  }
}

function startGamepadPoll() {
  if (playGamepadRaf !== null) return;
  const poll = () => {
    if (!playModeActive) { playGamepadRaf = null; return; }
    let gmask = 0;
    const pads = navigator.getGamepads ? navigator.getGamepads() : [];
    const pad = pads && pads[0];
    if (pad) {
      const b = pad.buttons || [];
      const axX = (pad.axes && pad.axes[0]) || 0;
      const axY = (pad.axes && pad.axes[1]) || 0;
      if (b[0]?.pressed) gmask |= (1 << PLAY_BTN_BIT.B);
      if (b[1]?.pressed) gmask |= (1 << PLAY_BTN_BIT.A);
      if (b[2]?.pressed) gmask |= (1 << PLAY_BTN_BIT.Y);
      if (b[3]?.pressed) gmask |= (1 << PLAY_BTN_BIT.X);
      if (b[4]?.pressed) gmask |= (1 << PLAY_BTN_BIT.L);
      if (b[5]?.pressed) gmask |= (1 << PLAY_BTN_BIT.R);
      if (b[8]?.pressed) gmask |= (1 << PLAY_BTN_BIT.Select);
      if (b[9]?.pressed) gmask |= (1 << PLAY_BTN_BIT.Start);
      if (b[12]?.pressed || axY < -0.45) gmask |= (1 << PLAY_BTN_BIT.Up);
      if (b[13]?.pressed || axY > 0.45) gmask |= (1 << PLAY_BTN_BIT.Down);
      if (b[14]?.pressed || axX < -0.45) gmask |= (1 << PLAY_BTN_BIT.Left);
      if (b[15]?.pressed || axX > 0.45) gmask |= (1 << PLAY_BTN_BIT.Right);
    }
    if (gmask !== playGamepadMask) {
      playGamepadMask = gmask;
      syncPlayInputMask();
      if (gmask && !playRunning) setLivePlayRunning(true);
    }
    playGamepadRaf = requestAnimationFrame(poll);
  };
  playGamepadRaf = requestAnimationFrame(poll);
}

function stopGamepadPoll() {
  if (playGamepadRaf !== null) {
    cancelAnimationFrame(playGamepadRaf);
    playGamepadRaf = null;
  }
}

function lz4Decompress(src, srcOff, srcLen, dst, dstMax) {
  let ip = srcOff;
  const ipEnd = srcOff + srcLen;
  let op = 0;
  while (ip < ipEnd) {
    const token = src[ip++];
    let litLen = token >>> 4;
    if (litLen === 15) {
      let b;
      do { b = src[ip++]; litLen += b; } while (b === 255 && ip < ipEnd);
    }
    if (litLen > 0) {
      dst.set(src.subarray(ip, ip + litLen), op);
      ip += litLen;
      op += litLen;
    }
    if (ip >= ipEnd) break;
    const offset = src[ip] | (src[ip + 1] << 8);
    ip += 2;
    let matchLen = (token & 0x0F) + 4;
    if ((token & 0x0F) === 15) {
      let b;
      do { b = src[ip++]; matchLen += b; } while (b === 255 && ip < ipEnd);
    }
    let ref = op - offset;
    const end = op + matchLen < dstMax ? op + matchLen : dstMax;
    if (offset === 1) {
      dst.fill(dst[ref], op, end);
      op = end;
    } else {
      while (op < end) {
        dst[op++] = dst[ref++];
      }
    }
  }
  return op;
}

function createPlayDecoderState(targetCtx) {
  const imageData = targetCtx.createImageData(256, 224);
  return {
    ctx: targetCtx,
    imageData,
    frameU32: new Uint32Array(imageData.data.buffer),
    idxBuf: new Uint8Array(57344),
    xorScratch: new Uint8Array(57344),
    rgb555Scratch: new Uint8Array(57344 * 2),
    palU32: new Uint32Array(256)
  };
}

function decodePlayVideoIntoState(st, codec, bytes, byteOffset, byteLen) {
  if (codec === 4) {
    // CODEC_NO_CHANGE: framebuffer is identical to previous frame.
    return false;
  }
  if (codec === 1 || codec === 2) {
    // CODEC_IDX_LZ4 (1) or CODEC_IDX_XOR_LZ4 (2)
    const palSize = bytes[byteOffset] | (bytes[byteOffset + 1] << 8);
    let pOff = byteOffset + 2;
    for (let k = 0; k < palSize; k++) {
      const px = (bytes[pOff] | (bytes[pOff + 1] << 8)) & 0x7FFF;
      pOff += 2;
      st.palU32[k] = RGB555_LUT[px];
    }
    const lzOff = pOff;
    const lzLen = byteLen - (2 + palSize * 2);
    if (codec === 1) {
      lz4Decompress(bytes, lzOff, lzLen, st.idxBuf, 57344);
      for (let i = 0; i < 57344; i++) {
        st.frameU32[i] = st.palU32[st.idxBuf[i]];
      }
    } else {
      lz4Decompress(bytes, lzOff, lzLen, st.xorScratch, 57344);
      for (let i = 0; i < 57344; i++) {
        const idx = st.idxBuf[i] ^ st.xorScratch[i];
        st.idxBuf[i] = idx;
        st.frameU32[i] = st.palU32[idx];
      }
    }
    return true;
  }
  if (codec === 3) {
    // CODEC_RGB555_LZ4 (>256-color fallback)
    lz4Decompress(bytes, byteOffset, byteLen, st.rgb555Scratch, 114688);
    for (let i = 0; i < 57344; i++) {
      const px = (st.rgb555Scratch[i * 2] | (st.rgb555Scratch[i * 2 + 1] << 8)) & 0x7FFF;
      st.frameU32[i] = RGB555_LUT[px];
    }
    return true;
  }
  // CODEC_RGB555_RLE (0, legacy fallback)
  const view = new DataView(bytes.buffer, bytes.byteOffset + byteOffset, byteLen);
  const wordCount = byteLen >> 1;
  let src = 0;
  let dst = 0;
  while (src < wordCount && dst < 57344) {
    const w = view.getUint16(src * 2, true);
    src++;
    if (w & 0x8000) {
      const count = w & 0x7FFF;
      const px = view.getUint16(src * 2, true) & 0x7FFF;
      src++;
      const rgba = RGB555_LUT[px];
      const end = dst + count < 57344 ? dst + count : 57344;
      st.frameU32.fill(rgba, dst, end);
      dst = end;
    } else {
      st.frameU32[dst++] = RGB555_LUT[w];
    }
  }
  return true;
}

const mainPlayDecoder = {
  frameU32: playFrameU32,
  idxBuf: playIdxBuf,
  xorScratch: playXorScratch,
  rgb555Scratch: playRgb555Scratch,
  palU32: playPalU32
};

function decodePlayVideoIntoFrameBuf(codec, bytes, byteOffset, byteLen) {
  return decodePlayVideoIntoState(mainPlayDecoder, codec, bytes, byteOffset, byteLen);
}

function stopPlayStream() {
  if (playStreamAbort) {
    playStreamAbort.abort();
    playStreamAbort = null;
  }
  playStreamConnected = false;
}

async function startPlayStream(isReconnect = false) {
  stopPlayStream();
  const ctrl = new AbortController();
  playStreamAbort = ctrl;
  try {
    const resp = await fetch(withRegionQuery(`/api/play/stream?vfps=${playVideoFps}`), { signal: ctrl.signal, cache: 'no-store' });
    if (!resp.ok || !resp.body) throw new Error('HTTP ' + resp.status);
    playStreamConnected = true;
    if (isReconnect) {
      syncPlayControlFromServer();
      refreshPlaySlots();
    }
    const reader = resp.body.getReader();
    let acc = new Uint8Array(0);
    let accLen = 0;
    while (playModeActive && !ctrl.signal.aborted) {
      const { done, value } = await reader.read();
      if (done) break;
      if (value && value.length > 0) {
        if (accLen + value.length > acc.length) {
          const grown = new Uint8Array(Math.max(acc.length * 2, accLen + value.length, 262144));
          grown.set(acc.subarray(0, accLen), 0);
          acc = grown;
        }
        acc.set(value, accLen);
        accLen += value.length;

        let offset = 0;
        let needPaint = false;
        let packetsInBatch = 0;
        let lastMaskInBatch = playLastHighlightedMask;
        let lastServerRunningInBatch = playRunning;
        const prevFrameNo = playLatestFrameNo;
        while (accLen - offset >= 20) {
          const hdr = new DataView(acc.buffer, acc.byteOffset + offset, 20);
          const magic = hdr.getUint32(0, true);
          if (magic !== 0x504C5953) {
            offset = accLen; // resync drop
            break;
          }
          const frameNo = hdr.getInt32(4, true);
          const flagsAndMask = hdr.getUint32(8, true);
          const p1Mask = flagsAndMask & 0x0FFF;
          const codec = (flagsAndMask >>> 16) & 0x0F;
          const serverRunning = (flagsAndMask & (1 << 20)) !== 0;
          const videoLen = hdr.getUint32(12, true);
          const audioLen = hdr.getUint32(16, true);
          const totalLen = 20 + videoLen + audioLen;
          if (accLen - offset < totalLen) break;

          if (decodePlayVideoIntoFrameBuf(codec, acc, offset + 20, videoLen)) {
            needPaint = true;
          }
          if (audioLen > 0) {
            schedulePcmAudio(acc, offset + 20 + videoLen, audioLen);
          }
          playLatestFrameNo = frameNo;
          lastMaskInBatch = p1Mask;
          lastServerRunningInBatch = serverRunning;
          packetsInBatch++;
          playFpsWindowCount++;
          playFpsWindowBytes += totalLen;
          offset += totalLen;
        }
        if (needPaint) {
          ctx.putImageData(playFrameImageData, 0, 0);
          if (recActive) recCaptureFrameFromU32(playFrameU32);
        }
        highlightPlayButtons(lastMaskInBatch);

        let uiDirty = false;
        if (packetsInBatch > 0 && playControlPending === 0 && lastServerRunningInBatch !== playRunning) {
          playRunning = lastServerRunningInBatch;
          if (!playRunning) {
            playHeldCodes.clear();
            playMouseHeldBtns.clear();
            playGamepadMask = 0;
            playTurboHeld = false;
            playNextAudioTime = 0;
            playLastSentMask = 0;
            highlightPlayButtons(0);
          }
          uiDirty = true;
        }
        if (packetsInBatch > 0 && !playRunning && playLatestFrameNo !== prevFrameNo) {
          uiDirty = true;
          if (prevFrameNo > 0 && playLatestFrameNo < prevFrameNo) {
            refreshPlaySlots();
          }
        }
        const now = performance.now();
        if (now - playFpsWindowStart >= 450 && playFpsWindowCount > 0) {
          playMeasuredFps = (playFpsWindowCount * 1000.0) / (now - playFpsWindowStart);
          playMeasuredAvgKb = (playFpsWindowBytes / playFpsWindowCount) / 1024.0;
          playFpsWindowStart = now;
          playFpsWindowCount = 0;
          playFpsWindowBytes = 0;
          uiDirty = true;
        }
        if (uiDirty) {
          updatePlayUiControls();
        }
        if (offset > 0) {
          acc.copyWithin(0, offset, accLen);
          accLen -= offset;
        }
      }
    }
  } catch (e) {
    // Reconnect handled uniformly in finally (covers both network errors and clean server restart EOF).
  } finally {
    if (playStreamAbort === ctrl) {
      playStreamConnected = false;
      if (playModeActive && !ctrl.signal.aborted) {
        if (playRunning) {
          playRunning = false;
          releaseAllPlayInputs();
          updatePlayUiControls();
        }
        setTimeout(() => {
          if (playModeActive && playStreamAbort === ctrl) startPlayStream(true);
        }, 600);
      }
    }
  }
}

async function refreshPlaySlots() {
  const sel = document.getElementById('playSlotSelect');
  if (!sel) return;
  try {
    const r = await fetchApi('/api/tool', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ tool: 'sylph_state', args: { op: 'list' } })
    });
    const d = await r.json();
    const slots = (d.result && d.result.slots) || [];
    const activeSlot = d.result && d.result.active_slot;
    const prev = sel.value;
    sel.innerHTML = '';
    for (const s of slots) {
      const id = typeof s === 'string' ? s : (s.slot || s.name || s.id);
      const title = (typeof s === 'object' && s.title) ? `${id} — ${s.title}` : id;
      const opt = document.createElement('option');
      opt.value = id;
      opt.textContent = title;
      sel.appendChild(opt);
    }
    if (activeSlot && [...sel.options].some(o => o.value === activeSlot)) {
      sel.value = activeSlot;
    } else if (prev && [...sel.options].some(o => o.value === prev)) {
      sel.value = prev;
    }
  } catch (e) { /* ignore */ }
}

async function playLoadSelectedSlot() {
  const sel = document.getElementById('playSlotSelect');
  if (!sel || !sel.value) return;
  playNextAudioTime = 0;
  releaseAllPlayInputs();
  try {
    const r = await fetchApi('/api/tool', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ tool: 'sylph_state', args: { op: 'load', slot: sel.value } })
    });
    const d = await r.json();
    if (!d.ok) {
      alert(`Failed to load state "${sel.value}": ${d.error || 'unknown error'}`);
      return;
    }
    playRunning = false;
    if (d.result && typeof d.result.frame === 'number') {
      playLatestFrameNo = d.result.frame;
    }
    updatePlayUiControls();
  } catch (e) {
    alert(`Failed to load state "${sel.value}": ${e}`);
  }
}

async function playQuickSave() {
  await fetchApi('/api/tool', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ tool: 'sylph_state', args: { op: 'save', slot: 'quick_play', title: 'Quick Play Checkpoint' } })
  });
  await refreshPlaySlots();
  const sel = document.getElementById('playSlotSelect');
  if (sel) sel.value = 'quick_play';
}

async function playRewindStep() {
  playNextAudioTime = 0;
  try {
    const r = await fetchApi('/api/tool', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ tool: 'sylph_state', args: { op: 'scrub', delta: -6 } })
    });
    const d = await r.json();
    if (d.ok && d.result && typeof d.result.frame === 'number') {
      playRunning = false;
      playLatestFrameNo = d.result.frame;
      updatePlayUiControls();
    }
  } catch (e) { /* ignore */ }
}

// =====================================================================================
// Gameplay Recorder: 60 FPS Video (.webm/.mp4 + live S-DSP audio) & Pure-JS GIF89a
// =====================================================================================
const REC_MAX_GIF_FRAMES = 1800; // cap raw 256x224 GIF frames (~30-60s active motion)
let recActive = false;
let recStartTimeMs = 0;
let recElapsedMs = 0;
let recFrameCount = 0;
let recTimerId = null;
let recMediaRecorder = null;
let recVideoChunks = [];
let recVideoBlob = null;
let recVideoMime = '';
let recVideoExt = 'webm';
let recAudioDest = null;
let recScaledCanvas = null;
let recScaledCtx = null;
let recGifFrames = []; // [{ pixels: Uint32Array(57344), tMs: number }]
let recGifExporting = false;

function recGameSlug() {
  const badge = document.getElementById('cartTitleBadge');
  const raw = (badge && badge.textContent ? badge.textContent : 'snes')
    .replace(/^ROM:\s*/i, '')
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, '-')
    .replace(/^-+|-+$/g, '');
  return raw || 'snes';
}

function recTimestampTag() {
  const d = new Date();
  const p = (n) => String(n).padStart(2, '0');
  return `${d.getFullYear()}${p(d.getMonth() + 1)}${p(d.getDate())}-${p(d.getHours())}${p(d.getMinutes())}${p(d.getSeconds())}`;
}

function recFormatDuration(ms) {
  const totalSec = Math.max(0, Math.floor(ms / 1000));
  const m = Math.floor(totalSec / 60);
  const s = totalSec % 60;
  return `${m}:${String(s).padStart(2, '0')}`;
}

function updateRecUi() {
  const btnPlay = document.getElementById('btnPlayRec');
  const btnTop = document.getElementById('btnTopRec');
  const badgePlay = document.getElementById('playRecBadge');
  const badgeTop = document.getElementById('topRecBadge');
  const label = recActive ? '⏹ Stop' : '⏺ Rec';
  const badgeTxt = `● ${recFormatDuration(recActive ? (performance.now() - recStartTimeMs) : recElapsedMs)} · ${recFrameCount}f`;
  for (const b of [btnPlay, btnTop]) {
    if (!b) continue;
    b.textContent = label;
    b.classList.toggle('rec-active', recActive);
  }
  for (const bg of [badgePlay, badgeTop]) {
    if (!bg) continue;
    bg.style.display = recActive ? 'inline-flex' : 'none';
    if (recActive) bg.textContent = badgeTxt;
  }
}

function pickRecorderMime() {
  if (typeof MediaRecorder === 'undefined') return { mime: '', ext: 'webm' };
  const candidates = [
    { mime: 'video/webm;codecs=vp9,opus', ext: 'webm' },
    { mime: 'video/webm;codecs=vp8,opus', ext: 'webm' },
    { mime: 'video/webm', ext: 'webm' },
    { mime: 'video/mp4;codecs=avc1.42E01E,mp4a.40.2', ext: 'mp4' },
    { mime: 'video/mp4', ext: 'mp4' }
  ];
  for (const c of candidates) {
    try {
      if (MediaRecorder.isTypeSupported(c.mime)) return c;
    } catch (e) { /* ignore */ }
  }
  return { mime: '', ext: 'webm' };
}

function toggleRecording() {
  if (recActive) {
    stopRecording();
  } else {
    startRecording();
  }
}

function startRecording() {
  if (recActive) return;
  recVideoChunks = [];
  recVideoBlob = null;
  recGifFrames = [];
  recFrameCount = 0;
  recStartTimeMs = performance.now();
  recElapsedMs = 0;
  recActive = true;

  // Offscreen 2x nearest-neighbor canvas for razor-sharp 512x448 video capture
  if (!recScaledCanvas) {
    recScaledCanvas = document.createElement('canvas');
    recScaledCanvas.width = 512;
    recScaledCanvas.height = 448;
    recScaledCtx = recScaledCanvas.getContext('2d');
    if (recScaledCtx) recScaledCtx.imageSmoothingEnabled = false;
  }
  if (recScaledCtx) {
    recScaledCtx.imageSmoothingEnabled = false;
    recScaledCtx.drawImage(canvas, 0, 0, 512, 448);
  }

  // Start MediaRecorder with canvas video stream + optional live Web Audio S-DSP track
  recMediaRecorder = null;
  recAudioDest = null;
  if (typeof MediaRecorder !== 'undefined' && recScaledCanvas && recScaledCanvas.captureStream) {
    try {
      const videoStream = recScaledCanvas.captureStream(60);
      const tracks = [...videoStream.getVideoTracks()];
      if (playAudioOn) {
        ensurePlayAudioContext();
        if (playAudioCtx && typeof playAudioCtx.createMediaStreamDestination === 'function') {
          recAudioDest = playAudioCtx.createMediaStreamDestination();
          tracks.push(...recAudioDest.stream.getAudioTracks());
        }
      }
      const combined = new MediaStream(tracks);
      const chosen = pickRecorderMime();
      recVideoMime = chosen.mime;
      recVideoExt = chosen.ext;
      const opts = chosen.mime ? { mimeType: chosen.mime, videoBitsPerSecond: 4_000_000 } : { videoBitsPerSecond: 4_000_000 };
      const mr = new MediaRecorder(combined, opts);
      mr.ondataavailable = (ev) => {
        if (ev.data && ev.data.size > 0) recVideoChunks.push(ev.data);
      };
      mr.onstop = () => {
        const type = recVideoMime || (recVideoChunks[0] && recVideoChunks[0].type) || 'video/webm';
        recVideoBlob = recVideoChunks.length > 0 ? new Blob(recVideoChunks, { type }) : null;
        if (type.includes('mp4')) recVideoExt = 'mp4';
        else recVideoExt = 'webm';
        refreshRecExportModal();
      };
      mr.start(250);
      recMediaRecorder = mr;
    } catch (e) {
      recMediaRecorder = null;
      recAudioDest = null;
    }
  }

  // Capture initial frame immediately so even a short recording has at least 1 frame
  recCaptureFrameFromCanvas();
  if (recTimerId) clearInterval(recTimerId);
  recTimerId = setInterval(updateRecUi, 250);
  updateRecUi();
}

function stopRecording() {
  if (!recActive) return;
  recActive = false;
  recElapsedMs = Math.max(1, performance.now() - recStartTimeMs);
  if (recTimerId) {
    clearInterval(recTimerId);
    recTimerId = null;
  }
  recAudioDest = null;
  if (recMediaRecorder && recMediaRecorder.state !== 'inactive') {
    try {
      recMediaRecorder.stop();
    } catch (e) { /* ignore */ }
  }
  updateRecUi();
  openRecExportModal();
}

function recCaptureFrameFromU32(u32) {
  if (!recActive) return;
  if (recScaledCtx) {
    recScaledCtx.imageSmoothingEnabled = false;
    recScaledCtx.drawImage(canvas, 0, 0, 512, 448);
  }
  recFrameCount++;
  const tMs = performance.now() - recStartTimeMs;
  if (recGifFrames.length < REC_MAX_GIF_FRAMES) {
    // Deduplicate identical consecutive frames to save RAM
    const prev = recGifFrames.length > 0 ? recGifFrames[recGifFrames.length - 1] : null;
    if (prev && u32Equal(prev.pixels, u32)) {
      return;
    }
    recGifFrames.push({ pixels: new Uint32Array(u32), tMs });
  }
}

function recCaptureFrameFromCanvas() {
  if (!recActive) return;
  try {
    const imgData = ctx.getImageData(0, 0, 256, 224);
    const u32 = new Uint32Array(imgData.data.buffer);
    recCaptureFrameFromU32(u32);
  } catch (e) { /* ignore */ }
}

function u32Equal(a, b) {
  for (let i = 0; i < a.length; i++) {
    if (a[i] !== b[i]) return false;
  }
  return true;
}

function openRecExportModal() {
  const modal = document.getElementById('recExportModal');
  if (!modal) return;
  refreshRecExportModal();
  modal.classList.add('open');
}

function closeRecExportModal() {
  const modal = document.getElementById('recExportModal');
  if (modal) modal.classList.remove('open');
}

function discardRecording() {
  recVideoChunks = [];
  recVideoBlob = null;
  recGifFrames = [];
  recFrameCount = 0;
  recElapsedMs = 0;
  const prog = document.getElementById('recGifProgress');
  if (prog) prog.textContent = '';
  closeRecExportModal();
}

function refreshRecExportModal() {
  const sum = document.getElementById('recExportSummary');
  const vMeta = document.getElementById('recVideoMeta');
  const btnVid = document.getElementById('btnRecDownloadVideo');
  const gMeta = document.getElementById('recGifMeta');
  const btnGif = document.getElementById('btnRecExportGif');

  const sec = (recElapsedMs / 1000).toFixed(1);
  if (sum) {
    sum.textContent = `Duration: ${sec}s · ${recFrameCount} painted frames (${recGifFrames.length} unique keyframes captured for GIF)`;
  }
  if (btnVid && vMeta) {
    if (recVideoBlob && recVideoBlob.size > 0) {
      const kb = (recVideoBlob.size / 1024).toFixed(1);
      vMeta.textContent = `Ready: ${recVideoBlob.type || 'video/' + recVideoExt} · ${kb} KB (512×448 crisp nearest-neighbor${playAudioOn ? ' + S-DSP audio' : ''})`;
      btnVid.textContent = `⬇ Download .${recVideoExt}`;
      btnVid.disabled = false;
    } else if (recMediaRecorder && recMediaRecorder.state !== 'inactive') {
      vMeta.textContent = 'Finalizing video container...';
      btnVid.disabled = true;
    } else {
      vMeta.textContent = 'MediaRecorder unavailable in this browser (use Animated GIF export below).';
      btnVid.disabled = true;
    }
  }
  if (btnGif && gMeta) {
    btnGif.disabled = recGifFrames.length === 0 || recGifExporting;
    gMeta.textContent = recGifFrames.length > 0
      ? `Pure-JS GIF89a encoder (256-color lossless/quantized LZW + dirty-rect · ${recGifFrames.length} keyframes)`
      : 'No frames captured yet.';
  }
}

function triggerBlobDownload(blob, filename) {
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = filename;
  document.body.appendChild(a);
  a.click();
  a.remove();
  setTimeout(() => URL.revokeObjectURL(url), 5000);
}

function downloadRecordedVideo() {
  if (!recVideoBlob) return;
  const filename = `sylph-${recGameSlug()}-${recTimestampTag()}.${recVideoExt}`;
  triggerBlobDownload(recVideoBlob, filename);
}

// Pure-JS GIF89a Encoder (zero dependencies, 256-color exact/quantized LCT + dirty-rect + LZW)
const SylphGifEncoder = (() => {
  function writeU16(out, v) {
    out.push(v & 0xFF, (v >> 8) & 0xFF);
  }

  function lzwEncode(indices, minCodeSize, out) {
    const clearCode = 1 << minCodeSize;
    const eoiCode = clearCode + 1;
    out.push(minCodeSize);

    // Byte-packed sub-block writer (max 255 bytes per sub-block)
    const block = new Uint8Array(256);
    let blockLen = 0;
    let bitBuf = 0;
    let bitCount = 0;

    function flushBlock() {
      if (blockLen > 0) {
        out.push(blockLen);
        for (let i = 0; i < blockLen; i++) out.push(block[i]);
        blockLen = 0;
      }
    }

    function emitCode(code, codeSize) {
      bitBuf |= (code << bitCount);
      bitCount += codeSize;
      while (bitCount >= 8) {
        block[blockLen++] = bitBuf & 0xFF;
        bitBuf >>>= 8;
        bitCount -= 8;
        if (blockLen === 255) flushBlock();
      }
    }

    // Open-addressed hash table (size 8192) for fast (prefix << 8 | suffix) -> code lookup
    const TABLE_SIZE = 8192;
    const keys = new Int32Array(TABLE_SIZE).fill(-1);
    const vals = new Int16Array(TABLE_SIZE);
    let codeSize = minCodeSize + 1;
    let nextCode = eoiCode + 1;

    function resetTable() {
      keys.fill(-1);
      codeSize = minCodeSize + 1;
      nextCode = eoiCode + 1;
    }

    emitCode(clearCode, codeSize);
    if (indices.length === 0) {
      emitCode(eoiCode, codeSize);
    } else {
      let prefix = indices[0];
      for (let i = 1; i < indices.length; i++) {
        const suffix = indices[i];
        const key = (prefix << 8) | suffix;
        let slot = ((key * 2654435761) >>> 19) & (TABLE_SIZE - 1);
        let found = -1;
        while (keys[slot] !== -1) {
          if (keys[slot] === key) {
            found = vals[slot];
            break;
          }
          slot = (slot + 1) & (TABLE_SIZE - 1);
        }
        if (found !== -1) {
          prefix = found;
        } else {
          emitCode(prefix, codeSize);
          if (nextCode < 4096) {
            keys[slot] = key;
            vals[slot] = nextCode++;
            if (nextCode > (1 << codeSize) && codeSize < 12) {
              codeSize++;
            }
          } else {
            emitCode(clearCode, codeSize);
            resetTable();
          }
          prefix = suffix;
        }
      }
      emitCode(prefix, codeSize);
      emitCode(eoiCode, codeSize);
    }

    if (bitCount > 0) {
      block[blockLen++] = bitBuf & 0xFF;
    }
    flushBlock();
    out.push(0); // block terminator
  }

  function buildPaletteAndIndices(u32, rx, ry, rw, rh, scale) {
    const outW = rw * scale;
    const outH = rh * scale;
    const indices = new Uint8Array(outW * outH);
    const colorToIdx = new Map();
    const palRgb = [];

    // First pass: check if unique colors <= 256 (almost always true on SNES!)
    let overflow = false;
    for (let y = 0; y < rh && !overflow; y++) {
      const rowOff = (ry + y) * 256 + rx;
      for (let x = 0; x < rw; x++) {
        const c = u32[rowOff + x] & 0x00FFFFFF;
        if (!colorToIdx.has(c)) {
          if (palRgb.length >= 256) {
            overflow = true;
            break;
          }
          colorToIdx.set(c, palRgb.length);
          palRgb.push(c);
        }
      }
    }

    if (overflow) {
      // >256 colors (color-math blend): popularity quantize top 256 RGB555 buckets + nearest lookup
      const counts = new Int32Array(32768);
      for (let y = 0; y < rh; y++) {
        const rowOff = (ry + y) * 256 + rx;
        for (let x = 0; x < rw; x++) {
          const c = u32[rowOff + x];
          const k5 = (((c & 0xFF) >> 3) << 10) | ((((c >> 8) & 0xFF) >> 3) << 5) | (((c >> 16) & 0xFF) >> 3);
          counts[k5]++;
        }
      }
      const buckets = [];
      for (let k = 0; k < 32768; k++) {
        if (counts[k] > 0) buckets.push(k);
      }
      buckets.sort((a, b) => counts[b] - counts[a]);
      palRgb.length = 0;
      colorToIdx.clear();
      const palN = Math.min(256, buckets.length);
      for (let i = 0; i < palN; i++) {
        const k = buckets[i];
        const r = ((k >> 10) & 31) << 3;
        const g = ((k >> 5) & 31) << 3;
        const b = (k & 31) << 3;
        palRgb.push((b << 16) | (g << 8) | r);
      }
      const lut5 = new Uint8Array(32768);
      for (let i = 0; i < buckets.length; i++) {
        const k = buckets[i];
        if (i < palN) {
          lut5[k] = i;
        } else {
          const r = ((k >> 10) & 31) << 3;
          const g = ((k >> 5) & 31) << 3;
          const b = (k & 31) << 3;
          let best = 0, bestD = 1e9;
          for (let j = 0; j < palN; j++) {
            const pc = palRgb[j];
            const dr = r - (pc & 0xFF);
            const dg = g - ((pc >> 8) & 0xFF);
            const db = b - ((pc >> 16) & 0xFF);
            const d = dr * dr + dg * dg + db * db;
            if (d < bestD) { bestD = d; best = j; }
          }
          lut5[k] = best;
        }
      }
      for (let y = 0; y < rh; y++) {
        const rowOff = (ry + y) * 256 + rx;
        for (let x = 0; x < rw; x++) {
          const c = u32[rowOff + x];
          const k5 = (((c & 0xFF) >> 3) << 10) | ((((c >> 8) & 0xFF) >> 3) << 5) | (((c >> 16) & 0xFF) >> 3);
          const idx = lut5[k5];
          if (scale === 1) {
            indices[y * outW + x] = idx;
          } else {
            const dy = y * 2, dx = x * 2;
            indices[dy * outW + dx] = idx;
            indices[dy * outW + dx + 1] = idx;
            indices[(dy + 1) * outW + dx] = idx;
            indices[(dy + 1) * outW + dx + 1] = idx;
          }
        }
      }
    } else {
      for (let y = 0; y < rh; y++) {
        const rowOff = (ry + y) * 256 + rx;
        for (let x = 0; x < rw; x++) {
          const idx = colorToIdx.get(u32[rowOff + x] & 0x00FFFFFF);
          if (scale === 1) {
            indices[y * outW + x] = idx;
          } else {
            const dy = y * 2, dx = x * 2;
            indices[dy * outW + dx] = idx;
            indices[dy * outW + dx + 1] = idx;
            indices[(dy + 1) * outW + dx] = idx;
            indices[(dy + 1) * outW + dx + 1] = idx;
          }
        }
      }
    }

    // Power-of-two Local Color Table size (minimum 4 entries -> bits = 2)
    let bits = 2;
    while ((1 << bits) < palRgb.length && bits < 8) bits++;
    const lctCount = 1 << bits;
    return { palRgb, lctCount, bits, indices };
  }

  function computeDirtyRect(prev, cur) {
    if (!prev) return { x: 0, y: 0, w: 256, h: 224 };
    let minX = 256, minY = 224, maxX = -1, maxY = -1;
    for (let y = 0; y < 224; y++) {
      const off = y * 256;
      for (let x = 0; x < 256; x++) {
        if (prev[off + x] !== cur[off + x]) {
          if (x < minX) minX = x;
          if (x > maxX) maxX = x;
          if (y < minY) minY = y;
          if (y > maxY) maxY = y;
        }
      }
    }
    if (maxX < minX) return { x: 0, y: 0, w: 1, h: 1 };
    return { x: minX, y: minY, w: maxX - minX + 1, h: maxY - minY + 1 };
  }

  function encodeHeader(width, height) {
    const out = [
      0x47, 0x49, 0x46, 0x38, 0x39, 0x61 // "GIF89a"
    ];
    writeU16(out, width);
    writeU16(out, height);
    out.push(0x70, 0x00, 0x00); // no GCT, 8-bit color res
    // NETSCAPE2.0 infinite loop extension
    out.push(
      0x21, 0xFF, 0x0B,
      0x4E, 0x45, 0x54, 0x53, 0x43, 0x41, 0x50, 0x45, 0x32, 0x2E, 0x30,
      0x03, 0x01, 0x00, 0x00, 0x00
    );
    return out;
  }

  function encodeFrame(out, curPixels, prevPixels, delayCs, scale) {
    const rect = computeDirtyRect(prevPixels, curPixels);
    const { palRgb, lctCount, bits, indices } = buildPaletteAndIndices(
      curPixels, rect.x, rect.y, rect.w, rect.h, scale);

    // Graphic Control Extension (disposal=1 keep previous, delay in centiseconds)
    out.push(0x21, 0xF9, 0x04, 0x04);
    writeU16(out, Math.max(2, Math.min(65535, delayCs)));
    out.push(0x00, 0x00);

    // Image Descriptor
    out.push(0x2C);
    writeU16(out, rect.x * scale);
    writeU16(out, rect.y * scale);
    writeU16(out, rect.w * scale);
    writeU16(out, rect.h * scale);
    out.push(0x80 | (bits - 1)); // Local Color Table present

    // Local Color Table (R, G, B)
    for (let i = 0; i < lctCount; i++) {
      const c = i < palRgb.length ? palRgb[i] : 0;
      out.push(c & 0xFF, (c >> 8) & 0xFF, (c >> 16) & 0xFF);
    }

    lzwEncode(indices, Math.max(2, bits), out);
  }

  return { encodeHeader, encodeFrame };
})();

async function exportRecordedGif() {
  if (recGifExporting || recGifFrames.length === 0) return;
  recGifExporting = true;
  refreshRecExportModal();
  const prog = document.getElementById('recGifProgress');
  try {
    const scale = Number(document.getElementById('recGifScale')?.value || '1') === 2 ? 2 : 1;
    const targetFps = Math.max(5, Math.min(50, Number(document.getElementById('recGifFps')?.value || '30') || 30));
    const minIntervalMs = 1000.0 / targetFps;

    // Resample captured keyframes to targetFps while preserving accurate frame durations
    const sampled = [];
    for (let i = 0; i < recGifFrames.length; i++) {
      const f = recGifFrames[i];
      if (sampled.length === 0 || (f.tMs - sampled[sampled.length - 1].tMs) >= minIntervalMs - 1) {
        sampled.push(f);
      }
    }
    if (sampled.length === 0) sampled.push(recGifFrames[0]);

    const chunks = [];
    chunks.push(new Uint8Array(SylphGifEncoder.encodeHeader(256 * scale, 224 * scale)));

    let prevPixels = null;
    for (let i = 0; i < sampled.length; i++) {
      const cur = sampled[i];
      const nextMs = (i + 1 < sampled.length) ? sampled[i + 1].tMs : recElapsedMs;
      const durMs = Math.max(20, nextMs - cur.tMs);
      const delayCs = Math.max(2, Math.round(durMs / 10));
      const frameBytes = [];
      SylphGifEncoder.encodeFrame(frameBytes, cur.pixels, prevPixels, delayCs, scale);
      chunks.push(new Uint8Array(frameBytes));
      prevPixels = cur.pixels;

      if ((i & 7) === 0 || i === sampled.length - 1) {
        if (prog) {
          const pct = Math.round(((i + 1) * 100) / sampled.length);
          prog.textContent = `Encoding GIF89a (${scale}×, ${targetFps} fps): ${i + 1}/${sampled.length} frames (${pct}%)...`;
        }
        await new Promise((r) => setTimeout(r, 0));
      }
    }
    chunks.push(new Uint8Array([0x3B])); // GIF Trailer

    const gifBlob = new Blob(chunks, { type: 'image/gif' });
    const kb = (gifBlob.size / 1024).toFixed(1);
    const filename = `sylph-${recGameSlug()}-${recTimestampTag()}.gif`;
    triggerBlobDownload(gifBlob, filename);
    if (prog) {
      prog.textContent = `✓ Exported ${filename} (${kb} KB, ${sampled.length} frames, ${scale}×)`;
    }
  } catch (e) {
    if (prog) prog.textContent = `GIF export error: ${e}`;
  } finally {
    recGifExporting = false;
    refreshRecExportModal();
  }
}

// =====================================================================================
// On-Demand ROM Reload / Swap Modal (Keep state / Load state / Cold boot)
// =====================================================================================
let currentRomNameCache = '';
let romSwapBusy = false;

function isRomSwapModalOpen() {
  const m = document.getElementById('romSwapModal');
  return !!(m && m.classList.contains('open'));
}

function updateCurrentRomNameUi(romName) {
  if (!romName || typeof romName !== 'string') return;
  currentRomNameCache = romName;
  const pill = document.getElementById('romSwapCurrentName');
  if (pill) pill.textContent = romName;
  const sub = document.getElementById('romSwapCurrentFile');
  if (sub) sub.textContent = romName;
  const badge = document.getElementById('cartTitleBadge');
  if (badge && (playModeActive || badge.textContent === 'ROM: --' || badge.textContent.startsWith('ROM: '))) {
    badge.textContent = 'ROM: ' + romName;
  }
}

async function fetchStatusRomName() {
  try {
    const r = await fetchApi('/api/status', { cache: 'no-store' });
    if (!r.ok) return;
    const d = await r.json();
    if (d && d.rom_name) {
      updateCurrentRomNameUi(d.rom_name);
    }
  } catch (e) { /* ignore */ }
}

function setRomSwapStatus(kind, msg) {
  const el = document.getElementById('romSwapStatus');
  if (!el) return;
  if (!msg) {
    el.className = 'rom-swap-status mono';
    el.textContent = '';
    return;
  }
  el.className = `rom-swap-status mono show ${kind || 'info'}`;
  el.textContent = msg;
}

function getSelectedRomSwapMode() {
  const checked = document.querySelector('input[name="romSwapMode"]:checked');
  return checked ? checked.value : 'keep_state';
}

function onRomSwapModeChange() {
  const mode = getSelectedRomSwapMode();
  const slotRow = document.getElementById('romSwapSlotRow');
  if (slotRow) {
    slotRow.style.display = mode === 'load_state' ? 'flex' : 'none';
  }
  if (mode === 'load_state') {
    refreshRomSwapSlots();
  }
}

async function refreshRomSwapSlots() {
  const sel = document.getElementById('romSwapSlotSelect');
  if (!sel) return;
  try {
    const r = await fetchApi('/api/tool', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ tool: 'sylph_state', args: { op: 'list' } })
    });
    const d = await r.json();
    const slots = (d.result && d.result.slots) || [];
    const activeSlot = d.result && d.result.active_slot;
    const prev = sel.value;
    sel.innerHTML = '';
    if (!slots.length) {
      const opt = document.createElement('option');
      opt.value = '';
      opt.textContent = '(no saved checkpoints yet)';
      sel.appendChild(opt);
      return;
    }
    for (const s of slots) {
      const id = typeof s === 'string' ? s : (s.slot || s.name || s.id);
      const fr = (typeof s === 'object' && s.frame !== undefined) ? ` [f:${s.frame}]` : '';
      const title = (typeof s === 'object' && s.title && s.title !== id) ? ` — ${s.title}` : '';
      const opt = document.createElement('option');
      opt.value = id;
      opt.textContent = `${id}${title}${fr}`;
      sel.appendChild(opt);
    }
    if (prev && [...sel.options].some(o => o.value === prev)) {
      sel.value = prev;
    } else if (activeSlot && [...sel.options].some(o => o.value === activeSlot)) {
      sel.value = activeSlot;
    }
  } catch (e) { /* ignore */ }
}

function onRomSwapFileSelected() {
  const inp = document.getElementById('romSwapFileInput');
  const lbl = document.getElementById('romSwapFileName');
  const btn = document.getElementById('btnRomUploadSwap');
  const file = inp && inp.files && inp.files[0];
  if (!file) {
    if (lbl) lbl.textContent = 'No file selected';
    if (btn) btn.disabled = true;
    return;
  }
  const kb = (file.size / 1024).toFixed(0);
  if (lbl) lbl.textContent = `${file.name} (${kb} KB)`;
  if (btn) btn.disabled = romSwapBusy;
}

function setRomSwapBusy(busy) {
  romSwapBusy = !!busy;
  const bRel = document.getElementById('btnRomReloadCurrent');
  const bUp = document.getElementById('btnRomUploadSwap');
  const inp = document.getElementById('romSwapFileInput');
  if (bRel) bRel.disabled = romSwapBusy;
  if (bUp) bUp.disabled = romSwapBusy || !(inp && inp.files && inp.files[0]);
}

function openRomSwapModal() {
  if (embedMode) return;
  const m = document.getElementById('romSwapModal');
  if (!m) return;
  if (playModeActive) releaseAllPlayInputs();
  setRomSwapStatus('', '');
  if (currentRomNameCache) {
    updateCurrentRomNameUi(currentRomNameCache);
  }
  onRomSwapModeChange();
  onRomSwapFileSelected();
  m.classList.add('open');
  fetchStatusRomName();
  refreshRomSwapSlots();
}

function closeRomSwapModal() {
  const m = document.getElementById('romSwapModal');
  if (m) m.classList.remove('open');
}

document.addEventListener('keydown', (ev) => {
  if (ev.key === 'Escape' && isRomSwapModalOpen()) {
    closeRomSwapModal();
  }
});

async function handleRomSwapSuccess(d) {
  const name = d.rom_name || currentRomNameCache || 'ROM';
  updateCurrentRomNameUi(name);
  const hash8 = d.state_hash ? String(d.state_hash).slice(0, 8) : '';
  const slotPart = d.loaded_slot ? ` (${d.loaded_slot})` : '';
  setRomSwapStatus('ok', `✓ Loaded ${name} · ${d.mode}${slotPart} · frame ${d.frame}${hash8 ? ' · #' + hash8 : ''}`);

  if (typeof d.frame === 'number') {
    playLatestFrameNo = d.frame;
    const fb = document.getElementById('frameBadge');
    if (fb) fb.textContent = 'frame: ' + d.frame;
  }
  if (d.mode === 'load_state') {
    playRunning = false;
    playNextAudioTime = 0;
  }
  if (playModeActive) {
    updatePlayUiControls();
    await syncPlayControlFromServer();
    await refreshPlaySlots();
    if (!playStreamConnected) {
      startPlayStream(true);
    }
  } else {
    await refreshInspect(false);
  }
}

async function submitRomReloadCurrent() {
  if (romSwapBusy) return;
  const mode = getSelectedRomSwapMode();
  const allowMismatch = !!document.getElementById('romSwapAllowMismatch')?.checked;
  const payload = { mode, allow_rom_mismatch: allowMismatch };
  if (mode === 'load_state') {
    const slot = (document.getElementById('romSwapSlotSelect')?.value || '').trim();
    if (!slot) {
      setRomSwapStatus('err', '✗ Select a saved checkpoint slot for Load state mode.');
      return;
    }
    payload.slot = slot;
  }
  setRomSwapBusy(true);
  setRomSwapStatus('info', `Reloading current ROM (${mode})…`);
  try {
    const r = await fetchApi('/api/rom/swap', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload)
    });
    const d = await r.json();
    if (!r.ok || !d.ok) {
      setRomSwapStatus('err', `✗ ${d.error || ('HTTP ' + r.status)}`);
      return;
    }
    await handleRomSwapSuccess(d);
  } catch (e) {
    setRomSwapStatus('err', `✗ Reload failed: ${e}`);
  } finally {
    setRomSwapBusy(false);
  }
}

async function submitRomFileUpload() {
  if (romSwapBusy) return;
  const inp = document.getElementById('romSwapFileInput');
  const file = inp && inp.files && inp.files[0];
  if (!file) {
    setRomSwapStatus('err', '✗ Choose a .sfc or .smc ROM file first.');
    return;
  }
  if (file.size < 32768) {
    setRomSwapStatus('err', `✗ File too small (${file.size} bytes; minimum 32 KiB).`);
    return;
  }
  if (file.size > 16 * 1024 * 1024) {
    setRomSwapStatus('err', '✗ File exceeds maximum size of 16 MiB.');
    return;
  }
  const mode = getSelectedRomSwapMode();
  const allowMismatch = !!document.getElementById('romSwapAllowMismatch')?.checked;
  const headers = {
    'Content-Type': 'application/octet-stream',
    'X-Sylph-Rom-Name': file.name,
    'X-Sylph-Reload-Mode': mode,
    'X-Sylph-Allow-Rom-Mismatch': allowMismatch ? 'true' : 'false'
  };
  if (mode === 'load_state') {
    const slot = (document.getElementById('romSwapSlotSelect')?.value || '').trim();
    if (!slot) {
      setRomSwapStatus('err', '✗ Select a saved checkpoint slot for Load state mode.');
      return;
    }
    headers['X-Sylph-Slot'] = slot;
  }
  setRomSwapBusy(true);
  setRomSwapStatus('info', `Uploading ${file.name} (${(file.size / 1024).toFixed(0)} KB, ${mode})…`);
  try {
    const buf = await file.arrayBuffer();
    const r = await fetchApi('/api/rom/swap', {
      method: 'POST',
      headers,
      body: buf
    });
    const d = await r.json();
    if (!r.ok || !d.ok) {
      setRomSwapStatus('err', `✗ ${d.error || ('HTTP ' + r.status)}`);
      return;
    }
    await handleRomSwapSuccess(d);
  } catch (e) {
    setRomSwapStatus('err', `✗ Swap upload failed: ${e}`);
  } finally {
    setRomSwapBusy(false);
  }
}

// =====================================================================================
// Multi-region selector & lightweight Lockstep toggle (hidden when regions.length <= 1)
// =====================================================================================
let pairedStreamAbort = null;
let pairedStreamRegion = null;
let pairedDecoderState = null;

async function refreshRegionsAndLockstep() {
  if (embedMode) return;
  try {
    const r = await fetch('/api/regions', { cache: 'no-store' });
    if (!r.ok) return;
    const d = await r.json();
    if (!d || !d.ok || !Array.isArray(d.regions)) return;
    primaryRegionId = d.primary_region || 'main';
    loadedRegions = d.regions;
    if (loadedRegions.length > 1) {
      if (!activeRegion || !loadedRegions.some((x) => x.id === activeRegion)) {
        activeRegion = primaryRegionId;
      }
      const lr = await fetch('/api/lockstep', { cache: 'no-store' });
      if (lr.ok) {
        const ld = await lr.json();
        if (ld && ld.ok) {
          lockstepEnabled = !!ld.enabled;
          lockstepMembers = Array.isArray(ld.members) ? ld.members : [];
        }
      }
    } else {
      lockstepEnabled = false;
      lockstepMembers = [];
    }
    renderRegionAndLockstepUi();
    syncLockstepPairedPreview();
  } catch (e) { /* ignore */ }
}

function renderRegionAndLockstepUi() {
  const sel = document.getElementById('regionSelect');
  const btn = document.getElementById('btnLockstepToggle');
  const show = !embedMode && loadedRegions.length > 1;
  if (sel) {
    sel.style.display = show ? '' : 'none';
    if (show) {
      const prev = activeRegion || primaryRegionId;
      sel.innerHTML = '';
      for (const reg of loadedRegions) {
        const opt = document.createElement('option');
        opt.value = reg.id;
        opt.textContent = reg.id.toUpperCase() + (reg.rom_name ? ' · ' + reg.rom_name : '');
        sel.appendChild(opt);
      }
      if (loadedRegions.some((x) => x.id === prev)) {
        sel.value = prev;
      }
    }
  }
  if (btn) {
    btn.style.display = show ? '' : 'none';
    btn.classList.toggle('lockstep-on', lockstepEnabled);
    btn.textContent = lockstepEnabled
      ? `🔗 Lockstep (${lockstepMembers.length || loadedRegions.length})`
      : '🔗 Lockstep';
  }
}

function onRegionSelectChange(newRegion) {
  const norm = (newRegion || '').trim().toLowerCase();
  if (!norm || norm === activeRegion) return;
  activeRegion = norm;
  try {
    const u = new URL(location.href);
    u.searchParams.set('region', activeRegion);
    history.replaceState(null, '', u.pathname + u.search + u.hash);
  } catch (e) { /* ignore */ }
  latestInspect = null;
  cachedDisasmRes = null;
  cachedDecompRes = null;
  initialCodeLoaded = false;
  currentRomNameCache = '';
  if (playModeActive) {
    releaseAllPlayInputs();
    playNextAudioTime = 0;
    startPlayStream(false);
    syncPlayControlFromServer();
    refreshPlaySlots();
  } else {
    disconnectSse();
    connectSse();
    reloadPanelDefs();
    refreshInspect(leanMode);
  }
  fetchStatusRomName();
  syncLockstepPairedPreview();
}

async function toggleLockstepFromUi() {
  if (loadedRegions.length < 2) return;
  const nextEnabled = !lockstepEnabled;
  const payload = { enabled: nextEnabled };
  if (nextEnabled) {
    payload.members = lockstepMembers.length >= 2
      ? lockstepMembers
      : loadedRegions.map((r) => r.id);
    payload.broadcast_input = true;
  }
  try {
    const r = await fetch('/api/lockstep', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload)
    });
    const d = await r.json();
    if (!r.ok || !d.ok) {
      alert('Lockstep update failed: ' + (d.error || ('HTTP ' + r.status)));
      return;
    }
    lockstepEnabled = !!d.enabled;
    lockstepMembers = Array.isArray(d.members) ? d.members : [];
    renderRegionAndLockstepUi();
    syncLockstepPairedPreview();
  } catch (e) {
    alert('Lockstep update failed: ' + e);
  }
}

function stopLockstepPairedPreview() {
  if (pairedStreamAbort) {
    pairedStreamAbort.abort();
    pairedStreamAbort = null;
  }
  pairedStreamRegion = null;
}

function pickPairedPreviewRegion() {
  const cur = activeRegion || primaryRegionId;
  const pool = lockstepMembers.length >= 2 ? lockstepMembers : loadedRegions.map((r) => r.id);
  for (const id of pool) {
    if (id !== cur) return id;
  }
  return null;
}

function syncLockstepPairedPreview() {
  const wrap = document.getElementById('lockstepPairedWrap');
  const shouldShow = !embedMode && !document.hidden && lockstepEnabled && loadedRegions.length > 1;
  if (!shouldShow) {
    stopLockstepPairedPreview();
    if (wrap) wrap.style.display = 'none';
    return;
  }
  const peer = pickPairedPreviewRegion();
  if (!peer || !wrap) {
    stopLockstepPairedPreview();
    if (wrap) wrap.style.display = 'none';
    return;
  }
  wrap.style.display = '';
  const lbl = document.getElementById('lockstepPairedLabel');
  if (lbl) lbl.textContent = 'Paired: ' + peer.toUpperCase();
  if (pairedStreamRegion === peer && pairedStreamAbort && !pairedStreamAbort.signal.aborted) {
    return;
  }
  startLockstepPairedStream(peer);
}

async function startLockstepPairedStream(peerRegion) {
  stopLockstepPairedPreview();
  const cvs = document.getElementById('lockstepPairedCanvas');
  if (!cvs) return;
  if (!pairedDecoderState) {
    pairedDecoderState = createPlayDecoderState(cvs.getContext('2d'));
  }
  const ctrl = new AbortController();
  pairedStreamAbort = ctrl;
  pairedStreamRegion = peerRegion;
  try {
    const url = withRegionQuery('/api/play/stream?vfps=30', peerRegion);
    const resp = await fetch(url, { signal: ctrl.signal, cache: 'no-store' });
    if (!resp.ok || !resp.body) return;
    const reader = resp.body.getReader();
    let acc = new Uint8Array(0);
    let accLen = 0;
    while (!ctrl.signal.aborted && lockstepEnabled && !embedMode) {
      const { done, value } = await reader.read();
      if (done) break;
      if (!value || value.length === 0) continue;
      if (accLen + value.length > acc.length) {
        const grown = new Uint8Array(Math.max(acc.length * 2, accLen + value.length, 131072));
        grown.set(acc.subarray(0, accLen), 0);
        acc = grown;
      }
      acc.set(value, accLen);
      accLen += value.length;
      let offset = 0;
      let needPaint = false;
      let lastFrame = -1;
      while (accLen - offset >= 20) {
        const hdr = new DataView(acc.buffer, acc.byteOffset + offset, 20);
        if (hdr.getUint32(0, true) !== 0x504C5953) {
          offset = accLen;
          break;
        }
        const frameNo = hdr.getInt32(4, true);
        const codec = (hdr.getUint32(8, true) >>> 16) & 0x0F;
        const videoLen = hdr.getUint32(12, true);
        const audioLen = hdr.getUint32(16, true);
        const totalLen = 20 + videoLen + audioLen;
        if (accLen - offset < totalLen) break;
        if (decodePlayVideoIntoState(pairedDecoderState, codec, acc, offset + 20, videoLen)) {
          needPaint = true;
        }
        lastFrame = frameNo;
        offset += totalLen;
      }
      if (needPaint) {
        pairedDecoderState.ctx.putImageData(pairedDecoderState.imageData, 0, 0);
      }
      if (lastFrame >= 0) {
        const fb = document.getElementById('lockstepPairedFrame');
        if (fb) fb.textContent = 'f' + lastFrame;
      }
      if (offset > 0) {
        acc.copyWithin(0, offset, accLen);
        accLen -= offset;
      }
    }
  } catch (e) { /* ignore aborted/closed paired preview */ }
}

// Startup (after lean-view & play-mode state above are initialized)
initGameDock();
initPlayMode();
if (!embedMode) {
  fetchStatusRomName();
  refreshRegionsAndLockstep();
}
if (!playModeActive) {
  connectSse();
  refreshInspect(leanMode);
}
