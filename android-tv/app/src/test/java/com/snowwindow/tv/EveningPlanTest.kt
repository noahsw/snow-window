package com.snowwindow.tv

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.abs

class EveningPlanTest {
    private val la = TimeZone.getTimeZone("America/Los_Angeles")
    private val full = SnowPresets.COZY_LOOK
    private val winter = EveningPlan.Times(start = 16 * 60 + 50, bedtime = 22 * 60 + 30)

    private fun at(hour: Int, minute: Int = 0) = EveningPlan.at((hour * 60 + minute).toFloat(), winter, full)
    private fun millis(zone: TimeZone, year: Int, month: Int, day: Int, hour: Int, minute: Int = 0): Long =
        Calendar.getInstance(zone).apply { clear(); set(year, month - 1, day, hour, minute) }.timeInMillis

    @Test
    fun snowfallGoesFromFlurriesToSteadyToStill() {
        assertEquals("flurries", at(17).phase)
        assertEquals("building", at(18).phase)
        assertEquals("full", at(20, 30).phase)
        assertEquals(full, at(20, 30).look)
        assertEquals("easing", at(22).phase)
        assertEquals("still", at(23).phase)
        assertEquals("still", at(3).phase)
        assertEquals(full, at(12).look)
        assertTrue(at(17).look.snowfall < at(18).look.snowfall)
        assertTrue(at(23).look.snowfall < at(17).look.snowfall)
    }

    @Test
    fun theYardIsFullyWhiteAtEveryHour() {
        for (m in 0 until EveningPlan.MINUTES_PER_DAY) {
            val now = EveningPlan.at(m.toFloat(), winter, full).look
            // Nothing but the falling snow and the wind behind it may differ from the approved look
            assertEquals("minute $m", full, now.copy(snowfall = full.snowfall, wind = full.wind))
        }
    }

    @Test
    fun aLookWithLittleSnowfallNeverGetsMore() {
        val calm = full.copy(snowfall = 0.1f, wind = -0.5f)
        for (m in 0 until EveningPlan.MINUTES_PER_DAY) {
            val now = EveningPlan.at(m.toFloat(), winter, calm).look
            assertTrue(now.snowfall <= 0.1f && now.wind <= 0f)
        }
    }

    @Test
    fun nothingJumpsFromOneMinuteToTheNext() {
        fun values(l: SnowLook) = listOf(l.groundSnow, l.snowfall, l.wind, l.flakeSize, l.haze, l.frost)
        for (times in listOf(winter, EveningPlan.Times(20 * 60, 60), EveningPlan.Times(17 * 60, 19 * 60))) {
            for (m in 0 until EveningPlan.MINUTES_PER_DAY) {
                val a = values(EveningPlan.at(m.toFloat(), times, full).look)
                val b = values(EveningPlan.at((m + 1f) % EveningPlan.MINUTES_PER_DAY, times, full).look)
                a.zip(b).forEach { (x, y) -> assertTrue("$times minute $m: $x to $y", abs(x - y) < 0.05f) }
            }
        }
    }

    @Test
    fun sunsetIsCloseToTheRealOne() {
        // Los Angeles: 4:52 PM on December 30 and 8:08 PM on June 30. Sydney: 8:09 PM on December 30.
        fun dusk(zone: String, month: Int, day: Int): Int {
            val tz = TimeZone.getTimeZone(zone)
            return EveningPlan.times(EveningPlan.calendar(millis(tz, 2026, month, day, 12), tz), EveningPlan.DEFAULT_DUSK, 23 * 60).start
        }
        assertEquals(16 * 60 + 52, dusk("America/Los_Angeles", 12, 30), 35)
        assertEquals(20 * 60 + 8, dusk("America/Los_Angeles", 6, 30), 35)
        assertEquals(20 * 60 + 9, dusk("Australia/Sydney", 12, 30), 35)
    }

    private fun assertEquals(expected: Int, actual: Int, within: Int) =
        assertTrue("expected about $expected, got $actual", abs(expected - actual) <= within)

    @Test
    fun anEarlyBedtimeStillLeavesTimeForTheEvening() {
        val cal = EveningPlan.calendar(millis(la, 2026, 6, 30, 12), la)
        assertEquals(EveningPlan.Times(18 * 60 + 30, 20 * 60 + 30), EveningPlan.times(cal, EveningPlan.DEFAULT_DUSK, 20 * 60 + 30))
        assertEquals(EveningPlan.Times(17 * 60, 30), EveningPlan.times(cal, 17 * 60, 30))
    }

    @Test
    fun aSceneThatWasPickedStaysUntilTheNextEvening() {
        val base = SnowState(setupDone = true)
        val evening = millis(la, 2026, 12, 30, 19)
        assertTrue(base.eveningRunning(evening))
        assertEquals(full.groundSnow, base.effective(evening, la).groundSnow, 0.001f)

        val picked = SnowPresets.byId("storm")!!.apply(base).pickedByHand(evening, la)
        assertEquals(0.96f, picked.effective(evening, la).groundSnow, 0.001f)
        assertFalse(picked.eveningRunning(millis(la, 2026, 12, 31, 12)))
        assertTrue(picked.eveningRunning(millis(la, 2026, 12, 31, 17)))
        // The evening still uses its own look, not to the scene picked last night
        assertEquals(full, picked.effective(millis(la, 2026, 12, 31, 20, 30), la).look)
    }

    @Test
    fun setupEndsWithAWhiteYardAndTheEveningRunning() {
        val dusk = millis(la, 2026, 12, 30, 17)
        assertFalse(SnowState().eveningRunning(dusk))
        val done = SnowState(preset = "buildup", groundSnow = 0.02f, autoBuildup = true).finishSetup()
        assertTrue(done.eveningRunning(dusk))
        assertEquals(full.groundSnow, done.effective(dusk, la).effectiveGroundSnow(dusk), 0.001f)
        assertEquals("cozy", done.preset)
    }

    @Test
    fun phonePatchesPauseTheEveningOnlyWhenTheyChangeTheLook() {
        val now = millis(la, 2026, 12, 30, 19)
        val s = SnowState(setupDone = true)
        assertTrue(s.applyJsonPatch(JSONObject().put("audioEnabled", true), now).eveningRunning(now))
        val moved = s.applyJsonPatch(JSONObject().put("groundSnow", 0.9).put("preset", "custom"), now)
        assertFalse(moved.eveningRunning(now))
        assertTrue(moved.applyJsonPatch(JSONObject().put("eveningPausedUntil", 0), now).eveningRunning(now))
        val kept = moved.applyJsonPatch(JSONObject().put("keepLookForEvening", true), now)
        assertTrue(kept.eveningRunning(now))
        assertEquals(0.9f, kept.eveningLook.groundSnow, 0.001f)
    }

    @Test
    fun eveningSettingsSurviveARestart() {
        val saved = SnowState(
            setupDone = true, evening = false, eveningStart = 1000, bedtime = 30, eveningPausedUntil = 1234L,
            eveningLook = full.copy(wind = -0.5f, groundSnow = 0.9f),
        )
        assertEquals(saved, SnowState().applyJsonPatch(JSONObject(saved.toJson().toString())))
    }

    @Test
    fun aTvAlreadyInUseSkipsSetupAndKeepsItsLook() {
        val theirs = SnowState(groundSnow = 0.96f, haze = 0.1f)
        val camera = SnowState.migrateLegacyState(theirs, 2, hasCustomTwin = false, hasCamera = true)
        assertTrue(camera.setupDone)
        assertEquals(theirs.look, camera.eveningLook)
        assertFalse(SnowState.migrateLegacyState(theirs, 2, hasCustomTwin = false, hasCamera = false).setupDone)
        val flurries = SnowState.migrateLegacyState(SnowState(groundSnow = 0.34f), 2, hasCustomTwin = true)
        assertEquals(full, flurries.eveningLook)
    }
}
