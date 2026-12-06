package com.cms.student.media

import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.cms.student.CmsApplication
import com.cms.student.OfflineCoursePlayerActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * F1 (recon fix 2026-12) — connected evidence for chunked offline course-episode
 * playback through the production encrypted store and the new
 * [ChunkedMediaDataSource] (the loopback HTTP server is gone).
 *
 * What this proves ON A DEVICE/EMULATOR (the JVM suite cannot):
 *  1. a REAL audio episode (synthesized on-device through MediaCodec AAC +
 *     MediaMuxer) can be stored chunk-by-chunk in the production
 *     [EncryptedChunkedFileStore];
 *  2. a [MediaPlayer] bound to [ChunkedMediaDataSource] over that store
 *     actually reaches prepared + started (PLAYBACK READINESS — the honest
 *     signal that the cleartext-policy-safe path really plays);
 *  3. a SEEK through the data source still completes (the planner's
 *     cross-chunk readAt walk works);
 *  4. launching [OfflineCoursePlayerActivity] with the seeded episode id does
 *     not crash or immediately finish (the audio surface path);
 *  5. the synthesized fixture is genuinely playable media (guards against
 *     passing on garbage bytes).
 *
 * What this does NOT prove: real video-surface rendering and speaker output —
 * those stay device-evidence items in the recon report.
 */
@RunWith(AndroidJUnit4::class)
class OfflineCoursePlaybackInstrumentationTest {

    private lateinit var store: EncryptedChunkedFileStore
    private lateinit var workDir: File
    private var player: MediaPlayer? = null
    private val seededEpisodes = mutableListOf<String>()

    @Before
    fun setUp() {
        val app = ApplicationProvider.getApplicationContext<CmsApplication>()
        store = EncryptedChunkedFileStore(app)
        workDir = File(app.cacheDir, "playback-probe").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        player?.runCatching { release() }
        player = null
        seededEpisodes.forEach { store.delete(it) }
        workDir.deleteRecursively()
    }

    /**
     * Loads the PRE-BUILT ~1s AAC-in-M4A probe (androidTest assets,
     * offline-playback-probe.m4a — generated once with ffmpeg, 5 KiB). The first
     * iteration of this test synthesized media on-device through MediaCodec +
     * MediaMuxer, but the aosp_atd CI emulators are stripped images WITHOUT media
     * codec support — MediaMuxer.start() failed with 'Failed to start the muxer'
     * before any player code ran (observed on API 35 run 47427008675). A
     * pre-built asset tests the PLAYER, not the emulator's codec inventory.
     */
    private fun synthesizeAacM4a(): ByteArray {
        // The asset lives in the INSTRUMENTATION (test) APK — the target app's
        // context.assets does NOT contain it (observed on the matrix run
        // 47439528610: FileNotFoundException via the target context).
        val instrumentationContext = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().context
        return instrumentationContext.assets.open("offline-playback-probe.m4a").use { it.readBytes() }
    }

    /** Seeds the production encrypted chunk store with a real synthesized episode. */
    private fun seedEpisode(): String {
        val id = UUID.randomUUID().toString()
        seededEpisodes.add(id)
        val writer = store.openChunkSequence(id)!!
        val media = synthesizeAacM4a()
        val buffer = ByteArray(256 * 1024)
        var offset = 0
        while (offset < media.size) {
            val take = minOf(buffer.size, media.size - offset)
            System.arraycopy(media, offset, buffer, 0, take)
            writer.write(buffer, take)
            offset += take
        }
        val published = writer.finish()
        assertNotNull("chunk sequence must publish", published)
        assertTrue("published episode must have chunks", published!!.chunkCount >= 1)
        val now = java.time.Instant.now().toString()
        val meta = ChunkedEpisodeMeta(
            episodeId = id,
            courseId = null,
            subjectId = null,
            title = "playback probe",
            type = "audio",
            contentType = "audio/mp4",
            totalBytes = published.totalBytes,
            chunkCount = published.chunkCount,
            createdAt = now,
            lastAccessAt = now,
            entitlementExpiresAt = null
        )
        assertTrue("meta must persist", store.writeMeta(id, meta))
        return id
    }

    @Test
    fun mediaPlayerPlaysAndSeeksThroughTheChunkedDataSource() {
        val id = seedEpisode()
        val meta = store.readMeta(id)
        assertNotNull("meta must be readable", meta)
        assertTrue("total bytes must be positive", store.totalBytes(id) > 0)

        val source = ChunkedMediaDataSource(store, id)
        assertEquals(meta!!.totalBytes, source.getSize())

        val prepared = CountDownLatch(1)
        val player = MediaPlayer()
        this.player = player
        player.setDataSource(source)
        player.setOnPreparedListener { prepared.countDown() }
        player.prepareAsync()
        assertTrue("player must reach PREPARED through the encrypted chunk store", prepared.await(30, TimeUnit.SECONDS))
        assertTrue("duration must be positive once prepared", player.duration > 0)

        val seeked = CountDownLatch(1)
        player.setOnSeekCompleteListener { seeked.countDown() }
        player.start()
        assertTrue("player must report playing", player.isPlaying)
        // A real seek exercises the planner's cross-chunk readAt walk.
        player.seekTo(player.duration / 2)
        assertTrue("seek must complete", seeked.await(30, TimeUnit.SECONDS))
        player.pause()
        assertTrue("player must survive seek + pause", player.currentPosition >= 0)
        player.stop()
    }

    @Test
    fun playerActivityLaunchesForASeededEpisodeWithoutDying() {
        val id = seedEpisode()
        val intent = OfflineCoursePlayerActivity.intent(
            ApplicationProvider.getApplicationContext<CmsApplication>(),
            id
        )
        ActivityScenario.launch<OfflineCoursePlayerActivity>(intent).use { scenario ->
            // The activity must stay ALIVE (no crash, no immediate finish()) for a
            // graceful window — the honest smoke for the audio player surface.
            Thread.sleep(3_000)
            scenario.onActivity { activity -> assertTrue(!activity.isFinishing) }
        }
    }

    @Test
    fun synthesizedMediaIsGenuinelyPlayableM4a() {
        // Prove the fixture itself is valid media (guards against passing
        // playback tests on garbage bytes): MediaMetadataRetriever must read it.
        val id = seedEpisode()
        val media = ByteArrayOutputStream()
        var index = 0
        while (true) {
            val chunk = store.readChunk(id, index) ?: break
            media.write(chunk)
            index++
        }
        val temp = File(workDir, "retrieve-probe.m4a")
        try {
            temp.writeBytes(media.toByteArray())
            val retriever = MediaMetadataRetriever()
            retriever.setDataSource(temp.absolutePath)
            val hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)
            assertNotNull("synthesized media must carry an audio track", hasAudio)
        } finally {
            temp.delete()
        }
    }
}
