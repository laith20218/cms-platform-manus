package com.cms.student.media

import android.media.MediaDataSource
import java.io.IOException

/**
 * F1 (recon fix, 2026-12) — the chunked [MediaDataSource] that replaced the
 * HTTP loopback reassembly server for offline course-episode playback.
 *
 * Why this exists: the retired `ChunkedMediaLoopbackServer` served decrypted
 * bytes over `http://127.0.0.1:{port}/…`, but the app's network security
 * config (`usesCleartextTraffic="false"` +
 * `cleartextTrafficPermitted="false"`) forbids cleartext HTTP on API 28+ — for
 * the loopback interface too — so the old player could not actually play on
 * any supported device. Binding the platform [MediaPlayer] to this data source
 * keeps every property the loopback design was after, without any socket:
 *
 *  - ENCRYPTED AT REST stays untouched: reads decrypt exactly ONE
 *    [CachePolicy.MAX_AV_CHUNK_BYTES] chunk at a time from
 *    [ChunkedFileStore.readChunk]; no complete clear media file ever exists
 *    on disk, and plaintext lives only in transient in-memory chunk buffers.
 *  - SEEKING works: the platform player implements seeking as arbitrary
 *    readAt(position, size) calls; [ChunkReadPlanner] maps each one onto the
 *    chunk layout (the loopback server's Range-header math, data-source
 *    edition).
 *  - PATH SAFETY: the episode id is the validated UUID the bridge checked
 *    before any of this; the store treats it as an opaque directory name.
 *  - ENTITLEMENT stays where it was: the bridge's openOfflineCourseEpisode
 *    gate (stored server-issued expiry, DENIED_STALE) runs BEFORE this class
 *    is ever constructed; nothing here re-decides authorization.
 *  - LIFECYCLE: the data source holds no resources — [close] is a no-op; the
 *    owning player activity releases the MediaPlayer exactly as before.
 *
 * Threading: the platform media player calls [readAt] on its own worker
 * thread; [ChunkedFileStore.readChunk] is safe from any thread (per-chunk
 * independent EncryptedFile objects).
 */
class ChunkedMediaDataSource(
    private val store: ChunkedFileStore,
    private val episodeId: String
) : MediaDataSource() {

    /** Total plaintext bytes of the episode (0 when no meta row exists). */
    override fun getSize(): Long = store.totalBytes(episodeId)

    /**
     * Copies up to [size] plaintext bytes starting at [position] into
     * [buffer] at [offset]. Answers the number of bytes copied, or -1 once
     * [position] is at/past the end of the episode. A missing chunk fails
     * loudly with [IOException] — the player surfaces an honest playback
     * error instead of silently truncated audio/video.
     */
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        val total = store.totalBytes(episodeId)
        return when (val plan = ChunkReadPlanner.planReadAt(total, position, size)) {
            is ChunkReadPlanner.Plan.Eof -> -1
            is ChunkReadPlanner.Plan.Read -> {
                var written = 0
                var cursor = offset
                for (segment in plan.segments) {
                    val chunk = store.readChunk(episodeId, segment.chunkIndex)
                        ?: throw IOException("chunk ${segment.chunkIndex} of episode $episodeId is missing")
                    val end = segment.offsetInChunk + segment.length
                    if (end > chunk.size) throw IOException("chunk ${segment.chunkIndex} of episode $episodeId is shorter than its index claims")
                    System.arraycopy(chunk, segment.offsetInChunk, buffer, cursor, segment.length)
                    cursor += segment.length
                    written += segment.length
                }
                written
            }
        }
    }

    /** No resources are held; present for the MediaDataSource contract only. */
    override fun close() = Unit
}
