'use strict';

// Pure-JS ISO/IEC 18004 Byte-Mode QR Code SVG generator (Versions 1-4, EC Level L).
// Supports up to 78 UTF-8 bytes — ideal for LAN URLs like http://192.168.1.42:3456/remote.

const VERSION_SPECS = [
  null,
  { version: 1, size: 21, dataCodewords: 19, ecCodewords: 7, align: [] },
  { version: 2, size: 25, dataCodewords: 34, ecCodewords: 10, align: [6, 18] },
  { version: 3, size: 29, dataCodewords: 55, ecCodewords: 15, align: [6, 22] },
  { version: 4, size: 33, dataCodewords: 80, ecCodewords: 20, align: [6, 26] },
];

// GF(256) with primitive polynomial x^8 + x^4 + x^3 + x^2 + 1 (0x11d)
const EXP = new Uint8Array(512);
const LOG = new Uint8Array(256);
(() => {
  let x = 1;
  for (let i = 0; i < 255; i++) {
    EXP[i] = x;
    LOG[x] = i;
    x <<= 1;
    if (x & 0x100) x ^= 0x11d;
  }
  for (let i = 255; i < 512; i++) {
    EXP[i] = EXP[i - 255];
  }
})();

function gfMul(a, b) {
  if (a === 0 || b === 0) return 0;
  return EXP[LOG[a] + LOG[b]];
}

function polyMul(a, b) {
  const res = new Uint8Array(a.length + b.length - 1);
  for (let i = 0; i < a.length; i++) {
    for (let j = 0; j < b.length; j++) {
      res[i + j] ^= gfMul(a[i], b[j]);
    }
  }
  return res;
}

function rsGeneratorPoly(degree) {
  let poly = new Uint8Array([1]);
  for (let i = 0; i < degree; i++) {
    poly = polyMul(poly, new Uint8Array([1, EXP[i]]));
  }
  return poly;
}

function rsEncode(data, ecCount) {
  const gen = rsGeneratorPoly(ecCount);
  const msg = new Uint8Array(data.length + ecCount);
  msg.set(data, 0);

  for (let i = 0; i < data.length; i++) {
    const coef = msg[i];
    if (coef === 0) continue;
    for (let j = 0; j < gen.length; j++) {
      msg[i + j] ^= gfMul(gen[j], coef);
    }
  }
  return msg.slice(data.length);
}

// BCH(15, 5) format info with generator 0x537 and XOR mask 0x5412.
// EC Level L indicator is 0b01.
function computeFormatBits(ecBits, maskId) {
  const data = ((ecBits & 0x3) << 3) | (maskId & 0x7);
  let rem = data << 10;
  for (let i = 14; i >= 10; i--) {
    if (rem & (1 << i)) {
      rem ^= 0x537 << (i - 10);
    }
  }
  return ((data << 10) | rem) ^ 0x5412;
}

function selectVersion(byteLen) {
  for (let v = 1; v < VERSION_SPECS.length; v++) {
    // Byte mode header: 4 bits mode + 8 bits length = 12 bits -> 2 bytes overhead
    if (byteLen + 2 <= VERSION_SPECS[v].dataCodewords) {
      return VERSION_SPECS[v];
    }
  }
  throw new Error(`QR payload too long (${byteLen} bytes); max 78 bytes for Versions 1-4.`);
}

function encodeDataCodewords(bytes, spec) {
  const bits = [];
  const pushBits = (val, count) => {
    for (let i = count - 1; i >= 0; i--) {
      bits.push((val >>> i) & 1);
    }
  };

  // Mode indicator: Byte mode (0100)
  pushBits(0b0100, 4);
  // Character count (8 bits for versions 1-9)
  pushBits(bytes.length, 8);
  // Payload bytes
  for (const b of bytes) pushBits(b, 8);

  const maxBits = spec.dataCodewords * 8;
  const termLen = Math.min(4, maxBits - bits.length);
  pushBits(0, termLen);

  while (bits.length % 8 !== 0) bits.push(0);

  const codewords = new Uint8Array(spec.dataCodewords);
  const dataBytesLen = bits.length / 8;
  for (let i = 0; i < dataBytesLen; i++) {
    let byte = 0;
    for (let b = 0; b < 8; b++) {
      byte = (byte << 1) | bits[i * 8 + b];
    }
    codewords[i] = byte;
  }

  const pads = [0xec, 0x11];
  for (let i = dataBytesLen; i < spec.dataCodewords; i++) {
    codewords[i] = pads[(i - dataBytesLen) % 2];
  }

  return codewords;
}

function createEmptyMatrix(size) {
  const modules = Array.from({ length: size }, () => new Int8Array(size));
  const reserved = Array.from({ length: size }, () => new Uint8Array(size));
  return { modules, reserved, size };
}

function setReserved(mat, r, c, dark) {
  if (r < 0 || c < 0 || r >= mat.size || c >= mat.size) return;
  mat.modules[r][c] = dark ? 1 : 0;
  mat.reserved[r][c] = 1;
}

function placeFinder(mat, topR, leftC) {
  for (let dr = -1; dr <= 7; dr++) {
    for (let dc = -1; dc <= 7; dc++) {
      const r = topR + dr;
      const c = leftC + dc;
      if (r < 0 || c < 0 || r >= mat.size || c >= mat.size) continue;
      const inOuter = dr >= 0 && dr <= 6 && dc >= 0 && dc <= 6;
      const onRing = dr === 0 || dr === 6 || dc === 0 || dc === 6;
      const inCenter = dr >= 2 && dr <= 4 && dc >= 2 && dc <= 4;
      const dark = inOuter && (onRing || inCenter);
      setReserved(mat, r, c, dark);
    }
  }
}

function placeAlignment(mat, centerR, centerC) {
  for (let dr = -2; dr <= 2; dr++) {
    for (let dc = -2; dc <= 2; dc++) {
      const dark = Math.max(Math.abs(dr), Math.abs(dc)) !== 1;
      setReserved(mat, centerR + dr, centerC + dc, dark);
    }
  }
}

function placeFormatBits(mat, maskId) {
  const bits = computeFormatBits(0b01, maskId); // EC Level L = 01
  const n = mat.size;
  const getBit = (i) => (bits >>> i) & 1;

  // Around top-left finder
  for (let i = 0; i <= 5; i++) setReserved(mat, 8, i, getBit(14 - i));
  setReserved(mat, 8, 7, getBit(8));
  setReserved(mat, 8, 8, getBit(7));
  setReserved(mat, 7, 8, getBit(6));
  for (let i = 9; i <= 14; i++) setReserved(mat, 14 - i, 8, getBit(14 - i));

  // Bottom-left (bits 0..6 from bottom upward) and top-right (bits 7..14 from left to right) copies
  for (let i = 0; i < 7; i++) setReserved(mat, n - 1 - i, 8, getBit(i));
  for (let i = 7; i < 15; i++) setReserved(mat, 8, n - 15 + i, getBit(i));
}

function buildBaseMatrix(spec) {
  const mat = createEmptyMatrix(spec.size);
  const n = spec.size;

  placeFinder(mat, 0, 0);
  placeFinder(mat, 0, n - 7);
  placeFinder(mat, n - 7, 0);

  // Timing patterns
  for (let i = 8; i < n - 8; i++) {
    const dark = i % 2 === 0;
    setReserved(mat, 6, i, dark);
    setReserved(mat, i, 6, dark);
  }

  // Alignment patterns (skip corners overlapping finder patterns)
  for (const r of spec.align) {
    for (const c of spec.align) {
      if ((r < 9 && c < 9) || (r < 9 && c >= n - 9) || (r >= n - 9 && c < 9)) continue;
      placeAlignment(mat, r, c);
    }
  }

  // Dark module
  setReserved(mat, 4 * spec.version + 9, 8, true);

  // Reserve format info slots before data placement
  placeFormatBits(mat, 0);
  return mat;
}

function placeDataBits(mat, codewords) {
  const n = mat.size;
  let bitIdx = 0;
  const totalBits = codewords.length * 8;
  let upward = true;

  for (let col = n - 1; col > 0; col -= 2) {
    if (col === 6) col--; // Skip vertical timing column
    for (let step = 0; step < n; step++) {
      const r = upward ? n - 1 - step : step;
      for (let dc = 0; dc < 2; dc++) {
        const c = col - dc;
        if (mat.reserved[r][c]) continue;
        let bit = 0;
        if (bitIdx < totalBits) {
          bit = (codewords[bitIdx >>> 3] >>> (7 - (bitIdx & 7))) & 1;
          bitIdx++;
        }
        mat.modules[r][c] = bit;
      }
    }
    upward = !upward;
  }
}

function maskPredicate(maskId, r, c) {
  switch (maskId) {
    case 0: return (r + c) % 2 === 0;
    case 1: return r % 2 === 0;
    case 2: return c % 3 === 0;
    case 3: return (r + c) % 3 === 0;
    case 4: return (Math.floor(r / 2) + Math.floor(c / 3)) % 2 === 0;
    case 5: return ((r * c) % 2) + ((r * c) % 3) === 0;
    case 6: return (((r * c) % 2) + ((r * c) % 3)) % 2 === 0;
    case 7: return (((r + c) % 2) + ((r * c) % 3)) % 2 === 0;
    default: return false;
  }
}

function applyMask(base, maskId) {
  const n = base.size;
  const modules = base.modules.map((row) => Int8Array.from(row));
  for (let r = 0; r < n; r++) {
    for (let c = 0; c < n; c++) {
      if (!base.reserved[r][c] && maskPredicate(maskId, r, c)) {
        modules[r][c] ^= 1;
      }
    }
  }
  const mat = { modules, reserved: base.reserved, size: n };
  placeFormatBits(mat, maskId);
  return mat;
}

function penaltyScore(mat) {
  const { modules, size: n } = mat;
  let score = 0;

  // Rule 1: runs of 5+ same color in rows and columns
  for (let r = 0; r < n; r++) {
    let run = 1;
    for (let c = 1; c < n; c++) {
      if (modules[r][c] === modules[r][c - 1]) {
        run++;
      } else {
        if (run >= 5) score += 3 + (run - 5);
        run = 1;
      }
    }
    if (run >= 5) score += 3 + (run - 5);
  }
  for (let c = 0; c < n; c++) {
    let run = 1;
    for (let r = 1; r < n; r++) {
      if (modules[r][c] === modules[r - 1][c]) {
        run++;
      } else {
        if (run >= 5) score += 3 + (run - 5);
        run = 1;
      }
    }
    if (run >= 5) score += 3 + (run - 5);
  }

  // Rule 2: 2x2 blocks
  for (let r = 0; r < n - 1; r++) {
    for (let c = 0; c < n - 1; c++) {
      const v = modules[r][c];
      if (v === modules[r][c + 1] && v === modules[r + 1][c] && v === modules[r + 1][c + 1]) {
        score += 3;
      }
    }
  }

  // Rule 3: finder-like patterns
  const p1 = [1, 0, 1, 1, 1, 0, 1, 0, 0, 0, 0];
  const p2 = [0, 0, 0, 0, 1, 0, 1, 1, 1, 0, 1];
  for (let r = 0; r < n; r++) {
    for (let c = 0; c <= n - 11; c++) {
      let m1 = true, m2 = true, m3 = true, m4 = true;
      for (let k = 0; k < 11; k++) {
        if (modules[r][c + k] !== p1[k]) m1 = false;
        if (modules[r][c + k] !== p2[k]) m2 = false;
        if (modules[c + k][r] !== p1[k]) m3 = false;
        if (modules[c + k][r] !== p2[k]) m4 = false;
      }
      if (m1) score += 40;
      if (m2) score += 40;
      if (m3) score += 40;
      if (m4) score += 40;
    }
  }

  // Rule 4: balance of dark modules
  let dark = 0;
  for (let r = 0; r < n; r++) {
    for (let c = 0; c < n; c++) dark += modules[r][c];
  }
  const pct = (dark * 100) / (n * n);
  const k = Math.floor(Math.abs(pct - 50) / 5);
  score += k * 10;

  return score;
}

function generateQrMatrix(text) {
  const bytes = Buffer.from(String(text), 'utf8');
  const spec = selectVersion(bytes.length);
  const data = encodeDataCodewords(bytes, spec);
  const ec = rsEncode(data, spec.ecCodewords);
  const full = new Uint8Array(data.length + ec.length);
  full.set(data, 0);
  full.set(ec, data.length);

  const base = buildBaseMatrix(spec);
  placeDataBits(base, full);

  let bestMat = null;
  let bestMask = 0;
  let bestScore = Infinity;

  for (let mask = 0; mask < 8; mask++) {
    const candidate = applyMask(base, mask);
    const s = penaltyScore(candidate);
    if (s < bestScore) {
      bestScore = s;
      bestMat = candidate;
      bestMask = mask;
    }
  }

  return {
    version: spec.version,
    size: spec.size,
    maskId: bestMask,
    modules: bestMat.modules,
  };
}

function generateQrSvg(text, { margin = 4, darkColor = '#0D1117', lightColor = '#F4F7FB', sizePx = 180 } = {}) {
  const qr = generateQrMatrix(text);
  const total = qr.size + margin * 2;
  const parts = [];
  for (let r = 0; r < qr.size; r++) {
    for (let c = 0; c < qr.size; c++) {
      if (qr.modules[r][c]) {
        parts.push(`M${c + margin},${r + margin}h1v1h-1z`);
      }
    }
  }

  return [
    `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${total} ${total}" width="${sizePx}" height="${sizePx}" shape-rendering="crispEdges" role="img" aria-label="QR code">`,
    `<rect width="${total}" height="${total}" fill="${lightColor}" rx="2"/>`,
    `<path d="${parts.join('')}" fill="${darkColor}"/>`,
    `</svg>`,
  ].join('');
}

module.exports = {
  generateQrSvg,
  generateQrMatrix,
  computeFormatBits,
  rsEncode,
};
