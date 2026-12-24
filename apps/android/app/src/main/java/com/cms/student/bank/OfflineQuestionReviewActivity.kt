package com.cms.student.bank

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.text.InputType
import android.util.Base64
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
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.text.HtmlCompat
import com.cms.student.AuthenticatedOfflineRuntime
import com.cms.student.CmsApplication
import com.cms.student.R
import com.cms.student.security.OfflineAnswer
import com.cms.student.security.OfflineAnswerPair
import com.cms.student.security.OfflineQuestion
import com.cms.student.security.OfflineQuestionTypes
import com.cms.student.security.OfflineSyncDisposition
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Offline question-bank — the SINGLE-question review screen: the student
 * answers one question, the answer is saved locally (latest-wins structured
 * capture, same contract as the exam player), syncs on demand, and the
 * question's explanation unlocks ONLY after the server ACCEPTED the answer.
 *
 * Why the explanation gate: the offline package deliberately ships NO answer
 * key (the server strips correct-answer data before encryption), grading is
 * server-side only, and the online practice flow reveals explanations after
 * answering. Offline, the equivalent honest gate is the server's per-answer
 * acceptance — once accepted the answer is immutable (a retake would be a NEW
 * attempt), so revealing the explanation can no longer let a student change
 * "their" answer after seeing it. A network failure or a rejected sync keeps
 * the explanation locked and the state line says exactly why.
 *
 * Favorites: the toggle persists locally FIRST (the student immediately sees
 * the honest «محفوظة محلياً» state) and queues an idempotent server op
 * (POST/DELETE favorites) that drains while online — never a list replace,
 * never a sync claim before the server confirms.
 *
 * Rendering mirrors the native exam player's per-type surfaces (radio /
 * checkbox set / numbered ordering arrangement / matching dropdowns / essay
 * draft), reusing the same structured capture semantics — the online bank's
 * question types, exactly as the server contract defines them.
 */
class OfflineQuestionReviewActivity : AppCompatActivity() {

    private lateinit var repository: OfflineBankRepository
    private lateinit var packageId: UUID
    private lateinit var subjectId: UUID
    private lateinit var questionId: UUID
    private var runtime: AuthenticatedOfflineRuntime? = null

    private var questions: List<OfflineQuestion> = emptyList()
    private var question: OfflineQuestion? = null
    private var questionIndex = 0
    private var pendingAnswer: OfflineAnswer? = null

    // Capture state (rehydrated from the encrypted store on every render)
    private var selectedOptionId: UUID? = null
    private val selectedOptionIds = mutableSetOf<UUID>()
    private val matchingSelection = mutableMapOf<UUID, UUID>()
    private var essayDraft: String? = null
    private var orderingArrangement: List<UUID> = emptyList()

    // Views
    private lateinit var content: LinearLayout
    private lateinit var status: TextView
    private var explanationButton: Button? = null
    private var favoriteButton: Button? = null
    private var questionStartedAt = Instant.now()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        packageId = intent.getStringExtra(EXTRA_PACKAGE_ID)?.let(UUID::fromString) ?: run { finish(); return }
        subjectId = intent.getStringExtra(EXTRA_SUBJECT_ID)?.let(UUID::fromString) ?: run { finish(); return }
        questionId = intent.getStringExtra(EXTRA_QUESTION_ID)?.let(UUID::fromString) ?: run { finish(); return }
        repository = (application as CmsApplication).bankRepository()
        runtime = (application as CmsApplication).authenticatedOfflineRuntime()

        showLoading()
        if (runtime == null) {
            status.text = getString(R.string.offline_exam_session_unavailable)
        } else {
            loadQuestions()
        }
    }

    private fun showLoading() {
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(32, 28, 32, 20)
        }
        status = TextView(this).apply { textSize = 16f }
        content.addView(status)
        setContentView(ScrollView(this).apply { addView(content) }.also { it.isFillViewport = true })
        status.text = getString(R.string.offline_exam_verifying)
    }

    // =====================================================================
    // Loading
    // =====================================================================

    private fun loadQuestions() {
        val activeRuntime = runtime ?: return
        repository.openQuestions(activeRuntime, packageId, subjectId) { loaded ->
            if (isDestroyed || isFinishing) return@openQuestions
            if (loaded.isNullOrEmpty()) {
                status.text = if ((application as CmsApplication).trustedNow() == null) {
                    getString(R.string.offline_exam_denied_clock)
                } else {
                    getString(R.string.offline_exam_rejected)
                }
                return@openQuestions
            }
            questions = loaded
            val index = questions.indexOfFirst { it.id == questionId }
            if (index < 0) {
                status.text = getString(R.string.bank_question_unavailable)
                return@openQuestions
            }
            questionIndex = index
            loadDraftAndRender()
        }
    }

    /** Restores the question's saved draft from the encrypted store, then renders. */
    private fun loadDraftAndRender() {
        val activeRuntime = runtime ?: return
        repository.pendingAnswers(activeRuntime, packageId) { pending ->
            if (isDestroyed || isFinishing) return@pendingAnswers
            pendingAnswer = pending.firstOrNull { it.questionId == questionId }
            pendingAnswer?.let { answer ->
                selectedOptionId = answer.selectedOptionId
                selectedOptionIds.clear()
                selectedOptionIds.addAll(answer.selectedOptionIds.orEmpty())
                matchingSelection.clear()
                matchingSelection.putAll(answer.matchingPairs.orEmpty().associate { it.promptId to it.targetId })
                essayDraft = answer.essayText
                answer.orderedOptionIds?.takeIf { it.isNotEmpty() }?.let { restored ->
                    val optionIds = question?.options?.map { it.id }.orEmpty()
                    if (restored.toSet() == optionIds.toSet()) orderingArrangement = restored
                }
            }
            renderQuestion()
        }
    }

    // =====================================================================
    // Rendering — per-type surfaces, the exam player's semantics
    // =====================================================================

    private fun renderQuestion() {
        val current = questions.getOrNull(questionIndex) ?: return
        question = current
        content.removeAllViews()
        questionStartedAt = Instant.now()

        status = TextView(this).apply { textSize = 13f }
        content.addView(status)

        content.addView(TextView(this).apply {
            text = getString(R.string.offline_exam_progress_fmt, questionIndex + 1, questions.size)
            textSize = 14f
            setPadding(0, 12, 0, 8)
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
        refreshStatusLine()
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
        val group = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        current.options.forEach { option ->
            group.addView(RadioButton(this).apply {
                id = option.id.hashCode()
                text = "${option.letter}. ${option.text}"
                isChecked = option.id == selectedOptionId
                setOnClickListener { captureSingle(option.id) }
            })
        }
        content.addView(group)
    }

    private fun renderCheckboxes(current: OfflineQuestion) {
        current.options.forEach { option ->
            content.addView(CheckBox(this).apply {
                id = option.id.hashCode()
                text = "${option.letter}. ${option.text}"
                isChecked = option.id in selectedOptionIds
                setOnCheckedChangeListener { _, checked ->
                    if (checked) selectedOptionIds.add(option.id) else selectedOptionIds.remove(option.id)
                    captureSet()
                }
            })
        }
    }

    private fun renderOrdering(current: OfflineQuestion) {
        val optionIds = current.options.map { it.id }
        if (optionIds.isEmpty()) return
        if (orderingArrangement.isEmpty() || orderingArrangement.toSet() != optionIds.toSet()) {
            // Deterministic initial display (the payload order is never the answer).
            orderingArrangement = com.cms.student.bridge.OrderingArrangement
                .initialDisplayOrder(current.id, optionIds)
        }
        val optionsById = current.options.associateBy { it.id }
        orderingArrangement.forEachIndexed { index, optionId ->
            val option = optionsById[optionId] ?: return@forEachIndexed
            content.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(TextView(this@OfflineQuestionReviewActivity).apply {
                    text = getString(R.string.offline_exam_ordering_slot_fmt, index + 1, option.letter, option.text)
                    setPadding(0, 12, 12, 12)
                })
                addView(Button(this@OfflineQuestionReviewActivity).apply {
                    setText(R.string.offline_exam_ordering_move_up)
                    isEnabled = index > 0
                    setOnClickListener { moveOrdering(current, index, -1) }
                })
                addView(Button(this@OfflineQuestionReviewActivity).apply {
                    setText(R.string.offline_exam_ordering_move_down)
                    isEnabled = index < orderingArrangement.lastIndex
                    setOnClickListener { moveOrdering(current, index, +1) }
                })
            })
        }
    }

    private fun moveOrdering(current: OfflineQuestion, position: Int, delta: Int) {
        orderingArrangement = com.cms.student.bridge.OrderingArrangement.moveOption(orderingArrangement, position, delta)
        captureOrdered()
        renderQuestion()
    }

    private fun renderMatching(current: OfflineQuestion) {
        val matching = current.matching ?: return
        val targets = matching.targets.orEmpty().sortedBy { it.sortOrder }
        val targetTexts = targets.map { it.text }
        matching.prompts.orEmpty().sortedBy { it.sortOrder }.forEach { prompt ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            row.addView(TextView(this@OfflineQuestionReviewActivity).apply { text = prompt.text })
            val spinner = Spinner(this@OfflineQuestionReviewActivity).apply {
                adapter = ArrayAdapter(this@OfflineQuestionReviewActivity, android.R.layout.simple_spinner_item,
                    listOf(getString(R.string.offline_exam_matching_choose)) + targetTexts)
                    .also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
                matchingSelection[prompt.id]?.let { selected ->
                    targets.indexOfFirst { it.id == selected }.takeIf { it >= 0 }?.let { setSelection(it + 1) }
                }
                onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                        val target = targets.getOrNull(position - 1) ?: return
                        matchingSelection[prompt.id] = target.id
                        capturePairs()
                    }

                    override fun onNothingSelected(parent: AdapterView<*>?) = Unit
                }
            }
            row.addView(spinner)
            content.addView(row)
        }
    }

    private fun renderEssay(current: OfflineQuestion) {
        content.addView(EditText(this).apply {
            hint = getString(R.string.offline_exam_essay_hint)
            minLines = 4
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setText(essayDraft.orEmpty())
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(e: android.text.Editable?) {
                    essayDraft = e?.toString()
                }
            })
        })
        content.addView(Button(this).apply {
            setText(R.string.bank_save_essay)
            setOnClickListener { captureEssay() }
        })
    }

    // =====================================================================
    // Actions bar: favorite / explanation / sync / navigation
    // =====================================================================

    private fun renderActions(current: OfflineQuestion) {
        favoriteButton = Button(this).apply { setOnClickListener { toggleFavorite() } }
        explanationButton = Button(this).apply { setOnClickListener { showExplanation(current) } }
        content.addView(favoriteButton)
        content.addView(explanationButton)
        content.addView(Button(this).apply {
            setText(R.string.bank_sync_answers)
            setOnClickListener { syncPackage() }
        })
        content.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(Button(this@OfflineQuestionReviewActivity).apply {
                setText(R.string.offline_exam_previous)
                isEnabled = questionIndex > 0
                setOnClickListener { navigate(questionIndex - 1) }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(Button(this@OfflineQuestionReviewActivity).apply {
                setText(R.string.offline_exam_next)
                isEnabled = questionIndex < questions.lastIndex
                setOnClickListener { navigate(questionIndex + 1) }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        })
        refreshFavoriteButton()
        refreshExplanationButton(current)
    }

    private fun refreshFavoriteButton() {
        val activeRuntime = runtime ?: return
        val studentId = activeRuntime.studentId()
        val (marked, pendingSync) = repository.favoriteState(studentId, questionId)
        favoriteButton?.text = when {
            marked && pendingSync -> getString(R.string.bank_favorite_pending)
            marked -> getString(R.string.bank_favorite_remove)
            else -> getString(R.string.bank_favorite_add)
        }
    }

    private fun refreshExplanationButton(current: OfflineQuestion) {
        val activeRuntime = runtime ?: return
        val studentId = activeRuntime.studentId()
        val unlocked = repository.explanationUnlocked(studentId, packageId, questionId)
        explanationButton?.isEnabled = unlocked
        explanationButton?.text = if (unlocked) {
            getString(R.string.bank_explanation_show)
        } else {
            getString(R.string.bank_explanation_locked)
        }
    }

    private fun refreshStatusLine() {
        val activeRuntime = runtime ?: return
        val accepted = repository.explanationUnlocked(activeRuntime.studentId(), packageId, questionId)
        status.text = when {
            accepted -> getString(R.string.bank_state_accepted)
            pendingAnswer != null -> getString(R.string.bank_state_pending_sync)
            selectedOptionId != null || selectedOptionIds.isNotEmpty() ||
                matchingSelection.isNotEmpty() || !essayDraft.isNullOrBlank() ||
                orderingArrangement.isNotEmpty() -> getString(R.string.bank_state_pending_sync)
            else -> getString(R.string.bank_state_empty)
        }
    }

    private fun toggleFavorite() {
        val activeRuntime = runtime ?: return
        val studentId = activeRuntime.studentId()
        repository.toggleFavorite(activeRuntime, studentId, questionId) { _, _ ->
            if (isDestroyed || isFinishing) return@toggleFavorite
            refreshFavoriteButton()
        }
    }

    private fun showExplanation(current: OfflineQuestion) {
        val explanation = explanationText(current)
            ?: getString(R.string.bank_explanation_none)
        content.addView(TextView(this).apply {
            text = explanation
            textSize = 14f
            setPadding(0, 20, 0, 8)
        }, content.indexOfChild(explanationButton) + 1)
        current.reference?.takeIf(String::isNotBlank)?.let { reference ->
            content.addView(TextView(this).apply {
                text = getString(R.string.bank_explanation_reference_fmt, reference)
                textSize = 12f
            }, content.indexOfChild(explanationButton) + 2)
        }
        explanationButton?.isEnabled = false
        explanationButton?.text = getString(R.string.bank_explanation_shown)
    }

    // =====================================================================
    // Capture (structured, latest-wins — the coordinator's contract)
    // =====================================================================

    private fun captureDurationSeconds(): Int =
        Duration.between(questionStartedAt, Instant.now()).seconds.toInt().coerceAtLeast(0)

    private fun captureSingle(optionId: UUID) {
        val activeRuntime = runtime ?: return
        selectedOptionId = optionId
        repository.captureAnswer(
            activeRuntime, packageId, questionId, captureDurationSeconds(),
            singleOptionId = optionId
        ) { captured -> onCaptured(captured) }
    }

    private fun captureSet() {
        val activeRuntime = runtime ?: return
        if (selectedOptionIds.isEmpty()) return
        repository.captureAnswer(
            activeRuntime, packageId, questionId, captureDurationSeconds(),
            selectedOptionIds = selectedOptionIds.toList()
        ) { captured -> onCaptured(captured) }
    }

    private fun capturePairs() {
        val activeRuntime = runtime ?: return
        if (matchingSelection.isEmpty()) return
        val pairs = matchingSelection.entries.map { (prompt, target) -> OfflineAnswerPair(prompt, target) }
        repository.captureAnswer(
            activeRuntime, packageId, questionId, captureDurationSeconds(),
            matchingPairs = pairs
        ) { captured -> onCaptured(captured) }
    }

    private fun captureOrdered() {
        val activeRuntime = runtime ?: return
        if (orderingArrangement.isEmpty()) return
        repository.captureAnswer(
            activeRuntime, packageId, questionId, captureDurationSeconds(),
            orderedOptionIds = orderingArrangement.toList()
        ) { captured -> onCaptured(captured) }
    }

    private fun captureEssay() {
        val activeRuntime = runtime ?: return
        val draft = essayDraft?.trim().orEmpty()
        if (draft.isBlank()) return
        repository.captureAnswer(
            activeRuntime, packageId, questionId, captureDurationSeconds(),
            essayText = draft
        ) { captured -> onCaptured(captured) }
    }

    /** The honest post-capture status line (never claims sync). */
    private fun onCaptured(captured: Boolean) {
        if (isDestroyed || isFinishing) return
        if (!captured) {
            Toast.makeText(this, R.string.offline_exam_capture_failed, Toast.LENGTH_SHORT).show()
            return
        }
        refreshStatusLine()
    }

    private fun syncPackage() {
        val activeRuntime = runtime ?: return
        status.text = getString(R.string.offline_exam_sync_checking)
        repository.syncPackage(activeRuntime, packageId) { result ->
            if (isDestroyed || isFinishing) return@syncPackage
            status.text = when (result.disposition) {
                OfflineSyncDisposition.SYNCED -> getString(R.string.offline_exam_synced)
                OfflineSyncDisposition.NO_PENDING_ANSWERS -> getString(R.string.offline_exam_no_pending)
                OfflineSyncDisposition.AUTH_REJECTED -> getString(R.string.offline_exam_auth_rejected)
                OfflineSyncDisposition.FORBIDDEN -> getString(R.string.offline_exam_forbidden)
                OfflineSyncDisposition.CONFLICT -> getString(R.string.offline_exam_conflict)
                OfflineSyncDisposition.RATE_LIMITED -> getString(R.string.offline_exam_rate_limited)
                OfflineSyncDisposition.NETWORK_FAILURE -> getString(R.string.offline_exam_network_failure)
                OfflineSyncDisposition.RETRYABLE_FAILURE -> getString(R.string.offline_exam_retryable)
            }
            question?.let { refreshExplanationButton(it) }
            refreshStatusLine()
        }
    }

    private fun navigate(targetIndex: Int) {
        val target = questions.getOrNull(targetIndex) ?: return
        // Persist an unsaved essay draft before leaving the question.
        if (question?.type == OfflineQuestionTypes.ESSAY) captureEssay()
        questionId = target.id
        questionIndex = targetIndex
        selectedOptionId = null
        selectedOptionIds.clear()
        matchingSelection.clear()
        essayDraft = null
        orderingArrangement = emptyList()
        pendingAnswer = null
        loadDraftAndRender()
    }

    // =====================================================================
    // Helpers
    // =====================================================================

    /** Plain explanation first; an HTML-only explanation is stripped down to text. */
    private fun explanationText(current: OfflineQuestion): String? {
        current.explanation?.takeIf(String::isNotBlank)?.let { return it }
        return current.explanationHtml?.takeIf(String::isNotBlank)?.let { html ->
            runCatching { HtmlCompat.fromHtml(html, HtmlCompat.FROM_HTML_MODE_LEGACY).toString().trim() }.getOrNull()
        }
    }

    private fun decodeInlineImage(imageUrl: String?): Bitmap? = runCatching {
        val base64 = inlineBase64Image(imageUrl) ?: return@runCatching null
        val bytes = Base64.decode(base64, Base64.DEFAULT)
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }.getOrNull()

    private fun inlineBase64Image(imageUrl: String?): String? {
        if (imageUrl == null) return null
        val comma = imageUrl.indexOf(',')
        if (comma <= 0 || !imageUrl.startsWith("data:")) return null
        if (!imageUrl.substring(0, comma).endsWith(";base64")) return null
        return imageUrl.substring(comma + 1)
    }

    companion object {
        private const val EXTRA_PACKAGE_ID = "com.cms.student.extra.BANK_PACKAGE_ID"
        private const val EXTRA_SUBJECT_ID = "com.cms.student.extra.BANK_SUBJECT_ID"
        private const val EXTRA_QUESTION_ID = "com.cms.student.extra.BANK_QUESTION_ID"

        fun intent(context: Context, packageId: UUID, subjectId: UUID, questionId: UUID): Intent =
            Intent(context, OfflineQuestionReviewActivity::class.java)
                .putExtra(EXTRA_PACKAGE_ID, packageId.toString())
                .putExtra(EXTRA_SUBJECT_ID, subjectId.toString())
                .putExtra(EXTRA_QUESTION_ID, questionId.toString())
    }
}
