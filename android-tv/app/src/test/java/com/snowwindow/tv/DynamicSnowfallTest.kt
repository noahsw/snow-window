package com.snowwindow.tv

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class DynamicSnowfallTest {
    private val start = 1_798_600_000_000L
    private val on = SnowState(setupDone = true, dynamicSnowfall = true)
    private fun minute(m: Int) = start + m * 60_000L

    @Test
    fun snowfallIsSteadyUnlessTheBoxIsTicked() {
        val steady = SnowState(setupDone = true)
        assertFalse(steady.dynamicSnowfall)
        for (m in 0 until 1440) assertSame(steady, steady.effective(minute(m)))
    }

    @Test
    fun snowfallDriftsButNeverAboveTheChosenAmount() {
        val amounts = (0 until 1440).map { on.effective(minute(it)).snowfall }
        assertTrue(amounts.all { it <= on.snowfall && it >= on.snowfall * DynamicSnowfall.LIGHTEST - 0.001f })
        assertTrue(amounts.min() < on.snowfall * 0.45f)
        assertTrue(amounts.max() > on.snowfall * 0.9f)
    }

    @Test
    fun aChangeIsSeenWithinHalfAnHour() {
        for (from in 0 until 1440) {
            val shares = (from..from + 30).map { DynamicSnowfall.share(minute(it)) }
            assertTrue("minute $from", shares.max() - shares.min() > 0.3f)
        }
    }

    @Test
    fun nothingElseInThePictureChanges() {
        for (m in 0 until 1440) assertEquals(on, on.effective(minute(m)).copy(snowfall = on.snowfall))
    }

    @Test
    fun nothingJumps() {
        for (s in 0 until 86_400) {
            assertTrue(abs(DynamicSnowfall.share(start + s * 1000L) - DynamicSnowfall.share(start + (s + 1) * 1000L)) < 0.002f)
        }
    }

    @Test
    fun setupEndsWithAWhiteYardAndSteadySnow() {
        val done = SnowState(preset = "buildup", groundSnow = 0.02f, autoBuildup = true).finishSetup()
        assertTrue(done.setupDone)
        assertEquals("cozy", done.preset)
        assertEquals(0.78f, done.effective(start).effectiveGroundSnow(start), 0.001f)
        assertFalse(done.dynamicSnowfall)
    }

    @Test
    fun theBoxSurvivesARestartAndOldEveningSettingsAreIgnored() {
        assertEquals(on, SnowState().applyJsonPatch(JSONObject(on.toJson().toString())))
        val old = SnowState(setupDone = true, groundSnow = 0.9f).toJson()
            .put("evening", true).put("bedtime", 1350).put("eveningLook", JSONObject().put("groundSnow", 0.5))
        assertEquals(SnowState(setupDone = true, groundSnow = 0.9f), SnowState().applyJsonPatch(old))
    }

    @Test
    fun pickingASceneKeepsTheBoxTicked() {
        val storm = SnowPresets.byId("storm")!!.apply(on)
        assertTrue(storm.dynamicSnowfall)
        assertTrue(on.applyJsonPatch(JSONObject().put("preset", "custom").put("snowfall", 0.4)).dynamicSnowfall)
    }

    @Test
    fun aTvAlreadyInUseSkipsSetupAndKeepsItsLook() {
        val theirs = SnowState(groundSnow = 0.96f, haze = 0.1f)
        val camera = SnowState.migrateLegacyState(theirs, 2, hasCustomTwin = false, hasCamera = true)
        assertEquals(theirs.copy(setupDone = true), camera)
        assertFalse(SnowState.migrateLegacyState(theirs, 2, hasCustomTwin = false, hasCamera = false).setupDone)
    }
}
