'use strict';

const { detectProvider, scrubSecrets } = require('./secrets');

const DEFAULT_GEMINI_MODELS = ['gemini-nano-banana-3', 'gemini-nano-banana-2.1', 'gemini-2.5-flash-image'];
const DEFAULT_OPENAI_MODELS = ['gpt-image-2.6-sunburst', 'gpt-image-2.6-flare'];

function supportsImageConfig(model) {
  return !String(model || '').startsWith('gemini-2.5');
}

function isAuthError(status, message) {
  if (status === 401) return true;
  const lower = String(message || '').toLowerCase();
  return (
    lower.includes('api_key_invalid') ||
    lower.includes('api key not valid') ||
    lower.includes('invalid api key') ||
    lower.includes('incorrect api key')
  );
}

function shouldFallback(status, message) {
  if (isAuthError(status, message)) return false;
  return [400, 403, 404, 429, 500, 503].includes(Number(status));
}

const PROMPTS = {
  light:
    'Exact pixel-aligned winter transformation of the attached photo from the identical camera angle, lens, and object positions. Add a fresh, clearly visible dusting of white snow across every visible house roof, pitched roofline, gable, eaves, porch roof, chimney cap, window ledge/sill, shed roof, fence top, deck railing, lawn, and walkway, as well as upper tree canopies, evergreen boughs, shrubs, and tree branches, letting bits of dark wood, shingles, and grass peek through. Keep every structure, window, tree trunk, and object in its exact original pixel position. Cool soft overcast winter daylight. Do NOT draw falling snowflakes in the air, no text, no timestamps, no watermarks.',
  cozy:
    'Exact pixel-aligned winter transformation of the attached photo from the identical camera angle, lens, and object positions. Heavily blanket every visible house roof, pitched roofline, gable, eaves, porch roof, chimney cap, window ledge/sill, shed roof, fence top, deck railing, lawn, and walkway in cozy, thick, softly drifted white snow with cool slate-blue shadows. Load every tree canopy, evergreen bough, shrub, hedge, and tree branch with generous clings of natural white snow. Keep every structure, window, tree trunk, and object in its exact original pixel position. Soft overcast winter daylight. Do NOT draw falling snowflakes in the air, no text, no timestamps, no watermarks.',
  deep:
    'Exact pixel-aligned winter transformation of the attached photo from the identical camera angle, lens, and object positions. Bury every visible house roof, pitched roofline, gable, eaves, porch roof, chimney cap, window ledge/sill, shed roof, patio, deck railing, fence top, lawn, and walkway under thick, deep, pillowy drifts of fresh white winter snow several inches deep with cool slate-blue shadows. Weigh down every tree canopy, evergreen bough, shrub, hedge, and tree branch with heavy, thick caps of freshly fallen snow. Keep every structure, window, fence post, wall, tree trunk, and camera position strictly pixel-aligned. Soft overcast winter sky. Do NOT draw falling snowflakes in the air, no text, no timestamps, no watermarks.',
};

const NIGHT_PROMPTS = {
  light:
    'Exact pixel-aligned nighttime winter transformation of the attached photo from the identical camera angle, lens, and object positions. Keep the open night sky strictly dark (deep midnight black/dark navy matching a true late-night sky — NEVER bright daytime or bright white overcast clouds) and keep unlit asphalt naturally dark. Add a clearly visible dusting of crisp moonlight-caught white snow across every visible house roof, pitched roofline, gable, eaves, porch roof, chimney cap, window ledge/sill, shed roof, fence top, deck railing, lawn, walkway, and across every tree canopy, evergreen bough, shrub, and tree branch. Let subtle winter moonlight catch the pale silvery-blue snow on rooftops and trees with gentle warm golden amber porch light or streetlamp reflections nearby and soft warm lit neighboring windows if visible. Realistic dark low-light winter photography. Do NOT draw falling snowflakes in the air, no text, no timestamps, no watermarks.',
  cozy:
    'Exact pixel-aligned nighttime winter transformation of the attached photo from the identical camera angle, lens, and object positions. Keep the open night sky strictly dark (deep midnight black/dark navy matching a true late-night sky — NEVER bright daytime or bright white overcast clouds) and keep unlit asphalt naturally dark. Even where the source frame is dark, thickly blanket every visible house roof, pitched roofline, gable, eaves, porch roof, chimney cap, window ledge/sill, shed roof, fence top, deck railing, lawn, and walkway in cozy drifted snow, and load every tree canopy, evergreen bough, shrub, hedge, and tree branch with generous visible white snow. Let subtle cool winter moonlight illuminate the snow-covered roofs, houses, and trees as crisp silvery-white and slate-blue snow (while the night sky above stays genuinely dark), accented by gentle warm amber porch light and streetlamp glow spilling onto nearby snow and soft warm lit windows if visible. Realistic dark low-light winter photography. Do NOT draw falling snowflakes in the air, no text, no timestamps, no watermarks.',
  deep:
    'Exact pixel-aligned nighttime winter transformation of the attached photo from the identical camera angle, lens, and object positions. Keep the open night sky strictly dark (deep midnight black/dark navy matching a true late-night sky — NEVER bright daytime or bright white overcast clouds) and keep unlit asphalt naturally dark. Even where the source frame is very dark, bury every visible house roof, pitched roofline, gable, eaves, porch roof, chimney cap, window ledge/sill, shed roof, patio, deck railing, fence top, lawn, and walkway under thick, deep, pillowy drifts of fresh winter snow, and weigh down every tree canopy, evergreen bough, shrub, hedge, and tree branch with heavy caps of freshly fallen snow. Let cool winter moonlight catch every snow-covered roofline, house, evergreen, and tree in crisp silvery-white and slate-blue snow while the night sky above remains deep dark midnight, with warm golden amber porch light and streetlamp reflections across snowy contours and soft warm lit windows if visible. Realistic dark low-light winter photography. Do NOT draw falling snowflakes in the air, no text, no timestamps, no watermarks.',
};

const DEPTH_MAP_PROMPT =
  'Generate a pixel-aligned grayscale relative depth map aligned 1:1 with every pixel of this photo. Encode closeness to the camera strictly as smooth linear brightness: pure white (#FFFFFF) for the closest foreground objects nearest the camera (porch railings, nearby pillars, overhangs, closest trees), smooth mid-gray (#999999 to #555555) for middle-distance yard, driveway, fences, shrubs, and nearby houses, clearly distinct dark-mid gray (#383838 to #242424) for distant houses and distant trees, and flat solid pure black (#000000) for ALL open sky, clouds, haze, and skyglow with zero cloud shapes. Strip away ALL original colors, textures, lighting, shadows, and window reflections — output ONLY a clean, smooth, anti-aliased grayscale depth map where brighter is closer and darker is farther. No text, no borders, no watermarks.';

function getPrompt(intensity = 'cozy', timeOfDay = 'day') {
  const bank = timeOfDay === 'night' ? NIGHT_PROMPTS : PROMPTS;
  return bank[intensity] || bank.cozy;
}

async function generateWithGemini({ imageBuffer, mimeType, prompt, apiKey, model, imageSize = '2K' }) {
  const explicit = String(model || process.env.GEMINI_IMAGE_MODEL || '').trim();
  const candidates = explicit ? [explicit] : DEFAULT_GEMINI_MODELS;
  let lastError = 'Gemini image generation failed.';

  for (let i = 0; i < candidates.length; i += 1) {
    const chosenModel = candidates[i];
    const endpoint = `https://generativelanguage.googleapis.com/v1beta/models/${encodeURIComponent(chosenModel)}:generateContent`;

    const generationConfig = {
      responseModalities: ['IMAGE', 'TEXT'],
    };
    if (supportsImageConfig(chosenModel)) {
      generationConfig.imageConfig = {
        aspectRatio: '16:9',
        imageSize,
      };
    }

    const res = await fetch(endpoint, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'x-goog-api-key': apiKey,
      },
      body: JSON.stringify({
        contents: [
          {
            parts: [
              { text: prompt },
              {
                inline_data: {
                  mime_type: mimeType,
                  data: imageBuffer.toString('base64'),
                },
              },
            ],
          },
        ],
        generationConfig,
      }),
    });

    const payload = await res.json().catch(() => ({}));
    if (!res.ok) {
      const apiMsg = scrubSecrets(payload?.error?.message || `HTTP ${res.status}`);
      lastError = `Gemini image generation failed (${chosenModel}): ${apiMsg}`;
      if (i < candidates.length - 1 && shouldFallback(res.status, apiMsg)) {
        continue;
      }
      throw new Error(lastError);
    }

    const parts = payload?.candidates?.[0]?.content?.parts || [];
    const imgPart = parts.find((p) => (p.inlineData && p.inlineData.data) || (p.inline_data && p.inline_data.data));
    if (imgPart) {
      const dataObj = imgPart.inlineData || imgPart.inline_data;
      const outMime = dataObj.mimeType || dataObj.mime_type || 'image/png';
      return { buffer: Buffer.from(dataObj.data, 'base64'), mimeType: outMime, provider: 'gemini', model: chosenModel };
    }
    lastError = `Gemini (${chosenModel}) did not return an image. Check model availability or try the free manual Snow Twin drop-in.`;
  }

  throw new Error(lastError);
}

async function generateWithOpenAI({ imageBuffer, mimeType, prompt, apiKey, model, quality = 'high' }) {
  const explicit = String(model || process.env.OPENAI_IMAGE_MODEL || '').trim();
  const candidates = explicit ? [explicit] : DEFAULT_OPENAI_MODELS;
  const ext = mimeType === 'image/png' ? 'png' : mimeType === 'image/webp' ? 'webp' : 'jpg';
  let lastError = 'OpenAI image generation failed.';

  for (let i = 0; i < candidates.length; i += 1) {
    const chosenModel = candidates[i];
    const form = new FormData();
    form.append('model', chosenModel);
    form.append('prompt', prompt);
    form.append('size', '1536x1024');
    form.append('quality', quality);
    form.append('image', new Blob([imageBuffer], { type: mimeType }), `snapshot.${ext}`);

    const res = await fetch('https://api.openai.com/v1/images/edits', {
      method: 'POST',
      headers: {
        Authorization: `Bearer ${apiKey}`,
      },
      body: form,
    });

    const payload = await res.json().catch(() => ({}));
    if (!res.ok) {
      const apiMsg = scrubSecrets(payload?.error?.message || `HTTP ${res.status}`);
      lastError = `OpenAI image generation failed (${chosenModel}): ${apiMsg}`;
      if (i < candidates.length - 1 && shouldFallback(res.status, apiMsg)) {
        continue;
      }
      throw new Error(lastError);
    }

    const first = payload?.data?.[0];
    if (first?.b64_json) {
      return { buffer: Buffer.from(first.b64_json, 'base64'), mimeType: 'image/png', provider: 'openai', model: chosenModel };
    }
    if (first?.url) {
      const imgRes = await fetch(first.url);
      if (!imgRes.ok) throw new Error(`Failed to fetch generated image (${imgRes.status}).`);
      const outMime = imgRes.headers.get('content-type') || 'image/png';
      return { buffer: Buffer.from(await imgRes.arrayBuffer()), mimeType: outMime, provider: 'openai', model: chosenModel };
    }
    lastError = `OpenAI (${chosenModel}) did not return an image. Check model access or try the free manual Snow Twin drop-in.`;
  }

  throw new Error(lastError);
}

async function generateSnowTwin({
  imageBuffer,
  mimeType = 'image/jpeg',
  intensity = 'cozy',
  timeOfDay = 'day',
  apiKey,
  provider = 'auto',
  model,
}) {
  const detected = detectProvider(apiKey);
  const chosenProvider =
    provider && provider !== 'auto'
      ? String(provider).toLowerCase().trim()
      : detected || (process.env.GEMINI_API_KEY ? 'gemini' : process.env.OPENAI_API_KEY ? 'openai' : 'gemini');

  const key = String(
    apiKey || (chosenProvider === 'openai' ? process.env.OPENAI_API_KEY : process.env.GEMINI_API_KEY) || ''
  ).trim();

  if (!key) {
    throw new Error('Missing API key. Paste a Gemini or OpenAI key in the Snow Twin Wizard, run "npm run setup", or use the free manual mode.');
  }

  const prompt = getPrompt(intensity, timeOfDay);
  try {
    if (chosenProvider === 'openai') {
      return await generateWithOpenAI({ imageBuffer, mimeType, prompt, apiKey: key, model, quality: 'high' });
    }
    return await generateWithGemini({ imageBuffer, mimeType, prompt, apiKey: key, model, imageSize: '2K' });
  } catch (err) {
    throw new Error(scrubSecrets(err.message || 'Image generation failed.'));
  }
}

async function generateDepthMap({
  imageBuffer,
  mimeType = 'image/jpeg',
  apiKey,
  provider = 'auto',
  model,
}) {
  const detected = detectProvider(apiKey);
  const chosenProvider =
    provider && provider !== 'auto'
      ? String(provider).toLowerCase().trim()
      : detected || (process.env.GEMINI_API_KEY ? 'gemini' : process.env.OPENAI_API_KEY ? 'openai' : 'gemini');

  const key = String(
    apiKey || (chosenProvider === 'openai' ? process.env.OPENAI_API_KEY : process.env.GEMINI_API_KEY) || ''
  ).trim();

  if (!key) {
    throw new Error('Missing API key. Paste a Gemini or OpenAI key first, or run "npm run setup".');
  }

  try {
    if (chosenProvider === 'openai') {
      return await generateWithOpenAI({ imageBuffer, mimeType, prompt: DEPTH_MAP_PROMPT, apiKey: key, model, quality: 'medium' });
    }
    return await generateWithGemini({ imageBuffer, mimeType, prompt: DEPTH_MAP_PROMPT, apiKey: key, model, imageSize: '1K' });
  } catch (err) {
    throw new Error(scrubSecrets(err.message || 'Depth map generation failed.'));
  }
}

async function validateApiKey({ provider, apiKey }) {
  const key = String(apiKey || '').trim();
  const detected = detectProvider(key);
  const chosen = provider && provider !== 'auto' ? String(provider).toLowerCase().trim() : detected;

  if (!key || !chosen || (chosen !== 'gemini' && chosen !== 'openai')) {
    throw new Error('Unrecognized API key format. Expected a Google Gemini key (AIza...) or OpenAI key (sk-...).');
  }

  try {
    if (chosen === 'gemini') {
      const res = await fetch('https://generativelanguage.googleapis.com/v1beta/models?pageSize=1', {
        headers: { 'x-goog-api-key': key },
      });
      if (!res.ok) {
        const body = await res.json().catch(() => ({}));
        throw new Error(scrubSecrets(body?.error?.message || `Gemini rejected the key (HTTP ${res.status})`));
      }
      return { ok: true, provider: 'gemini' };
    }

    const res = await fetch('https://api.openai.com/v1/models?limit=1', {
      headers: { Authorization: `Bearer ${key}` },
    });
    if (!res.ok) {
      const body = await res.json().catch(() => ({}));
      throw new Error(scrubSecrets(body?.error?.message || `OpenAI rejected the key (HTTP ${res.status})`));
    }
    return { ok: true, provider: 'openai' };
  } catch (err) {
    throw new Error(scrubSecrets(err.message || 'Key validation failed.'));
  }
}

module.exports = {
  generateSnowTwin,
  generateDepthMap,
  validateApiKey,
  PROMPTS,
  NIGHT_PROMPTS,
  DEPTH_MAP_PROMPT,
  getPrompt,
  DEFAULT_GEMINI_MODELS,
  DEFAULT_OPENAI_MODELS,
  supportsImageConfig,
  isAuthError,
  shouldFallback,
};
