'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { createApp } = require('../server');

// Minimal valid 1x1 PNG data URL
const TINY_PNG_DATA_URL =
  'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==';

test('Snow Window HTTP API and views work end-to-end', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'snow-window-test-'));
  const app = createApp({ dataDir: tmpDir });
  await new Promise((resolve) => app.server.listen(0, '127.0.0.1', resolve));
  const { port } = app.server.address();
  const base = `http://127.0.0.1:${port}`;

  try {
    // HTML views
    for (const route of ['/', '/tv', '/remote']) {
      const res = await fetch(`${base}${route}`);
      assert.equal(res.status, 200, `Expected 200 for ${route}`);
      const html = await res.text();
      assert.ok(html.includes('<!DOCTYPE html>'), `Expected HTML doctype for ${route}`);
    }

    // Demo assets exist and serve as JPEG
    for (const asset of ['/assets/demo-clear.jpg', '/assets/demo-snow.jpg', '/assets/demo-snow-night.jpg']) {
      const res = await fetch(`${base}${asset}`);
      assert.equal(res.status, 200);
      assert.equal(res.headers.get('content-type'), 'image/jpeg');
    }

    // State read, clamp, persist (including v1.1 nightMode, autoNudgeFallback & v1.3 depthOcclusion)
    const s0 = await (await fetch(`${base}/api/state`)).json();
    assert.equal(s0.source, 'demo');
    assert.equal(s0.engineMode, 'twin');
    assert.equal(s0.nightMode, 'auto');
    assert.equal(s0.autoNudgeFallback, false);
    assert.equal(s0.depthOcclusion, true);

    const s1 = await (
      await fetch(`${base}/api/state`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          groundSnow: 4.5,
          wind: -9,
          frost: 0.44,
          preset: 'storm',
          nightMode: 'night',
          autoNudgeFallback: true,
          depthOcclusion: false,
        }),
      })
    ).json();
    assert.equal(s1.groundSnow, 1);
    assert.equal(s1.wind, -1);
    assert.equal(s1.frost, 0.44);
    assert.equal(s1.preset, 'storm');
    assert.equal(s1.nightMode, 'night');
    assert.equal(s1.autoNudgeFallback, true);
    assert.equal(s1.depthOcclusion, false);
    assert.ok(fs.existsSync(path.join(tmpDir, 'state.json')));

    const sInvalid = await (
      await fetch(`${base}/api/state`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ nightMode: 'invalid-mode', autoNudgeFallback: false, depthOcclusion: true }),
      })
    ).json();
    assert.equal(sInvalid.nightMode, 'night');
    assert.equal(sInvalid.autoNudgeFallback, false);
    assert.equal(sInvalid.depthOcclusion, true);

    // Network info returns valid QR SVGs
    const net = await (await fetch(`${base}/api/network`)).json();
    assert.equal(net.port, port);
    assert.ok(net.tvUrl.endsWith('/tv'));
    assert.ok(net.remoteUrl.endsWith('/remote'));
    assert.ok(net.tvQrSvg.includes('<svg'));
    assert.ok(net.remoteQrSvg.includes('<svg'));
    assert.equal(net.hasCustomDayTwin, false);
    assert.equal(net.hasCustomNightTwin, false);
    assert.equal(net.hasDepthMap, false);

    // Depth map endpoints default to 404 on GET and 200 on DELETE
    assert.equal((await fetch(`${base}/api/depth`)).status, 404);
    const dDel = await fetch(`${base}/api/depth`, { method: 'DELETE' });
    assert.equal(dDel.status, 200);
    assert.equal((await dDel.json()).hasDepthMap, false);

    // Mask upload / get / delete
    const mUp = await (
      await fetch(`${base}/api/mask`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ maskDataUrl: TINY_PNG_DATA_URL }),
      })
    ).json();
    assert.equal(mUp.ok, true);
    const mGet = await fetch(`${base}/api/mask`);
    assert.equal(mGet.status, 200);
    assert.equal(mGet.headers.get('content-type'), 'image/png');
    await fetch(`${base}/api/mask`, { method: 'DELETE' });
    assert.equal((await fetch(`${base}/api/mask`)).status, 404);

    // Demo night twin fallback
    const nightDemoRes = await fetch(`${base}/api/twin/snow?slot=night`);
    assert.equal(nightDemoRes.status, 200);
    assert.equal(nightDemoRes.headers.get('content-type'), 'image/jpeg');

    // AI Snow Twin manual upload / get / delete with independent day & night slots
    const tUpDay = await (
      await fetch(`${base}/api/twin/upload`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ slot: 'day', snowDataUrl: TINY_PNG_DATA_URL, baseDataUrl: TINY_PNG_DATA_URL }),
      })
    ).json();
    assert.equal(tUpDay.ok, true);
    assert.equal(tUpDay.hasCustomTwin, true);
    const tGetDay = await fetch(`${base}/api/twin/snow`);
    assert.equal(tGetDay.status, 200);
    assert.equal(tGetDay.headers.get('content-type'), 'image/png');

    const tUpNight = await (
      await fetch(`${base}/api/twin/upload`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ slot: 'auto', ambientLuma: 0.12, snowDataUrl: TINY_PNG_DATA_URL }),
      })
    ).json();
    assert.equal(tUpNight.ok, true);
    assert.equal(tUpNight.slot, 'night');
    const netBoth = await (await fetch(`${base}/api/network`)).json();
    assert.equal(netBoth.hasCustomDayTwin, true);
    assert.equal(netBoth.hasCustomNightTwin, true);

    // Deleting night slot keeps day slot intact
    const tDelNight = await (await fetch(`${base}/api/twin?slot=night`, { method: 'DELETE' })).json();
    assert.equal(tDelNight.hasCustomDayTwin, true);
    assert.equal(tDelNight.hasCustomNightTwin, false);
    const tDelAll = await (await fetch(`${base}/api/twin`, { method: 'DELETE' })).json();
    assert.equal(tDelAll.hasCustomTwin, false);
    assert.equal(tDelAll.hasCustomDayTwin, false);
    assert.equal(tDelAll.hasCustomNightTwin, false);

    // Camera status never exposes password even after connect attempt
    await fetch(`${base}/api/camera/connect`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ host: '192.168.1.250', username: 'admin', password: 'SuperSecretPassword!' }),
    });
    const rawCamStatus = await (await fetch(`${base}/api/camera/status`)).text();
    assert.equal(rawCamStatus.includes('SuperSecretPassword!'), false);

    // Gust broadcast API
    const gRes = await (await fetch(`${base}/api/gust`, { method: 'POST', body: '{}' })).json();
    assert.equal(gRes.ok, true);

    // Secrets API: loopback allowed, raw key never echoed, encrypted on disk
    const fakeKey = 'AIzaSyFakeServerApiKey12345678';
    const prevEnvGemini = process.env.GEMINI_API_KEY;
    const prevEnvOpenai = process.env.OPENAI_API_KEY;
    delete process.env.GEMINI_API_KEY;
    delete process.env.OPENAI_API_KEY;

    try {
      const genMissing = await fetch(`${base}/api/twin/generate`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ intensity: 'cozy' }),
      });
      assert.equal(genMissing.status, 400);

      const secPostRes = await fetch(`${base}/api/secrets`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ apiKey: fakeKey, verify: false }),
      });
      assert.equal(secPostRes.status, 200);
      const secPostText = await secPostRes.text();
      assert.equal(secPostText.includes(fakeKey), false);
      const secPost = JSON.parse(secPostText);
      assert.equal(secPost.gemini.configured, true);
      assert.equal(secPost.gemini.source, 'vault');
      assert.equal(secPost.gemini.hint, 'AIza••••5678');

      // /api/secrets rejects forwarded/non-loopback requests with 403
      const blockedGet = await fetch(`${base}/api/secrets`, {
        headers: { 'X-Forwarded-For': '192.168.1.99' },
      });
      assert.equal(blockedGet.status, 403);

      const blockedPost = await fetch(`${base}/api/secrets`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'X-Forwarded-For': '192.168.1.99' },
        body: JSON.stringify({ apiKey: fakeKey, verify: false }),
      });
      assert.equal(blockedPost.status, 403);

      // /api/network reports public summary without leaking raw key
      const netRaw = await (await fetch(`${base}/api/network`)).text();
      assert.equal(netRaw.includes(fakeKey), false);
      const netObj = JSON.parse(netRaw);
      assert.equal(netObj.geminiConfigured, true);
      assert.equal(netObj.aiSecrets.gemini.hint, 'AIza••••5678');
      assert.equal(netObj.isLoopback, true);

      // Delete removes key cleanly
      const delRes = await fetch(`${base}/api/secrets?provider=gemini`, { method: 'DELETE' });
      assert.equal(delRes.status, 200);
      const delObj = await delRes.json();
      assert.equal(delObj.anyConfigured, false);
    } finally {
      if (prevEnvGemini !== undefined) process.env.GEMINI_API_KEY = prevEnvGemini;
      if (prevEnvOpenai !== undefined) process.env.OPENAI_API_KEY = prevEnvOpenai;
    }
  } finally {
    await app.close();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});
