package com.cms.student.security

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.UUID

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
    private val publicKeyProvider: () -> String
) {
    private val gson = Gson()

    /**
     * Authenticated online download. A server-confirmed active status is required before the
     * package can be opened. Envelope persistence is encrypted and initially UNKNOWN.
     */
    fun download(session: OfflineSession, subjectId: UUID, examId: UUID? = null): UUID? {
        val activeVerifier = enabledVerifierOrNull() ?: return null
        val entitlement = packageClient.issueEntitlement(session)
        val request = OfflinePackageRequest(subjectId, examId, UUID.randomUUID().toString())
        val envelope = packageClient.download(session, entitlement, request, publicKeyProvider())
        if (!manifestMatches(envelope.manifest, session, subjectId)) return null
        packageStore.saveEnvelope(envelope, session.studentId, session.installationId)
        if (!refreshStatus(session, envelope.manifest.packageId)) return null
        // Ensures the verifier is part of the runtime path before returning a downloadable package.
        if (activeVerifier.decrypt(envelope, session.studentId, session.installationId, subjectId, Instant.now()) == null) {
            packageStore.invalidate(envelope.manifest.packageId, session.studentId, session.installationId)
            return null
        }
        return envelope.manifest.packageId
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
    fun continueOffline(session: OfflineSession, packageId: UUID, subjectId: UUID, now: Instant = Instant.now()): List<OfflineQuestion>? {
        val stored = packageStore.load(packageId, session.studentId, session.installationId) ?: return null
        val confirmedAt = stored.lastConfirmedAt ?: return null
        if (
            stored.lastConfirmedStatus != RevocationStatus.ACTIVE ||
            !stored.envelope.manifest.expiresAt.isAfter(now)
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
        answeredAt: Instant = Instant.now()
    ): Boolean {
        if (durationSeconds < 0) return false
        return packageStore.recordAnswer(
            OfflineAnswer(
                localAttemptId = UUID.randomUUID(),
                packageId = packageId,
                questionId = questionId,
                selectedOptionId = selectedOptionId,
                answeredAt = answeredAt,
                durationSeconds = durationSeconds,
                installationId = session.installationId
            ),
            session.studentId,
            session.installationId
        )
    }

    /** Returns encrypted-store answers for Activity recreation; the caller receives no plaintext package key. */
    fun pendingAnswers(session: OfflineSession, packageId: UUID): List<OfflineAnswer> =
        packageStore.pendingAnswers(packageId, session.studentId, session.installationId)

    /** Refreshes revocation before any online sync and uses a stable per-batch idempotency key. */
    fun sync(session: OfflineSession, packageId: UUID, examSessionId: UUID? = null): OfflineSyncOutcome {
        if (!refreshStatus(session, packageId)) return OfflineSyncOutcome(OfflineSyncDisposition.FORBIDDEN)
        val answers = packageStore.pendingAnswers(packageId, session.studentId, session.installationId)
        if (answers.isEmpty()) return OfflineSyncOutcome(OfflineSyncDisposition.NO_PENDING_ANSWERS)
        val idempotencyKey = stableSyncIdempotencyKey(packageId, answers)
        return try {
            val result = syncClient.sync(session, OfflineSyncRequest(packageId, examSessionId, idempotencyKey, answers))
            packageStore.markAnswersSynced(packageId, answers.map(OfflineAnswer::localAttemptId), session.studentId, session.installationId)
            OfflineSyncOutcome(OfflineSyncDisposition.SYNCED, result)
        } catch (error: OfflineTransportException) {
            OfflineSyncOutcome(error.toSyncDisposition())
        }
    }

    /** Returns false and invalidates local envelope on revoke, expiry, mismatch, or transport error. */
    fun refreshStatus(session: OfflineSession, packageId: UUID, now: Instant = Instant.now()): Boolean {
        val active = revocationRefresher.refresh(packageId, session.installationId, now)
        val state = revocationCache.status(packageId)
        packageStore.updateConfirmedStatus(packageId, state, if (active) now else null, session.studentId, session.installationId)
        if (!active && state == RevocationStatus.REVOKED) packageStore.invalidate(packageId, session.studentId, session.installationId)
        return active
    }

    private fun decryptAndParse(session: OfflineSession, packageId: UUID, subjectId: UUID): List<OfflineQuestion>? {
        val activeVerifier = enabledVerifierOrNull() ?: return null
        val stored = packageStore.load(packageId, session.studentId, session.installationId) ?: return null
        if (!supportedContentVersion(stored.envelope.manifest.contentVersion)) return null
        val plaintext = activeVerifier.decrypt(stored.envelope, session.studentId, session.installationId, subjectId, Instant.now()) ?: return null
        try {
            val questions: List<OfflineQuestion> = gson.fromJson(
                plaintext.toString(StandardCharsets.UTF_8),
                object : TypeToken<List<OfflineQuestion>>() {}.type
            ) ?: return null
            if (!validQuestions(questions)) return null
            packageStore.replaceQuestionIndex(packageId, questions.map(OfflineQuestion::id), session.studentId, session.installationId)
            return questions
        } catch (_: Exception) {
            return null
        } finally {
            plaintext.fill(0)
        }
    }

    private fun enabledVerifierOrNull(): IOfflinePackageDecryptor? =
        if (trustConfiguration.offlineEnabled) verifier else null

    private fun manifestMatches(manifest: OfflinePackageManifest, session: OfflineSession, subjectId: UUID): Boolean =
        manifest.userId == session.studentId &&
            manifest.installationId == session.installationId &&
            supportedContentVersion(manifest.contentVersion) &&
            subjectId in manifest.allowedSubjects &&
            manifest.expiresAt.isAfter(Instant.now())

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
        const val MAX_SUPPORTED_CONTENT_VERSION = 2
    }
}
