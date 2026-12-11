package com.cms.student

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.text.InputType
import android.util.Base64
import android.view.Gravity
import android.view.View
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
import androidx.appcompat.app.AppCompatActivity
import androidx.core.text.HtmlCompat
import com.cms.student.bridge.OfflineExamLaunchPolicy
import com.cms.student.bridge.OrderingArrangement
import com.cms.student.shell.WatermarkOverlay
import com.cms.student.security.OfflineAnswerPair
import com.cms.student.security.OfflineMatchingItem
import com.cms.student.security.OfflineQuestion
import com.cms.student.security.OfflineQuestionImage
import com.cms.student.security.OfflineQuestionTypes
import com.cms.student.security.OfflineRuntimeCoordinator
import com.cms.student.security.OfflineSyncDisposition
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Protected, runtime-backed Offline exam screen — the NATIVE FALLBACK when the
 * hardened WebView exam player is unavailable. It contains no seed, mock, or
 * hard-coded question content: the UI renders only verified, decrypted package
 * payload. Answer persistence survives Activity recreation through the encrypted
 * package store (option selections); essay texts and matching pairs survive
 * through the instance state.
 *
 * F3 (2026-12) — per-question-type rendering. The old screen rendered every
 * question as a RadioGroup, which made content-complete packages (Matching,
 * Essay, MultipleSelect, …) unusable here. Now:
 *  - Mcq/TrueFalse (and legacy v1 type names) → radio group, as before;
 *  - MultipleSelect/Clinical/ImageBased/Interactive → checkboxes whose
 *    checked options are captured as a set (the online exam only auto-grades
 *    Mcq/TrueFalse/MultipleSelect/Matching; Ordering and friends are captured,
 *    not locally graded);
 *  - Essay → multiline text capture; the F4 structured answer carries the
 *    free text itself (persisted when the student leaves the question or
 *    submits — one write per settled draft, never per keystroke);
 *  - Matching → per-prompt dropdown of the target texts; the full
 *    prompt→target map is captured as the structured pairs payload;
 *  - question images (inlined data: URLs) render inline; an undecodable image
 *    shows a placeholder, never a crash, and omittedImageCount surfaces as a
 *    small note;
 *  - the explanation is revealed ONLY after the terminal submission completed —
 *    never alongside answering.
 *
 * F4 (2026-12) — every capture is STRUCTURED and per-type (single id / id set /
 * pairs / essay text): the server's exactly-one-shape sync contract would
 * reject the legacy "target id as a single option" capture, so the fallback
 * records the honest payload shape for each type.
 *
 * W1a (2026-12) — Ordering (ترتيب) renders a NUMBERED ARRANGEMENT, not a
 * checkbox set: each option row carries its slot number (1..N) + letter +
 * text + up/down move buttons; the initial display of an UNANSWERED question
 * is the deterministic shuffle ([OrderingArrangement.initialDisplayOrder] —
 * the payload order is never the answer), a restored pending answer's
 * orderedOptionIds beats the shuffle, and EVERY move re-captures the FULL
 * ordered sequence as the `orderedOptionIds` structured payload (latest-wins,
 * like the set capture). The student's exact SEQUENCE is the answer.
 */
class OfflineExamActivity : AppCompatActivity() {
    private val executor = Executors.newSingleThreadExecutor()
    private lateinit var content: LinearLayout
    private lateinit var status: TextView
    private lateinit var packageId: UUID
    private lateinit var subjectId: UUID
    private var questions: List<OfflineQuestion> = emptyList()
    private var currentQuestionIndex = 0
    /** F3 — package-level sum of every question's omittedImageCount (question AND option images). */
    private var packageOmittedImageCount = 0
    private var examSubmitted = false
    /** The disposition of the last terminal submission (survives rotation in-memory only). */
    private var lastSyncDisposition: OfflineSyncDisposition? = null
    /** Single-selection capture per question id (Mcq/TrueFalse/legacy radio). */
    private val selectedOptionByQuestion = mutableMapOf<UUID, UUID>()
    /** Multi-selection sets per question id (checkbox capture). */
    private val selectedOptionsByQuestion = mutableMapOf<UUID, MutableSet<UUID>>()
    /** Matching pair capture per question id: prompt id → target id. */
    private val matchingSelectionByQuestion = mutableMapOf<UUID, MutableMap<UUID, UUID>>()
    /** Essay free-text capture per question id (persisted through the F4 structured answer). */
    private val essayTextByQuestion = mutableMapOf<UUID, String>()
    /**
     * W1a — the current Ordering arrangement per question id, in THE STUDENT'S
     * ORDER (slot i = the option rendered at position i). Initialized from a
     * restored pending answer's orderedOptionIds, else the deterministic
     * initial-display shuffle; every up/down move rewrites it and re-captures
     * the FULL sequence. Moves never remove, so the list is always a
     * permutation of the question's options.
     */
    private val orderingArrangementByQuestion = mutableMapOf<UUID, MutableList<UUID>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        if (!OfflineExamLaunchPolicy.canLaunchOfficialExamOffline()) {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setMessage(R.string.offline_official_exam_requires_internet)
                .setPositiveButton(android.R.string.ok) { _, _ -> finish() }
                .setOnCancelListener { finish() }
                .show()
            return
        }
        packageId = intent.getStringExtra(EXTRA_PACKAGE_ID)?.let(UUID::fromString) ?: run { finish(); return }
        subjectId = intent.getStringExtra(EXTRA_SUBJECT_ID)?.let(UUID::fromString) ?: run { finish(); return }
        currentQuestionIndex = savedInstanceState?.getInt(STATE_QUESTION_INDEX, 0)?.coerceAtLeast(0) ?: 0
        examSubmitted = savedInstanceState?.getBoolean(STATE_EXAM_SUBMITTED, false) ?: false
        restoreCapturedState(savedInstanceState)
        showLoadingLayout()
        loadPackage()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(STATE_QUESTION_INDEX, currentQuestionIndex)
        outState.putBoolean(STATE_EXAM_SUBMITTED, examSubmitted)
        if (essayTextByQuestion.isNotEmpty()) {
            outState.putSerializable(STATE_ESSAY_TEXTS, LinkedHashMap(essayTextByQuestion))
        }
        if (matchingSelectionByQuestion.isNotEmpty()) {
            outState.putSerializable(STATE_MATCHING_SELECTIONS, LinkedHashMap(matchingSelectionByQuestion))
        }
        // W1a — the in-flight arrangement survives rotation in-memory (the encrypted
        // store holds the last PERSISTED arrangement; this covers a move whose
        // capture was rejected while the package was still rendering).
        if (orderingArrangementByQuestion.isNotEmpty()) {
            outState.putSerializable(STATE_ORDERING_ARRANGEMENTS, LinkedHashMap(orderingArrangementByQuestion))
        }
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun showLoadingLayout() {
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
        }
        status = TextView(this).apply {
            text = getString(R.string.offline_exam_verifying)
            textSize = 18f
        }
        content.addView(status)
        setContentView(ScrollView(this).apply { addView(content) })
        // Offline completion follow-up (Owner decision 10): the published
        // name/number watermark over the exam content — the native twin of the
        // web page's useWatermark overlay (absent when nothing was published).
        WatermarkOverlay.attach(this, (application as CmsApplication).nativeStudentIdentity())
    }

    private fun restoreCapturedState(savedInstanceState: Bundle?) {
        val essays = savedInstanceState?.getSerializable(STATE_ESSAY_TEXTS) as? Map<*, *>
        essays?.forEach { (id, text) ->
            if (id is UUID && text is String && text.isNotBlank()) essayTextByQuestion[id] = text
        }
        @Suppress("UNCHECKED_CAST")
        val matching = savedInstanceState?.getSerializable(STATE_MATCHING_SELECTIONS) as? Map<UUID, Map<UUID, UUID>>
        matching?.forEach { (questionId, pairs) ->
            matchingSelectionByQuestion[questionId] = LinkedHashMap(pairs)
        }
        // W1a — the rotation-surviving arrangements (a List per question, in order).
        @Suppress("UNCHECKED_CAST")
        val arrangements = savedInstanceState?.getSerializable(STATE_ORDERING_ARRANGEMENTS) as? Map<UUID, List<UUID>>
        arrangements?.forEach { (questionId, ids) ->
            if (ids.isNotEmpty()) orderingArrangementByQuestion[questionId] = ArrayList(ids)
        }
    }

    private fun loadPackage() {
        val application = application as? CmsApplication
        val runtime = application?.authenticatedOfflineRuntime()
        if (runtime == null) {
            status.text = getString(R.string.offline_exam_session_unavailable)
            return
        }
        // F3 — a stored package whose content contract is newer than this build can
        // never open here (the coordinator fails closed on it); this check surfaces
        // the honest reason instead of the generic rejection.
        val storedVersion = application.storedOfflinePackageContentVersion(packageId)
        if (storedVersion != null && storedVersion > OfflineRuntimeCoordinator.MAX_SUPPORTED_CONTENT_VERSION) {
            status.text = getString(R.string.offline_exam_unsupported_version)
            return
        }
        executor.execute {
            // Online opening refreshes revocation. If disconnected, only an already-confirmed
            // active package inside the policy window may continue; no retry loop is created.
            val openedOnline = runCatching { runtime.openOnline(packageId, subjectId) }.getOrNull()
            val opened = openedOnline ?: runtime.continueOffline(packageId, subjectId)
            val savedAnswers = runtime.pendingAnswers(packageId)
            // F12 — resolve the trusted-clock uncertainty on the background thread
            // (the encrypted anchor store must never be touched on the UI thread).
            val clockUncertain = application?.trustedNow() == null
            runOnUiThread {
                if (opened.isNullOrEmpty()) {
                    // F12 — an uncertain trusted clock (never anchored, or the
                    // device wall clock contradicts the persisted server anchor
                    // beyond the ±301 s tolerance) gets its honest reason; every
                    // other rejection keeps the generic message.
                    status.text = if (clockUncertain) {
                        getString(R.string.offline_exam_denied_clock)
                    } else {
                        getString(R.string.offline_exam_rejected)
                    }
                } else {
                    questions = opened
                    // F3 — the package-level incompleteness aggregate: the sum of
                    // every question's omittedImageCount (question AND option
                    // images). A package with omitted required images is never
                    // presented as content-complete — the banner rides the first
                    // question, the per-question notes carry the detail.
                    packageOmittedImageCount = questions.sumOf { it.omittedImageCount }
                    currentQuestionIndex = currentQuestionIndex.coerceIn(0, questions.lastIndex)
                    // The encrypted store is the honest restore source: the recorded
                    // structured answers rebuild the radio pick, the checkbox set, the
                    // وصل pairing, the essay draft and the W1a Ordering arrangement (a
                    // single-option record can only be a pre-F4 capture — still
                    // restored). A legacy pre-W1a Ordering capture (a checkbox SET)
                    // carries no order information, so it never feeds the arrangement —
                    // the deterministic initial display applies until the student
                    // moves an option (that move REPLACES the legacy set draft under
                    // the same latest-wins attempt identity).
                    savedAnswers.forEach { answer ->
                        answer.selectedOptionId?.let { selectedOptionByQuestion[answer.questionId] = it }
                        answer.selectedOptionIds?.takeIf { it.isNotEmpty() }?.let {
                            selectedOptionsByQuestion.getOrPut(answer.questionId) { mutableSetOf() }.addAll(it)
                        }
                        answer.matchingPairs?.takeIf { it.isNotEmpty() }?.let { pairs ->
                            matchingSelectionByQuestion.getOrPut(answer.questionId) { mutableMapOf() }
                                .putAll(pairs.associate { it.promptId to it.targetId })
                        }
                        answer.essayText?.takeIf { it.isNotBlank() }?.let { essayTextByQuestion[answer.questionId] = it }
                        answer.orderedOptionIds?.takeIf { it.isNotEmpty() }?.let { restored ->
                            val questionOptionIds = questions
                                .firstOrNull { it.id == answer.questionId }
                                ?.options?.map { it.id }
                                .orEmpty()
                            // The restored sequence WINS when it is a valid arrangement of
                            // the question's CURRENT options; a stale/partial sequence falls
                            // back to the deterministic initial display.
                            orderingArrangementByQuestion[answer.questionId] =
                                OrderingArrangement.restoredOrInitial(answer.questionId, questionOptionIds, restored)
                                    .toMutableList()
                        }
                    }
                    if (examSubmitted) renderSubmissionResult(runtime) else renderCurrentQuestion(runtime)
                }
            }
        }
    }

    private fun renderCurrentQuestion(runtime: AuthenticatedOfflineRuntime) {
        if (questions.isEmpty()) return
        val question = questions[currentQuestionIndex]
        content.removeAllViews()
        status.text = getString(R.string.offline_exam_progress_fmt, currentQuestionIndex + 1, questions.size)
        content.addView(status)
        if (currentQuestionIndex == 0 && packageOmittedImageCount > 0) {
            content.addView(TextView(this).apply {
                text = getString(R.string.offline_exam_omitted_images_package_fmt, packageOmittedImageCount)
                textSize = 13f
                setPadding(0, 12, 0, 12)
            })
        }
        content.addView(TextView(this).apply {
            text = question.text
            textSize = 18f
            setPadding(0, 28, 0, 16)
        })
        renderQuestionImages(question)
        when (question.type) {
            // W1a — Ordering is a SEQUENCE capture: the numbered arrangement below,
            // never the checkbox set (the same items in a different order are a
            // different answer — a set would erase the student's order).
            OfflineQuestionTypes.ORDERING -> renderOrderingArrangement(runtime, question)
            OfflineQuestionTypes.MULTIPLE_SELECT,
            OfflineQuestionTypes.CLINICAL,
            OfflineQuestionTypes.IMAGE_BASED,
            OfflineQuestionTypes.INTERACTIVE -> renderCheckboxOptions(runtime, question)
            OfflineQuestionTypes.ESSAY -> renderEssayInput(question)
            OfflineQuestionTypes.MATCHING -> renderMatchingQuestion(runtime, question)
            // Mcq/TrueFalse and any legacy type name stay a single-choice radio group — as before.
            else -> renderRadioOptions(runtime, question)
        }
        renderNavigation(runtime)
    }

    /** F3 — inlined data: URL images; an undecodable image renders a placeholder, never a crash. */
    private fun renderQuestionImages(question: OfflineQuestion) {
        question.images.orEmpty()
            .sortedBy(OfflineQuestionImage::sortOrder)
            .forEach { image ->
                when (val bitmap = decodeInlineImage(image.imageUrl)) {
                    null -> content.addView(TextView(this).apply {
                        text = getString(R.string.offline_exam_image_unavailable)
                        textSize = 12f
                        setPadding(0, 8, 0, 8)
                    })
                    else -> content.addView(ImageView(this).apply {
                        setImageBitmap(bitmap)
                        image.altText?.let { contentDescription = it }
                        adjustViewBounds = true
                        setPadding(0, 8, 0, 8)
                    })
                }
            }
        if (question.omittedImageCount > 0) {
            content.addView(TextView(this).apply {
                text = getString(R.string.offline_exam_omitted_images_fmt, question.omittedImageCount)
                textSize = 12f
                setPadding(0, 8, 0, 8)
            })
        }
    }

    /** Only `data:<mediatype>;base64,` payloads are decodable offline; anything else is a placeholder. */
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

    private fun renderRadioOptions(runtime: AuthenticatedOfflineRuntime, question: OfflineQuestion) {
        val choices = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        val existingSelection = selectedOptionByQuestion[question.id]
        question.options.forEach { option ->
            val button = RadioButton(this).apply {
                id = option.id.hashCode()
                text = "${option.letter}. ${option.text}"
                isChecked = option.id == existingSelection
                setOnClickListener { captureSelectedAnswer(runtime, question.id, option.id) }
            }
            choices.addView(button)
        }
        content.addView(choices)
    }

    /** MultipleSelect/Clinical/ImageBased/Interactive — capture the checked options as a set. */
    private fun renderCheckboxOptions(runtime: AuthenticatedOfflineRuntime, question: OfflineQuestion) {
        val selections = selectedOptionsByQuestion.getOrPut(question.id) { mutableSetOf() }
        question.options.forEach { option ->
            content.addView(CheckBox(this).apply {
                id = option.id.hashCode()
                text = "${option.letter}. ${option.text}"
                isChecked = option.id in selections
                setOnCheckedChangeListener { _, checked ->
                    if (checked) selections.add(option.id) else selections.remove(option.id)
                    // F4 — the FULL checked set is the structured answer (the server
                    // grades MultipleSelect by exact set equality; a single option id
                    // would be a shape violation).
                    captureSelectedSet(runtime, question.id, selections)
                }
            })
        }
    }

    /**
     * W1a — Ordering (ترتيب): a NUMBERED ARRANGEMENT. Each row renders its slot
     * number (1..N) + letter + text with up/down move buttons; the rendered list
     * is the student's current SEQUENCE (restored pending answer first, else the
     * deterministic initial display — never the payload order, which is not the
     * answer). Every move re-captures the FULL ordered sequence.
     */
    private fun renderOrderingArrangement(runtime: AuthenticatedOfflineRuntime, question: OfflineQuestion) {
        val optionIds = question.options.map { it.id }
        if (optionIds.isEmpty()) return
        // A restored arrangement (encrypted store or rotation state) wins; an
        // unanswered question starts from the deterministic shuffle.
        val arrangement = orderingArrangementByQuestion.getOrPut(question.id) {
            OrderingArrangement.initialDisplayOrder(question.id, optionIds).toMutableList()
        }
        val optionsById = question.options.associateBy { it.id }
        arrangement.forEachIndexed { index, optionId ->
            val option = optionsById[optionId] ?: return@forEachIndexed
            content.addView(
                LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(
                        TextView(this@OfflineExamActivity).apply {
                            text = getString(R.string.offline_exam_ordering_slot_fmt, index + 1, option.letter, option.text)
                            setPadding(0, 12, 12, 12)
                        }
                    )
                    addView(
                        Button(this@OfflineExamActivity).apply {
                            text = getString(R.string.offline_exam_ordering_move_up)
                            isEnabled = index > 0
                            setOnClickListener { moveOrderingOption(runtime, question, index, -1) }
                        }
                    )
                    addView(
                        Button(this@OfflineExamActivity).apply {
                            text = getString(R.string.offline_exam_ordering_move_down)
                            isEnabled = index < arrangement.lastIndex
                            setOnClickListener { moveOrderingOption(runtime, question, index, +1) }
                        }
                    )
                }
            )
        }
    }

    /**
     * W1a — applies one up/down move, then re-captures the FULL sequence (a move
     * never removes an option, so the arrangement is always complete).
     */
    private fun moveOrderingOption(runtime: AuthenticatedOfflineRuntime, question: OfflineQuestion, position: Int, delta: Int) {
        val current = orderingArrangementByQuestion[question.id] ?: return
        val updated = OrderingArrangement.moveOption(current.toList(), position, delta)
        orderingArrangementByQuestion[question.id] = updated.toMutableList()
        captureOrderedArrangement(runtime, question.id, updated)
        renderCurrentQuestion(runtime)
    }

    /**
     * W1a — captures the FULL arrangement as the ordered structured answer
     * (latest-wins, exactly like the checkbox set capture: every arrangement
     * change re-records the whole sequence in THE STUDENT'S ORDER).
     */
    private fun captureOrderedArrangement(runtime: AuthenticatedOfflineRuntime, questionId: UUID, orderedIds: List<UUID>) {
        val clickedAt = Instant.now()
        executor.execute {
            val captured = runtime.captureStructuredAnswer(
                packageId, questionId,
                Duration.between(clickedAt, Instant.now()).seconds.toInt().coerceAtLeast(0),
                orderedOptionIds = orderedIds
            )
            if (!captured) runOnUiThread { status.text = getString(R.string.offline_exam_capture_failed) }
        }
    }

    /** Essay — multiline free-text capture; the draft persists when the student leaves the question or submits. */
    private fun renderEssayInput(question: OfflineQuestion) {
        content.addView(EditText(this).apply {
            hint = getString(R.string.offline_exam_essay_hint)
            minLines = 4
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setText(essayTextByQuestion[question.id] ?: "")
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(sequence: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(sequence: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(editable: android.text.Editable?) {
                    essayTextByQuestion[question.id] = editable?.toString().orEmpty()
                }
            })
        })
    }

    /** Matching — the question text plus one target dropdown per prompt; each chosen pair is captured. */
    private fun renderMatchingQuestion(runtime: AuthenticatedOfflineRuntime, question: OfflineQuestion) {
        val matching = question.matching ?: return
        val pairs = matchingSelectionByQuestion.getOrPut(question.id) { mutableMapOf() }
        val prompts = matching.prompts.orEmpty().sortedBy(OfflineMatchingItem::sortOrder)
        val targets = matching.targets.orEmpty().sortedBy(OfflineMatchingItem::sortOrder)
        val targetIds = targets.map(OfflineMatchingItem::id)
        prompts.forEach { prompt ->
            content.addView(TextView(this).apply {
                text = prompt.text
                setPadding(0, 16, 0, 4)
            })
            val spinner = Spinner(this)
            // Position 0 is the "choose…" placeholder; the targets follow in sort order.
            val entries = listOf(getString(R.string.offline_exam_matching_choose)) + targets.map(OfflineMatchingItem::text)
            spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, entries).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            pairs[prompt.id]?.let { selectedTargetId ->
                val index = targetIds.indexOf(selectedTargetId)
                if (index >= 0) spinner.setSelection(index + 1, false)
            }
            spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    if (position <= 0) return // placeholder / initial layout callback
                    val targetId = targetIds[position - 1]
                    if (pairs[prompt.id] == targetId) return
                    pairs[prompt.id] = targetId
                    // F4 — the FULL prompt→target map is the structured answer (the
                    // server grades وصل by the submitted pairs against its own pairs
                    // key; a single option id would be a shape violation).
                    captureMatchingPairs(runtime, question.id, pairs)
                }

                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
            content.addView(spinner)
        }
        // allowMultiMap / numbering flags are display hints for the web surface; the
        // fallback renders one dropdown per prompt regardless.
    }

    private fun renderNavigation(runtime: AuthenticatedOfflineRuntime) {
        val navigation = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        navigation.addView(Button(this).apply {
            text = getString(R.string.offline_exam_previous)
            isEnabled = currentQuestionIndex > 0
            setOnClickListener { moveQuestion(runtime, currentQuestionIndex - 1) }
        })
        navigation.addView(Button(this).apply {
            text = if (currentQuestionIndex == questions.lastIndex) {
                getString(R.string.offline_exam_finish)
            } else {
                getString(R.string.offline_exam_next)
            }
            setOnClickListener {
                if (currentQuestionIndex < questions.lastIndex) {
                    moveQuestion(runtime, currentQuestionIndex + 1)
                } else {
                    finishExam(runtime)
                }
            }
        })
        content.addView(navigation)
        content.addView(Button(this).apply {
            text = getString(R.string.offline_exam_sync_later)
            setOnClickListener { syncAnswers(runtime, finish = false) }
        })
    }

    /** Leaves the current question: the essay draft is persisted, then the neighbor renders. */
    private fun moveQuestion(runtime: AuthenticatedOfflineRuntime, nextIndex: Int) {
        val essayQuestion = questions.getOrNull(currentQuestionIndex)
        essayQuestion?.let { captureEssayDraft(runtime, it) }
        currentQuestionIndex = nextIndex
        renderCurrentQuestion(runtime)
    }

    private fun captureSelectedAnswer(runtime: AuthenticatedOfflineRuntime, questionId: UUID, optionId: UUID) {
        val clickedAt = Instant.now()
        executor.execute {
            val captured = runtime.captureAnswer(packageId, questionId, optionId, Duration.between(clickedAt, Instant.now()).seconds.toInt().coerceAtLeast(0))
            runOnUiThread {
                if (captured) selectedOptionByQuestion[questionId] = optionId
                else status.text = getString(R.string.offline_exam_capture_failed)
            }
        }
    }

    /** F4 — captures the full checked-option SET (a non-empty set is required; an emptied set is simply not re-captured). */
    private fun captureSelectedSet(runtime: AuthenticatedOfflineRuntime, questionId: UUID, selections: Set<UUID>) {
        if (selections.isEmpty()) return
        val clickedAt = Instant.now()
        val snapshot = selections.toList()
        executor.execute {
            val captured = runtime.captureStructuredAnswer(
                packageId, questionId,
                Duration.between(clickedAt, Instant.now()).seconds.toInt().coerceAtLeast(0),
                selectedOptionIds = snapshot
            )
            if (!captured) runOnUiThread { status.text = getString(R.string.offline_exam_capture_failed) }
        }
    }

    /** F4 — captures the full وصل prompt→target map as the structured pairs payload. */
    private fun captureMatchingPairs(runtime: AuthenticatedOfflineRuntime, questionId: UUID, pairs: Map<UUID, UUID>) {
        if (pairs.isEmpty()) return
        val clickedAt = Instant.now()
        val snapshot = pairs.map { OfflineAnswerPair(it.key, it.value) }
        executor.execute {
            val captured = runtime.captureStructuredAnswer(
                packageId, questionId,
                Duration.between(clickedAt, Instant.now()).seconds.toInt().coerceAtLeast(0),
                matchingPairs = snapshot
            )
            if (!captured) runOnUiThread { status.text = getString(R.string.offline_exam_capture_failed) }
        }
    }

    /** F4 — persists the essay draft (a blank draft is simply not re-captured). */
    private fun captureEssayDraft(runtime: AuthenticatedOfflineRuntime, question: OfflineQuestion) {
        val draft = essayTextByQuestion[question.id]?.trim().orEmpty()
        if (draft.isBlank()) return
        executor.execute {
            val captured = runtime.captureStructuredAnswer(
                packageId, question.id, 0,
                essayText = draft
            )
            if (!captured) runOnUiThread { status.text = getString(R.string.offline_exam_capture_failed) }
        }
    }

    /** Terminal submission: after the sync attempt concludes, the explanations may be revealed. */
    private fun finishExam(runtime: AuthenticatedOfflineRuntime) {
        // The essay draft of the terminal question persists before its sync leaves.
        questions.getOrNull(currentQuestionIndex)?.let { captureEssayDraft(runtime, it) }
        syncAnswers(runtime, finish = true)
    }

    private fun syncAnswers(runtime: AuthenticatedOfflineRuntime, finish: Boolean) {
        status.text = getString(R.string.offline_exam_sync_checking)
        executor.execute {
            val outcome = runtime.sync(packageId)
            runOnUiThread {
                if (finish) {
                    examSubmitted = true
                    lastSyncDisposition = outcome.disposition
                    renderSubmissionResult(runtime)
                } else {
                    status.text = syncDispositionMessage(outcome.disposition)
                }
            }
        }
    }

    private fun syncDispositionMessage(disposition: OfflineSyncDisposition): String = when (disposition) {
        OfflineSyncDisposition.SYNCED -> getString(R.string.offline_exam_synced)
        OfflineSyncDisposition.NO_PENDING_ANSWERS -> getString(R.string.offline_exam_no_pending)
        OfflineSyncDisposition.AUTH_REJECTED -> getString(R.string.offline_exam_auth_rejected)
        OfflineSyncDisposition.FORBIDDEN -> getString(R.string.offline_exam_forbidden)
        OfflineSyncDisposition.CONFLICT -> getString(R.string.offline_exam_conflict)
        OfflineSyncDisposition.RATE_LIMITED -> getString(R.string.offline_exam_rate_limited)
        OfflineSyncDisposition.NETWORK_FAILURE -> getString(R.string.offline_exam_network_failure)
        OfflineSyncDisposition.RETRYABLE_FAILURE -> getString(R.string.offline_exam_retryable)
    }

    /**
     * Post-submission review — answering is over, so the explanations are revealed
     * now and ONLY now (never alongside an answerable question).
     */
    private fun renderSubmissionResult(runtime: AuthenticatedOfflineRuntime) {
        content.removeAllViews()
        status.text = lastSyncDisposition?.let(::syncDispositionMessage)
            ?: getString(R.string.offline_exam_explanations_title)
        content.addView(status)
        content.addView(TextView(this).apply {
            text = getString(R.string.offline_exam_explanations_title)
            textSize = 16f
            setPadding(0, 24, 0, 8)
        })
        questions.forEachIndexed { index, question ->
            explanationText(question)?.let { explanation ->
                content.addView(TextView(this).apply {
                    text = "${index + 1}. ${question.text}\n$explanation"
                    textSize = 14f
                    setPadding(0, 8, 0, 8)
                })
            }
        }
        content.addView(Button(this).apply {
            text = getString(R.string.offline_exam_retry_sync)
            setOnClickListener { syncAnswers(runtime, finish = false) }
        })
    }

    /** Plain explanation first; an HTML-only explanation is stripped down to text. */
    private fun explanationText(question: OfflineQuestion): String? {
        question.explanation?.takeIf(String::isNotBlank)?.let { return it }
        return question.explanationHtml?.takeIf(String::isNotBlank)?.let { html ->
            runCatching { HtmlCompat.fromHtml(html, HtmlCompat.FROM_HTML_MODE_LEGACY).toString().trim() }.getOrNull()
        }
    }

    companion object {
        private const val EXTRA_PACKAGE_ID = "com.cms.student.extra.OFFLINE_PACKAGE_ID"
        private const val EXTRA_SUBJECT_ID = "com.cms.student.extra.OFFLINE_SUBJECT_ID"
        private const val STATE_QUESTION_INDEX = "com.cms.student.state.OFFLINE_QUESTION_INDEX"
        private const val STATE_EXAM_SUBMITTED = "com.cms.student.state.OFFLINE_EXAM_SUBMITTED"
        private const val STATE_ESSAY_TEXTS = "com.cms.student.state.OFFLINE_ESSAY_TEXTS"
        private const val STATE_MATCHING_SELECTIONS = "com.cms.student.state.OFFLINE_MATCHING_SELECTIONS"
        private const val STATE_ORDERING_ARRANGEMENTS = "com.cms.student.state.OFFLINE_ORDERING_ARRANGEMENTS"

        fun intent(context: Context, packageId: UUID, subjectId: UUID): Intent =
            Intent(context, OfflineExamActivity::class.java)
                .putExtra(EXTRA_PACKAGE_ID, packageId.toString())
                .putExtra(EXTRA_SUBJECT_ID, subjectId.toString())
    }
}
