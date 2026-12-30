// WebGL2 Real-Time Snow Window Engine (v1.1)
// Dual Ground Snow Engines + Day/Night Twins + OLED Scene-Lit Snowflakes
// + 9-Tap Branch-Jitter-Free Motion Cutout + Multi-Scale Zero-API Shader
// + Automatic Camera Alignment & Nudge Detection + MSE H.264 Video Support

import { computeEdgeMap, estimateShiftAndScore } from './alignment.js';

const VERT_SRC = `#version 300 es
precision highp float;
out vec2 v_uv;
void main() {
  vec2 pos = vec2((gl_VertexID == 1) ? 3.0 : -1.0, (gl_VertexID == 2) ? 3.0 : -1.0);
  v_uv = pos * 0.5 + 0.5;
  gl_Position = vec4(pos, 0.0, 1.0);
}
`;

// Program 1: Temporal background model update (ping-pong FBO)
const BG_FRAG_SRC = `#version 300 es
precision highp float;
in vec2 v_uv;
out vec4 outColor;
uniform sampler2D u_prevBg;
uniform sampler2D u_video;
uniform float u_alpha;
void main() {
  vec3 prev = texture(u_prevBg, v_uv).rgb;
  vec3 curr = texture(u_video, v_uv).rgb;
  float diff = length(curr - prev);
  float moving = smoothstep(0.06, 0.18, diff);
  float a = (u_alpha >= 0.99) ? 1.0 : mix(u_alpha, u_alpha * 0.03, moving);
  outColor = vec4(mix(prev, curr, a), 1.0);
}
`;

// Program 2: Ground snow composite (Day/Night Twin or Multi-Scale Shader) + depth-guided live sky + solid car cutout + haze + frost
const COMPOSITE_FRAG_SRC = `#version 300 es
precision highp float;
in vec2 v_uv;
out vec4 outColor;

uniform sampler2D u_video;
uniform sampler2D u_bg;
uniform sampler2D u_snowTwin;
uniform sampler2D u_snowTwinNight;
uniform sampler2D u_baseSnap;
uniform sampler2D u_baseSnapNight;
uniform sampler2D u_paintMask;
uniform sampler2D u_depthMap;

uniform int u_engineMode;     // 0 = twin, 1 = shader
uniform int u_hasTwin;
uniform int u_hasNightTwin;
uniform int u_hasBaseNight;
uniform int u_hasMask;
uniform int u_hasDepth;
uniform int u_depthOcclusion;
uniform vec2 u_resolution;
uniform vec2 u_uvScale;
uniform vec2 u_uvOffset;
uniform vec2 u_texelSize;
uniform vec2 u_twinOffset;

uniform float u_time;
uniform float u_groundSnow;
uniform float u_nightBlend;
uniform float u_haze;
uniform float u_frost;
uniform float u_horizon;
uniform float u_motionCutout;
uniform float u_lightingAdapt;
uniform int u_splitCompare;
uniform float u_splitPos;

float hash21(vec2 p) {
  p = fract(p * vec2(123.34, 456.21));
  p += dot(p, p + 45.32);
  return fract(p.x * p.y);
}

float valueNoise(vec2 p) {
  vec2 i = floor(p);
  vec2 f = fract(p);
  vec2 u = f * f * (3.0 - 2.0 * f);
  return mix(
    mix(hash21(i + vec2(0.0, 0.0)), hash21(i + vec2(1.0, 0.0)), u.x),
    mix(hash21(i + vec2(0.0, 1.0)), hash21(i + vec2(1.0, 1.0)), u.x),
    u.y
  );
}

float fbm(vec2 p) {
  float sum = 0.0;
  float amp = 0.5;
  mat2 rot = mat2(0.8, 0.6, -0.6, 0.8);
  for (int i = 0; i < 4; i++) {
    sum += amp * valueNoise(p);
    p = rot * p * 2.04 + vec2(11.3, 7.1);
    amp *= 0.5;
  }
  return sum;
}

float ridgedFbm(vec2 p) {
  float sum = 0.0;
  float amp = 0.55;
  mat2 rot = mat2(0.8, 0.6, -0.6, 0.8);
  for (int i = 0; i < 4; i++) {
    float n = 1.0 - abs(valueNoise(p) * 2.0 - 1.0);
    sum += amp * n * n;
    p = rot * p * 2.15 + vec2(3.7, 9.2);
    amp *= 0.48;
  }
  return sum;
}

float luma(vec3 c) {
  return dot(c, vec3(0.299, 0.587, 0.114));
}

vec3 sampleBlur5(sampler2D tex, vec2 uv, vec2 spread) {
  vec3 c = texture(tex, uv).rgb * 0.36;
  c += texture(tex, clamp(uv + vec2(spread.x, 0.0), 0.0, 1.0)).rgb * 0.16;
  c += texture(tex, clamp(uv - vec2(spread.x, 0.0), 0.0, 1.0)).rgb * 0.16;
  c += texture(tex, clamp(uv + vec2(0.0, spread.y), 0.0, 1.0)).rgb * 0.16;
  c += texture(tex, clamp(uv - vec2(0.0, spread.y), 0.0, 1.0)).rgb * 0.16;
  return c;
}

// 9-tap coherent trimmed-mean + headlight/taillight spike cutout: keeps passing cars solid while rejecting 1-px swaying branches
float sampleMotionMask(vec2 uv, vec3 liveColor) {
  if (u_motionCutout <= 0.01) return 0.0;
  vec2 s = u_texelSize * 2.2;
  float sumD = 0.0;
  float maxD = 0.0;
  float hits = 0.0;
  for (int oy = -1; oy <= 1; oy++) {
    for (int ox = -1; ox <= 1; ox++) {
      vec2 suv = clamp(uv + vec2(float(ox) * s.x, float(oy) * s.y), 0.0, 1.0);
      float d = length(texture(u_video, suv).rgb - texture(u_bg, suv).rgb);
      sumD += d;
      maxD = max(maxD, d);
      hits += step(0.055, d);
    }
  }
  float trimmed = (sumD - maxD) / 8.0;
  float coherence = smoothstep(2.0, 5.5, hits);
  float lo = mix(0.14, 0.042, u_motionCutout);
  float hi = mix(0.28, 0.115, u_motionCutout);
  float enable = smoothstep(0.0, 0.15, u_motionCutout);
  float motion = smoothstep(lo, hi, trimmed) * coherence * enable;
  vec3 bgCenter = texture(u_bg, uv).rgb;
  float centerDiff = length(liveColor - bgCenter);
  float lumaJump = max(0.0, luma(liveColor) - luma(bgCenter));
  float lightSpike = smoothstep(0.18, 0.34, max(centerDiff, lumaJump * 1.4)) * enable;
  return max(motion, lightSpike);
}

void main() {
  vec2 mUv = v_uv * u_uvScale + u_uvOffset;
  vec2 safeUv = clamp(mUv, 0.001, 0.999);
  vec2 twinUv = clamp(safeUv + u_twinOffset, 0.001, 0.999);

  vec3 liveColor = texture(u_video, safeUv).rgb;

  // Before/After split compare shows unaltered source on the left
  if (u_splitCompare == 1 && v_uv.x < u_splitPos) {
    float distLine = abs(v_uv.x - u_splitPos) * u_resolution.x;
    vec3 outLeft = liveColor;
    if (distLine < 1.5) outLeft = mix(outLeft, vec3(0.95, 0.97, 1.0), 0.85);
    outColor = vec4(outLeft, 1.0);
    return;
  }

  vec4 pMask = u_hasMask == 1 ? texture(u_paintMask, safeUv) : vec4(0.0);
  float forceSnow = pMask.r;
  float forceClear = pMask.g;

  float motionMask = sampleMotionMask(safeUv, liveColor);
  // 5-tap dilated depth sky mask so open sky keeps the real live night/day sky while tree tips & gables keep snow
  float skyMask = 0.0;
  if (u_hasDepth == 1 && u_depthOcclusion == 1) {
    vec2 ds = u_texelSize * 3.0;
    float d0 = luma(texture(u_depthMap, twinUv).rgb);
    float d1 = luma(texture(u_depthMap, clamp(twinUv + vec2(ds.x, 0.0), 0.001, 0.999)).rgb);
    float d2 = luma(texture(u_depthMap, clamp(twinUv - vec2(ds.x, 0.0), 0.001, 0.999)).rgb);
    float d3 = luma(texture(u_depthMap, clamp(twinUv + vec2(0.0, ds.y), 0.001, 0.999)).rgb);
    float d4 = luma(texture(u_depthMap, clamp(twinUv - vec2(0.0, ds.y), 0.001, 0.999)).rgb);
    float maxDepth = max(d0, max(max(d1, d2), max(d3, d4)));
    skyMask = (1.0 - smoothstep(0.02, 0.095, maxDepth)) * smoothstep(0.22, 0.42, safeUv.y);
  }

  vec2 wideSpread = vec2(0.045, 0.045);
  vec3 liveAvg = sampleBlur5(u_video, safeUv, wideSpread);

  vec3 scene = liveColor;
  float driftNoise = fbm(safeUv * vec2(7.5, 6.0) + vec2(2.1, 4.3));

  if (u_engineMode == 0 && u_hasTwin == 1) {
    // --- AI SNOW TWIN MODE (Day + Night auto-crossfade) ---
    vec3 baseDayAvg = sampleBlur5(u_baseSnap, twinUv, wideSpread);
    vec3 baseNightAvg = u_hasBaseNight == 1 ? sampleBlur5(u_baseSnapNight, twinUv, wideSpread) : baseDayAvg;
    vec3 baseAvg = mix(baseDayAvg, baseNightAvg, u_nightBlend);

    vec3 baseDayPx = texture(u_baseSnap, twinUv).rgb;
    vec3 baseNightPx = u_hasBaseNight == 1 ? texture(u_baseSnapNight, twinUv).rgb : baseDayPx;
    vec3 basePx = mix(baseDayPx, baseNightPx, u_nightBlend);

    vec3 dayTwin = texture(u_snowTwin, twinUv).rgb;
    vec3 nightFallback = dayTwin * mix(vec3(0.86, 0.92, 1.04), vec3(0.42, 0.50, 0.66), smoothstep(0.32, 0.62, luma(liveAvg)));
    vec3 nightTwin = u_hasNightTwin == 1
      ? texture(u_snowTwinNight, twinUv).rgb
      : nightFallback;
    vec3 twinRaw = mix(dayTwin, nightTwin, u_nightBlend);

    float twinLum = luma(twinRaw);
    float liveLum = max(0.04, luma(liveAvg));
    float baseLum = max(0.06, luma(baseAvg));
    float ratio = clamp(liveLum / baseLum, mix(0.58, 0.78, u_nightBlend), 1.06);
    float adaptStrength = u_lightingAdapt * mix(0.65, u_hasNightTwin == 1 ? 0.22 : 0.45, u_nightBlend);
    float lumGain = mix(1.0, ratio, adaptStrength);
    if (lumGain > 1.0) {
      float hlProtect = 1.0 - smoothstep(0.42, 0.82, twinLum) * 0.88;
      lumGain = 1.0 + (lumGain - 1.0) * hlProtect;
    }
    vec3 rawTint = (liveAvg + 0.18) / (baseAvg + 0.18);
    float tintLum = max(0.01, luma(rawTint));
    vec3 chromaTint = clamp(rawTint / tintLum, 0.92, 1.08);
    vec3 adaptedTwin = clamp(twinRaw * lumGain * mix(vec3(1.0), chromaTint, adaptStrength * 0.28), 0.0, 1.0);

    // Organic accumulation order using active twin brightness delta so bare ground transitions cleanly
    float twinLumDiff = clamp((twinLum - luma(basePx)) * mix(1.4, 2.2, u_nightBlend), -0.1, 0.8);
    float threshold = clamp(0.60 - twinLumDiff * 0.55 - (driftNoise - 0.5) * 0.32 - (1.0 - safeUv.y) * 0.07, 0.02, 0.98);

    float accum = 0.0;
    if (u_groundSnow > 0.002) {
      float edgeSoft = 0.19;
      float mapped = u_groundSnow * 1.24 - 0.08;
      accum = smoothstep(threshold - edgeSoft, threshold + edgeSoft, mapped);
      accum = mix(accum, smoothstep(0.0, 0.15, u_groundSnow), smoothstep(0.68, 0.85, u_groundSnow));
    }

    accum = clamp(accum + forceSnow * smoothstep(0.02, 0.4, u_groundSnow + 0.35), 0.0, 1.0);
    accum *= (1.0 - forceClear * 0.95);
    accum *= (1.0 - motionMask);
    float skyNightKeep = skyMask * smoothstep(0.35, 0.75, u_nightBlend) * smoothstep(0.30, 0.12, luma(liveAvg)) * smoothstep(0.04, 0.18, luma(adaptedTwin) - luma(liveColor));
    accum *= (1.0 - skyNightKeep * 0.94);

    float liveOverride = clamp(max(motionMask, skyNightKeep * 0.94), 0.0, 1.0);
    float brightDay = smoothstep(0.28, 0.58, luma(liveAvg));
    vec3 gradedBase = mix(liveColor, liveColor * vec3(0.32, 0.38, 0.54), u_nightBlend * 0.65 * brightDay * (1.0 - liveOverride));
    scene = mix(gradedBase, adaptedTwin, accum);

    float bareLum = luma(scene);
    vec3 winterTint = mix(scene, vec3(bareLum) * vec3(0.92, 0.97, 1.05), 0.14 * u_groundSnow * (1.0 - accum) * (1.0 - liveOverride));
    scene = winterTint;
  } else {
    // --- MULTI-SCALE ZERO-API GPU SNOW SHADER MODE ---
    float liveLum = luma(liveColor);
    float maxC = max(liveColor.r, max(liveColor.g, liveColor.b));
    float minC = min(liveColor.r, min(liveColor.g, liveColor.b));
    float sat = maxC > 0.001 ? (maxC - minC) / maxC : 0.0;

    float horizonY = 1.0 - u_horizon;
    float belowHorizon = 1.0 - smoothstep(horizonY - 0.16, horizonY + 0.09, safeUv.y);
    float isBrightSky = smoothstep(0.56, 0.78, liveLum) * (1.0 - smoothstep(0.18, 0.42, sat)) * smoothstep(horizonY - 0.18, horizonY + 0.04, safeUv.y);
    float skyExclude = clamp(1.0 - isBrightSky * 0.95, 0.0, 1.0);

    // Multi-scale vertical vs horizontal gradient coherence (2px + 6px)
    vec2 dx1 = vec2(u_texelSize.x * 2.0, 0.0);
    vec2 dy1 = vec2(0.0, u_texelSize.y * 2.0);
    vec2 dx2 = vec2(u_texelSize.x * 6.0, 0.0);
    vec2 dy2 = vec2(0.0, u_texelSize.y * 6.0);

    float gY1 = abs(luma(texture(u_video, clamp(safeUv + dy1, 0.0, 1.0)).rgb) - luma(texture(u_video, clamp(safeUv - dy1, 0.0, 1.0)).rgb));
    float gX1 = abs(luma(texture(u_video, clamp(safeUv + dx1, 0.0, 1.0)).rgb) - luma(texture(u_video, clamp(safeUv - dx1, 0.0, 1.0)).rgb));
    float gY2 = abs(luma(texture(u_video, clamp(safeUv + dy2, 0.0, 1.0)).rgb) - luma(texture(u_video, clamp(safeUv - dy2, 0.0, 1.0)).rgb));
    float gX2 = abs(luma(texture(u_video, clamp(safeUv + dx2, 0.0, 1.0)).rgb) - luma(texture(u_video, clamp(safeUv - dx2, 0.0, 1.0)).rgb));

    float gY = gY1 * 0.6 + gY2 * 0.4;
    float gX = gX1 * 0.6 + gX2 * 0.4;
    float ledgeCatch = smoothstep(0.032, 0.15, gY - gX * 0.78) * smoothstep(0.20, 0.72, liveLum + 0.15);

    float lU2 = luma(texture(u_video, clamp(safeUv + dy1 * 2.4, 0.0, 1.0)).rgb);
    float upperLedge = smoothstep(0.075, 0.22, lU2 - liveLum) * (1.0 - smoothstep(0.05, 0.20, gX));

    float isGreenLawn = smoothstep(-0.02, 0.09, liveColor.g - liveColor.r * 0.92) * smoothstep(-0.03, 0.09, liveColor.g - liveColor.b * 0.95);
    float isGroundRegion = smoothstep(horizonY + 0.04, 0.14, safeUv.y);
    float isVerticalSiding = smoothstep(0.07, 0.22, gX) * (1.0 - isGreenLawn) * smoothstep(0.60, 0.16, liveLum);

    float surfaceAffinity =
      isGroundRegion * (0.58 + isGreenLawn * 0.65) +
      ledgeCatch * 0.96 +
      upperLedge * 0.48 +
      (1.0 - isGroundRegion) * smoothstep(0.26, 0.70, liveLum) * 0.26;
    surfaceAffinity -= isVerticalSiding * 0.48;
    surfaceAffinity *= belowHorizon * skyExclude;

    float fineNoise = fbm(safeUv * vec2(22.0, 18.0));
    float coverage = smoothstep(
      0.58 - u_groundSnow * 0.66 - (driftNoise - 0.5) * 0.32 - (fineNoise - 0.5) * 0.14,
      0.86 - u_groundSnow * 0.58 - (driftNoise - 0.5) * 0.22,
      surfaceAffinity * (0.55 + u_groundSnow * 0.65)
    );

    float dusting = smoothstep(0.18, 0.95, u_groundSnow) * isGreenLawn * belowHorizon * (0.45 + driftNoise * 0.55);
    float snowMask = clamp(max(coverage, dusting * 0.92), 0.0, 1.0);
    snowMask = clamp(snowMask + forceSnow * smoothstep(0.0, 0.3, u_groundSnow + 0.4), 0.0, 1.0);
    snowMask *= (1.0 - forceClear * 0.96);
    snowMask *= (1.0 - motionMask);
    snowMask *= (1.0 - skyMask * 0.96);

    vec3 dayShadow = vec3(0.57, 0.67, 0.82);
    vec3 dayLit = vec3(0.95, 0.97, 1.0);
    vec3 nightShadow = vec3(0.11, 0.15, 0.24);
    vec3 nightLit = vec3(0.42, 0.50, 0.64);
    vec3 snowShadow = mix(dayShadow, nightShadow, u_nightBlend);
    vec3 snowLit = mix(dayLit, nightLit, u_nightBlend);

    float lightLevel = smoothstep(0.08, 0.72, liveLum * 1.15 + fineNoise * 0.18);
    float sparkle = pow(hash21(floor(safeUv * u_resolution * 0.5) + floor(u_time * 1.5)), 24.0) * smoothstep(0.35, 0.7, liveLum) * 0.16 * (1.0 - u_nightBlend * 0.5);
    vec3 snowColor = mix(snowShadow, snowLit, lightLevel) + vec3(sparkle);

    float detail = clamp((liveLum - luma(sampleBlur5(u_video, safeUv, u_texelSize * 3.0))) * 0.42, -0.09, 0.09);
    snowColor = clamp(snowColor + vec3(detail * (0.65 - u_groundSnow * 0.35)), 0.0, 1.0);

    float gLum = luma(liveColor);
    vec3 gradedLive = mix(liveColor, vec3(gLum) * mix(vec3(0.91, 0.96, 1.05), vec3(0.36, 0.44, 0.64), u_nightBlend), 0.28 * u_groundSnow + 0.08 + u_nightBlend * 0.35);
    scene = mix(gradedLive, snowColor, snowMask * 0.94);
    scene = mix(scene, liveColor, motionMask);
  }

  // --- Shared Winter Horizon Mist / Haze ---
  if (u_haze > 0.005) {
    float horizonY = 1.0 - u_horizon;
    float band = exp(-pow((safeUv.y - horizonY) * 3.2, 2.0));
    float localNight = max(u_nightBlend, smoothstep(0.38, 0.14, luma(liveAvg)));
    float hazeScale = (u_engineMode == 0 && u_hasTwin == 1) ? 0.24 : 0.56;
    float hazeAmt = clamp((band * 0.78 + smoothstep(0.10, 0.95, safeUv.y) * 0.05) * u_haze * hazeScale * (1.0 - skyMask * 0.55) * (1.0 - motionMask * 0.80), 0.0, 0.34);
    vec3 dayMist = vec3(0.74, 0.80, 0.88) * mix(0.72, 1.0, smoothstep(0.20, 0.65, luma(liveAvg)));
    vec3 nightMist = vec3(0.08, 0.11, 0.18);
    vec3 mistColor = mix(dayMist, nightMist, localNight * 0.95);
    scene = mix(scene, mistColor, hazeAmt);
  }

  // --- Procedural Crystalline Window Frost ---
  if (u_frost > 0.005) {
    vec2 centered = v_uv - 0.5;
    vec2 aspect = vec2(u_resolution.x / max(1.0, u_resolution.y), 1.0);
    float edgeX = min(v_uv.x, 1.0 - v_uv.x);
    float edgeY = min(v_uv.y, 1.0 - v_uv.y);
    float cornerBoost = smoothstep(0.32, 0.82, length(centered * vec2(1.12, 1.25)));
    float edgeDist = min(edgeX * 1.15, edgeY) - cornerBoost * 0.14;

    float icePattern = ridgedFbm(v_uv * aspect * 7.5 + vec2(4.2, 1.7));
    float iceMicro = valueNoise(v_uv * aspect * 42.0);
    float reach = u_frost * 0.34;
    float frostMask = smoothstep(reach, reach * 0.12 - 0.08, edgeDist - (icePattern - 0.5) * 0.18 - (iceMicro - 0.5) * 0.04);
    frostMask = clamp(frostMask * (0.45 + u_frost * 0.55), 0.0, 0.88);

    vec3 blurredBehind = sampleBlur5(u_video, safeUv, u_texelSize * 8.0);
    float behindLum = luma(mix(scene, blurredBehind, 0.55));
    vec3 dayIce = mix(vec3(0.76, 0.85, 0.96), vec3(0.95, 0.98, 1.0), clamp(behindLum * 0.5 + icePattern * 0.6, 0.0, 1.0));
    vec3 nightIce = mix(vec3(0.18, 0.25, 0.38), vec3(0.55, 0.66, 0.82), clamp(behindLum * 0.7 + icePattern * 0.45, 0.0, 1.0));
    vec3 iceColor = mix(dayIce, nightIce, u_nightBlend * 0.85);
    scene = mix(scene, iceColor, frostMask * 0.82);
  }

  if (u_splitCompare == 1) {
    float distLine = abs(v_uv.x - u_splitPos) * u_resolution.x;
    if (distLine < 1.5) scene = mix(scene, vec3(0.95, 0.97, 1.0), 0.85);
  }

  outColor = vec4(scene, 1.0);
}
`;

// Program 3: 5-layer volumetric procedural GPU snowfall with wind eddies, organic clumps, 3D depth occlusion & night light cones
const SNOWFALL_FRAG_SRC = `#version 300 es
precision highp float;
in vec2 v_uv;
out vec4 outColor;

uniform sampler2D u_video;
uniform sampler2D u_snowTwin;
uniform sampler2D u_snowTwinNight;
uniform sampler2D u_depthMap;
uniform int u_hasTwin;
uniform int u_hasNightTwin;
uniform int u_hasDepth;
uniform int u_depthOcclusion;
uniform vec2 u_uvScale;
uniform vec2 u_uvOffset;
uniform vec2 u_twinOffset;

uniform vec2 u_resolution;
uniform float u_time;
uniform float u_snowfall;
uniform float u_wind;
uniform float u_windOffset;
uniform float u_fallOffset;
uniform float u_flakeSize;
uniform float u_gust;
uniform float u_ambient;
uniform float u_nightBlend;
uniform int u_splitCompare;
uniform float u_splitPos;

vec2 hash22(vec2 p) {
  p = vec2(dot(p, vec2(127.1, 311.7)), dot(p, vec2(269.5, 183.3)));
  return fract(sin(p) * 43758.5453123);
}

float snowLayer(vec2 uv, float scale, float speedMult, float windMult, float flutterAmt, float density, float softEdge, float seed, float depthVal) {
  float effectiveWind = u_wind + u_gust;
  // Coherent swirling wind eddies so neighboring flakes drift together in waves
  float eddyX = (sin(uv.y * 4.2 + u_time * 0.55 + uv.x * 2.5) * 0.020 + cos(uv.y * 8.4 - u_time * 0.35 + seed) * 0.010) * (0.3 + depthVal * 0.8);
  float eddyY = sin(uv.x * 5.8 + u_time * 0.45 + seed * 0.5) * 0.008 * (0.3 + depthVal);

  vec2 p = (uv + vec2(eddyX, eddyY)) * scale;
  p.y += u_fallOffset * speedMult;
  p.x -= u_windOffset * windMult;

  float layerOut = 0.0;
  vec2 cell = floor(p);
  vec2 local = fract(p) - 0.5;

  for (int ox = -1; ox <= 1; ox++) {
    vec2 nCell = cell + vec2(float(ox), 0.0);
    vec2 rnd = hash22(nCell + seed);
    if (rnd.x > density) continue;

    float phase = rnd.y * 6.2831853 + u_time * (0.9 + rnd.x * 1.6);
    float driftX = sin(phase) * flutterAmt;
    vec2 center = (rnd - 0.5) * 0.68 + vec2(driftX, 0.0);

    vec2 delta = (local - vec2(float(ox), 0.0)) - center;
    float vx = effectiveWind * 0.72;
    float vy = -speedMult * 0.9;
    float stretch = 1.0 + clamp(length(vec2(vx, vy)) * (0.65 + u_nightBlend * 0.55), 0.0, 2.2);
    float angle = -atan(vx, max(0.08, -vy));
    float ca = cos(angle);
    float sa = sin(angle);
    vec2 rotDelta = vec2(delta.x * ca - delta.y * sa, delta.x * sa + delta.y * ca);
    rotDelta.y /= stretch;

    // Subtle tumbling clump shape (non-circular organic silhouette)
    float radius = (0.036 + 0.072 * u_flakeSize) * (0.68 + fract(rnd.x * 17.3) * 0.62);
    float fa = atan(rotDelta.y, rotDelta.x) + phase * 0.35;
    float wobble = depthVal > 0.88 ? 1.0 : (1.0 + 0.20 * sin(fa * 3.0 + rnd.x * 6.28) + 0.10 * cos(fa * 5.0 - rnd.y * 11.1));
    float d = length(rotDelta) / wobble;
    float flake = smoothstep(radius, radius * softEdge, d);
    layerOut = max(layerOut, flake * (0.65 + 0.35 * rnd.y));
  }
  return layerOut;
}

void main() {
  if (u_snowfall <= 0.004) discard;
  if (u_splitCompare == 1 && v_uv.x < u_splitPos) discard;

  vec2 aspectUv = v_uv;
  aspectUv.x *= u_resolution.x / max(1.0, u_resolution.y);

  vec2 mUv = clamp(v_uv * u_uvScale + u_uvOffset, 0.001, 0.999);
  float sceneClose = 0.0;
  float occActive = (u_hasDepth == 1 && u_depthOcclusion == 1) ? 1.0 : 0.0;
  if (occActive > 0.5) {
    sceneClose = dot(texture(u_depthMap, clamp(mUv + u_twinOffset, 0.001, 0.999)).rgb, vec3(0.299, 0.587, 0.114));
  }

  float density = clamp(0.14 + u_snowfall * 0.82, 0.0, 0.96);

  float o1 = occActive > 0.5 ? smoothstep(-0.08, 0.08, 0.14 - sceneClose * 0.88) : 1.0;
  float o2 = occActive > 0.5 ? smoothstep(-0.08, 0.08, 0.32 - sceneClose * 0.88) : 1.0;
  float o3 = occActive > 0.5 ? smoothstep(-0.08, 0.08, 0.54 - sceneClose * 0.88) : 1.0;
  float o4 = occActive > 0.5 ? smoothstep(-0.08, 0.08, 0.76 - sceneClose * 0.88) : 1.0;
  float o5 = occActive > 0.5 ? smoothstep(-0.08, 0.08, 0.94 - sceneClose * 0.88) : 1.0;

  float l1 = snowLayer(aspectUv, 62.0, 0.42, 0.25, 0.08, density * 0.96, 0.35, 11.7, 0.14) * 0.30 * o1;
  float l2 = snowLayer(aspectUv, 38.0, 0.68, 0.48, 0.12, density * 0.88, 0.30, 29.3, 0.32) * 0.46 * o2;
  float l3 = snowLayer(aspectUv, 23.0, 1.05, 0.82, 0.16, density * 0.72, 0.24, 53.1, 0.54) * 0.66 * o3;
  float l4 = snowLayer(aspectUv, 13.5, 1.55, 1.25, 0.20, density * 0.46, 0.16, 77.9, 0.76) * 0.76 * o4;
  float l5 = snowLayer(aspectUv, 6.2, 2.35, 1.85, 0.22, density * 0.16, 0.04, 109.5, 0.94) * 0.24 * o5;

  float alpha = clamp((l1 + l2 + l3 + l4 + l5) * smoothstep(0.0, 0.18, u_snowfall), 0.0, 0.94);
  if (alpha < 0.004) discard;

  // 5-tap wide light spill so flakes flash warmly in porch lights & streetlamps and stay subtle against dark night sky
  vec2 sp = vec2(0.032, 0.045);
  vec3 bgC = texture(u_video, mUv).rgb;
  vec3 bgL = texture(u_video, clamp(mUv + vec2(-sp.x, 0.0), 0.001, 0.999)).rgb;
  vec3 bgR = texture(u_video, clamp(mUv + vec2(sp.x, 0.0), 0.001, 0.999)).rgb;
  vec3 bgU = texture(u_video, clamp(mUv + vec2(0.0, sp.y), 0.001, 0.999)).rgb;
  vec3 bgD = texture(u_video, clamp(mUv + vec2(0.0, -sp.y), 0.001, 0.999)).rgb;
  vec3 spill = bgC * 0.36 + (bgL + bgR + bgU + bgD) * 0.16;
  float inSky = occActive > 0.5
    ? (1.0 - smoothstep(0.02, 0.095, sceneClose)) * smoothstep(0.22, 0.42, mUv.y)
    : 0.0;
  if (u_hasNightTwin == 1 && u_nightBlend > 0.01) {
    vec3 nC = texture(u_snowTwinNight, mUv).rgb;
    vec3 nSp = (texture(u_snowTwinNight, clamp(mUv + vec2(sp.x, 0.0), 0.001, 0.999)).rgb +
                texture(u_snowTwinNight, clamp(mUv + vec2(-sp.x, 0.0), 0.001, 0.999)).rgb) * 0.5;
    spill = mix(spill, nC * 0.55 + nSp * 0.45, u_nightBlend * 0.30 * (1.0 - inSky));
  } else if (u_hasTwin == 1 && u_nightBlend > 0.01) {
    spill = mix(spill, texture(u_snowTwin, mUv).rgb * vec3(0.24, 0.30, 0.44), u_nightBlend * 0.25 * (1.0 - inSky));
  }
  float localLum = dot(spill, vec3(0.299, 0.587, 0.114));
  float warmBias = clamp((spill.r - spill.b) * 1.65, 0.0, 1.0);
  float lightCone = smoothstep(0.10, 0.58, localLum);

  vec3 dayFlake = mix(vec3(0.76, 0.82, 0.90), vec3(0.97, 0.985, 1.0), clamp(u_ambient * 1.15, 0.35, 1.0));
  vec3 nightCool = mix(vec3(0.28, 0.35, 0.48), vec3(0.84, 0.90, 0.98), lightCone);
  vec3 nightWarm = vec3(1.0, 0.87, 0.64);
  vec3 nightFlake = mix(nightCool, nightWarm, warmBias * 0.78 * smoothstep(0.12, 0.52, localLum));

  vec3 flakeColor = mix(dayFlake, nightFlake, u_nightBlend);
  float nearAmbient = (l4 + l5) > 0.05 ? 0.12 : 0.0;
  float nightAlphaMod = mix(1.0, clamp(mix(0.20, 0.98, lightCone) + nearAmbient, 0.0, 1.0), u_nightBlend);
  outColor = vec4(flakeColor, alpha * nightAlphaMod);
}
`;

function compileShader(gl, type, source) {
  const shader = gl.createShader(type);
  gl.shaderSource(shader, source);
  gl.compileShader(shader);
  if (!gl.getShaderParameter(shader, gl.COMPILE_STATUS)) {
    const log = gl.getShaderInfoLog(shader);
    gl.deleteShader(shader);
    throw new Error(`Shader compile error: ${log}`);
  }
  return shader;
}

function createProgram(gl, vertSrc, fragSrc) {
  const vs = compileShader(gl, gl.VERTEX_SHADER, vertSrc);
  const fs = compileShader(gl, gl.FRAGMENT_SHADER, fragSrc);
  const prog = gl.createProgram();
  gl.attachShader(prog, vs);
  gl.attachShader(prog, fs);
  gl.linkProgram(prog);
  gl.deleteShader(vs);
  gl.deleteShader(fs);
  if (!gl.getProgramParameter(prog, gl.LINK_STATUS)) {
    const log = gl.getProgramInfoLog(prog);
    gl.deleteProgram(prog);
    throw new Error(`Program link error: ${log}`);
  }
  return prog;
}

function createTexture(gl, width = 1, height = 1, fill = [0, 0, 0, 255]) {
  const tex = gl.createTexture();
  gl.bindTexture(gl.TEXTURE_2D, tex);
  gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
  gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);
  gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.LINEAR);
  gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.LINEAR);
  const pixels = new Uint8Array(width * height * 4);
  if (width === 1 && height === 1) pixels.set(fill);
  gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, width, height, 0, gl.RGBA, gl.UNSIGNED_BYTE, pixels);
  return tex;
}

export class SnowWindowEngine {
  constructor(canvas, { onFps, onError, onAlignmentChange } = {}) {
    this.canvas = canvas;
    this.onFps = onFps || (() => {});
    this.onError = onError || (() => {});
    this.onAlignmentChange = onAlignmentChange || (() => {});

    this.gl = canvas.getContext('webgl2', {
      alpha: false,
      antialias: false,
      depth: false,
      stencil: false,
      preserveDrawingBuffer: false,
      powerPreference: 'high-performance',
    });

    if (!this.gl) {
      const msg = 'WebGL2 is required for Snow Window real-time rendering.';
      this.onError(msg);
      throw new Error(msg);
    }

    const gl = this.gl;
    this.vao = gl.createVertexArray();
    this.bgProg = createProgram(gl, VERT_SRC, BG_FRAG_SRC);
    this.compProg = createProgram(gl, VERT_SRC, COMPOSITE_FRAG_SRC);
    this.snowProg = createProgram(gl, VERT_SRC, SNOWFALL_FRAG_SRC);

    this.bgUniforms = this._getUniforms(this.bgProg, ['u_prevBg', 'u_video', 'u_alpha']);
    this.compUniforms = this._getUniforms(this.compProg, [
      'u_video', 'u_bg', 'u_snowTwin', 'u_snowTwinNight', 'u_baseSnap', 'u_baseSnapNight', 'u_paintMask', 'u_depthMap',
      'u_engineMode', 'u_hasTwin', 'u_hasNightTwin', 'u_hasBaseNight', 'u_hasMask', 'u_hasDepth', 'u_depthOcclusion',
      'u_resolution', 'u_uvScale', 'u_uvOffset', 'u_texelSize', 'u_twinOffset',
      'u_time', 'u_groundSnow', 'u_nightBlend', 'u_haze', 'u_frost', 'u_horizon',
      'u_motionCutout', 'u_lightingAdapt', 'u_splitCompare', 'u_splitPos',
    ]);
    this.snowUniforms = this._getUniforms(this.snowProg, [
      'u_video', 'u_snowTwin', 'u_snowTwinNight', 'u_depthMap', 'u_hasTwin', 'u_hasNightTwin',
      'u_hasDepth', 'u_depthOcclusion', 'u_uvScale', 'u_uvOffset', 'u_twinOffset',
      'u_resolution', 'u_time', 'u_snowfall', 'u_wind', 'u_windOffset', 'u_fallOffset',
      'u_flakeSize', 'u_gust', 'u_ambient', 'u_nightBlend', 'u_splitCompare', 'u_splitPos',
    ]);

    this.videoTex = createTexture(gl, 1, 1, [30, 36, 46, 255]);
    this.snowTwinTex = createTexture(gl, 1, 1, [220, 228, 240, 255]);
    this.snowTwinNightTex = createTexture(gl, 1, 1, [34, 46, 68, 255]);
    this.baseSnapTex = createTexture(gl, 1, 1, [120, 130, 140, 255]);
    this.baseSnapNightTex = createTexture(gl, 1, 1, [34, 42, 54, 255]);
    this.paintMaskTex = createTexture(gl, 1, 1, [0, 0, 0, 0]);
    this.depthMapTex = createTexture(gl, 1, 1, [0, 0, 0, 255]);

    this.bgWidth = 640;
    this.bgHeight = 360;
    this.bgTex = [createTexture(gl, this.bgWidth, this.bgHeight), createTexture(gl, this.bgWidth, this.bgHeight)];
    this.bgFbo = this.bgTex.map((tex) => {
      const fbo = gl.createFramebuffer();
      gl.bindFramebuffer(gl.FRAMEBUFFER, fbo);
      gl.framebufferTexture2D(gl.FRAMEBUFFER, gl.COLOR_ATTACHMENT0, gl.TEXTURE_2D, tex, 0);
      return fbo;
    });
    gl.bindFramebuffer(gl.FRAMEBUFFER, null);
    this.bgIdx = 0;
    this.bgInitialized = false;

    this.hasTwin = false;
    this.hasNightTwin = false;
    this.hasBaseNight = false;
    this.hasDepthMap = false;
    this.hasMask = false;
    this.mediaWidth = 1280;
    this.mediaHeight = 720;

    // Animated demo backyard offscreen driver
    this.demoImg = null;
    this.demoCanvas = document.createElement('canvas');
    this.demoCanvas.width = 1280;
    this.demoCanvas.height = 720;
    this.demoCtx = this.demoCanvas.getContext('2d');
    this.ambientEstimate = 0.68;
    this.smoothNightBlend = 0;

    // Low-res canvas for ambient luminance sampling & Sobel NCC camera alignment tracking
    this.alignW = 64;
    this.alignH = 36;
    this.alignCanvas = document.createElement('canvas');
    this.alignCanvas.width = this.alignW;
    this.alignCanvas.height = this.alignH;
    this.alignCtx = this.alignCanvas.getContext('2d', { willReadFrequently: true });
    this.baseEdges = null;
    this.twinOffset = [0, 0];
    this.targetTwinOffset = [0, 0];
    this._lastAlignCheck = 0;
    this._consecutiveNudged = 0;
    this.alignmentStatus = { status: 'aligned', score: 1, dxPx: 0, dyPx: 0 };

    // External video/image feeds
    this.webcamVideo = null;
    this.uploadVideo = null;
    this.uploadImage = null;
    this.tapoVideo = null;
    this.lastTapoBitmap = null;
    this.pendingTapoBitmap = null;
    this.demoLoaded = false;

    this.state = {
      source: 'demo',
      engineMode: 'twin',
      nightMode: 'auto',
      groundSnow: 0.78,
      snowfall: 0.62,
      wind: 0.32,
      flakeSize: 0.55,
      haze: 0.34,
      frost: 0.28,
      horizon: 0.34,
      motionCutout: 0.65,
      lightingAdapt: 0.45,
      splitCompare: false,
      splitPos: 0.5,
      autoBuildup: false,
      autoBuildupMinutes: 10,
      autoBuildupStartedAt: null,
      autoNudgeFallback: false,
      depthOcclusion: true,
    };

    this.time = 0;
    this.fallOffset = 0;
    this.windOffset = 0;
    this.gustVelocity = 0;
    this.gustTarget = 0;
    this.smoothGround = this.state.groundSnow;

    this._raf = null;
    this._lastFrameTs = performance.now();
    this._fpsFrames = 0;
    this._fpsStart = performance.now();
    this._disposed = false;

    this._onResize = () => this.resize();
    window.addEventListener('resize', this._onResize);
    this.resize();
  }

  _getUniforms(prog, names) {
    const out = {};
    for (const n of names) out[n] = this.gl.getUniformLocation(prog, n);
    return out;
  }

  resize() {
    const dpr = Math.min(window.devicePixelRatio || 1, 2);
    const rect = this.canvas.parentElement
      ? this.canvas.parentElement.getBoundingClientRect()
      : { width: window.innerWidth, height: window.innerHeight };
    const w = Math.max(1, Math.round(rect.width * dpr));
    const h = Math.max(1, Math.round(rect.height * dpr));
    if (this.canvas.width !== w || this.canvas.height !== h) {
      this.canvas.width = w;
      this.canvas.height = h;
    }
  }

  setState(next) {
    const sourceChanged = next.source && next.source !== this.state.source;
    this.state = { ...this.state, ...next };
    if (sourceChanged) {
      this.resetBackground();
      this.targetTwinOffset = [0, 0];
      this.twinOffset = [0, 0];
      this._consecutiveNudged = 0;
    }
  }

  resetBackground() {
    this.bgInitialized = false;
  }

  triggerGust(strength = 0.9, direction = 1) {
    this.gustTarget = Math.max(-1.6, Math.min(1.6, strength * direction));
  }

  getGustLevel() {
    return Math.abs(this.gustVelocity);
  }

  _uploadTextureSource(tex, source) {
    const gl = this.gl;
    gl.bindTexture(gl.TEXTURE_2D, tex);
    gl.pixelStorei(gl.UNPACK_FLIP_Y_WEBGL, 1);
    gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, gl.RGBA, gl.UNSIGNED_BYTE, source);
  }

  _cacheBaseEdgesFromElement(el) {
    try {
      this.alignCtx.drawImage(el, 0, 0, this.alignW, this.alignH);
      const imgData = this.alignCtx.getImageData(0, 0, this.alignW, this.alignH);
      this.baseEdges = computeEdgeMap(imgData.data, this.alignW, this.alignH);
      this.targetTwinOffset = [0, 0];
      this.twinOffset = [0, 0];
      this._consecutiveNudged = 0;
    } catch {
      this.baseEdges = null;
    }
  }

  async loadDemoAssets(
    clearUrl = '/assets/demo-clear.jpg',
    daySnowUrl = '/assets/demo-snow.jpg',
    nightSnowUrl = '/assets/demo-snow-night.jpg'
  ) {
    const [clearImg, snowImg, nightImg] = await Promise.all([
      this._loadImage(clearUrl),
      this._loadImage(daySnowUrl),
      this._loadImage(nightSnowUrl).catch(() => null),
    ]);
    this.demoImg = clearImg;
    this.demoLoaded = true;
    this.mediaWidth = clearImg.naturalWidth || 1280;
    this.mediaHeight = clearImg.naturalHeight || 720;
    this.demoCanvas.width = this.mediaWidth;
    this.demoCanvas.height = this.mediaHeight;
    this._uploadTextureSource(this.baseSnapTex, clearImg);
    this._uploadTextureSource(this.snowTwinTex, snowImg);
    this._cacheBaseEdgesFromElement(clearImg);
    this.hasTwin = true;
    if (nightImg) {
      this._uploadTextureSource(this.snowTwinNightTex, nightImg);
      this.hasNightTwin = true;
    }
    this.hasBaseNight = false;
    this.clearDepthMap();
    this.resetBackground();
    return { clearImg, snowImg, nightImg };
  }

  clearDepthMap() {
    const gl = this.gl;
    gl.bindTexture(gl.TEXTURE_2D, this.depthMapTex);
    gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, 1, 1, 0, gl.RGBA, gl.UNSIGNED_BYTE, new Uint8Array([0, 0, 0, 255]));
    this.hasDepthMap = false;
  }

  async loadDepthUrl(url) {
    if (!url) {
      this.clearDepthMap();
      return false;
    }
    const stamp = `t=${Date.now()}`;
    const fullUrl = `${url}${url.includes('?') ? '&' : '?'}${stamp}`;
    const img = await this._loadImage(fullUrl).catch(() => null);
    if (img) {
      this._uploadTextureSource(this.depthMapTex, img);
      this.hasDepthMap = true;
      return true;
    }
    this.clearDepthMap();
    return false;
  }

  clearTwins() {
    this.hasTwin = false;
    this.hasNightTwin = false;
    this.hasBaseNight = false;
    this.baseEdges = null;
    this.targetTwinOffset = [0, 0];
    this.twinOffset = [0, 0];
    this._consecutiveNudged = 0;
  }

  async loadTwinUrls(daySnowUrl, baseUrl, nightSnowUrl, baseNightUrl = null) {
    const stamp = `t=${Date.now()}`;
    const withStamp = (u) => `${u}${u.includes('?') ? '&' : '?'}${stamp}`;
    const [snowImg, baseImg, nightImg, baseNightImg] = await Promise.all([
      daySnowUrl ? this._loadImage(withStamp(daySnowUrl)).catch(() => null) : Promise.resolve(null),
      baseUrl ? this._loadImage(withStamp(baseUrl)).catch(() => null) : Promise.resolve(null),
      nightSnowUrl ? this._loadImage(withStamp(nightSnowUrl)).catch(() => null) : Promise.resolve(null),
      baseNightUrl ? this._loadImage(withStamp(baseNightUrl)).catch(() => null) : Promise.resolve(null),
    ]);
    if (snowImg) {
      this._uploadTextureSource(this.snowTwinTex, snowImg);
    }
    this.hasTwin = Boolean(snowImg);
    if (nightImg) {
      this._uploadTextureSource(this.snowTwinNightTex, nightImg);
    }
    this.hasNightTwin = Boolean(nightImg);
    if (baseNightImg) {
      this._uploadTextureSource(this.baseSnapNightTex, baseNightImg);
    }
    this.hasBaseNight = Boolean(baseNightImg);
    if (baseImg) {
      this._uploadTextureSource(this.baseSnapTex, baseImg);
      this._cacheBaseEdgesFromElement(baseImg);
    } else if (this.state.source === 'demo' && this.demoImg) {
      this._uploadTextureSource(this.baseSnapTex, this.demoImg);
      this._cacheBaseEdgesFromElement(this.demoImg);
    } else if (snowImg || nightImg) {
      const ref = snowImg || nightImg;
      this._uploadTextureSource(this.baseSnapTex, ref);
      this._cacheBaseEdgesFromElement(ref);
    } else {
      this.baseEdges = null;
    }
  }

  setPaintMask(canvasOrNull) {
    const gl = this.gl;
    if (!canvasOrNull) {
      gl.bindTexture(gl.TEXTURE_2D, this.paintMaskTex);
      gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, 1, 1, 0, gl.RGBA, gl.UNSIGNED_BYTE, new Uint8Array([0, 0, 0, 0]));
      this.hasMask = false;
      return;
    }
    this._uploadTextureSource(this.paintMaskTex, canvasOrNull);
    this.hasMask = true;
  }

  setTapoVideoElement(videoElOrNull) {
    this.tapoVideo = videoElOrNull;
    this.resetBackground();
  }

  pushTapoBitmap(bitmap) {
    if (this.pendingTapoBitmap) {
      try { this.pendingTapoBitmap.close(); } catch {}
    }
    this.pendingTapoBitmap = bitmap;
  }

  setWebcamStream(stream) {
    if (this.webcamVideo) {
      this.webcamVideo.srcObject = null;
      this.webcamVideo = null;
    }
    if (!stream) return;
    const v = document.createElement('video');
    v.srcObject = stream;
    v.muted = true;
    v.playsInline = true;
    v.play().catch(() => {});
    this.webcamVideo = v;
    this.resetBackground();
  }

  setUploadFile(file) {
    if (this.uploadVideo) {
      URL.revokeObjectURL(this.uploadVideo.src);
      this.uploadVideo = null;
    }
    this.uploadImage = null;
    if (!file) return;

    const url = URL.createObjectURL(file);
    if (file.type.startsWith('video/')) {
      const v = document.createElement('video');
      v.src = url;
      v.loop = true;
      v.muted = true;
      v.playsInline = true;
      v.play().catch(() => {});
      this.uploadVideo = v;
    } else {
      this._loadImage(url).then((img) => {
        this.uploadImage = img;
        this.mediaWidth = img.naturalWidth || 1280;
        this.mediaHeight = img.naturalHeight || 720;
        this.resetBackground();
      });
    }
    this.resetBackground();
  }

  captureSnapshotDataUrl(mime = 'image/jpeg', quality = 0.92) {
    const out = document.createElement('canvas');
    out.width = this.mediaWidth || 1280;
    out.height = this.mediaHeight || 720;
    const ctx = out.getContext('2d');
    const src = this._currentMediaElement();
    if (!src) return null;
    ctx.drawImage(src, 0, 0, out.width, out.height);
    return out.toDataURL(mime, quality);
  }

  _currentMediaElement() {
    if (this.state.source === 'tapo') {
      if (this.tapoVideo && this.tapoVideo.readyState >= 2) return this.tapoVideo;
      if (this.lastTapoBitmap) return this.lastTapoBitmap;
    }
    if (this.state.source === 'webcam' && this.webcamVideo && this.webcamVideo.readyState >= 2) return this.webcamVideo;
    if (this.state.source === 'upload') {
      if (this.uploadVideo && this.uploadVideo.readyState >= 2) return this.uploadVideo;
      if (this.uploadImage) return this.uploadImage;
    }
    if (this.demoImg) return this.demoImg;
    return null;
  }

  _loadImage(url) {
    return new Promise((resolve, reject) => {
      const img = new Image();
      img.crossOrigin = 'anonymous';
      img.onload = () => resolve(img);
      img.onerror = (e) => reject(e);
      img.src = url;
    });
  }

  _sampleAmbientAndAlignment(nowMs) {
    if (nowMs - this._lastAlignCheck < 3000) return;
    this._lastAlignCheck = nowMs;

    const src = this._currentMediaElement();
    if (!src) return;
    try {
      this.alignCtx.drawImage(src, 0, 0, this.alignW, this.alignH);
      const imgData = this.alignCtx.getImageData(0, 0, this.alignW, this.alignH);
      const data = imgData.data;

      // Update live outdoor brightness estimate (sky-aware for Starlight color night vision cameras)
      let sum = 0;
      const count = this.alignW * this.alignH;
      const skyRowLimit = Math.floor(this.alignH * 0.3);
      const skySamples = [];
      for (let y = 0; y < this.alignH; y++) {
        const inSky = y < skyRowLimit;
        for (let x = 0; x < this.alignW; x++) {
          const i = (y * this.alignW + x) * 4;
          const lum = (data[i] * 0.299 + data[i + 1] * 0.587 + data[i + 2] * 0.114) / 255;
          sum += lum;
          if (inSky) skySamples.push(lum);
        }
      }
      const fullLuma = sum / count;
      if (skySamples.length > 0) {
        skySamples.sort((a, b) => a - b);
        const skyMedian = skySamples[Math.floor(skySamples.length / 2)];
        this.ambientEstimate = (fullLuma < 0.48 && skyMedian < 0.24)
          ? Math.min(fullLuma, fullLuma * 0.38 + skyMedian * 0.62)
          : fullLuma;
      } else {
        this.ambientEstimate = fullLuma;
      }

      // Run Sobel NCC alignment check in Twin mode on non-demo sources (or if custom twin loaded)
      if (this.state.engineMode === 'twin' && this.baseEdges && this.state.source !== 'demo') {
        const liveEdges = computeEdgeMap(data, this.alignW, this.alignH);
        const res = estimateShiftAndScore(liveEdges, this.baseEdges, this.alignW, this.alignH, 3);
        this.alignmentStatus = res;

        if (res.status === 'nudged') {
          this._consecutiveNudged += 1;
        } else {
          this._consecutiveNudged = 0;
          if (res.status === 'shifted') {
            this.targetTwinOffset = [res.dxUv, res.dyUv];
          } else {
            this.targetTwinOffset = [0, 0];
          }
        }
        this.onAlignmentChange({ ...res, consecutiveNudged: this._consecutiveNudged });
      }
    } catch {
      // Ignore tainted canvas reads
    }
  }

  _renderAnimatedDemo(t) {
    if (!this.demoImg) return false;
    const w = this.demoCanvas.width;
    const h = this.demoCanvas.height;
    const ctx = this.demoCtx;

    ctx.drawImage(this.demoImg, 0, 0, w, h);

    // Subtle drifting overcast cloud shadow sweep
    const sweep = (t * 0.045) % 1.0;
    const cx = (sweep * 1.8 - 0.4) * w;
    const grad = ctx.createRadialGradient(cx, h * 0.52, w * 0.06, cx, h * 0.52, w * 0.46);
    const wave = 0.5 + 0.5 * Math.sin(t * 0.22);
    grad.addColorStop(0, `rgba(18, 28, 42, ${0.06 + wave * 0.07})`);
    grad.addColorStop(1, 'rgba(18, 28, 42, 0)');
    ctx.fillStyle = grad;
    ctx.fillRect(0, 0, w, h);

    // Occasional distant bird silhouette demonstrating live motion pass-through
    const cycle = t % 22;
    if (cycle > 4 && cycle < 11) {
      const p = (cycle - 4) / 7;
      const bx = -40 + p * (w + 80);
      const by = h * (0.20 + Math.sin(p * 6.0) * 0.025);
      const flap = Math.sin(t * 9.5) * 6;
      ctx.save();
      ctx.strokeStyle = 'rgba(28, 34, 44, 0.72)';
      ctx.lineWidth = 2.4;
      ctx.lineCap = 'round';
      ctx.beginPath();
      ctx.moveTo(bx - 12, by + flap);
      ctx.quadraticCurveTo(bx - 4, by - 5, bx, by);
      ctx.quadraticCurveTo(bx + 4, by - 5, bx + 12, by + flap);
      ctx.stroke();
      ctx.restore();
    }

    this.ambientEstimate = 0.66 - wave * 0.06;
    return true;
  }

  _updateVideoTexture(t) {
    const src = this.state.source;
    if (src === 'tapo') {
      if (this.tapoVideo && this.tapoVideo.readyState >= 2) {
        this.mediaWidth = this.tapoVideo.videoWidth || 1280;
        this.mediaHeight = this.tapoVideo.videoHeight || 720;
        this._uploadTextureSource(this.videoTex, this.tapoVideo);
        return true;
      }
      if (this.pendingTapoBitmap) {
        if (this.lastTapoBitmap) {
          try { this.lastTapoBitmap.close(); } catch {}
        }
        this.lastTapoBitmap = this.pendingTapoBitmap;
        this.pendingTapoBitmap = null;
        this.mediaWidth = this.lastTapoBitmap.width || 1280;
        this.mediaHeight = this.lastTapoBitmap.height || 720;
        this._uploadTextureSource(this.videoTex, this.lastTapoBitmap);
        return true;
      }
      return Boolean(this.lastTapoBitmap);
    }

    if (src === 'webcam' && this.webcamVideo && this.webcamVideo.readyState >= 2) {
      this.mediaWidth = this.webcamVideo.videoWidth || 1280;
      this.mediaHeight = this.webcamVideo.videoHeight || 720;
      this._uploadTextureSource(this.videoTex, this.webcamVideo);
      return true;
    }

    if (src === 'upload') {
      if (this.uploadVideo && this.uploadVideo.readyState >= 2) {
        this.mediaWidth = this.uploadVideo.videoWidth || 1280;
        this.mediaHeight = this.uploadVideo.videoHeight || 720;
        this._uploadTextureSource(this.videoTex, this.uploadVideo);
        return true;
      }
      if (this.uploadImage) {
        this.mediaWidth = this.uploadImage.naturalWidth || 1280;
        this.mediaHeight = this.uploadImage.naturalHeight || 720;
        this._uploadTextureSource(this.videoTex, this.uploadImage);
        return true;
      }
    }

    if (this._renderAnimatedDemo(t)) {
      this.mediaWidth = this.demoCanvas.width;
      this.mediaHeight = this.demoCanvas.height;
      this._uploadTextureSource(this.videoTex, this.demoCanvas);
      return true;
    }
    return false;
  }

  _computeCoverUv() {
    const viewAspect = this.canvas.width / Math.max(1, this.canvas.height);
    const mediaAspect = this.mediaWidth / Math.max(1, this.mediaHeight);
    let sx = 1, sy = 1, ox = 0, oy = 0;
    if (viewAspect > mediaAspect) {
      sy = mediaAspect / viewAspect;
      oy = (1 - sy) * 0.5;
    } else {
      sx = viewAspect / mediaAspect;
      ox = (1 - sx) * 0.5;
    }
    return { scale: [sx, sy], offset: [ox, oy] };
  }

  _effectiveGroundSnow() {
    if (this.state.autoBuildup && this.state.autoBuildupStartedAt) {
      const durationMs = Math.max(15000, this.state.autoBuildupMinutes * 60000);
      return Math.max(0, Math.min(1, (Date.now() - this.state.autoBuildupStartedAt) / durationMs));
    }
    return this.state.groundSnow;
  }

  _targetNightBlend() {
    if (this.state.nightMode === 'night') return 1.0;
    if (this.state.nightMode === 'day') return 0.0;
    // Auto mode crossfades smoothly as live outdoor brightness drops below dusk threshold
    const t = Math.max(0, Math.min(1, (0.44 - this.ambientEstimate) / (0.44 - 0.20)));
    return t * t * (3 - 2 * t);
  }

  start() {
    if (this._raf) return;
    this._lastFrameTs = performance.now();
    const tick = (now) => {
      if (this._disposed) return;
      const dt = Math.min(0.1, Math.max(0.001, (now - this._lastFrameTs) * 0.001));
      this._lastFrameTs = now;
      this._render(dt, now);

      this._fpsFrames++;
      if (now - this._fpsStart >= 1000) {
        this.onFps(Math.round((this._fpsFrames * 1000) / (now - this._fpsStart)));
        this._fpsFrames = 0;
        this._fpsStart = now;
      }
      this._raf = requestAnimationFrame(tick);
    };
    this._raf = requestAnimationFrame(tick);
  }

  _render(dt, nowMs) {
    const gl = this.gl;
    this.time += dt;

    this.gustVelocity += (this.gustTarget - this.gustVelocity) * Math.min(1, dt * 3.8);
    this.gustTarget *= Math.exp(-dt * 1.15);

    const effWind = this.state.wind + this.gustVelocity;
    this.fallOffset += dt * (1.25 + this.state.snowfall * 1.15 + Math.abs(effWind) * 0.55);
    this.windOffset += dt * effWind * 2.1;

    const targetGround = this._effectiveGroundSnow();
    this.smoothGround += (targetGround - this.smoothGround) * Math.min(1, dt * 4.5);

    this._sampleAmbientAndAlignment(nowMs);
    const targetNight = this._targetNightBlend();
    this.smoothNightBlend += (targetNight - this.smoothNightBlend) * Math.min(1, dt * 3.2);

    this.twinOffset[0] += (this.targetTwinOffset[0] - this.twinOffset[0]) * Math.min(1, dt * 2.0);
    this.twinOffset[1] += (this.targetTwinOffset[1] - this.twinOffset[1]) * Math.min(1, dt * 2.0);

    const hasVideo = this._updateVideoTexture(this.time);
    gl.bindVertexArray(this.vao);

    // --- Pass 1: Temporal background FBO ---
    if (hasVideo) {
      const nextIdx = 1 - this.bgIdx;
      gl.bindFramebuffer(gl.FRAMEBUFFER, this.bgFbo[nextIdx]);
      gl.viewport(0, 0, this.bgWidth, this.bgHeight);
      gl.disable(gl.BLEND);
      gl.useProgram(this.bgProg);

      gl.activeTexture(gl.TEXTURE0);
      gl.bindTexture(gl.TEXTURE_2D, this.bgTex[this.bgIdx]);
      gl.uniform1i(this.bgUniforms.u_prevBg, 0);

      gl.activeTexture(gl.TEXTURE1);
      gl.bindTexture(gl.TEXTURE_2D, this.videoTex);
      gl.uniform1i(this.bgUniforms.u_video, 1);

      gl.uniform1f(this.bgUniforms.u_alpha, this.bgInitialized ? 0.006 : 1.0);
      gl.drawArrays(gl.TRIANGLES, 0, 3);
      this.bgIdx = nextIdx;
      this.bgInitialized = true;
    }

    // --- Pass 2: Ground snow composite ---
    gl.bindFramebuffer(gl.FRAMEBUFFER, null);
    gl.viewport(0, 0, this.canvas.width, this.canvas.height);
    gl.disable(gl.BLEND);
    gl.useProgram(this.compProg);

    const { scale, offset } = this._computeCoverUv();
    gl.activeTexture(gl.TEXTURE0);
    gl.bindTexture(gl.TEXTURE_2D, this.videoTex);
    gl.uniform1i(this.compUniforms.u_video, 0);

    gl.activeTexture(gl.TEXTURE1);
    gl.bindTexture(gl.TEXTURE_2D, this.bgTex[this.bgIdx]);
    gl.uniform1i(this.compUniforms.u_bg, 1);

    gl.activeTexture(gl.TEXTURE2);
    gl.bindTexture(gl.TEXTURE_2D, this.snowTwinTex);
    gl.uniform1i(this.compUniforms.u_snowTwin, 2);

    gl.activeTexture(gl.TEXTURE3);
    gl.bindTexture(gl.TEXTURE_2D, this.snowTwinNightTex);
    gl.uniform1i(this.compUniforms.u_snowTwinNight, 3);

    gl.activeTexture(gl.TEXTURE4);
    gl.bindTexture(gl.TEXTURE_2D, this.baseSnapTex);
    gl.uniform1i(this.compUniforms.u_baseSnap, 4);

    gl.activeTexture(gl.TEXTURE5);
    gl.bindTexture(gl.TEXTURE_2D, this.paintMaskTex);
    gl.uniform1i(this.compUniforms.u_paintMask, 5);

    gl.activeTexture(gl.TEXTURE6);
    gl.bindTexture(gl.TEXTURE_2D, this.depthMapTex);
    gl.uniform1i(this.compUniforms.u_depthMap, 6);

    gl.activeTexture(gl.TEXTURE7);
    gl.bindTexture(gl.TEXTURE_2D, this.baseSnapNightTex);
    gl.uniform1i(this.compUniforms.u_baseSnapNight, 7);

    gl.uniform1i(this.compUniforms.u_engineMode, this.state.engineMode === 'shader' ? 1 : 0);
    gl.uniform1i(this.compUniforms.u_hasTwin, this.hasTwin ? 1 : 0);
    gl.uniform1i(this.compUniforms.u_hasNightTwin, this.hasNightTwin ? 1 : 0);
    gl.uniform1i(this.compUniforms.u_hasBaseNight, this.hasBaseNight ? 1 : 0);
    gl.uniform1i(this.compUniforms.u_hasMask, this.hasMask ? 1 : 0);
    gl.uniform1i(this.compUniforms.u_hasDepth, this.hasDepthMap ? 1 : 0);
    gl.uniform1i(this.compUniforms.u_depthOcclusion, this.state.depthOcclusion ? 1 : 0);
    gl.uniform2f(this.compUniforms.u_resolution, this.canvas.width, this.canvas.height);
    gl.uniform2f(this.compUniforms.u_uvScale, scale[0], scale[1]);
    gl.uniform2f(this.compUniforms.u_uvOffset, offset[0], offset[1]);
    gl.uniform2f(this.compUniforms.u_texelSize, 1 / Math.max(1, this.mediaWidth), 1 / Math.max(1, this.mediaHeight));
    gl.uniform2f(this.compUniforms.u_twinOffset, this.twinOffset[0], this.twinOffset[1]);
    gl.uniform1f(this.compUniforms.u_time, this.time);
    gl.uniform1f(this.compUniforms.u_groundSnow, this.smoothGround);
    gl.uniform1f(this.compUniforms.u_nightBlend, this.smoothNightBlend);
    gl.uniform1f(this.compUniforms.u_haze, this.state.haze);
    gl.uniform1f(this.compUniforms.u_frost, this.state.frost);
    gl.uniform1f(this.compUniforms.u_horizon, this.state.horizon);
    gl.uniform1f(this.compUniforms.u_motionCutout, this.state.motionCutout);
    gl.uniform1f(this.compUniforms.u_lightingAdapt, this.state.lightingAdapt);
    gl.uniform1i(this.compUniforms.u_splitCompare, this.state.splitCompare ? 1 : 0);
    gl.uniform1f(this.compUniforms.u_splitPos, this.state.splitPos);

    gl.drawArrays(gl.TRIANGLES, 0, 3);

    // --- Pass 3: Locally Scene-Lit Volumetric GPU Snowfall ---
    gl.enable(gl.BLEND);
    gl.blendFunc(gl.SRC_ALPHA, gl.ONE_MINUS_SRC_ALPHA);
    gl.useProgram(this.snowProg);

    gl.activeTexture(gl.TEXTURE0);
    gl.bindTexture(gl.TEXTURE_2D, this.videoTex);
    gl.uniform1i(this.snowUniforms.u_video, 0);

    gl.activeTexture(gl.TEXTURE1);
    gl.bindTexture(gl.TEXTURE_2D, this.snowTwinTex);
    gl.uniform1i(this.snowUniforms.u_snowTwin, 1);

    gl.activeTexture(gl.TEXTURE2);
    gl.bindTexture(gl.TEXTURE_2D, this.snowTwinNightTex);
    gl.uniform1i(this.snowUniforms.u_snowTwinNight, 2);

    gl.activeTexture(gl.TEXTURE3);
    gl.bindTexture(gl.TEXTURE_2D, this.depthMapTex);
    gl.uniform1i(this.snowUniforms.u_depthMap, 3);

    gl.uniform1i(this.snowUniforms.u_hasTwin, this.hasTwin ? 1 : 0);
    gl.uniform1i(this.snowUniforms.u_hasNightTwin, this.hasNightTwin ? 1 : 0);
    gl.uniform1i(this.snowUniforms.u_hasDepth, this.hasDepthMap ? 1 : 0);
    gl.uniform1i(this.snowUniforms.u_depthOcclusion, this.state.depthOcclusion ? 1 : 0);
    gl.uniform2f(this.snowUniforms.u_uvScale, scale[0], scale[1]);
    gl.uniform2f(this.snowUniforms.u_uvOffset, offset[0], offset[1]);
    gl.uniform2f(this.snowUniforms.u_twinOffset, this.twinOffset[0], this.twinOffset[1]);
    gl.uniform2f(this.snowUniforms.u_resolution, this.canvas.width, this.canvas.height);
    gl.uniform1f(this.snowUniforms.u_time, this.time);
    gl.uniform1f(this.snowUniforms.u_snowfall, this.state.snowfall);
    gl.uniform1f(this.snowUniforms.u_wind, this.state.wind);
    gl.uniform1f(this.snowUniforms.u_windOffset, this.windOffset);
    gl.uniform1f(this.snowUniforms.u_fallOffset, this.fallOffset);
    gl.uniform1f(this.snowUniforms.u_flakeSize, this.state.flakeSize);
    gl.uniform1f(this.snowUniforms.u_gust, this.gustVelocity);
    gl.uniform1f(this.snowUniforms.u_ambient, this.ambientEstimate);
    gl.uniform1f(this.snowUniforms.u_nightBlend, this.smoothNightBlend);
    gl.uniform1i(this.snowUniforms.u_splitCompare, this.state.splitCompare ? 1 : 0);
    gl.uniform1f(this.snowUniforms.u_splitPos, this.state.splitPos);

    gl.drawArrays(gl.TRIANGLES, 0, 3);
    gl.disable(gl.BLEND);
  }

  dispose() {
    this._disposed = true;
    if (this._raf) cancelAnimationFrame(this._raf);
    window.removeEventListener('resize', this._onResize);
    if (this.webcamVideo) this.webcamVideo.srcObject = null;
    if (this.lastTapoBitmap) {
      try { this.lastTapoBitmap.close(); } catch {}
    }
    if (this.pendingTapoBitmap) {
      try { this.pendingTapoBitmap.close(); } catch {}
    }
  }
}
