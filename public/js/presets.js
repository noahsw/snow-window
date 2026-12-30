// Shared weather presets and labels for Studio, TV, and Phone Remote

export const PRESETS = {
  flurries: {
    id: 'flurries',
    label: 'Light Flurries',
    short: 'Flurries',
    desc: 'A quiet dusting with lazy drifting flakes',
    patch: {
      preset: 'flurries',
      groundSnow: 0.34,
      snowfall: 0.28,
      wind: 0.12,
      flakeSize: 0.42,
      haze: 0.16,
      frost: 0.08,
      autoBuildup: false,
      autoBuildupStartedAt: null,
    },
  },
  cozy: {
    id: 'cozy',
    label: 'Cozy Snow',
    short: 'Cozy',
    desc: 'Soft blankets of snow and warm window frost',
    patch: {
      preset: 'cozy',
      groundSnow: 0.78,
      snowfall: 0.62,
      wind: 0.32,
      flakeSize: 0.55,
      haze: 0.34,
      frost: 0.28,
      autoBuildup: false,
      autoBuildupStartedAt: null,
    },
  },
  storm: {
    id: 'storm',
    label: 'Heavy Drift',
    short: 'Storm',
    desc: 'Deep winter squall with brisk crosswinds',
    patch: {
      preset: 'storm',
      groundSnow: 0.96,
      snowfall: 0.94,
      wind: 0.82,
      flakeSize: 0.74,
      haze: 0.56,
      frost: 0.52,
      autoBuildup: false,
      autoBuildupStartedAt: null,
    },
  },
  buildup: {
    id: 'buildup',
    label: 'Blizzard Buildup',
    short: 'Buildup',
    desc: 'Gradually transforms bare ground into deep snow',
    patch: {
      preset: 'buildup',
      groundSnow: 0.02,
      snowfall: 0.78,
      wind: 0.48,
      flakeSize: 0.6,
      haze: 0.42,
      frost: 0.18,
      autoBuildup: true,
      autoBuildupStartedAt: Date.now(),
    },
  },
  morning: {
    id: 'morning',
    label: 'Morning After',
    short: 'Morning',
    desc: 'Crisp untouched snow under hushed stillness',
    patch: {
      preset: 'morning',
      groundSnow: 1.0,
      snowfall: 0.12,
      wind: 0.02,
      flakeSize: 0.36,
      haze: 0.2,
      frost: 0.38,
      autoBuildup: false,
      autoBuildupStartedAt: null,
    },
  },
};

export const PRESET_LIST = [
  PRESETS.flurries,
  PRESETS.cozy,
  PRESETS.storm,
  PRESETS.buildup,
  PRESETS.morning,
];

export const AI_SNOW_PROMPT =
  'Exact pixel-aligned winter transformation of the attached photo from the identical camera angle, lens, and object positions. Heavily blanket every visible house roof, pitched roofline, gable, eaves, porch roof, chimney cap, window ledge/sill, shed roof, fence top, deck railing, lawn, and walkway in cozy, thick, softly drifted white snow with cool slate-blue shadows. Load every tree canopy, evergreen bough, shrub, hedge, and tree branch with generous clings of natural white snow. Keep every structure, window, tree trunk, and object in its exact original pixel position. Soft overcast winter daylight. Do NOT draw falling snowflakes in the air, no text, no timestamps, no watermarks.';
