package com.cms.student.security

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.UUID

/**
 * W2 (revocation-confirm) — the pure-read decision surface a revocation
 * confirmation UI presents before ANY destructive action. [pendingAnswerCount]
 * is the number of UNSYNCED local answers still held in the encrypted record
 * (they are destroyed together with the record); [revoked] mirrors the
 * persisted server-confirmed status. A null answer from
 * [OfflineRuntimeCoordinator.revocationDecision] means "no stored record" —
 * nothing to confirm, nothing to delete.
 */
data class RevocationDecision(val packageId: UUID, val pendingAnswerCount: Int, val revoked: Boolean)

/**
 * Runtime dependency graph for the real Android Offline flow. Application code obtains this
 * coordinator from CmsApplication after an authenticated student session is available.
 */
class OfflineRuntimeCoordinator(
    private val trustConfiguration: OfflineTrustConfiguration,
    private val verifier: IOfflinePackageDecryptor?,
    private val packageClient: IOfflinePackageClient,
    private val syncClient: ISyncClient,
    private val packageStore: IOfflinePackageStore,
    private val revocationCache: CachedOfflineRevocationStatusProvider,
    private val revocationRefresher: OfflineRevocationRefresher,
    private val trustedClock: TrustedClock,
    private val publicKeyProvider: () -> String,
    /**
     * Offline follow-up (req. 17): the seam through which server-confirmed ADMIN
     * revocations are reported AFTER their package (and pending answers) were
     * deleted — the bridge surfaces them to the web panel as the clear message.
     * Default no-op keeps the coordinator JVM-testable in isolation.
     */
    private val onAdminRevocation: (AdminRevocationNotice) -> Unit = {}
) {
    private val gson = Gson()

    /**
     * F12 — trusted 'now' for every expiry/freshness decision, or null when the
     * server-anchored clock is UNCERTAIN (never anchored, or the device wall
     * clock contradicts the persisted anchor beyond the ±301 s tolerance).
     * Every caller DENIES on null — a device clock set backwards must never keep
     * an expired package open, and an unknown server time must never authorize
     * anything. The raw wall clock (`Instant.now()`) is never a fallback here.
     */
    private fun trustedNow(): Instant? = trustedClock.now()

    /**
     * Authenticated online download. A server-confirmed active status is required before the
     * package can be opened. Envelope persistence is encrypted and initially UNKNOWN.
     *
     * F2 (recon fix): a refresh that could not obtain a server verdict during the
     * download flow rethrows the transport failure (instead of a silent null) so the
     * caller can surface the honest network/auth code.
     *
     * F8 (recon fix): [subjectId] is nullable for EXAM-ONLY requests — the server
     * derives the subject from the (published) exam and validates it; the manifest
     * must then still carry a non-empty subject scope (fail-closed), while the
     * per-subject membership check only applies when the caller KNEW a subject.
     */
    fun download(session: OfflineSession, subjectId: UUID?, examId: UUID? = null): UUID? =
        download(session, subjectId, examId) { }

    /**
     * Offline completion follow-up — the progress-aware download: [onProgress]
     * receives the truthful integer percent (0..100) while the envelope streams
     * in, when the server reports a Content-Length. The percent is ONLY progress
     * reporting — verification, status confirmation and persistence semantics
     * are identical to the progressless path.
     */
    fun download(session: OfflineSession, subjectId: UUID?, examId: UUID?, onProgress: (Int) -> Unit): UUID? {
        val activeVerifier = enabledVerifierOrNull() ?: return null
        val entitlement = packageClient.issueEntitlement(session)
        val request = OfflinePackageRequest(subjectId, examId, UUID.randomUUID().toString())
        val envelope = packageClient.downloadWithProgress(session, entitlement, request, publicKeyProvider(), onProgress)
        // F12: the download interactions above just re-anchored the trusted
        // clock (production wires the anchor into every HTTPS response) — an
        // uncertain clock here fails the download closed.
        val now = trustedNow() ?: return null
        if (!manifestMatches(envelope.manifest, session, subjectId, now)) return null
        packageStore.saveEnvelope(envelope, session.studentId, session.installationId)
        when (val refresh = refreshStatusInternal(session, envelope.manifest.packageId, now)) {
            is OfflineRevocationRefresher.Outcome.Confirmed -> if (!refresh.active) {
                packageStore.invalidate(envelope.manifest.packageId, session.studentId, session.installationId)
                return null
            }
            is OfflineRevocationRefresher.Outcome.Stale ->
                throwStaleDownload(envelope.manifest.packageId, session)
            is OfflineRevocationRefresher.Outcome.Unreachable -> {
                // No server verdict — the download cannot complete, but the failure
                // must surface honestly (network/auth), never as a silent rejection.
                packageStore.invalidate(envelope.manifest.packageId, session.studentId, session.installationId)
                throw OfflineTransportException(refresh.statusCode, message = "Offline package status could not be confirmed")
            }
        }
        // Ensures the verifier is part of the runtime path before returning a downloadable package.
        // W3 (incomplete images): the verification decrypt no longer DISCARDS the
        // plaintext — it goes through the SAME parse + validation as every open,
        // so the package-level omitted-image aggregate exists in the store
        // immediately after download (the listing never has to guess), and an
        // unparseable package fails the download closed instead of surfacing as
        // a "downloaded but unopenable" row.
        val verificationPlaintext = activeVerifier.decrypt(envelope, session.studentId, session.installationId, subjectId ?: envelope.manifest.allowedSubjects.first(), now)
        if (verificationPlaintext == null) {
            packageStore.invalidate(envelope.manifest.packageId, session.studentId, session.installationId)
            return null
        }
        try {
            if (parseAndPersistQuestions(verificationPlaintext, envelope.manifest.packageId, session, envelope.manifest.contentVersion) == null) {
                packageStore.invalidate(envelope.manifest.packageId, session.studentId, session.installationId)
                return null
            }
        } catch (_: Exception) {
            packageStore.invalidate(envelope.manifest.packageId, session.studentId, session.installationId)
            return null
        } finally {
            // Same plaintext zeroing discipline as decryptAndParse — the buffer
            // never outlives its scope, on every exit path.
            verificationPlaintext.fill(0)
        }
        return envelope.manifest.packageId
    }

    /**
     * contentVersion 3 — the offline PRACTICE package download (Owner decision
     * 2026-12, offline question-bank learning). The SAME download pipeline as
     * [download] — entitlement, progress-aware envelope fetch (the practice
     * endpoint), manifest binding, encrypted persistence, revocation refresh,
     * verification decrypt, parse + persisted summaries — with TWO deliberate
     * differences:
     *  1. the practice issuance is SUBJECT-ONLY (the offline practice bank is a
     *     subject-scoped revision surface — official exams stay online-only);
     *  2. the parse expects the typed v3 practice ENVELOPE (kind
     *     discriminator + questions carrying the offline answer key).
     * The synced answers of a practice package MUST ride the PRACTICE sync
     * endpoint ([HttpsOfflinePackageClient.syncPractice] — practice history
     * only), never the legacy offline/sync (exam records).
     */
    fun downloadPractice(session: OfflineSession, subjectId: UUID, onProgress: (Int) -> Unit = { }): UUID? {
        val activeVerifier = enabledVerifierOrNull() ?: return null
        val entitlement = packageClient.issueEntitlement(session)
        val envelope = packageClient.downloadPracticeWithProgress(session, entitlement, subjectId, publicKeyProvider(), onProgress)
        val now = trustedNow() ?: return null
        if (envelope.manifest.contentVersion != 3) return null
        if (!manifestMatches(envelope.manifest, session, subjectId, now)) return null
        packageStore.saveEnvelope(envelope, session.studentId, session.installationId)
        when (val refresh = refreshStatusInternal(session, envelope.manifest.packageId, now)) {
            is OfflineRevocationRefresher.Outcome.Confirmed -> if (!refresh.active) {
                packageStore.invalidate(envelope.manifest.packageId, session.studentId, session.installationId)
                return null
            }
            is OfflineRevocationRefresher.Outcome.Stale ->
                throwStaleDownload(envelope.manifest.packageId, session)
            is OfflineRevocationRefresher.Outcome.Unreachable -> {
                packageStore.invalidate(envelope.manifest.packageId, session.studentId, session.installationId)
                throw OfflineTransportException(refresh.statusCode, message = "Offline practice package status could not be confirmed")
            }
        }
        val verificationPlaintext = activeVerifier.decrypt(envelope, session.studentId, session.installationId, subjectId, now)
        if (verificationPlaintext == null) {
            packageStore.invalidate(envelope.manifest.packageId, session.studentId, session.installationId)
            return null
        }
        try {
            if (parseAndPersistQuestions(verificationPlaintext, envelope.manifest.packageId, session, envelope.manifest.contentVersion) == null) {
                packageStore.invalidate(envelope.manifest.packageId, session.studentId, session.installationId)
                return null
            }
        } catch (_: Exception) {
            packageStore.invalidate(envelope.manifest.packageId, session.studentId, session.installationId)
            return null
        } finally {
            verificationPlaintext.fill(0)
        }
        return envelope.manifest.packageId
    }

    /** F12 (integrated): a stale status confirmation also fails the download honestly. */
    private fun throwStaleDownload(packageId: UUID, session: OfflineSession): Nothing {
        packageStore.invalidate(packageId, session.studentId, session.installationId)
        throw OfflineTransportException(null, message = "Offline package status confirmation is stale")
    }

    /** Online package opening forces a fresh status confirmation before decrypting. */
    fun openOnline(session: OfflineSession, packageId: UUID, subjectId: UUID): List<OfflineQuestion>? {
        if (!refreshStatus(session, packageId)) return null
        return decryptAndParse(session, packageId, subjectId)
    }

    /**
     * Network-free continuation is deliberately narrower than initial opening: only a
     * package whose FIRST successful online acquisition/open left an explicitly ACTIVE
     * server confirmation can be opened. Offline rights are bound to the SERVER-ISSUED
     * manifest expiry embedded in the envelope (Owner decision 2026-11-23 — the former
     * 15-minute post-confirmation window is retired). Security tradeoff, accepted by
     * the Owner: a revocation issued while the device is offline takes effect at the
     * next online contact (openOnline / sync always force a fresh status check).
     * UNKNOWN, REVOKED, expired, mismatched, or stale packages are rejected.
     */
    fun continueOffline(session: OfflineSession, packageId: UUID, subjectId: UUID, now: Instant? = null): List<OfflineQuestion>? {
        // F12: explicit `now` (tests / deterministic callers) wins; otherwise
        // the TRUSTED clock — an uncertain clock denies continuation closed.
        val effectiveNow = now ?: trustedNow() ?: return null
        val stored = packageStore.load(packageId, session.studentId, session.installationId) ?: return null
        val confirmedAt = stored.lastConfirmedAt ?: return null
        if (
            stored.lastConfirmedStatus != RevocationStatus.ACTIVE ||
            !stored.envelope.manifest.expiresAt.isAfter(effectiveNow)
        ) return null
        revocationCache.applyConfirmedStatus(packageId, RevocationStatus.ACTIVE)
        return decryptAndParse(session, packageId, subjectId)
    }

    /** Captures a user-selected option only after the package and question index are validated. */
    fun captureAnswer(
        session: OfflineSession,
        packageId: UUID,
        questionId: UUID,
        selectedOptionId: UUID,
        durationSeconds: Int,
        /** F12 (L3): null → stamped with the TRUSTED clock at capture time (never raw wall). */
        answeredAt: Instant? = null
    ): Boolean {
        if (durationSeconds < 0) return false
        return captureStructuredAnswer(
            session, packageId, questionId, durationSeconds, answeredAt,
            singleOptionId = selectedOptionId
        )
    }

    /**
     * F4 — captures one STRUCTURED answer draft (single option / option-id SET /
     * matching pairs / essay text — exactly one shape per capture). LATEST-WINS: the
     * attempt identity of the question's current PENDING answer is REUSED, so a
     * re-answer of the same question replaces its draft under the SAME attemptKey
     * (the store merges on it); only a question with no pending draft (never
     * answered, or the previous attempt already acknowledged) generates a NEW
     * localAttemptId — an intentional retake with a fresh attempt identity.
     * On app death mid-sync nothing is lost: the draft is persisted (encrypted)
     * BEFORE any sync request, and only an explicit per-answer acknowledgment
     * removes it.
     *
     * W1a — the ORDERED shape: [orderedOptionIds] carries the student's exact
     * SEQUENCE of an Ordering answer. ORDER IS THE ANSWER, so the list is
     * preserved VERBATIM — it must NEVER be normalized (no `.distinct()`, no
     * sort) on this path; the SET parameter keeps its own distinct() because a
     * set genuinely has no order. Validation instead of normalization: null or
     * empty is treated as an absent shape, a duplicate id is a corrupt arrangement
     * and fails CLOSED (false, nothing persisted).
     */
    fun captureStructuredAnswer(
        session: OfflineSession,
        packageId: UUID,
        questionId: UUID,
        durationSeconds: Int,
        /** F12 (L3): null → stamped with the TRUSTED clock at capture time (never raw wall). */
        answeredAt: Instant? = null,
        singleOptionId: UUID? = null,
        selectedOptionIds: List<UUID>? = null,
        matchingPairs: List<OfflineAnswerPair>? = null,
        essayText: String? = null,
        orderedOptionIds: List<UUID>? = null
    ): Boolean {
        if (durationSeconds < 0) return false
        // W1a — validate (never normalize) the ordered sequence: a duplicate id is
        // an invalid arrangement (an arrangement is a permutation of the question's
        // options) and is rejected fail-closed; the sequence otherwise passes
        // through VERBATIM — the student's order is the answer.
        if (!orderedOptionIds.isNullOrEmpty() && orderedOptionIds.distinct().size != orderedOptionIds.size) return false
        // F12 remediation (M1/L3): capture consumes TRUSTED time. An uncertain
        // clock (never anchored, or the wall clock contradicting the persisted
        // anchor beyond ±301 s) DENIES capture — fail closed, never a wall-clock
        // stamp that the server would reject as future-dated or that a rewound
        // clock could sneak past the expiry window.
        val trustedNow = trustedClock.now() ?: return false
        val stampedAnsweredAt = answeredAt ?: trustedNow
        val cappedEssay = essayText?.trim()?.takeIf(String::isNotBlank)?.take(OfflineAnswerLimits.MAX_ESSAY_TEXT_LENGTH)
        val draft = OfflineAnswer(
            localAttemptId = pendingAttemptId(session, packageId, questionId),
            packageId = packageId,
            questionId = questionId,
            selectedOptionId = singleOptionId,
            answeredAt = stampedAnsweredAt,
            durationSeconds = durationSeconds,
            installationId = session.installationId,
            selectedOptionIds = selectedOptionIds?.takeIf { it.isNotEmpty() }?.distinct(),
            matchingPairs = matchingPairs?.takeIf { it.isNotEmpty() },
            essayText = cappedEssay,
            orderedOptionIds = orderedOptionIds?.takeIf { it.isNotEmpty() }
        )
        if (!draft.hasPayload()) return false
        return packageStore.recordAnswer(draft, session.studentId, session.installationId)
    }

    /** The stable attempt identity for the question's current PENDING answer, or a fresh retake id. */
    private fun pendingAttemptId(session: OfflineSession, packageId: UUID, questionId: UUID): UUID {
        val existing = runCatching {
            packageStore.pendingAnswers(packageId, session.studentId, session.installationId)
        }.getOrNull()
        return existing?.firstOrNull { it.questionId == questionId }?.localAttemptId ?: UUID.randomUUID()
    }

    /** Returns encrypted-store answers for Activity recreation; the caller receives no plaintext package key. */
    fun pendingAnswers(session: OfflineSession, packageId: UUID): List<OfflineAnswer> =
        packageStore.pendingAnswers(packageId, session.studentId, session.installationId)

    /**
     * contentVersion 3 — the offline PRACTICE sync (Owner decision 2026-12):
     * lands the package's pending answers in PRACTICE HISTORY ONLY through the
     * practice endpoint (never offline/sync — the two flows stay separate).
     *
     * Same honest semantics as [sync]: revocation/expiry re-checked first (a
     * failed refresh keeps everything pending), per-answer acknowledgments
     * (submission order) remove ONLY the accepted questions' pending rows —
     * a rejected answer (with its localized reason) stays pending + retryable;
     * a network failure changes nothing. Returns null when the trusted clock
     * is uncertain or no client supports the practice surface — honest no-op,
     * never a claim.
     */
    fun syncPractice(session: OfflineSession, packageId: UUID): OfflinePracticeSyncResult? {
        val now = trustedNow() ?: return null
        when (val refresh = refreshStatusInternal(session, packageId, now)) {
            is OfflineRevocationRefresher.Outcome.Confirmed -> if (!refresh.active) return null
            is OfflineRevocationRefresher.Outcome.Stale -> return null
            is OfflineRevocationRefresher.Outcome.Unreachable -> return null
        }
        val answers = packageStore.pendingAnswers(packageId, session.studentId, session.installationId)
        if (answers.isEmpty()) return null
        return try {
            val result = packageClient.syncPractice(session, packageId, answers)
            // Acknowledge ONLY the explicitly accepted questions' pending rows
            // (every stored attempt of the question — the server holds the
            // final answer; rejected questions stay pending + retryable).
            val acceptedQuestionIds = result.results
                .filter { it.accepted }
                .map { it.questionId }
                .toSet()
            if (acceptedQuestionIds.isNotEmpty()) {
                val acknowledged = answers.filter { it.questionId in acceptedQuestionIds }
                packageStore.acknowledgeAnswers(acknowledged, session.studentId, session.installationId)
            }
            result
        } catch (_: OfflineTransportException) {
            null
        }
    }

    /**
     * F4 — reliable acknowledgments: refreshes revocation first, delivers EVERY
     * pending answer with its per-type payload + attemptKey, then removes ONLY
     * the answers the server explicitly acknowledged (AnswerResults, submission
     * order). A network failure keeps everything pending; a partial
     * acknowledgment keeps the rejected answers retryable (a retry redelivers
     * them under the SAME attemptKey — the server acks idempotently).
     *
     * F2 (recon fix): the sync disposition is HONEST about WHY it could not run —
     * server-confirmed revocation/expiry -> FORBIDDEN; server-confirmed denial
     * (403) -> FORBIDDEN; rejected session (401) -> AUTH_REJECTED; no server
     * verdict (transport) -> NETWORK_FAILURE. Every non-SYNCED path PRESERVES
     * the encrypted pending answers — a failed sync never destroys or marks them.
     *
     * W2 (revocation-confirm): the FORBIDDEN answer for a server-confirmed
     * non-active package is unchanged, but the pending answers now SURVIVE the
     * refusal (see [refreshStatusInternal]) — the record stays until the student
     * explicitly confirms its destructive removal.
     */
    fun sync(session: OfflineSession, packageId: UUID, examSessionId: UUID? = null): OfflineSyncOutcome {
        // F12: trusted time only — an UNCERTAIN clock is an honest no-verdict:
        // answers stay pending and the retry re-anchors on the server response.
        val now = trustedNow() ?: return OfflineSyncOutcome(OfflineSyncDisposition.NETWORK_FAILURE)
        when (val refresh = refreshStatusInternal(session, packageId, now)) {
            is OfflineRevocationRefresher.Outcome.Confirmed -> if (!refresh.active) {
                return OfflineSyncOutcome(OfflineSyncDisposition.FORBIDDEN)
            }
            is OfflineRevocationRefresher.Outcome.Stale ->
                // A stale verdict is no verdict: keep every pending answer and retry.
                return OfflineSyncOutcome(OfflineSyncDisposition.NETWORK_FAILURE)
            is OfflineRevocationRefresher.Outcome.Unreachable -> when (refresh.statusCode) {
                401 -> return OfflineSyncOutcome(OfflineSyncDisposition.AUTH_REJECTED)
                403 -> return OfflineSyncOutcome(OfflineSyncDisposition.FORBIDDEN)
                null -> return OfflineSyncOutcome(OfflineSyncDisposition.NETWORK_FAILURE)
                else -> return OfflineSyncOutcome(OfflineSyncDisposition.RETRYABLE_FAILURE)
            }
        }
        val answers = packageStore.pendingAnswers(packageId, session.studentId, session.installationId)
        if (answers.isEmpty()) return OfflineSyncOutcome(OfflineSyncDisposition.NO_PENDING_ANSWERS)
        val idempotencyKey = stableSyncIdempotencyKey(packageId, answers)
        return try {
            val result = syncClient.sync(session, OfflineSyncRequest(packageId, examSessionId, idempotencyKey, answers))
            packageStore.acknowledgeAnswers(acceptedAnswers(answers, result), session.studentId, session.installationId)
            OfflineSyncOutcome(OfflineSyncDisposition.SYNCED, result)
        } catch (error: OfflineTransportException) {
            OfflineSyncOutcome(error.toSyncDisposition())
        }
    }

    /**
     * Maps the per-answer acknowledgments back onto the submitted answers. The F4
     * server returns one entry per answer IN SUBMISSION ORDER; an entry is honored
     * only when its questionId matches the answer at that position (defensive — a
     * mismatched or missing entry keeps the answer pending, never drops it
     * unacknowledged). A pre-F4 server sends no AnswerResults at all: fall back to
     * the legacy all-or-nothing contract (ack everything only when nothing failed —
     * redelivery of already-persisted answers is idempotent server-side).
     */
    internal fun acceptedAnswers(answers: List<OfflineAnswer>, result: OfflineSyncResult): List<OfflineAnswer> {
        val results = result.answerResults ?: return if (result.failedCount == 0) answers else emptyList()
        if (results.isEmpty()) return emptyList()
        return answers.filterIndexed { index, answer ->
            val acknowledgment = results.getOrNull(index)
            acknowledgment != null && acknowledgment.accepted && acknowledgment.questionId == answer.questionId
        }
    }

    /**
     * W2 (revocation-confirm) — the pure store read behind a revocation/deletion
     * confirmation UI: loads the stored record and counts its UNSYNCED answers.
     * No network, no state mutation, nothing logged (answer content never leaves
     * the store). Returns null when no record exists for this student/installation.
     */
    fun revocationDecision(session: OfflineSession, packageId: UUID): RevocationDecision? {
        val stored = runCatching { packageStore.load(packageId, session.studentId, session.installationId) }.getOrNull()
            ?: return null
        val pending = runCatching {
            packageStore.pendingAnswers(packageId, session.studentId, session.installationId)
        }.getOrDefault(emptyList())
        return RevocationDecision(
            packageId = packageId,
            pendingAnswerCount = pending.size,
            revoked = stored.lastConfirmedStatus == RevocationStatus.REVOKED
        )
    }

    /**
     * Returns false on a server-confirmed revocation. F2 (recon fix): the persisted
     * revocation state is only overwritten by SERVER-CONFIRMED verdicts — an
     * unreachable refresh never trashes a previously-confirmed ACTIVE package
     * (airplane mode must not destroy offline continuation). F12: trusted time
     * only — an UNCERTAIN clock (null) fails closed without touching persisted
     * state, and the raw wall clock is never consulted.
     *
     * W2 (revocation-confirm, Owner decision B): a server-confirmed revocation
     * now PRESERVES the stored record — envelope AND every unsynced answer —
     * when pending answers exist; only a record with NO pending answers is
     * invalidated immediately (see [refreshStatusInternal]). The student must
     * explicitly confirm before unsynced answers are ever deleted; dismissal,
     * timeout, app closure, backgrounding, network interruption, or process
     * death never confirms anything.
     */
    fun refreshStatus(session: OfflineSession, packageId: UUID, now: Instant? = null): Boolean {
        val effectiveNow = now ?: trustedNow() ?: return false
        val outcome = refreshStatusInternal(session, packageId, effectiveNow)
        return outcome is OfflineRevocationRefresher.Outcome.Confirmed && outcome.active
    }

    /**
     * The typed refresh engine shared by download/open/sync — see [refreshStatus].
     *
     * W2 (revocation-confirm, Owner decision B): on a server-CONFIRMED non-active
     * verdict the persisted status still flips to REVOKED (the record must never
     * look usable), but the DELETION is now conditional on unsynced answers:
     *  - NO pending answers → [IOfflinePackageStore.invalidate] runs immediately
     *    (exactly the pre-W2 behavior; an empty record is junk, and a fresh
     *    download lands here with no answers at all);
     *  - pending answers exist → the record (envelope + answers) SURVIVES until
     *    the student explicitly confirms the destructive removal through the
     *    packages bridge (`removeOfflinePackageConfirmed`). No silent deletion.
     */
    private fun refreshStatusInternal(session: OfflineSession, packageId: UUID, now: Instant): OfflineRevocationRefresher.Outcome {
        val outcome = revocationRefresher.refresh(packageId, session.installationId, now)
        when (outcome) {
            is OfflineRevocationRefresher.Outcome.Confirmed -> {
                val state = if (outcome.active) RevocationStatus.ACTIVE else RevocationStatus.REVOKED
                packageStore.updateConfirmedStatus(packageId, state, if (outcome.active) now else null, session.studentId, session.installationId)
                if (!outcome.active) {
                    val pending = runCatching {
                        packageStore.pendingAnswers(packageId, session.studentId, session.installationId)
                    }.getOrDefault(emptyList())
                    if (outcome.revocationSource == REVOCATION_SOURCE_ADMIN) {
                        // Offline follow-up (Owner decision, req. 17) — the explicit
                        // exception: a server-CONFIRMED administrator revocation deletes
                        // the package AND its pending answers IMMEDIATELY (no student
                        // confirmation), and the notice seam records why. ONLY this
                        // source takes the immediate path; "student" keeps the W2
                        // confirmation flow; unknown sources NEVER delete.
                        packageStore.invalidate(packageId, session.studentId, session.installationId)
                        onAdminRevocation(AdminRevocationNotice(packageId, pending.size, now))
                    } else if (pending.isEmpty()) {
                        // W2: only an answer-free record goes now — a record holding
                        // unsynced answers stays until the student confirms deletion.
                        packageStore.invalidate(packageId, session.studentId, session.installationId)
                    }
                }
            }
            is OfflineRevocationRefresher.Outcome.Stale -> {
                // F12 (integrated): the server answered but the verdict failed the
                // freshness window — degrade the persisted confirmation to UNKNOWN so
                // offline continuation fails closed, WITHOUT invalidating the envelope
                // (this is not a revocation; a fresh confirmation can re-activate it).
                packageStore.updateConfirmedStatus(packageId, RevocationStatus.UNKNOWN, null, session.studentId, session.installationId)
            }
            is OfflineRevocationRefresher.Outcome.Unreachable -> {
                // No server verdict (transport): keep the persisted confirmation untouched —
                // a transport failure must never look like (or cause) a revocation (F2).
            }
        }
        return outcome
    }

    private fun decryptAndParse(session: OfflineSession, packageId: UUID, subjectId: UUID): List<OfflineQuestion>? {
        val activeVerifier = enabledVerifierOrNull() ?: return null
        val stored = packageStore.load(packageId, session.studentId, session.installationId) ?: return null
        if (!supportedContentVersion(stored.envelope.manifest.contentVersion)) return null
        val plaintext = activeVerifier.decrypt(stored.envelope, session.studentId, session.installationId, subjectId, trustedNow() ?: return null) ?: return null
        try {
            return parseAndPersistQuestions(plaintext, packageId, session, stored.envelope.manifest.contentVersion)
        } catch (_: Exception) {
            return null
        } finally {
            plaintext.fill(0)
        }
    }

    /**
     * W3 (incomplete images) — the ONE parse step shared by [decryptAndParse]
     * (openOnline / continueOffline) and the download verification decrypt:
     * parses the plaintext into the frozen camelCase question list, applies the
     * SAME validation everywhere, and persists BOTH derived package summaries —
     * the question index (W2) and the package-level omitted-image aggregate
     * (`questions.sumOf { it.omittedImageCount }`, W3). The aggregate write is
     * idempotent latest-wins: every re-open re-parses the same envelope and
     * re-persists the same sum, so the incompleteness status survives app death
     * and offline reopens. Returns the parsed questions, or null on any
     * parse/validation failure. The CALLER owns the plaintext buffer and its
     * zeroing — this function never holds a reference to it.
     */
    private fun parseAndPersistQuestions(plaintext: ByteArray, packageId: UUID, session: OfflineSession): List<OfflineQuestion>? =
        parseAndPersistQuestions(plaintext, packageId, session, contentVersion = null)

    /**
     * contentVersion-aware parse (2026-12 practice packages): v3 payloads are a
     * typed ENVELOPE OBJECT `{kind, schemaVersion, …, questions:[…]}` — never
     * a bare array like v2. The v3 questions are the SAME student surface plus
     * lecture parity + the offline answer key (see [OfflineQuestion.answerKey]).
     * Both shapes write the SAME derived package summaries (question index +
     * omitted-image aggregate). A v3 envelope missing the practice
     * discriminator fails closed (never parsed as a guess).
     */
    private fun parseAndPersistQuestions(plaintext: ByteArray, packageId: UUID, session: OfflineSession, contentVersion: Int?): List<OfflineQuestion>? {
        val text = plaintext.toString(StandardCharsets.UTF_8)
        val questions: List<OfflineQuestion> = if (contentVersion == 3) {
            val envelope = runCatching {
                gson.fromJson(text, OfflinePracticeEnvelopeWire::class.java)
            }.getOrNull() ?: return null
            if (!envelope.hasSupportedSchema) return null
            envelope.questions ?: return null
        } else {
            gson.fromJson(text, object : TypeToken<List<OfflineQuestion>>() {}.type) ?: return null
        }
        if (!validQuestions(questions)) return null
        packageStore.replaceQuestionIndex(packageId, questions.map(OfflineQuestion::id), session.studentId, session.installationId)
        packageStore.recordImageOmissionSummary(
            packageId,
            questions.sumOf { it.omittedImageCount },
            session.studentId,
            session.installationId
        )
        return questions
    }

    private fun enabledVerifierOrNull(): IOfflinePackageDecryptor? =
        if (trustConfiguration.offlineEnabled) verifier else null

    private fun manifestMatches(manifest: OfflinePackageManifest, session: OfflineSession, subjectId: UUID?, now: Instant): Boolean =
        manifest.userId == session.studentId &&
            manifest.installationId == session.installationId &&
            supportedContentVersion(manifest.contentVersion) &&
            // F8: an exam-only request (caller-known subject == null) still requires a
            // server-derived, non-empty subject scope on the manifest; the strict
            // membership check stays for every caller that knew a subject.
            (if (subjectId == null) manifest.allowedSubjects.isNotEmpty() else subjectId in manifest.allowedSubjects) &&
            // F12: trusted time only — never the raw wall clock.
            manifest.expiresAt.isAfter(now)

    /** F3 — package content contract versions this build can parse: v1 legacy and v2 content-complete. */
    private fun supportedContentVersion(contentVersion: Int): Boolean =
        contentVersion in 1..MAX_SUPPORTED_CONTENT_VERSION

    /**
     * F3 — per-type validation. The old rule (every question needs options) wrongly
     * excluded option-less Matching and Essay questions. Now:
     *  - text non-blank ALWAYS;
     *  - Mcq/TrueFalse/MultipleSelect/Ordering/Clinical/ImageBased/Interactive (and any
     *    unknown/legacy type name, fail-closed) need at least two options with distinct
     *    ids and non-blank letter+text (as before, plus the >=2 floor);
     *  - Matching needs a matching payload with >=2 prompts and >=2 targets — options
     *    may be empty (targets are the answer surface);
     *  - Essay needs no options (free-text capture).
     */
    private fun validQuestions(questions: List<OfflineQuestion>): Boolean =
        questions.isNotEmpty() &&
            questions.map(OfflineQuestion::id).distinct().size == questions.size &&
            questions.all(::validQuestion)

    private fun validQuestion(question: OfflineQuestion): Boolean {
        if (question.text.isBlank()) return false
        return when (question.type) {
            OfflineQuestionTypes.MATCHING -> validMatchingPayload(question.matching)
            OfflineQuestionTypes.ESSAY -> true
            else -> validOptions(question.options)
        }
    }

    private fun validOptions(options: List<OfflineQuestionOption>): Boolean =
        options.size >= 2 &&
            options.map(OfflineQuestionOption::id).distinct().size == options.size &&
            options.all { it.letter.isNotBlank() && it.text.isNotBlank() }

    private fun validMatchingPayload(matching: OfflineMatchingPayload?): Boolean {
        if (matching == null) return false
        val prompts = matching.prompts.orEmpty()
        val targets = matching.targets.orEmpty()
        return prompts.size >= 2 &&
            targets.size >= 2 &&
            prompts.map(OfflineMatchingItem::id).distinct().size == prompts.size &&
            targets.map(OfflineMatchingItem::id).distinct().size == targets.size &&
            prompts.all { it.text.isNotBlank() } &&
            targets.all { it.text.isNotBlank() }
    }

    private fun stableSyncIdempotencyKey(packageId: UUID, answers: List<OfflineAnswer>): String {
        val material = buildString {
            append(packageId)
            answers.sortedBy { it.localAttemptId.toString() }.forEach { append(':').append(it.localAttemptId) }
        }
        return UUID.nameUUIDFromBytes(material.toByteArray(StandardCharsets.UTF_8)).toString()
    }

    private fun OfflineTransportException.toSyncDisposition(): OfflineSyncDisposition = when (statusCode) {
        401 -> OfflineSyncDisposition.AUTH_REJECTED
        403 -> OfflineSyncDisposition.FORBIDDEN
        409 -> OfflineSyncDisposition.CONFLICT
        429 -> OfflineSyncDisposition.RATE_LIMITED
        null -> OfflineSyncDisposition.NETWORK_FAILURE
        else -> OfflineSyncDisposition.RETRYABLE_FAILURE
    }

    companion object {
        /**
         * F3 — the highest offline package content contract this build understands.
         * contentVersion 1 = the legacy six-field payload, 2 = the content-complete
         * payload (rich text, explanations, matching, inlined images). A manifest
         * carrying a NEWER version fails closed at download AND at open: this build
         * cannot parse its questions, and the exam surfaces report the honest
         * `unsupported_version` outcome instead of a decrypt/parse denial.
         */
        const val MAX_SUPPORTED_CONTENT_VERSION = 3
    }
}


// ===== Offline follow-up (req. 17) =====

/** The only revocation-source value that authorizes immediate deletion. */
const val REVOCATION_SOURCE_ADMIN = "admin"

/** One server-confirmed ADMIN revocation the coordinator acted on (package + answers deleted). */
data class AdminRevocationNotice(
    val packageId: UUID,
    val removedPendingAnswers: Int,
    val occurredAt: Instant = Instant.now()
)
