package com.cms.student.media

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import com.cms.student.CmsApplication
import com.cms.student.MainActivity
import com.cms.student.OfflineCoursePlayerActivity
import com.cms.student.OfflineExamActivity
import com.cms.student.R
import com.cms.student.bridge.OfflineOpenDecisions
import com.google.gson.JsonParser
import java.time.Instant
import java.util.Locale
import java.util.UUID

/**
 * Owner lock 6 — the native offline screen «وضع بدون إنترنت». Offline completion
 * follow-up (Owner decision 12): the catalog now covers EVERY offline store, not
 * just the media cache — three tabs:
 *
 *  - «الملفات» — cached library files (most recently accessed first), opened
 *    through the same entitlement-gated [MediaCacheService.openLocal] path the
 *    bridge uses; clear-all stays here.
 *  - «حزم الأسئلة» — stored question packages. Tapping one applies the same
 *    honest open decision as the web panel ([OfflineOpenDecisions.openFallback]):
 *    a stored, unexpired, non-revoked record launches the NATIVE exam player
 *    (works fully offline); refusals toast their reason.
 *  - «الكورسات» — downloaded hosted episodes; tapping one launches the chunked
 *    offline player (denied_stale surfaces honestly when its window passed).
 *
 * The sign-in entry stays on the media tab (the honest D1 bootstrap for
 * downloading content: the WebView's own session tokens are deliberately
 * unreachable from Kotlin).
 *
 * A [CacheProgressBus] listener keeps the media rows live while downloads finish.
 */
class OfflineCatalogActivity : MediaViewerActivity() {

    private val progressListener = CacheProgressBus.Listener { runOnUiThread { refreshList() } }
    private var mediaAdapter: CatalogAdapter? = null
    private var packageAdapter: PackageCatalogAdapter? = null
    private var episodeAdapter: EpisodeCatalogAdapter? = null
    private var emptyLabel: TextView? = null
    private var loginRow: LinearLayout? = null
    private var tabButtons: List<TextView> = emptyList()

    /** F6 (recon fix): in-flight async cache operations — cancelled on destroy. */
    private val pendingOperations = java.util.concurrent.CopyOnWriteArrayList<CacheOperation>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        rootLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val title = TextView(this).apply {
            setText(R.string.offline_catalog_title)
            textSize = 20f
            setPadding(24, 24, 24, 24)
        }
        header.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val clearButton = Button(this).apply {
            setText(R.string.offline_catalog_clear)
            setOnClickListener {
                // F6 (recon fix): the wipe (encrypted store + index writes) runs on the
                // cache executor; the toast + refresh land back on the main thread.
                val service = mediaService()
                if (service == null) {
                    refreshList()
                    return@setOnClickListener
                }
                val operation = service.clearCacheAsync {
                    runOnUiThread {
                        Toast.makeText(this@OfflineCatalogActivity, R.string.offline_catalog_cleared, Toast.LENGTH_SHORT).show()
                        refreshList()
                    }
                }
                pendingOperations.add(operation)
            }
        }
        header.addView(clearButton)
        rootLayout.addView(header)

        // Offline completion follow-up: the three offline-store tabs.
        val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val tabFiles = tabButton(R.string.offline_catalog_tab_files, true)
        val tabPackages = tabButton(R.string.offline_catalog_tab_packages, false)
        val tabCourses = tabButton(R.string.offline_catalog_tab_courses, false)
        tabButtons = listOf(tabFiles, tabPackages, tabCourses)
        tabFiles.setOnClickListener { selectTab(0) }
        tabPackages.setOnClickListener { selectTab(1) }
        tabCourses.setOnClickListener { selectTab(2) }
        tabs.addView(tabFiles, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        tabs.addView(tabPackages, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        tabs.addView(tabCourses, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        rootLayout.addView(tabs)

        // Offline practice (contentVersion 3, 2026-12): the practice-package
        // download entry — the native counterpart of the web CTA. Visible only on
        // the packages tab; requires a native session (the honest login hint
        // covers the offline-without-session case).
        practiceDownloadButton = Button(this).apply {
            setText(R.string.practice_download_subject)
            visibility = android.view.View.GONE
            setOnClickListener { chooseSubjectForPracticeDownload() }
        }
        rootLayout.addView(practiceDownloadButton, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        practiceDownloadStatus = TextView(this).apply {
            textSize = 12f
            visibility = android.view.View.GONE
            setPadding(24, 4, 24, 8)
        }
        rootLayout.addView(practiceDownloadStatus)

        emptyLabel = TextView(this).apply {
            setText(R.string.offline_catalog_empty)
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(32, 48, 32, 16)
        }
        rootLayout.addView(emptyLabel, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        val loginHint = TextView(this).apply {
            setText(R.string.offline_catalog_login_hint)
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(32, 4, 32, 8)
            visibility = View.GONE
        }
        val loginButton = Button(this).apply {
            setText(R.string.offline_catalog_login)
            setOnClickListener {
                runCatching {
                    startActivity(Intent(this@OfflineCatalogActivity, MainActivity::class.java))
                }
            }
            visibility = View.GONE
        }
        // Offline library batch-download: the native multi-file flow — the files
        // tab header carries the entry so the student never has to download
        // library files one by one manually again.
        rootLayout.addView(Button(this).apply {
            setText(R.string.batch_catalog_entry)
            setOnClickListener {
                runCatching {
                    startActivity(
                        com.cms.student.media.batch.OfflineLibraryBatchActivity.intent(this@OfflineCatalogActivity)
                    )
                }
            }
        })

        loginRow = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
        loginRow?.addView(loginHint)
        loginRow?.addView(loginButton)
        rootLayout.addView(loginRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        val list = ListView(this)
        rootLayout.addView(list, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        mediaAdapter = CatalogAdapter()
        packageAdapter = PackageCatalogAdapter()
        episodeAdapter = EpisodeCatalogAdapter()
        list.adapter = mediaAdapter
        list.setOnItemClickListener { _, _, position, _ ->
            when (currentTab) {
                0 -> mediaAdapter?.entryAt(position)?.let { open(it) }
                1 -> packageAdapter?.entryAt(position)?.let { openPackage(it) }
                else -> episodeAdapter?.entryAt(position)?.let { openEpisode(it) }
            }
        }
        setContentView(rootLayout)
        refreshList()
    }

    private fun tabButton(labelRes: Int, selected: Boolean): TextView = TextView(this).apply {
        setText(labelRes)
        textSize = 14f
        gravity = Gravity.CENTER
        setPadding(16, 18, 16, 18)
        applyTabState(selected)
    }

    /** Programmatic tab styling (the app carries no drawable/color resources). */
    private fun TextView.applyTabState(selected: Boolean) {
        if (selected) {
            setTextColor(android.graphics.Color.parseColor("#006B5E"))
            paint.isFakeBoldText = true
            setBackgroundColor(android.graphics.Color.parseColor("#14006B5E"))
        } else {
            setTextColor(android.graphics.Color.parseColor("#666666"))
            paint.isFakeBoldText = false
            background = null
        }
    }

    private lateinit var practiceDownloadButton: Button
    private lateinit var practiceDownloadStatus: TextView

    private fun selectTab(index: Int) {
        currentTab = index
        tabButtons.forEachIndexed { position, button -> button.applyTabState(position == index) }
        currentListView()?.adapter = when (index) {
            0 -> mediaAdapter
            1 -> packageAdapter
            else -> episodeAdapter
        }
        practiceDownloadButton.visibility = if (index == 1) android.view.View.VISIBLE else android.view.View.GONE
        refreshList()
    }

    /**
     * Offline practice — the subject picker for a practice-package download.
     * The entitled subject list loads through the native session; picking one
     * starts the progress-aware practice download (contentVersion 3). Honest
     * states: no session → the login hint; transport failure → the truthful
     * status line; a rejected download → denied code, nothing faked.
     */
    private fun chooseSubjectForPracticeDownload() {
        val app = application as com.cms.student.CmsApplication
        val runtime = app.authenticatedOfflineRuntime()
        val client = app.offlineApiClient()
        if (runtime == null || client == null) {
            Toast.makeText(this, R.string.offline_catalog_login_hint, Toast.LENGTH_LONG).show()
            return
        }
        practiceDownloadStatus.visibility = android.view.View.VISIBLE
        practiceDownloadStatus.text = getString(R.string.offline_exam_sync_checking)
        Thread {
            val subjects = runCatching { client.mySubjects(runtime.session()) }.getOrDefault(emptyList())
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                if (subjects.isEmpty()) {
                    practiceDownloadStatus.text = getString(R.string.offline_exam_network_failure)
                    return@runOnUiThread
                }
                val names = subjects.map { it.second.ifBlank { it.first.toString() } }.toTypedArray()
                android.app.AlertDialog.Builder(this)
                    .setTitle(R.string.practice_download_subject)
                    .setItems(names) { _, which ->
                        val (subjectId, subjectName) = subjects[which]
                        downloadPracticePackage(app, runtime, subjectId, subjectName)
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
                practiceDownloadStatus.visibility = android.view.View.GONE
            }
        }.start()
    }

    private fun downloadPracticePackage(
        app: com.cms.student.CmsApplication,
        runtime: com.cms.student.AuthenticatedOfflineRuntime,
        subjectId: java.util.UUID,
        subjectName: String
    ) {
        practiceDownloadStatus.visibility = android.view.View.VISIBLE
        practiceDownloadStatus.text = getString(R.string.practice_downloading, subjectName)
        app.practiceRepository().downloadPracticePackage(
            runtime, subjectId,
            onProgress = { percent ->
                runOnUiThread {
                    if (!isDestroyed && !isFinishing) {
                        practiceDownloadStatus.text = getString(R.string.practice_downloading_pct, subjectName, percent)
                    }
                }
            }
        ) { packageId ->
            if (isDestroyed || isFinishing) return@downloadPracticePackage
            practiceDownloadStatus.text = when (packageId) {
                null -> getString(R.string.offline_exam_rejected)
                else -> getString(R.string.practice_downloaded)
            }
            if (packageId != null) refreshList()
        }
    }

    private var currentTab = 0
    private var listView: ListView? = null

    private fun currentListView(): ListView? {
        if (listView == null) {
            var found: ListView? = null
            for (index in 0 until rootLayout.childCount) {
                val child = rootLayout.getChildAt(index)
                if (child is ListView) found = child
            }
            listView = found
        }
        return listView
    }

    private fun open(entry: MediaCacheEntry) {
        val service = mediaService() ?: return
        // F6 (recon fix): the bounded entitlement re-check is a REAL network call when
        // the device is online — it runs on the cache executor now, never on the UI
        // thread (where Android forbids networking; the old swallowed
        // NetworkOnMainThreadException silently degraded every online open into
        // UNAVAILABLE and could surface a false denied_stale). The verdict marshals
        // back to the main thread; destruction cancels the pending operation.
        val operation = service.openLocalAsync(entry.contentId) { code ->
            runOnUiThread { showOpenResult(code) }
        }
        pendingOperations.add(operation)
    }

    /** Saved practice packages open the offline bank; official exam packages stay online-only. */
    private fun openPackage(row: CatalogPackageRow) {
        if (com.cms.student.bridge.OfflineExamLaunchPolicy.isOfflinePracticePackage(row.contentVersion)) {
            val subjectId = row.subjectId
            if (subjectId == null) {
                Toast.makeText(this, R.string.offline_catalog_package_unavailable, Toast.LENGTH_LONG).show()
                return
            }
            runCatching {
                startActivity(com.cms.student.bank.OfflineBankActivity.intent(this, row.packageId, subjectId))
            }.onFailure {
                Toast.makeText(this, R.string.offline_catalog_package_unavailable, Toast.LENGTH_LONG).show()
            }
            return
        }
        if (!com.cms.student.bridge.OfflineExamLaunchPolicy.canLaunchOfficialExamOffline()) {
            Toast.makeText(this, R.string.offline_official_exam_requires_internet, Toast.LENGTH_LONG).show()
            return
        }
        val application = application as CmsApplication
        when (val decision = application.storedPackageOpenDecision(row.packageId)) {
            is OfflineOpenDecisions.StoredPackageOpenFallback.OpenOffline -> runCatching {
                startActivity(OfflineExamActivity.intent(this, decision.packageId, decision.subjectId))
            }
            is OfflineOpenDecisions.StoredPackageOpenFallback.Refused -> when (decision.reason) {
                OfflineOpenDecisions.StoredPackageOpenFallback.Reason.EXPIRED ->
                    Toast.makeText(this, R.string.offline_catalog_package_expired, Toast.LENGTH_LONG).show()
                OfflineOpenDecisions.StoredPackageOpenFallback.Reason.REVOKED ->
                    Toast.makeText(this, R.string.offline_catalog_package_revoked, Toast.LENGTH_LONG).show()
                else ->
                    Toast.makeText(this, R.string.offline_catalog_package_unavailable, Toast.LENGTH_LONG).show()
            }
            null -> Toast.makeText(this, R.string.offline_catalog_package_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    /** Offline completion follow-up — a downloaded episode opens the chunked player. */
    private fun openEpisode(row: CatalogEpisodeRow) {
        val application = application as CmsApplication
        when (application.offlineCourseBridge().courseEpisodeStatus(row.episodeId)) {
            "ready" -> runCatching {
                startActivity(OfflineCoursePlayerActivity.intent(this, row.episodeId))
            }
            "denied_stale" -> Toast.makeText(this, R.string.offline_catalog_episode_stale, Toast.LENGTH_LONG).show()
            else -> Toast.makeText(this, R.string.offline_catalog_episode_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    /** Maps one async open result code to its user-facing toast (main thread). */
    private fun showOpenResult(code: String) {
        when (code) {
            CacheStatus.OPENED -> Unit
            CacheStatus.DENIED_AUTH -> Toast.makeText(this, R.string.media_open_denied_auth, Toast.LENGTH_LONG).show()
            CacheStatus.DENIED_STALE -> Toast.makeText(this, R.string.media_open_denied_stale, Toast.LENGTH_LONG).show()
            else -> Toast.makeText(this, R.string.media_open_failed, Toast.LENGTH_LONG).show()
        }
    }

    private fun refreshList() {
        val service = mediaService()
        val mediaCount = service?.catalogEntries()?.size ?: 0
        val packageCount = packageAdapter?.refresh()?.size ?: 0
        val episodeCount = episodeAdapter?.refresh()?.size ?: 0
        val counts = listOf(mediaCount, packageCount, episodeCount)
        val currentEmpty = counts.getOrNull(currentTab) == 0
        emptyLabel?.visibility = if (currentEmpty) View.VISIBLE else View.GONE
        loginRow?.visibility = if (
            currentTab == 0 && mediaCount == 0 && service?.hasNativeSession() == false
        ) View.VISIBLE else View.GONE
        mediaAdapter?.notifyDataSetChanged()
        packageAdapter?.notifyDataSetChanged()
        episodeAdapter?.notifyDataSetChanged()
    }

    override fun onStart() {
        super.onStart()
        mediaService()?.let { service ->
            service.progressBus().register(progressListener)
        }
        refreshList()
    }

    override fun onStop() {
        mediaService()?.let { service ->
            service.progressBus().unregister(progressListener)
        }
        super.onStop()
    }

    override fun onDestroy() {
        // F6 (recon fix): a destroyed catalog must never be called back (its window is
        // gone); pending entitlement checks are cancelled so their callbacks are
        // suppressed instead of touching a dead Activity.
        pendingOperations.forEach { it.cancel() }
        pendingOperations.clear()
        super.onDestroy()
    }

    // =====================================================================
    // Tab 0 — cached library files (Night Task 3 behavior, unchanged rows)
    // =====================================================================

    /** Two-line rows: title; kind label + size + offline-availability badge. */
    private inner class CatalogAdapter : BaseAdapter() {

        private var entries: List<MediaCacheEntry> = emptyList()

        fun entryAt(position: Int): MediaCacheEntry? = synchronized(this) {
            refresh()
            entries.getOrNull(position)
        }

        override fun getCount(): Int = synchronized(this) {
            refresh()
            entries.size
        }

        override fun getItem(position: Int): Any? = entryAt(position)
        override fun getItemId(position: Int): Long = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View {
            val row = convertView as? LinearLayout ?: LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(32, 20, 32, 20)
            }
            val entry = entryAt(position) ?: return row
            val service = mediaService()

            if (row.childCount == 0) {
                row.addView(TextView(parent.context).apply { textSize = 16f; setSingleLine(true) })
                row.addView(TextView(parent.context).apply { textSize = 13f })
            }
            val titleView = row.getChildAt(0) as TextView
            val subtitleView = row.getChildAt(1) as TextView
            titleView.text = entry.displayName ?: entry.contentId
            val kindLabel = kindLabelFor(entry.kind)
            val usableOffline = service?.isUsableOffline(entry.contentId) ?: false
            val badge = getString(
                if (usableOffline) R.string.offline_catalog_available else R.string.offline_catalog_needs_refresh
            )
            subtitleView.text = "$kindLabel — ${formatSize(entry.bytes)} — $badge"
            return row
        }

        private fun refresh() {
            entries = mediaService()?.catalogEntries() ?: emptyList()
        }
    }

    // =====================================================================
    // Tab 1 — stored question packages (safe rows only)
    // =====================================================================

    /** One safe package row parsed from the packages bridge surface. */
    data class CatalogPackageRow(
        val packageId: UUID,
        /** The FIRST allowed subject id — the native bank's per-subject scope (null → no bank button). */
        val subjectId: UUID?,
        /** Manifest content version; v3 is practice, older versions are official exam packages. */
        val contentVersion: Int?,
        val expiresAt: Instant,
        val questionCount: Int?,
        val pendingAnswerCount: Int
    )

    private inner class PackageCatalogAdapter : BaseAdapter() {

        private var rows: List<CatalogPackageRow> = emptyList()

        fun refresh(): List<CatalogPackageRow> {
            rows = parsePackageRows()
            return rows
        }

        fun entryAt(position: Int): CatalogPackageRow? = rows.getOrNull(position)

        override fun getCount(): Int = rows.size
        override fun getItem(position: Int): Any? = rows.getOrNull(position)
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View {
            val row = convertView as? LinearLayout ?: LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(32, 20, 32, 20)
            }
            val entry = entryAt(position) ?: return row
            if (row.childCount == 0) {
                row.addView(TextView(parent.context).apply { textSize = 16f; setSingleLine(true) })
                row.addView(TextView(parent.context).apply { textSize = 13f })
                // Offline question-bank: the row carries a SECOND action next to
                // the terminal exam flow — the native bank browse for this
                // package's questions. Row tap keeps the EXISTING exam behavior.
                row.addView(LinearLayout(parent.context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.END
                })
            }
            (row.getChildAt(0) as TextView).setText(R.string.offline_catalog_package_row_title)
            val meta = mutableListOf<String>()
            entry.questionCount?.let { meta.add("$it سؤال") }
            if (entry.pendingAnswerCount > 0) meta.add("إجابات بانتظار المزامنة: ${entry.pendingAnswerCount}")
            val expired = !entry.expiresAt.isAfter(Instant.now())
            meta.add(if (expired) "منتهية الصلاحية" else "تنتهي: ${entry.expiresAt}")
            (row.getChildAt(1) as TextView).text = meta.joinToString(separator = " — ")
            val actions = row.getChildAt(2) as LinearLayout
            actions.removeAllViews()
            // The bank button appears ONLY for a row whose subject scope is known
            // (the bank opens the package through its subject binding); a legacy
            // row without subject ids still lists and opens the exam flow as before.
            entry.subjectId?.let { subjectId ->
                actions.addView(Button(parent.context).apply {
                    setText(R.string.bank_catalog_action)
                    contentDescription = getString(R.string.bank_catalog_action)
                    setOnClickListener {
                        runCatching {
                            startActivity(
                                com.cms.student.bank.OfflineBankActivity.intent(
                                    this@OfflineCatalogActivity, entry.packageId, subjectId
                                )
                            )
                        }
                    }
                })
            }
            return row
        }

        /** Safe-row parse of listOfflinePackages() (bounded, fail-closed per row). */
        private fun parsePackageRows(): List<CatalogPackageRow> {
            val application = application as CmsApplication
            val raw = runCatching { application.offlinePackageBridge().listOfflinePackages() }.getOrNull() ?: return emptyList()
            if (raw.isBlank() || raw == "[]") return emptyList()
            return runCatching {
                val array = JsonParser.parseString(raw).takeIf { it.isJsonArray }?.asJsonArray ?: return emptyList()
                array.mapNotNull { element ->
                    val obj = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                    val packageId = obj.get("packageId")?.takeUnless { it.isJsonNull }?.asString
                        ?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: return@mapNotNull null
                    val expiresAt = obj.get("expiresAt")?.takeUnless { it.isJsonNull }?.asString
                        ?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return@mapNotNull null
                    // Offline question-bank: the row carries the FIRST allowed subject
                    // so the native bank opens the same subject scope the package ships.
                    val subjectId = obj.getAsJsonArray("subjectIds")
                        ?.firstOrNull { it.isJsonPrimitive }?.asString
                        ?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                    CatalogPackageRow(
                        packageId = packageId,
                        subjectId = subjectId,
                        contentVersion = obj.get("contentVersion")?.takeUnless { it.isJsonNull }
                            ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                            ?.asInt,
                        expiresAt = expiresAt,
                        questionCount = obj.get("questionCount")?.takeUnless { it.isJsonNull }?.asInt,
                        pendingAnswerCount = obj.get("pendingAnswerCount")?.takeUnless { it.isJsonNull }?.asInt ?: 0
                    )
                }
            }.getOrDefault(emptyList())
        }
    }

    // =====================================================================
    // Tab 2 — downloaded hosted course episodes (safe rows only)
    // =====================================================================

    /** One safe episode row parsed from the courses bridge surface. */
    data class CatalogEpisodeRow(val episodeId: String, val title: String?, val bytes: Long?)

    private inner class EpisodeCatalogAdapter : BaseAdapter() {

        private var rows: List<CatalogEpisodeRow> = emptyList()

        fun refresh(): List<CatalogEpisodeRow> {
            rows = parseEpisodeRows()
            return rows
        }

        fun entryAt(position: Int): CatalogEpisodeRow? = rows.getOrNull(position)

        override fun getCount(): Int = rows.size
        override fun getItem(position: Int): Any? = rows.getOrNull(position)
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View {
            val row = convertView as? LinearLayout ?: LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(32, 20, 32, 20)
            }
            val entry = entryAt(position) ?: return row
            if (row.childCount == 0) {
                row.addView(TextView(parent.context).apply { textSize = 16f; setSingleLine(true) })
                row.addView(TextView(parent.context).apply { textSize = 13f })
            }
            (row.getChildAt(0) as TextView).text = entry.title ?: getString(R.string.offline_catalog_episode_row_title)
            (row.getChildAt(1) as TextView).text = entry.bytes?.let { formatSize(it) } ?: ""
            return row
        }

        /** Safe-row parse of listOfflineCourseEpisodes() (bounded, fail-closed per row). */
        private fun parseEpisodeRows(): List<CatalogEpisodeRow> {
            val application = application as CmsApplication
            val raw = runCatching { application.offlineCourseBridge().listOfflineCourseEpisodes() }.getOrNull() ?: return emptyList()
            if (raw.isBlank() || raw == "[]") return emptyList()
            return runCatching {
                val array = JsonParser.parseString(raw).takeIf { it.isJsonArray }?.asJsonArray ?: return emptyList()
                array.mapNotNull { element ->
                    val obj = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                    val episodeId = obj.get("episodeId")?.takeUnless { it.isJsonNull }?.asString
                        ?.trim()?.takeIf { it.isNotEmpty() && it.length <= 256 } ?: return@mapNotNull null
                    CatalogEpisodeRow(
                        episodeId = episodeId,
                        title = obj.get("title")?.takeUnless { it.isJsonNull }?.asString?.trim()?.takeIf { it.isNotEmpty() },
                        bytes = obj.get("bytes")?.takeUnless { it.isJsonNull }?.asLong
                    )
                }
            }.getOrDefault(emptyList())
        }
    }

    private fun kindLabelFor(kind: MediaKind): String = getString(
        when (kind) {
            MediaKind.PDF -> R.string.media_kind_pdf
            MediaKind.TEXT -> R.string.media_kind_txt
            MediaKind.HTML -> R.string.media_kind_html
            MediaKind.IMAGE -> R.string.media_kind_image
            MediaKind.VIDEO -> R.string.media_kind_video
            MediaKind.AUDIO -> R.string.media_kind_audio
        }
    )

    private fun formatSize(bytes: Long): String =
        String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
}
