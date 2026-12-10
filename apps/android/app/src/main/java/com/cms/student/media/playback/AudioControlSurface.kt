package com.cms.student.media.playback

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import java.util.Locale

/**
 * The unified NATIVE audio control surface — ONE implementation serving BOTH
 * offline players (library audio files and audio course episodes), closing
 * the web-player parity gap (the old surfaces: a bare play/pause + seek bar
 * for files, and a bare autoplaying title for episodes).
 *
 * Web-player functions this surface provides (see the report's parity
 * matrix): play/pause (NO autoplay — the user always starts playback),
 * position + duration clock, a draggable seek bar (the honest native
 * replacement for the web waveform — no local waveform data exists and
 * computing one would decode the whole file), ±15s skip, the pitch-preserving
 * rate ladder (0.75×–2×), A→B repeat with validation, local bookmarks with
 * honest per-item sync flags, and the saved-position restore.
 *
 * Lifecycle contract: the OWNING ACTIVITY drives [onStop]/[onDestroy] and
 * owns the [AudioEngine] release order (release AFTER this surface stops its
 * tick handler). The surface pauses playback on [onStop] (no background
 * playback is claimed — that would need a foreground service + permission,
 * deliberately out of scope), saves the position on every meaningful stop,
 * and handles audio focus per platform guidance (transient loss pauses;
 * playback resumes only by the user's own tap).
 *
 * Persistence + remote sync: the LOCAL store is the source the UI shows;
 * the injected [RemoteSync] pushes best-effort progress and unsynced
 * bookmarks when online — the surface NEVER displays a synced claim before
 * the server confirmed it (the bookmark list re-renders from the stored
 * state, where `synced` flips only after confirmation).
 */
class AudioControlSurface(
    private val context: Context,
    private val engine: AudioEngine,
    private val assetKey: String,
    private val store: PlaybackStateStore,
    private val executor: java.util.concurrent.Executor,
    private val onError: () -> Unit
) {

    /** Best-effort server sync seams; the default is offline (no network at all). */
    interface RemoteSync {
        /** Pushes the saved position (progress seconds + duration). */
        fun pushProgress(assetKey: String, state: PlaybackAssetState) = Unit
        /** Pushes one unsynced bookmark; answers true only after the server confirms. */
        fun pushBookmark(assetKey: String, bookmark: PlaybackBookmark, onConfirmed: (Boolean) -> Unit) = Unit
        /** Asks the server for its saved position (null = offline/no session). */
        fun fetchServerPosition(assetKey: String, onResult: (Int?) -> Unit) = onResult(null)
    }

    private val uiHandler = Handler(Looper.getMainLooper())
    private var remote: RemoteSync = object : RemoteSync {}

    // Views
    private lateinit var clockLabel: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var playPauseButton: Button
    private lateinit var abStatusLabel: TextView
    private lateinit var bookmarksList: LinearLayout
    private lateinit var bookmarkSummary: TextView

    // Runtime state
    private var durationMillis: Int = 0
    private var prepared = false
    private var restoringPositionSeconds = 0
    private var loopASeconds: Int? = null
    private var loopBSeconds: Int? = null
    private var lastPersistSeconds = -1

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var focusRequest: AudioFocusRequest? = null

    /** The 500 ms tick: clock/seek updates + A-B enforcement (UI thread). */
    private val tick = object : Runnable {
        override fun run() {
            if (prepared) {
                val position = engine.currentPositionMillis()
                if (durationMillis > 0) {
                    seekBar.max = durationMillis
                    seekBar.progress = position
                    clockLabel.text = clockText(position)
                }
                enforceLoop(position)
                maybePersistPosition(position)
            }
            uiHandler.postDelayed(this, TICK_MILLIS)
        }
    }

    // =====================================================================
    // Construction + restore
    // =====================================================================

    /** Builds the whole surface into [container] and restores the saved state. */
    fun attach(container: LinearLayout, remoteSync: RemoteSync) {
        remote = remoteSync
        buildUi(container)
        restoreSavedState()
        engine.prepareAsync(
            onReady = { duration ->
                prepared = true
                durationMillis = duration
                onPrepared(duration)
            },
            onError = {
                prepared = false
                onError()
            }
        )
        uiHandler.post(tick)
    }

    private fun restoreSavedState() {
        runCatching {
            executor.execute {
                val saved = store.load(assetKey)
                // LOCAL first — instant and offline-safe; the student's saved
                // position applies before anything network touches the surface.
                uiHandler.post { applyRestoredState(saved) }
                // Online merge (best-effort, silent): when the server's saved
                // position is AHEAD of the local one, resume from the further
                // point — the same intent the web player's server restore has.
                remote.fetchServerPosition(assetKey) { serverPosition ->
                    if (serverPosition != null && serverPosition > saved.positionSeconds) {
                        runCatching {
                            executor.execute {
                                val merged = store.mutate(assetKey) { state ->
                                    PlaybackOps.mergeRestorePosition(state, serverPosition)
                                }
                                uiHandler.post { applyRestoredState(merged) }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun applyRestoredState(state: PlaybackAssetState) {
        restoringPositionSeconds = state.positionSeconds
        loopASeconds = state.loopASeconds
        loopBSeconds = state.loopBSeconds
        refreshAbStatus()
        rateSpinnerSet(state.rate)
        renderBookmarks(state)
        if (state.positionSeconds > 0 && prepared) {
            engine.seekTo(state.positionSeconds * 1000)
        }
    }

    private fun onPrepared(duration: Int) {
        durationMillis = duration
        clockLabel.text = clockText(0)
        // Restore the saved position once the engine is ready (NO autoplay —
        // the student starts playback; the old file player used to autoplay).
        if (restoringPositionSeconds > 0) {
            engine.seekTo(restoringPositionSeconds * 1000)
            clockLabel.text = clockText(restoringPositionSeconds * 1000)
        }
        playPauseButton.isEnabled = true
        persistNow()
    }

    // =====================================================================
    // UI construction (programmatic — the app's convention)
    // =====================================================================

    private fun buildUi(container: LinearLayout) {
        clockLabel = TextView(context).apply {
            text = clockText(0)
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(8, 20, 8, 4)
        }
        container.addView(clockLabel)

        seekBar = SeekBar(context).apply {
            max = 0
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) = Unit
                override fun onStartTrackingTouch(bar: SeekBar?) = Unit
                override fun onStopTrackingTouch(bar: SeekBar?) {
                    if (prepared) engine.seekTo(bar?.progress ?: 0)
                }
            })
        }
        container.addView(seekBar)

        val controls = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        playPauseButton = Button(context).apply {
            text = context.getString(com.cms.student.R.string.audio_play)
            isEnabled = false
            setOnClickListener { togglePlayPause() }
            minHeight = MIN_TOUCH_PX
        }
        val back15 = Button(context).apply {
            text = context.getString(com.cms.student.R.string.audio_back_15)
            setOnClickListener { skipBy(-SKIP_SECONDS) }
            minHeight = MIN_TOUCH_PX
        }
        val forward15 = Button(context).apply {
            text = context.getString(com.cms.student.R.string.audio_forward_15)
            setOnClickListener { skipBy(+SKIP_SECONDS) }
            minHeight = MIN_TOUCH_PX
        }
        controls.addView(back15)
        controls.addView(playPauseButton)
        controls.addView(forward15)
        container.addView(controls)

        val secondary = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        secondary.addView(Button(context).apply {
            text = context.getString(com.cms.student.R.string.audio_set_point_a)
            setOnClickListener { setLoopA() }
            minHeight = MIN_TOUCH_PX
        })
        secondary.addView(Button(context).apply {
            text = context.getString(com.cms.student.R.string.audio_set_point_b)
            setOnClickListener { setLoopB() }
            minHeight = MIN_TOUCH_PX
        })
        secondary.addView(Button(context).apply {
            text = context.getString(com.cms.student.R.string.audio_clear_repeat)
            setOnClickListener { clearLoop() }
            minHeight = MIN_TOUCH_PX
        })
        container.addView(secondary)
        abStatusLabel = TextView(context).apply {
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(8, 6, 8, 4)
        }
        container.addView(abStatusLabel)

        // The rate ladder (pitch preserved by the engines).
        val rateRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        rateRow.addView(TextView(context).apply {
            text = context.getString(com.cms.student.R.string.audio_rate)
            setPadding(8, 8, 8, 8)
            gravity = Gravity.CENTER
        })
        val rateLabels = PlaybackOps.RATES.map { rateLabel(it) }
        val rateSpinner = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_item, rateLabels)
                .also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                    if (prepared) engine.setRate(PlaybackOps.RATES.getOrNull(position) ?: 1.0f)
                }

                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
            }
            tag = RATE_SPINNER_TAG
        }
        rateRow.addView(rateSpinner)
        container.addView(rateRow)

        container.addView(Button(context).apply {
            text = context.getString(com.cms.student.R.string.audio_bookmark_add)
            setOnClickListener { addBookmark() }
            minHeight = MIN_TOUCH_PX
        })
        bookmarkSummary = TextView(context).apply {
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(8, 4, 8, 4)
        }
        container.addView(bookmarkSummary)
        bookmarksList = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        container.addView(bookmarksList)
    }

    private var rateSpinner: Spinner? = null

    private fun rateSpinnerSet(rate: Float) {
        if (rateSpinner == null) {
            // The spinner was built with a tag; find it in the container tree.
            rateSpinner = findRateSpinner(bookmarksList.parent as? View)
        }
        rateSpinner?.let { spinner ->
            val index = PlaybackOps.RATES.indexOf(PlaybackOps.clampRate(rate))
            if (index >= 0) spinner.setSelection(index)
        }
    }

    private fun findRateSpinner(view: View?): Spinner? {
        if (view is Spinner && view.tag == RATE_SPINNER_TAG) return view
        if (view is android.view.ViewGroup) {
            for (index in 0 until view.childCount) {
                findRateSpinner(view.getChildAt(index))?.let { return it }
            }
        }
        return null
    }

    private fun rateLabel(rate: Float): String = String.format(Locale.US, "%.2g×", rate).replace(".00×", "×")

    // =====================================================================
    // Playback control
    // =====================================================================

    private fun togglePlayPause() {
        if (!prepared) return
        if (engine.isPlaying()) pause() else play()
    }

    private fun play() {
        requestAudioFocus()
        engine.play()
        playPauseButton.text = context.getString(com.cms.student.R.string.audio_pause)
    }

    private fun pause() {
        engine.pause()
        abandonAudioFocus()
        playPauseButton.text = context.getString(com.cms.student.R.string.audio_play)
        persistNow()
    }

    private fun skipBy(seconds: Int) {
        if (!prepared) return
        val target = (engine.currentPositionMillis() + seconds * 1000)
            .coerceIn(0, if (durationMillis > 0) durationMillis else Int.MAX_VALUE)
        engine.seekTo(target)
        clockLabel.text = clockText(target)
    }

    // =====================================================================
    // A→B repeat
    // =====================================================================

    private fun setLoopA() {
        loopASeconds = engine.currentPositionMillis() / 1000
        if (loopBSeconds != null && loopASeconds!! >= loopBSeconds!!) loopBSeconds = null
        refreshAbStatus()
        persistNow()
    }

    private fun setLoopB() {
        val candidate = engine.currentPositionMillis() / 1000
        val a = loopASeconds
        if (a == null || candidate <= a) {
            abStatusLabel.text = context.getString(com.cms.student.R.string.audio_repeat_needs_b_after_a)
            return
        }
        loopBSeconds = candidate
        refreshAbStatus()
        persistNow()
    }

    private fun clearLoop() {
        loopASeconds = null
        loopBSeconds = null
        refreshAbStatus()
        persistNow()
    }

    private fun enforceLoop(positionMillis: Int) {
        val a = loopASeconds
        val b = loopBSeconds
        if (a == null || b == null) return
        val seconds = positionMillis / 1000
        if (seconds >= b) engine.seekTo(a * 1000)
        else if (seconds < a) engine.seekTo(a * 1000)
    }

    private fun refreshAbStatus() {
        val a = loopASeconds
        val b = loopBSeconds
        abStatusLabel.text = when {
            a == null -> ""
            b == null -> context.getString(com.cms.student.R.string.audio_repeat_a_set_fmt, PlaybackOps.formatClock(a))
            else -> context.getString(
                com.cms.student.R.string.audio_repeat_active_fmt,
                PlaybackOps.formatClock(a), PlaybackOps.formatClock(b)
            )
        }
    }

    // =====================================================================
    // Bookmarks (local-first, honest sync flags)
    // =====================================================================

    /** Adds one bookmark: deduplicated on the SAME whole-second position... A
     * rejected submission (process teardown) is dropped — nothing was claimed. */
    private fun addBookmark() {
        val seconds = engine.currentPositionMillis() / 1000
        runCatching {
            executor.execute {
                val next = store.mutate(assetKey) { state ->
                    PlaybackOps.addBookmark(state, seconds, PlaybackOps.formatClock(seconds), System.currentTimeMillis())
                }
                uiHandler.post { renderBookmarks(next) }
                pushUnsyncedBookmarks(next)
            }
        }
    }

    private fun removeBookmark(createdAtMillis: Long) {
        runCatching {
            executor.execute {
                val next = store.mutate(assetKey) { state -> PlaybackOps.removeBookmark(state, createdAtMillis) }
                uiHandler.post { renderBookmarks(next) }
            }
        }
    }

    /** Renders the bookmark rows from the STORED state (the honest flags). */
    private fun renderBookmarks(state: PlaybackAssetState) {
        bookmarksList.removeAllViews()
        val bookmarks = state.bookmarks.sortedByDescending { it.startSeconds }
        bookmarkSummary.text = context.getString(com.cms.student.R.string.audio_bookmark_count_fmt, bookmarks.size)
        if (bookmarks.isEmpty()) {
            bookmarkSummary.visibility = View.GONE
            return
        }
        bookmarkSummary.visibility = View.VISIBLE
        bookmarks.forEach { bookmark ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(8, 6, 8, 6)
            }
            row.addView(TextView(context).apply {
                text = if (bookmark.synced) {
                    context.getString(
                        com.cms.student.R.string.audio_bookmark_row_synced_fmt,
                        PlaybackOps.formatClock(bookmark.startSeconds), bookmark.label
                    )
                } else {
                    context.getString(
                        com.cms.student.R.string.audio_bookmark_row_local_fmt,
                        PlaybackOps.formatClock(bookmark.startSeconds), bookmark.label
                    )
                }
                textSize = 13f
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(Button(context).apply {
                text = context.getString(com.cms.student.R.string.audio_bookmark_go)
                setOnClickListener {
                    if (prepared) {
                        engine.seekTo(bookmark.startSeconds * 1000)
                        clockLabel.text = clockText(bookmark.startSeconds * 1000)
                    }
                }
                minHeight = MIN_TOUCH_PX
            })
            row.addView(Button(context).apply {
                text = context.getString(com.cms.student.R.string.audio_bookmark_remove)
                setOnClickListener { removeBookmark(bookmark.createdAtMillis) }
                minHeight = MIN_TOUCH_PX
            })
            bookmarksList.addView(row)
        }
    }

    /** Best-effort push of the UNSYNCED bookmarks — flags flip only on confirm.
     *  A rejected submission is dropped — nothing was claimed. */
    private fun pushUnsyncedBookmarks(state: PlaybackAssetState) {
        PlaybackOps.unsyncedBookmarks(state).forEach { bookmark ->
            remote.pushBookmark(assetKey, bookmark) { confirmed ->
                if (!confirmed) return@pushBookmark
                runCatching {
                    executor.execute {
                        val next = store.mutate(assetKey) { current ->
                            PlaybackOps.markBookmarkSynced(current, bookmark.createdAtMillis)
                        }
                        uiHandler.post { renderBookmarks(next) }
                    }
                }
            }
        }
    }

    // =====================================================================
    // Position persistence + remote progress
    // =====================================================================

    private fun maybePersistPosition(positionMillis: Int) {
        val seconds = positionMillis / 1000
        if (lastPersistSeconds != -1 && kotlin.math.abs(seconds - lastPersistSeconds) >= PERSIST_EVERY_SECONDS) {
            lastPersistSeconds = seconds
            persistAt(seconds)
        } else if (lastPersistSeconds == -1) {
            lastPersistSeconds = seconds
        }
    }

    /** Saves NOW (pause/stop/destroy) — the position always survives. */
    fun persistNow() {
        if (!prepared) return
        persistAt(engine.currentPositionMillis() / 1000)
    }

    private fun persistAt(seconds: Int) {
        val a = loopASeconds
        val b = loopBSeconds
        val rate = PlaybackOps.RATES.getOrNull(rateSpinner()?.selectedItemPosition ?: 0) ?: 1.0f
        runCatching {
            executor.execute {
                val next = store.mutate(assetKey) { state ->
                    state.copy(
                        positionSeconds = PlaybackOps.clampPosition(seconds),
                        durationSeconds = durationMillis / 1000,
                        rate = rate,
                        loopASeconds = a,
                        loopBSeconds = b
                    )
                }
                remote.pushProgress(assetKey, next)
            }
        }
    }

    // =====================================================================
    // Lifecycle + audio focus
    // =====================================================================

    /** The owning activity's onStop: pause + save (no background playback claim). */
    fun onStop() {
        if (prepared && engine.isPlaying()) pause()
        persistNow()
    }

    /** The owning activity's onDestroy: stop the tick + drop the focus. */
    fun onDestroy() {
        persistNow()
        uiHandler.removeCallbacks(tick)
        abandonAudioFocus()
    }

    private fun requestAudioFocus() {
        val manager = audioManager ?: return
        runCatching {
            val request = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setOnAudioFocusChangeListener { change ->
                    if (change == AudioManager.AUDIOFOCUS_LOSS ||
                        change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                    ) {
                        if (engine.isPlaying()) pause()
                    }
                }
                .build()
                .also { focusRequest = it }
            manager.requestAudioFocus(request)
        }
    }

    private fun abandonAudioFocus() {
        val manager = audioManager ?: return
        runCatching {
            focusRequest?.let { manager.abandonAudioFocusRequest(it) }
        }
    }

    // =====================================================================
    // helpers
    // =====================================================================

    private fun clockText(positionMillis: Int): String =
        "${PlaybackOps.formatClock(positionMillis / 1000)} / ${PlaybackOps.formatClock(durationMillis / 1000)}"

    private fun rateSpinner(): Spinner? {
        if (rateSpinner == null) rateSpinner = findRateSpinner(bookmarksList.parent as? View)
        return rateSpinner
    }

    private companion object {
        const val TICK_MILLIS = 500L
        const val SKIP_SECONDS = 15
        const val PERSIST_EVERY_SECONDS = 10
        const val MIN_TOUCH_PX = 48
        const val RATE_SPINNER_TAG = "audio-rate-spinner"
    }
}
