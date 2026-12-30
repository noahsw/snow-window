package com.snowwindow.tv

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * Pure-Kotlin brightness-invariant Sobel edge alignment & camera nudge detector.
 * Evaluates normalized cross-correlation (NCC) across small shifts and refines sub-pixel peaks.
 */
object AlignmentTracker {
    data class Result(
        val dxUv: Float,
        val dyUv: Float,
        val dxPx: Float,
        val dyPx: Float,
        val score: Float,
        val status: String, // "aligned" | "shifted" | "nudged"
    )

    fun computeEdgeMap(rgba: ByteArray, w: Int, h: Int): FloatArray {
        val gray = FloatArray(w * h)
        var i = 0
        var p = 0
        while (i < w * h && p + 2 < rgba.size) {
            val r = rgba[p].toInt() and 0xFF
            val g = rgba[p + 1].toInt() and 0xFF
            val b = rgba[p + 2].toInt() and 0xFF
            gray[i] = r * 0.299f + g * 0.587f + b * 0.114f
            i++
            p += 4
        }

        val edges = FloatArray(w * h)
        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val idx = row + x
                val gx = -gray[idx - w - 1] + gray[idx - w + 1] -
                    2f * gray[idx - 1] + 2f * gray[idx + 1] -
                    gray[idx + w - 1] + gray[idx + w + 1]
                val gy = -gray[idx - w - 1] - 2f * gray[idx - w] - gray[idx - w + 1] +
                    gray[idx + w - 1] + 2f * gray[idx + w] + gray[idx + w + 1]
                edges[idx] = hypot(gx, gy)
            }
        }
        return edges
    }

    private fun nccAtShift(live: FloatArray, base: FloatArray, w: Int, h: Int, dx: Int, dy: Int, margin: Int): Float {
        var sumA = 0.0
        var sumB = 0.0
        var count = 0
        for (y in margin until h - margin) {
            val by = y + dy
            for (x in margin until w - margin) {
                sumA += live[y * w + x]
                sumB += base[by * w + (x + dx)]
                count++
            }
        }
        if (count == 0) return 0f
        val meanA = sumA / count
        val meanB = sumB / count

        var num = 0.0
        var denA = 0.0
        var denB = 0.0
        for (y in margin until h - margin) {
            val by = y + dy
            for (x in margin until w - margin) {
                val da = live[y * w + x] - meanA
                val db = base[by * w + (x + dx)] - meanB
                num += da * db
                denA += da * da
                denB += db * db
            }
        }
        val denom = sqrt(denA * denB)
        return if (denom > 1e-5) (num / denom).toFloat() else 0f
    }

    private fun parabolicPeak(left: Float, center: Float, right: Float): Float {
        val denom = left - 2f * center + right
        if (abs(denom) < 1e-6f) return 0f
        return (0.5f * (left - right) / denom).coerceIn(-0.5f, 0.5f)
    }

    fun estimateShiftAndScore(liveEdges: FloatArray, baseEdges: FloatArray, w: Int, h: Int, maxShift: Int = 3): Result {
        val margin = maxShift + 1
        val grid = maxShift * 2 + 1
        val scores = FloatArray(grid * grid)

        var bestDx = 0
        var bestDy = 0
        var bestScore = -1f
        for (dy in -maxShift..maxShift) {
            for (dx in -maxShift..maxShift) {
                val s = nccAtShift(liveEdges, baseEdges, w, h, dx, dy, margin)
                scores[(dy + maxShift) * grid + (dx + maxShift)] = s
                if (s > bestScore) {
                    bestScore = s
                    bestDx = dx
                    bestDy = dy
                }
            }
        }

        val subDx = if (bestDx in (-maxShift + 1) until maxShift) {
            val l = scores[(bestDy + maxShift) * grid + (bestDx - 1 + maxShift)]
            val r = scores[(bestDy + maxShift) * grid + (bestDx + 1 + maxShift)]
            parabolicPeak(l, bestScore, r)
        } else 0f

        val subDy = if (bestDy in (-maxShift + 1) until maxShift) {
            val t = scores[(bestDy - 1 + maxShift) * grid + (bestDx + maxShift)]
            val b = scores[(bestDy + 1 + maxShift) * grid + (bestDx + maxShift)]
            parabolicPeak(t, bestScore, b)
        } else 0f

        val dxPx = bestDx + subDx
        val dyPx = bestDy + subDy
        val dxUv = dxPx / w.coerceAtLeast(1)
        // OpenGL FBO readback already has row 0 at bottom (uv.y = 0)
        val dyUv = dyPx / h.coerceAtLeast(1)

        val status = when {
            bestScore < 0.34f -> "nudged"
            hypot(dxPx, dyPx) > 0.35f -> "shifted"
            else -> "aligned"
        }

        return Result(dxUv, dyUv, dxPx, dyPx, bestScore, status)
    }
}
