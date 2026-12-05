package com.cms.student.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicLong

/**
 * F5 remediation (audit C1) — the shared cross-store quota reservation ledger.
 *
 * Locks the owner requirement: the COMBINED offline storage maximum is exactly
 * 10,737,418,240 bytes across all saved content and storage formats, and
 * concurrent downloads (media + course episodes + packages on three independent
 * executors) may never jointly overshoot it — reservation-before-write, atomic
 * across stores, incremental accounting for unknown lengths, released on abort.
 */
class SharedQuotaLedgerTest {

    private fun ledger(
        used: AtomicLong,
        max: Long = CachePolicy.MAX_CACHE_BYTES,
        availableDisk: AtomicLong = AtomicLong(Long.MAX_VALUE),
    ) = SharedQuotaLedger(
        maxBytes = max,
        usedBytes = { used.get() },
        availableDiskBytes = { availableDisk.get() },
        diskFloorBytes = CachePolicy.DISK_FLOOR_BYTES,
    )

    @Test
    fun `the combined cap stays the owner-approved binary 10 GiB`() {
        assertEquals(10_737_418_240L, CachePolicy.MAX_CACHE_BYTES)
        assertEquals(10L * 1024 * 1024 * 1024, CachePolicy.MAX_CACHE_BYTES)
    }

    @Test
    fun `a reservation grows atomically and is refused beyond the combined cap`() {
        val used = AtomicLong(0)
        val quota = ledger(used, max = 1_000)
        assertTrue(quota.begin("media-a"))
        assertTrue(quota.grow("media-a", 600))
        // A second store racing its check at the same moment: 600 + 500 > 1000.
        assertTrue(quota.begin("course-b"))
        assertFalse(quota.grow("course-b", 500))
        // The refused store never wrote anything; its reservation stays releasable.
        quota.release("course-b")
        assertEquals(600L, quota.reservedBytes())
        // The winner can still grow inside the cap.
        assertTrue(quota.grow("media-a", 400))
        assertEquals(1_000L, quota.reservedBytes())
        quota.release("media-a")
        assertEquals(0L, quota.reservedBytes())
    }

    @Test
    fun `on-disk usage is part of the projection - a nearly full budget refuses even a small reservation`() {
        val used = AtomicLong(900)
        val quota = ledger(used, max = 1_000)
        assertTrue(quota.begin("media-a"))
        // 900 on disk + 100 reserved = exactly the cap.
        assertTrue(quota.grow("media-a", 100))
        // As the on-disk usage grows past the cap, the SAME reservation cannot grow further.
        used.set(950)
        assertFalse(quota.grow("media-a", 60)) // 950 + 100 + 60 > 1000
        quota.release("media-a")
    }

    @Test
    fun `the disk floor refuses the begin and the growth`() {
        val used = AtomicLong(0)
        val availableDisk = AtomicLong(CachePolicy.DISK_FLOOR_BYTES)
        val quota = ledger(used, availableDisk = availableDisk)
        // Exactly at the floor: allowed (the floor is an exclusive bound).
        assertTrue(quota.begin("media-a"))
        quota.release("media-a")
        // Below the floor: refused outright.
        availableDisk.set(CachePolicy.DISK_FLOOR_BYTES - 1)
        assertFalse(quota.begin("media-b"))
        // A growth that would drop the device below the floor: refused.
        availableDisk.set(CachePolicy.DISK_FLOOR_BYTES + 10)
        assertTrue(quota.begin("media-c"))
        assertFalse(quota.grow("media-c", 64)) // available - 64 < floor
        quota.release("media-c")
    }

    @Test
    fun `grow of an unknown reservation or a negative delta is refused`() {
        val quota = ledger(AtomicLong(0))
        assertFalse(quota.grow("never-began", 10))
        assertTrue(quota.begin("a"))
        assertFalse(quota.grow("a", -5))
        quota.release("a")
    }

    @Test
    fun `release is idempotent and a repeated begin does not double the reservation`() {
        val quota = ledger(AtomicLong(0))
        assertTrue(quota.begin("a"))
        assertTrue(quota.begin("a")) // re-begin keeps the existing reservation
        assertTrue(quota.grow("a", 100))
        assertEquals(100L, quota.reservedBytes())
        quota.release("a")
        quota.release("a")
        assertEquals(0L, quota.reservedBytes())
        assertEquals(0, quota.reservationCount())
    }

    @Test
    fun `concurrent grows from three stores serialize atomically - no overshoot`() {
        val used = AtomicLong(0)
        val quota = ledger(used, max = 10_000)
        val accepted = AtomicLong(0)
        val latch = CountDownLatch(3)
        val threads = (1..3).map { store ->
            Thread {
                val id = "store-$store"
                check(quota.begin(id))
                // Each store tries to grow 100 x 50 bytes; the sum of ALL
                // accepted growths must never exceed the 10,000 cap.
                repeat(100) {
                    if (quota.grow(id, 50)) accepted.addAndGet(50)
                }
                latch.countDown()
            }
        }
        threads.forEach(Thread::start)
        latch.await()
        threads.forEach(Thread::join)
        // The invariant: used(0) + accepted reserved <= max; and every accepted
        // byte is accounted (reservedBytes == accepted exactly - no lost updates).
        assertTrue(accepted.get() <= 10_000)
        assertEquals(accepted.get(), quota.reservedBytes())
    }

    // ------------------------------------------------------------------
    // QuotaCheckedDownloadOutput - the media sink decorator
    // ------------------------------------------------------------------

    private class RecordingOutput : MediaDownloadOutput {
        val collected = java.io.ByteArrayOutputStream()
        var committed = false
        var aborted = false
        override val stream: java.io.OutputStream = collected
        override fun commit(): Boolean { committed = true; return true }
        override fun abort() { aborted = true }
    }

    @Test
    fun `the quota-checked output aborts the transfer when the budget runs out mid-stream`() {
        val used = AtomicLong(0)
        val quota = ledger(used, max = 3 * SharedQuotaLedger.GROWTH_RECHECK_BYTES)
        val delegate = RecordingOutput()
        val checked = QuotaCheckedDownloadOutput(delegate, quota, "media-a")
        assertTrue(quota.begin("media-a"))
        val chunk = ByteArray((SharedQuotaLedger.GROWTH_RECHECK_BYTES / 2).toInt())
        var breached = false
        try {
            // Keep writing until the ledger refuses (max = 3 MiB): every 1 MiB of
            // staged bytes triggers a cumulative growth check.
            repeat(14) { checked.stream.write(chunk) }
        } catch (quotaBreach: MediaQuotaExceededException) {
            breached = true
        }
        assertTrue(breached)
        // The reservation is still held by the ledger until abort() - the
        // transport's failure path calls abort, which releases it.
        assertTrue(quota.reservedBytes() > 0)
        checked.abort()
        assertEquals(0L, quota.reservedBytes())
        assertTrue(delegate.aborted)
        assertFalse(delegate.committed)
    }

    @Test
    fun `a committed quota-checked transfer leaves the release to the service finally-block`() {
        val used = AtomicLong(0)
        val quota = ledger(used, max = CachePolicy.MAX_CACHE_BYTES)
        val delegate = RecordingOutput()
        val checked = QuotaCheckedDownloadOutput(delegate, quota, "media-a")
        assertTrue(quota.begin("media-a"))
        checked.stream.write(ByteArray(1024))
        assertTrue(checked.commit())
        assertTrue(delegate.committed)
        // commit() intentionally does NOT release - the bytes are on disk now and
        // counted by usedBytes(); the service's finally releases the reservation.
        assertTrue(quota.reservedBytes() > 0)
        quota.release("media-a")
        assertEquals(0L, quota.reservedBytes())
    }

    // ------------------------------------------------------------------
    // QuotaCheckedChunkWriter - the course-episode sink decorator
    // ------------------------------------------------------------------

    private class RecordingWriter : ChunkWriter {
        var written = 0L
        var finished = false
        override fun write(buffer: ByteArray, length: Int) { written += length }
        override fun finish(): ChunkSequenceMeta? {
            finished = true
            return ChunkSequenceMeta("id", 1, written, written.toInt())
        }
    }

    @Test
    fun `the quota-checked chunk writer aborts when the combined budget runs out mid-episode`() {
        val used = AtomicLong(0)
        val quota = ledger(used, max = 2 * SharedQuotaLedger.GROWTH_RECHECK_BYTES)
        val delegate = RecordingWriter()
        val checked = QuotaCheckedChunkWriter(delegate, quota, "course-a")
        assertTrue(quota.begin("course-a"))
        val chunk = ByteArray((SharedQuotaLedger.GROWTH_RECHECK_BYTES / 2).toInt())
        var breached = false
        try {
            repeat(20) { checked.write(chunk, chunk.size) } // 10 MiB into a 2 MiB cap
        } catch (quotaBreach: MediaQuotaExceededException) {
            breached = true
        }
        assertTrue(breached)
        checked.abort()
        assertEquals(0L, quota.reservedBytes())
        assertFalse(delegate.finished)
    }

    @Test
    fun `the quota-checked chunk writer finishes a transfer inside the budget`() {
        val used = AtomicLong(0)
        val quota = ledger(used, max = CachePolicy.MAX_CACHE_BYTES)
        val delegate = RecordingWriter()
        val checked = QuotaCheckedChunkWriter(delegate, quota, "course-a")
        assertTrue(quota.begin("course-a"))
        checked.write(ByteArray(1024), 1024)
        val meta = checked.finish()
        assertEquals(1024L, meta!!.totalBytes)
        quota.release("course-a")
    }
}
