import { PRESET_LIST } from './presets.js';

const $ = (id) => document.getElementById(id);

let ws = null;
let reconnectTimer = null;
let debounceTimer = null;
let pendingPatch = {};
let state = {
  preset: 'cozy',
  engineMode: 'twin',
  nightMode: 'auto',
  groundSnow: 0.78,
  snowfall: 0.62,
  wind: 0.32,
  frost: 0.28,
  haze: 0.34,
  autoBuildup: false,
  splitCompare: false,
  audioEnabled: false,
  windVolume: 0.55,
  fireplaceVolume: 0.35,
};

const pct = (v) => `${Math.round(v * 100)}%`;
const signedPct = (v) => `${Math.round(v * 100) > 0 ? '+' : ''}${Math.round(v * 100)}%`;

function buildPresets() {
  const wrap = $('remotePresets');
  wrap.innerHTML = '';
  PRESET_LIST.forEach((p, idx) => {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = `preset-btn${idx === PRESET_LIST.length - 1 ? ' span-2' : ''}`;
    btn.dataset.preset = p.id;
    btn.innerHTML = `${p.label}<span class="preset-desc">${p.desc}</span>`;
    btn.addEventListener('click', () => {
      const patch = { ...p.patch };
      if (p.id === 'buildup') patch.autoBuildupStartedAt = Date.now();
      sendPatch(patch, { immediate: true });
    });
    wrap.appendChild(btn);
  });
}

function sendPatch(patch, { immediate = false } = {}) {
  state = { ...state, ...patch };
  render();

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
  clearTimeout(debounceTimer);
  if (immediate) flush();
  else debounceTimer = setTimeout(flush, 60);
}

function render() {
  document.querySelectorAll('.preset-btn').forEach((btn) => {
    btn.classList.toggle('is-active', btn.dataset.preset === state.preset);
  });

  const setSl = (id, vid, val, fmt = pct) => {
    const el = $(id);
    if (document.activeElement !== el) el.value = String(val);
    $(vid).textContent = fmt(val);
  };
  setSl('rGroundSnow', 'rValGround', state.groundSnow);
  setSl('rSnowfall', 'rValFall', state.snowfall);
  setSl('rWind', 'rValWind', state.wind, signedPct);
  setSl('rFrost', 'rValFrost', state.frost);
  setSl('rHaze', 'rValHaze', state.haze);
  setSl('rWindVol', 'rValWindVol', state.windVolume);
  setSl('rFireVol', 'rValFireVol', state.fireplaceVolume);

  $('rBuildupBtn').classList.toggle('is-active', Boolean(state.autoBuildup));
  $('rBuildupBtn').textContent = state.autoBuildup ? 'Buildup On' : 'Buildup Off';

  $('rSplitBtn').classList.toggle('is-active', Boolean(state.splitCompare));
  $('rSplitBtn').textContent = state.splitCompare ? 'Split View On' : 'Before / After';

  $('rAudioBtn').classList.toggle('is-active', Boolean(state.audioEnabled));
  $('rAudioBtn').textContent = state.audioEnabled ? 'Sound On' : 'Sound Off';

  const isTwin = state.engineMode === 'twin';
  $('rEngineBtn').classList.toggle('is-active', isTwin);
  $('rEngineBtn').textContent = isTwin ? 'AI Snow Twin' : 'Shader Mode';

  const nm = state.nightMode || 'auto';
  document.querySelectorAll('[data-rnight]').forEach((b) => {
    b.classList.toggle('is-active', b.dataset.rnight === nm);
  });
}

function connectWs() {
  clearTimeout(reconnectTimer);
  const proto = location.protocol === 'https:' ? 'wss' : 'ws';
  ws = new WebSocket(`${proto}://${location.host}/ws`);

  ws.onopen = () => {
    $('connDot').className = 'conn-dot is-live';
    $('connText').textContent = 'Synced';
  };
  ws.onmessage = (e) => {
    let msg;
    try { msg = JSON.parse(e.data); } catch { return; }
    if ((msg.type === 'init' || msg.type === 'state') && msg.state) {
      state = { ...state, ...msg.state };
      render();
    }
  };
  ws.onclose = () => {
    $('connDot').className = 'conn-dot is-err';
    $('connText').textContent = 'Reconnecting';
    reconnectTimer = setTimeout(connectWs, 1800);
  };
}

function wire() {
  $('remoteGustBtn').addEventListener('click', () => {
    const dir = state.wind >= 0 ? 1 : -1;
    if (ws && ws.readyState === WebSocket.OPEN) {
      ws.send(JSON.stringify({ type: 'gust', strength: 1.0, direction: dir }));
    } else {
      fetch('/api/gust', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: '{}' }).catch(() => {});
    }
  });

  const bind = (id, key, markCustom = false) => {
    $(id).addEventListener('input', (e) => {
      const patch = { [key]: Number(e.target.value) };
      if (markCustom) patch.preset = 'custom';
      if (key === 'groundSnow' && state.autoBuildup) {
        patch.autoBuildup = false;
        patch.autoBuildupStartedAt = null;
      }
      sendPatch(patch);
    });
  };
  bind('rGroundSnow', 'groundSnow', true);
  bind('rSnowfall', 'snowfall', true);
  bind('rWind', 'wind', true);
  bind('rFrost', 'frost', true);
  bind('rHaze', 'haze', true);
  bind('rWindVol', 'windVolume');
  bind('rFireVol', 'fireplaceVolume');

  $('rBuildupBtn').addEventListener('click', () => {
    const next = !state.autoBuildup;
    sendPatch({
      autoBuildup: next,
      autoBuildupStartedAt: next ? Date.now() : null,
      preset: next ? 'buildup' : 'custom',
    }, { immediate: true });
  });
  $('rSplitBtn').addEventListener('click', () => {
    sendPatch({ splitCompare: !state.splitCompare }, { immediate: true });
  });
  $('rAudioBtn').addEventListener('click', () => {
    sendPatch({ audioEnabled: !state.audioEnabled }, { immediate: true });
  });
  $('rEngineBtn').addEventListener('click', () => {
    sendPatch({ engineMode: state.engineMode === 'twin' ? 'shader' : 'twin' }, { immediate: true });
  });
  document.querySelectorAll('[data-rnight]').forEach((b) => {
    b.addEventListener('click', () => {
      sendPatch({ nightMode: b.dataset.rnight }, { immediate: true });
    });
  });
}

buildPresets();
wire();
render();
connectWs();
