package com.cms.student.security

import java.time.Instant
import java.util.UUID

/** The encrypted backend envelope. It never contains plaintext questions or a raw package AES key. */
data class OfflinePackageEnvelope(
    val manifest: OfflinePackageManifest,
    val ciphertextBase64Url: String,
    val tagBase64Url: String,
    val wrappedKeyBase64Url: String,
    val keyReleaseToken: String
)

data class OfflinePackageManifest(
    val packageId: UUID,
    val userId: UUID,
    val installationId: String,
    val contentVersion: Int,
    val allowedSubjects: List<UUID>,
    val issuedAt: Instant,
    val expiresAt: Instant,
    val nonceBase64Url: String,
    val aadHashBase64Url: String,
    val signatureBase64Url: String
)

enum class RevocationStatus { ACTIVE, REVOKED, UNKNOWN }

/**
 * Production trust contracts. Each is consumed by OfflineRuntimeCoordinator; no contract is a
 * stand-alone marker. Compatibility aliases below preserve the Phase 45 verifier test vectors.
 */
fun interface IManifestSignatureVerifier { fun verify(manifest: OfflinePackageManifest): Boolean }
fun interface IKeyReleaseTokenVerifier { fun verify(envelope: OfflinePackageEnvelope): Boolean }
fun interface IRevocationStatusProvider { fun status(packageId: UUID): RevocationStatus }
fun interface IPackageKeyProvider {
    /** Calls [use] with a transient 32-byte package key and must wipe it before returning. */
    fun withPackageKey(envelope: OfflinePackageEnvelope, use: (ByteArray) -> ByteArray): ByteArray?
}

/** Backwards-compatible names used by the pre-existing verifier and contract tests. */
typealias ManifestSignatureVerifier = IManifestSignatureVerifier
typealias KeyReleaseTokenVerifier = IKeyReleaseTokenVerifier
typealias RevocationStatusProvider = IRevocationStatusProvider
typealias PackageKeyProvider = IPackageKeyProvider

/** The only decryptor consumed by the app flow. A null result is a security rejection. */
fun interface IOfflinePackageDecryptor {
    fun decrypt(
        envelope: OfflinePackageEnvelope,
        userId: UUID,
        installationId: String,
        subjectId: UUID,
        now: Instant
    ): ByteArray?
}

/**
 * F3 (2026-12) — offline question type names EXACTLY as the contentVersion 2
 * contract serializes them (`q.Type.ToString()` on the server). Gson is
 * case-sensitive: these literals are the frozen camelCase/Pascal wire forms,
 * never re-cased locally.
 */
object OfflineQuestionTypes {
    const val MCQ = "Mcq"
    const val TRUE_FALSE = "TrueFalse"
    const val MULTIPLE_SELECT = "MultipleSelect"
    const val ORDERING = "Ordering"
    const val MATCHING = "Matching"
    const val CLINICAL = "Clinical"
    const val IMAGE_BASED = "ImageBased"
    const val INTERACTIVE = "Interactive"
    const val ESSAY = "Essay"
}

/**
 * F3 — the matching STUDENT surface of a Matching question: ordered prompts and
 * targets plus display flags. The server STRIPS the correct-pairs map before
 * serialization (it is a grading key); this payload never contains it either.
 *
 * NOTE (Gson semantics): every field is nullable-or-primitive with a Kotlin
 * default ONLY for constructor ergonomics — Gson builds these classes through
 * Unsafe (no no-arg constructor exists), so a field absent from the JSON stays
 * NULL even when a Kotlin default is declared. Consume with `orEmpty()`/`?:`
 * everywhere; never assume the Kotlin default ran after a Gson parse.
 */
data class OfflineMatchingPayload(
    val prompts: List<OfflineMatchingItem>? = null,
    val targets: List<OfflineMatchingItem>? = null,
    val allowMultiMap: Boolean = false,
    val promptNumbering: String? = null,
    val targetNumbering: String? = null
)

data class OfflineMatchingItem(val id: UUID, val text: String, val sortOrder: Int = 0)

/**
 * F3 — a question image/attachment inlined as a `data:<mediatype>;base64,` URL
 * (bounded by the server) so it renders with no network. [altText]/[caption]
 * are optional display text; [sortOrder] pins the render order.
 */
data class OfflineQuestionImage(
    val id: UUID,
    val imageUrl: String,
    val altText: String? = null,
    val caption: String? = null,
    val sortOrder: Int = 0
)

data class OfflineQuestionOption(
    val id: UUID,
    val letter: String,
    val text: String,
    val textHtml: String? = null,
    val imageUrl: String? = null
)

/**
 * A decrypted offline question. The field names are the FROZEN camelCase wire
 * contract of the server package plaintext (contentVersion 2) — Gson is
 * case-sensitive and matches them EXACTLY (the v1 package was shipped
 * PascalCase, which never parsed here; that bug is why the contract pins
 * camelCase now). Every v2 field beyond the v1 six (id/text/type/difficulty/
 * tags/options) is optional so v1 packages keep parsing.
 *
 * Gson + defaults: v1 JSON simply leaves the new fields null — they are
 * declared nullable (or a primitive whose Unsafe default is 0/false) and must
 * be consumed null-safely. Correct answers are NEVER part of this payload:
 * grading stays server-authoritative at sync time.
 */
data class OfflineQuestion(
    val id: UUID,
    val text: String,
    val type: String,
    val difficulty: String,
    val tags: List<String>,
    val options: List<OfflineQuestionOption>,
    val textHtml: String? = null,
    val year: Int? = null,
    val paragraphTag: String? = null,
    val reference: String? = null,
    val explanation: String? = null,
    val explanationHtml: String? = null,
    val matching: OfflineMatchingPayload? = null,
    val images: List<OfflineQuestionImage>? = null,
    val omittedImageCount: Int = 0,
    /**
     * contentVersion 3 (offline PRACTICE, Owner decision 2026-12): the question's
     * academic lecture reference (the categorized-lens parity) and the offline
     * ANSWER KEY — present ONLY in practice packages, NULL in every v2 exam
     * package. Gson/Unsafe: absent-from-JSON means NULL, never the Kotlin
     * default — consume with `?:` everywhere.
     */
    val lectureId: UUID? = null,
    val lectureTitle: String? = null,
    val answerKey: OfflineAnswerKeyWire? = null
)

/**
 * contentVersion 3 — the offline PRACTICE answer key of ONE question. EXACTLY
 * ONE payload populated per question type (the API's BuildAnswerKey contract):
 * Mcq/TrueFalse → correctOptionId; MultipleSelect/Clinical/ImageBased/
 * Interactive → correctOptionIds (SET); Ordering → correctOrderOptionIds
 * (SEQUENCE); Matching → correctPairs; Essay → essayModelAnswer (never a
 * local grade). Present only in practice packages — the v2 exam surface
 * never carried keys (grading stayed server-side at sync).
 */
data class OfflineAnswerKeyWire(
    val correctOptionId: UUID? = null,
    val correctOptionIds: List<UUID>? = null,
    val correctOrderOptionIds: List<UUID>? = null,
    val correctPairs: List<OfflineAnswerPair>? = null,
    val essayModelAnswer: String? = null
) {
    fun hasPayload(): Boolean =
        correctOptionId != null ||
            !correctOptionIds.isNullOrEmpty() ||
            !correctOrderOptionIds.isNullOrEmpty() ||
            !correctPairs.isNullOrEmpty() ||
            !essayModelAnswer.isNullOrBlank()
}

/**
 * contentVersion 3 — the typed PRACTICE payload envelope (NEVER a bare array
 * like v2): `{"kind":"practice","schemaVersion":3,…,"questions":[…]}`. The
 * coordinator discriminates by manifest.contentVersion; the questions carry
 * the v2 student surface + lecture parity + the answer key.
 */
data class OfflinePracticeEnvelopeWire(
    val kind: String? = null,
    val schemaVersion: Int = 0,
    val subjectId: UUID? = null,
    val anchorExamModelId: UUID? = null,
    val questions: List<OfflineQuestion>? = null
) {
    companion object {
        const val KIND_PRACTICE = "practice"
        const val SCHEMA_VERSION = 3
    }

    val isPractice: Boolean get() = kind == KIND_PRACTICE
    val hasSupportedSchema: Boolean get() = isPractice && schemaVersion == SCHEMA_VERSION
}

/** One prompt→target pair of a Matching (وصل) offline answer (the F4 structured capture payload). */
data class OfflineAnswerPair(val promptId: UUID, val targetId: UUID)

/**
 * F4 (2026-12) — one stored offline answer, encrypted at rest exactly as before.
 * [selectedOptionId] stays the single-choice compat field (NULL for set/pairs/essay
 * answers); the structured per-type payloads ride [selectedOptionIds] (set semantics
 * — order never matters), [matchingPairs] and [essayText] (capped, see
 * [OfflineAnswerLimits]).
 *
 * W1a (2026-12) — Ordering answers ride [orderedOptionIds] with SEQUENCE
 * semantics: the ids are in THE STUDENT'S ORDER and the ORDER IS THE ANSWER
 * (the same items in a different order are a DIFFERENT answer, graded
 * differently). The sequence is preserved VERBATIM end to end — never sorted,
 * never distincted — and duplicates are INVALID (rejected at capture, an
 * arrangement is a permutation of the question's options). This is deliberately
 * a SEPARATE field from [selectedOptionIds]: that one carries set semantics
 * (MultipleSelect, order irrelevant), this one carries the exact sequence.
 * [attemptKey] is the client-generated stable identity of
 * ONE attempt of ONE question ("$attemptId:$questionId" — [effectiveAttemptKey]
 * derives it when the caller left it null): a re-capture under the same key REPLACES
 * the earlier draft (LATEST-WINS, never a duplicate), and a re-delivery of the same
 * key syncs idempotently (the server acks it without a duplicate attempt log). A NEW
 * attemptId (an intentional retake) is a NEW attempt identity.
 */
data class OfflineAnswer(
    val localAttemptId: UUID,
    val packageId: UUID,
    val questionId: UUID,
    val selectedOptionId: UUID?,
    val answeredAt: Instant,
    val durationSeconds: Int,
    val installationId: String,
    val synced: Boolean = false,
    val attemptKey: String? = null,
    val selectedOptionIds: List<UUID>? = null,
    val matchingPairs: List<OfflineAnswerPair>? = null,
    val essayText: String? = null,
    /**
     * W1a — the ordered option-id SEQUENCE of an Ordering answer, in THE
     * STUDENT'S ORDER (see the class KDoc: order IS the answer). Nullable +
     * defaulted only for constructor ergonomics — Gson builds this class through
     * Unsafe (no no-arg constructor), so a field absent from the stored JSON
     * stays NULL even with the Kotlin default; consume with `?:`/`orEmpty()`.
     */
    val orderedOptionIds: List<UUID>? = null
) {
    /** The stable redelivery/dedup identity of THIS attempt of this question. */
    val effectiveAttemptKey: String get() = attemptKey ?: "$localAttemptId:$questionId"

    /** True when at least one answer payload shape is present (the server's exactly-one contract). */
    fun hasPayload(): Boolean = selectedOptionId != null ||
        !selectedOptionIds.isNullOrEmpty() ||
        !matchingPairs.isNullOrEmpty() ||
        !essayText.isNullOrBlank() ||
        !orderedOptionIds.isNullOrEmpty()
}

/** F4 — shared client-side capture bounds (the server enforces the same caps).
 * The essay cap mirrors the server's MaxEssayTextLength; the structured payload
 * bound covers a serialized set/pairs payload before it reaches the store. */
object OfflineAnswerLimits {
    const val MAX_ESSAY_TEXT_LENGTH = 8_000
    const val MAX_STRUCTURED_PAYLOAD_CHARS = 16_384
}

data class OfflineSession(
    val studentId: UUID,
    val accessToken: String,
    val installationId: String
) {
    /** Tokens must never leak into logs, crash reports, or error messages. */
    override fun toString(): String =
        "OfflineSession(studentId=$studentId, accessToken=<redacted>, installationId=$installationId)"
}

/** Login outcome for the native session path; the refresh token is persisted encrypted, never logged. */
data class OfflineLoginResult(
    val studentId: UUID,
    val accessToken: String,
    val refreshToken: String,
    val installationId: String
) {
    /** Tokens must never leak into logs, crash reports, or error messages. */
    override fun toString(): String =
        "OfflineLoginResult(studentId=$studentId, accessToken=<redacted>, refreshToken=<redacted>, installationId=$installationId)"
}

/** Rotated token pair returned by `/auth/refresh`; persisted encrypted, never logged. */
data class OfflineTokenPair(
    val accessToken: String,
    val refreshToken: String
) {
    /** Tokens must never leak into logs, crash reports, or error messages. */
    override fun toString(): String =
        "OfflineTokenPair(accessToken=<redacted>, refreshToken=<redacted>)"
}

/**
 * Offline follow-up (Owner decisions, reqs. 13 + 22) — the ACCESS-ONLY native
 * session issued by POST auth/native-exchange. Carries no refresh token:
 * renewal is a fresh exchange with a fresh web access token. The 24-hour
 * lifetime is server-authoritative; expiry gates NEW downloads/online opens
 * only — saved offline content stays usable (the durable offline policy).
 * Tokens must never leak into logs, crash reports, or error messages.
 */
data class OfflineExchangeSession(
    val accessToken: String,
    val studentId: UUID,
    val expiresInSeconds: Int
) {
    override fun toString(): String =
        "OfflineExchangeSession(studentId=$studentId, accessToken=<redacted>, expiresInSeconds=$expiresInSeconds)"
}

data class OfflinePackageStatus(
    val packageId: UUID,
    val status: String,
    val expiresAt: Instant,
    val revokedAt: Instant?,
    val confirmedAt: Instant,
    /**
     * Offline follow-up (Owner decision, req. 17): WHO revoked the package —
     * "student" (ordinary revocation: the student-confirmation flow applies) or
     * "admin" (an administrator-originated revocation: the ONLY verdict that
     * authorizes immediate lock+delete of the package AND its pending answers
     * without waiting for student confirmation). Null until revoked; an absent
     * field (older API) is treated as unknown and NEVER as an admin verdict.
     */
    val revocationSource: String? = null
)

/** Persisted only inside the authenticated, installation-bound encrypted file store. */
data class StoredOfflinePackage(
    val version: Int,
    val envelope: OfflinePackageEnvelope,
    val lastConfirmedStatus: RevocationStatus,
    val lastConfirmedAt: Instant?,
    val answers: List<OfflineAnswer>,
    /** Question ids written by the first decrypt/open; empty until then (W2 listing rows omit the count). */
    val questionIds: List<UUID> = emptyList(),
    /**
     * W3 (incomplete images, Owner decision 3C) — the package-level aggregate of
     * omitted images (`questions.sumOf { it.omittedImageCount }`), written by the
     * coordinator EVERY time the package plaintext is parsed (download
     * verification, openOnline, continueOffline — latest-wins, idempotent).
     * NULL means "not computed yet" (a legacy record that predates this field, or
     * an envelope saved but never parsed): the bridge listing row then OMITS the
     * field instead of guessing 0 — a package may never look complete when the
     * aggregate is unknown. Gson/Unsafe semantics: the field is nullable WITH a
     * Kotlin default only for constructor ergonomics; Gson builds this class
     * through Unsafe (no no-arg constructor), so a field absent from the stored
     * JSON stays NULL even though a default is declared — consume with `?:`
     * everywhere, never assume the default ran after a Gson parse.
     */
    val omittedImageCount: Int? = null
)

interface IOfflinePackageStore {
    fun saveEnvelope(envelope: OfflinePackageEnvelope, userId: UUID, installationId: String)
    fun load(packageId: UUID, userId: UUID, installationId: String): StoredOfflinePackage?

    /**
     * Offline follow-up (req. 25): total at-rest bytes of the store directory
     * (all users, all packages) for the SHARED 10 GiB offline quota and the
     * truthful per-type storage summary. Read-only; never throws.
     */
    fun totalBytes(): Long

    /**
     * Every persisted package bound to `userId` + `installationId`, newest first
     * (manifest.issuedAt descending). W2 (UX 3C) — rows for the bridge package
     * listing; unparseable store files are skipped silently (fail closed, never throw).
     */
    fun listAll(userId: UUID, installationId: String): List<StoredOfflinePackage>
    fun replaceQuestionIndex(packageId: UUID, questionIds: Collection<UUID>, userId: UUID, installationId: String)
    /**
     * W3 (incomplete images) — persists the package-level aggregate of omitted
     * images alongside the question index, with the SAME guards as
     * [replaceQuestionIndex]: read the record, verify the user + installation
     * binding, write it back. Idempotent latest-wins (every plaintext parse
     * re-writes the same sum); a missing or unbound record is silently skipped —
     * a summary must never resurrect an envelope.
     */
    fun recordImageOmissionSummary(packageId: UUID, omittedImageCount: Int, userId: UUID, installationId: String)
    /**
     * F4 — records one answer draft. LATEST-WINS: an unsynced answer with the SAME
     * effective attempt key (same (attemptKey, questionId)) is REPLACED, never
     * duplicated — a re-answer after a sync/ack is a NEW attempt identity (a new
     * localAttemptId from the caller) and appends as a new pending answer.
     */
    fun recordAnswer(answer: OfflineAnswer, userId: UUID, installationId: String): Boolean
    fun pendingAnswers(packageId: UUID, userId: UUID, installationId: String): List<OfflineAnswer>
    fun markAnswersSynced(packageId: UUID, localAttemptIds: Collection<UUID>, userId: UUID, installationId: String)
    /**
     * F4 — reliable acknowledgment: removes ONLY the explicitly accepted answers
     * (matched by local attempt id, across every package file the answers belong
     * to). Rejected/ambiguous answers stay pending + retryable — HTTP 2xx never
     * clears anything that the server did not explicitly acknowledge.
     */
    fun acknowledgeAnswers(accepted: List<OfflineAnswer>, userId: UUID, installationId: String)
    fun updateConfirmedStatus(packageId: UUID, status: RevocationStatus, confirmedAt: Instant?, userId: UUID, installationId: String)
    fun invalidate(packageId: UUID, userId: UUID, installationId: String)

    /**
     * Phase P (containment) — deletes EVERY persisted record in the store
     * directory (all users, all packages: every `.bin` envelope plus any `.tmp`
     * write leftovers), unconditionally — a session death is not
     * binding-filterable. Never throws: a wipe is fail-closed, and any file
     * that cannot be deleted is simply gone from the next read's perspective
     * (the record was already rejected as unbound/orphaned by then).
     */
    fun wipeAll()
}

/** F8 (recon fix): [subjectId] is nullable for exam-only requests — the server derives the subject from the exam. */
data class OfflinePackageRequest(val subjectId: UUID?, val examId: UUID? = null, val idempotencyKey: String)
data class OfflineSyncRequest(val packageId: UUID, val examSessionId: UUID?, val idempotencyKey: String, val answers: List<OfflineAnswer>)

/**
 * F4 — one per-answer acknowledgment from the server, IN SUBMISSION ORDER (the client
 * maps acks back to its pending answers by position; a QuestionId alone is ambiguous
 * when several attempts of one question ride in one batch). Only Accepted = true
 * answers may be removed from the pending store; a rejection carries a localized
 * [reason] and stays pending + retryable.
 */
data class OfflineAnswerResult(val questionId: UUID, val accepted: Boolean, val reason: String? = null)

data class OfflineSyncResult(
    val totalSynced: Int,
    val successCount: Int,
    val failedCount: Int,
    val errors: List<String>,
    /** F4 — per-answer acknowledgments (submission order); null on a pre-F4 server. */
    val answerResults: List<OfflineAnswerResult>? = null
)

/**
 * F4 — pure answer-list semantics shared by every store implementation (the encrypted
 * store and the JVM test fakes), so the LATEST-WINS / dedup / acknowledgment contract
 * has exactly one implementation:
 *  - [mergeAnswerDraft]: a re-capture under the same effective attempt key REPLACES the
 *    earlier draft (never appends a duplicate); a synced answer is never replaced (a
 *    re-answer after an ack is a NEW attempt identity — the caller generates a new id);
 *  - [removeAcknowledged]: removes ONLY the explicitly accepted answers (identified by
 *    local attempt id) — rejected/ambiguous answers stay pending + retryable.
 */
object OfflineAnswerListOps {

    /** LATEST-WINS: replace the unsynced draft with the same attempt key, else append. */
    fun mergeAnswerDraft(answers: List<OfflineAnswer>, draft: OfflineAnswer): List<OfflineAnswer> {
        val index = answers.indexOfFirst { !it.synced && it.questionId == draft.questionId && it.effectiveAttemptKey == draft.effectiveAttemptKey }
        if (index < 0) return answers + draft
        if (answers[index] == draft) return answers
        val merged = answers.toMutableList()
        merged[index] = draft
        return merged
    }

    /** Remove ONLY the acknowledged answers (by local attempt id); everything else stays. */
    fun removeAcknowledged(answers: List<OfflineAnswer>, acknowledged: Collection<OfflineAnswer>): List<OfflineAnswer> {
        if (acknowledged.isEmpty()) return answers
        val acknowledgedIds = acknowledged.map { it.localAttemptId }.toHashSet()
        return answers.filterNot { it.localAttemptId in acknowledgedIds }
    }
}

/**
 * Offline practice-history sync result (contentVersion 3 / Owner decision
 * 2026-12): the honest aggregate + per-answer acknowledgments in submission
 * order — the client maps verdicts back to its pending answers by position.
 * `isCorrect` is the SERVER's authoritative re-grade (null = essay,
 * recorded ungraded).
 */
data class OfflinePracticeSyncResult(
    val totalSubmitted: Int,
    val accepted: Int,
    val rejected: Int,
    val results: List<OfflinePracticeAnswerAck>
)

data class OfflinePracticeAnswerAck(
    val questionId: UUID,
    val accepted: Boolean,
    val isCorrect: Boolean?,
    val reason: String?
)

enum class OfflineSyncDisposition { SYNCED, AUTH_REJECTED, FORBIDDEN, CONFLICT, RATE_LIMITED, RETRYABLE_FAILURE, NETWORK_FAILURE, NO_PENDING_ANSWERS }
data class OfflineSyncOutcome(val disposition: OfflineSyncDisposition, val result: OfflineSyncResult? = null)

interface ISyncClient {
    @Throws(OfflineTransportException::class)
    fun sync(session: OfflineSession, request: OfflineSyncRequest): OfflineSyncResult
}

interface IOfflinePackageClient {
    @Throws(OfflineTransportException::class)
    fun issueEntitlement(session: OfflineSession): String

    @Throws(OfflineTransportException::class)
    fun download(session: OfflineSession, entitlementToken: String, request: OfflinePackageRequest, devicePublicKeySpkiBase64: String): OfflinePackageEnvelope

    /**
     * Offline completion follow-up — the PROGRESS-aware download: same contract as
     * [download], plus a percent callback (0..100) fed from the response's
     * Content-Length when the server reports one. Implementations that predate the
     * surface keep the abstract [download] path (the default ignores progress) —
     * additive, so every existing fake keeps compiling and honest.
     */
    @Throws(OfflineTransportException::class)
    fun downloadWithProgress(
        session: OfflineSession,
        entitlementToken: String,
        request: OfflinePackageRequest,
        devicePublicKeySpkiBase64: String,
        onProgress: (Int) -> Unit
    ): OfflinePackageEnvelope = download(session, entitlementToken, request, devicePublicKeySpkiBase64)

    /**
     * contentVersion 3 (2026-12) — the offline PRACTICE package download
     * (subject-only). Implementations that predate the practice surface keep
     * the abstract download path (the default fails closed) — additive, so
     * every existing fake keeps compiling and honest.
     */
    @Throws(OfflineTransportException::class)
    fun downloadPracticeWithProgress(
        session: OfflineSession,
        entitlementToken: String,
        subjectId: UUID,
        devicePublicKeySpkiBase64: String,
        onProgress: (Int) -> Unit
    ): OfflinePackageEnvelope = throw OfflineTransportException(message = "Practice packages are not supported by this client")

    /**
     * Offline practice-history sync (never the legacy offline/sync path — the
     * practice contract isolates records from every official exam surface).
     */
    @Throws(OfflineTransportException::class)
    fun syncPractice(
        session: OfflineSession,
        packageId: UUID,
        answers: List<OfflineAnswer>
    ): OfflinePracticeSyncResult = throw OfflineTransportException(message = "Practice sync is not supported by this client")
}

class OfflineTransportException(val statusCode: Int? = null, message: String, cause: Throwable? = null) : Exception(message, cause)

fun interface OfflinePackageStatusApi {
    @Throws(Exception::class)
    fun getStatus(packageId: UUID, installationId: String): OfflinePackageStatus
}
