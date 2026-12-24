package com.cms.student.bridge

import com.cms.student.security.IOfflinePackageStore
import com.cms.student.security.OfflineAnswer
import com.cms.student.security.OfflineAnswerResult
import com.cms.student.security.OfflineMatchingItem
import com.cms.student.security.OfflineQuestion
import com.cms.student.security.OfflineRuntimeCoordinator
import com.cms.student.security.OfflineSession
import com.cms.student.security.OfflineSyncDisposition
import com.cms.student.security.OfflineSyncOutcome
import com.cms.student.security.StoredOfflinePackage
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * W3 (UX 2A) — pure-JVM state machine behind OfflineExamWebActivity. The activity
 * stays thin: it resolves the session/runtime binding from CmsApplication, injects
 * the runtime facade lambdas, and delegates every bridge action here (mirrors how
 * OfflinePackageBridgeService keeps all decisions out of the WebView layer).
 *
 * Lifecycle mirrors the native OfflineExamActivity flow it replaces:
 *  1. [start] resolves the package's subject from the encrypted store FIRST
 *     (manifest.allowedSubjects.first()) — no record → denied "absent".
 *  2. No session (native or last web-bound) → denied "denied_session".
 *  3. An UNCERTAIN trusted clock (F12: never anchored, or the device wall clock
 *     contradicts the persisted server anchor beyond the ±301 s tolerance) →
 *     denied "denied_clock" — reconnect to obtain a fresh server anchor.
 *  4. `openOnline` (fresh revocation refresh) ?: `continueOffline` (already-confirmed
 *     ACTIVE package inside the manifest window) — both null → denied "denied_package".
 *  5. Ready publishes the decrypted payload + the pending-answer restoration map;
 *     answers survive process death through the encrypted store (pendingAnswers).
 *
 * Threading: [start] and [requestSubmit] enqueue onto [executor] (single-threaded in
 * production — the same contract OfflineExamActivity used). [captureAnswer] and
 * [captureStructured] run the encrypted-store write on [executor] too and wait a
 * BOUNDED interval for their boolean: the wait can only queue behind the initial
 * load or one in-flight sync, and on timeout/interruption it fails closed to
 * "denied" (the page reverts the selection with its honest Arabic message — never
 * a fake success).
 *
 * Sync dispositions surface as [OfflineSyncDisposition] names, lowercase — the exact
 * contract the student-web OFFLINE_EXAM_SYNC_MESSAGES map consumes. F4: the
 * per-answer acknowledgments of the last sync surface as an ACK JSON
 * ([syncAck]) — `[{"questionId","accepted","reason"},…]` in submission order.
 */
class OfflineExamSessionRunner(
    private val packageId: UUID,
    private val session: OfflineSession?,
    private val store: IOfflinePackageStore,
    private val openOnline: (packageId: UUID, subjectId: UUID) -> List<OfflineQuestion>?,
    private val continueOffline: (packageId: UUID, subjectId: UUID) -> List<OfflineQuestion>?,
    private val captureAnswer: (packageId: UUID, questionId: UUID, selectedOptionId: UUID, durationSeconds: Int) -> Boolean,
    private val pendingAnswers: (packageId: UUID) -> List<OfflineAnswer>,
    private val sync: (packageId: UUID) -> OfflineSyncOutcome,
    private val executor: Executor,
    /**
     * F12 — trusted time for the pre-gate expiry check ([TrustedClock.now] in
     * production). Null/absent = UNCERTAIN clock → denied "denied_clock"
     * (fail closed; the raw wall clock is never a fallback).
     */
    private val clock: () -> Instant? = { null },
    private val structuredCapture: (packageId: UUID, questionId: UUID, capture: ExamAnswerCapture, durationSeconds: Int) -> Boolean = { _, _, _, _ -> false }
) {

    @Volatile private var state: ExamPayloadState = ExamPayloadState.Loading
    @Volatile private var syncCode: String = SYNC_IDLE
    @Volatile private var lastAckJson: String = ""

    /** The bridge reads this (JavaBridge thread); volatile for cross-thread publication. */
    fun stateSnapshot(): ExamPayloadState = state

    /** "idle" | "submitting" | lowercase disposition names. */
    fun syncStatus(): String = syncCode

    /**
     * F4 — the per-answer acknowledgments of the LAST sync (submission order) as the
     * ack JSON the page consumes, or "" when the last sync produced none (a network
     * failure, no pending answers, or a pre-F4 server without AnswerResults).
     */
    fun syncAck(): String = lastAckJson

    /** Resolves and publishes the payload state on [executor]; safe to call once per activity. */
    fun start() {
        executor.execute {
            state = runCatching { resolveState() }.getOrNull() ?: ExamPayloadState.Denied(DENIED_PACKAGE)
        }
    }

    private fun resolveState(): ExamPayloadState {
        val resolvedSession = session ?: return ExamPayloadState.Denied(DENIED_SESSION)
        val stored = runCatching { store.load(packageId, resolvedSession.studentId, resolvedSession.installationId) }
            .getOrNull()
            ?: return ExamPayloadState.Denied(DENIED_ABSENT)
        val manifest = stored.envelope.manifest
        // F3 — a package whose content contract is NEWER than this build can parse
        // denies with the honest unsupported_version code (same store-first pattern
        // as DENIED_ABSENT): the coordinator fails closed on it anyway, so surfacing
        // the reason here is the only honest distinct outcome.
        // The EXAM runner's frozen bound is 2 (the v2 exam contract): a v3
        // package is a PRACTICE package — the offline bank owns it, never the
        // exam player (official exams stay online-only; practice packages are
        // not exam content).
        if (manifest.contentVersion !in 1..EXAM_SUPPORTED_CONTENT_VERSION) {
            return ExamPayloadState.Denied(DENIED_UNSUPPORTED_VERSION)
        }
        val subjectId = manifest.allowedSubjects.firstOrNull()
            ?: return ExamPayloadState.Denied(DENIED_PACKAGE)
        // Honest pre-gate: an already-expired manifest needs no decrypt attempt —
        // both open paths reject it anyway (the verifier re-checks with the SAME
        // trusted clock). F12: an UNCERTAIN trusted clock denies closed with the
        // honest denied_clock code — the device clock cannot be trusted yet.
        val trustedNow = clock() ?: return ExamPayloadState.Denied(DENIED_CLOCK)
        if (!manifest.expiresAt.isAfter(trustedNow)) return ExamPayloadState.Denied(DENIED_PACKAGE)
        // Official examinations are online-only by product policy. A locally
        // cached exam package must never become an offline exam merely because
        // the online request failed; offline learning uses the dedicated v3
        // practice player instead.
        val questions = runCatching { openOnline(packageId, subjectId) }.getOrNull()
            ?: return ExamPayloadState.Denied(DENIED_ONLINE_REQUIRED)
        val pending = runCatching { pendingAnswers(packageId) }.getOrDefault(emptyList())
        return ExamPayloadState.Ready(payload(manifest, questions, pending))
    }

    /** The W3 web-contract payload: decrypted display fields + pending-answer restoration. */
    private fun payload(
        manifest: com.cms.student.security.OfflinePackageManifest,
        questions: List<OfflineQuestion>,
        pending: List<OfflineAnswer>
    ): ExamPayload = ExamPayload(
        packageId = packageId.toString(),
        subjectIds = manifest.allowedSubjects.map(UUID::toString),
        expiresAt = manifest.expiresAt.toString(),
        questions = questions.map { question ->
            ExamQuestionPayload(
                id = question.id.toString(),
                text = question.text,
                type = question.type,
                difficulty = question.difficulty,
                tags = question.tags,
                options = question.options.map { option ->
                    ExamQuestionOptionPayload(
                        id = option.id.toString(),
                        letter = option.letter,
                        text = option.text,
                        textHtml = option.textHtml,
                        imageUrl = option.imageUrl
                    )
                },
                textHtml = question.textHtml,
                year = question.year,
                paragraphTag = question.paragraphTag,
                reference = question.reference,
                explanation = question.explanation,
                explanationHtml = question.explanationHtml,
                // NEVER synthesized: a matching payload exists in the payload only
                // when the decrypted question carried one (no fabrication from options).
                matching = question.matching?.let { matching ->
                    ExamMatchingPayload(
                        prompts = matching.prompts.orEmpty().map(::matchingItemPayload),
                        targets = matching.targets.orEmpty().map(::matchingItemPayload),
                        allowMultiMap = matching.allowMultiMap,
                        promptNumbering = matching.promptNumbering,
                        targetNumbering = matching.targetNumbering
                    )
                },
                images = question.images.orEmpty().map { image ->
                    ExamQuestionImagePayload(
                        id = image.id.toString(),
                        imageUrl = image.imageUrl,
                        altText = image.altText,
                        caption = image.caption,
                        sortOrder = image.sortOrder
                    )
                },
                omittedImageCount = question.omittedImageCount
            )
        },
        pendingAnswers = pending.map { answer ->
            ExamPendingAnswerPayload(
                questionId = answer.questionId.toString(),
                selectedOptionId = answer.selectedOptionId?.toString(),
                selectedOptionIds = answer.selectedOptionIds?.takeIf { it.isNotEmpty() }?.map(UUID::toString),
                matchingPairs = answer.matchingPairs?.takeIf { it.isNotEmpty() }?.map { pair ->
                    ExamPendingPairPayload(pair.promptId.toString(), pair.targetId.toString())
                },
                essayText = answer.essayText,
                // W1a — the Ordering sequence restores VERBATIM (the student's
                // order IS the answer; never sorted/distincted).
                orderedOptionIds = answer.orderedOptionIds?.takeIf { it.isNotEmpty() }?.map(UUID::toString)
            )
        }
    )

    private fun matchingItemPayload(item: OfflineMatchingItem): ExamMatchingItemPayload =
        ExamMatchingItemPayload(id = item.id.toString(), text = item.text, sortOrder = item.sortOrder)

    /**
     * Records one selection via the runtime on [executor] and returns its boolean
     * (bounded wait; fail closed on timeout/error). The encrypted store re-validates
     * the question index, expiry window, and ACTIVE confirmation — a "false" here is
     * always a genuine rejection, never a guess.
     */
    fun captureAnswer(questionId: UUID, selectedOptionId: UUID, durationSeconds: Int): Boolean {
        if (durationSeconds !in 0..MAX_DURATION_SECONDS) return false
        val task = FutureTask {
            runCatching { captureAnswer(packageId, questionId, selectedOptionId, durationSeconds) }.getOrDefault(false)
        }
        return try {
            executor.execute(task)
            task.get(CAPTURE_WAIT_SECONDS, TimeUnit.SECONDS)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * F4 — records one STRUCTURED answer draft (single option / option-id SET /
     * matching pairs / essay text / W1a ordered sequence) via the runtime, same
     * bounded-wait contract as [captureAnswer]. LATEST-WINS downstream: the store
     * merges on the pending attempt identity, so a re-capture under the same
     * attemptKey REPLACES the earlier draft.
     */
    fun captureStructured(questionId: UUID, capture: ExamAnswerCapture, durationSeconds: Int): Boolean {
        if (durationSeconds !in 0..MAX_DURATION_SECONDS) return false
        val task = FutureTask {
            runCatching { structuredCapture(packageId, questionId, capture, durationSeconds) }.getOrDefault(false)
        }
        return try {
            executor.execute(task)
            task.get(CAPTURE_WAIT_SECONDS, TimeUnit.SECONDS)
        } catch (_: Exception) {
            false
        }
    }

    /** Enqueues the package sync; the disposition lands on [syncStatus] when done. */
    fun requestSubmit() {
        executor.execute {
            syncCode = SYNC_SUBMITTING
            val outcome = runCatching { sync(packageId) }.getOrNull()
            syncCode = outcome?.disposition?.name?.lowercase()
                ?: OfflineSyncDisposition.RETRYABLE_FAILURE.name.lowercase()
            // F4 — publish the per-answer acknowledgments of THIS sync (or none).
            lastAckJson = outcome?.result?.answerResults?.takeIf { it.isNotEmpty() }
                ?.let(::serializeAck) ?: ""
        }
    }

    /** The F4 ack JSON the page maps onto its questions (submission order). */
    private fun serializeAck(results: List<OfflineAnswerResult>): String {
        val array = JsonArray()
        results.forEach { result ->
            array.add(
                JsonObject().apply {
                    addProperty("questionId", result.questionId.toString())
                    addProperty("accepted", result.accepted)
                    result.reason?.let { addProperty("reason", it) }
                }
            )
        }
        return array.toString()
    }

    companion object {
        /** Denied-phase codes — the student-web page maps each to an Arabic message. */
        const val DENIED_SESSION = "denied_session"
        const val DENIED_PACKAGE = "denied_package"
        const val DENIED_ABSENT = "absent"

        /** F3 — the stored package's content contract is newer than this build can parse. */
        const val DENIED_UNSUPPORTED_VERSION = "unsupported_version"
        const val DENIED_ONLINE_REQUIRED = OfflineExamLaunchPolicy.DENIED_CODE

        /** The exam player understands the v2 exam contract ONLY (v3 = practice). */
        const val EXAM_SUPPORTED_CONTENT_VERSION = 2

        /** F12 — the trusted clock is uncertain (never anchored / wall clock jumped): fail closed. */
        const val DENIED_CLOCK = "denied_clock"

        /** Sync status codes outside the disposition set. */
        const val SYNC_IDLE = "idle"
        const val SYNC_SUBMITTING = "submitting"

        /** Answer-duration bound (the bridge validates the same range first). */
        const val MAX_DURATION_SECONDS = 86_400

        /**
         * Bounded wait for one capture behind a single-threaded executor: the only
         * long-running predecessors are the initial load and one network sync, so
         * 15s covers worst-case HTTP timeouts while never hanging the JavaBridge
         * thread indefinitely.
         */
        const val CAPTURE_WAIT_SECONDS = 15L
    }
}
