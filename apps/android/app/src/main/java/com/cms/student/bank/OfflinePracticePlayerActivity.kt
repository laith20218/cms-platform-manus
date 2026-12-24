package com.cms.student.bank

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.cms.student.AuthenticatedOfflineRuntime
import com.cms.student.CmsApplication
import com.cms.student.R
import com.cms.student.bridge.OrderingArrangement
import com.cms.student.security.OfflineAnswerPair
import com.cms.student.security.OfflineQuestion
import com.cms.student.security.OfflineQuestionTypes
import com.cms.student.security.OfflineQuestionImage
import java.time.Instant
import java.util.UUID
import android.graphics.BitmapFactory
import android.util.Base64

/**
 * The offline PRACTICE player (Owner decision 2026-12 — offline question-bank
 * learning): the full per-question practice experience over a saved,
 * verified contentVersion-3 PRACTICE package, with IMMEDIATE offline
 * correctness feedback:
 *
 *  - every question type the online bank supports (single choice, set choice
 *    incl. Clinical/ImageBased/Interactive, Ordering arrangement, Matching
 *    board, essay draft) renders with the same input affordances;
 *  - «تأكيد الإجابة» grades LOCALLY against the package's answer key
 *    ([OfflinePracticeGrading] — the server re-grades at sync), shows
 *    correct/incorrect immediately, and discloses the explanation;
 *  - «إعادة المحاولة» starts a NEW attempt of the same question (the online
 *    change-answer semantics — the previous attempt stays in the encrypted
 *    store and rides the practice sync);
 *  - the practice history sync ([syncPractice]) posts the package's pending
 *    answers into PRACTICE history ONLY (never an official exam record);
 *  - every state is honest: loading/denied/empty, unsupported questions
 *    (missing answer key) are marked and disclosed — never a guessed grade.
 *
 * Threading: store/decrypt work runs through the shared repository executor;
 * callbacks check isDestroyed before touching views. FLAG_SECURE like every
 * other protected-content screen.
 */
class OfflinePracticePlayerActivity : AppCompatActivity() {

    private lateinit var repository: OfflinePracticeRepository
    private lateinit var packageId: UUID
    private lateinit var subjectId: UUID
    private var runtime: AuthenticatedOfflineRuntime? = null

    private var questions: List<OfflineQuestion> = emptyList()
    private var questionIndex: Int = 0
    private var answeredCount: Int = 0

    // The current question's draft + verdict state
    private var selectedOptionId: UUID? = null
    private val selectedOptionIds = mutableSetOf<UUID>()
    private val matchingSelection = mutableMapOf<UUID, UUID?>()
    private var orderingArrangement: List<UUID> = emptyList()
    private var essayDraft: String? = null
    private var lastVerdict: OfflinePracticeGrading.Verdict? = null
    private var questionStartedAt: Instant = Instant.now()

    private lateinit var content: LinearLayout
    private lateinit var progressLine: TextView
    private lateinit var answerSaveStatusLine: TextView
    private lateinit var retrySaveButton: Button
    private lateinit var syncButton: Button
    private lateinit var syncStatusLine: TextView
    private var pendingSyncCount: Int = 0
    private val persistedQuestionIds = linkedSetOf<UUID>()
    private var pendingCapture: Pair<OfflineQuestion, OfflinePracticeAttempt>? = null
    private var captureInFlight: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        packageId = intent.getStringExtra(EXTRA_PACKAGE_ID)?.let(UUID::fromString) ?: run { finish(); return }
        subjectId = intent.getStringExtra(EXTRA_SUBJECT_ID)?.let(UUID::fromString) ?: run { finish(); return }
        repository = (application as CmsApplication).practiceRepository()
        runtime = (application as CmsApplication).authenticatedOfflineRuntime()

        buildContentView()
        if (runtime == null) {
            renderDenied(getString(R.string.offline_exam_session_unavailable))
        } else {
            progressLine.text = getString(R.string.offline_exam_verifying)
            loadQuestions()
        }
    }

    // =====================================================================
    // Programmatic UI (the app's convention — no XML, Arabic-first, RTL)
    // =====================================================================

    private fun buildContentView() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        progressLine = TextView(this).apply { textSize = 13f; setPadding(24, 16, 24, 4) }
        root.addView(progressLine)

        answerSaveStatusLine = TextView(this).apply {
            textSize = 12f
            visibility = View.GONE
            setPadding(24, 4, 24, 4)
        }
        root.addView(answerSaveStatusLine)
        retrySaveButton = Button(this).apply {
            setText(R.string.practice_retry_save)
            visibility = View.GONE
            setOnClickListener { retryPendingCapture() }
        }
        root.addView(retrySaveButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        syncButton = Button(this).apply {
            setText(R.string.bank_sync_answers)
            setOnClickListener { syncPractice() }
        }
        root.addView(syncButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        syncStatusLine = TextView(this).apply { textSize = 12f; setPadding(24, 4, 24, 8) }
        root.addView(syncStatusLine)

        val scroll = ScrollView(this)
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 8, 24, 32)
        }
        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        setContentView(root)
    }

    private fun loadQuestions() {
        val activeRuntime = runtime ?: return
        repository.openQuestions(activeRuntime, packageId, subjectId) { loaded ->
            if (isDestroyed || isFinishing) return@openQuestions
            if (loaded == null) {
                renderDenied(getString(R.string.offline_exam_session_unavailable))
                return@openQuestions
            }
            questions = loaded.filter { it.answerKey != null || true } // practice packages carry keys; unsupported questions are disclosed per-card
            if (questions.isEmpty()) {
                renderDenied(getString(R.string.bank_empty_filter))
                return@openQuestions
            }
            repository.pendingAnswers(activeRuntime, packageId) { pending ->
                if (isDestroyed || isFinishing) return@pendingAnswers
                persistedQuestionIds.clear()
                persistedQuestionIds.addAll(pending.map { it.questionId })
                answeredCount = persistedQuestionIds.size
                pendingSyncCount = pending.size
                refreshProgress()
                renderQuestion()
            }
        }
    }

    private fun renderDenied(message: String) {
        content.removeAllViews()
        content.addView(TextView(this).apply {
            text = message
            gravity = Gravity.CENTER
            textSize = 15f
            setPadding(16, 48, 16, 16)
        })
    }

    private fun refreshProgress() {
        progressLine.text = getString(R.string.practice_progress_fmt, answeredCount, questions.size)
    }

    // =====================================================================
    // One question at a time — render, confirm, retry, navigate
    // =====================================================================

    private fun renderQuestion(preserveDraft: Boolean = false) {
        val current = questions.getOrNull(questionIndex) ?: return
        content.removeAllViews()
        if (!preserveDraft) {
            questionStartedAt = Instant.now()
            lastVerdict = null
            resetDraft()
        }

        content.addView(TextView(this).apply {
            text = getString(R.string.offline_exam_progress_fmt, questionIndex + 1, questions.size)
            textSize = 14f
            setPadding(0, 4, 0, 8)
        })
        content.addView(TextView(this).apply {
            text = current.text
            textSize = 18f
            setPadding(0, 8, 0, 12)
        })
        renderQuestionImages(current)

        when (current.type) {
            OfflineQuestionTypes.ORDERING -> renderOrdering(current)
            OfflineQuestionTypes.MULTIPLE_SELECT,
            OfflineQuestionTypes.CLINICAL,
            OfflineQuestionTypes.IMAGE_BASED,
            OfflineQuestionTypes.INTERACTIVE -> renderCheckboxes(current)
            OfflineQuestionTypes.ESSAY -> renderEssay(current)
            OfflineQuestionTypes.MATCHING -> renderMatching(current)
            else -> renderRadio(current)
        }

        renderActions(current)
    }

    private fun resetDraft() {
        selectedOptionId = null
        selectedOptionIds.clear()
        matchingSelection.clear()
        orderingArrangement = emptyList()
        essayDraft = null
    }

    private fun renderQuestionImages(current: OfflineQuestion) {
        current.images.orEmpty().sortedBy { it.sortOrder }.forEach { image ->
            when (val bitmap = decodeInlineImage(image.imageUrl)) {
                null -> content.addView(TextView(this).apply {
                    text = getString(R.string.offline_exam_image_unavailable)
                    textSize = 12f
                })
                else -> content.addView(ImageView(this).apply {
                    setImageBitmap(bitmap)
                    image.altText?.let { contentDescription = it }
                    adjustViewBounds = true
                    setPadding(0, 8, 0, 8)
                })
            }
        }
        if (current.omittedImageCount > 0) {
            content.addView(TextView(this).apply {
                text = getString(R.string.offline_exam_omitted_images_fmt, current.omittedImageCount)
                textSize = 12f
            })
        }
    }

    private fun renderRadio(current: OfflineQuestion) {
        val group = android.widget.RadioGroup(this).apply { orientation = android.widget.RadioGroup.VERTICAL }
        current.options.forEach { option ->
            group.addView(android.widget.RadioButton(this).apply {
                id = option.id.hashCode()
                text = "${option.letter}. ${option.text}"
                setOnClickListener { selectedOptionId = option.id }
            })
        }
        content.addView(group)
    }

    private fun renderCheckboxes(current: OfflineQuestion) {
        current.options.forEach { option ->
            content.addView(CheckBox(this).apply {
                id = option.id.hashCode()
                text = "${option.letter}. ${option.text}"
                setOnCheckedChangeListener { _, checked ->
                    if (checked) selectedOptionIds.add(option.id) else selectedOptionIds.remove(option.id)
                }
            })
        }
    }

    private fun renderOrdering(current: OfflineQuestion) {
        val optionIds = current.options.map { it.id }
        if (optionIds.isEmpty()) return
        if (orderingArrangement.size != optionIds.size || orderingArrangement.toSet() != optionIds.toSet()) {
            orderingArrangement = OrderingArrangement.initialDisplayOrder(current.id, optionIds)
        }
        val optionsById = current.options.associateBy { it.id }
        orderingArrangement.forEachIndexed { index, optionId ->
            val option = optionsById[optionId] ?: return@forEachIndexed
            content.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(TextView(this@OfflinePracticePlayerActivity).apply {
                    text = getString(R.string.offline_exam_ordering_slot_fmt, index + 1, option.letter, option.text)
                    setPadding(0, 8, 8, 8)
                })
                addView(Button(this@OfflinePracticePlayerActivity).apply {
                    setText(R.string.offline_exam_ordering_move_up)
                    isEnabled = index > 0
                    setOnClickListener { moveOrdering(index, -1) }
                })
                addView(Button(this@OfflinePracticePlayerActivity).apply {
                    setText(R.string.offline_exam_ordering_move_down)
                    isEnabled = index < orderingArrangement.lastIndex
                    setOnClickListener { moveOrdering(index, +1) }
                })
            })
        }
    }

    private fun moveOrdering(position: Int, delta: Int) {
        orderingArrangement = OrderingArrangement.moveOption(orderingArrangement, position, delta)
        renderQuestion(preserveDraft = true)
    }

    private fun renderMatching(current: OfflineQuestion) {
        val matching = current.matching ?: return
        val targets = matching.targets.orEmpty().sortedBy { it.sortOrder }
        val targetTexts = targets.map { it.text ?: "" }
        matching.prompts.orEmpty().sortedBy { it.sortOrder }.forEach { prompt ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            row.addView(TextView(this).apply { text = prompt.text ?: "" })
            val spinner = Spinner(this).apply {
                adapter = ArrayAdapter(this@OfflinePracticePlayerActivity, android.R.layout.simple_spinner_item,
                    listOf(getString(R.string.offline_exam_matching_choose)) + targetTexts)
                    .also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
                onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                        matchingSelection[prompt.id] = targets.getOrNull(position - 1)?.id
                    }

                    override fun onNothingSelected(parent: AdapterView<*>?) {
                        matchingSelection[prompt.id] = null
                    }
                }
            }
            row.addView(spinner)
            content.addView(row)
        }
    }

    private var essayInput: EditText? = null

    private fun renderEssay(current: OfflineQuestion) {
        essayInput = EditText(this).apply {
            hint = getString(R.string.offline_exam_essay_hint)
            minLines = 4
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setText(essayDraft.orEmpty())
        }
        content.addView(essayInput)
    }

    /** The confirm/feedback/retry/navigation action block — the practice core. */
    private fun renderActions(current: OfflineQuestion) {
        val keyPresent = current.answerKey?.hasPayload() == true

        content.addView(Button(this).apply {
            setText(R.string.practice_confirm_answer)
            isEnabled = keyPresent || current.type == OfflineQuestionTypes.ESSAY
            setOnClickListener { confirmAnswer(current) }
        })

        if (!keyPresent && current.type != OfflineQuestionTypes.ESSAY) {
            content.addView(TextView(this).apply {
                text = getString(R.string.practice_unsupported_question)
                textSize = 12f
                setPadding(0, 6, 0, 6)
            })
        }

        // Navigation: previous / next — revisiting questions is always possible.
        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 12, 0, 0)
        }
        nav.addView(Button(this).apply {
            setText(R.string.practice_previous_question)
            isEnabled = questionIndex > 0
            setOnClickListener { questionIndex--; renderQuestion() }
        })
        nav.addView(Button(this).apply {
            setText(R.string.practice_next_question)
            isEnabled = questionIndex < questions.lastIndex
            setOnClickListener { questionIndex++; renderQuestion() }
        })
        content.addView(nav)
    }

    /** Confirm → immediate local verdict + explanation disclosure (the owner's core requirement). */
    private fun confirmAnswer(current: OfflineQuestion) {
        if (captureInFlight || pendingCapture != null) {
            answerSaveStatusLine.visibility = View.VISIBLE
            answerSaveStatusLine.setText(R.string.practice_answer_save_failed)
            return
        }
        val attempt = buildAttempt(current) ?: run {
            syncStatusLine.text = getString(R.string.practice_answer_incomplete)
            return
        }
        val verdict = OfflinePracticeGrading.grade(current, attempt)
        lastVerdict = verdict

        // Grading is immediate and local; progress only changes after the
        // encrypted-store callback confirms a successful write.
        pendingCapture = current to attempt
        answerSaveStatusLine.visibility = View.VISIBLE
        answerSaveStatusLine.setText(R.string.practice_answer_saving)
        retrySaveButton.visibility = View.GONE
        persistPendingCapture()

        content.addView(TextView(this).apply {
            text = when (verdict) {
                is OfflinePracticeGrading.Verdict.Graded -> if (verdict.isCorrect)
                    getString(R.string.practice_correct) else getString(R.string.practice_incorrect)
                is OfflinePracticeGrading.Verdict.Essay -> getString(R.string.practice_essay_recorded)
                is OfflinePracticeGrading.Verdict.Unsupported -> getString(R.string.practice_unsupported_question)
            }
            textSize = 16f
            setPadding(0, 16, 0, 6)
            when (verdict) {
                is OfflinePracticeGrading.Verdict.Graded -> setTextColor(
                    if (verdict.isCorrect) 0xFF2E7D32.toInt() else 0xFFC62828.toInt()
                )
                else -> setTextColor(0xFF546E7A.toInt())
            }
        })

        if (verdict is OfflinePracticeGrading.Verdict.Essay) {
            OfflinePracticeGrading.essayModelAnswerOf(current)?.let { modelAnswer ->
                content.addView(TextView(this).apply {
                    text = getString(R.string.practice_essay_model_answer_fmt, modelAnswer)
                    textSize = 14f
                    setPadding(0, 4, 0, 6)
                })
            }
        }

        OfflinePracticeGrading.explanationOf(current)?.let { explanation ->
            content.addView(TextView(this).apply {
                text = getString(R.string.practice_explanation_fmt, explanation)
                textSize = 14f
                setPadding(0, 4, 0, 6)
            })
        }
        current.reference?.takeIf { it.isNotBlank() }?.let { reference ->
            content.addView(TextView(this).apply {
                text = getString(R.string.practice_reference_fmt, reference)
                textSize = 13f
                setPadding(0, 2, 0, 6)
            })
        }

        // Retry = a NEW attempt of the same question (online change-answer parity).
        content.addView(Button(this).apply {
            setText(R.string.practice_retry_question)
            setOnClickListener {
                questionStartedAt = Instant.now()
                resetDraft()
                renderQuestion()
            }
        })

    }

    private fun buildAttempt(current: OfflineQuestion): OfflinePracticeAttempt? {
        val duration = durationSeconds()
        return when (current.type) {
            OfflineQuestionTypes.ORDERING -> OfflinePracticeAttempt(
                questionId = current.id,
                orderedOptionIds = orderingArrangement.takeIf { it.size == current.options.size },
                durationSeconds = duration
            )
            OfflineQuestionTypes.MULTIPLE_SELECT,
            OfflineQuestionTypes.CLINICAL,
            OfflineQuestionTypes.IMAGE_BASED,
            OfflineQuestionTypes.INTERACTIVE -> OfflinePracticeAttempt(
                questionId = current.id,
                selectedOptionIds = selectedOptionIds.toList().takeIf { it.isNotEmpty() },
                durationSeconds = duration
            )
            OfflineQuestionTypes.ESSAY -> OfflinePracticeAttempt(
                questionId = current.id,
                essayText = essayInput?.text?.toString()?.takeIf { it.isNotBlank() },
                durationSeconds = duration
            )
            OfflineQuestionTypes.MATCHING -> {
                val pairs = matchingSelection.entries
                    .filter { it.value != null }
                    .map { OfflineAnswerPair(it.key, it.value!!) }
                OfflinePracticeAttempt(
                    questionId = current.id,
                    matchingPairs = pairs.takeIf { it.isNotEmpty() },
                    durationSeconds = duration
                )
            }
            else -> OfflinePracticeAttempt(
                questionId = current.id,
                singleOptionId = selectedOptionId,
                durationSeconds = duration
            )
        }
    }

    private fun durationSeconds(): Int =
        java.time.Duration.between(questionStartedAt, Instant.now()).seconds.coerceIn(1, 86_400).toInt()

    private fun retryPendingCapture() {
        if (captureInFlight || pendingCapture == null) return
        answerSaveStatusLine.visibility = View.VISIBLE
        answerSaveStatusLine.setText(R.string.practice_answer_saving)
        retrySaveButton.isEnabled = false
        retrySaveButton.visibility = View.GONE
        persistPendingCapture()
    }

    private fun persistPendingCapture() {
        val (current, attempt) = pendingCapture ?: return
        val activeRuntime = runtime ?: run {
            answerSaveStatusLine.setText(R.string.practice_answer_save_failed)
            retrySaveButton.visibility = View.VISIBLE
            retrySaveButton.isEnabled = true
            return
        }
        captureInFlight = true
        repository.captureAttempt(
            activeRuntime, packageId, current.id, attempt, attempt.durationSeconds
        ) { ok ->
            captureInFlight = false
            if (isDestroyed || isFinishing) return@captureAttempt
            retrySaveButton.isEnabled = true
            if (ok) {
                pendingCapture = null
                retrySaveButton.visibility = View.GONE
                answerSaveStatusLine.setText(R.string.practice_answer_saved)
                persistedQuestionIds.add(current.id)
                answeredCount = persistedQuestionIds.size.coerceAtMost(questions.size)
                pendingSyncCount++
                refreshProgress()
            } else {
                answerSaveStatusLine.setText(R.string.practice_answer_save_failed)
                retrySaveButton.visibility = View.VISIBLE
            }
        }
    }

    private fun syncPractice() {
        val activeRuntime = runtime ?: return
        syncButton.isEnabled = false
        syncStatusLine.text = getString(R.string.practice_syncing)
        repository.syncPractice(activeRuntime, packageId) { result ->
            if (isDestroyed || isFinishing) return@syncPractice
            syncButton.isEnabled = true
            syncStatusLine.text = when {
                result == null -> getString(R.string.practice_sync_nothing_pending)
                result.rejected > 0 -> getString(R.string.practice_sync_rejected_fmt, result.accepted, result.rejected)
                else -> getString(R.string.practice_sync_accepted_fmt, result.accepted)
            }
            if (result != null && result.accepted > 0) {
                repository.pendingAnswers(activeRuntime, packageId) { pending ->
                    if (isDestroyed || isFinishing) return@pendingAnswers
                    pendingSyncCount = pending.size
                }
            }
        }
    }

    private fun decodeInlineImage(imageUrl: String?): android.graphics.Bitmap? {
        if (imageUrl == null || !imageUrl.startsWith("data:")) return null
        return runCatching {
            val comma = imageUrl.indexOf(',')
            val meta = imageUrl.substring(0, comma)
            val base64 = imageUrl.substring(comma + 1)
            val flags = if (meta.contains("base64", ignoreCase = true)) Base64.DEFAULT else Base64.URL_SAFE
            val bytes = Base64.decode(base64, flags)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }.getOrNull()
    }

    companion object {
        private const val EXTRA_PACKAGE_ID = "practice.packageId"
        private const val EXTRA_SUBJECT_ID = "practice.subjectId"

        fun intent(context: Context, packageId: UUID, subjectId: UUID): Intent =
            Intent(context, OfflinePracticePlayerActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(EXTRA_PACKAGE_ID, packageId.toString())
                putExtra(EXTRA_SUBJECT_ID, subjectId.toString())
            }
    }
}
