package com.cms.student.security

import android.os.SystemClock
import java.time.Duration
import java.time.Instant

/**
 * F12 (2026-12) — the persisted server-time anchor a [TrustedClock] re-derives
 * from after a process restart.
 *
 *  - [serverConfirmedAt]: the SERVER-provided time of the last successful server
 *    interaction (HTTP `Date` header when the server sends one, else the
 *    documented response-arrival reading — see [TrustedClock.anchor]);
 *  - [anchoredWallClock]: the DEVICE wall-clock reading taken at the SAME moment
 *    as [serverConfirmedAt] — together they pin the (device→server) clock offset
 *    at the anchor instant, so a restart re-derives trusted time from the
 *    wall-clock DELTA, never from an absolute (possibly wrong) wall reading;
 *  - [wallClockHighWater]: the highest device wall-clock reading persisted since
 *    the last server anchor — RESET by every fresh anchor (a server confirmation
 *    re-baselines the rewind detector) and advanced on every trusted `now()`
 *    evaluation, never lowered in between. A restart whose wall clock reads
 *    more than [TrustedClock.CLOCK_SKEW_TOLERANCE] BELOW this mark is a
 *    rewound/jumped-back clock and fails CLOSED (uncertain) until a fresh
 *    server anchor is obtained.
 */
data class TrustedClockAnchor(
    val serverConfirmedAt: Instant,
    val anchoredWallClock: Instant,
    val wallClockHighWater: Instant
)

/**
 * Persistence seam for [TrustedClockAnchor]. Production uses
 * [EncryptedTrustedClockAnchorStore] (EncryptedSharedPreferences, the same
 * pattern as the installation identity); JVM tests use in-memory fakes.
 */
interface TrustedClockAnchorStore {
    fun read(): TrustedClockAnchor?

    /** Persists the anchor; returns false when persistence failed (never throws). */
    fun write(anchor: TrustedClockAnchor): Boolean
}

/**
 * F12 — clock-skew-tolerant but FAIL-CLOSED offline expiry.
 *
 * Every offline expiry decision (manifest `issuedAt`/`expiresAt`, revocation
 * freshness) must consume time from THIS clock, never from `Instant.now()`
 * alone: a device wall clock set BACKWARDS would keep expired packages open
 * indefinitely, and one set FORWARD would prematurely deny valid ones. The
 * original finding pins a ±301-second skew boundary
 * ([CLOCK_SKEW_TOLERANCE_SECONDS]).
 *
 * How trusted time is derived:
 *
 *  1. ANCHORED SESSION — after EVERY successful server interaction
 *     ([HttpsOfflinePackageClient] calls [anchor]), trusted time advances purely
 *     from the monotonic `SystemClock.elapsedRealtime()` delta since the anchor.
 *     The wall clock is NEVER consulted for time derivation while the process
 *     lives; a user changing the device clock mid-session cannot move trusted
 *     time at all.
 *
 *  2. PROCESS RESTART — `elapsedRealtime` resets, so the persisted anchor is
 *     re-loaded and trusted time is re-derived as
 *     `serverConfirmedAt + (wallNow − anchoredWallClock)` — a BOUNDED
 *     wall-clock DELTA that is only accepted while the wall clock agrees with
 *     the persisted [TrustedClockAnchor.wallClockHighWater] within the tolerance
 *     window: a wall clock that jumped BACKWARD (reads more than the tolerance
 *     below the highest wall reading persisted since the last server anchor —
 *     including rewinding to a past anchor to resurrect an expired package)
 *     makes the clock UNCERTAIN (fail closed: no trusted time → deny opening
 *     until a fresh server anchor). A wall clock jumped FORWARD derives a
 *     future trusted time, and the manifest expiry checks then fail closed
 *     exactly as they do for any genuinely expired package.
 *
 *  3. NEVER ANCHORED — no in-process anchor and nothing persisted (fresh
 *     install, offline) → UNCERTAIN → deny.
 *
 * [now] returns `null` for UNCERTAIN; callers must deny on null (fail closed).
 * The device wall clock is read only (a) at anchors/persisted-high-water
 * maintenance — a monotonic max that can only make a later restart MORE certain
 * to fail closed — and (b) once per restart for the bounded re-derivation.
 */
class TrustedClock(
    private val store: TrustedClockAnchorStore,
    private val wallClock: () -> Instant = Instant::now,
    private val elapsedRealtime: () -> Long = SystemClock::elapsedRealtime
) {
    private val lock = Any()

    /** In-process anchor: the trusted time at [anchoredElapsed]. Null until the first anchor/re-derivation. */
    private var session: SessionAnchor? = null

    /** In-process mirror of the persisted wall-clock high-water (rewind detector). */
    private var wallClockHighWater: Instant? = null

    private class SessionAnchor(val serverConfirmedAt: Instant, val anchoredElapsed: Long)

    /**
     * F12 — records a SERVER-CONFIRMED time as the anchor of all subsequent
     * trusted-time derivation. Called after every successful server interaction
     * (login, token refresh, entitlement, package download, status
     * confirmation, sync response).
     *
     * Monotonic clamp: a server confirmation older than the current trusted
     * time (server clock skew behind the device's trusted progression) can
     * never move trusted time backwards — otherwise a skewed confirmation could
     * re-open an already-expired package.
     */
    fun anchor(serverTime: Instant) {
        synchronized(lock) {
            val elapsed = elapsedRealtime()
            val wall = wallClock()
            val current = sessionNowLocked(elapsed)
            val confirmedAt = if (current != null && current.isAfter(serverTime)) current else serverTime
            session = SessionAnchor(confirmedAt, elapsed)
            // A fresh server confirmation RE-BASELINES the rewind detector: the
            // record's high-water becomes THIS anchor's wall reading. The server
            // just vouched for the time, so rewinds below the NEW anchor wall are
            // still caught — and a poisoned earlier high-water (e.g. from a
            // once-wildly-future wall reading the user later fixed) cannot brick
            // offline use forever: reconnecting once clears it.
            wallClockHighWater = wall
            // A failed persistence never fails the interaction: the in-process
            // anchor still governs this session, and a restart without the
            // persisted record fails CLOSED (uncertain), never open.
            store.write(TrustedClockAnchor(confirmedAt, wall, wall))
        }
    }

    /**
     * The trusted 'now', or NULL = uncertain (fail closed):
     *  - never anchored (fresh install + offline), or
     *  - after a restart, the device wall clock contradicts the persisted
     *    anchor beyond the ±[CLOCK_SKEW_TOLERANCE_SECONDS] window (rewound /
     *    jumped backward below the persisted high-water mark).
     */
    fun now(): Instant? = synchronized(lock) {
        if (session != null) {
            val now = sessionNowLocked(elapsedRealtime())
            if (now != null) persistHighWaterLocked()
            now
        } else {
            rederiveAfterRestart()
        }
    }

    /** True when no trusted time can be derived — callers surface the honest deny. */
    fun isUncertain(): Boolean = now() == null

    /**
     * Restart re-derivation (no in-process anchor): the persisted anchor plus a
     * bounded wall-clock DELTA, accepted only while the wall clock agrees with
     * the persisted high-water within the tolerance window.
     */
    private fun rederiveAfterRestart(): Instant? {
        val persisted = store.read() ?: return null // never anchored + offline → uncertain
        val wall = wallClock()
        if (wall.isBefore(persisted.wallClockHighWater.minus(CLOCK_SKEW_TOLERANCE))) {
            // Wall clock jumped BACKWARD (rewound below the highest reading this
            // installation ever persisted) — uncertain until a fresh server anchor.
            return null
        }
        val derived = persisted.serverConfirmedAt.plusMillis(
            Duration.between(persisted.anchoredWallClock, wall).toMillis()
        )
        session = SessionAnchor(derived, elapsedRealtime())
        // The persisted high-water NEVER regresses on this path (only a fresh
        // server anchor may re-baseline it): a restart at a wall reading more
        // than the tolerance below the highest ever persisted cannot walk the
        // detector down 301 s at a time — it is uncertain, full stop.
        val high = maxOf(wall, persisted.wallClockHighWater)
        wallClockHighWater = high
        store.write(persisted.copy(wallClockHighWater = high))
        return derived
    }

    /** Trusted time from the session anchor: serverConfirmedAt + monotonic elapsed delta. */
    private fun sessionNowLocked(elapsed: Long): Instant? {
        val active = session ?: return null
        val deltaMillis = (elapsed - active.anchoredElapsed).coerceAtLeast(0)
        return active.serverConfirmedAt.plusMillis(deltaMillis)
    }

    /**
     * Persists the advanced high-water so the NEXT restart detects rewinds to
     * any moment after the last anchor. Only the high-water is refreshed (never
     * lowered): the server anchor pair stays the LAST SERVER CONFIRMATION.
     */
    private fun persistHighWaterLocked() {
        val wall = wallClock()
        val persisted = store.read() ?: return
        val high = maxOf(wall, persisted.wallClockHighWater, wallClockHighWater ?: wall)
        wallClockHighWater = high
        if (high.isAfter(persisted.wallClockHighWater)) {
            store.write(persisted.copy(wallClockHighWater = high))
        }
    }

    companion object {
        /**
         * F12 — the pinned clock-skew tolerance (±301 s, the finding's
         * boundary). Bounds the wall-clock disagreement a restart accepts below
         * the persisted high-water (NTP-grade corrections stay usable; larger
         * rewinds are uncertain), and the future-issuance slack the verifier
         * accepts on `issuedAt` (a manifest issued within the tolerance ahead
         * of trusted time — HTTP `Date` headers truncate to whole seconds — is
         * still valid; beyond it fails closed).
         */
        const val CLOCK_SKEW_TOLERANCE_SECONDS = 301L

        val CLOCK_SKEW_TOLERANCE: Duration = Duration.ofSeconds(CLOCK_SKEW_TOLERANCE_SECONDS)
    }
}
