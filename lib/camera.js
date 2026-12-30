'use strict';

const EventEmitter = require('node:events');
const fs = require('node:fs');
const path = require('node:path');
const { spawn, spawnSync } = require('node:child_process');

const SOI = Buffer.from([0xff, 0xd8]);
const EOI = Buffer.from([0xff, 0xd9]);

function findFfmpeg() {
  const candidates = [];
  if (process.env.FFMPEG_PATH) {
    candidates.push(process.env.FFMPEG_PATH);
  }
  try {
    const staticPath = require.resolve('ffmpeg-static');
    const resolved = require(staticPath);
    if (typeof resolved === 'string') candidates.push(resolved);
  } catch {
    // Optional dependency not installed
  }

  const localBin = path.join(__dirname, '..', 'node_modules', 'ffmpeg-static', process.platform === 'win32' ? 'ffmpeg.exe' : 'ffmpeg');
  candidates.push(localBin);

  candidates.push(
    'ffmpeg',
    '/opt/homebrew/bin/ffmpeg',
    '/usr/local/bin/ffmpeg',
    '/usr/bin/ffmpeg',
    'C:\\ffmpeg\\bin\\ffmpeg.exe'
  );

  for (const candidate of candidates) {
    if (!candidate) continue;
    if (candidate !== 'ffmpeg' && !fs.existsSync(candidate)) continue;
    try {
      const check = spawnSync(candidate, ['-version'], { stdio: 'ignore', timeout: 3000 });
      if (check.status === 0) return candidate;
    } catch {
      // Try next candidate
    }
  }
  return null;
}

function buildRtspUrl(cfg) {
  if (cfg.rtspUrl && /^rtsp:\/\//i.test(cfg.rtspUrl.trim())) {
    return cfg.rtspUrl.trim();
  }
  const host = String(cfg.host || '').trim();
  const port = Number(cfg.port) || 554;
  const stream = cfg.stream === 'stream2' ? 'stream2' : 'stream1';
  const user = cfg.username ? encodeURIComponent(String(cfg.username).trim()) : '';
  const pass = cfg.password ? encodeURIComponent(String(cfg.password)) : '';
  const auth = user ? `${user}:${pass}@` : '';
  return `rtsp://${auth}${host}:${port}/${stream}`;
}

// The address box takes a whole address too. A login typed beside it is added when the address has none.
function wholeAddress(cfg) {
  const typed = String(cfg.rtspUrl || '').trim() || String(cfg.host || '').trim();
  const hasScheme = /^rtsp:\/\//i.test(typed);
  if (!hasScheme && !typed.includes('/')) return '';
  const rest = typed.replace(/^rtsp:\/\//i, '');
  const user = String(cfg.username || '').trim();
  if (!user || rest.split(/[/?]/)[0].includes('@')) return `rtsp://${rest}`;
  return `rtsp://${encodeURIComponent(user)}:${encodeURIComponent(String(cfg.password || ''))}@${rest}`;
}

function redactRtspUrl(url) {
  return String(url || '')
    .replace(/\/\/([^:/@]+):([^@]+)@/, '//$1:***@')
    // Some makes carry the password in the path
    .replace(/(pass(?:word|wd)?|pwd|token)=[^&_/\s]*/gi, '$1=***');
}

function extractAvcCodec(moovBuf) {
  const marker = Buffer.from('avcC', 'ascii');
  const idx = moovBuf.indexOf(marker);
  // avcC payload: version(1), AVCProfileIndication(1), profile_compatibility(1), AVCLevelIndication(1)
  if (idx !== -1 && idx + 8 <= moovBuf.length) {
    const profile = moovBuf[idx + 5].toString(16).padStart(2, '0');
    const compat = moovBuf[idx + 6].toString(16).padStart(2, '0');
    const level = moovBuf[idx + 7].toString(16).padStart(2, '0');
    return `avc1.${profile}${compat}${level}`;
  }
  return 'avc1.42e01e';
}

/**
 * Pure-Node fragmented MP4 box splitter for zero-CPU H.264 passthrough over MSE.
 * Emits { type: 'init', data, codec } once (ftyp + moov) and { type: 'fragment', data } per (moof + mdat).
 */
class Mp4FragmentParser extends EventEmitter {
  constructor() {
    super();
    this._buffer = Buffer.alloc(0);
    this._initParts = [];
    this._fragParts = [];
    this.initSent = false;
    this.codec = 'avc1.42e01e';
  }

  reset() {
    this._buffer = Buffer.alloc(0);
    this._initParts = [];
    this._fragParts = [];
    this.initSent = false;
    this.codec = 'avc1.42e01e';
  }

  push(chunk) {
    if (!chunk || !chunk.length) return;
    this._buffer = this._buffer.length ? Buffer.concat([this._buffer, chunk]) : Buffer.from(chunk);

    // Guard against runaway memory on malformed streams
    if (this._buffer.length > 12 * 1024 * 1024) {
      this._buffer = Buffer.alloc(0);
      this._fragParts = [];
      return;
    }

    while (this._buffer.length >= 8) {
      let boxSize = this._buffer.readUInt32BE(0);
      const boxType = this._buffer.toString('ascii', 4, 8);
      let headerSize = 8;

      if (boxSize === 1) {
        if (this._buffer.length < 16) return;
        const bigSize = this._buffer.readBigUInt64BE(8);
        boxSize = Number(bigSize);
        headerSize = 16;
      } else if (boxSize === 0) {
        // Open-ended box; wait for more data
        return;
      }

      if (boxSize < headerSize) {
        // Corrupt header; drop byte and resync
        this._buffer = this._buffer.subarray(1);
        continue;
      }

      if (this._buffer.length < boxSize) return;

      const box = Buffer.from(this._buffer.subarray(0, boxSize));
      this._buffer = this._buffer.subarray(boxSize);

      if (boxType === 'ftyp') {
        this._initParts = [box];
        this.initSent = false;
      } else if (boxType === 'moov') {
        this.codec = extractAvcCodec(box);
        this._initParts.push(box);
        const initSeg = Buffer.concat(this._initParts);
        this.initSent = true;
        this.emit('init', { data: initSeg, codec: this.codec });
      } else if (boxType === 'moof') {
        this._fragParts = [box];
      } else if (boxType === 'mdat') {
        if (this._fragParts.length) {
          this._fragParts.push(box);
          const frag = Buffer.concat(this._fragParts);
          this._fragParts = [];
          this.emit('fragment', frag);
        }
      }
    }
  }
}

class CameraStreamManager extends EventEmitter {
  constructor() {
    super();
    this.proc = null;
    this.config = null;
    this.status = 'disconnected'; // disconnected | connecting | live | reconnecting | error
    this.lastError = null;
    this.latestFrame = null;
    this.latestFrameAt = null;
    this.latestFmp4Init = null;
    this.fmp4Codec = 'avc1.42e01e';
    this.fallbackActive = false;
    this.fps = 0;
    this._frameCountWindow = 0;
    this._fpsWindowStart = Date.now();
    this._buffer = Buffer.alloc(0);
    this._mp4Parser = new Mp4FragmentParser();
    this._shouldRun = false;
    this._reconnectAttempt = 0;
    this._reconnectTimer = null;
    this._stderrTail = '';
    this.ffmpegPath = findFfmpeg();

    this._mp4Parser.on('init', ({ data, codec }) => {
      this.latestFmp4Init = data;
      this.fmp4Codec = codec;
      if (this.status !== 'live') {
        this.status = 'live';
        this._reconnectAttempt = 0;
        this.lastError = null;
        this.emit('status', this.getStatus());
      }
      this.emit('fmp4Init', { data, codec });
    });

    this._mp4Parser.on('fragment', (frag) => {
      this.latestFrameAt = Date.now();
      this._frameCountWindow += 1;
      const elapsed = this.latestFrameAt - this._fpsWindowStart;
      if (elapsed >= 1000) {
        this.fps = Math.round((this._frameCountWindow * 10000) / elapsed) / 10;
        this._frameCountWindow = 0;
        this._fpsWindowStart = this.latestFrameAt;
        this.emit('status', this.getStatus());
      }
      if (this.status !== 'live') {
        this.status = 'live';
        this._reconnectAttempt = 0;
        this.lastError = null;
        this.emit('status', this.getStatus());
      }
      this.emit('fmp4Fragment', frag);
    });
  }

  refreshFfmpeg() {
    this.ffmpegPath = findFfmpeg();
    return this.ffmpegPath;
  }

  getStatus() {
    const activeStream = this.config
      ? (this.fallbackActive ? 'stream2' : this.config.stream || 'stream1')
      : 'stream1';
    const effectiveCfg = this.config ? { ...this.config, stream: activeStream } : null;
    return {
      status: this.status,
      connected: this.status === 'live',
      ffmpegAvailable: Boolean(this.ffmpegPath),
      ffmpegPath: this.ffmpegPath,
      host: this.config ? this.config.host || null : null,
      stream: activeStream,
      requestedStream: this.config ? this.config.stream || 'stream1' : 'stream1',
      transport: this.config ? this.config.transport || 'fmp4' : 'fmp4',
      autoFallbackSubstream: this.config ? Boolean(this.config.autoFallbackSubstream) : true,
      fallbackActive: this.fallbackActive,
      ownPath: Boolean(this.config && this.config.rtspUrl),
      fmp4Codec: this.fmp4Codec,
      hasFmp4Init: Boolean(this.latestFmp4Init),
      port: this.config ? Number(this.config.port) || 554 : 554,
      username: this.config ? this.config.username || '' : '',
      redactedUrl: effectiveCfg ? redactRtspUrl(buildRtspUrl(effectiveCfg)) : null,
      fps: this.fps,
      hasFrame: Boolean(this.latestFrame || this.latestFmp4Init),
      lastFrameAt: this.latestFrameAt,
      lastError: this.lastError,
      reconnectAttempt: this._reconnectAttempt,
    };
  }

  connect(cfg) {
    this.disconnect();
    this.refreshFfmpeg();
    if (!this.ffmpegPath) {
      this.status = 'error';
      this.lastError = 'ffmpeg was not found. Run "npm run install-ffmpeg" or install ffmpeg on your system.';
      this.emit('status', this.getStatus());
      return this.getStatus();
    }

    const rawUrl = wholeAddress(cfg);
    // The status is shown on screen, so it gets the name of the camera and never a login
    const host = rawUrl ? rawUrl.replace(/^rtsp:\/\//i, '').split(/[/?]/)[0].split('@').pop() : String(cfg.host || '').trim();
    if (!host && !rawUrl) {
      this.status = 'error';
      this.lastError = "Type your camera's address, or its whole rtsp:// address.";
      this.emit('status', this.getStatus());
      return this.getStatus();
    }

    this.config = {
      host,
      port: Number(cfg.port) || 554,
      stream: cfg.stream === 'stream2' ? 'stream2' : 'stream1',
      transport: cfg.transport === 'mjpeg' ? 'mjpeg' : 'fmp4',
      autoFallbackSubstream: cfg.autoFallbackSubstream !== false,
      username: String(cfg.username || '').trim(),
      password: String(cfg.password || ''),
      fps: Math.max(5, Math.min(30, Number(cfg.fps) || 24)),
      quality: Math.max(2, Math.min(12, Number(cfg.quality) || 4)),
      rtspUrl: rawUrl,
    };
    this._shouldRun = true;
    this._reconnectAttempt = 0;
    this.fallbackActive = false;
    this.latestFmp4Init = null;
    this.lastError = null;
    this._spawnStream();
    return this.getStatus();
  }

  disconnect() {
    this._shouldRun = false;
    if (this._reconnectTimer) {
      clearTimeout(this._reconnectTimer);
      this._reconnectTimer = null;
    }
    if (this.proc) {
      const p = this.proc;
      this.proc = null;
      try {
        p.kill('SIGTERM');
      } catch {
        // Ignore already exited
      }
      setTimeout(() => {
        try {
          if (!p.killed) p.kill('SIGKILL');
        } catch {
          // Ignore
        }
      }, 1000).unref();
    }
    this._buffer = Buffer.alloc(0);
    this._mp4Parser.reset();
    this.latestFmp4Init = null;
    this.fallbackActive = false;
    this.fps = 0;
    this.status = 'disconnected';
    this.emit('status', this.getStatus());
  }

  _spawnStream() {
    if (!this._shouldRun || !this.config || !this.ffmpegPath) return;

    const activeStream = this.fallbackActive ? 'stream2' : this.config.stream;
    const rtspUrl = buildRtspUrl({ ...this.config, stream: activeStream });
    this.status = this._reconnectAttempt > 0 ? 'reconnecting' : 'connecting';
    this._stderrTail = '';
    this._buffer = Buffer.alloc(0);
    this._mp4Parser.reset();
    this.latestFmp4Init = null;
    this._frameCountWindow = 0;
    this._fpsWindowStart = Date.now();
    this.emit('status', this.getStatus());

    const isFmp4 = this.config.transport === 'fmp4';
    const args = isFmp4
      ? [
          '-hide_banner',
          '-loglevel', 'warning',
          '-rtsp_transport', 'tcp',
          '-fflags', 'nobuffer',
          '-flags', 'low_delay',
          '-i', rtspUrl,
          '-an',
          '-c:v', 'copy',
          '-f', 'mp4',
          '-movflags', 'frag_keyframe+empty_moov+default_base_moof+omit_tfhd_offset',
          'pipe:1',
        ]
      : [
          '-hide_banner',
          '-loglevel', 'warning',
          '-rtsp_transport', 'tcp',
          '-fflags', 'nobuffer',
          '-flags', 'low_delay',
          '-analyzeduration', '1000000',
          '-probesize', '1000000',
          '-i', rtspUrl,
          '-vf', "scale='min(1920,iw)':-2",
          '-r', String(this.config.fps),
          '-q:v', String(this.config.quality),
          '-f', 'image2pipe',
          '-vcodec', 'mjpeg',
          'pipe:1',
        ];

    let proc;
    try {
      proc = spawn(this.ffmpegPath, args, { stdio: ['ignore', 'pipe', 'pipe'] });
    } catch (err) {
      this.status = 'error';
      this.lastError = `Failed to start ffmpeg: ${err.message}`;
      this.emit('status', this.getStatus());
      this._scheduleReconnect();
      return;
    }

    this.proc = proc;

    proc.stdout.on('data', (chunk) => {
      if (this.proc !== proc) return;
      if (isFmp4) {
        this._mp4Parser.push(chunk);
      } else {
        this._parseJpegStream(chunk);
      }
    });

    proc.stderr.on('data', (chunk) => {
      if (this.proc !== proc) return;
      const text = redactRtspUrl(chunk.toString('utf8'));
      this._stderrTail = (this._stderrTail + text).slice(-1000);
    });

    proc.on('error', (err) => {
      if (this.proc !== proc) return;
      this.lastError = `ffmpeg error: ${err.message}`;
      this.status = 'error';
      this.emit('status', this.getStatus());
    });

    proc.on('exit', (code, signal) => {
      if (this.proc !== proc) return;
      this.proc = null;
      this.fps = 0;
      if (!this._shouldRun) {
        this.status = 'disconnected';
        this.emit('status', this.getStatus());
        return;
      }

      const detail = this._stderrTail.trim().split('\n').slice(-2).join(' ');
      this.lastError = detail || `Stream exited (code ${code ?? 'none'}, signal ${signal ?? 'none'})`;
      this.status = 'reconnecting';
      this.emit('status', this.getStatus());
      this._scheduleReconnect();
    });
  }

  _scheduleReconnect() {
    if (!this._shouldRun) return;
    const delays = [2000, 4000, 8000, 15000];
    const delay = delays[Math.min(this._reconnectAttempt, delays.length - 1)];
    this._reconnectAttempt += 1;

    // Dual-TV safety: automatically drop to stream2 after 3 failed attempts on stream1
    if (
      this.config &&
      this.config.autoFallbackSubstream &&
      !this.config.rtspUrl &&
      this.config.stream === 'stream1' &&
      !this.fallbackActive &&
      this._reconnectAttempt >= 3
    ) {
      this.fallbackActive = true;
      this.emit('status', this.getStatus());
    }

    if (this._reconnectTimer) clearTimeout(this._reconnectTimer);
    this._reconnectTimer = setTimeout(() => {
      this._reconnectTimer = null;
      this._spawnStream();
    }, delay);
    if (this._reconnectTimer.unref) this._reconnectTimer.unref();
  }

  _parseJpegStream(chunk) {
    this._buffer = this._buffer.length ? Buffer.concat([this._buffer, chunk]) : chunk;

    if (this._buffer.length > 8 * 1024 * 1024) {
      this._buffer = this._buffer.subarray(this._buffer.length - 1024 * 1024);
    }

    while (true) {
      const start = this._buffer.indexOf(SOI);
      if (start === -1) {
        if (this._buffer.length > 2) this._buffer = this._buffer.subarray(this._buffer.length - 2);
        return;
      }
      if (start > 0) {
        this._buffer = this._buffer.subarray(start);
      }

      const end = this._buffer.indexOf(EOI, 2);
      if (end === -1) return;

      const frame = Buffer.from(this._buffer.subarray(0, end + 2));
      this._buffer = this._buffer.subarray(end + 2);

      this.latestFrame = frame;
      this.latestFrameAt = Date.now();
      this._frameCountWindow += 1;

      const elapsed = this.latestFrameAt - this._fpsWindowStart;
      if (elapsed >= 1000) {
        this.fps = Math.round((this._frameCountWindow * 10000) / elapsed) / 10;
        this._frameCountWindow = 0;
        this._fpsWindowStart = this.latestFrameAt;
        this.emit('status', this.getStatus());
      }

      if (this.status !== 'live') {
        this.status = 'live';
        this._reconnectAttempt = 0;
        this.lastError = null;
        this.emit('status', this.getStatus());
      }

      this.emit('frame', frame);
    }
  }
}

module.exports = {
  CameraStreamManager,
  Mp4FragmentParser,
  extractAvcCodec,
  findFfmpeg,
  buildRtspUrl,
  wholeAddress,
  redactRtspUrl,
};
