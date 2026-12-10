package com.cms.student

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.cms.student.media.ChunkedEpisodeMeta
import com.cms.student.media.ChunkedMediaDataSource
import com.cms.student.media.playback.AudioControlSurface
import com.cms.student.media.playback.DataSourceAudioEngine
import com.cms.student.shell.WatermarkOverlay
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * F1 (recon fix, 2026-12) — in-app ONLY player for chunked offline course
 * episodes. The platform player stays bound to a [ChunkedMediaDataSource] over
 * the encrypted chunk store: it decrypts ONE 4 MiB chunk at a time in memory
 * on demand, so playback, seeking, and mid-stream reads all work WITHOUT any
 * cleartext copy or socket (the network security config forbids loopback
 * HTTP on API 28+).
 *
 * AUDIO episodes now render the SHARED native control surface
 * ([AudioControlSurface]) — the same controls the library audio player
 * carries (play/pause with NO autoplay, ±15s skip, seek bar + clock,
 * pitch-preserving rate, A→B repeat, bookmarks, saved-position restore)
 * instead of the old bare autoplaying title: the unified behavior this
 * change exists for. VIDEO episodes keep the [android.widget.MediaController]
 * surface over the same encrypted pipeline.
 *
 * Containment contract unchanged: FLAG_SECURE (owner lock 5), no external
 * intents, no shares, no recents thumbnails (noHistory in the manifest),
 * entitlement gating stays at the bridge's openOfflineCourseEpisode step,
 * and the player is released on destroy.
 */
class OfflineCoursePlayerActivity : AppCompatActivity() {

    private var controlSurface: AudioControlSurface? = null
    private var workExecutor: ExecutorService? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        val episodeId = intent.getStringExtra(EXTRA_EPISODE_ID)?.takeIf { it.isNotBlank() }
        if (episodeId == null) {
            finish()
            return
        }
        val app = application as? CmsApplication
        if (app == null) {
            finish()
            return
        }
        val store = app.courseEpisodeStore()
        val meta = store.readMeta(episodeId)
        if (meta == null || store.chunkCount(episodeId) == 0) {
            showDeniedMessage(getString(R.string.course_playback_unavailable))
            return
        }
        val dataSource = ChunkedMediaDataSource(store, episodeId)
        if (dataSource.getSize() <= 0L) {
            showDeniedMessage(getString(R.string.course_playback_unavailable))
            return
        }
        workExecutor = Executors.newSingleThreadExecutor()
        if (meta.type == "audio") {
            renderAudioPlayer(app, meta, dataSource)
        } else {
            renderVideoPlayer(meta, dataSource)
        }
    }

    // =====================================================================
    // Player construction — ONE encrypted pipeline, two surfaces
    // =====================================================================

    /** Audio surface: the SHARED control surface (parity with the file player). */
    private fun renderAudioPlayer(app: CmsApplication, meta: ChunkedEpisodeMeta, dataSource: ChunkedMediaDataSource) {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(16, 12, 16, 8)
        }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        header.addView(TextView(this).apply {
            text = meta.title ?: getString(R.string.course_playback_audio_fallback)
            textSize = 18f
            setSingleLine(true)
            setPadding(24, 16, 24, 16)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(Button(this).apply {
            setText(R.string.media_close)
            setOnClickListener { finish() }
        })
        root.addView(header)
        root.addView(TextView(this).apply {
            setText(R.string.course_playback_audio_note)
            textSize = 12f
            setPadding(24, 4, 24, 8)
        })
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            addView(root)
        })
        appendTitleOverlay(meta)
        // Offline completion follow-up (Owner decision 10): the watermark over
        // the protected content, same as the other protected surfaces.
        WatermarkOverlay.attach(this, app.nativeStudentIdentity())

        val surface = AudioControlSurface(
            context = this,
            engine = DataSourceAudioEngine(dataSource),
            assetKey = "course-episode:${meta.episodeId}",
            store = app.playbackStateStore(),
            executor = workExecutor!!,
            onError = { showDeniedMessage(getString(R.string.course_playback_error)) }
        )
        controlSurface = surface
        surface.attach(root, app.playbackRemoteSync(workExecutor!!))
    }

    /** Video surface: [android.widget.SurfaceView] + [android.widget.MediaController], fed by the data source. */
    private fun renderVideoPlayer(meta: ChunkedEpisodeMeta, dataSource: ChunkedMediaDataSource) {
        val container = android.widget.FrameLayout(this)
        val surface = android.view.SurfaceView(this)
        val controller = android.widget.MediaController(this)
        container.addView(
            surface,
            android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        )
        setContentView(container)
        appendTitleOverlay(meta)
        surface.holder.addCallback(object : android.view.SurfaceHolder.Callback {
            override fun surfaceCreated(holder: android.view.SurfaceHolder) {
                val active = createVideoPlayer(meta, dataSource) { player ->
                    player.setDisplay(surface.holder)
                    attachController(controller, surface)
                    player.start()
                }
                active?.let { videoPlayer = it }
            }

            override fun surfaceChanged(holder: android.view.SurfaceHolder, format: Int, width: Int, height: Int) = Unit
            override fun surfaceDestroyed(holder: android.view.SurfaceHolder) = Unit
        })
    }

    private var videoPlayer: android.media.MediaPlayer? = null

    /** Builds the MediaPlayer bound to the encrypted chunk data source. */
    private fun createVideoPlayer(meta: ChunkedEpisodeMeta, dataSource: ChunkedMediaDataSource, onReady: (android.media.MediaPlayer) -> Unit): android.media.MediaPlayer? =
        try {
            android.media.MediaPlayer().apply {
                setDataSource(dataSource)
                setOnCompletionListener { it.seekTo(0) }
                setOnErrorListener { player, _, _ ->
                    runOnUiThread { showDeniedMessage(getString(R.string.course_playback_error)) }
                    player.release()
                    true
                }
                setOnPreparedListener(onReady)
                prepareAsync()
            }
        } catch (_: Exception) {
            runOnUiThread { showDeniedMessage(getString(R.string.course_playback_error)) }
            null
        }

    /** The standard transport controls, driving the live MediaPlayer. */
    private fun attachController(controller: android.widget.MediaController, anchor: View) {
        val mediaPlayer = videoPlayer ?: return
        val control = object : android.widget.MediaController.MediaPlayerControl {
            override fun start() = mediaPlayer.start()
            override fun pause() = mediaPlayer.pause()
            override fun getDuration(): Int = mediaPlayer.duration
            override fun getCurrentPosition(): Int = mediaPlayer.currentPosition
            override fun seekTo(pos: Int) = mediaPlayer.seekTo(pos)
            override fun isPlaying(): Boolean = mediaPlayer.isPlaying
            override fun getBufferPercentage(): Int = 0
            override fun canPause(): Boolean = true
            override fun canSeekBackward(): Boolean = true
            override fun canSeekForward(): Boolean = true
            override fun getAudioSessionId(): Int = mediaPlayer.audioSessionId
        }
        controller.setMediaPlayer(control)
        controller.setAnchorView(anchor)
        anchor.post { controller.show(0) }
    }

    /** Single honest denial screen (no fake empty players). */
    private fun showDeniedMessage(message: String) {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            gravity = Gravity.CENTER
        }
        root.addView(TextView(this).apply { text = message; textSize = 15f; gravity = Gravity.CENTER })
        setContentView(root)
    }

    /** Small non-interactive title overlay so the player stays honest about what plays. */
    private fun appendTitleOverlay(meta: ChunkedEpisodeMeta) {
        val overlay = TextView(this).apply {
            text = meta.title ?: getString(R.string.course_playback_overlay)
            textSize = 12f
            alpha = 0.85f
            setPadding(24, 16, 24, 16)
        }
        val parent: android.view.ViewGroup? = window.decorView as? android.view.ViewGroup
        if (parent == null) return
        runCatching {
            val params = android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            )
            parent.addView(overlay, 0, params)
        }
    }

    override fun onStop() {
        controlSurface?.onStop()
        super.onStop()
    }

    override fun onDestroy() {
        controlSurface?.onDestroy()
        controlSurface = null
        workExecutor?.shutdownNow()
        workExecutor = null
        videoPlayer?.runCatching { stop() }
        videoPlayer?.runCatching { release() }
        videoPlayer = null
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_EPISODE_ID = "com.cms.student.extra.OFFLINE_COURSE_EPISODE_ID"

        fun intent(context: Context, episodeId: String): Intent =
            Intent(context, OfflineCoursePlayerActivity::class.java)
                .putExtra(EXTRA_EPISODE_ID, episodeId)
    }
}
