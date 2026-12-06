package com.cms.student.bridge

import android.webkit.JavascriptInterface
import com.cms.student.security.OfflineSyncDisposition
import com.cms.student.shell.ShellUrlPolicy
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.UUID

/**
 * The decrypted exam payload served to the offline-exam page. Pure data, JVM-only
 * (no Android types) so the runner and its tests can build/assert it directly.
 *
 * W3 web CONTRACT — the exact JSON field names the student-web wrapper validates.
 * F3 (2026-12) extends the question rows with the contentVersion 2 fields (all
 * camelCase, all optional — the wrapper ignores fields it does not know yet):
 *
 * ```
 * { "packageId": "…", "subjectIds": ["…"], "expiresAt": "…",
 *   "questions": [ { "id": "…", "text": "…", "textHtml": "…|null", "type": "…",
 *                    "difficulty": "…", "year": 2024, "tags": ["…"],
 *                    "paragraphTag": "…|null", "reference": "…|null",
 *                    "explanation": "…", "explanationHtml": "…|null",
 *                    "matching": { "prompts": [{"id":"…","text":"…","sortOrder":0}],
 *                                 "targets": [ … ], "allowMultiMap": false,
 *                                 "promptNumbering": "…|null", "targetNumbering": "…|null" } | absent,
 *                    "options": [ { "id": "…", "letter": "…", "text": "…",
 *                                    "textHtml": "…|null", "imageUrl": "data:…|null" } ],
 *                    "images": [ { "id": "…", "imageUrl": "data:…", "altText": "…|null",
 *                                   "caption": "…|null", "sortOrder": 0 } ],
 *                    "omittedImageCount": 0 } ],
 *   "pendingAnswers": [ { "questionId": "…", "selectedOptionId": "…" | absent,
 *                         "selectedOptionIds": ["…"] | absent,
 *                         "matchingPairs": [{"promptId":"…","targetId":"…"}] | absent,
 *                         "essayText": "…" | absent,
 *                         "orderedOptionIds": ["…","…"] | absent } ] }
 * ```
 *
 * F4 (2026-12) — the pending-answer restoration map is content-complete per type:
 * a pending answer carries EXACTLY ONE payload shape (single option / option-id
 * set / وصل pairs / essay text), serialized only when present (a legacy capture
 * keeps the bare questionId + selectedOptionId shape).
 *
 * W1a (2026-12) — the FIFTH shape: an Ordering (ترتيب) pending answer carries
 * `orderedOptionIds` — the option ids in THE STUDENT'S ORDER (order IS the
 * answer; the same items in a different order are a different answer). The
 * sequence is serialized verbatim — never sorted, never distincted — so a
 * restored arrangement renders exactly as the student left it.
 *
 * Rows carry ONLY decrypted question display fields plus the local pending-answer
 * restoration map — never envelope material, paths, key bytes, tokens, or correct
 * answers. The matching payload is the STUDENT surface (prompts + targets) and is
 * never synthesized when the question did not carry one.
 */
data class ExamPayload(
    val packageId: String,
    val subjectIds: List<String>,
    val expiresAt: String,
    val questions: List<ExamQuestionPayload>,
    val pendingAnswers: List<ExamPendingAnswerPayload>
)

data class ExamQuestionPayload(
    val id: String,
    val text: String,
    val type: String,
    val difficulty: String,
    val tags: List<String>,
    val options: List<ExamQuestionOptionPayload>,
    val textHtml: String? = null,
    val year: Int? = null,
    val paragraphTag: String? = null,
    val reference: String? = null,
    val explanation: String? = null,
    val explanationHtml: String? = null,
    val matching: ExamMatchingPayload? = null,
    val images: List<ExamQuestionImagePayload> = emptyList(),
    val omittedImageCount: Int = 0
)

data class ExamQuestionOptionPayload(
    val id: String,
    val letter: String,
    val text: String,
    val textHtml: String? = null,
    val imageUrl: String? = null
)

/** The matching STUDENT surface — prompts + targets, never a pairs map (grading key). */
data class ExamMatchingPayload(
    val prompts: List<ExamMatchingItemPayload>,
    val targets: List<ExamMatchingItemPayload>,
    val allowMultiMap: Boolean = false,
    val promptNumbering: String? = null,
    val targetNumbering: String? = null
)

data class ExamMatchingItemPayload(val id: String, val text: String, val sortOrder: Int = 0)

/** A question image inlined as a data: URL — renders with no network. */
data class ExamQuestionImagePayload(
    val id: String,
    val imageUrl: String,
    val altText: String? = null,
    val caption: String? = null,
    val sortOrder: Int = 0
)

/**
 * One restored pending answer. F4 — the payload is content-complete per type:
 * EXACTLY ONE of [selectedOptionId] / [selectedOptionIds] / [matchingPairs] /
 * [essayText] is present (a legacy pre-F4 capture keeps only the single-option
 * shape; null fields are omitted at serialization, never JSON null).
 *
 * W1a — [orderedOptionIds] is the FIFTH shape: the Ordering answer's option ids
 * in THE STUDENT'S ORDER (sequence semantics — order IS the answer; distinct
 * from the set-semantics [selectedOptionIds]).
 */
data class ExamPendingAnswerPayload(
    val questionId: String,
    val selectedOptionId: String? = null,
    val selectedOptionIds: List<String>? = null,
    val matchingPairs: List<ExamPendingPairPayload>? = null,
    val essayText: String? = null,
    /** W1a — the ordered option-id sequence of a pending Ordering answer (the student's order, verbatim). */
    val orderedOptionIds: List<String>? = null
)

/** One restored prompt→target pair of a pending وصل answer. */
data class ExamPendingPairPayload(val promptId: String, val targetId: String)

/**
 * F4 — one STRUCTURED answer capture from the exam page. EXACTLY ONE shape is
 * present; the runner/store/server validate the same contract downstream.
 *
 * W1a — [orderedOptionIds] is the fifth shape: the Ordering answer's option
 * ids in THE STUDENT'S ORDER. The sequence carries SEQUENCE semantics (order
 * IS the answer — the same ids in a different order are a DIFFERENT capture)
 * and is preserved verbatim, unlike the set-semantics [selectedOptionIds]
 * whose order never matters. Duplicates are invalid (an arrangement is a
 * permutation of the question's options) and are rejected at parse.
 */
data class ExamAnswerCapture(
    val singleOptionId: UUID? = null,
    val selectedOptionIds: List<UUID>? = null,
    val matchingPairs: List<com.cms.student.security.OfflineAnswerPair>? = null,
    val essayText: String? = null,
    val orderedOptionIds: List<UUID>? = null
)

/**
 * Phase machine served by [getOfflineExamPayload] — the runner (W3
 * [OfflineExamSessionRunner]) publishes exactly one of these onto a volatile
 * field. [Ready] serializes its payload ONCE at construction so the JavaBridge
 * thread never re-serializes per poll.
 */
sealed interface ExamPayloadState {
    /** The runner is still resolving/decrypting the package on its executor. */
    data object Loading : ExamPayloadState

    /** Terminal fail-closed code: denied_session | denied_package | absent. */
    data class Denied(val code: String) : ExamPayloadState

    /** The verified, decrypted payload (with its cached JSON serialization). */
    class Ready(val payload: ExamPayload, val json: String = serializeExamPayload(payload)) : ExamPayloadState
}

/**
 * Gson tree-builder serialization — explicit field names, no reflection surprises.
 * F3: the new question fields serialize camelCase exactly as the frozen contract
 * pins them; nullable fields are OMITTED when null (never serialized as JSON null)
 * so v1-shaped rows stay indistinguishable from a legacy payload, and images +
 * omittedImageCount are always present (both are non-nullable with defaults).
 */
internal fun serializeExamPayload(payload: ExamPayload): String {
    val root = JsonObject()
    root.addProperty("packageId", payload.packageId)
    root.add("subjectIds", JsonArray().apply { payload.subjectIds.forEach { add(it) } })
    root.addProperty("expiresAt", payload.expiresAt)
    root.add(
        "questions",
        JsonArray().apply {
            payload.questions.forEach { question ->
                add(
                    JsonObject().apply {
                        addProperty("id", question.id)
                        addProperty("text", question.text)
                        question.textHtml?.let { addProperty("textHtml", it) }
                        addProperty("type", question.type)
                        addProperty("difficulty", question.difficulty)
                        question.year?.let { addProperty("year", it) }
                        add("tags", JsonArray().apply { question.tags.forEach { add(it) } })
                        question.paragraphTag?.let { addProperty("paragraphTag", it) }
                        question.reference?.let { addProperty("reference", it) }
                        question.explanation?.let { addProperty("explanation", it) }
                        question.explanationHtml?.let { addProperty("explanationHtml", it) }
                        question.matching?.let { matching ->
                            add("matching", JsonObject().apply {
                                add("prompts", JsonArray().apply {
                                    matching.prompts.forEach { item -> add(matchingItemJson(item)) }
                                })
                                add("targets", JsonArray().apply {
                                    matching.targets.forEach { item -> add(matchingItemJson(item)) }
                                })
                                addProperty("allowMultiMap", matching.allowMultiMap)
                                matching.promptNumbering?.let { addProperty("promptNumbering", it) }
                                matching.targetNumbering?.let { addProperty("targetNumbering", it) }
                            })
                        }
                        add(
                            "options",
                            JsonArray().apply {
                                question.options.forEach { option ->
                                    add(
                                        JsonObject().apply {
                                            addProperty("id", option.id)
                                            addProperty("letter", option.letter)
                                            addProperty("text", option.text)
                                            option.textHtml?.let { addProperty("textHtml", it) }
                                            option.imageUrl?.let { addProperty("imageUrl", it) }
                                        }
                                    )
                                }
                            }
                        )
                        add("images", JsonArray().apply {
                            question.images.forEach { image ->
                                add(
                                    JsonObject().apply {
                                        addProperty("id", image.id)
                                        addProperty("imageUrl", image.imageUrl)
                                        image.altText?.let { addProperty("altText", it) }
                                        image.caption?.let { addProperty("caption", it) }
                                        addProperty("sortOrder", image.sortOrder)
                                    }
                                )
                            }
                        })
                        addProperty("omittedImageCount", question.omittedImageCount)
                    }
                )
            }
        }
    )
    root.add(
        "pendingAnswers",
        JsonArray().apply {
            payload.pendingAnswers.forEach { answer ->
                add(
                    JsonObject().apply {
                        addProperty("questionId", answer.questionId)
                        answer.selectedOptionId?.let { addProperty("selectedOptionId", it) }
                        answer.selectedOptionIds?.takeIf { it.isNotEmpty() }?.let { ids ->
                            add("selectedOptionIds", JsonArray().apply { ids.forEach { add(it) } })
                        }
                        // W1a — the ordered sequence of an Ordering answer, in THE
                        // STUDENT'S ORDER (verbatim), omitted when absent exactly like
                        // the set field above.
                        answer.orderedOptionIds?.takeIf { it.isNotEmpty() }?.let { ids ->
                            add("orderedOptionIds", JsonArray().apply { ids.forEach { add(it) } })
                        }
                        answer.matchingPairs?.takeIf { it.isNotEmpty() }?.let { pairs ->
                            add("matchingPairs", JsonArray().apply {
                                pairs.forEach { pair ->
                                    add(
                                        JsonObject().apply {
                                            addProperty("promptId", pair.promptId)
                                            addProperty("targetId", pair.targetId)
                                        }
                                    )
                                }
                            })
                        }
                        answer.essayText?.let { addProperty("essayText", it) }
                    }
                )
            }
        }
    )
    return root.toString()
}

/** One matching prompt/target row — id, text, sortOrder, camelCase pinned. */
private fun matchingItemJson(item: ExamMatchingItemPayload): JsonObject =
    JsonObject().apply {
        addProperty("id", item.id)
        addProperty("text", item.text)
        addProperty("sortOrder", item.sortOrder)
    }

/**
 * W3 (UX 2A) — the DEDICATED `@JavascriptInterface` bridge of the offline-exam
 * WebView (OfflineExamWebActivity). It is a DIFFERENT interface on a DIFFERENT
 * WebView than the shell's [CmsJsBridge] (`window.CmsNative`): the exam webview's
 * ONLY injected interface is [JS_NAME] ("CmsOfflineExam") — one audited interface
 * per WebView, never two in the same view (see WebViewHost.attachExamBridge).
 *
 * Exact JS surface — nothing else is reachable from JavaScript:
 *
 * ```
 * window.CmsOfflineExam.getOfflineExamPayload()  // {"phase":"loading"} | {"phase":"denied","code":…} | {"phase":"ready","payload":{…}}
 * window.CmsOfflineExam.captureOfflineAnswer(questionId, optionId, durationSeconds) // recorded|denied|invalid_args
 * window.CmsOfflineExam.submitOfflineExam()      // submitting
 * window.CmsOfflineExam.getOfflineExamSyncStatus() // idle|submitting|<disposition lowercase>
 * window.CmsOfflineExam.captureOfflineStructuredAnswer(questionId, answerJson, durationSeconds) // recorded|denied|invalid_args
 * window.CmsOfflineExam.getOfflineExamSyncAck()  // "" | [{"questionId":"…","accepted":true,"reason":…}, …]
 * ```
 *
 * F4 — the two additive methods (structured capture + per-answer acknowledgments)
 * are NEW capabilities on the same interface: the wrapper feature-detects them
 * separately and degrades to the legacy single-option capture / aggregate
 * message on an older build (backward compat — the four W3 methods are
 * untouched).
 *
 * Origin guard (mandatory, mirrors [CmsJsBridge]): every method resolves the exam
 * WebView's current URL via [currentUrl] and consults [urlPolicy] — the same HTTPS
 * allowlist that governs navigation. Outside the allowlist (foreign host, non-HTTPS
 * scheme, credentials, odd port, blank/not-yet-loaded) every method answers its
 * fail-closed default: the payload degrades to a denied phase, captures answer
 * "denied", submit answers "denied", and sync status stays "idle". The bridge never
 * throws and never leaks partial values.
 *
 * Threat model (student-web XSS in the exam webview): the readable surface is the
 * DECRYPTED question payload the current student is already entitled to — the runner
 * verified + decrypted the package through the trusted offline runtime BEFORE
 * publishing [ExamPayloadState.Ready], so no plaintext crosses this bridge without
 * signature, expiry, revocation, and binding checks passing first. The action
 * surface can record option selections for the OPEN package and enqueue its sync —
 * both re-validated against the encrypted store (recordAnswer rejects non-indexed
 * questions, expired windows, and non-ACTIVE confirmations). No tokens, no envelope
 * bytes, no filesystem paths, no arbitrary URLs are readable or writable.
 */
class OfflineExamBridge(
    private val currentUrl: () -> String?,
    private val urlPolicy: ShellUrlPolicy,
    private val payloadProvider: () -> ExamPayloadState,
    private val answerCapture: (questionId: UUID, optionId: UUID, durationSeconds: Int) -> Boolean,
    private val submitRequest: () -> Unit,
    private val syncStatus: () -> String,
    private val structuredAnswerCapture: (questionId: UUID, capture: ExamAnswerCapture, durationSeconds: Int) -> Boolean,
    private val syncAck: () -> String
) {

    /** True only when the exam page sits on the allowlisted HTTPS origin. */
    internal fun isOriginAllowed(): Boolean = urlPolicy.isAllowed(currentUrl())

    /** The phase JSON for the current payload state; never throws, never partial. */
    @JavascriptInterface
    fun getOfflineExamPayload(): String =
        if (isOriginAllowed()) {
            guarded(
                {
                    when (val state = payloadProvider()) {
                        is ExamPayloadState.Loading -> LOADING_JSON
                        is ExamPayloadState.Denied -> deniedJson(state.code)
                        is ExamPayloadState.Ready -> readyJson(state.json)
                    }
                },
                deniedJson(DENIED)
            )
        } else {
            deniedJson(DENIED_ORIGIN)
        }

    /** Records one option selection after bridge-level UUID + duration validation. */
    @JavascriptInterface
    fun captureOfflineAnswer(questionId: String?, optionId: String?, durationSeconds: Int): String =
        if (isOriginAllowed()) {
            val question = uuidArgument(questionId)
            val option = uuidArgument(optionId)
            when {
                question == null || option == null -> INVALID_ARGS
                durationSeconds !in 0..MAX_DURATION_SECONDS -> INVALID_ARGS
                else -> if (guarded({ answerCapture(question, option, durationSeconds) }, false)) RECORDED else DENIED
            }
        } else {
            DENIED
        }

    /** Enqueues the package sync on the runner's executor; the page polls the status. */
    @JavascriptInterface
    fun submitOfflineExam(): String =
        if (isOriginAllowed()) guarded({ submitRequest(); SUBMITTING }, DENIED) else DENIED

    /** "idle" | "submitting" | [OfflineSyncDisposition] names, lowercase. */
    @JavascriptInterface
    fun getOfflineExamSyncStatus(): String =
        if (isOriginAllowed()) guarded(syncStatus, SYNC_IDLE) else SYNC_IDLE

    /**
     * F4 — records one STRUCTURED answer draft. [answerJson] carries EXACTLY ONE
     * shape (the server's per-type contract):
     *
     * ```
     * {"selectedOptionId":"<uuid>"}
     * {"selectedOptionIds":["<uuid>",…]}
     * {"matchingPairs":[{"promptId":"<uuid>","targetId":"<uuid>"},…]}
     * {"essayText":"…"}
     * {"orderedOptionIds":["<uuid>",…]}   // W1a — Ordering: THE STUDENT'S ORDER
     * ```
     *
     * Every id is UUID-validated (the same canonical pattern as every other id
     * argument); the essay is capped at the shared
     * [com.cms.student.security.OfflineAnswerLimits] essay bound; the set / pairs
     * lists are capped at [MAX_STRUCTURED_ITEMS]; the whole payload at
     * [MAX_ANSWER_JSON_CHARS]. The ordered list keeps SEQUENCE semantics: it is
     * parsed VERBATIM (no distinct()/sort — order IS the answer) and only its
     * structural validity is enforced (1..MAX items, every element a canonical
     * UUID, no duplicates). Malformed JSON, an oversized payload, a
     * multi-shape object or an empty one answers [INVALID_ARGS] and never reaches
     * the runner.
     */
    @JavascriptInterface
    fun captureOfflineStructuredAnswer(questionId: String?, answerJson: String?, durationSeconds: Int): String =
        if (isOriginAllowed()) {
            guarded(
                {
                    val question = uuidArgument(questionId) ?: return@guarded INVALID_ARGS
                    val capture = parseStructuredAnswer(answerJson) ?: return@guarded INVALID_ARGS
                    if (durationSeconds !in 0..MAX_DURATION_SECONDS) return@guarded INVALID_ARGS
                    if (structuredAnswerCapture(question, capture, durationSeconds)) RECORDED else DENIED
                },
                DENIED
            )
        } else {
            DENIED
        }

    /**
     * F4 — the per-answer acknowledgments of the LAST sync, in submission order
     * (`[{"questionId":"…","accepted":true,"reason":null},…]`), or "" when the last
     * sync produced none (no answers, a network failure, a pre-F4 server).
     * Read-only post-sync feedback — the page maps it onto its questions.
     */
    @JavascriptInterface
    fun getOfflineExamSyncAck(): String =
        if (isOriginAllowed()) guarded(syncAck, "") else ""

    /**
     * F4 — validates one structured answer JSON into an [ExamAnswerCapture].
     * Returns null on anything but EXACTLY ONE well-formed shape.
     */
    internal fun parseStructuredAnswer(answerJson: String?): ExamAnswerCapture? {
        if (answerJson.isNullOrBlank() || answerJson.length > MAX_ANSWER_JSON_CHARS) return null
        val root = runCatching { JsonParser.parseString(answerJson).asJsonObject }.getOrNull() ?: return null
        val hasSingle = root.has("selectedOptionId")
        val hasSet = root.has("selectedOptionIds")
        val hasPairs = root.has("matchingPairs")
        val hasEssay = root.has("essayText")
        val hasOrdered = root.has("orderedOptionIds")
        val shapeCount = (if (hasSingle) 1 else 0) + (if (hasSet) 1 else 0) +
            (if (hasPairs) 1 else 0) + (if (hasEssay) 1 else 0) + (if (hasOrdered) 1 else 0)
        if (shapeCount != 1) return null

        if (hasSingle) {
            val option = uuidArgument(root.get("selectedOptionId")?.takeIf { it.isJsonPrimitive }?.asString) ?: return null
            return ExamAnswerCapture(singleOptionId = option)
        }
        if (hasSet) {
            val array = root.get("selectedOptionIds").asJsonArray
            if (array.size() == 0 || array.size() > MAX_STRUCTURED_ITEMS) return null
            val ids = array.map { element ->
                uuidArgument(element.takeIf { it.isJsonPrimitive }?.asString) ?: return null
            }
            if (ids.distinct().size != ids.size) return null
            return ExamAnswerCapture(selectedOptionIds = ids)
        }
        if (hasOrdered) {
            val array = root.get("orderedOptionIds").asJsonArray
            if (array.size() == 0 || array.size() > MAX_STRUCTURED_ITEMS) return null
            val ids = array.map { element ->
                uuidArgument(element.takeIf { it.isJsonPrimitive }?.asString) ?: return null
            }
            // W1a — an arrangement is a PERMUTATION of the question's options:
            // duplicate ids are INVALID. The sequence itself is preserved
            // VERBATIM (NO distinct()/sort) — the order is the student's answer.
            if (ids.distinct().size != ids.size) return null
            return ExamAnswerCapture(orderedOptionIds = ids)
        }
        if (hasPairs) {
            val array = root.get("matchingPairs").asJsonArray
            if (array.size() == 0 || array.size() > MAX_STRUCTURED_ITEMS) return null
            val pairs = array.map { element ->
                val pair = runCatching { element.asJsonObject }.getOrNull() ?: return null
                val prompt = uuidArgument(pair.get("promptId")?.takeIf { it.isJsonPrimitive }?.asString) ?: return null
                val target = uuidArgument(pair.get("targetId")?.takeIf { it.isJsonPrimitive }?.asString) ?: return null
                com.cms.student.security.OfflineAnswerPair(prompt, target)
            }
            // A prompt may legitimately pair with SEVERAL targets (allowMultiMap
            // وصل grading is set equality per prompt) — only an EXACT duplicate
            // pair is hostile (the payload's own validation forbids it).
            if (pairs.toSet().size != pairs.size) return null
            return ExamAnswerCapture(matchingPairs = pairs)
        }
        // The essay shape: a bounded, non-blank text.
        val essay = root.get("essayText")?.takeIf { it.isJsonPrimitive }?.asString ?: return null
        val trimmed = essay.trim()
        if (trimmed.isEmpty() || trimmed.length > com.cms.student.security.OfflineAnswerLimits.MAX_ESSAY_TEXT_LENGTH) return null
        return ExamAnswerCapture(essayText = trimmed)
    }

    /**
     * Canonical hyphenated UUID ids only — the SAME defense-in-depth pattern the
     * W2 packages surface applies (see [OfflinePackageBridgeService.PACKAGE_ID_PATTERN]);
     * blank, oversized, or path-shaped arguments never reach the runner.
     */
    private fun uuidArgument(raw: String?): UUID? {
        if (raw.isNullOrBlank() || raw.length > MAX_ID_CHARS) return null
        val trimmed = raw.trim()
        if (!OfflinePackageBridgeService.PACKAGE_ID_PATTERN.matches(trimmed)) return null
        return runCatching { UUID.fromString(trimmed) }.getOrNull()
    }

    /** The bridge never propagates an exception to JS — every call degrades to [fallback]. */
    private inline fun guarded(action: () -> String, fallback: String): String =
        runCatching(action).getOrDefault(fallback)

    private inline fun guarded(action: () -> Boolean, fallback: Boolean): Boolean =
        runCatching(action).getOrDefault(fallback)

    private fun deniedJson(code: String): String =
        JsonObject().apply {
            addProperty(PHASE, PHASE_DENIED)
            addProperty("code", code)
        }.toString()

    /**
     * `{"phase":"ready","payload":…}` — a plain concat around the payload JSON the
     * [ExamPayloadState.Ready] state already serialized ONCE (Gson-escaped output of
     * [serializeExamPayload]); the wrapper adds only our own ASCII constants, so the
     * composite is valid JSON without re-serializing per poll.
     */
    private fun readyJson(payloadJson: String): String =
        """{"$PHASE":"$PHASE_READY","payload":$payloadJson}"""

    companion object {
        /** The object name the exam WebView injects this bridge under: `window.CmsOfflineExam`. */
        const val JS_NAME = "CmsOfflineExam"

        const val PHASE = "phase"
        const val PHASE_LOADING = "loading"
        const val PHASE_DENIED = "denied"
        const val PHASE_READY = "ready"

        /** captureOfflineAnswer results — recorded is the only success code. */
        const val RECORDED = "recorded"
        const val DENIED = "denied"
        const val INVALID_ARGS = "invalid_args"

        /** submitOfflineExam result + the initial sync-status codes. */
        const val SUBMITTING = "submitting"
        const val SYNC_IDLE = "idle"

        /** Denied-phase code when the current origin is not allowlisted (or a provider fails). */
        const val DENIED_ORIGIN = "denied_origin"

        /** Answer-duration bound: 0..86400 seconds (a full day; the runner caps again). */
        const val MAX_DURATION_SECONDS = 86_400

        /** Bridge id bound — canonical UUIDs are 36 chars; hostile oversized ids stop here. */
        const val MAX_ID_CHARS = 256

        /** F4 — structured-answer set / pairs bound (an exam question never exceeds this). */
        const val MAX_STRUCTURED_ITEMS = 64

        /** F4 — whole structured-answer JSON bound (defensive; ids dominate the payload). */
        const val MAX_ANSWER_JSON_CHARS = 8_192

        private val LOADING_JSON: String =
            JsonObject().apply { addProperty(PHASE, PHASE_LOADING) }.toString()
    }
}
