package com.snowwindow.tv

import org.junit.Assert.assertEquals
import org.junit.Test

class QrMatrixTest {
    @Test
    fun formatBitsMatchIsoStandard() {
        assertEquals(0x77c4, QrMatrix.computeFormatBits(0b01, 0))
        assertEquals(0x72f3, QrMatrix.computeFormatBits(0b01, 1))
        assertEquals(0x7daa, QrMatrix.computeFormatBits(0b01, 2))
    }

    @Test
    fun encodesTvPairingUrlWithValidFindersAndDarkModule() {
        val url = "http://192.168.1.42:8080/?pin=4821"
        val qr = QrMatrix.encode(url)
        assertEquals(3, qr.version) // 34 bytes exceeds v2's 32-byte data limit
        assertEquals(29, qr.size)

        fun assertFinder(r0: Int, c0: Int) {
            for (r in 0..6) {
                for (c in 0..6) {
                    val expected = if (r == 0 || r == 6 || c == 0 || c == 6 || (r in 2..4 && c in 2..4)) 1 else 0
                    assertEquals("finder mismatch at (${r0 + r},${c0 + c})", expected, qr.modules[r0 + r][c0 + c])
                }
            }
        }
        assertFinder(0, 0)
        assertFinder(0, qr.size - 7)
        assertFinder(qr.size - 7, 0)
        assertEquals(1, qr.modules[4 * qr.version + 9][8])
    }
}
