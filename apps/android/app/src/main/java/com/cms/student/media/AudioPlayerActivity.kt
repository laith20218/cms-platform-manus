package com.cms.student.media

import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.widget.ScrollView
import com.cms.student.CmsApplication
import com.cms.student.R
import com.cms.student.media.playback.AudioControlSurface
import com.cms.student.media.playback.DataSourceAudioEngine
import com.cms.student.media.playback.FileAudioEngine
import com.cms.student.shell.WatermarkOverlay
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * In-app audio player for a cached, encrypted library audio object — now on
 * the SHARED native control surface ([AudioControlSurface]): play/pause (no
 * autoplay), ±15s skip, seek bar + clock, pitch-preserving rate, A→B repeat,
 * local bookmarks with honest sync flags, and the saved-position restore
 * (local always; the server's position merges in when online).
 *
 * The decrypt path is UNCHANGED from the previous player: the object decrypts
 * to a private-cache temp file that is deleted on destroy; playback reads the
 * temp FD. No cleartext copy ever lives in shared storage and the temp file
 * never outlives the activity.
 */
class AudioPlayerActivity : MediaViewerActivity() {

    private var decryptedTemp: File? = null
    private var fileDescriptor: ParcelFileDescriptor? = null
    private var controlSurface: AudioControlSurface? = null
    private var workExecutor: ExecutorService? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = contentId
        val store = mediaFileStore()
        if (id == null || store == null) {
            finish()
            return
        }
        workExecutor = Executors.newSingleThreadExecutor()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(16, 12, 16, 8)
        }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        header.addView(TextView(this).apply {
            text = displayTitle
            textSize = 18f
            setSingleLine(true)
            setPadding(24, 16, 24, 16)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(Button(this).apply {
            setText(R.string.media_close)
            setOnClickListener { finish() }
        })
        root.addView(header)

        setContentView(ScrollView(this).apply {
            isFillViewport = true
            addView(root)
        })
        // Offline completion follow-up (Owner decision 10): the published
        // name/number watermark over the protected content.
        WatermarkOverlay.attach(this, (application as CmsApplication).nativeStudentIdentity())

        onBackground {
            val temp = store.openDecryptedTemp(id)
            if (temp == null || temp.length() == 0L) {
                runOnUiThread { showFailed(); finish() }
                return@onBackground
            }
            decryptedTemp = temp
            val descriptor = runCatching {
                ParcelFileDescriptor.open(temp, ParcelFileDescriptor.MODE_READ_ONLY)
            }.getOrNull()
            if (descriptor == null) {
                runOnUiThread { showFailed(); finish() }
                return@onBackground
            }
            fileDescriptor = descriptor
            runOnUiThread {
                val app = application as CmsApplication
                val surface = AudioControlSurface(
                    context = this,
                    engine = FileAudioEngine(temp, descriptor),
                    assetKey = "library-file:$id",
                    store = app.playbackStateStore(),
                    // PROCESS-lifetime executor: the last persist/push must never
                    // race this activity's own workExecutor shutdown (the CI
                    // API-29 crash taught exactly this).
                    executor = app.playbackExecutor(),
                    onError = { showFailed() }
                )
                controlSurface = surface
                surface.attach(root, app.playbackRemoteSync(app.playbackExecutor()))
            }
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
        fileDescriptor?.runCatching { close() }
        fileDescriptor = null
        decryptedTemp?.delete()
        decryptedTemp = null
        super.onDestroy()
    }

    private fun showFailed() {
        Toast.makeText(this, R.string.media_audio_error, Toast.LENGTH_LONG).show()
    }
}
