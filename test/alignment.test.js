'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const { pathToFileURL } = require('node:url');

function makePatternRgba(w, h, shiftX = 0, shiftY = 0, alt = false) {
  const rgba = new Uint8Array(w * h * 4);
  for (let y = 0; y < h; y++) {
    for (let x = 0; x < w; x++) {
      const sx = x - shiftX;
      const sy = y - shiftY;
      let val = 20;
      if (!alt) {
        // Asymmetric high-contrast window-frame/railing/post pattern
        if (sx >= 10 && sx <= 16 && sy >= 6 && sy <= 30) val = 235;
        if (sx >= 24 && sx <= 50 && sy >= 14 && sy <= 18) val = 220;
        if (sx >= 38 && sx <= 44 && sy >= 8 && sy <= 29) val = 240;
        if (sx >= 16 && sx <= 30 && sy >= 24 && sy <= 28) val = 190;
      } else {
        // Uncorrelated diagonal stripes
        val = ((x + y * 2) % 9 < 4) ? 235 : 15;
        if (x > 28 && y < 18) val = ((x - y) % 7 < 3) ? 225 : 20;
      }
      const p = (y * w + x) * 4;
      rgba[p] = val;
      rgba[p + 1] = val;
      rgba[p + 2] = val;
      rgba[p + 3] = 255;
    }
  }
  return rgba;
}

test('Sobel NCC alignment detects aligned, shifted, and nudged frames', async () => {
  const modUrl = pathToFileURL(path.join(__dirname, '..', 'public', 'js', 'alignment.js')).href;
  const { computeEdgeMap, estimateShiftAndScore } = await import(modUrl);

  const w = 64;
  const h = 36;
  const base = makePatternRgba(w, h, 0, 0, false);
  const baseEdges = computeEdgeMap(base, w, h);

  // 1. Identical frame -> aligned
  const identicalEdges = computeEdgeMap(base, w, h);
  const aligned = estimateShiftAndScore(identicalEdges, baseEdges, w, h, 3);
  assert.equal(aligned.status, 'aligned');
  assert.ok(aligned.score > 0.95, `Expected score > 0.95, got ${aligned.score}`);
  assert.ok(Math.abs(aligned.dxPx) < 0.2, `Expected |dxPx| < 0.2, got ${aligned.dxPx}`);
  assert.ok(Math.abs(aligned.dyPx) < 0.2, `Expected |dyPx| < 0.2, got ${aligned.dyPx}`);

  // 2. Live shifted by (-1, +1) -> base matches at dx=-1, dy=+1 (since live[y,x] compares against base[y+dy, x+dx])
  // Wait: makePatternRgba(w, h, 1, -1) puts pixel (x-1, y+1) at (x, y), so live[x, y] = base[x-1, y+1].
  const shiftedLive = makePatternRgba(w, h, 1, -1, false);
  const shiftedEdges = computeEdgeMap(shiftedLive, w, h);
  const shifted = estimateShiftAndScore(shiftedEdges, baseEdges, w, h, 3);
  assert.equal(shifted.status, 'shifted');
  assert.ok(shifted.score > 0.7, `Expected score > 0.7, got ${shifted.score}`);
  assert.ok(Math.abs(shifted.dxPx - (-1)) < 0.35, `Expected dxPx near -1, got ${shifted.dxPx}`);
  assert.ok(Math.abs(shifted.dyPx - 1) < 0.35, `Expected dyPx near +1, got ${shifted.dyPx}`);

  // 3. Uncorrelated pattern -> nudged
  const other = makePatternRgba(w, h, 0, 0, true);
  const otherEdges = computeEdgeMap(other, w, h);
  const nudged = estimateShiftAndScore(otherEdges, baseEdges, w, h, 3);
  assert.equal(nudged.status, 'nudged');
  assert.ok(nudged.score < 0.34, `Expected score < 0.34, got ${nudged.score}`);
});
