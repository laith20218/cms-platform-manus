package com.cms.student.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/**
 * Owner decision (offline follow-up) — the SHARED 10 GiB quota with NO automatic
 * eviction: the capacity math of the new [CacheQuota] (fits/isWithinCap) and the
 * exact cap constant. A download that does not fit is REFUSED by the caller;
 * existing content is never evicted to make room.
 */
class CacheQuotaTest {

    @Test
    fun `the cap is exactly 10 GiB`() {
        assertEquals(10_737_418_240L, CachePolicy.MAX_CACHE_BYTES)
        assertEquals(10_737_418_240L, CacheQuota().capBytes())
    }

    @Test
    fun `fits accepts a total within the cap`() {
        val quota = CacheQuota(maxBytes = 100)
        assertTrue(quota.fits(usedBytes = 60, incomingBytes = 40))
        assertTrue(quota.fits(usedBytes = 0, incomingBytes = 100))
        assertTrue(quota.fits(usedBytes = 100, incomingBytes = 0))
    }

    @Test
    fun `fits rejects a total above the cap`() {
        val quota = CacheQuota(maxBytes = 100)
        assertFalse(quota.fits(usedBytes = 60, incomingBytes = 41))
        assertFalse(quota.fits(usedBytes = 101, incomingBytes = 0))
    }

    @Test
    fun `fits rejects negative inputs (defensive)`() {
        val quota = CacheQuota(maxBytes = 100)
        assertFalse(quota.fits(usedBytes = -1, incomingBytes = 10))
        assertFalse(quota.fits(usedBytes = 10, incomingBytes = -1))
    }

    @Test
    fun `isWithinCap reflects the bound`() {
        val quota = CacheQuota(maxBytes = 100)
        assertTrue(quota.isWithinCap(100))
        assertFalse(quota.isWithinCap(101))
    }

    @Test
    fun `the planner never exposes an eviction API (no automatic eviction by construction)`() {
        // Owner decision: no planEviction/EvictionPlan members may exist on the
        // planner — the design itself now forbids automatic eviction.
        val members = CacheQuota::class.java.declaredMethods.map { it.name }.toSet()
        assertTrue(members.none { it.contains("evict", ignoreCase = true) })
    }
}
