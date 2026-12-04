package com.cms.student

import android.content.Context
import android.content.Intent
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.os.Bundle
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.MediaController
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.cms.student.media.ChunkedEpisodeMeta
import com.cms.student.media.ChunkedMediaDataSource

/**
 * F1 (recon fix, 2026-12) — in-app ONLY player for chunked offline course
 * episodes. The platform player is bound to a [ChunkedMediaDataSource] over
 * the encrypted chunk store: it decrypts ONE 4 MiB chunk at a time in memory
 * on demand, so playback, seeking, and mid-stream reads all work WITHOUT the
 * retired HTTP loopback server — the cleartext socket the strict network
 * security config forbids on API 28+ (the old player could not actually play
 * on any supported device).
 *
 * Everything else keeps the W5b-ii containment contract: FLAG_SECURE on the
 * window (owner lock 5), no external intents, no shares, no recents
 * thumbnails (noHistory in the manifest), entitlement gating stays at the
 * bridge's openOfflineCourseEpisode step (stored server-issued expiry), and
 * the player is released on destroy.
 *
 * Audio episodes render the minimal audio surface (title + note + the same
 * MediaPlayer pipeline); video episodes render a [SurfaceView] the
 * MediaPlayer draws into, with the standard [MediaController] for
 * seek/pause/progress (seeking = arbitrary readAt byte ranges through the
 * same encrypted chunk walk).
 */
class OfflineCoursePlayerActivity : AppCompatActivity() {

    private var player: MediaPlayer? = null
    private var playerPrepared = false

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
        if (meta.type == "audio") {
            renderAudioPlayer(meta, dataSource)
        } else {
            renderVideoPlayer(meta, dataSource)
        }
    }

    // =====================================================================
    // Player construction — ONE pipeline, two surfaces
    // =====================================================================

    /** Builds the MediaPlayer bound to the encrypted chunk data source. */
    private fun createPlayer(meta: ChunkedEpisodeMeta, dataSource: MediaDataSource, onReady: (MediaPlayer) -> Unit): MediaPlayer? =
        try {
            MediaPlayer().apply {
                setDataSource(dataSource)
                setOnCompletionListener { it.seekTo(0) }
                setOnErrorListener { player, _, _ ->
                    runOnUiThread { showDeniedMessage(getString(R.string.course_playback_error)) }
                    player.release()
                    playerPrepared = false
                    true
                }
                setOnPreparedListener { prepared ->
                    playerPrepared = true
                    onReady(prepared)
                }
                prepareAsync()
            }
        } catch (_: Exception) {
            runOnUiThread { showDeniedMessage(getString(R.string.course_playback_error)) }
            null
        }

    /** Video surface: [SurfaceView] + [MediaController], fed by the data source. */
    private fun renderVideoPlayer(meta: ChunkedEpisodeMeta, dataSource: MediaDataSource) {
        val container = FrameLayout(this)
        val surface = SurfaceView(this)
        val controller = MediaController(this)
        container.addView(
            surface,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER)
        )
        setContentView(container)
        appendTitleOverlay(meta)
        surface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                val active = createPlayer(meta, dataSource) { player ->
                    player.setDisplay(surface.holder)
                    attachController(controller, surface)
                    player.start()
                }
                active?.let { player = it }
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
            override fun surfaceDestroyed(holder: SurfaceHolder) = Unit
        })
    }

    /** Audio surface: minimal player on the same encrypted pipeline. */
    private fun renderAudioPlayer(meta: ChunkedEpisodeMeta, dataSource: MediaDataSource) {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 48, 32, 32)
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val title = TextView(this).apply {
            text = meta.title ?: getString(R.string.course_playback_audio_fallback)
            textSize = 18f
            gravity = Gravity.CENTER
        }
        val note = TextView(this).apply {
            setText(R.string.course_playback_audio_note)
            textSize = 13f
            setPadding(0, 24, 0, 24)
            gravity = Gravity.CENTER
        }
        root.addView(title)
        root.addView(note)
        setContentView(root)
        appendTitleOverlay(meta)
        player = createPlayer(meta, dataSource) { it.start() }
    }

    /** The standard transport controls, driving the live MediaPlayer. */
    private fun attachController(controller: MediaController, anchor: android.view.View) {
        val mediaPlayer = player ?: return
        val control = object : MediaController.MediaPlayerControl {
            override fun start() = mediaPlayer.start()
            override fun pause() = mediaPlayer.pause()
            override fun getDuration(): Int = if (playerPrepared) mediaPlayer.duration else 0
            override fun getCurrentPosition(): Int = if (playerPrepared) mediaPlayer.currentPosition else 0
            override fun seekTo(pos: Int) = mediaPlayer.seekTo(pos)
            override fun isPlaying(): Boolean = playerPrepared && mediaPlayer.isPlaying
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
        val parent: ViewGroup? = window.decorView as? ViewGroup
        if (parent == null) return
        runCatching {
            val params = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            )
            parent.addView(overlay, 0, params)
        }
    }

    override fun onDestroy() {
        player?.runCatching { stop() }
        player?.runCatching { release() }
        player = null
        playerPrepared = false
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_EPISODE_ID = "com.cms.student.extra.OFFLINE_COURSE_EPISODE_ID"

        fun intent(context: Context, episodeId: String): Intent =
            Intent(context, OfflineCoursePlayerActivity::class.java)
                .putExtra(EXTRA_EPISODE_ID, episodeId)
    }
}
