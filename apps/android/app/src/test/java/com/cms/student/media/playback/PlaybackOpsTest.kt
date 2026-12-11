package com.cms.student.media.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.File
import java.util.UUID

/**
 * JVM tests for the offline audio players' PURE logic: the A-B repeat
 * validation, the bookmark rules (dedupe/caps/honest sync flags), the rate
 * ladder, the restore merge, and the REAL file store (constructor takes a
 * directory, not an Android Context, so the atomic-persist behavior runs
 * off-device — same JVM approach as the app's other file-backed logic).
 */
class PlaybackOpsTest {

    private fun state() = PlaybackAssetState(positionSeconds = 30)

    // =====================================================================
    // A→B repeat — B must be strictly after A
    // =====================================================================

    @Test
    fun `valid a-b pair applies and clears`() {
        val withLoop = PlaybackOps.setLoop(state(), a = 10, b = 20)
        assertEquals(10, withLoop?.loopASeconds)
        assertEquals(20, withLoop?.loopBSeconds)
        val cleared = PlaybackOps.setLoop(withLoop!!, a = null, b = null)
        assertNull(cleared?.loopASeconds)
        assertNull(cleared?.loopBSeconds)
    }

    @Test
    fun `b at or before a is rejected with no change`() {
        assertNull(PlaybackOps.setLoop(state(), a = 20, b = 20))
        assertNull(PlaybackOps.setLoop(state(), a = 30, b = 10))
        assertNull("half-set pairs are rejected", PlaybackOps.setLoop(state(), a = 10, b = null))
        assertNull(PlaybackOps.setLoop(state(), a = null, b = 10))
    }

    // =====================================================================
    // Bookmarks — dedupe, caps, honest synced flags
    // =====================================================================

    @Test
    fun `bookmarks dedupe on the same whole-second position`() {
        var next = state()
        next = PlaybackOps.addBookmark(next, 42, "علامة", 1L)
        next = PlaybackOps.addBookmark(next, 42, "مكررة", 2L)
        assertEquals(1, next.bookmarks.size)
        assertEquals("علامة", next.bookmarks.first().label)
        assertFalse("a fresh bookmark is never claimed synced", next.bookmarks.first().synced)
    }

    @Test
    fun `an empty label falls back to the clock and long labels are capped`() {
        val next = PlaybackOps.addBookmark(state(), 65, "   ", 1L)
        assertEquals("1:05", next.bookmarks.first().label)
        val long = PlaybackOps.addBookmark(state(), 10, "x".repeat(500), 2L)
        assertTrue(long.bookmarks.first().label.length <= PlaybackOps.MAX_BOOKMARK_LABEL_CHARS)
    }

    @Test
    fun `bookmark list caps at the limit dropping the oldest`() {
        var next = PlaybackAssetState()
        repeat(PlaybackOps.MAX_BOOKMARKS_PER_ASSET + 5) {
            next = PlaybackOps.addBookmark(next, it, "علامة $it", it.toLong())
        }
        assertEquals(PlaybackOps.MAX_BOOKMARKS_PER_ASSET, next.bookmarks.size)
        assertEquals(5, next.bookmarks.first().startSeconds)
        assertEquals(PlaybackOps.MAX_BOOKMARKS_PER_ASSET + 4, next.bookmarks.last().startSeconds)
    }

    @Test
    fun `remove and sync transitions are exact`() {
        var next = state()
        next = PlaybackOps.addBookmark(next, 10, "أ", 1L)
        next = PlaybackOps.addBookmark(next, 20, "ب", 2L)
        assertEquals(listOf(10, 20), PlaybackOps.unsyncedBookmarks(next).map { it.startSeconds })
        val firstKey = next.bookmarks.first { it.startSeconds == 10 }.createdAtMillis
        next = PlaybackOps.markBookmarkSynced(next, firstKey)
        assertEquals(listOf(20), PlaybackOps.unsyncedBookmarks(next).map { it.startSeconds })
        val secondKey = next.bookmarks.first { it.startSeconds == 20 }.createdAtMillis
        next = PlaybackOps.removeBookmark(next, secondKey)
        assertEquals(1, next.bookmarks.size)
    }

    // =====================================================================
    // Rates + restore merge + clock
    // =====================================================================

    @Test
    fun `rates clamp to the supported ladder`() {
        assertEquals(1.0f, PlaybackOps.clampRate(1.0f))
        assertEquals(1.5f, PlaybackOps.clampRate(1.5f))
        assertEquals("a foreign rate falls back to 1x", 1.0f, PlaybackOps.clampRate(1.3f))
        assertEquals(1.0f, PlaybackOps.clampRate(0.5f))
    }

    @Test
    fun `restore merge takes the further position`() {
        val local = PlaybackAssetState(positionSeconds = 100)
        assertEquals(100, PlaybackOps.mergeRestorePosition(local, 40).positionSeconds)
        assertEquals(250, PlaybackOps.mergeRestorePosition(local, 250).positionSeconds)
        assertEquals(100, PlaybackOps.mergeRestorePosition(local, null).positionSeconds)
        assertEquals("a non-positive server value is ignored", 100, PlaybackOps.mergeRestorePosition(local, 0).positionSeconds)
    }

    @Test
    fun `clock format is m-ss with no negative wrap`() {
        assertEquals("0:00", PlaybackOps.formatClock(0))
        assertEquals("1:05", PlaybackOps.formatClock(65))
        assertEquals("20:00", PlaybackOps.formatClock(1200))
        assertEquals("0:00", PlaybackOps.formatClock(-5))
    }
}

/** The file store against a REAL temp directory (atomic persist round-trips). */
class PlaybackStateStoreTest {

    private fun store(): Pair<PlaybackStateStore, File> {
        val dir = java.nio.file.Files.createTempDirectory("playback-state").toFile()
        return PlaybackStateStore(dir) to dir
    }

    @Test
    fun `load on an empty store yields fresh state`() {
        val (store, dir) = store()
        assertEquals(0, store.load("library-file:${UUID.randomUUID()}").positionSeconds)
        dir.deleteRecursively()
    }

    @Test
    fun `mutate persists and round-trips across store instances`() {
        val (store, dir) = store()
        val key = "course-episode:${UUID.randomUUID()}"
        val first = store.mutate(key) { it.copy(positionSeconds = 91, durationSeconds = 300, rate = 1.5f) }
        assertEquals(91, first.positionSeconds)
        // A NEW instance (a process restart) reads the same persisted state.
        val second = PlaybackStateStore(dir)
        assertEquals(91, second.load(key).positionSeconds)
        assertEquals(300, second.load(key).durationSeconds)
        assertEquals(1.5f, second.load(key).rate)
        dir.deleteRecursively()
    }

    @Test
    fun `bookmarks survive restart and synced flags persist`() {
        val (store, dir) = store()
        val key = "library-file:${UUID.randomUUID()}"
        store.mutate(key) { PlaybackOps.addBookmark(it, 55, "مرجع", 9L) }
        store.mutate(key) { current ->
            val first = PlaybackOps.unsyncedBookmarks(current).first()
            PlaybackOps.markBookmarkSynced(current, first.createdAtMillis)
        }
        val reloaded = PlaybackStateStore(dir).load(key)
        assertEquals(1, reloaded.bookmarks.size)
        assertTrue("the confirmed flag persists across restart", reloaded.bookmarks.first().synced)
        dir.deleteRecursively()
    }

    @Test
    fun `corrupt state file yields a fresh start never a crash`() {
        val (store, dir) = store()
        java.io.File(dir, "playback-state.json").writeText("not json at all")
        assertEquals(0, store.load("any-key").positionSeconds)
        dir.deleteRecursively()
    }

    @Test
    fun `wipeAll clears every asset and leaves no residue`() {
        val (store, dir) = store()
        store.mutate("library-file:${UUID.randomUUID()}") { it.copy(positionSeconds = 5) }
        store.mutate("course-episode:${UUID.randomUUID()}") { it.copy(positionSeconds = 7) }
        store.wipeAll()
        assertEquals(0, store.loadAll().size)
        assertTrue(!File(dir, "playback-state.json").exists())
        dir.deleteRecursively()
    }
}
