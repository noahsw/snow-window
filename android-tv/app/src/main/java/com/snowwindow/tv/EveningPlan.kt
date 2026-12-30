package com.snowwindow.tv

import java.util.Calendar
import java.util.TimeZone
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tan

/** Everything about the picture that changes as an evening goes on. */
data class SnowLook(
    val groundSnow: Float,
    val snowfall: Float,
    val wind: Float,
    val flakeSize: Float,
    val haze: Float,
    val frost: Float,
) {
    fun towards(other: SnowLook, t: Float): SnowLook = SnowLook(
        groundSnow + (other.groundSnow - groundSnow) * t,
        snowfall + (other.snowfall - snowfall) * t,
        wind + (other.wind - wind) * t,
        flakeSize + (other.flakeSize - flakeSize) * t,
        haze + (other.haze - haze) * t,
        frost + (other.frost - frost) * t,
    )

    /** One small step towards [other], so a change of plan drifts in instead of jumping. */
    fun stepTowards(other: SnowLook, maxStep: Float): SnowLook {
        fun step(from: Float, to: Float) = from + (to - from).coerceIn(-maxStep, maxStep)
        return SnowLook(
            step(groundSnow, other.groundSnow),
            step(snowfall, other.snowfall),
            step(wind, other.wind),
            step(flakeSize, other.flakeSize),
            step(haze, other.haze),
            step(frost, other.frost),
        )
    }
}

/**
 * The evening that runs itself: flurries at dusk, snow building through dinner, the full look held, then a still
 * white yard from bedtime. The day shows the full look, and the yard clears in the hour before the next dusk.
 *
 * It depends only on the clock, so a TV switched on at any hour joins the evening at the right point.
 */
object EveningPlan {
    const val MINUTES_PER_DAY = 1440
    const val DEFAULT_BEDTIME = 22 * 60 + 30
    const val DEFAULT_DUSK = -1
    const val MELT_MINUTES = 60
    private const val MIN_EVENING_MINUTES = 120
    private const val MORNING = 7 * 60
    private const val MORNING_FADE_MINUTES = 30

    // Share of the evening at which each part ends
    private const val FLURRIES_END = 0.06f
    private const val FULL_AT = 0.66f
    private const val EASE_FROM = 0.90f

    /** Flurries over a bare yard. */
    val DUSK_LOOK = SnowLook(groundSnow = 0f, snowfall = 0.28f, wind = 0.12f, flakeSize = 0.42f, haze = 0.16f, frost = 0.08f)

    data class Moment(val phase: String, val look: SnowLook)
    data class Times(val start: Int, val bedtime: Int) {
        val length: Int get() = mod(bedtime - start)
    }

    private fun mod(minutes: Int): Int = Math.floorMod(minutes, MINUTES_PER_DAY)

    /**
     * Sunset to within about half an hour for most homes, without asking for a location: it assumes 40 degrees from
     * the equator and the middle of the time zone.
     */
    fun sunsetMinute(dayOfYear: Int, southern: Boolean, daylightSavingMinutes: Int): Int {
        val year = 2 * PI * (dayOfYear + 10) / 365.0
        val tilt = Math.toRadians(-23.44 * cos(year)) * if (southern) -1 else 1
        val lat = Math.toRadians(40.0)
        // The sun's upper edge touches the horizon a little after its centre would
        val hour = acos((sin(Math.toRadians(-0.833)) - sin(lat) * sin(tilt)) / (cos(lat) * cos(tilt)))
        val b = 2 * PI * (dayOfYear - 81) / 364.0
        val clockDrift = 9.87 * sin(2 * b) - 7.53 * cos(b) - 1.5 * sin(b)
        return (720 + Math.toDegrees(hour) * 4 - clockDrift + daylightSavingMinutes).roundToInt()
    }

    fun times(cal: Calendar, startSetting: Int, bedtime: Int): Times {
        val start = if (startSetting in 0 until MINUTES_PER_DAY) {
            startSetting
        } else {
            val tz = cal.timeZone
            val january = (cal.clone() as Calendar).apply { set(Calendar.DAY_OF_YEAR, 15) }
            val southern = tz.inDaylightTime(january.time)
            val saving = cal.get(Calendar.DST_OFFSET) / 60_000
            sunsetMinute(cal.get(Calendar.DAY_OF_YEAR), southern, saving)
        }
        // A late summer dusk or an early bedtime still leaves the snow time to build
        val length = mod(bedtime - start)
        val tooShort = length < MIN_EVENING_MINUTES || length > MINUTES_PER_DAY - 6 * 60
        return Times(if (tooShort) mod(bedtime - MIN_EVENING_MINUTES) else start, bedtime)
    }

    fun at(minuteOfDay: Float, times: Times, full: SnowLook): Moment {
        val still = full.copy(snowfall = minOf(full.snowfall, 0.12f), wind = full.wind.coerceIn(-0.02f, 0.02f))
        val since = Math.floorMod((minuteOfDay * 60).toInt() - times.start * 60, MINUTES_PER_DAY * 60) / 60f
        val p = since / times.length
        if (p < 1f) {
            return when {
                p < FLURRIES_END -> Moment("flurries", DUSK_LOOK)
                p < FULL_AT -> Moment("building", building(full, (p - FLURRIES_END) / (FULL_AT - FLURRIES_END)))
                p < EASE_FROM -> Moment("full", full)
                else -> Moment("easing", full.towards(still, (p - EASE_FROM) / (1f - EASE_FROM)))
            }
        }
        val untilDusk = MINUTES_PER_DAY - since
        if (untilDusk <= MELT_MINUTES) {
            return Moment("clearing", full.towards(DUSK_LOOK, 1f - untilDusk / MELT_MINUTES))
        }
        // Quiet from bedtime until morning, then the full look for the day
        val sinceBed = since - times.length
        val bedToMorning = mod(MORNING - times.bedtime).toFloat()
        return when {
            sinceBed < bedToMorning -> Moment("still", still)
            sinceBed < bedToMorning + MORNING_FADE_MINUTES ->
                Moment("day", still.towards(full, (sinceBed - bedToMorning) / MORNING_FADE_MINUTES))
            else -> Moment("day", full)
        }
    }

    /** The ground whitens quickly at first: after dark, a thin cover barely shows and the yard would look bare for hours. */
    private fun building(full: SnowLook, t: Float): SnowLook =
        DUSK_LOOK.towards(full, t).copy(groundSnow = full.groundSnow * (1f - (1f - t) * (1f - t)))

    /** When a scene picked by hand gives way to the evening again: the next time the yard would start to clear. */
    fun nextClearing(nowMs: Long, startSetting: Int, bedtime: Int, zone: TimeZone = TimeZone.getDefault()): Long {
        val cal = calendar(nowMs, zone)
        val wait = mod(times(cal, startSetting, bedtime).start - MELT_MINUTES - cal.minuteOfDay())
        return nowMs + (if (wait == 0) MINUTES_PER_DAY else wait) * 60_000L
    }

    fun calendar(nowMs: Long, zone: TimeZone): Calendar = Calendar.getInstance(zone).apply { timeInMillis = nowMs }

    fun Calendar.minuteOfDay(): Int = get(Calendar.HOUR_OF_DAY) * 60 + get(Calendar.MINUTE)
}
