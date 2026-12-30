package com.snowwindow.tv

import kotlin.math.PI
import kotlin.math.sin

/**
 * Snowfall that drifts between lighter and heavier, like real weather. It never goes above the amount the owner chose,
 * and it changes nothing else in the picture.
 */
object DynamicSnowfall {
    const val LIGHTEST = 0.35f

    // Two rhythms that rarely line up, so the pattern does not feel repeated
    private const val SHORT_MINUTES = 24.0
    private const val LONG_MINUTES = 61.0

    /** Share of the chosen snowfall to show at this moment, from [LIGHTEST] to 1. */
    fun share(nowMs: Long): Float {
        val minutes = nowMs / 60_000.0
        val wave = 0.6 * sin(2 * PI * minutes / SHORT_MINUTES) + 0.4 * sin(2 * PI * minutes / LONG_MINUTES)
        return (LIGHTEST + (1 - LIGHTEST) * (wave + 1) / 2).toFloat()
    }
}
