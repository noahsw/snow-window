package com.snowwindow.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class AlignmentTrackerTest {
    private fun makePatternRgba(w: Int, h: Int, shiftX: Int = 0, shiftY: Int = 0, alt: Boolean = false): ByteArray {
        val rgba = ByteArray(w * h * 4)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val sx = x - shiftX
                val sy = y - shiftY
                var v = 20
                if (!alt) {
                    if (sx in 10..16 && sy in 6..30) v = 235
                    if (sx in 24..50 && sy in 14..18) v = 220
                    if (sx in 38..44 && sy in 8..29) v = 240
                    if (sx in 16..30 && sy in 24..28) v = 190
                } else {
                    v = if ((x + y * 2) % 9 < 4) 235 else 15
                    if (x > 28 && y < 18) v = if ((x - y) % 7 < 3) 225 else 20
                }
                val p = (y * w + x) * 4
                val b = v.toByte()
                rgba[p] = b
                rgba[p + 1] = b
                rgba[p + 2] = b
                rgba[p + 3] = 255.toByte()
            }
        }
        return rgba
    }

    @Test
    fun detectsAlignedShiftedAndNudgedFrames() {
        val w = 64
        val h = 36
        val base = makePatternRgba(w, h)
        val baseEdges = AlignmentTracker.computeEdgeMap(base, w, h)

        val aligned = AlignmentTracker.estimateShiftAndScore(
            AlignmentTracker.computeEdgeMap(base, w, h),
            baseEdges,
            w,
            h,
            3,
        )
        assertEquals("aligned", aligned.status)
        assertTrue("Expected score > 0.95, got ${aligned.score}", aligned.score > 0.95f)
        assertTrue("Expected |dxPx| < 0.2, got ${aligned.dxPx}", abs(aligned.dxPx) < 0.2f)
        assertTrue("Expected |dyPx| < 0.2, got ${aligned.dyPx}", abs(aligned.dyPx) < 0.2f)

        val shiftedLive = makePatternRgba(w, h, shiftX = 1, shiftY = -1)
        val shifted = AlignmentTracker.estimateShiftAndScore(
            AlignmentTracker.computeEdgeMap(shiftedLive, w, h),
            baseEdges,
            w,
            h,
            3,
        )
        assertEquals("shifted", shifted.status)
        assertTrue("Expected score > 0.7, got ${shifted.score}", shifted.score > 0.7f)
        assertTrue("Expected dxPx near -1, got ${shifted.dxPx}", abs(shifted.dxPx - (-1f)) < 0.35f)
        assertTrue("Expected dyPx near +1, got ${shifted.dyPx}", abs(shifted.dyPx - 1f) < 0.35f)

        val other = makePatternRgba(w, h, alt = true)
        val nudged = AlignmentTracker.estimateShiftAndScore(
            AlignmentTracker.computeEdgeMap(other, w, h),
            baseEdges,
            w,
            h,
            3,
        )
        assertEquals("nudged", nudged.status)
        assertTrue("Expected score < 0.34, got ${nudged.score}", nudged.score < 0.34f)
    }
}
