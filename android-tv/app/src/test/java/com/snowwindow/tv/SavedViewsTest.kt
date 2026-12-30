package com.snowwindow.tv

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Random
import java.util.TimeZone

class SavedViewsTest {
    private val dir = File(System.getProperty("java.io.tmpdir"), "saved-views-${System.nanoTime()}")
    private val views = SavedViews(dir) { TimeZone.getTimeZone("UTC") }
    private val midnight = 1_798_588_800_000L // 2026-12-30 00:00 UTC

    @After fun cleanUp() { dir.deleteRecursively() }

    private fun at(hour: Int, minute: Int = 0, day: Int = 0) = midnight + ((day * 24 + hour) * 60L + minute) * 60_000L

    /** A random scene made of rectangles; the same seed is the same place. */
    private fun scene(seed: Long, brightness: Float = 1f, grey: Boolean = false, contrast: Float = 1f): ByteArray {
        val rnd = Random(seed)
        val w = SavedViews.THUMB_W
        val h = SavedViews.THUMB_H
        val picture = Array(w * h) { intArrayOf(140, 150, 120) }
        repeat(14) {
            val colour = IntArray(3) { 60 + rnd.nextInt(160) }
            val x0 = rnd.nextInt(w - 8)
            val y0 = rnd.nextInt(h - 6)
            val x1 = (x0 + 5 + rnd.nextInt(18)).coerceAtMost(w)
            val y1 = (y0 + 4 + rnd.nextInt(12)).coerceAtMost(h)
            for (y in y0 until y1) for (x in x0 until x1) picture[y * w + x] = colour
        }
        val out = ByteArray(w * h * 4)
        for (i in 0 until w * h) for (k in 0..2) {
            val v = 140 + ((if (grey) picture[i][1] else picture[i][k]) - 140) * contrast
            out[i * 4 + k] = (v * brightness).toInt().toByte()
        }
        return out
    }

    private fun save(ms: Long, thumb: ByteArray = scene(1), tag: Int = 1) = views.save(byteArrayOf(tag.toByte()), thumb, ms)

    @Test fun nothingSavedMeansNothingToShow() {
        assertNull(views.closest(at(12)))
        assertTrue(views.isDue(at(12)))
    }

    @Test fun savesOncePerHourAndAgainTheNextDay() {
        save(at(12, 3), tag = 1)
        assertFalse(views.isDue(at(12, 50)))
        assertTrue(views.isDue(at(13, 1)))
        assertTrue(views.isDue(at(12, 3, day = 1)))
        save(at(12, 5, day = 1), tag = 2)
        assertEquals(1, views.all().size)
        assertArrayEquals(byteArrayOf(2), views.closest(at(12))!!.file.readBytes())
    }

    @Test fun neverSavesBeforeTheClockIsSet() = assertFalse(views.isDue(5_000L))

    @Test fun picksClosestTimeOfDayAcrossMidnight() {
        save(at(23, 30))
        save(at(9, 0, day = 1))
        assertEquals(23, views.closest(at(1, 0, day = 9))!!.hour)
        assertEquals(9, views.closest(at(8, 0, day = 9))!!.hour)
    }

    @Test fun movedCameraDropsOldPictures() {
        save(at(10), scene(1))
        save(at(23), scene(1, brightness = 0.2f))
        save(at(11, day = 1), scene(2))
        assertEquals(listOf(11), views.all().map { it.hour })
    }

    @Test fun lightInfraredAndFogDoNotLookLikeAMovedCamera() {
        save(at(10), scene(1))
        save(at(15), scene(1, brightness = 0.85f))
        save(at(20), scene(2, brightness = 0.2f)) // too dark to judge
        save(at(21), scene(2, grey = true)) // infrared
        save(at(8, day = 1), scene(2, contrast = 0.2f)) // fog
        assertEquals(5, views.all().size)
    }

    @Test fun leavesNoTemporaryFiles() {
        save(at(10))
        assertEquals(setOf("10.jpg", "10.thumb"), dir.list()!!.toSet())
    }

    @Test fun thumbnailAveragesBlocks() {
        val w = 128
        val h = 72
        val src = ByteArray(w * h * 4) { i -> if ((i / 4) % 2 == 0) 100 else 50 }
        val t = SavedViews.thumbnail(src, w, h)
        assertEquals(SavedViews.THUMB_W * SavedViews.THUMB_H * 4, t.size)
        assertEquals(75, t[0].toInt())
    }
}
