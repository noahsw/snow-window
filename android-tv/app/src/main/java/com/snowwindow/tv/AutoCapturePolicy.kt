package com.snowwindow.tv

/**
 * Budget-safe policy for optional automatic Day/Night Snow Twin capture.
 * Hard-capped to 2 total auto-generated images (at most 1 Day + 1 Night) so it can never run up an AI bill.
 */
object AutoCapturePolicy {
    const val MAX_AUTO_CAPTURES = 2
    const val STEADY_HOLD_MS = 5 * 60_000L       // 5 continuous minutes of steady lighting
    const val ATTEMPT_COOLDOWN_MS = 30 * 60_000L // 30 minutes between auto attempts
    const val DAY_LUMA_THRESHOLD = 0.44f
    const val NIGHT_LUMA_THRESHOLD = 0.24f

    data class StabilityState(
        val steadySlot: String? = null,
        val steadySinceMs: Long = 0L,
        val lastAttemptMs: Long = 0L,
    )

    data class Decision(
        val targetSlot: String?,
        val nextState: StabilityState,
    )

    fun classifyLuma(luma: Float): String? = when {
        luma >= DAY_LUMA_THRESHOLD -> "day"
        luma <= NIGHT_LUMA_THRESHOLD -> "night"
        else -> null // Dusk/transition band: wait for lighting to settle
    }

    fun resolveSlot(requested: String?, ambientLuma: Float): String = when (requested?.lowercase()) {
        "day" -> "day"
        "night" -> "night"
        else -> if (ambientLuma < 0.30f) "night" else "day"
    }

    fun computeEffectiveAmbientLuma(
        rgba: ByteArray,
        width: Int,
        height: Int,
        bottomUp: Boolean = true,
    ): Float {
        if (width <= 0 || height <= 0 || rgba.size < width * height * 4) return 0.5f
        val skyRows = if (bottomUp) ((height * 7) / 10) until height else 0 until ((height * 3) / 10)
        val skySamples = FloatArray(skyRows.count() * width)
        var skyCount = 0
        var lumSum = 0.0
        for (y in 0 until height) {
            val inSky = y in skyRows
            val rowOff = y * width * 4
            for (x in 0 until width) {
                val p = rowOff + x * 4
                val r = rgba[p].toInt() and 0xFF
                val g = rgba[p + 1].toInt() and 0xFF
                val b = rgba[p + 2].toInt() and 0xFF
                val lum = ((r * 0.299 + g * 0.587 + b * 0.114) / 255.0).toFloat()
                lumSum += lum
                if (inSky && skyCount < skySamples.size) {
                    skySamples[skyCount++] = lum
                }
            }
        }
        val fullLuma = (lumSum / (width * height)).toFloat()
        if (skyCount == 0) return fullLuma
        skySamples.sort(0, skyCount)
        val skyMedian = skySamples[skyCount / 2]
        return if (fullLuma < 0.48f && skyMedian < 0.24f) {
            minOf(fullLuma, fullLuma * 0.38f + skyMedian * 0.62f)
        } else {
            fullLuma
        }
    }

    fun evaluate(
        enabled: Boolean,
        cameraLive: Boolean,
        hasApiKey: Boolean,
        hasDayTwin: Boolean,
        hasNightTwin: Boolean,
        autoCaptureCount: Int,
        ambientLuma: Float,
        nowMs: Long,
        prev: StabilityState,
    ): Decision {
        if (!enabled || !cameraLive || !hasApiKey) {
            return Decision(null, prev.copy(steadySlot = null, steadySinceMs = 0L))
        }
        if (hasDayTwin && hasNightTwin) {
            return Decision(null, prev.copy(steadySlot = null, steadySinceMs = 0L))
        }
        if (autoCaptureCount >= MAX_AUTO_CAPTURES) {
            return Decision(null, prev.copy(steadySlot = null, steadySinceMs = 0L))
        }

        val currentSlot = classifyLuma(ambientLuma)
            ?: return Decision(null, prev.copy(steadySlot = null, steadySinceMs = 0L))

        // Already have a twin for the current lighting condition
        val slotMissing = (currentSlot == "day" && !hasDayTwin) || (currentSlot == "night" && !hasNightTwin)
        if (!slotMissing) {
            return Decision(null, prev.copy(steadySlot = currentSlot, steadySinceMs = nowMs))
        }

        val nextSince = if (prev.steadySlot == currentSlot && prev.steadySinceMs > 0L) prev.steadySinceMs else nowMs
        val heldLongEnough = (nowMs - nextSince) >= STEADY_HOLD_MS
        val cooldownDone = prev.lastAttemptMs == 0L || (nowMs - prev.lastAttemptMs) >= ATTEMPT_COOLDOWN_MS

        return if (heldLongEnough && cooldownDone) {
            Decision(currentSlot, StabilityState(steadySlot = currentSlot, steadySinceMs = nowMs, lastAttemptMs = nowMs))
        } else {
            Decision(null, prev.copy(steadySlot = currentSlot, steadySinceMs = nextSince))
        }
    }
}
