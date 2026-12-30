import { SnowWindowEngine } from './snow-engine.js';
import { WinterAudioEngine } from './audio.js';
import { MaskPainter } from './mask-painter.js';
import { MseTapoPlayer } from './mse-player.js';
import { PRESET_LIST, AI_SNOW_PROMPT } from './presets.js';

const CAST_GUIDES = {
  chromecast: {
    title: 'Chrome Cast → Sony TV (Fastest & Recommended)',
    steps: [
      'Click <strong>Open TV Window</strong> above so the clean fullscreen window opens in a new tab.',
      'In Chrome, open the <strong>⋮ Menu → Cast, save, and share → Cast…</strong>',
      'Click <strong>Sources → Cast tab</strong>, then pick your Sony Bravia TV.',
      'Press fullscreen in the TV tab and control everything from your phone remote.',
    ],
  },
  airplay: {
    title: 'AirPlay 2 (Mac or iPad → Sony Bravia)',
    steps: [
      'Open the <strong>TV Window</strong> tab in Safari or Chrome and enter fullscreen.',
      'On macOS, click <strong>Control Center → Screen Mirroring</strong> and select your Sony TV.',
      'Choose <strong>Extend Display</strong> or <strong>Mirror</strong> so your living room TV becomes a crisp winter window.',
    ],
  },
  browser: {
    title: 'Sony Google TV Built-In Browser (Zero Cables)',
    steps: [
      'On your Sony TV, open a web browser (such as TV Bro or BrowseHere).',
      'Scan the <strong>Sony TV Display QR</strong> or type the URL shown above.',
      'Click once with the remote for fullscreen and cozy ambient audio.',
    ],
  },
  hdmi: {
    title: 'Direct HDMI (Best 4K60 Fluidity)',
    steps: [
      'Plug your laptop or Mac mini into an HDMI port on your Sony TV.',
      'Switch the TV input and drag the <strong>TV Window</strong> tab onto the TV screen.',
      'Press <strong>F11</strong> (or <strong>Ctrl+Cmd+F</strong> on Mac) for pure edge-to-edge snow.',
    ],
  },
};

const $ = (id) => document.getElementById(id);

let engine;
let audio;
let painter;
let msePlayer = null;
let ws = null;
let reconnectTimer = null;
let toastTimer = null;
let currentFps = 0;
let cameraStatus = { status: 'disconnected', fps: 0, ffmpegAvailable: false, transport: 'fmp4' };
let networkInfo = null;
let hasCustomTwin = false;
let hasCustomDayTwin = false;
let hasCustomNightTwin = false;
let hasDepthMap = false;
let isLoopback = true;
let aiSecrets = {
  gemini: { configured: false, source: 'none', hint: null },
  openai: { configured: false, source: 'none', hint: null },
  anyConfigured: false,
  defaultProvider: null,
};
let wizardSlot = 'auto';
let wizardDepth = 'cozy';
let wizardMethod = 'ai';
let wizardSwitchKey = false;
let wizardSnapshotDataUrl = null;
let state = {
  source: 'demo',
  engineMode: 'twin',
  nightMode: 'auto',
  preset: 'cozy',
  groundSnow: 0.78,
  snowfall: 0.62,
  wind: 0.32,
  flakeSize: 0.55,
  haze: 0.34,
  frost: 0.28,
  horizon: 0.34,
  motionCutout: 0.65,
  lightingAdapt: 0.45,
  splitCompare: false,
  splitPos: 0.5,
  autoBuildup: false,
  autoBuildupMinutes: 10,
  autoBuildupStartedAt: null,
  autoNudgeFallback: false,
  depthOcclusion: true,
  audioEnabled: false,
  windVolume: 0.55,
  fireplaceVolume: 0.35,
};

let decodingFrame = false;
let pendingBlob = null;
let stateDebounceTimer = null;
let pendingPatch = {};

function showToast(msg, ms = 2400) {
  const el = $('toast');
  el.textContent = msg;
  el.classList.add('is-visible');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => el.classList.remove('is-visible'), ms);
}

function pct(v) {
  return `${Math.round(v * 100)}%`;
}

function signedPct(v) {
  const n = Math.round(v * 100);
  return `${n > 0 ? '+' : ''}${n}%`;
}

function sendPatch(patch, { immediate = false } = {}) {
  const prevSource = state.source;
  state = { ...state, ...patch };
  engine.setState(state);
  if (state.source !== prevSource) reloadTwinAssets();
  syncAudioFromState();
  renderUiFromState();

  pendingPatch = { ...pendingPatch, ...patch };
  const flush = () => {
    const payload = pendingPatch;
    pendingPatch = {};
    if (ws && ws.readyState === WebSocket.OPEN) {
      ws.send(JSON.stringify({ type: 'setState', patch: payload }));
    } else {
      fetch('/api/state', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      }).catch(() => {});
    }
  };

  clearTimeout(stateDebounceTimer);
  if (immediate) flush();
  else stateDebounceTimer = setTimeout(flush, 60);
}

function triggerGust() {
  const dir = state.wind >= 0 ? 1 : -1;
  engine.triggerGust(0.95, dir);
  audio.update({
    wind: state.wind,
    windVolume: state.windVolume,
    fireplaceVolume: state.fireplaceVolume,
    gust: 1.0,
  });
  if (ws && ws.readyState === WebSocket.OPEN) {
    ws.send(JSON.stringify({ type: 'gust', strength: 0.95, direction: dir }));
  } else {
    fetch('/api/gust', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: '{}' }).catch(() => {});
  }
  showToast('Wind gust sent across the yard');
}

function syncAudioFromState() {
  audio.update({
    wind: state.wind,
    windVolume: state.windVolume,
    fireplaceVolume: state.fireplaceVolume,
    gust: engine ? engine.getGustLevel() : 0,
  });
}

function updateStatusBadge() {
  const dot = $('liveDot');
  const text = $('statusText');
  const srcMap = {
    demo: 'Demo Yard',
    tapo: cameraStatus.status === 'live' ? `Tapo Live (${cameraStatus.fps} fps)` : `Tapo ${cameraStatus.status}`,
    webcam: 'Webcam',
    upload: 'Local File',
  };
  const engLabel = state.engineMode === 'twin' ? 'AI Twin' : 'Shader';
  text.textContent = `${srcMap[state.source] || state.source} · ${engLabel} · ${currentFps || '--'} fps`;

  dot.classList.remove('is-warn', 'is-err');
  if (state.source === 'tapo') {
    if (cameraStatus.status === 'error') dot.classList.add('is-err');
    else if (cameraStatus.status !== 'live') dot.classList.add('is-warn');
  }
}

function renderUiFromState() {
  // Preset dock active state
  document.querySelectorAll('#presetDock .pill-btn').forEach((btn) => {
    btn.classList.toggle('is-active', btn.dataset.preset === state.preset);
  });

  // Quick dock buttons
  $('dockSplitBtn').classList.toggle('is-active', state.splitCompare);
  $('dockSoundBtn').classList.toggle('is-active', audio.enabled);

  // Split compare handle & tags
  const handle = $('splitHandle');
  const labels = $('splitLabels');
  handle.classList.toggle('is-visible', state.splitCompare);
  labels.classList.toggle('is-visible', state.splitCompare);
  handle.style.left = `${(state.splitPos * 100).toFixed(2)}%`;
  handle.setAttribute('aria-valuenow', String(Math.round(state.splitPos * 100)));

  // Engine toggle
  const isTwin = state.engineMode === 'twin';
  $('engTwinBtn').classList.toggle('is-active', isTwin);
  $('engShaderBtn').classList.toggle('is-active', !isTwin);
  $('rowLightingAdapt').classList.toggle('hidden', !isTwin);
  $('rowHorizon').classList.toggle('hidden', isTwin);
  $('engineHint').textContent = isTwin
    ? 'Blends camera-locked Day & Night winter twins with live lighting tracking, alignment recovery, and motion pass-through.'
    : 'Multi-scale GPU surface shader — detects sky, flat horizontal railings, roofs, and lawn with zero API key needed.';

  const nm = state.nightMode || 'auto';
  document.querySelectorAll('#nightModeSeg .seg-btn').forEach((btn) => {
    btn.classList.toggle('is-active', btn.dataset.night === nm);
  });
  const swNudge = $('swNudgeFallback');
  if (swNudge) swNudge.checked = Boolean(state.autoNudgeFallback);
  const swDepth = $('swDepthOcclusion');
  if (swDepth) swDepth.checked = state.depthOcclusion !== false;

  // Sliders
  const bindVal = (slId, valId, value, fmt = pct) => {
    const el = $(slId);
    if (document.activeElement !== el) el.value = String(value);
    $(valId).textContent = fmt(value);
  };
  bindVal('slGroundSnow', 'valGroundSnow', state.groundSnow);
  bindVal('slSnowfall', 'valSnowfall', state.snowfall);
  bindVal('slWind', 'valWind', state.wind, signedPct);
  bindVal('slFlakeSize', 'valFlakeSize', state.flakeSize);
  bindVal('slHaze', 'valHaze', state.haze);
  bindVal('slFrost', 'valFrost', state.frost);
  bindVal('slMotion', 'valMotion', state.motionCutout);
  bindVal('slLighting', 'valLighting', state.lightingAdapt);
  bindVal('slHorizon', 'valHorizon', state.horizon);
  bindVal('slWindVol', 'valWindVol', state.windVolume);
  bindVal('slFireVol', 'valFireVol', state.fireplaceVolume);

  // Auto-buildup
  $('swBuildup').checked = Boolean(state.autoBuildup);
  document.querySelectorAll('#buildupDurGroup .seg-btn').forEach((btn) => {
    btn.classList.toggle('is-active', Number(btn.dataset.mins) === Number(state.autoBuildupMinutes));
  });

  // Source selector
  document.querySelectorAll('#sourceSeg .seg-btn').forEach((btn) => {
    btn.classList.toggle('is-active', btn.dataset.src === state.source);
  });
  $('tapoPanel').classList.toggle('hidden', state.source !== 'tapo' && state.source !== 'demo');
  $('uploadPanel').classList.toggle('hidden', state.source !== 'upload');

  updateStatusBadge();
}

function renderCameraStatus() {
  const box = $('tapoStatusBox');
  const ffBox = $('ffmpegCallout');
  if (cameraStatus.ffmpegAvailable) {
    ffBox.className = 'callout is-ok';
    ffBox.innerHTML = `<strong>ffmpeg ready</strong> — local RTSP bridge available.`;
  } else {
    ffBox.className = 'callout is-warn';
    ffBox.innerHTML = `<strong>ffmpeg not installed yet.</strong> To connect a live Tapo RTSP stream, run <code>npm run install-ffmpeg</code> (or <code>brew install ffmpeg</code> on Mac).`;
  }

  box.className = 'callout';
  if (cameraStatus.status === 'live') {
    box.classList.add('is-ok');
    box.textContent = `Live from ${cameraStatus.host || 'Tapo'} (${cameraStatus.stream}) at ${cameraStatus.fps} fps`;
  } else if (cameraStatus.status === 'connecting' || cameraStatus.status === 'reconnecting') {
    box.classList.add('is-warn');
    box.textContent = `${cameraStatus.status === 'reconnecting' ? 'Reconnecting' : 'Connecting'} to ${cameraStatus.redactedUrl || 'Tapo camera'}…`;
  } else if (cameraStatus.status === 'error') {
    box.classList.add('is-warn');
    box.textContent = cameraStatus.lastError || 'Could not connect to Tapo stream.';
  } else {
    box.textContent = cameraStatus.lastError
      ? `Disconnected (${cameraStatus.lastError})`
      : 'Disconnected — using Demo Backyard until you connect.';
  }
  updateStatusBadge();
}

async function loadNetworkInfo() {
  try {
    const res = await fetch('/api/network');
    networkInfo = await res.json();
    hasCustomDayTwin = Boolean(networkInfo.hasCustomDayTwin ?? networkInfo.hasCustomTwin);
    hasCustomNightTwin = Boolean(networkInfo.hasCustomNightTwin);
    hasCustomTwin = hasCustomDayTwin;
    hasDepthMap = Boolean(networkInfo.hasDepthMap);
    isLoopback = networkInfo.isLoopback !== false;
    if (networkInfo.aiSecrets) {
      aiSecrets = networkInfo.aiSecrets;
    }
    $('tvUrlText').textContent = networkInfo.tvUrl;
    $('remoteUrlText').textContent = networkInfo.remoteUrl;
    if (networkInfo.tvQrSvg) $('tvQrBox').innerHTML = networkInfo.tvQrSvg;
    if (networkInfo.remoteQrSvg) $('remoteQrBox').innerHTML = networkInfo.remoteQrSvg;
    cameraStatus.ffmpegAvailable = Boolean(networkInfo.ffmpegAvailable);
    renderCameraStatus();
    renderWizardKeyUi();
    refreshWizardTwinPreview();
    refreshWizardDepthPreview();
  } catch {
    // Non-fatal
  }
}

function detectKeyProviderClient(raw) {
  const val = String(raw || '').trim();
  if (/^AIza/i.test(val)) return 'gemini';
  if (/^sk-/i.test(val)) return 'openai';
  return null;
}

function renderWizardKeyUi() {
  const defaultProv = aiSecrets.defaultProvider;
  const info = defaultProv ? aiSecrets[defaultProv] : null;
  const provName = defaultProv === 'openai' ? 'OpenAI' : 'Google Gemini';

  // Drawer status badge
  const drawerBadge = $('drawerKeyStatus');
  if (drawerBadge) {
    if (aiSecrets.anyConfigured && info) {
      drawerBadge.className = 'callout is-ok';
      const srcLabel = info.source === 'env' ? 'from .env' : 'encrypted local vault (0600)';
      drawerBadge.innerHTML = `<strong>${provName} ready</strong> · <code>${info.hint || 'configured'}</code> (${srcLabel})`;
    } else {
      drawerBadge.className = 'callout';
      drawerBadge.textContent = 'No API key saved — use RAM-only 1-click AI or free manual drop-in inside the wizard.';
    }
  }

  // Wizard configured vs entry boxes
  const showConfigured = aiSecrets.anyConfigured && !wizardSwitchKey;
  $('wizardKeyConfiguredBox').classList.toggle('hidden', !showConfigured);
  $('wizardKeyEntryBox').classList.toggle('hidden', showConfigured);
  $('wizardCancelSwitchBtn').classList.toggle('hidden', !(aiSecrets.anyConfigured && wizardSwitchKey));

  if (showConfigured && info) {
    const srcLabel = info.source === 'env' ? 'Loaded from .env / environment' : 'Saved in encrypted local vault (0600)';
    $('wizardConfiguredText').innerHTML = `<strong>${provName} ready</strong> · <code>${info.hint || 'configured'}</code><br/>${srcLabel}`;
    $('wizardForgetKeyBtn').classList.toggle('hidden', !(info.source === 'vault' && isLoopback));
  }

  // Vault radio availability (loopback-only)
  const vaultInput = $('radioVaultInput');
  const vaultCard = $('radioCardVault');
  const vaultDesc = $('radioVaultDesc');
  vaultInput.disabled = !isLoopback;
  vaultCard.classList.toggle('is-disabled', !isLoopback);
  if (!isLoopback) {
    const ramInput = document.querySelector('input[name="keyStorage"][value="ram"]');
    if (ramInput) ramInput.checked = true;
    vaultDesc.textContent = 'Available only when opened on localhost on the host computer (LAN clients stay RAM-only).';
  } else {
    vaultDesc.textContent = 'Stored with AES-256-GCM on this computer only (never in browser storage or git).';
  }
  syncSecurityCardStyles();
  updateDetectBadge();
}

function syncSecurityCardStyles() {
  const checkedVal = document.querySelector('input[name="keyStorage"]:checked')?.value || 'ram';
  $('radioCardRam').classList.toggle('is-selected', checkedVal === 'ram');
  $('radioCardVault').classList.toggle('is-selected', checkedVal === 'vault');
}

function updateDetectBadge() {
  const val = $('wizardApiKeyInput').value.trim();
  const badge = $('wizardDetectBadge');
  const detected = detectKeyProviderClient(val);
  badge.classList.remove('is-detected', 'is-warn');
  if (!val) {
    badge.textContent = 'Auto-detects Gemini or OpenAI';
  } else if (detected === 'gemini') {
    badge.classList.add('is-detected');
    badge.textContent = 'Detected: Google Gemini';
  } else if (detected === 'openai') {
    badge.classList.add('is-detected');
    badge.textContent = 'Detected: OpenAI';
  } else {
    badge.classList.add('is-warn');
    badge.textContent = 'Expected AIza… or sk-… prefix';
  }
}

function captureWizardSnapshot() {
  const dataUrl = engine.captureSnapshotDataUrl('image/jpeg', 0.92);
  wizardSnapshotDataUrl = dataUrl;
  if (dataUrl) $('wizardSnapImg').src = dataUrl;
}

function resolvePreviewSlot() {
  if (wizardSlot === 'night') return 'night';
  if (wizardSlot === 'day') return 'day';
  return state.nightMode === 'night' ? 'night' : 'day';
}

function refreshWizardTwinPreview() {
  const wrap = $('wizardTwinPreviewWrap');
  const img = $('wizardTwinPreviewImg');
  const badge = $('wizardTwinPreviewStatus');
  if (!wrap || !img || !badge) return;
  const slot = resolvePreviewSlot();
  const hasCustom = slot === 'night' ? hasCustomNightTwin : hasCustomDayTwin;
  const label = slot === 'night' ? 'Night' : 'Day';
  badge.classList.remove('is-detected', 'is-warn');
  if (hasCustom) {
    img.src = `/api/twin/snow?slot=${slot}&t=${Date.now()}`;
    wrap.classList.remove('hidden');
    badge.classList.add('is-detected');
    badge.textContent = `${label} Twin active`;
  } else if (state.source === 'demo') {
    img.src = `/api/twin/snow?slot=${slot}&demo=1&t=${Date.now()}`;
    wrap.classList.remove('hidden');
    badge.textContent = `Demo ${label.toLowerCase()} preview`;
  } else {
    img.removeAttribute('src');
    wrap.classList.add('hidden');
    badge.textContent = `No custom ${label} twin yet`;
  }
}

function refreshWizardDepthPreview() {
  const wrap = $('wizardDepthWrap');
  const img = $('wizardDepthImg');
  const badge = $('wizardDepthStatus');
  const clearBtn = $('wizardDepthClearBtn');
  if (!wrap || !img || !badge) return;
  badge.classList.remove('is-detected', 'is-warn');
  if (clearBtn) clearBtn.disabled = !hasDepthMap;
  if (hasDepthMap) {
    img.src = `/api/depth?t=${Date.now()}`;
    wrap.classList.remove('hidden');
    badge.classList.add('is-detected');
    badge.textContent = 'Depth map active';
  } else {
    img.removeAttribute('src');
    wrap.classList.add('hidden');
    badge.textContent = 'Optional';
  }
}

function openTwinWizard() {
  $('drawer').classList.remove('is-open');
  $('dockDrawerBtn').classList.remove('is-active');
  wizardSwitchKey = false;
  $('wizardFeedback').classList.add('hidden');
  $('wizardDoneRow').classList.add('hidden');
  captureWizardSnapshot();
  refreshWizardTwinPreview();
  refreshWizardDepthPreview();
  loadNetworkInfo();
  const modal = $('twinWizardModal');
  modal.classList.add('is-open');
  modal.setAttribute('aria-hidden', 'false');
}

function closeTwinWizard() {
  const modal = $('twinWizardModal');
  modal.classList.remove('is-open');
  modal.setAttribute('aria-hidden', 'true');
  // Wipe any pasted key from DOM immediately on close
  $('wizardApiKeyInput').value = '';
  updateDetectBadge();
}

async function reloadTwinAssets() {
  try {
    if (state.source === 'demo' && !hasCustomDayTwin && !hasCustomNightTwin) {
      await engine.loadDemoAssets('/assets/demo-clear.jpg', '/assets/demo-snow.jpg', '/assets/demo-snow-night.jpg');
    } else if (state.source !== 'demo' && !hasCustomDayTwin && !hasCustomNightTwin) {
      engine.clearTwins();
    } else if (hasCustomDayTwin && !hasCustomNightTwin) {
      await engine.loadTwinUrls('/api/twin/snow?slot=day', '/api/twin/base?slot=day', null, null);
    } else if (!hasCustomDayTwin && hasCustomNightTwin) {
      await engine.loadTwinUrls('/api/twin/snow?slot=night', '/api/twin/base?slot=night', '/api/twin/snow?slot=night', '/api/twin/base?slot=night');
    } else {
      await engine.loadTwinUrls('/api/twin/snow?slot=day', '/api/twin/base?slot=day', '/api/twin/snow?slot=night', '/api/twin/base?slot=night');
    }
  } catch {
    // Keep existing texture
  }
}

function syncMsePlayer() {
  const wantMse = state.source === 'tapo' && cameraStatus.transport === 'fmp4' && MseTapoPlayer.isSupported();
  if (wantMse) {
    if (!msePlayer) {
      msePlayer = new MseTapoPlayer({
        onVideoReady: (video) => engine.setTapoVideoElement(video),
        onError: () => {
          if (msePlayer) { msePlayer.stop(); msePlayer = null; }
          engine.setTapoVideoElement(null);
        },
      });
      msePlayer.start();
    }
  } else if (msePlayer) {
    msePlayer.stop();
    msePlayer = null;
    engine.setTapoVideoElement(null);
  }
}

function connectWebSocket() {
  clearTimeout(reconnectTimer);
  const proto = location.protocol === 'https:' ? 'wss' : 'ws';
  ws = new WebSocket(`${proto}://${location.host}/ws`);
  ws.binaryType = 'blob';

  ws.onmessage = async (event) => {
    if (typeof event.data !== 'string') {
      handleBinaryFrame(event.data);
      return;
    }
    let msg;
    try { msg = JSON.parse(event.data); } catch { return; }

    if (msg.type === 'init') {
      state = { ...state, ...msg.state };
      cameraStatus = msg.cameraStatus || cameraStatus;
      hasCustomDayTwin = Boolean(msg.hasCustomDayTwin ?? msg.hasCustomTwin);
      hasCustomNightTwin = Boolean(msg.hasCustomNightTwin);
      hasCustomTwin = hasCustomDayTwin;
      hasDepthMap = Boolean(msg.hasDepthMap);
      engine.setState(state);
      syncMsePlayer();
      await reloadTwinAssets();
      if (hasDepthMap) await engine.loadDepthUrl('/api/depth');
      else engine.clearDepthMap();
      if (msg.hasCustomMask) {
        painter.loadFromUrl('/api/mask');
      }
      renderUiFromState();
      renderCameraStatus();
      refreshWizardDepthPreview();
    } else if (msg.type === 'state' && msg.state) {
      const prevSource = state.source;
      state = { ...state, ...msg.state };
      engine.setState(state);
      syncMsePlayer();
      if (state.source !== prevSource) {
        await reloadTwinAssets();
      }
      syncAudioFromState();
      renderUiFromState();
    } else if (msg.type === 'gust') {
      engine.triggerGust(msg.strength || 0.9, msg.direction || 1);
      audio.update({
        wind: state.wind,
        windVolume: state.windVolume,
        fireplaceVolume: state.fireplaceVolume,
        gust: msg.strength || 0.9,
      });
    } else if (msg.type === 'cameraStatus' && msg.status) {
      cameraStatus = msg.status;
      syncMsePlayer();
      renderCameraStatus();
    } else if (msg.type === 'twinUpdated') {
      if (msg.source === 'demo') {
        hasCustomDayTwin = Boolean(msg.hasCustomDayTwin);
        hasCustomNightTwin = Boolean(msg.hasCustomNightTwin);
      } else if (msg.slot === 'night') {
        hasCustomNightTwin = true;
      } else {
        hasCustomDayTwin = true;
      }
      hasCustomTwin = hasCustomDayTwin;
      await reloadTwinAssets();
      refreshWizardTwinPreview();
      showToast(msg.source === 'demo' ? 'Reverted to demo snow twin' : `${msg.slot === 'night' ? 'Night' : 'Day'} Snow Twin updated live`);
    } else if (msg.type === 'depthUpdated') {
      hasDepthMap = Boolean(msg.hasDepthMap);
      if (hasDepthMap) await engine.loadDepthUrl('/api/depth');
      else engine.clearDepthMap();
      refreshWizardDepthPreview();
      showToast(hasDepthMap ? '3D Depth Map updated live' : '3D Depth Map cleared');
    } else if (msg.type === 'maskUpdated') {
      if (msg.cleared) {
        painter.clear({ broadcast: false });
      } else {
        painter.loadFromUrl('/api/mask');
      }
    }
  };

  ws.onclose = () => {
    reconnectTimer = setTimeout(connectWebSocket, 1800);
  };
}

function handleBinaryFrame(blob) {
  pendingBlob = blob;
  if (decodingFrame) return;
  const decodeNext = async () => {
    if (!pendingBlob) {
      decodingFrame = false;
      return;
    }
    decodingFrame = true;
    const next = pendingBlob;
    pendingBlob = null;
    try {
      const bitmap = await createImageBitmap(next);
      engine.pushTapoBitmap(bitmap);
    } catch {
      // Skip malformed frame
    }
    decodeNext();
  };
  decodeNext();
}

function buildPresetDock() {
  const dock = $('presetDock');
  dock.innerHTML = '';
  for (const p of PRESET_LIST) {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'pill-btn';
    btn.dataset.preset = p.id;
    btn.title = p.desc;
    btn.textContent = p.short;
    btn.addEventListener('click', () => {
      const patch = { ...p.patch };
      if (p.id === 'buildup') patch.autoBuildupStartedAt = Date.now();
      sendPatch(patch, { immediate: true });
      showToast(`${p.label}`);
    });
    dock.appendChild(btn);
  }
}

function renderCastGuide(tab) {
  const guide = CAST_GUIDES[tab] || CAST_GUIDES.chromecast;
  const stepsHtml = guide.steps.map((s) => `<li>${s}</li>`).join('');
  $('castGuide').innerHTML = `<strong>${guide.title}</strong><ol>${stepsHtml}</ol>`;
}

function toggleMaskMode(active) {
  painter.setActive(active);
  $('maskBar').classList.toggle('is-visible', active);
  $('dockMaskBtn').classList.toggle('is-active', active);
  if (active) {
    $('drawer').classList.remove('is-open');
    showToast('Paint on the yard: Add Snow or Keep Clear');
  }
}

function wireSplitHandle() {
  const handle = $('splitHandle');
  let dragging = false;

  const updateFromX = (clientX) => {
    const pos = Math.max(0.05, Math.min(0.95, clientX / Math.max(1, window.innerWidth)));
    sendPatch({ splitPos: pos }, { immediate: false });
  };

  handle.addEventListener('pointerdown', (e) => {
    dragging = true;
    handle.setPointerCapture(e.pointerId);
    updateFromX(e.clientX);
  });
  handle.addEventListener('pointermove', (e) => {
    if (!dragging) return;
    updateFromX(e.clientX);
  });
  handle.addEventListener('pointerup', () => { dragging = false; });
  handle.addEventListener('keydown', (e) => {
    if (e.key === 'ArrowLeft') sendPatch({ splitPos: Math.max(0.05, state.splitPos - 0.04) }, { immediate: true });
    if (e.key === 'ArrowRight') sendPatch({ splitPos: Math.min(0.95, state.splitPos + 0.04) }, { immediate: true });
  });
}

function readFileAsDataUrl(file) {
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve(String(reader.result));
    reader.onerror = reject;
    reader.readAsDataURL(file);
  });
}

async function handleTwinFileUpload(file, { fromWizard = false } = {}) {
  if (!file || !file.type.startsWith('image/')) {
    showToast('Please choose a PNG, JPG, or WebP image');
    return;
  }
  const feedback = $('wizardFeedback');
  if (fromWizard) {
    feedback.className = 'callout';
    feedback.textContent = 'Uploading custom snowy twin…';
    $('wizardDoneRow').classList.add('hidden');
  } else {
    showToast('Uploading custom snowy twin…');
  }
  try {
    const snowDataUrl = await readFileAsDataUrl(file);
    const baseDataUrl = (fromWizard && wizardSnapshotDataUrl) || engine.captureSnapshotDataUrl('image/jpeg', 0.9);
    const slot = fromWizard ? wizardSlot : 'day';
    const ambientLuma = state.nightMode === 'night' ? 0.1 : 0.68;
    const res = await fetch('/api/twin/upload', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ slot, ambientLuma, snowDataUrl, baseDataUrl, intensity: 'custom' }),
    });
    const data = await res.json();
    if (!res.ok) throw new Error(data.error || 'Upload failed');
    const resolvedSlot = data.slot === 'night' ? 'night' : 'day';
    if (resolvedSlot === 'night') hasCustomNightTwin = true;
    else hasCustomDayTwin = true;
    hasCustomTwin = hasCustomDayTwin;
    await reloadTwinAssets();
    refreshWizardTwinPreview();
    sendPatch({
      engineMode: 'twin',
      nightMode: 'auto',
    }, { immediate: true });
    if (fromWizard) {
      feedback.className = 'callout is-ok';
      feedback.textContent = `${resolvedSlot === 'night' ? 'Night' : 'Day'} Snow Twin loaded and synced live to your Sony TV!`;
      $('wizardDoneRow').classList.remove('hidden');
    }
    showToast(`${resolvedSlot === 'night' ? 'Night' : 'Day'} Snow Twin loaded live!`);
  } catch (err) {
    if (fromWizard) {
      feedback.className = 'callout is-warn';
      feedback.textContent = err.message;
    } else {
      showToast(err.message);
    }
  }
}

function wireEvents() {
  // Drawer open/close
  $('dockDrawerBtn').addEventListener('click', () => {
    $('drawer').classList.toggle('is-open');
    $('dockDrawerBtn').classList.toggle('is-active', $('drawer').classList.contains('is-open'));
  });
  $('drawerCloseBtn').addEventListener('click', () => {
    $('drawer').classList.remove('is-open');
    $('dockDrawerBtn').classList.remove('is-active', false);
  });

  // Drawer tabs
  document.querySelectorAll('.tab-btn').forEach((btn) => {
    btn.addEventListener('click', () => {
      const target = btn.dataset.tab;
      document.querySelectorAll('.tab-btn').forEach((b) => {
        const active = b.dataset.tab === target;
        b.classList.toggle('is-active', active);
        b.setAttribute('aria-selected', String(active));
      });
      document.querySelectorAll('.tab-pane').forEach((p) => {
        p.classList.toggle('is-active', p.dataset.pane === target);
      });
      const drawerBody = document.querySelector('.drawer-body');
      if (drawerBody) drawerBody.scrollTop = 0;
      if (target === 'tv') loadNetworkInfo();
    });
  });

  // Quick dock buttons
  $('dockGustBtn').addEventListener('click', triggerGust);
  $('dockSplitBtn').addEventListener('click', () => {
    sendPatch({ splitCompare: !state.splitCompare }, { immediate: true });
  });
  $('dockSoundBtn').addEventListener('click', async () => {
    const next = !audio.enabled;
    await audio.setEnabled(next);
    syncAudioFromState();
    sendPatch({ audioEnabled: next }, { immediate: true });
    showToast(next ? 'Ambient wind & hearth audio on' : 'Audio muted');
  });
  $('dockMaskBtn').addEventListener('click', () => toggleMaskMode(!painter.active));
  $('drawerMaskBtn').addEventListener('click', () => toggleMaskMode(true));

  // Mask floating toolbar
  const setBrush = (mode) => {
    painter.setBrushMode(mode);
    $('brushAddBtn').classList.toggle('is-active', mode === 'add');
    $('brushClearBtn').classList.toggle('is-active', mode === 'clear');
    $('brushEraseBtn').classList.toggle('is-active', mode === 'erase');
  };
  $('brushAddBtn').addEventListener('click', () => setBrush('add'));
  $('brushClearBtn').addEventListener('click', () => setBrush('clear'));
  $('brushEraseBtn').addEventListener('click', () => setBrush('erase'));
  $('brushSizeInput').addEventListener('input', (e) => painter.setBrushSize(e.target.value));
  $('maskDoneBtn').addEventListener('click', () => toggleMaskMode(false));

  const wipeMask = async () => {
    painter.clear({ broadcast: false });
    engine.setPaintMask(null);
    await fetch('/api/mask', { method: 'DELETE' }).catch(() => {});
    showToast('Snow mask cleared');
  };
  $('maskWipeBtn').addEventListener('click', wipeMask);
  $('clearMaskBtn').addEventListener('click', wipeMask);

  // Engine toggle
  $('engTwinBtn').addEventListener('click', () => sendPatch({ engineMode: 'twin' }, { immediate: true }));
  $('engShaderBtn').addEventListener('click', () => sendPatch({ engineMode: 'shader' }, { immediate: true }));

  // Atmosphere sliders
  const bindSlider = (id, key, opts = {}) => {
    $(id).addEventListener('input', (e) => {
      const val = Number(e.target.value);
      const patch = { [key]: val };
      if (opts.markCustom) patch.preset = 'custom';
      if (key === 'groundSnow' && state.autoBuildup) {
        patch.autoBuildup = false;
        patch.autoBuildupStartedAt = null;
      }
      sendPatch(patch);
    });
  };
  bindSlider('slGroundSnow', 'groundSnow', { markCustom: true });
  bindSlider('slSnowfall', 'snowfall', { markCustom: true });
  bindSlider('slWind', 'wind', { markCustom: true });
  bindSlider('slFlakeSize', 'flakeSize', { markCustom: true });
  bindSlider('slHaze', 'haze', { markCustom: true });
  bindSlider('slFrost', 'frost', { markCustom: true });
  bindSlider('slMotion', 'motionCutout');
  bindSlider('slLighting', 'lightingAdapt');
  bindSlider('slHorizon', 'horizon');
  bindSlider('slWindVol', 'windVolume');
  bindSlider('slFireVol', 'fireplaceVolume');

  // Auto buildup toggle & duration
  $('swBuildup').addEventListener('change', (e) => {
    if (e.target.checked) {
      sendPatch({ autoBuildup: true, autoBuildupStartedAt: Date.now(), preset: 'buildup' }, { immediate: true });
      showToast(`Snow buildup started (${state.autoBuildupMinutes} min)`);
    } else {
      sendPatch({ autoBuildup: false, autoBuildupStartedAt: null }, { immediate: true });
    }
  });
  document.querySelectorAll('#buildupDurGroup .seg-btn').forEach((btn) => {
    btn.addEventListener('click', () => {
      const mins = Number(btn.dataset.mins);
      const patch = { autoBuildupMinutes: mins };
      if (state.autoBuildup) patch.autoBuildupStartedAt = Date.now();
      sendPatch(patch, { immediate: true });
    });
  });

  // Day/Auto/Night lighting mode & camera bump auto-fallback
  document.querySelectorAll('#nightModeSeg .seg-btn').forEach((btn) => {
    btn.addEventListener('click', () => {
      const mode = btn.dataset.night || 'auto';
      sendPatch({ nightMode: mode }, { immediate: true });
      showToast(mode === 'auto' ? 'Auto Day/Night lighting active' : `${mode === 'night' ? 'Night' : 'Day'} Snow Twin active`);
    });
  });
  $('swNudgeFallback').addEventListener('change', (e) => {
    sendPatch({ autoNudgeFallback: e.target.checked }, { immediate: true });
  });
  $('swDepthOcclusion').addEventListener('change', (e) => {
    sendPatch({ depthOcclusion: e.target.checked }, { immediate: true });
    showToast(e.target.checked ? '3D depth occlusion enabled' : '3D depth occlusion disabled');
  });

  // Source switching
  document.querySelectorAll('#sourceSeg .seg-btn').forEach((btn) => {
    btn.addEventListener('click', async () => {
      const src = btn.dataset.src;
      if (src === 'webcam') {
        try {
          const stream = await navigator.mediaDevices.getUserMedia({
            video: { width: { ideal: 1920 }, height: { ideal: 1080 } },
            audio: false,
          });
          engine.setWebcamStream(stream);
          sendPatch({ source: 'webcam' }, { immediate: true });
          showToast('Webcam active');
        } catch (err) {
          showToast(`Camera access denied: ${err.message}`);
        }
        return;
      }
      sendPatch({ source: src }, { immediate: true });
      syncMsePlayer();
      if (src === 'demo') {
        hasCustomDayTwin = false;
        hasCustomNightTwin = false;
        hasCustomTwin = false;
        await reloadTwinAssets();
      }
    });
  });

  // Tapo connect / disconnect
  $('tapoConnectBtn').addEventListener('click', async () => {
    const payload = {
      host: $('tapoHost').value.trim(),
      username: $('tapoUser').value.trim(),
      password: $('tapoPass').value,
      stream: $('tapoStream').value,
      port: Number($('tapoPort').value) || 554,
      fps: Number($('tapoFps').value) || 24,
      transport: $('tapoTransport').value || 'fmp4',
      autoFallbackSubstream: $('tapoAutoFallback').checked,
    };
    const res = await fetch('/api/camera/connect', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    });
    const status = await res.json();
    cameraStatus = status;
    syncMsePlayer();
    renderCameraStatus();
    if (!res.ok) showToast(status.lastError || 'Tapo connect error');
    else showToast(`Connecting via ${payload.transport === 'fmp4' ? 'H.264 zero-CPU' : 'MJPEG'}…`);
  });

  $('tapoDisconnectBtn').addEventListener('click', async () => {
    const res = await fetch('/api/camera/disconnect', { method: 'POST' });
    cameraStatus = await res.json();
    syncMsePlayer();
    renderCameraStatus();
    sendPatch({ source: 'demo' }, { immediate: true });
  });

  // Local media file dropzone
  const srcZone = $('sourceDropzone');
  const srcInput = $('sourceFileInput');
  srcZone.addEventListener('click', () => srcInput.click());
  srcInput.addEventListener('change', (e) => {
    const f = e.target.files?.[0];
    if (f) {
      engine.setUploadFile(f);
      sendPatch({ source: 'upload' }, { immediate: true });
      showToast(`Loaded ${f.name}`);
    }
  });
  srcZone.addEventListener('dragover', (e) => { e.preventDefault(); srcZone.classList.add('is-dragover'); });
  srcZone.addEventListener('dragleave', () => srcZone.classList.remove('is-dragover'));
  srcZone.addEventListener('drop', (e) => {
    e.preventDefault();
    srcZone.classList.remove('is-dragover');
    const f = e.dataTransfer?.files?.[0];
    if (f) {
      engine.setUploadFile(f);
      sendPatch({ source: 'upload' }, { immediate: true });
      showToast(`Loaded ${f.name}`);
    }
  });

  // AI Snow Twin & Wizard Modal actions
  $('dockTwinBtn').addEventListener('click', openTwinWizard);
  $('drawerOpenWizardBtn').addEventListener('click', openTwinWizard);
  $('wizardCloseBtn').addEventListener('click', closeTwinWizard);
  $('wizardDoneBtn').addEventListener('click', closeTwinWizard);
  $('wizardCompareBtn').addEventListener('click', () => {
    closeTwinWizard();
    sendPatch({ splitCompare: true, splitPos: 0.5 }, { immediate: true });
    showToast('Drag the divider to compare Before / After');
  });
  $('twinWizardModal').addEventListener('click', (e) => {
    if (e.target === $('twinWizardModal')) closeTwinWizard();
  });

  $('wizardRetakeBtn').addEventListener('click', () => {
    captureWizardSnapshot();
    showToast('Snapshot refreshed');
  });

  document.querySelectorAll('#wizardSlotSeg .seg-btn').forEach((btn) => {
    btn.addEventListener('click', () => {
      const s = btn.dataset.slot;
      wizardSlot = s === 'night' || s === 'day' ? s : 'auto';
      document.querySelectorAll('#wizardSlotSeg .seg-btn').forEach((b) => b.classList.toggle('is-active', b === btn));
      refreshWizardTwinPreview();
    });
  });

  document.querySelectorAll('#wizardDepthSeg .seg-btn').forEach((btn) => {
    btn.addEventListener('click', () => {
      wizardDepth = btn.dataset.depth || 'cozy';
      document.querySelectorAll('#wizardDepthSeg .seg-btn').forEach((b) => b.classList.toggle('is-active', b === btn));
    });
  });

  document.querySelectorAll('#wizardMethodSeg .seg-btn').forEach((btn) => {
    btn.addEventListener('click', () => {
      wizardMethod = btn.dataset.method || 'ai';
      document.querySelectorAll('#wizardMethodSeg .seg-btn').forEach((b) => b.classList.toggle('is-active', b === btn));
      $('wizardAiPane').classList.toggle('hidden', wizardMethod !== 'ai');
      $('wizardManualPane').classList.toggle('hidden', wizardMethod !== 'manual');
      $('wizardFeedback').classList.add('hidden');
    });
  });

  $('wizardApiKeyInput').addEventListener('input', updateDetectBadge);
  document.querySelectorAll('input[name="keyStorage"]').forEach((r) => {
    r.addEventListener('change', syncSecurityCardStyles);
  });

  $('wizardSwitchKeyBtn').addEventListener('click', () => {
    wizardSwitchKey = true;
    renderWizardKeyUi();
    $('wizardApiKeyInput').focus();
  });
  $('wizardCancelSwitchBtn').addEventListener('click', () => {
    wizardSwitchKey = false;
    $('wizardApiKeyInput').value = '';
    renderWizardKeyUi();
  });
  $('wizardForgetKeyBtn').addEventListener('click', async () => {
    const prov = aiSecrets.defaultProvider;
    try {
      const res = await fetch(`/api/secrets${prov ? `?provider=${encodeURIComponent(prov)}` : ''}`, { method: 'DELETE' });
      const data = await res.json();
      if (!res.ok) throw new Error(data.error || 'Could not remove saved key');
      aiSecrets = {
        gemini: data.gemini,
        openai: data.openai,
        anyConfigured: data.anyConfigured,
        defaultProvider: data.defaultProvider,
      };
      wizardSwitchKey = false;
      renderWizardKeyUi();
      showToast('Saved API key removed from local vault');
    } catch (err) {
      showToast(err.message);
    }
  });

  $('wizardGenerateBtn').addEventListener('click', async () => {
    const btn = $('wizardGenerateBtn');
    const feedback = $('wizardFeedback');
    const useSaved = aiSecrets.anyConfigured && !wizardSwitchKey;
    const rawKey = useSaved ? '' : $('wizardApiKeyInput').value.trim();
    const saveKey = !useSaved && isLoopback && document.querySelector('input[name="keyStorage"]:checked')?.value === 'vault';

    if (!useSaved && !rawKey) {
      feedback.className = 'callout is-warn';
      feedback.textContent = 'Paste a Gemini (AIza…) or OpenAI (sk-…) key above, or switch to Free Manual (No Key).';
      return;
    }

    const slotLabel = wizardSlot === 'auto' ? 'auto-matched' : (wizardSlot === 'night' ? 'Night' : 'Day');
    btn.disabled = true;
    btn.textContent = `Generating ${slotLabel} Snow Twin…`;
    $('wizardDoneRow').classList.add('hidden');
    feedback.className = 'callout';
    feedback.textContent = `Transforming your single camera snapshot into a ${slotLabel.toLowerCase()} winter scene… (~10–20s)`;

    try {
      const snapshotDataUrl = wizardSnapshotDataUrl || engine.captureSnapshotDataUrl('image/jpeg', 0.92);
      const payload = {
        snapshotDataUrl,
        slot: wizardSlot,
        ambientLuma: state.nightMode === 'night' ? 0.1 : 0.68,
        intensity: wizardDepth,
        provider: useSaved ? aiSecrets.defaultProvider || 'auto' : detectKeyProviderClient(rawKey) || 'auto',
      };
      if (rawKey) {
        payload.apiKey = rawKey;
        payload.saveKey = saveKey;
      }

      const res = await fetch('/api/twin/generate', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      });
      const data = await res.json();
      if (!res.ok) throw new Error(data.error || 'Generation failed');

      $('wizardApiKeyInput').value = '';
      if (data.aiSecrets) {
        aiSecrets = data.aiSecrets;
        wizardSwitchKey = false;
        renderWizardKeyUi();
      } else {
        updateDetectBadge();
      }

      const resolvedSlot = data.slot === 'night' ? 'night' : 'day';
      if (resolvedSlot === 'night') hasCustomNightTwin = true;
      else hasCustomDayTwin = true;
      hasCustomTwin = hasCustomDayTwin;
      await reloadTwinAssets();
      refreshWizardTwinPreview();
      sendPatch({
        engineMode: 'twin',
        nightMode: 'auto',
      }, { immediate: true });
      const modelTag = data.model ? ` (${data.model})` : '';
      feedback.className = 'callout is-ok';
      feedback.textContent = data.savedToVault
        ? `${resolvedSlot === 'night' ? 'Night' : 'Day'} Snow Twin created & synced live!${modelTag} Key saved encrypted locally (0600).`
        : `${resolvedSlot === 'night' ? 'Night' : 'Day'} Snow Twin created & synced live!${modelTag} Key discarded from memory.`;
      $('wizardDoneRow').classList.remove('hidden');
    } catch (err) {
      feedback.className = 'callout is-warn';
      feedback.textContent = err.message;
    } finally {
      btn.disabled = false;
      btn.textContent = 'Generate Snow Twin (~15s)';
    }
  });

  const downloadSnap = () => {
    const url = wizardSnapshotDataUrl && $('twinWizardModal').classList.contains('is-open')
      ? wizardSnapshotDataUrl
      : engine.captureSnapshotDataUrl('image/jpeg', 0.94);
    if (!url) return showToast('No frame available yet');
    const a = document.createElement('a');
    a.href = url;
    a.download = 'snow-window-snapshot.jpg';
    a.click();
    showToast('Snapshot saved — edit in any AI tool, then drop it below');
  };
  $('downloadSnapBtn').addEventListener('click', downloadSnap);
  $('wizardDlSnapBtn').addEventListener('click', downloadSnap);

  const copyPrompt = async () => {
    await navigator.clipboard.writeText(AI_SNOW_PROMPT).catch(() => {});
    showToast('Pixel-aligned AI snow prompt copied');
  };
  $('copyPromptBtn').addEventListener('click', copyPrompt);
  $('wizardCopyPromptBtn').addEventListener('click', copyPrompt);

  const bindTwinDrop = (zoneId, inputId, fromWizard) => {
    const zone = $(zoneId);
    const input = $(inputId);
    zone.addEventListener('click', () => input.click());
    input.addEventListener('change', (e) => handleTwinFileUpload(e.target.files?.[0], { fromWizard }));
    zone.addEventListener('dragover', (e) => { e.preventDefault(); zone.classList.add('is-dragover'); });
    zone.addEventListener('dragleave', () => zone.classList.remove('is-dragover'));
    zone.addEventListener('drop', (e) => {
      e.preventDefault();
      zone.classList.remove('is-dragover');
      handleTwinFileUpload(e.dataTransfer?.files?.[0], { fromWizard });
    });
  };
  bindTwinDrop('twinDropzone', 'twinFileInput', false);
  bindTwinDrop('wizardDropzone', 'wizardFileInput', true);

  $('resetTwinBtn').addEventListener('click', async () => {
    await fetch('/api/twin?slot=all', { method: 'DELETE' }).catch(() => {});
    hasCustomDayTwin = false;
    hasCustomNightTwin = false;
    hasCustomTwin = false;
    await reloadTwinAssets();
    refreshWizardTwinPreview();
    $('wizardFeedback').classList.add('hidden');
    showToast('Reverted to demo Day & Night snow twins');
  });

  $('wizardDepthGenBtn').addEventListener('click', async () => {
    const btn = $('wizardDepthGenBtn');
    const feedback = $('wizardFeedback');
    const useSaved = aiSecrets.anyConfigured && !wizardSwitchKey;
    const rawKey = useSaved ? '' : $('wizardApiKeyInput').value.trim();
    const saveKey = !useSaved && isLoopback && document.querySelector('input[name="keyStorage"]:checked')?.value === 'vault';
    if (!useSaved && !rawKey) {
      feedback.className = 'callout is-warn';
      feedback.textContent = 'Paste a Gemini (AIza…) or OpenAI (sk-…) key on the right first to generate a 3D depth map.';
      return;
    }
    btn.disabled = true;
    btn.textContent = 'Generating 3D Depth…';
    feedback.className = 'callout';
    feedback.textContent = 'Generating pixel-aligned grayscale depth map (~10s, ~3¢)…';
    try {
      const snapshotDataUrl = wizardSnapshotDataUrl || engine.captureSnapshotDataUrl('image/jpeg', 0.92);
      const payload = {
        snapshotDataUrl,
        ambientLuma: state.nightMode === 'night' ? 0.1 : 0.68,
        provider: useSaved ? aiSecrets.defaultProvider || 'auto' : detectKeyProviderClient(rawKey) || 'auto',
      };
      if (rawKey) {
        payload.apiKey = rawKey;
        payload.saveKey = saveKey;
      }
      const res = await fetch('/api/depth/generate', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      });
      const data = await res.json();
      if (!res.ok) throw new Error(data.error || 'Depth generation failed');
      if (rawKey) $('wizardApiKeyInput').value = '';
      if (data.aiSecrets) {
        aiSecrets = data.aiSecrets;
        wizardSwitchKey = false;
        renderWizardKeyUi();
      }
      hasDepthMap = true;
      await engine.loadDepthUrl('/api/depth');
      refreshWizardDepthPreview();
      state = { ...state, depthOcclusion: true };
      renderUiFromState();
      feedback.className = 'callout is-ok';
      feedback.textContent = `3D Depth Map active!${data.model ? ` (${data.model})` : ''} Distant snow now falls behind trees, houses & railings.`;
      showToast('3D Depth Map active');
    } catch (err) {
      feedback.className = 'callout is-warn';
      feedback.textContent = err.message;
    } finally {
      btn.disabled = false;
      btn.textContent = 'Generate 3D Depth Map (~3¢)';
    }
  });

  $('wizardDepthClearBtn').addEventListener('click', async () => {
    await fetch('/api/depth', { method: 'DELETE' }).catch(() => {});
    hasDepthMap = false;
    engine.clearDepthMap();
    refreshWizardDepthPreview();
    showToast('3D Depth Map cleared');
  });

  // Sony TV & Remote tab
  $('openTvBtn').addEventListener('click', () => {
    window.open('/tv', 'snow-window-tv', 'noopener');
  });
  $('copyRemoteUrlBtn').addEventListener('click', async () => {
    const url = networkInfo?.remoteUrl || `${location.origin}/remote`;
    await navigator.clipboard.writeText(url).catch(() => {});
    showToast('Couch remote URL copied');
  });
  $('scanTvsBtn').addEventListener('click', async () => {
    const btn = $('scanTvsBtn');
    const list = $('tvDeviceList');
    btn.disabled = true;
    btn.textContent = 'Scanning local network…';
    list.innerHTML = '';
    try {
      const res = await fetch('/api/discover-tvs');
      const { devices } = await res.json();
      if (!devices || !devices.length) {
        list.innerHTML = `<div class="callout">No SSDP TVs answered on this subnet. You can still use Chrome <strong>Cast → Cast tab</strong>, AirPlay, or open the TV URL directly on your Sony TV.</div>`;
      } else {
        for (const d of devices) {
          const item = document.createElement('div');
          item.className = 'device-item';
          item.innerHTML = `<span>${d.name}</span><span class="device-ip">${d.ip}</span>`;
          list.appendChild(item);
        }
      }
    } catch {
      list.innerHTML = `<div class="callout is-warn">Network scan unavailable in this environment.</div>`;
    } finally {
      btn.disabled = false;
      btn.textContent = 'Scan Network for Sony TVs';
    }
  });

  document.querySelectorAll('#castTabSeg .seg-btn').forEach((btn) => {
    btn.addEventListener('click', () => {
      document.querySelectorAll('#castTabSeg .seg-btn').forEach((b) => b.classList.toggle('is-active', b === btn));
      renderCastGuide(btn.dataset.cast);
    });
  });

  // Keyboard shortcuts
  window.addEventListener('keydown', (e) => {
    if (e.key === 'Escape') {
      if ($('twinWizardModal').classList.contains('is-open')) {
        closeTwinWizard();
        return;
      }
      if (painter.active) {
        toggleMaskMode(false);
        return;
      }
    }
    if (e.target.matches('input, textarea, select')) return;
    if (e.key === 'h' || e.key === 'H') {
      document.body.classList.toggle('chrome-hidden');
    } else if (e.key === 'g' || e.key === 'G') {
      triggerGust();
    }
  });

  wireSplitHandle();
}

async function boot() {
  buildPresetDock();
  renderCastGuide('chromecast');

  try {
    engine = new SnowWindowEngine($('snowCanvas'), {
      onFps: (fps) => {
        currentFps = fps;
        updateStatusBadge();
      },
      onError: () => {
        $('glError').classList.add('is-visible');
      },
      onAlignmentChange: (res) => {
        if (res.consecutiveNudged >= 4 && state.autoNudgeFallback && state.engineMode === 'twin') {
          sendPatch({ engineMode: 'shader' }, { immediate: true });
          showToast('Camera moved — switched to Shader mode. Regenerate Snow Twin when ready.');
        }
      },
    });
  } catch {
    $('glError').classList.add('is-visible');
    return;
  }

  audio = new WinterAudioEngine();
  painter = new MaskPainter($('maskCanvas'), {
    onChange: (canvas) => {
      engine.setPaintMask(canvas);
    },
    onCommit: async (dataUrl) => {
      if (!dataUrl) {
        await fetch('/api/mask', { method: 'DELETE' }).catch(() => {});
        return;
      }
      await fetch('/api/mask', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ maskDataUrl: dataUrl }),
      }).catch(() => {});
    },
  });

  wireEvents();
  await engine.loadDemoAssets('/assets/demo-clear.jpg', '/assets/demo-snow.jpg', '/assets/demo-snow-night.jpg');
  engine.start();
  renderUiFromState();
  loadNetworkInfo();
  connectWebSocket();
}

boot();
