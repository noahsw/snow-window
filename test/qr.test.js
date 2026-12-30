'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const { generateQrSvg, generateQrMatrix, computeFormatBits, rsEncode } = require('../lib/qr');

test('computeFormatBits matches ISO/IEC 18004 standard value for Level L Mask 0', () => {
  // EC Level L = 0b01, Mask 0 = 0b000 -> 111011111000100 = 0x77C4
  assert.equal(computeFormatBits(0b01, 0), 0x77c4);
  // EC Level L = 0b01, Mask 1 = 0b001 -> 111001011110011 = 0x72F3
  assert.equal(computeFormatBits(0b01, 1), 0x72f3);
  // EC Level L = 0b01, Mask 2 = 0b010 -> 111110110101010 = 0x7DAA
  assert.equal(computeFormatBits(0b01, 2), 0x7daa);
});

test('rsEncode generates expected error correction byte length', () => {
  const data = new Uint8Array([0x10, 0x20, 0x0c, 0x56, 0x61]);
  const ec = rsEncode(data, 7);
  assert.equal(ec.length, 7);
  assert.ok(ec.some((b) => b !== 0));
});

test('generateQrMatrix places finder patterns at all 3 corners and dark module', () => {
  const url = 'http://192.168.1.42:3456/remote';
  const qr = generateQrMatrix(url);
  assert.equal(qr.version, 2); // 31 bytes fits in Version 2 (max 32 bytes data)
  assert.equal(qr.size, 25);

  const checkFinder = (r0, c0) => {
    for (let r = 0; r < 7; r++) {
      for (let c = 0; c < 7; c++) {
        const expected =
          r === 0 || r === 6 || c === 0 || c === 6 || (r >= 2 && r <= 4 && c >= 2 && c <= 4) ? 1 : 0;
        assert.equal(qr.modules[r0 + r][c0 + c], expected, `finder mismatch at (${r0 + r},${c0 + c})`);
      }
    }
  };
  checkFinder(0, 0);
  checkFinder(0, qr.size - 7);
  checkFinder(qr.size - 7, 0);

  // Dark module at (4 * version + 9, 8)
  assert.equal(qr.modules[4 * qr.version + 9][8], 1);
});

test('generateQrSvg emits crisp valid SVG markup for LAN URLs', () => {
  const svg = generateQrSvg('http://192.168.1.42:3456/remote');
  assert.ok(svg.startsWith('<svg '));
  assert.ok(svg.endsWith('</svg>'));
  assert.ok(svg.includes('<rect '));
  assert.ok(svg.includes('<path d="M'));
  assert.ok(svg.includes('viewBox="0 0 33 33"')); // 25 modules + 4*2 margin
});

test('generateQrSvg throws on payload exceeding Version 4 byte capacity', () => {
  assert.throws(() => generateQrSvg('x'.repeat(120)), /too long/i);
});
