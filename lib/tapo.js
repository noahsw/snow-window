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

function redactRtspUrl(url) {
  return String(url || '').replace(/\/\/([^:/@]+):([^@]+)@/, '//$1:***@');
}

class TapoStreamManager extends EventEmitter {
  constructor() {
    super();
    this.proc = null;
    this.config = null;
    this.status = 'disconnected'; // disconnected | connecting | live | reconnecting | error
    this.lastError = null;
    this.latestFrame = null;
    this.latestFrameAt = null;
    this.fps = 0;
    this._frameCountWindow = 0;
    this._fpsWindowStart = Date.now();
    this._buffer = Buffer.alloc(0);
    this._shouldRun = false;
    this._reconnectAttempt = 0;
    this._reconnectTimer = null;
    this._stderrTail = '';
    this.ffmpegPath = findFfmpeg();
  }

  refreshFfmpeg() {
    this.ffmpegPath = findFfmpeg();
    return this.ffmpegPath;
  }

  getStatus() {
    return {
      status: this.status,
      connected: this.status === 'live',
      ffmpegAvailable: Boolean(this.ffmpegPath),
      ffmpegPath: this.ffmpegPath,
      host: this.config ? this.config.host || null : null,
      stream: this.config ? this.config.stream || 'stream1' : 'stream1',
      port: this.config ? Number(this.config.port) || 554 : 554,
      username: this.config ? this.config.username || '' : '',
      redactedUrl: this.config ? redactRtspUrl(buildRtspUrl(this.config)) : null,
      fps: this.fps,
      hasFrame: Boolean(this.latestFrame),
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

    const host = String(cfg.host || '').trim();
    const rawUrl = String(cfg.rtspUrl || '').trim();
    if (!host && !rawUrl) {
      this.status = 'error';
      this.lastError = 'Enter your Tapo camera IP address or RTSP URL.';
      this.emit('status', this.getStatus());
      return this.getStatus();
    }

    this.config = {
      host,
      port: Number(cfg.port) || 554,
      stream: cfg.stream === 'stream2' ? 'stream2' : 'stream1',
      username: String(cfg.username || '').trim(),
      password: String(cfg.password || ''),
      fps: Math.max(5, Math.min(30, Number(cfg.fps) || 24)),
      quality: Math.max(2, Math.min(12, Number(cfg.quality) || 4)),
      rtspUrl: rawUrl,
    };
    this._shouldRun = true;
    this._reconnectAttempt = 0;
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
    this.fps = 0;
    this.status = 'disconnected';
    this.emit('status', this.getStatus());
  }

  _spawnStream() {
    if (!this._shouldRun || !this.config || !this.ffmpegPath) return;

    const rtspUrl = buildRtspUrl(this.config);
    this.status = this._reconnectAttempt > 0 ? 'reconnecting' : 'connecting';
    this._stderrTail = '';
    this._buffer = Buffer.alloc(0);
    this._frameCountWindow = 0;
    this._fpsWindowStart = Date.now();
    this.emit('status', this.getStatus());

    const args = [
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
      this._parseJpegStream(chunk);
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
    if (this._reconnectTimer) clearTimeout(this._reconnectTimer);
    this._reconnectTimer = setTimeout(() => {
      this._reconnectTimer = null;
      this._spawnStream();
    }, delay);
    if (this._reconnectTimer.unref) this._reconnectTimer.unref();
  }

  _parseJpegStream(chunk) {
    this._buffer = this._buffer.length ? Buffer.concat([this._buffer, chunk]) : chunk;

    // Prevent unbounded growth if garbage arrives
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

module.exports = { TapoStreamManager, findFfmpeg, buildRtspUrl, redactRtspUrl };
