package com.snowwindow.tv

import org.junit.Assert.assertEquals
import org.junit.Test

class PinGuardTest {
    @Test
    fun enforcesConstantTimeCheckRateLimitLockoutAndPinRotation() {
        var now = 10_000L
        val guard = PinGuard(
            expectedPin = "1234",
            maxFailures = 6,
            windowMs = 60_000L,
            lockoutMs = 60_000L,
            clock = { now },
        )

        assertEquals(PinGuard.CheckResult.OK, guard.check("192.168.1.10", "1234"))

        // First 5 wrong attempts return INVALID
        repeat(5) {
            assertEquals(PinGuard.CheckResult.INVALID, guard.check("192.168.1.10", "0000"))
        }

        // 6th wrong attempt triggers 60s lockout
        assertEquals(PinGuard.CheckResult.RATE_LIMITED, guard.check("192.168.1.10", "0000"))
        // Even the correct PIN is blocked during active lockout
        assertEquals(PinGuard.CheckResult.RATE_LIMITED, guard.check("192.168.1.10", "1234"))
        // Different IP is unaffected
        assertEquals(PinGuard.CheckResult.OK, guard.check("192.168.1.11", "1234"))

        // After 61s lockout expires, valid PIN works again
        now += 61_000L
        assertEquals(PinGuard.CheckResult.OK, guard.check("192.168.1.10", "1234"))

        // Trigger lockout again, then rotate PIN -> old PIN rejected, lockout cleared, new PIN accepted
        repeat(6) {
            guard.check("192.168.1.10", "9999")
        }
        assertEquals(PinGuard.CheckResult.RATE_LIMITED, guard.check("192.168.1.10", "1234"))
        guard.updatePin("9876")
        assertEquals(PinGuard.CheckResult.INVALID, guard.check("192.168.1.10", "1234"))
        assertEquals(PinGuard.CheckResult.OK, guard.check("192.168.1.10", "9876"))
    }
}
