'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const {
  SecretVault,
  detectProvider,
  maskKey,
  scrubSecrets,
  isLoopbackRequest,
} = require('../lib/secrets');

test('detectProvider identifies Gemini, OpenAI, and rejects invalid formats', () => {
  assert.equal(detectProvider('AIzaSyFakeTestKey1234567890'), 'gemini');
  assert.equal(detectProvider('sk-projFakeOpenAiKey9876543210'), 'openai');
  assert.equal(detectProvider('not-a-valid-key'), null);
  assert.equal(detectProvider('AIzaShort'), null);
  assert.equal(detectProvider(''), null);
});

test('maskKey hides secret interior and scrubSecrets redacts keys & RTSP creds', () => {
  assert.equal(maskKey('AIzaSyFakeTestKey1234567890'), 'AIza••••7890');
  assert.equal(maskKey('short'), '••••');
  assert.equal(maskKey(''), null);

  const leak =
    'Bad request for AIzaSyFakeTestKey1234567890 and sk-projFakeOpenAiKey9876543210 via rtsp://tapoUser:secretPass@192.168.1.20:554/stream1';
  const scrubbed = scrubSecrets(leak);
  assert.equal(scrubbed.includes('AIzaSyFakeTestKey1234567890'), false);
  assert.equal(scrubbed.includes('sk-projFakeOpenAiKey9876543210'), false);
  assert.equal(scrubbed.includes('secretPass'), false);
  assert.equal(scrubbed.includes('[REDACTED]'), true);
});

test('SecretVault encrypts at rest with 0600 permissions and never exposes raw keys in summary', () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'snow-vault-test-'));
  const prevGemini = process.env.GEMINI_API_KEY;
  const prevOpenai = process.env.OPENAI_API_KEY;
  delete process.env.GEMINI_API_KEY;
  delete process.env.OPENAI_API_KEY;

  try {
    const vault = new SecretVault(tmpDir);
    const fakeGemini = 'AIzaSyFakeVaultSecretValue9988';
    const fakeOpenai = 'sk-projFakeOpenAiSecretValue7766';

    vault.setKey('gemini', fakeGemini);
    vault.setKey('openai', fakeOpenai);

    // Encrypted store must not contain plaintext keys
    const rawStore = fs.readFileSync(vault.storeFile, 'utf8');
    assert.equal(rawStore.includes(fakeGemini), false);
    assert.equal(rawStore.includes(fakeOpenai), false);

    // Permissions must be owner-only (0600) on POSIX
    if (process.platform !== 'win32') {
      assert.equal(fs.statSync(vault.keyFile).mode & 0o777, 0o600);
      assert.equal(fs.statSync(vault.storeFile).mode & 0o777, 0o600);
    }

    // Decrypt accurately
    assert.deepEqual(vault.resolveKey('gemini'), {
      provider: 'gemini',
      apiKey: fakeGemini,
      source: 'vault',
    });
    assert.deepEqual(vault.resolveKey('openai'), {
      provider: 'openai',
      apiKey: fakeOpenai,
      source: 'vault',
    });

    // Public summary contains only masked hints, never raw keys
    const summary = vault.getPublicSummary();
    assert.equal(summary.anyConfigured, true);
    assert.equal(summary.defaultProvider, 'gemini');
    assert.equal(summary.gemini.hint, 'AIza••••9988');
    assert.equal(summary.openai.hint, 'sk-p••••7766');
    const serialized = JSON.stringify(summary);
    assert.equal(serialized.includes(fakeGemini), false);
    assert.equal(serialized.includes(fakeOpenai), false);

    // Delete single key then all
    vault.deleteKey('gemini');
    assert.equal(vault.getPublicSummary().gemini.configured, false);
    assert.equal(vault.getPublicSummary().openai.configured, true);
    assert.equal(vault.getPublicSummary().defaultProvider, 'openai');

    vault.deleteKey();
    assert.equal(vault.getPublicSummary().anyConfigured, false);
    assert.equal(fs.existsSync(vault.storeFile), false);
  } finally {
    if (prevGemini !== undefined) process.env.GEMINI_API_KEY = prevGemini;
    if (prevOpenai !== undefined) process.env.OPENAI_API_KEY = prevOpenai;
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('isLoopbackRequest accepts only direct localhost without proxy forwarding headers', () => {
  assert.equal(isLoopbackRequest({ socket: { remoteAddress: '127.0.0.1' }, headers: {} }), true);
  assert.equal(isLoopbackRequest({ socket: { remoteAddress: '::1' }, headers: {} }), true);
  assert.equal(isLoopbackRequest({ socket: { remoteAddress: '::ffff:127.0.0.1' }, headers: {} }), true);
  assert.equal(isLoopbackRequest({ socket: { remoteAddress: '192.168.1.50' }, headers: {} }), false);
  assert.equal(
    isLoopbackRequest({
      socket: { remoteAddress: '127.0.0.1' },
      headers: { 'x-forwarded-for': '192.168.1.50' },
    }),
    false
  );
});
