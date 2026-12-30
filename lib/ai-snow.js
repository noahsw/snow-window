'use strict';

const { detectProvider, scrubSecrets } = require('./secrets');

const PROMPTS = {
  light:
    'Exact pixel-aligned winter transformation of the attached photo from the identical camera angle, lens, and object positions. Add a light, fresh dusting of natural white snow across the lawn, walkway, deck railing tops, roof surfaces, fence tops, and upper tree branches, letting bits of grass and dark wood still peek through. Keep all structures, sky, and camera framing identical. Cool soft overcast winter lighting. Do NOT draw falling snowflakes in the air, no text, no timestamps, no watermarks.',
  cozy:
    'Exact pixel-aligned winter transformation of the attached photo from the identical camera angle, lens, and object positions. Cover the ground, lawn, walkway, deck railing tops, fence top edge, roofs, and tree branches in cozy, natural, softly drifted white snow with cool slate-blue shadows. Keep every structure, window, tree trunk, and object in its exact original pixel position. Soft overcast winter daylight. Do NOT draw falling snowflakes in the air, no text, no timestamps, no watermarks.',
  deep:
    'Exact pixel-aligned winter transformation of the attached photo from the identical camera angle, lens, and object positions. Cover the ground, lawn, walkway, patio, deck railings, fence top, roofs, evergreens, and tree branches in thick, deep, freshly drifted winter snow several inches deep with natural pillowy curves and cool slate-blue shadows. Keep every structure, fence post, wall, and camera position pixel-aligned. Soft overcast winter sky. Do NOT draw falling snowflakes in the air, no text, no timestamps, no watermarks.',
};

const NIGHT_PROMPTS = {
  light:
    'Exact pixel-aligned nighttime winter transformation of the attached photo from the identical camera angle, lens, and object positions. Add a light dusting of snow on the ground, walkway, deck railings, fence tops, roofs, and upper branches. Transform the lighting to serene winter night: deep twilight-blue overcast night sky, subtle warm golden porch light glow near structures, soft warm lit neighboring windows if visible, and cool moonlit slate-blue shadows. Realistic low-light photography with rich dark blacks. Do NOT draw falling snowflakes in the air, no text, no timestamps, no watermarks.',
  cozy:
    'Exact pixel-aligned nighttime winter transformation of the attached photo from the identical camera angle, lens, and object positions. Cover the ground, lawn, walkway, deck railing tops, fence top edge, roofs, and tree branches in cozy drifted snow under serene winter night lighting: deep twilight-blue night sky, subtle warm golden amber porch light spilling onto nearby snow and railings, soft warm lit windows in neighboring buildings if visible, and cool moonlit slate-blue shadows across the yard. Realistic low-light photography with rich OLED blacks. Do NOT draw falling snowflakes in the air, no text, no timestamps, no watermarks.',
  deep:
    'Exact pixel-aligned nighttime winter transformation of the attached photo from the identical camera angle, lens, and object positions. Cover the ground, lawn, walkway, deck railings, fence top, roofs, evergreens, and branches in thick, deep freshly drifted snow under serene winter night lighting: deep dark twilight-blue sky, warm golden amber porch light spilling across deep snowy contours, subtle warm lit neighboring windows if visible, and cool moonlit slate-blue shadows. Realistic low-light photography with rich dark blacks. Do NOT draw falling snowflakes in the air, no text, no timestamps, no watermarks.',
};

function getPrompt(intensity = 'cozy', timeOfDay = 'day') {
  const bank = timeOfDay === 'night' ? NIGHT_PROMPTS : PROMPTS;
  return bank[intensity] || bank.cozy;
}

async function generateWithGemini({ imageBuffer, mimeType, prompt, apiKey, model }) {
  const chosenModel = String(model || process.env.GEMINI_IMAGE_MODEL || 'gemini-2.5-flash-image').trim();
  const endpoint = `https://generativelanguage.googleapis.com/v1beta/models/${encodeURIComponent(chosenModel)}:generateContent`;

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
      generationConfig: {
        responseModalities: ['IMAGE', 'TEXT'],
      },
    }),
  });

  const payload = await res.json().catch(() => ({}));
  if (!res.ok) {
    const apiMsg = scrubSecrets(payload?.error?.message || `HTTP ${res.status}`);
    throw new Error(`Gemini image generation failed: ${apiMsg}`);
  }

  const parts = payload?.candidates?.[0]?.content?.parts || [];
  const imgPart = parts.find((p) => (p.inlineData && p.inlineData.data) || (p.inline_data && p.inline_data.data));
  if (!imgPart) {
    throw new Error('Gemini did not return an image. Check model availability or try the free manual Snow Twin drop-in.');
  }

  const dataObj = imgPart.inlineData || imgPart.inline_data;
  const outMime = dataObj.mimeType || dataObj.mime_type || 'image/png';
  return { buffer: Buffer.from(dataObj.data, 'base64'), mimeType: outMime, provider: 'gemini' };
}

async function generateWithOpenAI({ imageBuffer, mimeType, prompt, apiKey, model }) {
  const chosenModel = String(model || process.env.OPENAI_IMAGE_MODEL || 'gpt-image-1').trim();
  const form = new FormData();
  const ext = mimeType === 'image/png' ? 'png' : mimeType === 'image/webp' ? 'webp' : 'jpg';
  form.append('model', chosenModel);
  form.append('prompt', prompt);
  form.append('size', '1536x1024');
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
    throw new Error(`OpenAI image generation failed: ${apiMsg}`);
  }

  const first = payload?.data?.[0];
  if (first?.b64_json) {
    return { buffer: Buffer.from(first.b64_json, 'base64'), mimeType: 'image/png', provider: 'openai' };
  }
  if (first?.url) {
    const imgRes = await fetch(first.url);
    if (!imgRes.ok) throw new Error(`Failed to fetch generated image (${imgRes.status}).`);
    const outMime = imgRes.headers.get('content-type') || 'image/png';
    return { buffer: Buffer.from(await imgRes.arrayBuffer()), mimeType: outMime, provider: 'openai' };
  }
  throw new Error('OpenAI did not return an image. Check model access or try the free manual Snow Twin drop-in.');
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
      return await generateWithOpenAI({ imageBuffer, mimeType, prompt, apiKey: key, model });
    }
    return await generateWithGemini({ imageBuffer, mimeType, prompt, apiKey: key, model });
  } catch (err) {
    throw new Error(scrubSecrets(err.message || 'Image generation failed.'));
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

module.exports = { generateSnowTwin, validateApiKey, PROMPTS, NIGHT_PROMPTS, getPrompt };
