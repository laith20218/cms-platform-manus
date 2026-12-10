package com.cms.student.media.batch

import com.cms.student.media.CacheStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/**
 * JVM tests for the library batch download's PURE logic: the MIME/API type
 * resolution (a wrong kind means the cached object opens in the wrong
 * viewer), the no-duplicate start rule (an already saved or in-flight file is
 * skipped — same version never downloads twice), and the honest batch
 * summary counts.
 */
class BatchDownloadTypesTest {

    private fun row(apiType: String) = NativeLibraryFileRow(UUID.randomUUID(), apiType, "ملف", 1024)

    @Test
    fun `mime resolution covers the cache's six kinds`() {
        assertEquals("pdf", BatchDownloadTypes.fromMime("application/pdf"))
        assertEquals("audio", BatchDownloadTypes.fromMime("audio/mpeg"))
        assertEquals("video", BatchDownloadTypes.fromMime("video/mp4"))
        assertEquals("image", BatchDownloadTypes.fromMime("image/png"))
        assertEquals("html", BatchDownloadTypes.fromMime("text/html; charset=utf-8"))
        assertEquals("txt", BatchDownloadTypes.fromMime("text/plain"))
    }

    @Test
    fun `mime is case-insensitive and unknown mimes answer null`() {
        assertEquals("pdf", BatchDownloadTypes.fromMime("  Application/PDF "))
        assertNull(BatchDownloadTypes.fromMime("application/octet-stream"))
        assertNull(BatchDownloadTypes.fromMime(null))
        assertNull(BatchDownloadTypes.fromMime("   "))
    }

    @Test
    fun `api type fallback covers the library's PascalCase vocabulary`() {
        assertEquals("pdf", BatchDownloadTypes.fromApiType("Pdf"))
        assertEquals("audio", BatchDownloadTypes.fromApiType("Audio"))
        assertEquals("video", BatchDownloadTypes.fromApiType("Video"))
        assertEquals("image", BatchDownloadTypes.fromApiType("Image"))
        assertEquals("html", BatchDownloadTypes.fromApiType("Html"))
        assertEquals("txt", BatchDownloadTypes.fromApiType("Text"))
        // The Summary family renders as text until the detail MIME says otherwise.
        assertEquals("txt", BatchDownloadTypes.fromApiType("Summary"))
        assertEquals("txt", BatchDownloadTypes.fromApiType("Comprehensive"))
        assertEquals("txt", BatchDownloadTypes.fromApiType("Paragraph"))
        assertNull(BatchDownloadTypes.fromApiType("SomethingElse"))
    }

    @Test
    fun `detail mime wins over the list row's api type`() {
        val detail = NativeLibraryFileDetail(UUID.randomUUID(), "ملخص", "application/pdf", null)
        // A Summary row that is REALLY a PDF downloads as pdf.
        assertEquals("pdf", BatchDownloadTypes.resolve(detail, row("Summary")))
        // Without detail, the Summary row falls back to txt.
        assertEquals("txt", BatchDownloadTypes.resolve(null, row("Summary")))
    }
}

class BatchDownloadOpsTest {

    private fun ids(count: Int): List<UUID> = List(count) { UUID.randomUUID() }

    @Test
    fun `saved or in-flight files never start a second download`() {
        val all = ids(6)
        val saved = all[0]
        val queued = all[1]
        val downloading = all[2]
        val started = all[3]
        val absent = all[4]
        val failed = all[5]
        val statuses = mapOf(
            saved to CacheStatus.READY,
            queued to CacheStatus.QUEUED,
            downloading to "downloading:42",
            started to CacheStatus.STARTED,
            absent to CacheStatus.ABSENT,
            failed to CacheStatus.ERROR
        )
        val selected = listOf(saved, queued, downloading, started, absent, failed)
        val toStart = BatchDownloadOps.idsNeedingStart(statuses, selected)
        assertEquals(listOf(absent, failed), toStart)
    }

    @Test
    fun `one failing file never blocks the rest of the batch`() {
        val (first, second, third) = ids(3)
        val statuses = mapOf(first to CacheStatus.ERROR) // only the first failed so far
        val toStart = BatchDownloadOps.idsNeedingStart(statuses, listOf(first, second, third))
        // All three are still eligible — the batch keeps going per file.
        assertEquals(3, toStart.size)
        assertTrue(second in toStart && third in toStart)
    }

    @Test
    fun `honest counts split ready in-flight failed and the rest`() {
        val all = ids(7)
        val ready = all[0]
        val downloading = all[1]
        val queued = all[2]
        val failed = all[3]
        val denied = all[4]
        val quota = all[5]
        val absent = all[6]
        val statuses = mapOf(
            ready to CacheStatus.READY,
            downloading to "downloading:10",
            queued to CacheStatus.QUEUED,
            failed to CacheStatus.ERROR,
            denied to CacheStatus.DENIED_OFFLINE,
            quota to CacheStatus.QUOTA,
            absent to CacheStatus.ABSENT
        )
        val counts = BatchDownloadOps.counts(statuses)
        assertEquals(1, counts.ready)
        assertEquals(2, counts.inFlight)
        assertEquals(3, counts.failed)
        assertEquals(1, counts.pending)
        assertFalse(counts.failed == 0)
    }
}
