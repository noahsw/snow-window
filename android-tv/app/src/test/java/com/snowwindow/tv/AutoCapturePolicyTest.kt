package com.snowwindow.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AutoCapturePolicyTest {
    @Test
    fun `disabled or missing prerequisites never trigger`() {
        val base = AutoCapturePolicy.StabilityState()
        val disabled = AutoCapturePolicy.evaluate(
            enabled = false,
            isLiveTapo = true,
            hasApiKey = true,
            hasDayTwin = false,
            hasNightTwin = false,
            autoCaptureCount = 0,
            ambientLuma = 0.7f,
            nowMs = 600_000L,
            prev = base,
        )
        assertNull(disabled.targetSlot)

        val noKey = AutoCapturePolicy.evaluate(
            enabled = true,
            isLiveTapo = true,
            hasApiKey = false,
            hasDayTwin = false,
            hasNightTwin = false,
            autoCaptureCount = 0,
            ambientLuma = 0.7f,
            nowMs = 600_000L,
            prev = base,
        )
        assertNull(noKey.targetSlot)
    }

    @Test
    fun `steady lighting triggers only after five continuous minutes`() {
        val t0 = 1_000_000L
        val first = AutoCapturePolicy.evaluate(
            enabled = true,
            isLiveTapo = true,
            hasApiKey = true,
            hasDayTwin = false,
            hasNightTwin = false,
            autoCaptureCount = 0,
            ambientLuma = 0.65f,
            nowMs = t0,
            prev = AutoCapturePolicy.StabilityState(),
        )
        assertNull(first.targetSlot)

        val tooSoon = AutoCapturePolicy.evaluate(
            enabled = true,
            isLiveTapo = true,
            hasApiKey = true,
            hasDayTwin = false,
            hasNightTwin = false,
            autoCaptureCount = 0,
            ambientLuma = 0.62f,
            nowMs = t0 + AutoCapturePolicy.STEADY_HOLD_MS - 1_000L,
            prev = first.nextState,
        )
        assertNull(tooSoon.targetSlot)

        val ready = AutoCapturePolicy.evaluate(
            enabled = true,
            isLiveTapo = true,
            hasApiKey = true,
            hasDayTwin = false,
            hasNightTwin = false,
            autoCaptureCount = 0,
            ambientLuma = 0.62f,
            nowMs = t0 + AutoCapturePolicy.STEADY_HOLD_MS,
            prev = tooSoon.nextState,
        )
        assertEquals("day", ready.targetSlot)
    }

    @Test
    fun `night slot respects cooldown lifetime cap and stops when both exist`() {
        val t0 = 2_000_000L
        val startNight = AutoCapturePolicy.evaluate(
            enabled = true,
            isLiveTapo = true,
            hasApiKey = true,
            hasDayTwin = true,
            hasNightTwin = false,
            autoCaptureCount = 1,
            ambientLuma = 0.14f,
            nowMs = t0,
            prev = AutoCapturePolicy.StabilityState(lastAttemptMs = t0 - 5 * 60_000L),
        )
        assertNull(startNight.targetSlot)

        val duringCooldown = AutoCapturePolicy.evaluate(
            enabled = true,
            isLiveTapo = true,
            hasApiKey = true,
            hasDayTwin = true,
            hasNightTwin = false,
            autoCaptureCount = 1,
            ambientLuma = 0.12f,
            nowMs = t0 + AutoCapturePolicy.STEADY_HOLD_MS,
            prev = startNight.nextState,
        )
        assertNull(duringCooldown.targetSlot)

        val afterCooldown = AutoCapturePolicy.evaluate(
            enabled = true,
            isLiveTapo = true,
            hasApiKey = true,
            hasDayTwin = true,
            hasNightTwin = false,
            autoCaptureCount = 1,
            ambientLuma = 0.12f,
            nowMs = t0 + AutoCapturePolicy.ATTEMPT_COOLDOWN_MS,
            prev = duringCooldown.nextState,
        )
        assertEquals("night", afterCooldown.targetSlot)

        val capped = AutoCapturePolicy.evaluate(
            enabled = true,
            isLiveTapo = true,
            hasApiKey = true,
            hasDayTwin = false,
            hasNightTwin = false,
            autoCaptureCount = AutoCapturePolicy.MAX_AUTO_CAPTURES,
            ambientLuma = 0.7f,
            nowMs = t0 + 99 * 60_000L,
            prev = AutoCapturePolicy.StabilityState(),
        )
        assertNull(capped.targetSlot)

        val bothExist = AutoCapturePolicy.evaluate(
            enabled = true,
            isLiveTapo = true,
            hasApiKey = true,
            hasDayTwin = true,
            hasNightTwin = true,
            autoCaptureCount = 0,
            ambientLuma = 0.7f,
            nowMs = t0 + 99 * 60_000L,
            prev = AutoCapturePolicy.StabilityState(),
        )
        assertNull(bothExist.targetSlot)
    }

    @Test
    fun `resolveSlot handles auto day and night`() {
        assertEquals("day", AutoCapturePolicy.resolveSlot("day", 0.05f))
        assertEquals("night", AutoCapturePolicy.resolveSlot("night", 0.9f))
        assertEquals("night", AutoCapturePolicy.resolveSlot("auto", 0.18f))
        assertEquals("day", AutoCapturePolicy.resolveSlot("auto", 0.55f))
    }
}
