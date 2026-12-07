package com.cms.student.session

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Offline follow-up (reqs. 13 + 22) — the native-session exchange backoff:
 * one attempt per 60-second window, no retry loop. Renewal happens only when a
 * bridge call needs a session and none is bound (the exchanged session is
 * REUSED until it expires).
 */
class NativeSessionExchangePolicyTest {

    private var nowMs = 0L
    private val policy = NativeSessionExchangePolicy(windowMs = 60_000L, clock = { nowMs })

    @Test
    fun `the first attempt is allowed`() {
        assertTrue(policy.shouldAttempt())
    }

    @Test
    fun `a second attempt inside the window is refused`() {
        assertTrue(policy.shouldAttempt())
        nowMs = 59_999
        assertFalse("no retry loop — the backoff window throttles repeat attempts", policy.shouldAttempt())
    }

    @Test
    fun `an attempt after the window is allowed again`() {
        assertTrue(policy.shouldAttempt())
        nowMs = 60_000
        assertTrue(policy.shouldAttempt())
        nowMs = 60_001
        assertFalse(policy.shouldAttempt())
    }

    @Test
    fun `a failed attempt still opens the full window (failure is not retried immediately)`() {
        assertTrue(policy.shouldAttempt())
        nowMs = 5_000
        assertFalse("even a FAILED exchange waits out the window (no retry loop)", policy.shouldAttempt())
    }

    @Test
    fun `success and failure use the same single-slot window`() {
        assertTrue(policy.shouldAttempt())
        nowMs = 30_000
        assertFalse(policy.shouldAttempt())
        nowMs = 90_000
        assertTrue(policy.shouldAttempt())
        nowMs = 130_000
        assertFalse("the previous allowed attempt was only 40 seconds ago", policy.shouldAttempt())
        nowMs = 150_000
        assertTrue("the full 60-second window has elapsed", policy.shouldAttempt())
        nowMs = 150_001
        assertFalse(policy.shouldAttempt())
    }
}
