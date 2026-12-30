'use strict';

const fs = require('node:fs');
const path = require('node:path');
const http = require('node:http');
const { WebSocketServer } = require('./lib/ws');
const { CameraStreamManager } = require('./lib/camera');
const { getLanAddresses, discoverTvDevices } = require('./lib/discovery');
const { generateQrSvg } = require('./lib/qr');
const { generateSnowTwin, generateDepthMap, validateApiKey } = require('./lib/ai-snow');
const { SecretVault, detectProvider, scrubSecrets, isLoopbackRequest, VALID_PROVIDERS } = require('./lib/secrets');

const ROOT_DIR = __dirname;
const PUBLIC_DIR = path.join(ROOT_DIR, 'public');

function loadEnvFile(envPath) {
  if (!fs.existsSync(envPath)) return;
  try {
    const raw = fs.readFileSync(envPath, 'utf8');
    for (const line of raw.split(/\r?\n/)) {
      const trimmed = line.trim();
      if (!trimmed || trimmed.startsWith('#')) continue;
      const eq = trimmed.indexOf('=');
      if (eq === -1) continue;
      const key = trimmed.slice(0, eq).trim();
      let val = trimmed.slice(eq + 1).trim();
      if ((val.startsWith('"') && val.endsWith('"')) || (val.startsWith("'") && val.endsWith("'"))) {
        val = val.slice(1, -1);
      }
      if (key && !(key in process.env)) {
        process.env[key] = val;
      }
    }
  } catch {
    // Ignore malformed .env file
  }
}

loadEnvFile(path.join(ROOT_DIR, '.env'));

const DEFAULT_STATE = {
  source: 'demo',          // 'demo' | 'camera' | 'webcam' | 'upload'
  engineMode: 'twin',      // 'twin' | 'shader'
  preset: 'cozy',          // 'flurries' | 'cozy' | 'storm' | 'buildup' | 'morning' | 'custom'
  groundSnow: 0.78,        // 0..1
  snowfall: 0.62,          // 0..1
  wind: 0.32,              // -1..1
  flakeSize: 0.55,         // 0..1
  haze: 0.34,              // 0..1
  frost: 0.28,             // 0..1
  horizon: 0.34,           // 0.05..0.85
  motionCutout: 0.65,      // 0..1
  lightingAdapt: 0.45,     // 0..1
  splitCompare: false,
  splitPos: 0.5,
  autoBuildup: false,
  autoBuildupMinutes: 10,
  autoBuildupStartedAt: null,
  audioEnabled: false,
  windVolume: 0.55,
  fireplaceVolume: 0.35,
  stealthTv: true,
  nightMode: 'auto',         // 'auto' | 'day' | 'night'
  autoNudgeFallback: false,
  depthOcclusion: true,
};

const VALID_SOURCES = new Set(['demo', 'camera', 'webcam', 'upload']);
const VALID_ENGINES = new Set(['twin']);
const VALID_PRESETS = new Set(['flurries', 'cozy', 'storm', 'buildup', 'morning', 'custom']);
const VALID_NIGHT_MODES = new Set(['auto', 'day', 'night']);

const MIME_TYPES = {
  '.html': 'text/html; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.mjs': 'application/javascript; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.jpeg': 'image/jpeg',
  '.webp': 'image/webp',
  '.ico': 'image/x-icon',
  '.woff2': 'font/woff2',
};

function clamp(val, min, max, fallback) {
  const n = Number(val);
  if (!Number.isFinite(n)) return fallback;
  return Math.max(min, Math.min(max, n));
}

function sanitizeStateUpdate(current, patch) {
  const next = { ...current };
  if (!patch || typeof patch !== 'object') return next;

  // Older versions saved the camera as 'tapo'
  const source = patch.source === 'tapo' ? 'camera' : patch.source;
  if (typeof source === 'string' && VALID_SOURCES.has(source)) next.source = source;
  if (typeof patch.engineMode === 'string' && VALID_ENGINES.has(patch.engineMode)) next.engineMode = patch.engineMode;
  if (typeof patch.preset === 'string' && VALID_PRESETS.has(patch.preset)) next.preset = patch.preset;
  if (typeof patch.nightMode === 'string' && VALID_NIGHT_MODES.has(patch.nightMode)) next.nightMode = patch.nightMode;

  const unitFields = [
    'groundSnow',
    'snowfall',
    'flakeSize',
    'haze',
    'frost',
    'motionCutout',
    'lightingAdapt',
    'splitPos',
    'windVolume',
    'fireplaceVolume',
  ];
  for (const field of unitFields) {
    if (field in patch) next[field] = clamp(patch[field], 0, 1, current[field]);
  }
  if ('wind' in patch) next.wind = clamp(patch.wind, -1, 1, current.wind);
  if ('horizon' in patch) next.horizon = clamp(patch.horizon, 0.05, 0.85, current.horizon);
  if ('autoBuildupMinutes' in patch) {
    next.autoBuildupMinutes = clamp(patch.autoBuildupMinutes, 0.5, 120, current.autoBuildupMinutes);
  }

  const boolFields = ['splitCompare', 'autoBuildup', 'audioEnabled', 'stealthTv', 'autoNudgeFallback', 'depthOcclusion'];
  for (const field of boolFields) {
    if (field in patch) next[field] = Boolean(patch[field]);
  }

  if ('autoBuildupStartedAt' in patch) {
    next.autoBuildupStartedAt =
      patch.autoBuildupStartedAt === null
        ? null
        : clamp(patch.autoBuildupStartedAt, 0, Date.now() + 86400000, current.autoBuildupStartedAt);
  } else if (patch.autoBuildup === true && !current.autoBuildup) {
    next.autoBuildupStartedAt = Date.now();
  } else if (patch.autoBuildup === false) {
    next.autoBuildupStartedAt = null;
  }

  return next;
}

function readJsonBody(req, maxBytes = 25 * 1024 * 1024) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let total = 0;
    req.on('data', (chunk) => {
      total += chunk.length;
      if (total > maxBytes) {
        reject(Object.assign(new Error('Request body too large'), { statusCode: 413 }));
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on('end', () => {
      if (!chunks.length) return resolve({});
      try {
        resolve(JSON.parse(Buffer.concat(chunks).toString('utf8')));
      } catch {
        reject(Object.assign(new Error('Invalid JSON payload'), { statusCode: 400 }));
      }
    });
    req.on('error', reject);
  });
}

function parseDataUrl(dataUrl) {
  if (typeof dataUrl !== 'string') return null;
  const match = dataUrl.match(/^data:(image\/(?:png|jpeg|jpg|webp));base64,([A-Za-z0-9+/=\s]+)$/i);
  if (!match) return null;
  const mimeType = match[1].toLowerCase() === 'image/jpg' ? 'image/jpeg' : match[1].toLowerCase();
  const buffer = Buffer.from(match[2].replace(/\s+/g, ''), 'base64');
  return { mimeType, buffer };
}

function extForMime(mimeType) {
  if (mimeType === 'image/png') return 'png';
  if (mimeType === 'image/webp') return 'webp';
  return 'jpg';
}

function mimeForFile(filePath) {
  const ext = path.extname(filePath).toLowerCase();
  return MIME_TYPES[ext] || 'application/octet-stream';
}

function sendJson(res, status, data) {
  const body = JSON.stringify(data);
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Cache-Control': 'no-store',
  });
  res.end(body);
}

function sendFile(res, filePath, cacheControl = 'no-cache') {
  fs.readFile(filePath, (err, content) => {
    if (err) {
      res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' });
      res.end('Not found');
      return;
    }
    res.writeHead(200, {
      'Content-Type': mimeForFile(filePath),
      'Cache-Control': cacheControl,
    });
    res.end(content);
  });
}

function safeQrSvg(url) {
  try {
    return generateQrSvg(url, { sizePx: 176, margin: 4 });
  } catch {
    return null;
  }
}

function createApp(options = {}) {
  const dataDir = options.dataDir || process.env.DATA_DIR || path.join(ROOT_DIR, 'data');
  fs.mkdirSync(dataDir, { recursive: true });

  const stateFile = path.join(dataDir, 'state.json');
  const maskFile = path.join(dataDir, 'mask.png');
  const twinMetaFile = path.join(dataDir, 'twin-meta.json');
  const demoClearFile = path.join(PUBLIC_DIR, 'assets', 'demo-clear.jpg');
  const demoSnowFile = path.join(PUBLIC_DIR, 'assets', 'demo-snow.jpg');
  const demoSnowNightFile = path.join(PUBLIC_DIR, 'assets', 'demo-snow-night.jpg');

  function loadState() {
    try {
      if (fs.existsSync(stateFile)) {
        const parsed = JSON.parse(fs.readFileSync(stateFile, 'utf8'));
        return sanitizeStateUpdate(DEFAULT_STATE, parsed);
      }
    } catch {
      // Fall back to default state
    }
    return { ...DEFAULT_STATE };
  }

  function saveState() {
    try {
      fs.writeFileSync(stateFile, JSON.stringify(state, null, 2), 'utf8');
    } catch (err) {
      console.error('[snow-window] Failed to persist state:', err.message);
    }
  }

  function normalizeSlot(slot) {
    return slot === 'night' ? 'night' : 'day';
  }

  function loadTwinMetaAll() {
    const out = { day: null, night: null };
    try {
      if (!fs.existsSync(twinMetaFile)) return out;
      const raw = JSON.parse(fs.readFileSync(twinMetaFile, 'utf8'));
      // Backward compatibility with legacy single-slot twin-meta.json
      if (raw && raw.snowFile && !raw.day && !raw.night) {
        if (fs.existsSync(path.join(dataDir, raw.snowFile))) out.day = raw;
        return out;
      }
      for (const s of ['day', 'night']) {
        const entry = raw && raw[s];
        if (entry && entry.snowFile && fs.existsSync(path.join(dataDir, entry.snowFile))) {
          out[s] = entry;
        }
      }
    } catch {
      // Ignore corrupted meta
    }
    return out;
  }

  function loadTwinMeta(slot = 'day') {
    return loadTwinMetaAll()[normalizeSlot(slot)];
  }

  function saveTwinFiles({ slot = 'day', snowBuffer, snowMime, baseBuffer, baseMime, intensity = 'cozy', source = 'upload' }) {
    const normSlot = normalizeSlot(slot);
    const all = loadTwinMetaAll();
    const prev = all[normSlot];
    if (prev) {
      for (const f of [prev.snowFile, prev.baseFile]) {
        if (f) {
          try { fs.unlinkSync(path.join(dataDir, f)); } catch {}
        }
      }
    }

    const prefix = normSlot === 'night' ? 'night-' : '';
    const snowFile = `${prefix}snow-twin.${extForMime(snowMime)}`;
    fs.writeFileSync(path.join(dataDir, snowFile), snowBuffer);

    let baseFile = null;
    if (baseBuffer) {
      baseFile = `${prefix}base-snapshot.${extForMime(baseMime || 'image/jpeg')}`;
      fs.writeFileSync(path.join(dataDir, baseFile), baseBuffer);
    }

    const meta = {
      slot: normSlot,
      snowFile,
      snowMime,
      baseFile,
      baseMime: baseBuffer ? (baseMime || 'image/jpeg') : null,
      intensity,
      source,
      updatedAt: Date.now(),
    };
    all[normSlot] = meta;
    fs.writeFileSync(twinMetaFile, JSON.stringify(all, null, 2), 'utf8');
    return meta;
  }

  function clearTwinFiles(slot = 'all') {
    const all = loadTwinMetaAll();
    const targets = slot === 'day' || slot === 'night' ? [slot] : ['day', 'night'];
    for (const s of targets) {
      const prev = all[s];
      if (prev) {
        for (const f of [prev.snowFile, prev.baseFile]) {
          if (f) {
            try { fs.unlinkSync(path.join(dataDir, f)); } catch {}
          }
        }
      }
      all[s] = null;
    }
    if (!all.day && !all.night) {
      try { fs.unlinkSync(twinMetaFile); } catch {}
    } else {
      fs.writeFileSync(twinMetaFile, JSON.stringify(all, null, 2), 'utf8');
    }
  }

  function findDepthFile() {
    for (const ext of ['png', 'jpg', 'webp']) {
      const candidate = path.join(dataDir, `depth-map.${ext}`);
      if (fs.existsSync(candidate)) return candidate;
    }
    return null;
  }

  function clearDepthFile() {
    for (const ext of ['png', 'jpg', 'webp']) {
      try { fs.unlinkSync(path.join(dataDir, `depth-map.${ext}`)); } catch {}
    }
  }

  function saveDepthFile(buffer, mimeType) {
    clearDepthFile();
    const outPath = path.join(dataDir, `depth-map.${extForMime(mimeType)}`);
    fs.writeFileSync(outPath, buffer);
    return outPath;
  }

  let state = loadState();
  const vault = new SecretVault(dataDir);
  const camera = new CameraStreamManager();
  const mjpegClients = new Set();
  const fmp4HttpClients = new Set();

  const server = http.createServer(async (req, res) => {
    const reqUrl = new URL(req.url || '/', `http://${req.headers.host || 'localhost'}`);
    const pathname = reqUrl.pathname;
    const method = (req.method || 'GET').toUpperCase();

    try {
      // --- API routes ---
      if (pathname === '/api/state' && method === 'GET') {
        return sendJson(res, 200, state);
      }

      if (pathname === '/api/state' && method === 'POST') {
        const body = await readJsonBody(req);
        state = sanitizeStateUpdate(state, body);
        saveState();
        wss.broadcastJson({ type: 'state', state });
        return sendJson(res, 200, state);
      }

      if (pathname === '/api/gust' && method === 'POST') {
        const body = await readJsonBody(req).catch(() => ({}));
        const strength = clamp(body.strength ?? 0.9, 0.2, 1.5, 0.9);
        const direction = body.direction !== undefined ? clamp(body.direction, -1, 1, 1) : (state.wind >= 0 ? 1 : -1);
        const msg = { type: 'gust', strength, direction, ts: Date.now() };
        wss.broadcastJson(msg);
        return sendJson(res, 200, { ok: true, ...msg });
      }

      // Loopback-only BYOK API key management (LAN TV/phone clients get 403)
      if (pathname === '/api/secrets') {
        if (!isLoopbackRequest(req)) {
          return sendJson(res, 403, {
            error: 'API keys can only be viewed or changed from localhost on the host computer.',
            loopbackOnly: true,
          });
        }

        if (method === 'GET') {
          return sendJson(res, 200, {
            loopbackAllowed: true,
            ...vault.getPublicSummary(),
          });
        }

        if (method === 'POST') {
          const body = await readJsonBody(req);
          const apiKey = String(body.apiKey || '').trim();
          const detected = detectProvider(apiKey);
          const provider = body.provider && body.provider !== 'auto'
            ? String(body.provider).toLowerCase().trim()
            : detected;

          if (!apiKey || !provider || !VALID_PROVIDERS.has(provider)) {
            return sendJson(res, 400, {
              error: 'Provide a valid Gemini (AIza...) or OpenAI (sk-...) API key.',
            });
          }

          if (body.verify !== false) {
            await validateApiKey({ provider, apiKey });
          }

          const summary = vault.setKey(provider, apiKey);
          return sendJson(res, 200, { ok: true, loopbackAllowed: true, ...summary });
        }

        if (method === 'DELETE') {
          const providerParam = reqUrl.searchParams.get('provider');
          if (providerParam && !VALID_PROVIDERS.has(providerParam.toLowerCase())) {
            return sendJson(res, 400, { error: 'Invalid provider.' });
          }
          const summary = vault.deleteKey(providerParam || undefined);
          return sendJson(res, 200, { ok: true, loopbackAllowed: true, ...summary });
        }
      }

      if (pathname === '/api/network' && method === 'GET') {
        const addr = server.address();
        const port = typeof addr === 'object' && addr ? addr.port : Number(process.env.PORT || 3456);
        const lanIps = getLanAddresses();
        const primaryHost = lanIps[0] || `localhost`;
        const baseUrl = `http://${primaryHost}:${port}`;
        const tvUrl = `${baseUrl}/tv`;
        const remoteUrl = `${baseUrl}/remote`;
        const studioUrl = `${baseUrl}/`;
        const allTwins = loadTwinMetaAll();
        const aiSecrets = vault.getPublicSummary();

        return sendJson(res, 200, {
          port,
          lanIps,
          primaryHost,
          tvUrl,
          remoteUrl,
          studioUrl,
          tvQrSvg: safeQrSvg(tvUrl),
          remoteQrSvg: safeQrSvg(remoteUrl),
          ffmpegAvailable: Boolean(camera.refreshFfmpeg()),
          ffmpegPath: camera.ffmpegPath,
          isLoopback: isLoopbackRequest(req),
          aiSecrets,
          geminiConfigured: aiSecrets.gemini.configured,
          openaiConfigured: aiSecrets.openai.configured,
          hasCustomTwin: Boolean(allTwins.day),
          hasCustomDayTwin: Boolean(allTwins.day),
          hasCustomNightTwin: Boolean(allTwins.night),
          hasDepthMap: Boolean(findDepthFile()),
          twinMeta: {
            day: allTwins.day ? { updatedAt: allTwins.day.updatedAt, intensity: allTwins.day.intensity, source: allTwins.day.source, hasBase: Boolean(allTwins.day.baseFile) } : null,
            night: allTwins.night ? { updatedAt: allTwins.night.updatedAt, intensity: allTwins.night.intensity, source: allTwins.night.source, hasBase: Boolean(allTwins.night.baseFile) } : null,
          },
          hasCustomMask: fs.existsSync(maskFile),
        });
      }

      if (pathname === '/api/discover-tvs' && method === 'GET') {
        const devices = await discoverTvDevices(2200);
        return sendJson(res, 200, { devices });
      }

      if (pathname === '/api/camera/status' && method === 'GET') {
        return sendJson(res, 200, camera.getStatus());
      }

      if (pathname === '/api/camera/connect' && method === 'POST') {
        const body = await readJsonBody(req);
        const status = camera.connect(body);
        wss.broadcastJson({ type: 'cameraStatus', status });
        if (status.status !== 'error') {
          state = sanitizeStateUpdate(state, { source: 'camera' });
          saveState();
          wss.broadcastJson({ type: 'state', state });
        }
        return sendJson(res, status.status === 'error' ? 400 : 200, status);
      }

      if (pathname === '/api/camera/disconnect' && method === 'POST') {
        camera.disconnect();
        const status = camera.getStatus();
        wss.broadcastJson({ type: 'cameraStatus', status });
        return sendJson(res, 200, status);
      }

      if (pathname === '/api/snapshot.jpg' && method === 'GET') {
        if (camera.latestFrame) {
          res.writeHead(200, {
            'Content-Type': 'image/jpeg',
            'Cache-Control': 'no-store',
          });
          res.end(camera.latestFrame);
          return;
        }
        return sendFile(res, demoClearFile, 'no-store');
      }

      if (pathname === '/api/stream.mjpeg' && method === 'GET') {
        res.writeHead(200, {
          'Content-Type': 'multipart/x-mixed-replace; boundary=snowframe',
          'Cache-Control': 'no-store',
          Connection: 'keep-alive',
          Pragma: 'no-cache',
        });
        const client = { res };
        mjpegClients.add(client);
        if (camera.latestFrame) {
          writeMjpegFrame(res, camera.latestFrame);
        }
        req.on('close', () => {
          mjpegClients.delete(client);
        });
        return;
      }

      if (pathname === '/api/stream.mp4' && method === 'GET') {
        res.writeHead(200, {
          'Content-Type': 'video/mp4',
          'Cache-Control': 'no-store',
          Connection: 'keep-alive',
          Pragma: 'no-cache',
        });
        const client = { res };
        fmp4HttpClients.add(client);
        if (camera.latestFmp4Init) {
          try { res.write(camera.latestFmp4Init); } catch {}
        }
        req.on('close', () => {
          fmp4HttpClients.delete(client);
        });
        return;
      }

      if (pathname === '/api/twin/snow' && method === 'GET') {
        const slot = normalizeSlot(reqUrl.searchParams.get('slot'));
        const meta = loadTwinMeta(slot);
        if (reqUrl.searchParams.get('demo') === '1' || !meta) {
          return sendFile(res, slot === 'night' ? demoSnowNightFile : demoSnowFile, 'no-cache');
        }
        return sendFile(res, path.join(dataDir, meta.snowFile), 'no-store');
      }

      if (pathname === '/api/twin/base' && method === 'GET') {
        const slot = normalizeSlot(reqUrl.searchParams.get('slot'));
        const meta = loadTwinMeta(slot) || loadTwinMeta('day');
        if (reqUrl.searchParams.get('demo') === '1' || !meta || !meta.baseFile) {
          return sendFile(res, demoClearFile, 'no-cache');
        }
        return sendFile(res, path.join(dataDir, meta.baseFile), 'no-store');
      }

      if (pathname === '/api/twin/upload' && method === 'POST') {
        const body = await readJsonBody(req);
        const rawSlot = String(body.slot || 'auto').toLowerCase();
        const luma = body.ambientLuma !== undefined && body.ambientLuma !== null && Number.isFinite(Number(body.ambientLuma))
          ? Number(body.ambientLuma)
          : 0.68;
        const slot = rawSlot === 'auto' ? (luma < 0.30 ? 'night' : 'day') : normalizeSlot(rawSlot);
        const snow = parseDataUrl(body.snowDataUrl);
        if (!snow) {
          return sendJson(res, 400, { error: 'Provide a valid base64 image data URL (PNG, JPEG, or WebP) as snowDataUrl.' });
        }
        const base = body.baseDataUrl ? parseDataUrl(body.baseDataUrl) : null;
        const meta = saveTwinFiles({
          slot,
          snowBuffer: snow.buffer,
          snowMime: snow.mimeType,
          baseBuffer: base ? base.buffer : camera.latestFrame,
          baseMime: base ? base.mimeType : (camera.latestFrame ? 'image/jpeg' : null),
          intensity: body.intensity || 'custom',
          source: 'upload',
        });
        wss.broadcastJson({ type: 'twinUpdated', slot, ts: meta.updatedAt, source: 'upload' });
        return sendJson(res, 200, { ok: true, slot, hasCustomTwin: true, updatedAt: meta.updatedAt });
      }

      if (pathname === '/api/twin/generate' && method === 'POST') {
        const body = await readJsonBody(req);
        const rawSlot = String(body.slot || 'auto').toLowerCase();
        const luma = body.ambientLuma !== undefined && body.ambientLuma !== null && Number.isFinite(Number(body.ambientLuma))
          ? Number(body.ambientLuma)
          : 0.68;
        const slot = rawSlot === 'auto' ? (luma < 0.30 ? 'night' : 'day') : normalizeSlot(rawSlot);
        const snap = body.snapshotDataUrl ? parseDataUrl(body.snapshotDataUrl) : null;
        let imageBuffer = snap ? snap.buffer : camera.latestFrame;
        let mimeType = snap ? snap.mimeType : 'image/jpeg';

        if (!imageBuffer && fs.existsSync(demoClearFile)) {
          imageBuffer = fs.readFileSync(demoClearFile);
          mimeType = 'image/jpeg';
        }
        if (!imageBuffer) {
          return sendJson(res, 400, { error: 'No snapshot available to transform.' });
        }

        const rawKey = String(body.apiKey || '').trim();
        let apiKey = null;
        let provider = body.provider && body.provider !== 'auto' ? String(body.provider).toLowerCase().trim() : 'auto';
        let savedToVault = false;

        if (rawKey) {
          const detected = detectProvider(rawKey);
          provider = provider !== 'auto' ? provider : detected || 'gemini';
          apiKey = rawKey;
          if (body.saveKey === true && isLoopbackRequest(req) && VALID_PROVIDERS.has(provider)) {
            vault.setKey(provider, rawKey);
            savedToVault = true;
          }
        } else {
          const resolved = vault.resolveKey(provider);
          if (!resolved) {
            return sendJson(res, 400, {
              error: 'No API key configured. Paste a Gemini (AIza...) or OpenAI (sk-...) key in the Snow Twin Wizard, run "npm run setup", or use the free manual mode.',
            });
          }
          apiKey = resolved.apiKey;
          provider = resolved.provider;
        }

        const result = await generateSnowTwin({
          imageBuffer,
          mimeType,
          intensity: body.intensity || 'cozy',
          timeOfDay: slot,
          apiKey,
          provider,
          model: body.model,
        });

        const meta = saveTwinFiles({
          slot,
          snowBuffer: result.buffer,
          snowMime: result.mimeType,
          baseBuffer: imageBuffer,
          baseMime: mimeType,
          intensity: body.intensity || 'cozy',
          source: result.provider || provider,
        });
        wss.broadcastJson({ type: 'twinUpdated', slot, ts: meta.updatedAt, source: meta.source });
        return sendJson(res, 200, {
          ok: true,
          slot,
          hasCustomTwin: true,
          provider: meta.source,
          model: result.model,
          savedToVault,
          aiSecrets: isLoopbackRequest(req) ? vault.getPublicSummary() : undefined,
          updatedAt: meta.updatedAt,
        });
      }

      if (pathname === '/api/twin' && method === 'DELETE') {
        const slotParam = reqUrl.searchParams.get('slot') || 'all';
        clearTwinFiles(slotParam);
        const allTwins = loadTwinMetaAll();
        wss.broadcastJson({
          type: 'twinUpdated',
          slot: slotParam,
          ts: Date.now(),
          source: 'demo',
          hasCustomDayTwin: Boolean(allTwins.day),
          hasCustomNightTwin: Boolean(allTwins.night),
        });
        return sendJson(res, 200, {
          ok: true,
          hasCustomTwin: Boolean(allTwins.day),
          hasCustomDayTwin: Boolean(allTwins.day),
          hasCustomNightTwin: Boolean(allTwins.night),
        });
      }

      if (pathname === '/api/depth' && method === 'GET') {
        const depthPath = findDepthFile();
        if (!depthPath) {
          return sendJson(res, 404, { error: 'No 3D depth map generated yet' });
        }
        return sendFile(res, depthPath, 'no-store');
      }

      if (pathname === '/api/depth/generate' && method === 'POST') {
        const body = await readJsonBody(req).catch(() => ({}));
        const snap = body.snapshotDataUrl ? parseDataUrl(body.snapshotDataUrl) : null;
        let imageBuffer = snap ? snap.buffer : null;
        let mimeType = snap ? snap.mimeType : 'image/jpeg';

        if (!imageBuffer) {
          const allTwins = loadTwinMetaAll();
          const luma = body.ambientLuma !== undefined && body.ambientLuma !== null && Number.isFinite(Number(body.ambientLuma))
            ? Number(body.ambientLuma)
            : 0.68;
          if (luma < 0.12 && allTwins.day) {
            const p = path.join(dataDir, allTwins.day.snowFile);
            if (fs.existsSync(p)) { imageBuffer = fs.readFileSync(p); mimeType = allTwins.day.snowMime || mimeForFile(p); }
          } else if (luma < 0.12 && allTwins.night) {
            const p = path.join(dataDir, allTwins.night.snowFile);
            if (fs.existsSync(p)) { imageBuffer = fs.readFileSync(p); mimeType = allTwins.night.snowMime || mimeForFile(p); }
          }
        }
        if (!imageBuffer && camera.latestFrame) {
          imageBuffer = camera.latestFrame;
          mimeType = 'image/jpeg';
        }
        if (!imageBuffer && fs.existsSync(demoClearFile)) {
          imageBuffer = fs.readFileSync(demoClearFile);
          mimeType = 'image/jpeg';
        }
        if (!imageBuffer) {
          return sendJson(res, 400, { error: 'No snapshot available to generate depth map.' });
        }

        const rawKey = String(body.apiKey || '').trim();
        let apiKey = null;
        let provider = body.provider && body.provider !== 'auto' ? String(body.provider).toLowerCase().trim() : 'auto';
        let savedToVault = false;

        if (rawKey) {
          const detected = detectProvider(rawKey);
          provider = provider !== 'auto' ? provider : detected || 'gemini';
          apiKey = rawKey;
          if (body.saveKey === true && isLoopbackRequest(req) && VALID_PROVIDERS.has(provider)) {
            vault.setKey(provider, rawKey);
            savedToVault = true;
          }
        } else {
          const resolved = vault.resolveKey(provider);
          if (!resolved) {
            return sendJson(res, 400, {
              error: 'No API key configured. Paste a Gemini (AIza...) or OpenAI (sk-...) key in the Snow Twin Wizard first.',
            });
          }
          apiKey = resolved.apiKey;
          provider = resolved.provider;
        }

        const result = await generateDepthMap({
          imageBuffer,
          mimeType,
          apiKey,
          provider,
          model: body.model,
        });
        saveDepthFile(result.buffer, result.mimeType);
        state = sanitizeStateUpdate(state, { depthOcclusion: true });
        saveState();
        const ts = Date.now();
        wss.broadcastJson({ type: 'state', state });
        wss.broadcastJson({ type: 'depthUpdated', hasDepthMap: true, ts });
        return sendJson(res, 200, {
          ok: true,
          hasDepthMap: true,
          provider: result.provider || provider,
          model: result.model,
          savedToVault,
          aiSecrets: isLoopbackRequest(req) ? vault.getPublicSummary() : undefined,
          ts,
        });
      }

      if (pathname === '/api/depth' && method === 'DELETE') {
        clearDepthFile();
        const ts = Date.now();
        wss.broadcastJson({ type: 'depthUpdated', hasDepthMap: false, ts, cleared: true });
        return sendJson(res, 200, { ok: true, hasDepthMap: false, ts });
      }

      if (pathname === '/api/mask' && method === 'GET') {
        if (!fs.existsSync(maskFile)) {
          res.writeHead(404, { 'Content-Type': 'application/json' });
          res.end(JSON.stringify({ error: 'No custom mask saved' }));
          return;
        }
        return sendFile(res, maskFile, 'no-store');
      }

      if (pathname === '/api/mask' && method === 'POST') {
        const body = await readJsonBody(req);
        const parsed = parseDataUrl(body.maskDataUrl);
        if (!parsed) {
          return sendJson(res, 400, { error: 'Provide a valid PNG/image data URL as maskDataUrl.' });
        }
        fs.writeFileSync(maskFile, parsed.buffer);
        const ts = Date.now();
        wss.broadcastJson({ type: 'maskUpdated', ts });
        return sendJson(res, 200, { ok: true, ts });
      }

      if (pathname === '/api/mask' && method === 'DELETE') {
        try { fs.unlinkSync(maskFile); } catch {}
        const ts = Date.now();
        wss.broadcastJson({ type: 'maskUpdated', ts, cleared: true });
        return sendJson(res, 200, { ok: true, ts });
      }

      // --- HTML views ---
      if (pathname === '/' && method === 'GET') {
        return sendFile(res, path.join(PUBLIC_DIR, 'index.html'));
      }
      if (pathname === '/tv' && method === 'GET') {
        return sendFile(res, path.join(PUBLIC_DIR, 'tv.html'));
      }
      if (pathname === '/remote' && method === 'GET') {
        return sendFile(res, path.join(PUBLIC_DIR, 'remote.html'));
      }

      // --- Static files under public/ ---
      if (method === 'GET' || method === 'HEAD') {
        const safeRel = path.normalize(pathname).replace(/^(\.\.[/\\])+/, '');
        const fullPath = path.resolve(PUBLIC_DIR, `.${path.sep}${safeRel}`);
        if (fullPath.startsWith(PUBLIC_DIR + path.sep) && fs.existsSync(fullPath) && fs.statSync(fullPath).isFile()) {
          return sendFile(res, fullPath, safeRel.includes('assets') ? 'public, max-age=3600' : 'no-cache');
        }
      }

      res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' });
      res.end('Not found');
    } catch (err) {
      const code = err && err.statusCode ? err.statusCode : 500;
      const safeMsg = scrubSecrets(err && err.message ? err.message : 'Internal server error');
      console.error(`[snow-window] ${method} ${pathname} error:`, safeMsg);
      sendJson(res, code, { error: safeMsg });
    }
  });

  const wss = new WebSocketServer({ server, path: '/ws' });
  const fmp4Wss = new WebSocketServer({ server, path: '/ws/fmp4' });

  wss.on('connection', (client) => {
    const allTwins = loadTwinMetaAll();
    client.sendJson({
      type: 'init',
      state,
      cameraStatus: camera.getStatus(),
      hasCustomTwin: Boolean(allTwins.day),
      hasCustomDayTwin: Boolean(allTwins.day),
      hasCustomNightTwin: Boolean(allTwins.night),
      hasDepthMap: Boolean(findDepthFile()),
      twinUpdatedAt: allTwins.day ? allTwins.day.updatedAt : 0,
      hasCustomMask: fs.existsSync(maskFile),
      serverTime: Date.now(),
    });

    client.on('message', (data, isBinary) => {
      if (isBinary) return;
      let msg;
      try {
        msg = JSON.parse(data);
      } catch {
        return;
      }
      if (msg.type === 'setState' && msg.patch) {
        state = sanitizeStateUpdate(state, msg.patch);
        saveState();
        wss.broadcastJson({ type: 'state', state });
      } else if (msg.type === 'gust') {
        const strength = clamp(msg.strength ?? 0.9, 0.2, 1.5, 0.9);
        const direction = msg.direction !== undefined ? clamp(msg.direction, -1, 1, 1) : (state.wind >= 0 ? 1 : -1);
        wss.broadcastJson({ type: 'gust', strength, direction, ts: Date.now() });
      }
    });
  });

  fmp4Wss.on('connection', (client) => {
    if (camera.latestFmp4Init) {
      client.sendJson({ type: 'init', codec: camera.fmp4Codec });
      client.sendBinary(camera.latestFmp4Init);
    }
  });

  camera.on('status', (status) => {
    wss.broadcastJson({ type: 'cameraStatus', status });
  });

  camera.on('frame', (frame) => {
    wss.broadcastBinary(frame);
    for (const client of mjpegClients) {
      writeMjpegFrame(client.res, frame);
    }
  });

  camera.on('fmp4Init', ({ data, codec }) => {
    fmp4Wss.broadcastJson({ type: 'init', codec });
    fmp4Wss.broadcastBinary(data);
    for (const client of fmp4HttpClients) {
      try {
        if (!client.res.writableEnded && !client.res.destroyed) client.res.write(data);
      } catch {}
    }
  });

  camera.on('fmp4Fragment', (frag) => {
    fmp4Wss.broadcastBinary(frag);
    for (const client of fmp4HttpClients) {
      try {
        if (!client.res.writableEnded && !client.res.destroyed) client.res.write(frag);
      } catch {}
    }
  });

  function writeMjpegFrame(res, frame) {
    try {
      if (res.writableEnded || res.destroyed) return;
      res.write(`--snowframe\r\nContent-Type: image/jpeg\r\nContent-Length: ${frame.length}\r\n\r\n`);
      res.write(frame);
      res.write('\r\n');
    } catch {
      // Drop closed MJPEG clients quietly
    }
  }

  function close() {
    camera.disconnect();
    for (const c of mjpegClients) {
      try { c.res.end(); } catch {}
    }
    mjpegClients.clear();
    for (const c of fmp4HttpClients) {
      try { c.res.end(); } catch {}
    }
    fmp4HttpClients.clear();
    wss.close();
    fmp4Wss.close();
    return new Promise((resolve) => server.close(() => resolve()));
  }

  return { server, wss, fmp4Wss, camera, close, getState: () => state };
}

if (require.main === module) {
  const port = Number(process.env.PORT || 3456);
  const host = process.env.HOST || '0.0.0.0';
  const app = createApp();

  app.server.listen(port, host, () => {
    const lanIps = getLanAddresses();
    const displayHost = lanIps[0] || 'localhost';
    console.log('');
    console.log('  ❄  Snow Window is running');
    console.log(`     Studio & Setup : http://localhost:${port}`);
    console.log(`     Sony TV View   : http://${displayHost}:${port}/tv`);
    console.log(`     Phone Remote   : http://${displayHost}:${port}/remote`);
    console.log(`     ffmpeg bridge  : ${app.camera.ffmpegPath ? app.camera.ffmpegPath : 'Not installed (run: npm run install-ffmpeg)'}`);
    console.log('');
  });

  const shutdown = () => {
    app.close().then(() => process.exit(0));
  };
  process.on('SIGINT', shutdown);
  process.on('SIGTERM', shutdown);
}

module.exports = { createApp, DEFAULT_STATE, sanitizeStateUpdate };
