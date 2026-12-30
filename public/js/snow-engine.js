// WebGL2 Real-Time Snow Window Engine
// Dual Ground Snow Engines:
//   1. AI Snow Twin Mode: camera-locked winter twin + live lighting tracking + motion pass-through
//   2. Real-Time GPU Shader Mode: sky exclusion + horizontal ledge catch + terrain affinity + paintable mask
// Topped with 5-layer volumetric procedural GPU snowfall, winter haze, and crystalline window frost.

const VERT_SRC = `#version 300 es
precision highp float;
out vec2 v_uv;
void main() {
  // Full-screen triangle covering clip space cleanly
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
  outColor = vec4(mix(prev, curr, u_alpha), 1.0);
}
`;

// Program 2: Ground snow composite (Twin or Shader) + winter color grade + haze + window frost + split compare
const COMPOSITE_FRAG_SRC = `#version 300 es
precision highp float;
in vec2 v_uv;
out vec4 outColor;

uniform sampler2D u_video;
uniform sampler2D u_bg;
uniform sampler2D u_snowTwin;
uniform sampler2D u_baseSnap;
uniform sampler2D u_paintMask;

uniform int u_engineMode;     // 0 = twin, 1 = shader
uniform int u_hasTwin;
uniform int u_hasMask;
uniform vec2 u_resolution;
uniform vec2 u_uvScale;
uniform vec2 u_uvOffset;
uniform vec2 u_texelSize;

uniform float u_time;
uniform float u_groundSnow;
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

float sampleMotionMask(vec2 uv) {
  if (u_motionCutout <= 0.005) return 0.0;
  vec2 s = u_texelSize * 2.5;
  float d = length(texture(u_video, uv).rgb - texture(u_bg, uv).rgb);
  d += length(texture(u_video, clamp(uv + vec2(s.x, 0.0), 0.0, 1.0)).rgb - texture(u_bg, clamp(uv + vec2(s.x, 0.0), 0.0, 1.0)).rgb);
  d += length(texture(u_video, clamp(uv - vec2(s.x, 0.0), 0.0, 1.0)).rgb - texture(u_bg, clamp(uv - vec2(s.x, 0.0), 0.0, 1.0)).rgb);
  d += length(texture(u_video, clamp(uv + vec2(0.0, s.y), 0.0, 1.0)).rgb - texture(u_bg, clamp(uv + vec2(0.0, s.y), 0.0, 1.0)).rgb);
  d += length(texture(u_video, clamp(uv - vec2(0.0, s.y), 0.0, 1.0)).rgb - texture(u_bg, clamp(uv - vec2(0.0, s.y), 0.0, 1.0)).rgb);
  d *= 0.2;
  return smoothstep(0.075, 0.21, d) * u_motionCutout;
}

void main() {
  // Cover-mapped UV into camera/media space (uv.y = 0 bottom, 1 top)
  vec2 mUv = v_uv * u_uvScale + u_uvOffset;
  vec2 safeUv = clamp(mUv, 0.001, 0.999);

  vec3 liveColor = texture(u_video, safeUv).rgb;

  // Before/After split compare shows unaltered source on the left side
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

  float motionMask = sampleMotionMask(safeUv);
  vec3 scene = liveColor;
  float driftNoise = fbm(safeUv * vec2(7.5, 6.0) + vec2(2.1, 4.3));

  if (u_engineMode == 0 && u_hasTwin == 1) {
    // --- AI SNOW TWIN MODE ---
    vec3 twinRaw = texture(u_snowTwin, safeUv).rgb;

    // Wide blurred illumination ratio between live video and base reference snapshot
    vec2 wideSpread = vec2(0.045, 0.045);
    vec3 liveAvg = sampleBlur5(u_video, safeUv, wideSpread);
    vec3 baseAvg = sampleBlur5(u_baseSnap, safeUv, wideSpread);
    float liveLum = max(0.04, luma(liveAvg));
    float baseLum = max(0.04, luma(baseAvg));
    float ratio = clamp(liveLum / baseLum, 0.30, 1.65);

    // Subtle color temperature adaptation (warm headlights, cool cloud shadows)
    vec3 relTint = clamp((liveAvg + 0.08) / (baseAvg + 0.08), 0.65, 1.45);
    float lumRatio = mix(1.0, ratio, u_lightingAdapt);
    vec3 adaptedTwin = twinRaw * mix(vec3(lumRatio), relTint * 0.98, u_lightingAdapt * 0.45);
    adaptedTwin = clamp(adaptedTwin, 0.0, 1.0);

    // Progressive organic accumulation order: areas that turn brightest in the twin gather dusting first
    float twinLumDiff = clamp((luma(twinRaw) - luma(texture(u_baseSnap, safeUv).rgb)) * 1.4, -0.1, 0.8);
    float threshold = clamp(0.68 - twinLumDiff * 0.55 - (driftNoise - 0.5) * 0.36 - (1.0 - safeUv.y) * 0.16, 0.02, 0.98);

    float accum = 0.0;
    if (u_groundSnow > 0.002) {
      float edgeSoft = 0.19;
      float mapped = u_groundSnow * 1.24 - 0.08;
      accum = smoothstep(threshold - edgeSoft, threshold + edgeSoft, mapped);
      // Guarantee full clean blend at extremes
      accum = mix(accum, smoothstep(0.0, 0.15, u_groundSnow), smoothstep(0.82, 1.0, u_groundSnow));
    }

    // Paint mask overrides
    accum = clamp(accum + forceSnow * smoothstep(0.02, 0.4, u_groundSnow + 0.35), 0.0, 1.0);
    accum *= (1.0 - forceClear * 0.95);

    // Moving cars/people/pets/birds break through the static snow twin cleanly
    accum *= (1.0 - motionMask * 0.92);

    scene = mix(liveColor, adaptedTwin, accum);

    // Subtle cool winter grading on bare remaining wood/sky
    float bareLum = luma(scene);
    vec3 winterTint = mix(scene, vec3(bareLum) * vec3(0.92, 0.97, 1.05), 0.18 * u_groundSnow * (1.0 - accum * 0.5));
    scene = winterTint;
  } else {
    // --- REAL-TIME GPU SNOW SHADER MODE ---
    float liveLum = luma(liveColor);
    float maxC = max(liveColor.r, max(liveColor.g, liveColor.b));
    float minC = min(liveColor.r, min(liveColor.g, liveColor.b));
    float sat = maxC > 0.001 ? (maxC - minC) / maxC : 0.0;

    // Sky exclusion above horizon
    float horizonY = 1.0 - u_horizon; // uv.y=1 is top
    float belowHorizon = 1.0 - smoothstep(horizonY - 0.16, horizonY + 0.09, safeUv.y);
    float isBrightSky = smoothstep(0.56, 0.78, liveLum) * (1.0 - smoothstep(0.18, 0.42, sat)) * smoothstep(horizonY - 0.18, horizonY + 0.04, safeUv.y);
    float skyExclude = clamp(1.0 - isBrightSky * 0.95, 0.0, 1.0);

    // Horizontal upward-facing surface / ledge detection (deck rails, fence top, shed roof, walkway)
    vec2 dx = vec2(u_texelSize.x * 2.0, 0.0);
    vec2 dy = vec2(0.0, u_texelSize.y * 2.0);
    float lU = luma(texture(u_video, clamp(safeUv + dy, 0.0, 1.0)).rgb);
    float lD = luma(texture(u_video, clamp(safeUv - dy, 0.0, 1.0)).rgb);
    float lL = luma(texture(u_video, clamp(safeUv - dx, 0.0, 1.0)).rgb);
    float lR = luma(texture(u_video, clamp(safeUv + dx, 0.0, 1.0)).rgb);
    float gY = abs(lU - lD);
    float gX = abs(lR - lL);
    // Horizontal edges and bright flat tops catch crisp snow caps
    float ledgeCatch = smoothstep(0.035, 0.16, gY - gX * 0.75) * smoothstep(0.22, 0.72, liveLum + 0.15);

    // Look slightly above to thicken top-edge snow caps downward onto horizontal railings & roofs
    float lU2 = luma(texture(u_video, clamp(safeUv + dy * 2.2, 0.0, 1.0)).rgb);
    float upperLedge = smoothstep(0.08, 0.24, lU2 - liveLum) * (1.0 - smoothstep(0.05, 0.22, gX));

    // Ground & vegetation affinity (grass greens, earthy soil, weathered walkways, dark evergreens)
    float isGreenLawn = smoothstep(-0.02, 0.09, liveColor.g - liveColor.r * 0.92) * smoothstep(-0.03, 0.09, liveColor.g - liveColor.b * 0.95);
    float isGroundRegion = smoothstep(horizonY + 0.04, 0.14, safeUv.y);
    float isDarkVerticalWood = smoothstep(0.08, 0.24, gX) * (1.0 - isGreenLawn) * smoothstep(0.55, 0.18, liveLum);

    float surfaceAffinity =
      isGroundRegion * (0.58 + isGreenLawn * 0.65) +
      ledgeCatch * 0.92 +
      upperLedge * 0.45 +
      (1.0 - isGroundRegion) * smoothstep(0.26, 0.70, liveLum) * 0.28;
    surfaceAffinity -= isDarkVerticalWood * 0.42;
    surfaceAffinity *= belowHorizon * skyExclude;

    // Combine with organic drift noise and ground snow coverage slider
    float fineNoise = fbm(safeUv * vec2(22.0, 18.0));
    float coverage = smoothstep(
      0.58 - u_groundSnow * 0.66 - (driftNoise - 0.5) * 0.32 - (fineNoise - 0.5) * 0.14,
      0.86 - u_groundSnow * 0.58 - (driftNoise - 0.5) * 0.22,
      surfaceAffinity * (0.55 + u_groundSnow * 0.65)
    );

    // Subtle dusting on upward branches and flat foreground planes when groundSnow > 0.25
    float dusting = smoothstep(0.18, 0.95, u_groundSnow) * isGreenLawn * belowHorizon * (0.45 + driftNoise * 0.55);
    float snowMask = clamp(max(coverage, dusting * 0.92), 0.0, 1.0);

    // Paint mask overrides
    snowMask = clamp(snowMask + forceSnow * smoothstep(0.0, 0.3, u_groundSnow + 0.4), 0.0, 1.0);
    snowMask *= (1.0 - forceClear * 0.96);

    // Live motion cutout
    snowMask *= (1.0 - motionMask * 0.92);

    // Physically shaded snow preserving live scene shadows & overcast luminance
    vec3 snowShadow = vec3(0.57, 0.67, 0.82);
    vec3 snowLit = vec3(0.95, 0.97, 1.0);
    float lightLevel = smoothstep(0.08, 0.72, liveLum * 1.15 + fineNoise * 0.18);
    // Subtle sunlit micro-sparkle
    float sparkle = pow(hash21(floor(safeUv * u_resolution * 0.5) + floor(u_time * 1.5)), 24.0) * smoothstep(0.35, 0.7, liveLum) * 0.18;
    vec3 snowColor = mix(snowShadow, snowLit, lightLevel) + vec3(sparkle);

    // Blend live texture micro-detail subtly so snow feels draped over real geometry
    float detail = clamp((liveLum - luma(sampleBlur5(u_video, safeUv, u_texelSize * 3.0))) * 0.42, -0.09, 0.09);
    snowColor = clamp(snowColor + vec3(detail * (0.65 - u_groundSnow * 0.35)), 0.0, 1.0);

    // Cool overcast winter grade on un-snowed areas
    float gLum = luma(liveColor);
    vec3 gradedLive = mix(liveColor, vec3(gLum) * vec3(0.91, 0.96, 1.05), 0.28 * u_groundSnow + 0.08);
    scene = mix(gradedLive, snowColor, snowMask * (0.94));
  }

  // --- Shared Winter Horizon Mist / Haze ---
  if (u_haze > 0.005) {
    float horizonY = 1.0 - u_horizon;
    float band = exp(-pow((safeUv.y - horizonY) * 2.5, 2.0));
    float distHaze = smoothstep(0.05, 0.95, safeUv.y) * 0.35;
    float hazeAmt = clamp((band * 0.78 + distHaze * 0.45) * u_haze * 0.72, 0.0, 0.78);
    vec3 mistColor = vec3(0.82, 0.87, 0.94);
    scene = mix(scene, mistColor, hazeAmt);
  }

  // --- Procedural Crystalline Window Frost around edges & corners ---
  if (u_frost > 0.005) {
    vec2 centered = v_uv - 0.5;
    vec2 aspect = vec2(u_resolution.x / max(1.0, u_resolution.y), 1.0);
    // Elliptical border distance from screen edge
    float edgeX = min(v_uv.x, 1.0 - v_uv.x);
    float edgeY = min(v_uv.y, 1.0 - v_uv.y);
    float cornerBoost = smoothstep(0.32, 0.82, length(centered * vec2(1.12, 1.25)));
    float edgeDist = min(edgeX * 1.15, edgeY) - cornerBoost * 0.14;

    float icePattern = ridgedFbm(v_uv * aspect * 7.5 + vec2(4.2, 1.7));
    float iceMicro = valueNoise(v_uv * aspect * 42.0);
    float reach = u_frost * 0.34;
    float frostMask = smoothstep(reach, reach * 0.12 - 0.08, edgeDist - (icePattern - 0.5) * 0.18 - (iceMicro - 0.5) * 0.04);
    frostMask = clamp(frostMask * (0.45 + u_frost * 0.55), 0.0, 0.88);

    // Subtle frosted blur sample behind the ice crystals
    vec3 blurredBehind = sampleBlur5(u_video, safeUv, u_texelSize * 8.0);
    float behindLum = luma(mix(scene, blurredBehind, 0.6));
    vec3 iceColor = mix(vec3(0.76, 0.85, 0.96), vec3(0.95, 0.98, 1.0), clamp(behindLum * 0.5 + icePattern * 0.6, 0.0, 1.0));
    scene = mix(scene, iceColor, frostMask * 0.82);
  }

  // Crisp subtle divider handle line in split compare mode
  if (u_splitCompare == 1) {
    float distLine = abs(v_uv.x - u_splitPos) * u_resolution.x;
    if (distLine < 1.5) scene = mix(scene, vec3(0.95, 0.97, 1.0), 0.85);
  }

  outColor = vec4(scene, 1.0);
}
`;

// Program 3: 5-layer volumetric procedural GPU snowfall (alpha-blended over composite)
const SNOWFALL_FRAG_SRC = `#version 300 es
precision highp float;
in vec2 v_uv;
out vec4 outColor;

uniform vec2 u_resolution;
uniform float u_time;
uniform float u_snowfall;
uniform float u_wind;
uniform float u_windOffset;
uniform float u_fallOffset;
uniform float u_flakeSize;
uniform float u_gust;
uniform float u_ambient;
uniform int u_splitCompare;
uniform float u_splitPos;

vec2 hash22(vec2 p) {
  p = vec2(dot(p, vec2(127.1, 311.7)), dot(p, vec2(269.5, 183.3)));
  return fract(sin(p) * 43758.5453123);
}

float snowLayer(vec2 uv, float scale, float speedMult, float windMult, float flutterAmt, float density, float softEdge, float seed) {
  // Integrate smooth wind + vertical drift so sliders & gusts never teleport flakes
  float effectiveWind = u_wind + u_gust;
  vec2 p = uv * scale;
  p.y += u_fallOffset * speedMult;
  p.x -= u_windOffset * windMult;

  // Mild global flutter
  float layerOut = 0.0;
  vec2 cell = floor(p);
  vec2 local = fract(p) - 0.5;

  // Check current cell + immediate horizontal neighbors to avoid clipping during drift
  for (int ox = -1; ox <= 1; ox++) {
    vec2 nCell = cell + vec2(float(ox), 0.0);
    vec2 rnd = hash22(nCell + seed);

    // Density gate controls how many cells contain active snowflakes
    if (rnd.x > density) continue;

    // Gentle sinusoidal side-to-side tumble per flake
    float phase = rnd.y * 6.2831853 + u_time * (0.9 + rnd.x * 1.4);
    float driftX = sin(phase) * flutterAmt;
    vec2 center = (rnd - 0.5) * 0.68 + vec2(driftX, 0.0);

    vec2 delta = (local - vec2(float(ox), 0.0)) - center;

    // Slight wind-driven motion streak elongation aligned along (+wind, -1) velocity
    float stretch = 1.0 + clamp(abs(effectiveWind) * 1.15, 0.0, 1.45);
    float angle = -atan(effectiveWind * 0.65, 1.0);
    float ca = cos(angle);
    float sa = sin(angle);
    vec2 rotDelta = vec2(delta.x * ca - delta.y * sa, delta.x * sa + delta.y * ca);
    rotDelta.y /= stretch;

    float radius = (0.045 + 0.085 * u_flakeSize) * (0.72 + fract(rnd.x * 17.3) * 0.56);
    float d = length(rotDelta);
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

  float density = clamp(0.16 + u_snowfall * 0.80, 0.0, 0.96);

  // Far misty background snow
  float l1 = snowLayer(aspectUv, 52.0, 0.42, 0.25, 0.07, density * 0.95, 0.35, 11.7) * 0.30;
  float l2 = snowLayer(aspectUv, 32.0, 0.68, 0.48, 0.11, density * 0.85, 0.30, 29.3) * 0.46;
  // Mid crisp tumbling snowflakes
  float l3 = snowLayer(aspectUv, 19.0, 1.05, 0.82, 0.16, density * 0.72, 0.25, 53.1) * 0.68;
  float l4 = snowLayer(aspectUv, 11.5, 1.55, 1.25, 0.20, density * 0.52, 0.18, 77.9) * 0.82;
  // Foreground soft lens bokeh flakes
  float l5 = snowLayer(aspectUv, 5.6, 2.35, 1.85, 0.24, density * 0.24, 0.04, 109.5) * 0.38;

  float alpha = clamp((l1 + l2 + l3 + l4 + l5) * smoothstep(0.0, 0.18, u_snowfall), 0.0, 0.94);
  if (alpha < 0.004) discard;

  // Match ambient outdoor brightness so snow looks natural at dusk/night too
  vec3 flakeColor = mix(vec3(0.68, 0.76, 0.86), vec3(0.97, 0.985, 1.0), clamp(u_ambient * 1.15, 0.25, 1.0));
  outColor = vec4(flakeColor, alpha);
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
  if (width === 1 && height === 1) {
    pixels.set(fill);
  }
  gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, width, height, 0, gl.RGBA, gl.UNSIGNED_BYTE, pixels);
  return tex;
}

export class SnowWindowEngine {
  constructor(canvas, { onFps, onError } = {}) {
    this.canvas = canvas;
    this.onFps = onFps || (() => {});
    this.onError = onError || (() => {});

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

    // Uniform lookups
    this.bgUniforms = this._getUniforms(this.bgProg, ['u_prevBg', 'u_video', 'u_alpha']);
    this.compUniforms = this._getUniforms(this.compProg, [
      'u_video', 'u_bg', 'u_snowTwin', 'u_baseSnap', 'u_paintMask',
      'u_engineMode', 'u_hasTwin', 'u_hasMask',
      'u_resolution', 'u_uvScale', 'u_uvOffset', 'u_texelSize',
      'u_time', 'u_groundSnow', 'u_haze', 'u_frost', 'u_horizon',
      'u_motionCutout', 'u_lightingAdapt', 'u_splitCompare', 'u_splitPos',
    ]);
    this.snowUniforms = this._getUniforms(this.snowProg, [
      'u_resolution', 'u_time', 'u_snowfall', 'u_wind', 'u_windOffset',
      'u_fallOffset', 'u_flakeSize', 'u_gust', 'u_ambient',
      'u_splitCompare', 'u_splitPos',
    ]);

    // Textures & temporal ping-pong FBO (RGBA8 for universal compatibility)
    this.videoTex = createTexture(gl, 1, 1, [30, 36, 46, 255]);
    this.snowTwinTex = createTexture(gl, 1, 1, [220, 228, 240, 255]);
    this.baseSnapTex = createTexture(gl, 1, 1, [120, 130, 140, 255]);
    this.paintMaskTex = createTexture(gl, 1, 1, [0, 0, 0, 0]);

    this.bgWidth = 640;
    this.bgHeight = 360;
    this.bgTex = [
      createTexture(gl, this.bgWidth, this.bgHeight),
      createTexture(gl, this.bgWidth, this.bgHeight),
    ];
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
    this.hasMask = false;
    this.mediaWidth = 1280;
    this.mediaHeight = 720;

    // Animated demo backyard offscreen driver
    this.demoImg = null;
    this.demoCanvas = document.createElement('canvas');
    this.demoCanvas.width = 1280;
    this.demoCanvas.height = 720;
    this.demoCtx = this.demoCanvas.getContext('2d');
    this.ambientEstimate = 0.72;

    // External video/image feeds
    this.webcamVideo = null;
    this.uploadVideo = null;
    this.uploadImage = null;
    this.lastTapoBitmap = null;
    this.pendingTapoBitmap = null;
    this.demoLoaded = false;

    // Render state
    this.state = {
      source: 'demo',
      engineMode: 'twin',
      groundSnow: 0.78,
      snowfall: 0.62,
      wind: 0.32,
      flakeSize: 0.55,
      haze: 0.34,
      frost: 0.28,
      horizon: 0.34,
      motionCutout: 0.65,
      lightingAdapt: 0.75,
      splitCompare: false,
      splitPos: 0.5,
      autoBuildup: false,
      autoBuildupMinutes: 10,
      autoBuildupStartedAt: null,
    };

    // Motion & snowfall integrators
    this.time = 0;
    this.fallOffset = 0;
    this.windOffset = 0;
    this.gustVelocity = 0;
    this.gustTarget = 0;
    this.smoothGround = this.state.groundSnow;

    // FPS tracking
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
    // Universal top-down DOM -> bottom-up WebGL convention so FBOs & media align identically
    gl.pixelStorei(gl.UNPACK_FLIP_Y_WEBGL, 1);
    gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, gl.RGBA, gl.UNSIGNED_BYTE, source);
  }

  async loadDemoAssets(clearUrl = '/assets/demo-clear.jpg', snowUrl = '/assets/demo-snow.jpg') {
    const [clearImg, snowImg] = await Promise.all([
      this._loadImage(clearUrl),
      this._loadImage(snowUrl),
    ]);
    this.demoImg = clearImg;
    this.demoLoaded = true;
    if (this.state.source === 'demo') {
      this.mediaWidth = clearImg.naturalWidth || 1280;
      this.mediaHeight = clearImg.naturalHeight || 720;
      this.demoCanvas.width = this.mediaWidth;
      this.demoCanvas.height = this.mediaHeight;
      this._uploadTextureSource(this.baseSnapTex, clearImg);
      this._uploadTextureSource(this.snowTwinTex, snowImg);
      this.hasTwin = true;
      this.resetBackground();
    }
    return { clearImg, snowImg };
  }

  async loadTwinUrls(snowUrl, baseUrl) {
    const [snowImg, baseImg] = await Promise.all([
      this._loadImage(`${snowUrl}${snowUrl.includes('?') ? '&' : '?'}t=${Date.now()}`),
      baseUrl ? this._loadImage(`${baseUrl}${baseUrl.includes('?') ? '&' : '?'}t=${Date.now()}`).catch(() => null) : Promise.resolve(null),
    ]);
    this._uploadTextureSource(this.snowTwinTex, snowImg);
    if (baseImg) {
      this._uploadTextureSource(this.baseSnapTex, baseImg);
    } else if (this.demoImg) {
      this._uploadTextureSource(this.baseSnapTex, this.demoImg);
    }
    this.hasTwin = true;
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
    if (this.state.source === 'tapo' && this.lastTapoBitmap) return this.lastTapoBitmap;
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

  _renderAnimatedDemo(t) {
    if (!this.demoImg) return false;
    const w = this.demoCanvas.width;
    const h = this.demoCanvas.height;
    const ctx = this.demoCtx;

    ctx.drawImage(this.demoImg, 0, 0, w, h);

    // Subtle drifting overcast cloud shadow band across the lawn & deck
    // Proves live lighting-ratio adaptation on the Snow Twin!
    const sweep = (t * 0.045) % 1.0;
    const cx = (sweep * 1.8 - 0.4) * w;
    const grad = ctx.createRadialGradient(cx, h * 0.52, w * 0.06, cx, h * 0.52, w * 0.46);
    const wave = 0.5 + 0.5 * Math.sin(t * 0.22);
    grad.addColorStop(0, `rgba(18, 28, 42, ${0.06 + wave * 0.07})`);
    grad.addColorStop(1, 'rgba(18, 28, 42, 0)');
    ctx.fillStyle = grad;
    ctx.fillRect(0, 0, w, h);

    // Occasional distant drifting breeze bird silhouette high near treeline (tests live motion cutout!)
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

    // Default fallback: animated demo backyard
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
      const frac = Math.max(0, Math.min(1, (Date.now() - this.state.autoBuildupStartedAt) / durationMs));
      return frac;
    }
    return this.state.groundSnow;
  }

  start() {
    if (this._raf) return;
    this._lastFrameTs = performance.now();
    const tick = (now) => {
      if (this._disposed) return;
      const dt = Math.min(0.1, Math.max(0.001, (now - this._lastFrameTs) * 0.001));
      this._lastFrameTs = now;
      this._render(dt);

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

  _render(dt) {
    const gl = this.gl;
    this.time += dt;

    // Smooth wind gusts (quick rise, silky decay)
    this.gustVelocity += (this.gustTarget - this.gustVelocity) * Math.min(1, dt * 3.8);
    this.gustTarget *= Math.exp(-dt * 1.15);

    const effWind = this.state.wind + this.gustVelocity;
    this.fallOffset += dt * (1.25 + this.state.snowfall * 1.15 + Math.abs(effWind) * 0.55);
    this.windOffset += dt * effWind * 2.1;

    // Smoothly approach target ground snow (for silky sliders & preset jumps)
    const targetGround = this._effectiveGroundSnow();
    this.smoothGround += (targetGround - this.smoothGround) * Math.min(1, dt * 4.5);

    const hasVideo = this._updateVideoTexture(this.time);
    gl.bindVertexArray(this.vao);

    // --- Pass 1: Update temporal background FBO ---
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

      gl.uniform1f(this.bgUniforms.u_alpha, this.bgInitialized ? 0.015 : 1.0);
      gl.drawArrays(gl.TRIANGLES, 0, 3);
      this.bgIdx = nextIdx;
      this.bgInitialized = true;
    }

    // --- Pass 2: Composite ground snow + atmosphere + frost ---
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
    gl.bindTexture(gl.TEXTURE_2D, this.baseSnapTex);
    gl.uniform1i(this.compUniforms.u_baseSnap, 3);

    gl.activeTexture(gl.TEXTURE4);
    gl.bindTexture(gl.TEXTURE_2D, this.paintMaskTex);
    gl.uniform1i(this.compUniforms.u_paintMask, 4);

    gl.uniform1i(this.compUniforms.u_engineMode, this.state.engineMode === 'shader' ? 1 : 0);
    gl.uniform1i(this.compUniforms.u_hasTwin, this.hasTwin ? 1 : 0);
    gl.uniform1i(this.compUniforms.u_hasMask, this.hasMask ? 1 : 0);
    gl.uniform2f(this.compUniforms.u_resolution, this.canvas.width, this.canvas.height);
    gl.uniform2f(this.compUniforms.u_uvScale, scale[0], scale[1]);
    gl.uniform2f(this.compUniforms.u_uvOffset, offset[0], offset[1]);
    gl.uniform2f(this.compUniforms.u_texelSize, 1 / Math.max(1, this.mediaWidth), 1 / Math.max(1, this.mediaHeight));
    gl.uniform1f(this.compUniforms.u_time, this.time);
    gl.uniform1f(this.compUniforms.u_groundSnow, this.smoothGround);
    gl.uniform1f(this.compUniforms.u_haze, this.state.haze);
    gl.uniform1f(this.compUniforms.u_frost, this.state.frost);
    gl.uniform1f(this.compUniforms.u_horizon, this.state.horizon);
    gl.uniform1f(this.compUniforms.u_motionCutout, this.state.motionCutout);
    gl.uniform1f(this.compUniforms.u_lightingAdapt, this.state.lightingAdapt);
    gl.uniform1i(this.compUniforms.u_splitCompare, this.state.splitCompare ? 1 : 0);
    gl.uniform1f(this.compUniforms.u_splitPos, this.state.splitPos);

    gl.drawArrays(gl.TRIANGLES, 0, 3);

    // --- Pass 3: Volumetric Multi-Layer GPU Snowfall ---
    gl.enable(gl.BLEND);
    gl.blendFunc(gl.SRC_ALPHA, gl.ONE_MINUS_SRC_ALPHA);
    gl.useProgram(this.snowProg);

    gl.uniform2f(this.snowUniforms.u_resolution, this.canvas.width, this.canvas.height);
    gl.uniform1f(this.snowUniforms.u_time, this.time);
    gl.uniform1f(this.snowUniforms.u_snowfall, this.state.snowfall);
    gl.uniform1f(this.snowUniforms.u_wind, this.state.wind);
    gl.uniform1f(this.snowUniforms.u_windOffset, this.windOffset);
    gl.uniform1f(this.snowUniforms.u_fallOffset, this.fallOffset);
    gl.uniform1f(this.snowUniforms.u_flakeSize, this.state.flakeSize);
    gl.uniform1f(this.snowUniforms.u_gust, this.gustVelocity);
    gl.uniform1f(this.snowUniforms.u_ambient, this.ambientEstimate);
    gl.uniform1i(this.snowUniforms.u_splitCompare, this.state.splitCompare ? 1 : 0);
    gl.uniform1f(this.snowUniforms.u_splitPos, this.state.splitPos);

    gl.drawArrays(gl.TRIANGLES, 0, 3);
    gl.disable(gl.BLEND);
  }

  dispose() {
    this._disposed = true;
    if (this._raf) cancelAnimationFrame(this._raf);
    window.removeEventListener('resize', this._onResize);
    if (this.webcamVideo) {
      this.webcamVideo.srcObject = null;
    }
    if (this.lastTapoBitmap) {
      try { this.lastTapoBitmap.close(); } catch {}
    }
    if (this.pendingTapoBitmap) {
      try { this.pendingTapoBitmap.close(); } catch {}
    }
  }
}
