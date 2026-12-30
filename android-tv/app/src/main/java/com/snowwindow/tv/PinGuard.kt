package com.snowwindow.tv

import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Constant-time PIN verifier with per-IP sliding-window rate limiting
 * (blocks an IP for 60 seconds after 6 failed attempts within 60 seconds).
 */
class PinGuard(
    @Volatile private var expectedPin: String,
    private val maxFailures: Int = 6,
    private val windowMs: Long = 60_000L,
    private val lockoutMs: Long = 60_000L,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    enum class CheckResult { OK, INVALID, RATE_LIMITED }

    private data class Bucket(
        val failures: MutableList<Long> = mutableListOf(),
        var lockedUntil: Long = 0L,
    )

    private val buckets = ConcurrentHashMap<String, Bucket>()

    fun updatePin(newPin: String) {
        expectedPin = newPin
        buckets.clear()
    }

    fun getPin(): String = expectedPin

    fun check(clientIp: String, suppliedPin: String): CheckResult {
        val now = clock()
        val bucket = buckets.computeIfAbsent(clientIp) { Bucket() }

        synchronized(bucket) {
            if (bucket.lockedUntil > now) {
                return CheckResult.RATE_LIMITED
            }
            bucket.failures.removeAll { now - it > windowMs }

            val a = expectedPin.toByteArray(Charsets.UTF_8)
            val b = suppliedPin.toByteArray(Charsets.UTF_8)
            if (a.isNotEmpty() && MessageDigest.isEqual(a, b)) {
                bucket.failures.clear()
                return CheckResult.OK
            }

            bucket.failures.add(now)
            if (bucket.failures.size >= maxFailures) {
                bucket.lockedUntil = now + lockoutMs
                return CheckResult.RATE_LIMITED
            }
            return CheckResult.INVALID
        }
    }
}
