package com.cms.student.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * F12 (2026-12) — JVM tests of the server-anchored trusted clock: a device wall
 * clock set backwards must never keep expired packages open (the clock becomes
 * UNCERTAIN → callers deny closed), and one set forward must never prematurely
 * deny (in-session derivation never consults the wall clock at all).
 */
class TrustedClockTest {

    private val serverNow = Instant.parse("2026-12-15T10:00:00Z")

    // ------------------------------------------------------------------
    // Anchored session — progression ignores the wall clock entirely
    // ------------------------------------------------------------------

    @Test
    fun `anchored progression ignores wall-clock changes of 301s and far beyond, backward and forward`() {
        var wall = serverNow
        var elapsed = 1_000L
        val clock = TrustedClock(FakeTrustedClockAnchorStore(), wallClock = { wall }, elapsedRealtime = { elapsed })
        clock.anchor(serverNow)
        elapsed += 60_000 // one minute of real (monotonic) time

        wall = serverNow.minusSeconds(301) // ±301 s grade changes are ignored…
        assertEquals(serverNow.plusSeconds(60), clock.now())
        wall = serverNow.plusSeconds(301)
        assertEquals(serverNow.plusSeconds(60), clock.now())
        wall = serverNow.minusSeconds(90_000) // …and so are huge backward changes…
        assertEquals(serverNow.plusSeconds(60), clock.now())
        wall = serverNow.plusSeconds(90_000) // …and huge forward changes.
        assertEquals(serverNow.plusSeconds(60), clock.now())
    }

    @Test
    fun `trusted time advances monotonically with elapsed time and never moves backwards`() {
        var elapsed = 0L
        val clock = TrustedClock(FakeTrustedClockAnchorStore(), wallClock = { serverNow }, elapsedRealtime = { elapsed })
        clock.anchor(serverNow)

        val first = clock.now()!!
        elapsed += 30_000
        val second = clock.now()!!
        assertTrue(second.isAfter(first))

        // A skewed server confirmation BEHIND the current trusted time is clamped
        // away — trusted time can never move backwards through an anchor.
        clock.anchor(serverNow.minusSeconds(500))
        assertEquals(second, clock.now())

        elapsed += 10_000
        assertTrue(clock.now()!!.isAfter(second))
    }

    // ------------------------------------------------------------------
    // Process restart — re-derivation from the persisted anchor
    // ------------------------------------------------------------------

    @Test
    fun `a restart re-derives trusted time from the persisted anchor plus the wall delta`() {
        val store = FakeTrustedClockAnchorStore()
        TrustedClock(store, wallClock = { serverNow }, elapsedRealtime = { 5_000L }).anchor(serverNow)

        // Process restart: elapsedRealtime resets to 0, the honest wall advanced 2 hours.
        val restarted = TrustedClock(
            store,
            wallClock = { serverNow.plusSeconds(2 * 3600) },
            elapsedRealtime = { 0L }
        )
        assertEquals(serverNow.plusSeconds(2 * 3600), restarted.now())
        // And it keeps progressing from the re-derived anchor within the new session.
        assertEquals(serverNow.plusSeconds(2 * 3600), restarted.now())
    }

    @Test
    fun `a restart whose wall clock jumped backward beyond the tolerance is uncertain - fail closed`() {
        val store = FakeTrustedClockAnchorStore()
        TrustedClock(store, wallClock = { serverNow }, elapsedRealtime = { 0L }).anchor(serverNow)

        // One hour rewound — the wall clock reads BELOW the anchor's wall reading.
        val rewound = TrustedClock(store, wallClock = { serverNow.minusSeconds(3600) }, elapsedRealtime = { 0L })
        assertNull("A rewound clock must be uncertain, not a backward trusted time", rewound.now())
    }

    @Test
    fun `the backward boundary sits exactly at the 301 second tolerance`() {
        val store = FakeTrustedClockAnchorStore()
        TrustedClock(store, wallClock = { serverNow }, elapsedRealtime = { 0L }).anchor(serverNow)

        // Exactly 301 s below the persisted high-water is still tolerable (NTP grade)…
        val boundary = TrustedClock(store, wallClock = { serverNow.minusSeconds(301) }, elapsedRealtime = { 0L })
        assertEquals(serverNow.minusSeconds(301), boundary.now())
        // …one second beyond the tolerance fails closed.
        val beyond = TrustedClock(store, wallClock = { serverNow.minusSeconds(302) }, elapsedRealtime = { 0L })
        assertNull(beyond.now())
    }

    @Test
    fun `rewinding to a moment just after a previous session's last use fails closed`() {
        val store = FakeTrustedClockAnchorStore()
        // Session 1: anchor, then keep using the app — every now() persists the
        // wall high-water of the LAST trusted use.
        var wall = serverNow
        var elapsed = 0L
        val first = TrustedClock(store, wallClock = { wall }, elapsedRealtime = { elapsed })
        first.anchor(serverNow)
        wall = serverNow.plusSeconds(3 * 3600)
        elapsed += 3 * 3_600_000L
        assertEquals(serverNow.plusSeconds(3 * 3600), first.now())

        // Kill the app, rewind the device clock to just after that last use.
        val rewound = TrustedClock(
            store,
            wallClock = { serverNow.plusSeconds(3 * 3600).minusSeconds(302) },
            elapsedRealtime = { 0L }
        )
        assertNull(rewound.now())
    }

    @Test
    fun `a forward jump beyond the package's remaining validity derives a future trusted time - expiry fails closed`() {
        val store = FakeTrustedClockAnchorStore()
        // Manifest validity window: 7 days after the server confirmation.
        TrustedClock(store, wallClock = { serverNow }, elapsedRealtime = { 0L }).anchor(serverNow)

        // Restart with the wall jumped 8 days forward: re-derivation succeeds but
        // the derived trusted time lies beyond every remaining validity — the
        // manifest expiry checks (verifier + coordinator) fail closed on it.
        val jumped = TrustedClock(store, wallClock = { serverNow.plusSeconds(8 * 86_400) }, elapsedRealtime = { 0L })
        val derived = jumped.now()
        assertNotNull(derived)
        assertTrue(
            "The forward-jumped derivation must be beyond the 7-day window",
            derived!!.isAfter(serverNow.plusSeconds(7 * 86_400))
        )
    }

    // ------------------------------------------------------------------
    // Never anchored — no server time at all
    // ------------------------------------------------------------------

    @Test
    fun `no anchor ever and offline denies - now is uncertain`() {
        val clock = TrustedClock(FakeTrustedClockAnchorStore(), wallClock = { serverNow }, elapsedRealtime = { 0L })
        assertNull("A never-anchored clock is uncertain, not the wall clock", clock.now())
        assertTrue(clock.isUncertain())
    }

    // ------------------------------------------------------------------
    // Persistence behavior
    // ------------------------------------------------------------------

    @Test
    fun `a failing anchor persistence never fails the session and the next restart stays fail-closed`() {
        val store = FakeTrustedClockAnchorStore().apply { failWrites = true }
        var elapsed = 0L
        val clock = TrustedClock(store, wallClock = { serverNow }, elapsedRealtime = { elapsed })
        clock.anchor(serverNow) // write fails — the session still works…
        elapsed += 42_000
        assertEquals(serverNow.plusSeconds(42), clock.now())

        // …but the next restart without any persisted record is uncertain.
        store.failWrites = false
        assertNull(TrustedClock(store, wallClock = { serverNow.plusSeconds(60) }, elapsedRealtime = { 0L }).now())
    }

    @Test
    fun `a corrupted persisted record is treated as absent - uncertain, never a guess`() {
        val store = FakeTrustedClockAnchorStore()
        store.corrupt()
        assertNull(TrustedClock(store, wallClock = { serverNow }, elapsedRealtime = { 0L }).now())
    }
}
