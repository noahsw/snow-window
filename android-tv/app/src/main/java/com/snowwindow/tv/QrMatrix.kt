package com.snowwindow.tv

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.abs

/**
 * Pure-Kotlin ISO/IEC 18004 Byte-Mode QR Code generator (Versions 1-4, EC Level L).
 * Encodes up to 78 UTF-8 bytes — ideal for LAN URLs with pairing PIN.
 */
object QrMatrix {
    data class Spec(val version: Int, val size: Int, val dataCodewords: Int, val ecCodewords: Int, val align: IntArray)
    data class Matrix(val version: Int, val size: Int, val maskId: Int, val modules: Array<IntArray>)

    private val SPECS = arrayOf(
        Spec(1, 21, 19, 7, intArrayOf()),
        Spec(2, 25, 34, 10, intArrayOf(6, 18)),
        Spec(3, 29, 55, 15, intArrayOf(6, 22)),
        Spec(4, 33, 80, 20, intArrayOf(6, 26)),
    )

    private val EXP = IntArray(512)
    private val LOG = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            EXP[i] = x
            LOG[x] = i
            x = x shl 1
            if ((x and 0x100) != 0) x = x xor 0x11d
        }
        for (i in 255 until 512) {
            EXP[i] = EXP[i - 255]
        }
    }

    private fun gfMul(a: Int, b: Int): Int = if (a == 0 || b == 0) 0 else EXP[LOG[a] + LOG[b]]

    private fun polyMul(a: IntArray, b: IntArray): IntArray {
        val res = IntArray(a.size + b.size - 1)
        for (i in a.indices) {
            for (j in b.indices) {
                res[i + j] = res[i + j] xor gfMul(a[i], b[j])
            }
        }
        return res
    }

    private fun rsEncode(data: IntArray, ecCount: Int): IntArray {
        var gen = intArrayOf(1)
        for (i in 0 until ecCount) gen = polyMul(gen, intArrayOf(1, EXP[i]))
        val msg = IntArray(data.size + ecCount)
        data.copyInto(msg, 0)
        for (i in data.indices) {
            val coef = msg[i]
            if (coef == 0) continue
            for (j in gen.indices) {
                msg[i + j] = msg[i + j] xor gfMul(gen[j], coef)
            }
        }
        return msg.copyOfRange(data.size, msg.size)
    }

    // BCH(15, 5) format info with generator 0x537 and XOR mask 0x5412. EC Level L = 0b01.
    fun computeFormatBits(ecBits: Int, maskId: Int): Int {
        val data = ((ecBits and 0x3) shl 3) or (maskId and 0x7)
        var rem = data shl 10
        for (i in 14 downTo 10) {
            if ((rem and (1 shl i)) != 0) {
                rem = rem xor (0x537 shl (i - 10))
            }
        }
        return ((data shl 10) or rem) xor 0x5412
    }

    fun encode(text: String): Matrix {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val spec = SPECS.firstOrNull { bytes.size + 2 <= it.dataCodewords }
            ?: throw IllegalArgumentException("QR payload too long (${bytes.size} bytes)")

        val bits = ArrayList<Int>(spec.dataCodewords * 8)
        fun push(value: Int, count: Int) {
            for (i in count - 1 downTo 0) bits.add((value ushr i) and 1)
        }

        push(0b0100, 4) // Byte mode
        push(bytes.size, 8)
        for (b in bytes) push(b.toInt() and 0xFF, 8)

        val maxBits = spec.dataCodewords * 8
        push(0, minOf(4, maxBits - bits.size))
        while (bits.size % 8 != 0) bits.add(0)

        val data = IntArray(spec.dataCodewords)
        val dataLen = bits.size / 8
        for (i in 0 until dataLen) {
            var v = 0
            for (b in 0 until 8) v = (v shl 1) or bits[i * 8 + b]
            data[i] = v
        }
        val pads = intArrayOf(0xec, 0x11)
        for (i in dataLen until spec.dataCodewords) data[i] = pads[(i - dataLen) % 2]

        val ec = rsEncode(data, spec.ecCodewords)
        val full = IntArray(data.size + ec.size)
        data.copyInto(full, 0)
        ec.copyInto(full, data.size)

        val n = spec.size
        val base = Array(n) { IntArray(n) }
        val reserved = Array(n) { BooleanArray(n) }

        fun setRes(r: Int, c: Int, dark: Boolean) {
            if (r < 0 || c < 0 || r >= n || c >= n) return
            base[r][c] = if (dark) 1 else 0
            reserved[r][c] = true
        }

        fun finder(top: Int, left: Int) {
            for (dr in -1..7) {
                for (dc in -1..7) {
                    val outer = dr in 0..6 && dc in 0..6
                    val ring = dr == 0 || dr == 6 || dc == 0 || dc == 6
                    val center = dr in 2..4 && dc in 2..4
                    setRes(top + dr, left + dc, outer && (ring || center))
                }
            }
        }

        finder(0, 0)
        finder(0, n - 7)
        finder(n - 7, 0)

        for (i in 8 until n - 8) {
            val d = i % 2 == 0
            setRes(6, i, d)
            setRes(i, 6, d)
        }

        for (r in spec.align) {
            for (c in spec.align) {
                if ((r < 9 && c < 9) || (r < 9 && c >= n - 9) || (r >= n - 9 && c < 9)) continue
                for (dr in -2..2) {
                    for (dc in -2..2) {
                        setRes(r + dr, c + dc, maxOf(abs(dr), abs(dc)) != 1)
                    }
                }
            }
        }

        setRes(4 * spec.version + 9, 8, true)

        fun writeFormat(mat: Array<IntArray>, maskId: Int) {
            val fb = computeFormatBits(0b01, maskId)
            fun bit(i: Int) = (fb ushr i) and 1
            for (i in 0..5) { mat[8][i] = bit(14 - i); reserved[8][i] = true }
            mat[8][7] = bit(8); reserved[8][7] = true
            mat[8][8] = bit(7); reserved[8][8] = true
            mat[7][8] = bit(6); reserved[7][8] = true
            for (i in 9..14) { mat[14 - i][8] = bit(14 - i); reserved[14 - i][8] = true }
            for (i in 0..6) { mat[n - 1 - i][8] = bit(i); reserved[n - 1 - i][8] = true }
            for (i in 7..14) { mat[8][n - 15 + i] = bit(i); reserved[8][n - 15 + i] = true }
        }

        writeFormat(base, 0)

        var bitIdx = 0
        val totalBits = full.size * 8
        var upward = true
        var col = n - 1
        while (col > 0) {
            if (col == 6) col--
            for (step in 0 until n) {
                val r = if (upward) n - 1 - step else step
                for (dc in 0..1) {
                    val c = col - dc
                    if (reserved[r][c]) continue
                    val b = if (bitIdx < totalBits) (full[bitIdx ushr 3] ushr (7 - (bitIdx and 7))) and 1 else 0
                    bitIdx++
                    base[r][c] = b
                }
            }
            upward = !upward
            col -= 2
        }

        var bestMat = base
        var bestMask = 0
        var bestScore = Int.MAX_VALUE
        for (mask in 0..7) {
            val cand = Array(n) { r -> base[r].clone() }
            for (r in 0 until n) {
                for (c in 0 until n) {
                    if (!reserved[r][c] && maskPred(mask, r, c)) cand[r][c] = cand[r][c] xor 1
                }
            }
            writeFormat(cand, mask)
            val s = penalty(cand, n)
            if (s < bestScore) {
                bestScore = s
                bestMat = cand
                bestMask = mask
            }
        }
        return Matrix(spec.version, n, bestMask, bestMat)
    }

    private fun maskPred(mask: Int, r: Int, c: Int): Boolean = when (mask) {
        0 -> (r + c) % 2 == 0
        1 -> r % 2 == 0
        2 -> c % 3 == 0
        3 -> (r + c) % 3 == 0
        4 -> (r / 2 + c / 3) % 2 == 0
        5 -> ((r * c) % 2) + ((r * c) % 3) == 0
        6 -> (((r * c) % 2) + ((r * c) % 3)) % 2 == 0
        7 -> (((r + c) % 2) + ((r * c) % 3)) % 2 == 0
        else -> false
    }

    private fun penalty(m: Array<IntArray>, n: Int): Int {
        var score = 0
        for (r in 0 until n) {
            var run = 1
            for (c in 1 until n) {
                if (m[r][c] == m[r][c - 1]) run++ else { if (run >= 5) score += 3 + (run - 5); run = 1 }
            }
            if (run >= 5) score += 3 + (run - 5)
        }
        for (c in 0 until n) {
            var run = 1
            for (r in 1 until n) {
                if (m[r][c] == m[r - 1][c]) run++ else { if (run >= 5) score += 3 + (run - 5); run = 1 }
            }
            if (run >= 5) score += 3 + (run - 5)
        }
        for (r in 0 until n - 1) {
            for (c in 0 until n - 1) {
                val v = m[r][c]
                if (v == m[r][c + 1] && v == m[r + 1][c] && v == m[r + 1][c + 1]) score += 3
            }
        }
        var dark = 0
        for (r in 0 until n) for (c in 0 until n) dark += m[r][c]
        val pct = (dark * 100.0) / (n * n)
        score += (abs(pct - 50.0) / 5.0).toInt() * 10
        return score
    }

    fun toBitmap(text: String, sizePx: Int = 264, margin: Int = 4): Bitmap {
        val mat = encode(text)
        val total = mat.size + margin * 2
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val dark = Color.parseColor("#0D1117")
        val light = Color.parseColor("#F4F7FB")
        val pixels = IntArray(sizePx * sizePx)
        for (y in 0 until sizePx) {
            val my = (y * total) / sizePx - margin
            for (x in 0 until sizePx) {
                val mx = (x * total) / sizePx - margin
                val isDark = my in 0 until mat.size && mx in 0 until mat.size && mat.modules[my][mx] == 1
                pixels[y * sizePx + x] = if (isDark) dark else light
            }
        }
        bmp.setPixels(pixels, 0, sizePx, 0, 0, sizePx, sizePx)
        return bmp
    }
}
