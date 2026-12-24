package com.cms.student.media.batch

import com.cms.student.media.CacheStatus
import com.cms.student.media.MediaKind
import java.util.UUID

/**
 * Offline library batch-download — the wire rows the native screen renders
 * (HTTPS client parse results; safe fields only, never tokens/paths).
 */
data class NativeLibraryFileRow(
    val id: UUID,
    /** The API's PascalCase file type (Pdf/Text/Html/...). */
    val apiType: String,
    val title: String,
    val bytes: Long?
)

data class NativeLibraryFilePage(val rows: List<NativeLibraryFileRow>, val total: Int)

data class NativeLibraryFileDetail(
    val id: UUID,
    val title: String?,
    /** The server's stored MIME (`fileFormat`) — the type-resolution source. */
    val mime: String?,
    val subjectId: UUID?
)

/**
 * PURE type resolution for the batch download — one implementation, JVM
 * tested. The cache downloads under a [MediaKind] WIRE NAME, and the batch
 * resolves each file's kind exactly like the web bulk flow: the file's MIME
 * from its detail first (a Summary family row may actually be a PDF), with
 * the list row's PascalCase API type as the fallback. A file whose kind
 * cannot be resolved is NOT silently skipped: the batch marks it
 * unsupported so the row shows the honest reason and the REST of the batch
 * continues.
 */
object BatchDownloadTypes {

    /** MIME → MediaKind wire name (the cache's ensureLocal contract). */
    fun fromMime(mime: String?): String? {
        val normalized = mime?.trim()?.lowercase()?.takeIf(String::isNotEmpty) ?: return null
        return when {
            normalized.startsWith("application/pdf") -> MediaKind.PDF.wireName
            normalized.startsWith("audio/") -> MediaKind.AUDIO.wireName
            normalized.startsWith("video/") -> MediaKind.VIDEO.wireName
            normalized.startsWith("image/") -> MediaKind.IMAGE.wireName
            normalized.startsWith("text/html") || normalized.contains("html") -> MediaKind.HTML.wireName
            normalized.startsWith("text/") || normalized.contains("plain") -> MediaKind.TEXT.wireName
            else -> null
        }
    }

    /** PascalCase API type → MediaKind wire name (the list-row fallback). */
    fun fromApiType(apiType: String?): String? = when (apiType?.trim()?.lowercase()) {
        "pdf" -> MediaKind.PDF.wireName
        "text" -> MediaKind.TEXT.wireName
        "html" -> MediaKind.HTML.wireName
        "image" -> MediaKind.IMAGE.wireName
        "video" -> MediaKind.VIDEO.wireName
        "audio" -> MediaKind.AUDIO.wireName
        // The Summary family renders as text unless the detail MIME says PDF.
        "summary", "comprehensive", "paragraph", "curriculum", "lecture" -> MediaKind.TEXT.wireName
        else -> null
    }

    /** The batch's effective resolution: detail MIME first, API type fallback. */
    fun resolve(detail: NativeLibraryFileDetail?, row: NativeLibraryFileRow): String? =
        fromMime(detail?.mime) ?: fromApiType(row.apiType)
}

/**
 * PURE batch-decisions for the library batch download — one implementation,
 * JVM tested. The service (MediaCacheService) already serializes downloads
 * on its single executor and dedupes an in-flight id; the batch layer adds
 * the honest batch semantics on top:
 *
 *  - NEVER start a download for a file that is already READY (the same
 *    version is saved — a re-tap must not re-download), QUEUED or
 *    DOWNLOADING (already in flight); those selections resolve to their
 *    existing state and the batch bar says so.
 *  - One file's failure NEVER blocks the rest of the batch: the start list
 *    is computed per file and the statuses refresh independently through
 *    the progress bus.
 */
object BatchDownloadOps {

    data class BatchCounts(
        val ready: Int,
        val inFlight: Int,
        val failed: Int,
        val pending: Int
    )

    /**
     * The selected ids that ACTUALLY need a start call: everything whose
     * current status is absent/error/denied (a terminal-but-not-saved state).
     * Ready/queued/downloading are skipped honestly — no duplicate download,
     * no duplicate queue entry, no wasted server quota.
     */
    fun idsNeedingStart(statusById: Map<UUID, String>, selected: List<UUID>): List<UUID> =
        selected.filter { id ->
            // The raw status may carry the progress suffix ("downloading:42") —
            // compare the BASE, exactly like counts() does.
            when ((statusById[id] ?: CacheStatus.ABSENT).substringBefore(':')) {
                CacheStatus.READY,
                CacheStatus.QUEUED,
                CacheStatus.DOWNLOADING,
                CacheStatus.STARTED -> false
                else -> true
            }
        }

    /** Honest batch summary for the bar (failed = error/denied/quota). */
    fun counts(statusById: Map<UUID, String>): BatchCounts {
        var ready = 0
        var inFlight = 0
        var failed = 0
        var pending = 0
        statusById.values.forEach { raw ->
            val base = raw.substringBefore(':')
            when {
                base == CacheStatus.READY -> ready++
                base == CacheStatus.DOWNLOADING || base == CacheStatus.QUEUED -> inFlight++
                base == CacheStatus.ERROR || base.startsWith("denied") || base == CacheStatus.QUOTA -> failed++
                else -> pending++
            }
        }
        return BatchCounts(ready, inFlight, failed, pending)
    }
}
