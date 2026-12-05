package com.cms.student.media

/**
 * F1 (recon fix, 2026-12) — pure byte-read planning for the chunked
 * [android.media.MediaDataSource] player. Replaces the retired HTTP loopback
 * reassembly server ([ChunkedMediaLoopbackServer], removed with this change):
 * the platform player asks for byte ranges via
 * `MediaDataSource.readAt(position, buffer, offset, size)` and this object maps
 * every request onto the encrypted chunk store's segment layout — the SAME
 * chunk-at-a-time decrypt discipline the loopback server had, minus the
 * cleartext socket the strict network security config (correctly) forbids.
 *
 * Pure JVM (no Android types) so the whole boundary math is unit-testable:
 *  - cross-chunk reads split into one segment per touched chunk span;
 *  - requests past EOF answer [Plan.Eof] (readAt answers -1);
 *  - requests that exceed the remaining bytes are clamped to the episode end;
 *  - non-positive sizes answer an empty read (0 bytes), never a throw.
 */
object ChunkReadPlanner {

    /** One contiguous span inside ONE chunk: chunk index + in-chunk offset + length. */
    data class Segment(val chunkIndex: Int, val offsetInChunk: Int, val length: Int)

    /** The full decision for one readAt call. */
    sealed interface Plan {
        /** `position >= totalBytes` — readAt must answer -1 (end of stream). */
        data class Eof(val position: Long) : Plan

        /** A bounded read of [segments] totalling [totalBytes] plaintext bytes. */
        data class Read(val segments: List<Segment>, val totalBytes: Int) : Plan
    }

    /**
     * Plans the chunk walk for `readAt(position, ..., size)` against an episode
     * of [totalBytes] stored in [chunkBytes] chunks (defaults to the Phase Q
     * 4 MiB chunk size).
     */
    fun planReadAt(
        totalBytes: Long,
        position: Long,
        size: Int,
        chunkBytes: Long = CachePolicy.MAX_AV_CHUNK_BYTES
    ): Plan {
        require(chunkBytes > 0) { "chunk size must be positive" }
        require(totalBytes >= 0) { "total bytes must not be negative" }
        if (position < 0 || size <= 0) return Plan.Read(emptyList(), 0)
        if (position >= totalBytes) return Plan.Eof(position)
        val limit = minOf(size.toLong(), totalBytes - position)
        if (limit <= 0) return Plan.Read(emptyList(), 0)

        val segments = ArrayList<Segment>()
        var absolute = position
        var remaining = limit
        while (remaining > 0) {
            val chunkIndex = (absolute / chunkBytes).toInt()
            val offsetInChunk = (absolute % chunkBytes).toInt()
            val roomInChunk = chunkBytes - offsetInChunk
            val take = minOf(remaining, roomInChunk).toInt()
            segments.add(Segment(chunkIndex, offsetInChunk, take))
            absolute += take
            remaining -= take
        }
        return Plan.Read(segments, limit.toInt())
    }
}
