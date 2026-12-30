import { SnowWindowEngine } from './snow-engine.js';
import { WinterAudioEngine } from './audio.js';

const $ = (id) => document.getElementById(id);

let engine;
let audio;
let ws;
let reconnectTimer;
let hudTimer;
let hasCustomTwin = false;
let decodingFrame = false;
let pendingBlob = null;
let state = {
  source: 'demo',
  engineMode: 'twin',
  groundSnow: 0.78,
  snowfall: 0.62,
  wind: 0.32,
  flakeSize: 0.55,
  haze: 0.34,
  frost: 0.28,
  horizon: 0.34,
  motionCutout: 0.65,
  lightingAdapt: 0.75,
  splitCompare: false,
  splitPos: 0.5,
  autoBuildup: false,
  autoBuildupMinutes: 10,
  autoBuildupStartedAt: null,
  audioEnabled: false,
  windVolume: 0.55,
  fireplaceVolume: 0.35,
};

function revealHud() {
  document.body.classList.add('show-ui');
  clearTimeout(hudTimer);
  hudTimer = setTimeout(() => {
    document.body.classList.remove('show-ui');
    $('tvQrPop').classList.remove('is-open');
  }, 4000);
}

async function reloadTwin() {
  try {
    if (hasCustomTwin) {
      await engine.loadTwinUrls('/api/twin/snow', '/api/twin/base');
    } else {
      await engine.loadDemoAssets('/assets/demo-clear.jpg', '/assets/demo-snow.jpg');
    }
  } catch {
    // Ignore transient reload error
  }
}

async function loadMask() {
  try {
    const img = new Image();
    img.crossOrigin = 'anonymous';
    await new Promise((resolve, reject) => {
      img.onload = resolve;
      img.onerror = reject;
      img.src = `/api/mask?t=${Date.now()}`;
    });
    const c = document.createElement('canvas');
    c.width = img.naturalWidth || 640;
    c.height = img.naturalHeight || 360;
    c.getContext('2d').drawImage(img, 0, 0);
    engine.setPaintMask(c);
  } catch {
    engine.setPaintMask(null);
  }
}

function handleBinaryFrame(blob) {
  pendingBlob = blob;
  if (decodingFrame) return;
  const step = async () => {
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
      // Ignore corrupt frame
    }
    step();
  };
  step();
}

function syncAudio() {
  audio.update({
    wind: state.wind,
    windVolume: state.windVolume,
    fireplaceVolume: state.fireplaceVolume,
    gust: engine.getGustLevel(),
  });
  $('tvAudioBtn').textContent = audio.enabled ? 'Sound On' : 'Sound Off';
}

function connectWs() {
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
      hasCustomTwin = Boolean(msg.hasCustomTwin);
      engine.setState(state);
      await reloadTwin();
      if (msg.hasCustomMask) await loadMask();
      syncAudio();
    } else if (msg.type === 'state' && msg.state) {
      state = { ...state, ...msg.state };
      engine.setState(state);
      if (msg.state.audioEnabled !== undefined && audio.ctx) {
        audio.setEnabled(msg.state.audioEnabled);
      }
      syncAudio();
    } else if (msg.type === 'gust') {
      engine.triggerGust(msg.strength || 0.9, msg.direction || 1);
      audio.update({
        wind: state.wind,
        windVolume: state.windVolume,
        fireplaceVolume: state.fireplaceVolume,
        gust: msg.strength || 0.9,
      });
    } else if (msg.type === 'twinUpdated') {
      hasCustomTwin = msg.source !== 'demo';
      await reloadTwin();
    } else if (msg.type === 'maskUpdated') {
      if (msg.cleared) engine.setPaintMask(null);
      else await loadMask();
    }
  };

  ws.onclose = () => {
    reconnectTimer = setTimeout(connectWs, 1800);
  };
}

async function fetchQr() {
  try {
    const res = await fetch('/api/network');
    const info = await res.json();
    if (info.remoteQrSvg) $('tvQrSvg').innerHTML = info.remoteQrSvg;
    $('tvQrUrl').textContent = info.remoteUrl;
  } catch {
    // Non-fatal
  }
}

async function toggleFullscreen() {
  try {
    if (!document.fullscreenElement) {
      await document.documentElement.requestFullscreen();
    } else {
      await document.exitFullscreen();
    }
  } catch {
    // Some TV browsers ignore programmatic fullscreen
  }
}

async function boot() {
  engine = new SnowWindowEngine($('tvCanvas'));
  audio = new WinterAudioEngine();

  await engine.loadDemoAssets('/assets/demo-clear.jpg', '/assets/demo-snow.jpg');
  engine.start();
  fetchQr();
  connectWs();

  // Gentle auto-fade hint after 5 seconds
  setTimeout(() => $('tvHint').classList.add('is-hidden'), 5000);

  // Move mouse/tap briefly reveals minimal HUD
  window.addEventListener('pointermove', revealHud, { passive: true });
  $('tvCanvas').addEventListener('click', async () => {
    $('tvHint').classList.add('is-hidden');
    if (state.audioEnabled && !audio.enabled) {
      await audio.setEnabled(true);
      syncAudio();
    }
    revealHud();
  });
  $('tvCanvas').addEventListener('dblclick', toggleFullscreen);

  $('tvFullBtn').addEventListener('click', toggleFullscreen);
  $('tvAudioBtn').addEventListener('click', async () => {
    await audio.setEnabled(!audio.enabled);
    syncAudio();
  });
  $('tvQrBtn').addEventListener('click', () => {
    $('tvQrPop').classList.toggle('is-open');
    revealHud();
  });
}

boot();
