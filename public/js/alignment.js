// Brightness-invariant Sobel edge alignment & camera nudge detector (shared by WebGL2 engine and Node tests)

export function computeEdgeMap(rgba, w, h) {
  const gray = new Float32Array(w * h);
  for (let i = 0, p = 0; i < w * h; i++, p += 4) {
    gray[i] = rgba[p] * 0.299 + rgba[p + 1] * 0.587 + rgba[p + 2] * 0.114;
  }

  const edges = new Float32Array(w * h);
  for (let y = 1; y < h - 1; y++) {
    const row = y * w;
    for (let x = 1; x < w - 1; x++) {
      const i = row + x;
      const gx =
        -gray[i - w - 1] + gray[i - w + 1] -
        2 * gray[i - 1] + 2 * gray[i + 1] -
        gray[i + w - 1] + gray[i + w + 1];
      const gy =
        -gray[i - w - 1] - 2 * gray[i - w] - gray[i - w + 1] +
        gray[i + w - 1] + 2 * gray[i + w] + gray[i + w + 1];
      edges[i] = Math.hypot(gx, gy);
    }
  }
  return edges;
}

function nccAtShift(liveEdges, baseEdges, w, h, dx, dy, margin) {
  let sumA = 0;
  let sumB = 0;
  let count = 0;
  const x0 = margin;
  const x1 = w - margin;
  const y0 = margin;
  const y1 = h - margin;

  for (let y = y0; y < y1; y++) {
    const by = y + dy;
    for (let x = x0; x < x1; x++) {
      const bx = x + dx;
      sumA += liveEdges[y * w + x];
      sumB += baseEdges[by * w + bx];
      count++;
    }
  }
  if (count === 0) return 0;
  const meanA = sumA / count;
  const meanB = sumB / count;

  let num = 0;
  let denA = 0;
  let denB = 0;
  for (let y = y0; y < y1; y++) {
    const by = y + dy;
    for (let x = x0; x < x1; x++) {
      const da = liveEdges[y * w + x] - meanA;
      const db = baseEdges[by * w + (x + dx)] - meanB;
      num += da * db;
      denA += da * da;
      denB += db * db;
    }
  }
  const denom = Math.sqrt(denA * denB);
  return denom > 1e-5 ? num / denom : 0;
}

function parabolicPeak(left, center, right) {
  const denom = left - 2 * center + right;
  if (Math.abs(denom) < 1e-6) return 0;
  return Math.max(-0.5, Math.min(0.5, 0.5 * (left - right) / denom));
}

export function estimateShiftAndScore(liveEdges, baseEdges, w, h, maxShift = 3) {
  const margin = maxShift + 1;
  let bestDx = 0;
  let bestDy = 0;
  let bestScore = -1;

  const gridSize = maxShift * 2 + 1;
  const scores = new Float32Array(gridSize * gridSize);

  for (let dy = -maxShift; dy <= maxShift; dy++) {
    for (let dx = -maxShift; dx <= maxShift; dx++) {
      const s = nccAtShift(liveEdges, baseEdges, w, h, dx, dy, margin);
      scores[(dy + maxShift) * gridSize + (dx + maxShift)] = s;
      if (s > bestScore) {
        bestScore = s;
        bestDx = dx;
        bestDy = dy;
      }
    }
  }

  let subDx = 0;
  let subDy = 0;
  if (bestDx > -maxShift && bestDx < maxShift) {
    const l = scores[(bestDy + maxShift) * gridSize + (bestDx - 1 + maxShift)];
    const r = scores[(bestDy + maxShift) * gridSize + (bestDx + 1 + maxShift)];
    subDx = parabolicPeak(l, bestScore, r);
  }
  if (bestDy > -maxShift && bestDy < maxShift) {
    const t = scores[(bestDy - 1 + maxShift) * gridSize + (bestDx + maxShift)];
    const b = scores[(bestDy + 1 + maxShift) * gridSize + (bestDx + maxShift)];
    subDy = parabolicPeak(t, bestScore, b);
  }

  const dxPx = bestDx + subDx;
  const dyPx = bestDy + subDy;
  const dxUv = dxPx / Math.max(1, w);
  // Note: DOM canvas y goes top-down while WebGL uv.y goes bottom-up
  const dyUv = -dyPx / Math.max(1, h);

  let status = 'aligned';
  if (bestScore < 0.34) {
    status = 'nudged';
  } else if (Math.hypot(dxPx, dyPx) > 0.35) {
    status = 'shifted';
  }

  return {
    dxUv,
    dyUv,
    dxPx: Math.round(dxPx * 100) / 100,
    dyPx: Math.round(dyPx * 100) / 100,
    score: Math.round(bestScore * 1000) / 1000,
    status,
  };
}
