'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const {
  DEFAULT_GEMINI_MODELS,
  DEFAULT_OPENAI_MODELS,
  DEPTH_MAP_PROMPT,
  generateDepthMap,
  supportsImageConfig,
  shouldFallback,
  getPrompt,
} = require('../lib/ai-snow');

test('AI Snow model chains prioritize Nano Banana 3 (2K) and GPT Image 2.6 Sunburst', () => {
  assert.equal(DEFAULT_GEMINI_MODELS[0], 'gemini-nano-banana-3');
  assert.ok(DEFAULT_GEMINI_MODELS.includes('gemini-nano-banana-2.1'));
  assert.ok(DEFAULT_GEMINI_MODELS.includes('gemini-2.5-flash-image'));

  assert.equal(DEFAULT_OPENAI_MODELS[0], 'gpt-image-2.6-sunburst');
  assert.ok(DEFAULT_OPENAI_MODELS.includes('gpt-image-2.6-flare'));
});

test('supportsImageConfig skips legacy gemini-2.5 models', () => {
  assert.equal(supportsImageConfig('gemini-nano-banana-3'), true);
  assert.equal(supportsImageConfig('gemini-nano-banana-2.1'), true);
  assert.equal(supportsImageConfig('gemini-2.5-flash-image'), false);
});

test('shouldFallback retries on availability/billing codes but never on invalid auth keys', () => {
  assert.equal(shouldFallback(404, 'Model not found'), true);
  assert.equal(shouldFallback(403, 'Permission denied on model'), true);
  assert.equal(shouldFallback(429, 'Quota exceeded'), true);
  assert.equal(shouldFallback(401, 'Unauthorized'), false);
  assert.equal(shouldFallback(400, 'API key not valid. Please pass a valid API key.'), false);
  assert.equal(shouldFallback(403, 'API_KEY_INVALID'), false);
});

test('Day and Night prompts explicitly cover roofs/houses and trees without OLED jargon', () => {
  for (const tod of ['day', 'night']) {
    for (const intensity of ['cozy', 'deep']) {
      const p = getPrompt(intensity, tod).toLowerCase();
      assert.ok(p.includes('house') && p.includes('roof'), `Expected house/roof in ${tod}/${intensity}`);
      assert.ok(p.includes('tree') && p.includes('branch'), `Expected tree/branch in ${tod}/${intensity}`);
      assert.equal(p.includes('oled'), false, `Did not expect OLED jargon in ${tod}/${intensity}`);
      if (tod === 'night') {
        assert.ok(p.includes('night sky') && p.includes('dark'), `Expected dark night sky in night/${intensity}`);
        assert.equal(p.includes('luminous overcast'), false, `Did not expect luminous overcast in night/${intensity}`);
      }
    }
  }
});

test('DEPTH_MAP_PROMPT specifies grayscale foreground-white depth map and generateDepthMap is exported', () => {
  const dp = DEPTH_MAP_PROMPT.toLowerCase();
  assert.ok(dp.includes('grayscale') && dp.includes('depth map'), 'Expected grayscale depth map guidance');
  assert.ok(dp.includes('#ffffff') || dp.includes('pure white'), 'Expected white foreground mapping');
  assert.ok(dp.includes('#000000') && dp.includes('cloud'), 'Expected flat black clouds (#000000) guidance');
  assert.equal(typeof generateDepthMap, 'function');
});
