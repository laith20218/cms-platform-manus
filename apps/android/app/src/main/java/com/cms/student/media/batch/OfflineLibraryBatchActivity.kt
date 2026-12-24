package com.cms.student.media.batch

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import com.cms.student.CmsApplication
import com.cms.student.R
import com.cms.student.media.CacheProgressBus
import com.cms.student.media.CacheStatus
import com.cms.student.media.MediaViewerActivity
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Offline library BATCH download — the NATIVE multi-file flow (the observed
 * problem: the student could not download more than one library file at a
 * time without doing it manually, one by one).
 *
 * Two phases, one screen:
 *  1. the student's ENTITLED subjects (GET subjects/my-subjects — the same
 *     scope source the web bank uses);
 *  2. that subject's library files with MULTI-SELECT checkboxes and ONE
 *     «تنزيل المحدد (N)» start button.
 *
 * Batch semantics (per file, honestly independent):
 *  - Every file keeps its OWN state row: queued / downloading % / ready /
 *    failed (with its deny reason) — a progress mix-up between files is
 *    impossible (each row reads its own contentId's status through the cache
 *    service's per-id states + progress bus).
 *  - Already-saved files (same version) are skipped — never a duplicate
 *    download; the row shows «محفوظ».
 *  - One file's failure does NOT stop the batch: the remaining files
 *    continue on the service's download executor.
 *  - Per-file retry (error) and cancel (in flight) buttons; canceling one
 *    file leaves the rest of the batch running.
 *  - Type resolution is the web bulk flow's: the file detail's MIME first,
 *    the list row's API type fallback — a Summary row that is really a PDF
 *    downloads as PDF.
 *
 * Threading/lifecycle: every network/store call runs on the activity's
 * background executor with guarded callbacks; the progress bus listener
 * refreshes rows live and is unregistered on stop; pending work is dropped
 * on destroy (F6 pattern). The screen needs connectivity for the LISTS and
 * starts — honest states say so; cached-content browsing stays with the
 * offline catalog.
 */
class OfflineLibraryBatchActivity : MediaViewerActivity() {

    private var subjectId: UUID? = null
    private var subjectName: String? = null

    private val selectedIds = CopyOnWriteArraySet<UUID>()
    private val rows = mutableListOf<NativeLibraryFileRow>()
    private val statusById = mutableMapOf<UUID, String>()
    private val typeById = mutableMapOf<UUID, String?>()
    private var entitlementToken: String? = null

    private var list: ListView? = null
    private var statusLine: TextView? = null
    private var startButton: Button? = null
    private var fileAdapter: BatchFileAdapter? = null

    private val progressListener = CacheProgressBus.Listener { runOnUiThread { refreshStatuses() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        subjectId = intent.getStringExtra(EXTRA_SUBJECT_ID)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        subjectName = intent.getStringExtra(EXTRA_SUBJECT_NAME)
        buildContentView()
        if (subjectId == null) {
            loadSubjects()
        } else {
            loadFiles()
        }
    }

    override fun onStart() {
        super.onStart()
        mediaService()?.let { it.progressBus().register(progressListener) }
    }

    override fun onStop() {
        mediaService()?.let { it.progressBus().unregister(progressListener) }
        super.onStop()
    }

    // =====================================================================
    // UI
    // =====================================================================

    private fun buildContentView() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(24, 16, 24, 8)
        }
        statusLine = TextView(this).apply { textSize = 13f }.also { root.addView(it) }

        startButton = Button(this).apply {
            setText(R.string.batch_start_fmt_none)
            isEnabled = false
            visibility = if (subjectId == null) View.GONE else View.VISIBLE
            setOnClickListener { startBatch() }
        }
        root.addView(startButton)

        list = ListView(this).also { root.addView(it, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        )) }
        setContentView(root)
    }

    // =====================================================================
    // Phase 1 — entitled subjects
    // =====================================================================

    private fun loadSubjects() {
        val app = application as CmsApplication
        val session = app.offlineExamSession()
        val client = app.offlineApiClient()
        statusLine?.text = getString(R.string.batch_loading_subjects)
        if (session == null || client == null || !app.networkOnline()) {
            statusLine?.text = getString(R.string.batch_needs_connection)
            return
        }
        onBackground {
            val loaded = runCatching { client.mySubjects(session) }.getOrNull()
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                if (loaded == null) {
                    statusLine?.text = getString(R.string.batch_subjects_failed)
                    return@runOnUiThread
                }
                if (loaded.isEmpty()) {
                    statusLine?.text = getString(R.string.batch_subjects_empty)
                    return@runOnUiThread
                }
                statusLine?.text = getString(R.string.batch_pick_subject)
                list?.adapter = SubjectsAdapter(loaded)
                list?.onItemClickListener = android.widget.AdapterView.OnItemClickListener { _, _, position, _ ->
                    val (id, name) = loaded.getOrNull(position) ?: return@OnItemClickListener
                    runCatching {
                        startActivity(intent(this@OfflineLibraryBatchActivity, id, name))
                    }
                }
            }
        }
    }

    // =====================================================================
    // Phase 2 — one subject's files + multi-select batch
    // =====================================================================

    private fun loadFiles() {
        val app = application as CmsApplication
        val session = app.offlineExamSession()
        val client = app.offlineApiClient()
        val subject = subjectId ?: return
        if (session == null || client == null || !app.networkOnline()) {
            statusLine?.text = getString(R.string.batch_needs_connection)
            return
        }
        statusLine?.text = getString(R.string.batch_loading_files)
        onBackground {
            val token = entitlementToken ?: runCatching { client.issueEntitlement(session) }.getOrNull()
                ?.also { entitlementToken = it }
            if (token == null) {
                runOnUiThread { statusLine?.text = getString(R.string.batch_needs_connection) }
                return@onBackground
            }
            val page = runCatching { client.librarySubjectFiles(session, token, subject, 1, PAGE_SIZE) }.getOrNull()
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                if (page == null) {
                    statusLine?.text = getString(R.string.batch_files_failed)
                    return@runOnUiThread
                }
                rows.clear()
                rows.addAll(page.rows)
                refreshStatuses()
                fileAdapter = BatchFileAdapter()
                list?.adapter = fileAdapter
                statusLine?.text = getString(
                    R.string.batch_files_loaded_fmt,
                    subjectName ?: "", rows.size, page.total
                )
            }
        }
    }

    /** One start tap: resolve types, skip saved/duplicate, ensureLocal per file. */
    private fun startBatch() {
        val service = mediaService() ?: return
        val selected = selectedIds.toList()
        if (selected.isEmpty()) return
        val app = application as CmsApplication
        val session = app.offlineExamSession()
        val client = app.offlineApiClient()
        if (session == null || client == null || !app.networkOnline()) {
            Toast.makeText(this, R.string.batch_needs_connection, Toast.LENGTH_LONG).show()
            return
        }
        startButton?.isEnabled = false
        statusLine?.text = getString(R.string.batch_resolving)
        onBackground {
            // The entitlement token may have expired while the screen sat open.
            val token = entitlementToken ?: runCatching { client.issueEntitlement(session) }.getOrNull()
                ?.also { entitlementToken = it }
            val resolved = selected.mapNotNull { id ->
                val row = rows.firstOrNull { it.id == id } ?: return@mapNotNull null
                val wireType = typeById[id] ?: run {
                    val detail = token?.let { runCatching { client.libraryFileDetail(session, it, id) }.getOrNull() }
                    val resolvedType = BatchDownloadTypes.resolve(detail, row)
                    typeById[id] = resolvedType
                    resolvedType
                }
                id to wireType
            }
            val statuses = selected.associateWith { service.cacheStatus(it.toString()) }
            val toStart = BatchDownloadOps.idsNeedingStart(statuses, selected)
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                val unsupported = resolved.count { it.second == null }
                if (unsupported > 0) {
                    Toast.makeText(this, getString(R.string.batch_unsupported_fmt, unsupported), Toast.LENGTH_LONG).show()
                }
                statusLine?.text = getString(R.string.batch_started_fmt, toStart.size)
            }
            toStart.forEach { id ->
                val wireType = resolved.firstOrNull { it.first == id }?.second ?: return@forEach
                // Per-file start; the service serializes on its own executor and
                // keeps each file's state independent — one failure never stops
                // the rest of the batch.
                service.ensureLocal(id.toString(), wireType, null)
            }
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                startButton?.isEnabled = true
                refreshStatuses()
            }
        }
    }

    /** Re-reads every listed file's status + refreshes the bar/rows (bus-driven). */
    private fun refreshStatuses() {
        val service = mediaService() ?: return
        rows.forEach { row ->
            statusById[row.id] = service.cacheStatus(row.id.toString())
        }
        fileAdapter?.notifyDataSetChanged()
        val counts = BatchDownloadOps.counts(
            selectedIds.associateWith { statusById[it] ?: CacheStatus.ABSENT }
        )
        startButton?.text = getString(R.string.batch_start_fmt, selectedIds.size, counts.inFlight)
        startButton?.isEnabled = selectedIds.isNotEmpty() && (application as CmsApplication).networkOnline()
    }

    /** The row's honest state label + actions per status. */
    private fun rowActions(id: UUID, wire: String?): List<Pair<String, (UUID) -> Unit>> {
        val service = mediaService() ?: return emptyList()
        val base = (statusById[id] ?: CacheStatus.ABSENT).substringBefore(':')
        return when (base) {
            CacheStatus.READY -> emptyList()
            CacheStatus.DOWNLOADING, CacheStatus.QUEUED -> listOf(
                getString(R.string.batch_cancel_one) to { canceled ->
                    service.cancelDownload(canceled.toString())
                    runOnUiThread { refreshStatuses() }
                }
            )
            else -> listOf(
                getString(R.string.batch_retry_one) to { retried -> retryOne(retried, wire) }
            )
        }
    }

    private fun retryOne(id: UUID, wire: String?) {
        val service = mediaService() ?: return
        if (wire == null) {
            Toast.makeText(this, R.string.batch_unsupported_one, Toast.LENGTH_SHORT).show()
            return
        }
        service.ensureLocal(id.toString(), wire, null)
        runOnUiThread { refreshStatuses() }
    }

    // =====================================================================
    // Adapters
    // =====================================================================

    private inner class SubjectsAdapter(private val subjects: List<Pair<UUID, String>>) : BaseAdapter() {
        override fun getCount(): Int = subjects.size
        override fun getItem(position: Int): Any? = subjects.getOrNull(position)
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView as? LinearLayout ?: LinearLayout(this@OfflineLibraryBatchActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(16, 20, 16, 20)
            }
            if (row.childCount == 0) row.addView(TextView(this@OfflineLibraryBatchActivity).apply { textSize = 16f })
            (row.getChildAt(0) as TextView).text = subjects.getOrNull(position)?.second.orEmpty()
            return row
        }
    }

    private inner class BatchFileAdapter : BaseAdapter() {
        override fun getCount(): Int = rows.size
        override fun getItem(position: Int): Any? = rows.getOrNull(position)
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView as? LinearLayout ?: LinearLayout(this@OfflineLibraryBatchActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(16, 16, 16, 16)
            }
            val entry = rows.getOrNull(position) ?: return row
            if (row.childCount == 0) {
                row.addView(LinearLayout(this@OfflineLibraryBatchActivity).apply { orientation = LinearLayout.HORIZONTAL }
                    .also { header ->
                        header.addView(CheckBox(this@OfflineLibraryBatchActivity).apply { tag = CHECK_TAG })
                        header.addView(TextView(this@OfflineLibraryBatchActivity).apply {
                            textSize = 15f; setSingleLine(true)
                        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                    })
                row.addView(TextView(this@OfflineLibraryBatchActivity).apply { textSize = 12f })
                row.addView(LinearLayout(this@OfflineLibraryBatchActivity).apply { orientation = LinearLayout.HORIZONTAL })
            }
            val header = row.getChildAt(0) as LinearLayout
            val checkbox = header.getChildAt(0) as CheckBox
            val titleView = header.getChildAt(1) as TextView
            val metaView = row.getChildAt(1) as TextView
            val actions = row.getChildAt(2) as LinearLayout

            val wire = typeById[entry.id]
            val base = (statusById[entry.id] ?: CacheStatus.ABSENT).substringBefore(':')
            titleView.text = entry.title.ifBlank { entry.id.toString() }
            metaView.text = buildString {
                append(entry.apiType)
                entry.bytes?.let { append(" — ${it / (1024 * 1024)} MB") }
                append(" — ")
                append(statusLabel(base, statusById[entry.id]))
            }

            checkbox.setOnCheckedChangeListener(null)
            checkbox.isChecked = entry.id in selectedIds
            checkbox.setOnCheckedChangeListener { _, checked ->
                if (checked) selectedIds.add(entry.id) else selectedIds.remove(entry.id)
                refreshStatuses()
            }

            actions.removeAllViews()
            rowActions(entry.id, wire).forEach { (label, action) ->
                actions.addView(Button(this@OfflineLibraryBatchActivity).apply {
                    text = label
                    minHeight = 48
                    setOnClickListener { action(entry.id) }
                })
            }
            return row
        }
    }

    private fun statusLabel(base: String, raw: String?): String = when (base) {
        CacheStatus.READY -> getString(R.string.batch_state_ready)
        CacheStatus.DOWNLOADING -> {
            val percent = raw?.substringAfter(':', missingDelimiterValue = "")?.takeIf(String::isNotEmpty)
            if (percent != null) getString(R.string.batch_state_downloading_fmt, percent) else getString(R.string.batch_state_downloading)
        }
        CacheStatus.QUEUED -> getString(R.string.batch_state_queued)
        CacheStatus.ABSENT -> getString(R.string.batch_state_absent)
        else -> getString(R.string.batch_state_failed)
    }

    companion object {
        private const val EXTRA_SUBJECT_ID = "com.cms.student.extra.BATCH_SUBJECT_ID"
        private const val EXTRA_SUBJECT_NAME = "com.cms.student.extra.BATCH_SUBJECT_NAME"
        private const val CHECK_TAG = "batch-check"
        private const val PAGE_SIZE = 100

        fun intent(context: Context, subjectId: UUID? = null, subjectName: String? = null): Intent =
            Intent(context, OfflineLibraryBatchActivity::class.java).apply {
                subjectId?.let { putExtra(EXTRA_SUBJECT_ID, it.toString()) }
                subjectName?.let { putExtra(EXTRA_SUBJECT_NAME, it) }
            }
    }
}
