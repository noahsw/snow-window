package com.snowwindow.tv

import java.io.File
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.min

/**
 * One camera picture per hour of the day, kept in app-private storage so the window still works when the camera
 * does not. Each hour's picture replaces the one from the day before, so there are never more than 24.
 */
class SavedViews(
    private val dir: File,
    private val timeZone: () -> TimeZone = { TimeZone.getDefault() },
) {
    data class View(val hour: Int, val file: File, val savedAtMs: Long)

    private fun pictureFile(hour: Int) = File(dir, "%02d.jpg".format(java.util.Locale.US, hour))
    private fun thumbFile(hour: Int) = File(dir, "%02d.thumb".format(java.util.Locale.US, hour))

    private fun calendar(ms: Long): Calendar = Calendar.getInstance(timeZone()).apply { timeInMillis = ms }
    private fun hourOf(ms: Long): Int = calendar(ms).get(Calendar.HOUR_OF_DAY)
    private fun minuteOfDay(ms: Long): Int = calendar(ms).let { it.get(Calendar.HOUR_OF_DAY) * 60 + it.get(Calendar.MINUTE) }

    fun all(): List<View> = (0..23).mapNotNull { hour ->
        val f = pictureFile(hour)
        if (f.length() > 0L) View(hour, f, f.lastModified()) else null
    }

    /** True until this hour's picture has been taken today. */
    fun isDue(nowMs: Long): Boolean {
        if (nowMs < CLOCK_IS_SET_MS) return false // TVs can start up in 1970, before the network sets the clock
        val f = pictureFile(hourOf(nowMs))
        return f.length() <= 0L || abs(nowMs - f.lastModified()) >= 60 * 60_000L
    }

    /** The picture taken closest to this time of day, whichever day it is from. */
    fun closest(nowMs: Long): View? {
        val now = minuteOfDay(nowMs)
        return all().minByOrNull { v ->
            val apart = abs(minuteOfDay(v.savedAtMs) - now)
            min(apart, DAY_MINUTES - apart)
        }
    }

    /** [thumb] is a [THUMB_W] x [THUMB_H] RGBA copy, used to notice that the camera has been moved. */
    fun save(jpeg: ByteArray, thumb: ByteArray, nowMs: Long) {
        dir.mkdirs()
        val hour = hourOf(nowMs)
        if (cameraHasMoved(thumb)) clear()
        replace(thumbFile(hour), thumb, nowMs)
        replace(pictureFile(hour), jpeg, nowMs)
    }

    fun clear() {
        for (hour in 0..23) {
            pictureFile(hour).delete()
            thumbFile(hour).delete()
        }
    }

    // The screensaver can be reading while the app writes, so a file is only ever swapped in whole
    private fun replace(target: File, bytes: ByteArray, nowMs: Long) {
        val tmp = File(dir, target.name + ".tmp")
        tmp.writeBytes(bytes)
        tmp.setLastModified(nowMs)
        if (!tmp.renameTo(target)) {
            tmp.delete()
            throw java.io.IOException("Could not save ${target.name}")
        }
    }

    /**
     * Pictures of the old view must not be mixed with the new one. Darkness, infrared and fog also change how a
     * scene looks, so only pictures in similar light count as evidence, and all of them must disagree.
     */
    private fun cameraHasMoved(thumb: ByteArray): Boolean {
        val new = describe(thumb) ?: return false
        if (new.luma < MIN_LUMA) return false
        val comparable = (0..23).mapNotNull { hour ->
            val f = thumbFile(hour)
            if (f.exists()) describe(f.readBytes()) else null
        }.filter {
            it.luma >= MIN_LUMA && abs(it.luma - new.luma) <= 0.15f && it.colourful == new.colourful &&
                new.edgeStrength >= it.edgeStrength * 0.5f
        }
        return comparable.isNotEmpty() && comparable.all {
            AlignmentTracker.estimateShiftAndScore(new.edges, it.edges, THUMB_W, THUMB_H, 3).status == "nudged"
        }
    }

    private class Look(val luma: Float, val colourful: Boolean, val edges: FloatArray, val edgeStrength: Float)

    private fun describe(rgba: ByteArray): Look? {
        if (rgba.size != THUMB_W * THUMB_H * 4) return null
        var luma = 0.0
        var colour = 0.0
        for (p in rgba.indices step 4) {
            val r = rgba[p].toInt() and 0xFF
            val g = rgba[p + 1].toInt() and 0xFF
            val b = rgba[p + 2].toInt() and 0xFF
            luma += r * 0.299 + g * 0.587 + b * 0.114
            colour += maxOf(r, g, b) - minOf(r, g, b)
        }
        val n = THUMB_W * THUMB_H
        val edges = AlignmentTracker.computeEdgeMap(rgba, THUMB_W, THUMB_H)
        return Look((luma / n / 255.0).toFloat(), colour / n > 4.0, edges, edges.average().toFloat())
    }

    companion object {
        const val THUMB_W = 64
        const val THUMB_H = 36
        private const val DAY_MINUTES = 24 * 60
        private const val MIN_LUMA = 0.20f
        private const val CLOCK_IS_SET_MS = 1_704_067_200_000L // 2024-01-01

        /** Averages an RGBA picture down to thumbnail size. */
        fun thumbnail(rgba: ByteArray, w: Int, h: Int): ByteArray {
            val out = ByteArray(THUMB_W * THUMB_H * 4)
            for (ty in 0 until THUMB_H) for (tx in 0 until THUMB_W) {
                val x0 = tx * w / THUMB_W
                val x1 = (tx + 1) * w / THUMB_W
                val y0 = ty * h / THUMB_H
                val y1 = (ty + 1) * h / THUMB_H
                val sum = IntArray(4)
                for (y in y0 until y1) for (x in x0 until x1) {
                    val p = (y * w + x) * 4
                    for (c in 0..3) sum[c] += rgba[p + c].toInt() and 0xFF
                }
                val count = ((x1 - x0) * (y1 - y0)).coerceAtLeast(1)
                for (c in 0..3) out[(ty * THUMB_W + tx) * 4 + c] = (sum[c] / count).toByte()
            }
            return out
        }
    }
}
