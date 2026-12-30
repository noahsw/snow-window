// Procedural Web Audio API winter soundscape (filtered wind + cozy hearth crackle)

export class WinterAudioEngine {
  constructor() {
    this.ctx = null;
    this.master = null;
    this.windGain = null;
    this.windFilter = null;
    this.windSubFilter = null;
    this.fireGain = null;
    this.crackleTimer = null;
    this.enabled = false;
    this.windVolume = 0.55;
    this.fireVolume = 0.35;
    this.windStrength = 0.32;
    this.gust = 0;
  }

  _init() {
    if (this.ctx) return;
    const AudioCtx = window.AudioContext || window.webkitAudioContext;
    if (!AudioCtx) return;

    const ctx = new AudioCtx();
    this.ctx = ctx;

    const master = ctx.createGain();
    master.gain.value = 0.0001;
    master.connect(ctx.destination);
    this.master = master;

    // Generate looping pink-ish noise buffer (4 seconds stereo)
    const sampleRate = ctx.sampleRate;
    const length = sampleRate * 4;
    const noiseBuf = ctx.createBuffer(2, length, sampleRate);
    for (let ch = 0; ch < 2; ch++) {
      const data = noiseBuf.getChannelData(ch);
      let b0 = 0, b1 = 0, b2 = 0, b3 = 0, b4 = 0, b5 = 0, b6 = 0;
      for (let i = 0; i < length; i++) {
        const white = Math.random() * 2 - 1;
        b0 = 0.99886 * b0 + white * 0.0555179;
        b1 = 0.99332 * b1 + white * 0.0750759;
        b2 = 0.96900 * b2 + white * 0.1538520;
        b3 = 0.86650 * b3 + white * 0.3104856;
        b4 = 0.55000 * b4 + white * 0.5329522;
        b5 = -0.7616 * b5 - white * 0.0168980;
        data[i] = (b0 + b1 + b2 + b3 + b4 + b5 + b6 + white * 0.5362) * 0.04;
        b6 = white * 0.115926;
      }
    }

    // Wind voice: resonant bandpass + soft lowpass for howling winter draft
    const windSrc = ctx.createBufferSource();
    windSrc.buffer = noiseBuf;
    windSrc.loop = true;

    const windFilter = ctx.createBiquadFilter();
    windFilter.type = 'bandpass';
    windFilter.frequency.value = 340;
    windFilter.Q.value = 1.6;

    const windSub = ctx.createBiquadFilter();
    windSub.type = 'lowpass';
    windSub.frequency.value = 680;

    const windGain = ctx.createGain();
    windGain.gain.value = 0.0001;

    windSrc.connect(windFilter);
    windFilter.connect(windSub);
    windSub.connect(windGain);
    windGain.connect(master);
    windSrc.start();

    this.windFilter = windFilter;
    this.windSubFilter = windSub;
    this.windGain = windGain;

    // Slow LFO modulating wind sweep
    const lfo = ctx.createOscillator();
    lfo.type = 'sine';
    lfo.frequency.value = 0.11;
    const lfoGain = ctx.createGain();
    lfoGain.gain.value = 140;
    lfo.connect(lfoGain);
    lfoGain.connect(windFilter.frequency);
    lfo.start();

    // Hearth bed (warm low rumble)
    const fireSrc = ctx.createBufferSource();
    fireSrc.buffer = noiseBuf;
    fireSrc.loop = true;

    const fireLow = ctx.createBiquadFilter();
    fireLow.type = 'lowpass';
    fireLow.frequency.value = 155;
    fireLow.Q.value = 0.7;

    const fireGain = ctx.createGain();
    fireGain.gain.value = 0.0001;

    fireSrc.connect(fireLow);
    fireLow.connect(fireGain);
    fireGain.connect(master);
    fireSrc.start();

    this.fireGain = fireGain;
    this._scheduleCrackle();
  }

  _scheduleCrackle() {
    if (this.crackleTimer) clearTimeout(this.crackleTimer);
    const delay = 140 + Math.random() * 680;
    this.crackleTimer = setTimeout(() => {
      if (this.enabled && this.fireVolume > 0.02 && this.ctx && this.ctx.state === 'running') {
        this._triggerPop();
      }
      this._scheduleCrackle();
    }, delay);
  }

  _triggerPop() {
    const ctx = this.ctx;
    const now = ctx.currentTime;
    const dur = 0.012 + Math.random() * 0.032;
    const bufLen = Math.floor(ctx.sampleRate * dur);
    const buf = ctx.createBuffer(1, bufLen, ctx.sampleRate);
    const d = buf.getChannelData(0);
    for (let i = 0; i < bufLen; i++) {
      const env = Math.pow(1 - i / bufLen, 2.6);
      d[i] = (Math.random() * 2 - 1) * env;
    }

    const src = ctx.createBufferSource();
    src.buffer = buf;

    const filter = ctx.createBiquadFilter();
    filter.type = 'bandpass';
    filter.frequency.value = 900 + Math.random() * 2800;
    filter.Q.value = 1.1;

    const gain = ctx.createGain();
    gain.gain.value = (0.04 + Math.random() * 0.1) * this.fireVolume;

    src.connect(filter);
    filter.connect(gain);
    gain.connect(this.master);
    src.start(now);
  }

  async setEnabled(enabled) {
    this.enabled = Boolean(enabled);
    if (this.enabled) {
      this._init();
      if (this.ctx && this.ctx.state === 'suspended') {
        await this.ctx.resume().catch(() => {});
      }
    }
    this._applyLevels();
  }

  update({ wind = 0.32, windVolume = 0.55, fireplaceVolume = 0.35, gust = 0 } = {}) {
    this.windStrength = Math.abs(wind);
    this.windVolume = windVolume;
    this.fireVolume = fireplaceVolume;
    this.gust = Math.max(0, gust);
    this._applyLevels();
  }

  _applyLevels() {
    if (!this.ctx || !this.master) return;
    const now = this.ctx.currentTime;
    const targetMaster = this.enabled ? 0.85 : 0.0001;
    this.master.gain.setTargetAtTime(targetMaster, now, 0.25);

    const windEnergy = Math.min(1.5, 0.28 + this.windStrength * 0.85 + this.gust * 0.7);
    this.windGain.gain.setTargetAtTime(Math.max(0.0001, this.windVolume * windEnergy * 0.75), now, 0.2);
    this.windFilter.frequency.setTargetAtTime(220 + this.windStrength * 360 + this.gust * 380, now, 0.25);
    this.windSubFilter.frequency.setTargetAtTime(480 + this.windStrength * 640 + this.gust * 520, now, 0.25);

    this.fireGain.gain.setTargetAtTime(Math.max(0.0001, this.fireVolume * 0.65), now, 0.25);
  }

  destroy() {
    if (this.crackleTimer) clearTimeout(this.crackleTimer);
    if (this.ctx) {
      this.ctx.close().catch(() => {});
      this.ctx = null;
    }
  }
}
