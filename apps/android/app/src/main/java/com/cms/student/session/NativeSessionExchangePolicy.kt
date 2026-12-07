package com.cms.student.session

/**
 * Offline follow-up (Owner decisions, reqs. 13 + 22) — the NATIVE SESSION
 * EXCHANGE policy, pure so it is unit-testable on the JVM:
 *
 *  - REUSE until expiry: the exchanged 24-hour access-only session is used for
 *    every bridge call that needs it — the exchange itself never re-runs per
 *    request (the bound session answers instead).
 *  - RENEW only when required: a fresh exchange runs only when no session is
 *    bound (or the bound one is dead), never on a schedule.
 *  - BACKOFF, no retry loop: after any exchange ATTEMPT (success or failure),
 *    no further attempt for [windowMs] (default 60 s). One attempt per bridge
 *    call that needs a session; a refused exchange falls back to the caller's
 *    raw-token path.
 */
class NativeSessionExchangePolicy(
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private var lastAttemptAtMs: Long? = null

    /** True when a new exchange attempt may run NOW (outside the backoff window). */
    @Synchronized
    fun shouldAttempt(): Boolean {
        val now = clock()
        val lastAttempt = lastAttemptAtMs
        if (lastAttempt != null && now - lastAttempt < windowMs) return false
        lastAttemptAtMs = now
        return true
    }

    companion object {
        const val DEFAULT_WINDOW_MS = 60_000L
    }
}
