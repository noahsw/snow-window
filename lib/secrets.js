'use strict';

const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');

const VALID_PROVIDERS = new Set(['gemini', 'openai']);
const ALGORITHM = 'aes-256-gcm';

function detectProvider(key) {
  const k = String(key || '').trim();
  if (/^AIza[A-Za-z0-9_-]{10,}$/.test(k)) return 'gemini';
  if (/^sk-[A-Za-z0-9_-]{10,}$/.test(k)) return 'openai';
  return null;
}

function maskKey(key) {
  const k = String(key || '').trim();
  if (!k) return null;
  if (k.length < 10) return '••••';
  return `${k.slice(0, 4)}••••${k.slice(-4)}`;
}

function scrubSecrets(text) {
  return String(text ?? '')
    .replace(/AIza[A-Za-z0-9_-]{12,}/g, '[REDACTED]')
    .replace(/sk-[A-Za-z0-9_-]{12,}/g, '[REDACTED]')
    .replace(/(rtsp:\/\/)[^:/@\s]+:[^@\s]+@/gi, '$1[REDACTED]@');
}

function isLoopbackRequest(req) {
  if (!req) return false;
  if (req.headers && req.headers['x-forwarded-for']) return false;
  const addr = req.socket ? req.socket.remoteAddress : '';
  return addr === '127.0.0.1' || addr === '::1' || addr === '::ffff:127.0.0.1';
}

function writeFileSecure(filePath, data) {
  const tmpPath = `${filePath}.tmp.${process.pid}.${Date.now()}`;
  fs.writeFileSync(tmpPath, data, { mode: 0o600 });
  try {
    fs.chmodSync(tmpPath, 0o600);
  } catch {
    // Windows / non-POSIX filesystems ignore chmod
  }
  fs.renameSync(tmpPath, filePath);
  try {
    fs.chmodSync(filePath, 0o600);
  } catch {
    // Ignore
  }
}

class SecretVault {
  constructor(dataDir) {
    this.dataDir = dataDir;
    this.keyFile = path.join(dataDir, '.vault-key');
    this.storeFile = path.join(dataDir, 'secrets.enc.json');
    fs.mkdirSync(dataDir, { recursive: true });
  }

  _getOrCreateMasterKey() {
    if (fs.existsSync(this.keyFile)) {
      const hex = fs.readFileSync(this.keyFile, 'utf8').trim();
      const buf = Buffer.from(hex, 'hex');
      if (buf.length === 32) return buf;
    }
    const key = crypto.randomBytes(32);
    writeFileSecure(this.keyFile, key.toString('hex'));
    return key;
  }

  _readAllDecrypted() {
    if (!fs.existsSync(this.storeFile)) return {};
    try {
      const master = this._getOrCreateMasterKey();
      const envelope = JSON.parse(fs.readFileSync(this.storeFile, 'utf8'));
      const result = {};
      for (const provider of VALID_PROVIDERS) {
        const entry = envelope[provider];
        if (!entry || !entry.iv || !entry.tag || !entry.ciphertext) continue;
        try {
          const decipher = crypto.createDecipheriv(ALGORITHM, master, Buffer.from(entry.iv, 'base64'));
          decipher.setAuthTag(Buffer.from(entry.tag, 'base64'));
          const plain = Buffer.concat([
            decipher.update(Buffer.from(entry.ciphertext, 'base64')),
            decipher.final(),
          ]).toString('utf8');
          if (plain) result[provider] = plain;
        } catch {
          // Skip corrupted entry
        }
      }
      return result;
    } catch {
      return {};
    }
  }

  _writeAllEncrypted(map) {
    const entries = Object.keys(map).filter((k) => VALID_PROVIDERS.has(k) && map[k]);
    if (!entries.length) {
      try { fs.unlinkSync(this.storeFile); } catch {}
      return;
    }
    const master = this._getOrCreateMasterKey();
    const envelope = { v: 1 };
    for (const provider of entries) {
      const iv = crypto.randomBytes(12);
      const cipher = crypto.createCipheriv(ALGORITHM, master, iv);
      const ciphertext = Buffer.concat([cipher.update(String(map[provider]), 'utf8'), cipher.final()]);
      const tag = cipher.getAuthTag();
      envelope[provider] = {
        iv: iv.toString('base64'),
        tag: tag.toString('base64'),
        ciphertext: ciphertext.toString('base64'),
        updatedAt: Date.now(),
      };
    }
    writeFileSecure(this.storeFile, JSON.stringify(envelope, null, 2));
  }

  setKey(provider, apiKey) {
    const normProvider = String(provider || '').toLowerCase().trim();
    if (!VALID_PROVIDERS.has(normProvider)) {
      throw new Error(`Unsupported provider "${provider}". Expected "gemini" or "openai".`);
    }
    const cleanKey = String(apiKey || '').trim();
    if (!cleanKey) {
      throw new Error('API key cannot be empty.');
    }
    const current = this._readAllDecrypted();
    current[normProvider] = cleanKey;
    this._writeAllEncrypted(current);
    return this.getPublicSummary();
  }

  deleteKey(provider) {
    if (!provider) {
      try { fs.unlinkSync(this.storeFile); } catch {}
      return this.getPublicSummary();
    }
    const normProvider = String(provider).toLowerCase().trim();
    const current = this._readAllDecrypted();
    delete current[normProvider];
    this._writeAllEncrypted(current);
    return this.getPublicSummary();
  }

  resolveKey(preferredProvider = 'auto') {
    const pref = String(preferredProvider || 'auto').toLowerCase().trim();
    const envMap = {
      gemini: String(process.env.GEMINI_API_KEY || '').trim(),
      openai: String(process.env.OPENAI_API_KEY || '').trim(),
    };
    const vaultMap = this._readAllDecrypted();

    const order =
      pref === 'gemini' ? ['gemini'] : pref === 'openai' ? ['openai'] : ['gemini', 'openai'];

    for (const p of order) {
      if (envMap[p]) return { provider: p, apiKey: envMap[p], source: 'env' };
    }
    for (const p of order) {
      if (vaultMap[p]) return { provider: p, apiKey: vaultMap[p], source: 'vault' };
    }
    return null;
  }

  getPublicSummary() {
    const envGemini = String(process.env.GEMINI_API_KEY || '').trim();
    const envOpenai = String(process.env.OPENAI_API_KEY || '').trim();
    const vaultMap = this._readAllDecrypted();

    const gemini = envGemini
      ? { configured: true, source: 'env', hint: maskKey(envGemini) }
      : vaultMap.gemini
        ? { configured: true, source: 'vault', hint: maskKey(vaultMap.gemini) }
        : { configured: false, source: 'none', hint: null };

    const openai = envOpenai
      ? { configured: true, source: 'env', hint: maskKey(envOpenai) }
      : vaultMap.openai
        ? { configured: true, source: 'vault', hint: maskKey(vaultMap.openai) }
        : { configured: false, source: 'none', hint: null };

    const defaultProvider = gemini.configured ? 'gemini' : openai.configured ? 'openai' : null;

    return {
      gemini,
      openai,
      anyConfigured: gemini.configured || openai.configured,
      defaultProvider,
    };
  }
}

module.exports = {
  SecretVault,
  detectProvider,
  maskKey,
  scrubSecrets,
  isLoopbackRequest,
  VALID_PROVIDERS,
};
