package com.cms.student.media.playback

/**
 * Offline audio playback persistence — the NATIVE offline players' saved
 * state: the listening position, the chosen rate, the A-B repeat points and
 * the local bookmarks, keyed per asset (`library-file:{id}` /
 * `course-episode:{id}`), bound to this installation.
 *
 * Data protection posture: positions/clocks/rates/bookmark labels only — no
 * content bytes, no tokens, no student PII. A plain private-dir JSON file
 * matches the app's handling of equally non-sensitive state; both full-wipe
 * seams (native-session death + Phase-P web-session end with no surviving
 * native session) clear it together with the media cache.
 *
 * PURE models + ops (JVM-testable — the file store is a thin shell):
 *  - [PlaybackAssetState] one asset's persisted state;
 *  - [PlaybackBookmark] one bookmark with its honest sync flag (true ONLY
 *    after the server confirmed it);
 *  - [PlaybackOps] pure transitions with validation (A-B ordering, bookmark
 *    caps/dedupe, rate clamp, position merge on restore).
 */
data class PlaybackBookmark(
    /** Wall-clock creation order key (millis). */
    val createdAtMillis: Long,
    /** The bookmarked position in whole seconds. */
    val startSeconds: Int,
    /** Auto label (m:ss) or the student's edited label. */
    val label: String,
    /** True ONLY after the server confirmed the bookmark (never before). */
    val synced: Boolean = false
)

data class PlaybackAssetState(
    /** Last saved position in whole seconds (>= 0). */
    val positionSeconds: Int = 0,
    /** Duration in whole seconds (>= 0; 0 = unknown yet). */
    val durationSeconds: Int = 0,
    /** The saved playback rate (see [PlaybackOps.RATES]). */
    val rate: Float = 1.0f,
    /** A-B repeat point A in whole seconds (null = disabled). */
    val loopASeconds: Int? = null,
    /** A-B repeat point B in whole seconds (null = disabled; must be > A). */
    val loopBSeconds: Int? = null,
    val bookmarks: List<PlaybackBookmark> = emptyList()
)

object PlaybackOps {

    /** The web player's rate ladder (pitch preserved in both players). */
    val RATES = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

    const val MAX_BOOKMARKS_PER_ASSET = 200
    const val MAX_BOOKMARK_LABEL_CHARS = 100

    /** Clamps a rate to the supported ladder (a foreign value falls back to 1x). */
    fun clampRate(rate: Float): Float = RATES.firstOrNull { it == rate } ?: 1.0f

    /** Whole-second positions only; negative is invalid. */
    fun clampPosition(seconds: Int): Int = seconds.coerceAtLeast(0)

    /**
     * Sets the A-B repeat pair. B must be STRICTLY after A (the web player's
     * rule); an invalid pair answers null and NOTHING changes. A null clears
     * both points.
     */
    fun setLoop(state: PlaybackAssetState, a: Int?, b: Int?): PlaybackAssetState? {
        if (a == null && b == null) return state.copy(loopASeconds = null, loopBSeconds = null)
        if (a == null || b == null) return null
        if (b <= a) return null
        return state.copy(loopASeconds = a, loopBSeconds = b)
    }

    /**
     * Adds one bookmark: deduplicated on the SAME whole-second position, the
     * label capped, the list capped to [MAX_BOOKMARKS_PER_ASSET] (oldest
     * dropped). New bookmarks start UNSYNCED — honest until the server
     * confirms. New ones append (chronological order, like the web player).
     */
    fun addBookmark(state: PlaybackAssetState, positionSeconds: Int, label: String, nowMillis: Long): PlaybackAssetState {
        val seconds = clampPosition(positionSeconds)
        if (state.bookmarks.any { it.startSeconds == seconds }) return state
        val next = state.bookmarks + PlaybackBookmark(
            createdAtMillis = nowMillis,
            startSeconds = seconds,
            label = label.trim().take(MAX_BOOKMARK_LABEL_CHARS).ifEmpty { formatClock(seconds) },
            synced = false
        )
        return state.copy(bookmarks = next.takeLast(MAX_BOOKMARKS_PER_ASSET))
    }

    /** Removes one bookmark by its creation key. */
    fun removeBookmark(state: PlaybackAssetState, createdAtMillis: Long): PlaybackAssetState =
        state.copy(bookmarks = state.bookmarks.filterNot { it.createdAtMillis == createdAtMillis })

    /** Marks a bookmark SERVER-CONFIRMED (the only place `synced` becomes true). */
    fun markBookmarkSynced(state: PlaybackAssetState, createdAtMillis: Long): PlaybackAssetState =
        state.copy(bookmarks = state.bookmarks.map {
            if (it.createdAtMillis == createdAtMillis) it.copy(synced = true) else it
        })

    /** The unsynced bookmarks, oldest first (the remote push queue). */
    fun unsyncedBookmarks(state: PlaybackAssetState): List<PlaybackBookmark> =
        state.bookmarks.filterNot { it.synced }.sortedBy { it.createdAtMillis }

    /**
     * Restore merge: the LOCAL saved position wins when it is ahead of the
     * server's, else the server's (the student resumes from whichever device
     * got furthest — the same intent the web player's server restore has,
     * extended honestly to the offline local copy).
     */
    fun mergeRestorePosition(local: PlaybackAssetState, serverPositionSeconds: Int?): PlaybackAssetState {
        val server = serverPositionSeconds?.takeIf { it > 0 } ?: return local
        return if (server > local.positionSeconds) local.copy(positionSeconds = server) else local
    }

    /** m:ss — the players' shared clock format (LTR digits, RTL-safe). */
    fun formatClock(totalSeconds: Int): String {
        val safe = totalSeconds.coerceAtLeast(0)
        return String.format(java.util.Locale.US, "%d:%02d", safe / 60, safe % 60)
    }
}
