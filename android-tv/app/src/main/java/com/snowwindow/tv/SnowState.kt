package com.snowwindow.tv

import org.json.JSONObject
import java.net.URLEncoder
import java.util.Calendar
import java.util.TimeZone

data class SnowState(
    val source: String = "demo",          // "demo" | "tapo"
    val engineMode: String = "twin",      // "twin" | "shader"
    val nightMode: String = "auto",       // "auto" | "day" | "night"
    val preset: String = "cozy",          // "flurries" | "cozy" | "storm" | "buildup" | "morning" | "custom"
    val groundSnow: Float = 0.78f,
    val snowfall: Float = 0.62f,
    val wind: Float = 0.32f,              // -1..1
    val flakeSize: Float = 0.55f,
    val haze: Float = 0.34f,
    val frost: Float = 0.28f,
    val horizon: Float = 0.34f,           // 0.05..0.85
    val motionCutout: Float = 0.65f,
    val lightingAdapt: Float = 0.45f,
    val splitCompare: Boolean = false,
    val splitPos: Float = 0.50f,
    val autoBuildup: Boolean = false,
    val autoBuildupMinutes: Float = 10f,
    val autoBuildupStartedAt: Long = 0L,
    val autoNudgeFallback: Boolean = false,
    val autoCaptureTwins: Boolean = false,
    val autoCaptureCount: Int = 0,
    val depthOcclusion: Boolean = true,
    val audioEnabled: Boolean = false,
    val windVolume: Float = 0.55f,
    val fireplaceVolume: Float = 0.35f,
    val setupDone: Boolean = false,
    val evening: Boolean = true,
    val eveningStart: Int = EveningPlan.DEFAULT_DUSK,   // minute of the day, or DEFAULT_DUSK
    val bedtime: Int = EveningPlan.DEFAULT_BEDTIME,     // minute of the day
    val eveningPausedUntil: Long = 0L,                  // a scene picked by hand stays until then
    val eveningLook: SnowLook = SnowPresets.COZY_LOOK,  // the full snow the evening builds up to
) {
    val look: SnowLook get() = SnowLook(groundSnow, snowfall, wind, flakeSize, haze, frost)

    fun withLook(l: SnowLook): SnowState = copy(
        groundSnow = l.groundSnow, snowfall = l.snowfall, wind = l.wind, flakeSize = l.flakeSize, haze = l.haze, frost = l.frost,
    )

    fun eveningRunning(nowMs: Long): Boolean = evening && setupDone && nowMs >= eveningPausedUntil

    fun eveningMoment(nowMs: Long, zone: TimeZone = TimeZone.getDefault()): EveningPlan.Moment {
        val cal = EveningPlan.calendar(nowMs, zone)
        val minute = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE) + cal.get(Calendar.SECOND) / 60f
        return EveningPlan.at(minute, EveningPlan.times(cal, eveningStart, bedtime), eveningLook)
    }

    /** What the TV should draw right now. */
    fun effective(nowMs: Long, zone: TimeZone = TimeZone.getDefault()): SnowState =
        if (!eveningRunning(nowMs)) this
        else withLook(eveningMoment(nowMs, zone).look).copy(autoBuildup = false, autoBuildupStartedAt = 0L)

    /** A scene or slider chosen by hand wins until the next evening begins. */
    fun pickedByHand(nowMs: Long, zone: TimeZone = TimeZone.getDefault()): SnowState =
        if (!evening) this else copy(eveningPausedUntil = EveningPlan.nextClearing(nowMs, eveningStart, bedtime, zone))

    /** Setup ends on the full look, whatever the hour, and the evening takes over from the next dusk. */
    fun finishSetup(nowMs: Long, zone: TimeZone = TimeZone.getDefault()): SnowState =
        withLook(eveningLook).copy(
            setupDone = true,
            preset = if (eveningLook == SnowPresets.COZY_LOOK) "cozy" else "custom",
            autoBuildup = false,
            autoBuildupStartedAt = 0L,
        ).pickedByHand(nowMs, zone)

    /** For the phone: what the evening is doing, in facts it can put into words. */
    fun eveningJson(nowMs: Long, zone: TimeZone = TimeZone.getDefault()): JSONObject {
        val times = EveningPlan.times(EveningPlan.calendar(nowMs, zone), eveningStart, bedtime)
        val running = eveningRunning(nowMs)
        val moment = if (running) eveningMoment(nowMs, zone) else null
        return JSONObject()
            .put("running", running)
            .put("phase", moment?.phase ?: JSONObject.NULL)
            .put("look", moment?.let { lookToJson(it.look) } ?: JSONObject.NULL)
            .put("start", times.start)
            .put("bedtime", times.bedtime)
    }

    fun effectiveGroundSnow(nowMs: Long = System.currentTimeMillis()): Float {
        if (!autoBuildup || autoBuildupStartedAt <= 0L) return groundSnow
        val durationMs = (autoBuildupMinutes * 60_000f).coerceAtLeast(15_000f)
        return ((nowMs - autoBuildupStartedAt).toFloat() / durationMs).coerceIn(0f, 1f)
    }

    fun applyJsonPatch(patch: JSONObject, nowMs: Long = System.currentTimeMillis()): SnowState {
        fun optUnit(name: String, fallback: Float): Float =
            if (patch.has(name) && !patch.isNull(name)) patch.optDouble(name, fallback.toDouble()).toFloat().coerceIn(0f, 1f) else fallback

        val newSource = patch.optString("source", source).let { if (it == "tapo" || it == "demo") it else source }
        val newEngine = "twin"
        val newNight = patch.optString("nightMode", nightMode).let { if (it in setOf("auto", "day", "night")) it else nightMode }
        val newPreset = patch.optString("preset", preset).let {
            if (it in setOf("flurries", "cozy", "storm", "buildup", "morning", "custom")) it else preset
        }
        val newWind = if (patch.has("wind") && !patch.isNull("wind")) patch.optDouble("wind", wind.toDouble()).toFloat().coerceIn(-1f, 1f) else wind
        val newHorizon = if (patch.has("horizon") && !patch.isNull("horizon")) patch.optDouble("horizon", horizon.toDouble()).toFloat().coerceIn(0.05f, 0.85f) else horizon
        val newBuildupMins = if (patch.has("autoBuildupMinutes") && !patch.isNull("autoBuildupMinutes")) {
            patch.optDouble("autoBuildupMinutes", autoBuildupMinutes.toDouble()).toFloat().coerceIn(0.5f, 120f)
        } else autoBuildupMinutes

        val newBuildup = if (patch.has("autoBuildup") && !patch.isNull("autoBuildup")) patch.optBoolean("autoBuildup", autoBuildup) else autoBuildup
        val newStartedAt = when {
            patch.has("autoBuildupStartedAt") && !patch.isNull("autoBuildupStartedAt") -> patch.optLong("autoBuildupStartedAt", 0L).coerceAtLeast(0L)
            newBuildup && !autoBuildup -> nowMs
            !newBuildup -> 0L
            else -> autoBuildupStartedAt
        }
        val newAutoCaptureCount = if (patch.has("autoCaptureCount") && !patch.isNull("autoCaptureCount")) {
            patch.optInt("autoCaptureCount", autoCaptureCount).coerceIn(0, 20)
        } else autoCaptureCount

        val pickedLook = LOOK_KEYS.any { patch.has(it) } && !patch.has("eveningPausedUntil")
        fun optMinute(name: String, fallback: Int): Int =
            if (patch.has(name) && !patch.isNull(name)) patch.optInt(name, fallback).takeIf { it in -1 until EveningPlan.MINUTES_PER_DAY } ?: fallback else fallback

        val next = copy(
            source = newSource,
            engineMode = newEngine,
            nightMode = newNight,
            preset = newPreset,
            groundSnow = optUnit("groundSnow", groundSnow),
            snowfall = optUnit("snowfall", snowfall),
            wind = newWind,
            flakeSize = optUnit("flakeSize", flakeSize),
            haze = optUnit("haze", haze),
            frost = optUnit("frost", frost),
            horizon = newHorizon,
            motionCutout = optUnit("motionCutout", motionCutout),
            lightingAdapt = optUnit("lightingAdapt", lightingAdapt),
            splitCompare = if (patch.has("splitCompare")) patch.optBoolean("splitCompare", splitCompare) else splitCompare,
            splitPos = optUnit("splitPos", splitPos),
            autoBuildup = newBuildup,
            autoBuildupMinutes = newBuildupMins,
            autoBuildupStartedAt = newStartedAt,
            autoNudgeFallback = if (patch.has("autoNudgeFallback")) patch.optBoolean("autoNudgeFallback", autoNudgeFallback) else autoNudgeFallback,
            autoCaptureTwins = if (patch.has("autoCaptureTwins")) patch.optBoolean("autoCaptureTwins", autoCaptureTwins) else autoCaptureTwins,
            autoCaptureCount = newAutoCaptureCount,
            depthOcclusion = if (patch.has("depthOcclusion")) patch.optBoolean("depthOcclusion", depthOcclusion) else depthOcclusion,
            audioEnabled = if (patch.has("audioEnabled")) patch.optBoolean("audioEnabled", audioEnabled) else audioEnabled,
            windVolume = optUnit("windVolume", windVolume),
            fireplaceVolume = optUnit("fireplaceVolume", fireplaceVolume),
            setupDone = patch.optBoolean("setupDone", setupDone),
            evening = patch.optBoolean("evening", evening),
            eveningStart = optMinute("eveningStart", eveningStart),
            bedtime = optMinute("bedtime", bedtime).coerceAtLeast(0),
            eveningPausedUntil = patch.optLong("eveningPausedUntil", eveningPausedUntil).coerceAtLeast(0L),
            eveningLook = patch.optJSONObject("eveningLook")?.let { lookFromJson(it, eveningLook) } ?: eveningLook,
        )
        return when {
            patch.optBoolean("keepLookForEvening", false) -> next.copy(eveningLook = look, eveningPausedUntil = 0L)
            pickedLook -> next.pickedByHand(nowMs)
            else -> next
        }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("source", source)
        put("engineMode", engineMode)
        put("nightMode", nightMode)
        put("preset", preset)
        put("groundSnow", groundSnow.toDouble())
        put("snowfall", snowfall.toDouble())
        put("wind", wind.toDouble())
        put("flakeSize", flakeSize.toDouble())
        put("haze", haze.toDouble())
        put("frost", frost.toDouble())
        put("horizon", horizon.toDouble())
        put("motionCutout", motionCutout.toDouble())
        put("lightingAdapt", lightingAdapt.toDouble())
        put("splitCompare", splitCompare)
        put("splitPos", splitPos.toDouble())
        put("autoBuildup", autoBuildup)
        put("autoBuildupMinutes", autoBuildupMinutes.toDouble())
        put("autoBuildupStartedAt", if (autoBuildupStartedAt > 0L) autoBuildupStartedAt else JSONObject.NULL)
        put("autoNudgeFallback", autoNudgeFallback)
        put("autoCaptureTwins", autoCaptureTwins)
        put("autoCaptureCount", autoCaptureCount)
        put("depthOcclusion", depthOcclusion)
        put("audioEnabled", audioEnabled)
        put("windVolume", windVolume.toDouble())
        put("fireplaceVolume", fireplaceVolume.toDouble())
        put("setupDone", setupDone)
        put("evening", evening)
        put("eveningStart", eveningStart)
        put("bedtime", bedtime)
        put("eveningPausedUntil", eveningPausedUntil)
        put("eveningLook", lookToJson(eveningLook))
    }

    companion object {
        const val CURRENT_SCHEMA_VERSION = 3
        private val LOOK_KEYS = listOf("preset", "groundSnow", "snowfall", "wind", "flakeSize", "haze", "frost", "autoBuildup")

        private fun lookToJson(l: SnowLook): JSONObject = JSONObject()
            .put("groundSnow", l.groundSnow.toDouble())
            .put("snowfall", l.snowfall.toDouble())
            .put("wind", l.wind.toDouble())
            .put("flakeSize", l.flakeSize.toDouble())
            .put("haze", l.haze.toDouble())
            .put("frost", l.frost.toDouble())

        private fun lookFromJson(o: JSONObject, fallback: SnowLook): SnowLook {
            fun num(name: String, old: Float, min: Float = 0f) = o.optDouble(name, old.toDouble()).toFloat().coerceIn(min, 1f)
            return SnowLook(
                num("groundSnow", fallback.groundSnow),
                num("snowfall", fallback.snowfall),
                num("wind", fallback.wind, -1f),
                num("flakeSize", fallback.flakeSize),
                num("haze", fallback.haze),
                num("frost", fallback.frost),
            )
        }

        fun migrateLegacyState(
            loaded: SnowState,
            schemaVersion: Int,
            hasCustomTwin: Boolean,
            hasCamera: Boolean = false,
        ): SnowState {
            var s = loaded
            if (schemaVersion < 2) {
                s = s.copy(
                    autoNudgeFallback = false,
                    engineMode = "twin",
                    lightingAdapt = if (kotlin.math.abs(s.lightingAdapt - 0.75f) < 0.01f) 0.45f else s.lightingAdapt,
                )
            }
            if (schemaVersion < 3) {
                // A TV already in use skips setup, and its evening builds up to the look its owners chose
                s = s.copy(
                    setupDone = hasCustomTwin || hasCamera,
                    eveningLook = if (!s.autoBuildup && s.groundSnow >= 0.7f) s.look else SnowPresets.COZY_LOOK,
                    eveningPausedUntil = 0L,
                )
            }
            return s
        }
    }
}

data class SnowPreset(
    val id: String,
    val label: String,
    val shortLabel: String,
    val apply: (SnowState) -> SnowState,
)

object SnowPresets {
    val COZY_LOOK = SnowLook(groundSnow = 0.78f, snowfall = 0.62f, wind = 0.32f, flakeSize = 0.55f, haze = 0.34f, frost = 0.28f)

    val ALL: List<SnowPreset> = listOf(
        SnowPreset("flurries", "Light Flurries", "Flurries") { s ->
            s.copy(preset = "flurries", groundSnow = 0.34f, snowfall = 0.28f, wind = 0.12f, flakeSize = 0.42f, haze = 0.16f, frost = 0.08f, autoBuildup = false, autoBuildupStartedAt = 0L)
        },
        SnowPreset("cozy", "Cozy Snow", "Cozy") { s ->
            s.copy(preset = "cozy", groundSnow = 0.78f, snowfall = 0.62f, wind = 0.32f, flakeSize = 0.55f, haze = 0.34f, frost = 0.28f, autoBuildup = false, autoBuildupStartedAt = 0L)
        },
        SnowPreset("storm", "Heavy Drift", "Storm") { s ->
            s.copy(preset = "storm", groundSnow = 0.96f, snowfall = 0.94f, wind = 0.82f, flakeSize = 0.74f, haze = 0.56f, frost = 0.52f, autoBuildup = false, autoBuildupStartedAt = 0L)
        },
        SnowPreset("buildup", "Blizzard Buildup", "Buildup") { s ->
            s.copy(preset = "buildup", groundSnow = 0.02f, snowfall = 0.78f, wind = 0.48f, flakeSize = 0.60f, haze = 0.42f, frost = 0.18f, autoBuildup = true, autoBuildupStartedAt = System.currentTimeMillis())
        },
        SnowPreset("morning", "Morning After", "Morning") { s ->
            s.copy(preset = "morning", groundSnow = 1.0f, snowfall = 0.12f, wind = 0.02f, flakeSize = 0.36f, haze = 0.20f, frost = 0.38f, autoBuildup = false, autoBuildupStartedAt = 0L)
        },
    )

    fun byId(id: String): SnowPreset? = ALL.find { it.id == id }
}

data class TapoConfig(
    val host: String = "",
    val port: Int = 554,
    val username: String = "",
    val password: String = "",
    val stream: String = "stream1",
    val autoFallbackSubstream: Boolean = true,
) {
    fun buildRtspUrl(overrideStream: String? = null): String {
        val cleanHost = host.trim()
        val chosen = overrideStream ?: stream
        val cleanStream = if (chosen == "stream2") "stream2" else "stream1"
        val auth = if (username.isNotBlank()) {
            val u = URLEncoder.encode(username.trim(), "UTF-8").replace("+", "%20")
            val p = URLEncoder.encode(password, "UTF-8").replace("+", "%20")
            "$u:$p@"
        } else ""
        return "rtsp://$auth$cleanHost:$port/$cleanStream"
    }

    fun redactedUrl(overrideStream: String? = null): String {
        if (host.isBlank()) return ""
        val chosen = overrideStream ?: stream
        val cleanStream = if (chosen == "stream2") "stream2" else "stream1"
        val auth = if (username.isNotBlank()) "${username.trim()}:***@" else ""
        return "rtsp://$auth${host.trim()}:$port/$cleanStream"
    }
}

object SecretUtils {
    private val GEMINI_RE = Regex("^AIza[A-Za-z0-9_-]{10,}$")
    private val OPENAI_RE = Regex("^sk-[A-Za-z0-9_-]{10,}$")
    private val SCRUB_GEMINI = Regex("AIza[A-Za-z0-9_-]{12,}")
    private val SCRUB_OPENAI = Regex("sk-[A-Za-z0-9_-]{12,}")
    private val SCRUB_RTSP = Regex("(rtsp://)[^:/@\\s]+:[^@\\s]+@", RegexOption.IGNORE_CASE)

    fun detectProvider(key: String?): String? {
        val k = key?.trim().orEmpty()
        return when {
            GEMINI_RE.matches(k) -> "gemini"
            OPENAI_RE.matches(k) -> "openai"
            else -> null
        }
    }

    fun maskKey(key: String?): String? {
        val k = key?.trim().orEmpty()
        if (k.isEmpty()) return null
        if (k.length < 10) return "••••"
        return "${k.take(4)}••••${k.takeLast(4)}"
    }

    fun scrubSecrets(text: String?): String {
        if (text.isNullOrEmpty()) return ""
        return text
            .replace(SCRUB_GEMINI, "[REDACTED]")
            .replace(SCRUB_OPENAI, "[REDACTED]")
            .replace(SCRUB_RTSP, "$1[REDACTED]@")
    }
}
