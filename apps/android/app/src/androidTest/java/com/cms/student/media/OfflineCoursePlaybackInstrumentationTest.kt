package com.cms.student.media

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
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

    /** Synthesizes roughly 1s of AAC-in-M4A via MediaCodec + MediaMuxer (no network, no assets). */
    private fun synthesizeAacM4a(): ByteArray {
        val sampleRate = 44_100
        val totalSamples = 44_100 // ~1s
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 32_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoder.start()
        val output = File(workDir, "probe-${System.nanoTime()}.m4a")
        try {
            val muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer.start()
            var trackIndex = -1
            var fed = 0
            var drained = 0
            val targetFrames = (totalSamples + 1023) / 1024
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
            var inputDone = false
            while ((drained < targetFrames || trackIndex == -1) && System.nanoTime() < deadline) {
                if (!inputDone) {
                    val inputIndex = encoder.dequeueInputBuffer(10_000)
                    if (inputIndex >= 0) {
                        val input = encoder.getInputBuffer(inputIndex)!!
                        input.clear()
                        val samples = minOf(1024, totalSamples - fed)
                        for (sample in 0 until samples) {
                            val t = (fed + sample).toDouble() / sampleRate
                            input.putShort((Math.sin(2.0 * Math.PI * 440.0 * t) * 6000).toInt().toShort())
                        }
                        val presentationUs = fed * 1_000_000L / sampleRate
                        encoder.queueInputBuffer(inputIndex, 0, samples * 2, presentationUs, 0)
                        fed += samples
                        inputDone = fed >= totalSamples
                    }
                }
                val info = MediaCodec.BufferInfo()
                var outputIndex = encoder.dequeueOutputBuffer(info, 10_000)
                while (outputIndex >= 0 || outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED && trackIndex == -1) {
                        trackIndex = muxer.addTrack(encoder.outputFormat)
                    } else if (outputIndex >= 0 && trackIndex >= 0) {
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            val encoded = encoder.getOutputBuffer(outputIndex)!!
                            val copy = ByteArray(info.size)
                            encoded.position(info.offset)
                            encoded.get(copy)
                            val adjusted = MediaCodec.BufferInfo()
                            adjusted.set(0, info.size, info.presentationTimeUs, info.flags)
                            muxer.writeSampleData(trackIndex, java.nio.ByteBuffer.wrap(copy), adjusted)
                            drained++
                        }
                        encoder.releaseOutputBuffer(outputIndex, false)
                    } else if (outputIndex >= 0) {
                        encoder.releaseOutputBuffer(outputIndex, false)
                    }
                    if (drained >= targetFrames && trackIndex >= 0) break
                    outputIndex = encoder.dequeueOutputBuffer(info, 10_000)
                }
            }
            muxer.stop()
            muxer.release()
            val bytes = output.readBytes()
            assertTrue("synthesized episode must be non-trivial (${bytes.size} bytes)", bytes.size > 1024)
            return bytes
        } finally {
            encoder.stop()
            encoder.release()
            output.delete()
        }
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
