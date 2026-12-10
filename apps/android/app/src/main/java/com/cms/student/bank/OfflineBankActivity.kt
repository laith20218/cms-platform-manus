package com.cms.student.bank

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.cms.student.AuthenticatedOfflineRuntime
import com.cms.student.CmsApplication
import com.cms.student.R
import com.cms.student.security.OfflineQuestion
import com.cms.student.security.OfflineSyncDisposition
import java.util.UUID

/**
 * Offline question-bank — the NATIVE browse experience over ONE saved,
 * verified question package (opened from the offline catalog's packages tab).
 *
 * What this screen is: a data-driven browse of the package's actual structure
 * — the years the questions carry (دورات السنوات), their classification tags
 * (التصنيفات), their types and difficulties, plus free-text search. Filter
 * chips are derived ONLY from the payload (see [OfflineBankFiltering]), so
 * the UI never promises a scope the package does not hold, and never exposes
 * a year/tag the student's entitlement did not ship.
 *
 * What it deliberately is NOT: it is not a download manager, not an exam
 * player, and not a WebView. Downloading stays with the offline panel /
 * subject page; the terminal exam flow («بدء الامتحان») stays with the
 * existing players — both remain reachable exactly as before.
 *
 * Honest states: loading, denied (rejected package / uncertain clock), empty
 * (no questions match the filter), and an explicit, honest sync bar — the
 * answers sync on demand through the coordinator's idempotent path, the
 * status line reports the real disposition, and only server-ACCEPTED answers
 * unlock explanations (in the question screen). A sync that outlives this
 * screen keeps running safely: its effects land in the encrypted store and
 * the bank state, and reopening reflects them — nothing is claimed before
 * the server confirms.
 *
 * Threading/lifecycle: all store/decrypt work runs through the shared
 * [OfflineBankRepository] (single background executor); every callback
 * checks [isDestroyed]/[isFinishing] before touching views. FLAG_SECURE like
 * every other protected-content screen.
 */
class OfflineBankActivity : AppCompatActivity() {

    private lateinit var repository: OfflineBankRepository
    private lateinit var packageId: UUID
    private lateinit var subjectId: UUID
    private var runtime: AuthenticatedOfflineRuntime? = null

    private var questions: List<OfflineQuestion> = emptyList()
    private var filtered: List<OfflineQuestion> = emptyList()
    private val pendingQuestionIds = mutableSetOf<UUID>()
    private val acceptedQuestionIds = mutableSetOf<UUID>()
    private val favoriteQuestionIds = mutableSetOf<UUID>()
    private val favoritePendingIds = mutableSetOf<UUID>()

    private var filter = OfflineBankFiltering.Filter()

    // Views
    private lateinit var statusLine: TextView
    private lateinit var syncButton: Button
    private lateinit var list: ListView
    private lateinit var emptyLabel: TextView
    private lateinit var filtersRow: LinearLayout
    private var searchInput: EditText? = null
    private val chipGroups = mutableListOf<ChipGroup>()
    private var adapter: QuestionListAdapter? = null

    /** One chip row's bookkeeping: labels, buttons, the current selection (null = «الكل»). */
    private inner class ChipGroup(
        val labels: List<String>,
        val buttons: List<TextView>,
        val onSelected: (String?) -> Unit
    ) {
        /** null = the «الكل» chip (no filter on this dimension). */
        var selected: String? = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        packageId = intent.getStringExtra(EXTRA_PACKAGE_ID)?.let(UUID::fromString) ?: run { finish(); return }
        subjectId = intent.getStringExtra(EXTRA_SUBJECT_ID)?.let(UUID::fromString) ?: run { finish(); return }
        repository = (application as CmsApplication).bankRepository()
        runtime = (application as CmsApplication).authenticatedOfflineRuntime()

        buildContentView()
        if (runtime == null) {
            renderDenied(getString(R.string.offline_exam_session_unavailable))
        } else {
            statusLine.text = getString(R.string.offline_exam_verifying)
            loadQuestions()
        }
    }

    // =====================================================================
    // Programmatic UI (the app's convention — no XML, Arabic-first labels)
    // =====================================================================

    private fun buildContentView() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }

        // The header (title / status / sync / search / filters) rides the
        // ListView as its HEADER view so the filters scroll WITH the list
        // (never a nested ScrollView+ListView).
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 20, 24, 8)
        }
        header.addView(TextView(this).apply {
            setText(R.string.bank_title)
            textSize = 20f
            setPadding(0, 0, 0, 6)
        })
        statusLine = TextView(this).apply {
            textSize = 13f
            setPadding(0, 0, 0, 10)
        }
        header.addView(statusLine)

        syncButton = Button(this).apply {
            setText(R.string.bank_sync_answers)
            isEnabled = false
            setOnClickListener { syncAnswers() }
        }
        header.addView(syncButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        // Offline practice (contentVersion 3): the interactive practice player
        // over the package's questions — visible only for practice packages.
        practicePracticeButton = Button(this).apply {
            setText(R.string.practice_start_button)
            visibility = View.GONE
        }
        header.addView(practicePracticeButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        practiceLegacyNotice = TextView(this).apply {
            text = getString(R.string.practice_legacy_package_notice)
            textSize = 12f
            visibility = View.GONE
            setPadding(0, 6, 0, 6)
        }
        header.addView(practiceLegacyNotice)

        searchInput = EditText(this).apply {
            hint = getString(R.string.bank_search_hint)
            setSingleLine(true)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    filter = filter.copy(search = s?.toString())
                    applyFilter()
                }
            })
        }
        header.addView(searchInput, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        filtersRow = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        header.addView(filtersRow)

        emptyLabel = TextView(this).apply {
            setText(R.string.bank_empty_filter)
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(16, 32, 16, 32)
            visibility = View.GONE
        }
        header.addView(emptyLabel)

        list = ListView(this)
        list.addHeaderView(header, null, false)
        adapter = QuestionListAdapter()
        list.adapter = adapter
        list.setOnItemClickListener { _, _, position, _ ->
            // The header view occupies position 0 — offset by list.headerViewsCount.
            val questionPosition = position - list.headerViewsCount
            filtered.getOrNull(questionPosition)?.let { question ->
                runCatching {
                    startActivity(OfflineQuestionReviewActivity.intent(this, packageId, subjectId, question.id))
                }
            }
        }
        root.addView(list, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        setContentView(root)
    }

    /** Rebuilds the filter rows from the CURRENT questions' facets (payload-driven only). */
    private fun rebuildFilters() {
        filtersRow.removeAllViews()
        chipGroups.clear()
        val facets = OfflineBankFiltering.facetsOf(questions)

        // Years (دورات السنوات) — chips: «الكل» + one per year the package carries.
        if (facets.years.isNotEmpty()) {
            filtersRow.addView(filterLabel(getString(R.string.bank_filter_years)))
            addChipRow(facets.years.map(Int::toString)) { selected ->
                filter = filter.copy(year = selected?.toIntOrNull())
                applyFilter()
            }
        }
        // Question types — chips.
        if (facets.types.size > 1) {
            filtersRow.addView(filterLabel(getString(R.string.bank_filter_types)))
            val labels = facets.types.map { OfflineBankFiltering.typeLabel(it) }
            addChipRow(labels) { selected ->
                filter = filter.copy(type = facets.types.firstOrNull { OfflineBankFiltering.typeLabel(it) == selected })
                applyFilter()
            }
        }
        // Difficulties — chips.
        if (facets.difficulties.size > 1) {
            filtersRow.addView(filterLabel(getString(R.string.bank_filter_difficulty)))
            val labels = facets.difficulties.map { OfflineBankFiltering.difficultyLabel(it) }
            addChipRow(labels) { selected ->
                filter = filter.copy(difficulty = facets.difficulties.firstOrNull { OfflineBankFiltering.difficultyLabel(it) == selected })
                applyFilter()
            }
        }
        // Classification tags (التصنيفات) — a dropdown (the tag list can be long).
        if (facets.tags.isNotEmpty()) {
            filtersRow.addView(filterLabel(getString(R.string.bank_filter_tags)))
            val allLabel = getString(R.string.bank_filter_all_tags)
            val options = listOf(allLabel) + facets.tags
            val spinner = Spinner(this).apply {
                adapter = ArrayAdapter(this@OfflineBankActivity, android.R.layout.simple_spinner_item, options)
                    .also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
                onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                        val selected = options.getOrNull(position)
                        filter = filter.copy(tag = selected?.takeIf { it != allLabel })
                        applyFilter()
                    }

                    override fun onNothingSelected(parent: AdapterView<*>?) = Unit
                }
            }
            filtersRow.addView(spinner, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
    }

    private fun filterLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 12f
        setPadding(0, 14, 0, 2)
    }

    /** A horizontally scrollable chip row; the FIRST chip is «الكل» (null selection). */
    private fun addChipRow(values: List<String>, onSelected: (String?) -> Unit) {
        val allLabel = getString(R.string.bank_filter_all)
        val labels = listOf(allLabel) + values
        val buttons = labels.map { label ->
            TextView(this).apply {
                text = label
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(22, 14, 22, 14)
                minHeight = 48
            }
        }
        val group = ChipGroup(labels, buttons) { selected -> onSelected(selected) }
        chipGroups.add(group)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.forEachIndexed { index, button ->
            val params = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
            params.marginEnd = 10
            button.setOnClickListener {
                group.selected = if (index == 0) null else labels[index]
                group.onSelected(group.selected)
                refreshChipStates()
            }
            row.addView(button, params)
        }
        val scroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(row)
        }
        filtersRow.addView(scroll)
        refreshChipStates()
    }

    private fun refreshChipStates() {
        chipGroups.forEach { group ->
            group.buttons.forEachIndexed { index, button ->
                val selected = if (index == 0) group.selected == null else group.selected == group.labels[index]
                if (selected) {
                    button.setTextColor(android.graphics.Color.parseColor("#006B5E"))
                    button.paint.isFakeBoldText = true
                    button.setBackgroundColor(android.graphics.Color.parseColor("#14006B5E"))
                } else {
                    button.setTextColor(android.graphics.Color.parseColor("#666666"))
                    button.paint.isFakeBoldText = false
                    button.background = null
                }
            }
        }
    }

    // =====================================================================
    // Loading + state composition
    // =====================================================================

    private fun loadQuestions() {
        val activeRuntime = runtime ?: return
        repository.openQuestions(activeRuntime, packageId, subjectId) { loaded ->
            if (isDestroyed || isFinishing) return@openQuestions
            if (loaded.isNullOrEmpty()) {
                renderDenied(
                    if ((application as CmsApplication).trustedNow() == null) {
                        getString(R.string.offline_exam_denied_clock)
                    } else {
                        getString(R.string.offline_exam_rejected)
                    }
                )
                return@openQuestions
            }
            questions = loaded
            practicePackage = loaded.any { it.answerKey?.hasPayload() == true }
            rebuildFilters()
            renderPracticeEntry()
            loadDerivedState()
        }
    }

    /**
     * contentVersion 3 practice packages carry the offline answer key — the
     * bank offers the interactive PRACTICE player (immediate feedback, retry,
     * practice-history sync). A v2 exam package (no keys) shows the honest
     * legacy notice instead: the offline-exam flow is retired, and the
     * student's unsynced answers still sync through the LEGACY path.
     */
    private var practicePackage: Boolean = false

    private fun renderPracticeEntry() {
        if (practicePracticeButton == null) return
        if (practicePackage) {
            practicePracticeButton?.visibility = View.VISIBLE
            practiceLegacyNotice?.visibility = View.GONE
            practicePracticeButton?.setOnClickListener {
                runCatching { startActivity(OfflinePracticePlayerActivity.intent(this, packageId, subjectId)) }
            }
        } else {
            practicePracticeButton?.visibility = View.GONE
            practiceLegacyNotice?.visibility = View.VISIBLE
        }
    }

    private var practicePracticeButton: Button? = null
    private var practiceLegacyNotice: TextView? = null

    /** Pending drafts + accepted acks + favorites — the honest row state. */
    private fun loadDerivedState() {
        val activeRuntime = runtime ?: return
        val studentId = activeRuntime.studentId()
        repository.pendingAnswers(activeRuntime, packageId) { pending ->
            if (isDestroyed || isFinishing) return@pendingAnswers
            pendingQuestionIds.clear()
            pendingQuestionIds.addAll(pending.map { it.questionId })
            acceptedQuestionIds.clear()
            acceptedQuestionIds.addAll(repository.acceptedQuestionIds(studentId, packageId))
            favoriteQuestionIds.clear()
            favoritePendingIds.clear()
            val (favorites, pendingOps) = repository.favoriteSnapshot(studentId)
            favoriteQuestionIds.addAll(favorites)
            favoritePendingIds.addAll(pendingOps)
            updateSyncBar()
            applyFilter()
        }
    }

    // =====================================================================
    // Sync + status (honest dispositions; nothing claimed before confirmation)
    // =====================================================================

    private fun syncAnswers() {
        val activeRuntime = runtime ?: return
        // contentVersion 3 — practice packages sync through the PRACTICE
        // endpoint (practice-history records ONLY); v2 exam packages keep the
        // legacy path for their pending answers.
        if (practicePackage) {
            syncButton.isEnabled = false
            statusLine.text = getString(R.string.practice_syncing)
            (application as CmsApplication).practiceRepository()
                .syncPractice(activeRuntime, packageId) { result ->
                    if (isDestroyed || isFinishing) return@syncPractice
                    syncButton.isEnabled = true
                    statusLine.text = when {
                        result == null -> getString(R.string.practice_sync_nothing_pending)
                        result.rejected > 0 -> getString(R.string.practice_sync_rejected_fmt, result.accepted, result.rejected)
                        else -> getString(R.string.practice_sync_accepted_fmt, result.accepted)
                    }
                    loadDerivedState()
                }
            return
        }
        syncButton.isEnabled = false
        statusLine.text = getString(R.string.offline_exam_sync_checking)
        repository.syncPackage(activeRuntime, packageId) { result ->
            if (isDestroyed || isFinishing) return@syncPackage
            statusLine.text = when (result.disposition) {
                OfflineSyncDisposition.SYNCED -> getString(R.string.offline_exam_synced)
                OfflineSyncDisposition.NO_PENDING_ANSWERS -> getString(R.string.offline_exam_no_pending)
                OfflineSyncDisposition.AUTH_REJECTED -> getString(R.string.offline_exam_auth_rejected)
                OfflineSyncDisposition.FORBIDDEN -> getString(R.string.offline_exam_forbidden)
                OfflineSyncDisposition.CONFLICT -> getString(R.string.offline_exam_conflict)
                OfflineSyncDisposition.RATE_LIMITED -> getString(R.string.offline_exam_rate_limited)
                OfflineSyncDisposition.NETWORK_FAILURE -> getString(R.string.offline_exam_network_failure)
                OfflineSyncDisposition.RETRYABLE_FAILURE -> getString(R.string.offline_exam_retryable)
            }
            loadDerivedState()
        }
    }

    private fun updateSyncBar() {
        val pending = pendingQuestionIds.size
        syncButton.text = getString(R.string.bank_sync_with_count_fmt, pending)
        syncButton.isEnabled = pending > 0 && runtime != null
    }

    // =====================================================================
    // Rendering
    // =====================================================================

    private fun applyFilter() {
        filtered = OfflineBankFiltering.apply(questions, filter)
        adapter?.notifyDataSetChanged()
        emptyLabel.visibility = if (filtered.isEmpty() && questions.isNotEmpty()) View.VISIBLE else View.GONE
        updateSyncBar()
    }

    private fun renderDenied(message: String) {
        syncButton.visibility = View.GONE
        searchInput?.visibility = View.GONE
        statusLine.text = message
    }

    /** Rows: index + two-line text preview + badges + honest state line. */
    private inner class QuestionListAdapter : BaseAdapter() {

        override fun getCount(): Int = filtered.size
        override fun getItem(position: Int): Any? = filtered.getOrNull(position)
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView as? LinearLayout ?: LinearLayout(this@OfflineBankActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(28, 16, 28, 16)
            }
            val question = filtered.getOrNull(position) ?: return row
            if (row.childCount == 0) {
                row.addView(TextView(this@OfflineBankActivity).apply { textSize = 16f })
                row.addView(TextView(this@OfflineBankActivity).apply { textSize = 13f })
                row.addView(TextView(this@OfflineBankActivity).apply { textSize = 12f })
            }
            val titleView = row.getChildAt(0) as TextView
            val badgesView = row.getChildAt(1) as TextView
            val stateView = row.getChildAt(2) as TextView

            titleView.text = "${position + 1}. ${question.text}"
            val badges = mutableListOf<String>()
            question.year?.let { badges.add(getString(R.string.bank_year_fmt, it)) }
            badges.add(OfflineBankFiltering.typeLabel(question.type))
            badges.add(OfflineBankFiltering.difficultyLabel(question.difficulty))
            badgesView.text = badges.joinToString(" · ")

            val states = mutableListOf<String>()
            when {
                question.id in acceptedQuestionIds -> states.add(getString(R.string.bank_state_accepted))
                question.id in pendingQuestionIds -> states.add(getString(R.string.bank_state_pending_sync))
            }
            if (question.id in favoriteQuestionIds) {
                states.add(
                    if (question.id in favoritePendingIds) getString(R.string.bank_state_favorite_local)
                    else getString(R.string.bank_state_favorite_synced)
                )
            }
            stateView.text = states.joinToString(" · ")
            return row
        }
    }

    companion object {
        private const val EXTRA_PACKAGE_ID = "com.cms.student.extra.BANK_PACKAGE_ID"
        private const val EXTRA_SUBJECT_ID = "com.cms.student.extra.BANK_SUBJECT_ID"

        fun intent(context: Context, packageId: UUID, subjectId: UUID): Intent =
            Intent(context, OfflineBankActivity::class.java)
                .putExtra(EXTRA_PACKAGE_ID, packageId.toString())
                .putExtra(EXTRA_SUBJECT_ID, subjectId.toString())
    }
}
