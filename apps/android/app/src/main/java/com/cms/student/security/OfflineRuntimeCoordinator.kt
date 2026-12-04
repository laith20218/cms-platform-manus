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
     *
     * F2 (recon fix): a refresh that could not obtain a server verdict during the
     * download flow rethrows the transport failure (instead of a silent null) so the
     * caller can surface the honest network/auth code.
     */
    fun download(session: OfflineSession, subjectId: UUID, examId: UUID? = null): UUID? {
        val activeVerifier = enabledVerifierOrNull() ?: return null
        val entitlement = packageClient.issueEntitlement(session)
        val request = OfflinePackageRequest(subjectId, examId, UUID.randomUUID().toString())
        val envelope = packageClient.download(session, entitlement, request, publicKeyProvider())
        if (!manifestMatches(envelope.manifest, session, subjectId)) return null
        packageStore.saveEnvelope(envelope, session.studentId, session.installationId)
        when (val refresh = refreshStatusInternal(session, envelope.manifest.packageId)) {
            is OfflineRevocationRefresher.Outcome.Confirmed -> if (!refresh.active) {
                packageStore.invalidate(envelope.manifest.packageId, session.studentId, session.installationId)
                return null
            }
            is OfflineRevocationRefresher.Outcome.Unreachable -> {
                // No server verdict — the download cannot complete, but the failure
                // must surface honestly (network/auth), never as a silent rejection.
                packageStore.invalidate(envelope.manifest.packageId, session.studentId, session.installationId)
                throw OfflineTransportException(refresh.statusCode, message = "Offline package status could not be confirmed")
            }
        }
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

    /**
     * Refreshes revocation before any online sync and uses a stable per-batch idempotency key.
     *
     * F2 (recon fix): the sync disposition is HONEST about WHY it could not run —
     *  - server-confirmed revocation/expiry  -> FORBIDDEN (+ local invalidation);
     *  - server-confirmed package denial(403) -> FORBIDDEN;
     *  - rejected session (401)               -> AUTH_REJECTED;
     *  - no server verdict (transport)        -> NETWORK_FAILURE.
     * Every non-SYNCED path PRESERVES the encrypted pending answers — a failed
     * sync attempt never destroys or marks them.
     */
    fun sync(session: OfflineSession, packageId: UUID, examSessionId: UUID? = null): OfflineSyncOutcome {
        when (val refresh = refreshStatusInternal(session, packageId)) {
            is OfflineRevocationRefresher.Outcome.Confirmed -> if (!refresh.active) {
                return OfflineSyncOutcome(OfflineSyncDisposition.FORBIDDEN)
            }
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
            packageStore.markAnswersSynced(packageId, answers.map(OfflineAnswer::localAttemptId), session.studentId, session.installationId)
            OfflineSyncOutcome(OfflineSyncDisposition.SYNCED, result)
        } catch (error: OfflineTransportException) {
            OfflineSyncOutcome(error.toSyncDisposition())
        }
    }

    /**
     * Returns false and invalidates local envelope on a server-confirmed revocation.
     *
     * F2 (recon fix): the persisted revocation state is only overwritten by SERVER-CONFIRMED
     * verdicts. An unreachable refresh no longer trashes a previously-confirmed ACTIVE package
     * (the pre-fix code wrote UNKNOWN on every transport failure, which made airplane mode
     * destroy valid offline continuation). Invalidation still happens for server-confirmed
     * revocations.
     */
    fun refreshStatus(session: OfflineSession, packageId: UUID, now: Instant = Instant.now()): Boolean {
        val outcome = refreshStatusInternal(session, packageId, now)
        return outcome is OfflineRevocationRefresher.Outcome.Confirmed && outcome.active
    }

    /** The typed refresh engine shared by download/open/sync — see [refreshStatus]. */
    private fun refreshStatusInternal(session: OfflineSession, packageId: UUID, now: Instant = Instant.now()): OfflineRevocationRefresher.Outcome {
        val outcome = revocationRefresher.refresh(packageId, session.installationId, now)
        when (outcome) {
            is OfflineRevocationRefresher.Outcome.Confirmed -> {
                val state = if (outcome.active) RevocationStatus.ACTIVE else RevocationStatus.REVOKED
                packageStore.updateConfirmedStatus(packageId, state, if (outcome.active) now else null, session.studentId, session.installationId)
                if (!outcome.active) packageStore.invalidate(packageId, session.studentId, session.installationId)
            }
            is OfflineRevocationRefresher.Outcome.Unreachable -> {
                // No server verdict: keep the persisted confirmation untouched — a transport
                // failure must never look like (or cause) a revocation.
            }
        }
        return outcome
    }

    private fun decryptAndParse(session: OfflineSession, packageId: UUID, subjectId: UUID): List<OfflineQuestion>? {
        val activeVerifier = enabledVerifierOrNull() ?: return null
        val stored = packageStore.load(packageId, session.studentId, session.installationId) ?: return null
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
            manifest.contentVersion >= 1 &&
            subjectId in manifest.allowedSubjects &&
            manifest.expiresAt.isAfter(Instant.now())

    private fun validQuestions(questions: List<OfflineQuestion>): Boolean =
        questions.isNotEmpty() &&
            questions.map(OfflineQuestion::id).distinct().size == questions.size &&
            questions.all { question ->
                question.text.isNotBlank() &&
                    question.options.isNotEmpty() &&
                    question.options.map(OfflineQuestionOption::id).distinct().size == question.options.size &&
                    question.options.all { it.letter.isNotBlank() && it.text.isNotBlank() }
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
}
