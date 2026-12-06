package com.cms.student.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F1 (recon fix 2026-12) — JVM tests for the chunked [ChunkReadPlanner]: the
 * byte math behind the MediaDataSource player that replaced the loopback HTTP
 * reassembly server. Every seek/read the platform player issues maps through
 * this planner onto the encrypted chunk layout, so the boundaries are locked
 * here (mirroring what ChunkedMediaLoopbackServerTest locked for the retired
 * HTTP Range path).
 */
class ChunkReadPlannerTest {

    private val chunk = 1024L

    @Test
    fun `a read inside one chunk plans a single segment`() {
        val plan = ChunkReadPlanner.planReadAt(totalBytes = chunk * 3, position = 10, size = 100, chunkBytes = chunk)
        assertTrue(plan is ChunkReadPlanner.Plan.Read)
        plan as ChunkReadPlanner.Plan.Read
        assertEquals(100, plan.totalBytes)
        assertEquals(listOf(ChunkReadPlanner.Segment(0, 10, 100)), plan.segments)
    }

    @Test
    fun `a read crossing a chunk boundary splits into two segments`() {
        val plan = ChunkReadPlanner.planReadAt(totalBytes = chunk * 3, position = chunk - 5, size = 10, chunkBytes = chunk)
        plan as ChunkReadPlanner.Plan.Read
        assertEquals(10, plan.totalBytes)
        assertEquals(
            listOf(
                ChunkReadPlanner.Segment(0, (chunk - 5).toInt(), 5),
                ChunkReadPlanner.Segment(1, 0, 5)
            ),
            plan.segments
        )
    }

    @Test
    fun `a large read spanning several chunks plans one segment per chunk span`() {
        val plan = ChunkReadPlanner.planReadAt(totalBytes = chunk * 5, position = 1, size = (chunk * 3).toInt(), chunkBytes = chunk)
        plan as ChunkReadPlanner.Plan.Read
        assertEquals((chunk * 3).toInt(), plan.totalBytes)
        assertEquals(
            listOf(
                ChunkReadPlanner.Segment(0, 1, (chunk - 1).toInt()),
                ChunkReadPlanner.Segment(1, 0, chunk.toInt()),
                ChunkReadPlanner.Segment(2, 0, chunk.toInt()),
                ChunkReadPlanner.Segment(3, 0, 1)
            ),
            plan.segments
        )
        // Every segment stays inside exactly one chunk.
        plan.segments.forEach { segment ->
            assertTrue(segment.offsetInChunk + segment.length <= chunk)
            assertTrue(segment.length > 0)
        }
    }

    @Test
    fun `a read past the end answers Eof for readAt to report -1`() {
        val plan = ChunkReadPlanner.planReadAt(totalBytes = chunk * 2, position = chunk * 2, size = 16, chunkBytes = chunk)
        assertTrue(plan is ChunkReadPlanner.Plan.Eof)
        assertEquals(chunk * 2, (plan as ChunkReadPlanner.Plan.Eof).position)
    }

    @Test
    fun `a read beyond the remaining bytes is clamped to the episode end`() {
        val plan = ChunkReadPlanner.planReadAt(totalBytes = 2500, position = 2000, size = 5000, chunkBytes = chunk)
        plan as ChunkReadPlanner.Plan.Read
        assertEquals(500, plan.totalBytes) // 2500 - 2000
        assertEquals(
            listOf(
                // chunk 1 still holds 1024 - 976 = 48 bytes, the rest comes from chunk 2.
                ChunkReadPlanner.Segment(1, 976, 48),
                ChunkReadPlanner.Segment(2, 0, 452)
            ),
            plan.segments
        )
    }

    @Test
    fun `a read whose tail exactly reaches the last byte stays in bounds`() {
        val plan = ChunkReadPlanner.planReadAt(totalBytes = chunk * 2 + 8, position = chunk * 2, size = 8, chunkBytes = chunk)
        plan as ChunkReadPlanner.Plan.Read
        assertEquals(listOf(ChunkReadPlanner.Segment(2, 0, 8)), plan.segments)
        // One past the end is EOF.
        assertTrue(
            ChunkReadPlanner.planReadAt(totalBytes = chunk * 2 + 8, position = chunk * 2 + 8, size = 8, chunkBytes = chunk)
                is ChunkReadPlanner.Plan.Eof
        )
    }

    @Test
    fun `zero or negative size answers an empty read, never a throw`() {
        for (size in listOf(0, -1, Int.MIN_VALUE)) {
            val plan = ChunkReadPlanner.planReadAt(totalBytes = chunk, position = 0, size = size, chunkBytes = chunk)
            plan as ChunkReadPlanner.Plan.Read
            assertEquals(0, plan.totalBytes)
            assertTrue(plan.segments.isEmpty())
        }
    }

    @Test
    fun `a negative position answers an empty read, never a throw`() {
        val plan = ChunkReadPlanner.planReadAt(totalBytes = chunk, position = -1, size = 10, chunkBytes = chunk)
        plan as ChunkReadPlanner.Plan.Read
        assertTrue(plan.segments.isEmpty())
    }

    @Test
    fun `an empty episode answers Eof for any position`() {
        for (position in listOf(0L, 1L, 1024L)) {
            assertTrue(
                ChunkReadPlanner.planReadAt(totalBytes = 0, position = position, size = 16, chunkBytes = chunk)
                    is ChunkReadPlanner.Plan.Eof
            )
        }
    }

    @Test
    fun `single byte reads work at chunk boundaries`() {
        val lastByte = ChunkReadPlanner.planReadAt(totalBytes = chunk * 2, position = chunk * 2 - 1, size = 1, chunkBytes = chunk)
        lastByte as ChunkReadPlanner.Plan.Read
        assertEquals(listOf(ChunkReadPlanner.Segment(1, (chunk - 1).toInt(), 1)), lastByte.segments)

        val firstByte = ChunkReadPlanner.planReadAt(totalBytes = chunk * 2, position = chunk, size = 1, chunkBytes = chunk)
        firstByte as ChunkReadPlanner.Plan.Read
        assertEquals(listOf(ChunkReadPlanner.Segment(1, 0, 1)), firstByte.segments)
    }

    @Test
    fun `segments for a full sequential walk reconstruct the whole episode exactly once`() {
        val total = chunk * 2 + 7
        var position = 0L
        var covered = 0L
        while (position < total) {
            val plan = ChunkReadPlanner.planReadAt(totalBytes = total, position = position, size = 333, chunkBytes = chunk)
            plan as ChunkReadPlanner.Plan.Read
            covered += plan.totalBytes
            position += plan.totalBytes
            assertTrue(plan.totalBytes in 1..333)
        }
        assertEquals(total, covered)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a non-positive chunk size is rejected`() {
        ChunkReadPlanner.planReadAt(totalBytes = 10, position = 0, size = 1, chunkBytes = 0)
    }
}
