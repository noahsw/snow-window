// Persistent paintable Snow Mask brush overlay (R channel = force snow, G channel = keep clear)

export class MaskPainter {
  constructor(overlayCanvas, { onChange, onCommit } = {}) {
    this.overlay = overlayCanvas;
    this.ctx = overlayCanvas.getContext('2d');
    this.onChange = onChange || (() => {});
    this.onCommit = onCommit || (() => {});

    // Internal mask stored at clean 16:9 resolution
    this.maskCanvas = document.createElement('canvas');
    this.maskCanvas.width = 640;
    this.maskCanvas.height = 360;
    this.maskCtx = this.maskCanvas.getContext('2d', { willReadFrequently: true });

    this.active = false;
    this.brushMode = 'add'; // 'add' | 'clear' | 'erase'
    this.brushSize = 38;
    this.drawing = false;
    this.lastPos = null;
    this._saveTimer = null;

    this._onPointerDown = (e) => this._startDraw(e);
    this._onPointerMove = (e) => this._moveDraw(e);
    this._onPointerUp = () => this._endDraw();

    overlayCanvas.addEventListener('pointerdown', this._onPointerDown);
    window.addEventListener('pointermove', this._onPointerMove);
    window.addEventListener('pointerup', this._onPointerUp);
    window.addEventListener('resize', () => this.resize());
    this.resize();
  }

  resize() {
    const rect = this.overlay.parentElement
      ? this.overlay.parentElement.getBoundingClientRect()
      : { width: window.innerWidth, height: window.innerHeight };
    const w = Math.max(1, Math.round(rect.width));
    const h = Math.max(1, Math.round(rect.height));
    if (this.overlay.width !== w || this.overlay.height !== h) {
      this.overlay.width = w;
      this.overlay.height = h;
      this._renderPreview();
    }
  }

  setActive(active) {
    this.active = Boolean(active);
    this.overlay.classList.toggle('is-active', this.active);
    if (this.active) {
      this.resize();
      this._renderPreview();
    } else {
      this.ctx.clearRect(0, 0, this.overlay.width, this.overlay.height);
    }
  }

  setBrushMode(mode) {
    this.brushMode = mode;
  }

  setBrushSize(size) {
    this.brushSize = Math.max(8, Math.min(120, Number(size) || 38));
  }

  async loadFromUrl(url) {
    return new Promise((resolve) => {
      const img = new Image();
      img.crossOrigin = 'anonymous';
      img.onload = () => {
        this.maskCtx.clearRect(0, 0, this.maskCanvas.width, this.maskCanvas.height);
        this.maskCtx.drawImage(img, 0, 0, this.maskCanvas.width, this.maskCanvas.height);
        this._renderPreview();
        this.onChange(this.maskCanvas);
        resolve(true);
      };
      img.onerror = () => resolve(false);
      img.src = `${url}${url.includes('?') ? '&' : '?'}t=${Date.now()}`;
    });
  }

  clear({ broadcast = true } = {}) {
    this.maskCtx.clearRect(0, 0, this.maskCanvas.width, this.maskCanvas.height);
    this._renderPreview();
    this.onChange(this.maskCanvas);
    if (broadcast) this.onCommit(null);
  }

  _toMaskCoords(e) {
    const rect = this.overlay.getBoundingClientRect();
    const x = ((e.clientX - rect.left) / Math.max(1, rect.width)) * this.maskCanvas.width;
    const y = ((e.clientY - rect.top) / Math.max(1, rect.height)) * this.maskCanvas.height;
    return { x, y };
  }

  _startDraw(e) {
    if (!this.active) return;
    e.preventDefault();
    this.drawing = true;
    const pos = this._toMaskCoords(e);
    this.lastPos = pos;
    this._dab(pos.x, pos.y);
    this._renderPreview();
    this.onChange(this.maskCanvas);
  }

  _moveDraw(e) {
    if (!this.active || !this.drawing) return;
    const pos = this._toMaskCoords(e);
    const prev = this.lastPos || pos;
    const dist = Math.hypot(pos.x - prev.x, pos.y - prev.y);
    const steps = Math.max(1, Math.ceil(dist / 4));
    for (let i = 1; i <= steps; i++) {
      const t = i / steps;
      this._dab(prev.x + (pos.x - prev.x) * t, prev.y + (pos.y - prev.y) * t);
    }
    this.lastPos = pos;
    this._renderPreview();
    this.onChange(this.maskCanvas);
  }

  _endDraw() {
    if (!this.drawing) return;
    this.drawing = false;
    this.lastPos = null;
    if (this._saveTimer) clearTimeout(this._saveTimer);
    this._saveTimer = setTimeout(() => {
      const dataUrl = this.maskCanvas.toDataURL('image/png');
      this.onCommit(dataUrl);
    }, 350);
  }

  _dab(x, y) {
    const ctx = this.maskCtx;
    const r = this.brushSize * 0.5;
    ctx.save();
    if (this.brushMode === 'erase') {
      ctx.globalCompositeOperation = 'destination-out';
      const grad = ctx.createRadialGradient(x, y, r * 0.2, x, y, r);
      grad.addColorStop(0, 'rgba(0,0,0,1)');
      grad.addColorStop(1, 'rgba(0,0,0,0)');
      ctx.fillStyle = grad;
      ctx.beginPath();
      ctx.arc(x, y, r, 0, Math.PI * 2);
      ctx.fill();
    } else {
      ctx.globalCompositeOperation = 'source-over';
      const grad = ctx.createRadialGradient(x, y, r * 0.25, x, y, r);
      if (this.brushMode === 'add') {
        grad.addColorStop(0, 'rgba(255, 0, 0, 0.85)');
        grad.addColorStop(1, 'rgba(255, 0, 0, 0)');
      } else {
        grad.addColorStop(0, 'rgba(0, 255, 0, 0.85)');
        grad.addColorStop(1, 'rgba(0, 255, 0, 0)');
      }
      ctx.fillStyle = grad;
      ctx.beginPath();
      ctx.arc(x, y, r, 0, Math.PI * 2);
      ctx.fill();
    }
    ctx.restore();
  }

  _renderPreview() {
    if (!this.active) return;
    const w = this.overlay.width;
    const h = this.overlay.height;
    this.ctx.clearRect(0, 0, w, h);
    this.ctx.save();
    this.ctx.globalAlpha = 0.42;
    this.ctx.drawImage(this.maskCanvas, 0, 0, w, h);
    this.ctx.restore();
  }

  getCanvas() {
    return this.maskCanvas;
  }

  destroy() {
    if (this._saveTimer) clearTimeout(this._saveTimer);
    this.overlay.removeEventListener('pointerdown', this._onPointerDown);
    window.removeEventListener('pointermove', this._onPointerMove);
    window.removeEventListener('pointerup', this._onPointerUp);
  }
}
