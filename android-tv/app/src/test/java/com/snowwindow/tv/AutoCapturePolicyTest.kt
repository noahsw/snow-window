package com.snowwindow.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoCapturePolicyTest {
    @Test
    fun `disabled or missing prerequisites never trigger`() {
        val base = AutoCapturePolicy.StabilityState()
        val disabled = AutoCapturePolicy.evaluate(
            enabled = false,
            cameraLive = true,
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
            cameraLive = true,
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
            cameraLive = true,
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
            cameraLive = true,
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
            cameraLive = true,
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
            cameraLive = true,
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
            cameraLive = true,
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
            cameraLive = true,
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
            cameraLive = true,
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
            cameraLive = true,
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

    private fun makeRgbaFrame(width: Int, height: Int, pixelColor: (x: Int, y: Int) -> Triple<Int, Int, Int>): ByteArray {
        val out = ByteArray(width * height * 4)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val (r, g, b) = pixelColor(x, y)
                val p = (y * width + x) * 4
                out[p] = r.toByte()
                out[p + 1] = g.toByte()
                out[p + 2] = b.toByte()
                out[p + 3] = 255.toByte()
            }
        }
        return out
    }

    @Test
    fun `computeEffectiveAmbientLuma preserves bright daytime frame`() {
        val frame = makeRgbaFrame(10, 10) { _, _ -> Triple(170, 175, 180) }
        val luma = AutoCapturePolicy.computeEffectiveAmbientLuma(frame, 10, 10, bottomUp = true)
        assertEquals(0.68f, luma, 0.03f)
    }

    @Test
    fun `computeEffectiveAmbientLuma ignores dark porch ceiling on bright daytime frame`() {
        // Bottom-up: rows 7..9 are top 30% sky/porch ceiling (dark ~0.10), rows 0..6 are bright daytime (~0.75)
        // fullLuma = 0.7 * 0.75 + 0.3 * 0.10 = 0.555 >= 0.48 -> returns fullLuma
        val frame = makeRgbaFrame(10, 10) { _, y ->
            if (y >= 7) Triple(26, 26, 26) else Triple(191, 191, 191)
        }
        val luma = AutoCapturePolicy.computeEffectiveAmbientLuma(frame, 10, 10, bottomUp = true)
        assertEquals(0.555f, luma, 0.03f)
    }

    @Test
    fun `computeEffectiveAmbientLuma detects Starlight night sky with bright lamps in both orientations`() {
        // fullLuma ~0.34, top 30% dark sky ~0.10 with one bright streetlamp corner pixel -> median remains ~0.10
        val bottomUpFrame = makeRgbaFrame(10, 10) { x, y ->
            if (y >= 7) {
                if (x == 0 && y == 9) Triple(250, 240, 200) else Triple(25, 25, 28)
            } else {
                Triple(110, 110, 115)
            }
        }
        val buLuma = AutoCapturePolicy.computeEffectiveAmbientLuma(bottomUpFrame, 10, 10, bottomUp = true)
        assertTrue("Expected Starlight bottom-up night luma < 0.22, got $buLuma", buLuma < 0.22f)

        val topDownFrame = makeRgbaFrame(10, 10) { x, y ->
            if (y < 3) {
                if (x == 0 && y == 0) Triple(250, 240, 200) else Triple(25, 25, 28)
            } else {
                Triple(110, 110, 115)
            }
        }
        val tdLuma = AutoCapturePolicy.computeEffectiveAmbientLuma(topDownFrame, 10, 10, bottomUp = false)
        assertTrue("Expected Starlight top-down night luma < 0.22, got $tdLuma", tdLuma < 0.22f)
        assertEquals(buLuma, tdLuma, 0.001f)
    }
}
