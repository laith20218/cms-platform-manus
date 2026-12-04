package com.cms.student.media

import android.content.Context
import com.cms.student.security.KeystoreSecureFile
import com.google.gson.Gson
import java.io.File
import java.time.Instant

/**
 * Wave 5b-i (Phase Q) — production CHUNKED store for hosted course-episode AV.
 * On-disk layout under `filesDir/media-chunks`:
 *
 * ```
 * media-chunks/
 *   {episodeId}/chunk-000000.bin   <- each an independent Keystore AES-256-GCM object
 *   {episodeId}/chunk-000001.bin      (IV per object, AAD binds episode+chunk index)
 *   {episodeId}/episode.json          <- the encrypted meta document
 *   .tmp-{episodeId}/...           <- staging area of an in-flight download
 * ```
 *
 * Phase Q decision: heavy AV is stored ONLY as <=4 MiB independently encrypted
 * chunks — no complete clear media file ever exists on disk, so casual
 * file-manager discovery of a playable episode stays hard (the chunk files are
 * anonymous ciphertext blobs; only the encrypted meta names the episode).
 *
 * F10 (recon fix, 2026-12) — two durability fixes:
 *  1. Encryption moved from androidx security-crypto's `EncryptedFile` to
 *     [KeystoreSecureFile]: EncryptedFile binds the ABSOLUTE PATH into the AEAD
 *     associated data, which made the store's whole layout unreadable (chunks
 *     were written in the staging directory and read from the published one —
 *     the AAD never matched, so NO episode could ever be played back; the
 *     connected matrix had been red since the store was introduced). The AAD is
 *     now path-independent ("cms-chunk-v1:<episodeId>:<index>"), so the
 *     staging-directory publish stays valid.
 *  2. The directory publish is ASIDE-then-RENAME with the old episode preserved
 *     until the rename lands: the previous code deleted the old directory
 *     BEFORE renaming the staging directory — a crash or failed rename in that
 *     window destroyed the previous good episode.
 *
 * Discipline (mirroring the existing stores): writes are atomic (staging
 * directory + rename of the WHOLE episode directory on [ChunkWriter.finish]),
 * reads decrypt exactly ONE chunk, and every public method fails closed with
 * null/false/Unit — never throws outward. The [ChunkWriter] handed out by
 * [openChunkSequence] deliberately DOES throw from [ChunkWriter.write] on
 * storage failure: a download that cannot persist bytes must fail honestly
 * instead of silently truncating.
 */
class EncryptedChunkedFileStore(context: Context) : ChunkedFileStore {

    private val appContext = context.applicationContext
    private val root = File(appContext.filesDir, ROOT_DIR).apply { mkdirs() }
    private val gson = Gson()

    private fun finalDir(id: String): File = File(root, id)

    private fun stagingDir(id: String): File = File(root, "$TMP_PREFIX$id")

    private fun chunkFile(directory: File, index: Int): File = File(directory, CHUNK_FILE_FORMAT.format(index))

    private fun metaFile(directory: File): File = File(directory, META_FILE)

    private fun chunkAad(id: String, index: Int): String = "cms-chunk-v1:$id:$index"

    override fun openChunkSequence(id: String): ChunkWriter? = runCatching {
        val staging = stagingDir(id)
        recursiveDelete(staging)
        if (!staging.mkdirs()) error("Unable to create chunk staging directory")
        ChunkedEpisodeWriter(id, staging)
    }.getOrNull()

    override fun readChunk(id: String, index: Int): ByteArray? {
        if (index < 0) return null
        return runCatching {
            val file = chunkFile(finalDir(id), index)
            if (!file.exists()) return null
            KeystoreSecureFile.readAll(file, chunkAad(id, index))
        }.getOrNull()
    }

    override fun chunkCount(id: String): Int = runCatching {
        countChunkFiles(finalDir(id))
    }.getOrDefault(0)

    override fun totalBytes(id: String): Long =
        runCatching { readMeta(id)?.totalBytes ?: 0L }.getOrDefault(0L)

    override fun delete(id: String) {
        runCatching {
            recursiveDelete(finalDir(id))
            recursiveDelete(stagingDir(id))
            recursiveDelete(File(root, "$ASIDE_PREFIX$id"))
        }
    }

    override fun deleteAll() {
        runCatching {
            root.listFiles()?.forEach { recursiveDelete(it) }
        }
    }

    override fun listIds(): List<String> = runCatching {
        root.listFiles()
            ?.filter { it.isDirectory && !it.name.startsWith(TMP_PREFIX) && !it.name.startsWith(ASIDE_PREFIX) }
            ?.map { it.name }
            ?: emptyList()
    }.getOrDefault(emptyList())

    override fun readMeta(id: String): ChunkedEpisodeMeta? = runCatching {
        val file = metaFile(finalDir(id))
        if (!file.exists()) return null
        KeystoreSecureFile.readAll(file, metaAad(id))?.toString(Charsets.UTF_8)?.let { json ->
            gson.fromJson(json, ChunkedEpisodeMeta::class.java)?.takeIf { it.episodeId == id }
        }
    }.getOrNull()

    override fun writeMeta(id: String, meta: ChunkedEpisodeMeta): Boolean = runCatching {
        KeystoreSecureFile.atomicWrite(metaFile(finalDir(id)), metaAad(id)) { output ->
            output.write(gson.toJson(meta).toByteArray(Charsets.UTF_8))
        }
    }.getOrDefault(false)

    override fun touch(id: String) {
        runCatching {
            val current = readMeta(id) ?: return
            writeMeta(id, current.copy(lastAccessAt = Instant.now().toString()))
        }
    }

    override fun listMetas(): List<ChunkedEpisodeMeta> = runCatching {
        listIds().mapNotNull(::readMeta).sortedWith(
            compareByDescending<ChunkedEpisodeMeta> { parseIsoInstantOrNull(it.lastAccessAt) ?: Instant.EPOCH }
                .thenByDescending { parseIsoInstantOrNull(it.createdAt) ?: Instant.EPOCH }
        )
    }.getOrDefault(emptyList())

    // =====================================================================
    // Rolling chunk writer over the staging directory
    // =====================================================================

    /**
     * Streams bytes into `chunk-NNNNNN.bin` objects inside the staging directory,
     * rolling a new encrypted chunk whenever the current one reaches
     * [CachePolicy.MAX_AV_CHUNK_BYTES] (a write larger than the remaining room
     * is split — chunk boundaries are exact). [finish] publishes the whole
     * staging directory onto the final path atomically: the OLD episode is moved
     * ASIDE first, the new directory is renamed into place, and only then is the
     * aside copy deleted — a failed re-download never destroys the stored one
     * (F10; the previous code deleted the old copy BEFORE the rename).
     */
    private inner class ChunkedEpisodeWriter(
        private val episodeId: String,
        private val staging: File
    ) : ChunkWriter {

        private var chunkIndex = 0
        private var chunkBytesWritten = 0L
        private var totalBytes = 0L
        private var lastChunkBytes = 0
        private var published = false
        private var writer: KeystoreSecureFile.SecureWriter? = null

        override fun write(buffer: ByteArray, length: Int) {
            check(!published) { "chunk sequence already finished" }
            if (length <= 0) return
            var offset = 0
            while (offset < length) {
                val current = writer ?: KeystoreSecureFile.openWriter(
                    chunkFile(staging, chunkIndex),
                    chunkAad(episodeId, chunkIndex)
                )?.also { writer = it } ?: throw java.io.IOException("Unable to stage chunk $chunkIndex")
                val room = (CachePolicy.MAX_AV_CHUNK_BYTES - chunkBytesWritten).toInt()
                val take = minOf(room, length - offset)
                current.stream.write(buffer, offset, take)
                chunkBytesWritten += take
                totalBytes += take
                offset += take
                if (chunkBytesWritten >= CachePolicy.MAX_AV_CHUNK_BYTES) rollChunk()
            }
        }

        override fun finish(): ChunkSequenceMeta? = runCatching {
            closeCurrentChunk()
            val chunks = countChunkFiles(staging)
            val target = finalDir(episodeId)
            val aside = File(root, "$ASIDE_PREFIX$episodeId")
            recursiveDelete(aside)
            var oldMovedAside = false
            if (target.exists()) {
                if (!target.renameTo(aside)) error("Unable to set the previous episode aside")
                oldMovedAside = true
            }
            if (!staging.renameTo(target)) {
                // Publish failed — RESTORE the previous good episode (F10).
                if (oldMovedAside) {
                    check(aside.renameTo(target)) { "Unable to restore the previous episode" }
                }
                error("Unable to publish chunked episode")
            }
            recursiveDelete(aside)
            published = true
            ChunkSequenceMeta(episodeId, chunks, totalBytes, lastChunkBytes)
        }.onFailure {
            closeCurrentChunk()
            recursiveDelete(staging)
        }.getOrNull()

        private fun rollChunk() {
            closeCurrentChunk()
            if (chunkBytesWritten > 0) lastChunkBytes = chunkBytesWritten.toInt()
            chunkIndex++
            chunkBytesWritten = 0
        }

        private fun closeCurrentChunk() {
            runCatching { writer?.commit() }
            writer = null
        }
    }

    // =====================================================================
    // Filesystem helpers
    // =====================================================================

    private fun countChunkFiles(directory: File): Int =
        directory.listFiles()?.count { it.isFile && it.name.startsWith(CHUNK_FILE_PREFIX) } ?: 0

    private fun recursiveDelete(target: File) {
        if (!target.exists()) return
        target.walkBottomUp().forEach { it.delete() }
    }

    private fun metaAad(id: String): String = "cms-chunk-meta-v1:$id"

    private companion object {
        const val ROOT_DIR = "media-chunks"
        const val TMP_PREFIX = ".tmp-"
        const val ASIDE_PREFIX = ".aside-"
        const val CHUNK_FILE_PREFIX = "chunk-"
        const val CHUNK_FILE_FORMAT = "chunk-%06d.bin"
        const val META_FILE = "episode.json"
    }
}
