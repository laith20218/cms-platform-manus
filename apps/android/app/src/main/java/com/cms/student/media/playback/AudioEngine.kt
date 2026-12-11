package com.cms.student.media.playback

import android.media.MediaDataSource
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.ParcelFileDescriptor
import java.io.File

/**
 * The players' abstract audio engine — ONE interface, two implementations:
 *
 *  - [FileAudioEngine]: a decrypted private temp file (the library-file
 *    player's existing path — [com.cms.student.media.MediaFileStore]
 *    .openDecryptedTemp; the temp file is deleted by the owning activity on
 *    destroy, exactly as before);
 *  - [DataSourceAudioEngine]: the production encrypted-chunk
 *    [MediaDataSource] (course episodes — [ChunkedMediaDataSource] decrypts
 *    ONE chunk at a time in memory; no cleartext file ever exists).
 *
 * MediaPlayer stays the platform engine ON PURPOSE (no Media3 migration in
 * this change): `ChunkedMediaDataSource` plugs into MediaPlayer directly,
 * while Media3/ExoPlayer would need a different DataSource implementation —
 * a full playback rewrite over the encrypted-chunk path for zero
 * user-visible gain in this scope. See the report's tooling section.
 *
 * All methods are called from the UI thread (MediaPlayer's threading
 * contract for control calls); position reads are cheap and safe there.
 */
interface AudioEngine {
    /** Asynchronous prepare; exactly one callback fires (ready or error). */
    fun prepareAsync(onReady: (durationMillis: Int) -> Unit, onError: () -> Unit)
    fun play()
    fun pause()
    fun seekTo(positionMillis: Int)
    fun currentPositionMillis(): Int
    fun isPlaying(): Boolean
    /** Pitch-preserving rate change (the web player's behavior). */
    fun setRate(rate: Float)
    fun release()
}

/** The decrypted-temp-file engine (library audio objects). */
class FileAudioEngine(
    private val file: File,
    private val descriptor: ParcelFileDescriptor
) : AudioEngine {

    private var player: MediaPlayer? = null

    override fun prepareAsync(onReady: (Int) -> Unit, onError: () -> Unit) {
        val prepared = runCatching {
            MediaPlayer().apply {
                setDataSource(descriptor.fileDescriptor, 0, file.length())
                setOnErrorListener { _, _, _ -> onError(); true }
                prepare()
            }
        }.getOrNull()
        if (prepared == null) {
            onError()
            return
        }
        player = prepared
        prepared.setOnCompletionListener { it.seekTo(0) }
        onReady(prepared.duration)
    }

    override fun play() = player?.start() ?: Unit
    override fun pause() = runCatching { player?.pause() }.let { }
    override fun seekTo(positionMillis: Int) = runCatching { player?.seekTo(positionMillis) }.let { }
    override fun currentPositionMillis(): Int = runCatching { player?.currentPosition }.getOrNull() ?: 0
    override fun isPlaying(): Boolean = runCatching { player?.isPlaying }.getOrNull() ?: false

    override fun setRate(rate: Float) {
        player?.let { current ->
            runCatching {
                current.playbackParams = PlaybackParams().setSpeed(rate).setPitch(1.0f)
            }
        }
    }

    override fun release() {
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
        runCatching { descriptor.close() }
    }
}

/** The encrypted-chunk data-source engine (offline course episodes). */
class DataSourceAudioEngine(private val dataSource: MediaDataSource) : AudioEngine {

    private var player: MediaPlayer? = null

    override fun prepareAsync(onReady: (Int) -> Unit, onError: () -> Unit) {
        val prepared = runCatching {
            MediaPlayer().apply {
                setDataSource(dataSource)
                setOnErrorListener { _, _, _ -> onError(); true }
                prepareAsync()
                setOnPreparedListener { onReady(it.duration) }
            }
        }.getOrNull()
        if (prepared == null) {
            onError()
            return
        }
        player = prepared
        prepared.setOnCompletionListener { it.seekTo(0) }
    }

    override fun play() = player?.start() ?: Unit
    override fun pause() = runCatching { player?.pause() }.let { }
    override fun seekTo(positionMillis: Int) = runCatching { player?.seekTo(positionMillis) }.let { }
    override fun currentPositionMillis(): Int = runCatching { player?.currentPosition }.getOrNull() ?: 0
    override fun isPlaying(): Boolean = runCatching { player?.isPlaying }.getOrNull() ?: false

    override fun setRate(rate: Float) {
        player?.let { current ->
            runCatching {
                current.playbackParams = PlaybackParams().setSpeed(rate).setPitch(1.0f)
            }
        }
    }

    override fun release() {
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
        runCatching { dataSource.close() }
    }
}
