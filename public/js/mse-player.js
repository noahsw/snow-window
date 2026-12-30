// Zero-CPU H.264 fragmented MP4 MSE player fed from /ws/fmp4

export class MseCameraPlayer {
  constructor({ onVideoReady, onError } = {}) {
    this.onVideoReady = onVideoReady || (() => {});
    this.onError = onError || (() => {});
    this.ws = null;
    this.ms = null;
    this.sb = null;
    this.video = null;
    this.queue = [];
    this.objectUrl = null;
    this.active = false;
    this.codec = 'avc1.42e01e';
  }

  static isSupported() {
    return typeof window !== 'undefined' && typeof window.MediaSource !== 'undefined';
  }

  start() {
    if (this.active) return;
    if (!MseCameraPlayer.isSupported()) {
      this.onError(new Error('MediaSource Extensions unavailable in this browser.'));
      return;
    }

    this.active = true;
    const video = document.createElement('video');
    video.muted = true;
    video.playsInline = true;
    video.autoplay = true;
    this.video = video;

    const ms = new MediaSource();
    this.ms = ms;
    this.objectUrl = URL.createObjectURL(ms);
    video.src = this.objectUrl;

    ms.addEventListener('sourceopen', () => {
      this._connectWs();
    }, { once: true });

    video.addEventListener('loadeddata', () => {
      video.play().catch(() => {});
      this.onVideoReady(video);
    }, { once: true });
  }

  _connectWs() {
    if (!this.active) return;
    const proto = location.protocol === 'https:' ? 'wss' : 'ws';
    const ws = new WebSocket(`${proto}://${location.host}/ws/fmp4`);
    ws.binaryType = 'arraybuffer';
    this.ws = ws;

    ws.onmessage = (evt) => {
      if (!this.active) return;
      if (typeof evt.data === 'string') {
        try {
          const msg = JSON.parse(evt.data);
          if (msg.type === 'init' && msg.codec) {
            this.codec = msg.codec;
            this._ensureSourceBuffer(msg.codec);
          }
        } catch {}
        return;
      }

      if (!this.sb) this._ensureSourceBuffer(this.codec);
      if (!this.sb) return;
      this.queue.push(new Uint8Array(evt.data));
      this._flush();
    };

    ws.onerror = () => {
      if (this.active) this.onError(new Error('H.264 stream WebSocket error'));
    };
  }

  _ensureSourceBuffer(codec) {
    if (this.sb || !this.ms || this.ms.readyState !== 'open') return;
    const candidates = [
      `video/mp4; codecs="${codec}"`,
      'video/mp4; codecs="avc1.640028"',
      'video/mp4; codecs="avc1.42e01e"',
    ];
    const mime = candidates.find((c) => MediaSource.isTypeSupported(c));
    if (!mime) {
      this.onError(new Error(`Codec not supported by MSE: ${codec}`));
      this.stop();
      return;
    }
    try {
      const sb = this.ms.addSourceBuffer(mime);
      sb.mode = 'segments';
      sb.addEventListener('updateend', () => this._flush());
      sb.addEventListener('error', () => this.onError(new Error('MSE SourceBuffer error')));
      this.sb = sb;
    } catch (err) {
      this.onError(err);
      this.stop();
    }
  }

  _flush() {
    if (!this.sb || this.sb.updating || !this.queue.length || !this.ms || this.ms.readyState !== 'open') return;
    // Keep live edge tight: trim old buffered data beyond 6s
    try {
      if (this.sb.buffered.length > 0 && this.video) {
        const end = this.sb.buffered.end(this.sb.buffered.length - 1);
        if (this.video.currentTime < end - 2.0) {
          this.video.currentTime = end - 0.35;
        }
        const start = this.sb.buffered.start(0);
        if (end - start > 10 && this.video.currentTime - start > 4) {
          this.sb.remove(start, this.video.currentTime - 2);
          return;
        }
      }
      const next = this.queue.shift();
      this.sb.appendBuffer(next);
    } catch {
      this.queue.length = 0;
    }
  }

  stop() {
    this.active = false;
    this.queue.length = 0;
    if (this.ws) {
      try { this.ws.close(); } catch {}
      this.ws = null;
    }
    if (this.video) {
      try {
        this.video.pause();
        this.video.removeAttribute('src');
        this.video.load();
      } catch {}
      this.video = null;
    }
    if (this.objectUrl) {
      URL.revokeObjectURL(this.objectUrl);
      this.objectUrl = null;
    }
    this.sb = null;
    this.ms = null;
  }
}
