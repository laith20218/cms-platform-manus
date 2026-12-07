package com.cms.student.security

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.UUID

/**
 * F4 (2026-12) — the offline answer sync-flow contract, JVM-only:
 *
 *  - STORE (latest-wins / acknowledgment): a re-capture of the same pending
 *    attempt REPLACES its draft (never a duplicate); acknowledgeAnswers removes
 *    ONLY the explicitly accepted answers — a rejected/ambiguous one stays
 *    pending + retryable;
 *  - SYNC FLOW: a network failure keeps EVERYTHING pending (the answers were
 *    persisted before the request); a PARTIAL acknowledgment removes only the
 *    accepted answers; a retry redelivers the rejected remainder under the SAME
 *    attempt key; an intentional RETAKE after a full acknowledgment is a NEW
 *    attempt identity (a second pending answer, a second delivery);
 *  - DELIVERY SHAPE: every pending answer rides the sync request with its
 *    per-type payload + its stable attempt key ("$localAttemptId:$questionId").
 */
class OfflineAnswerSyncFlowTest {
    private val now = Instant.now()
    private val userId = UUID.fromString("11111111-1111-1111-1111-111111111111")
    private val subjectId = UUID.fromString("22222222-2222-4222-8222-222222222222")
    private val questionId = UUID.fromString("33333333-3333-4333-3333-333333333333")
    private val questionIdB = UUID.fromString("99999999-9999-4999-8999-999999999999")
    private val optionId = UUID.fromString("44444444-4444-4444-4444-444444444444")
    private val optionIdB = UUID.fromString("66666666-6666-4666-8666-666666666666")
    private val optionIdC = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")
    private val promptId = UUID.fromString("77777777-7777-4777-8777-777777777777")
    private val targetId = UUID.fromString("88888888-8888-4888-8888-888888888888")
    private val packageId = UUID.fromString("55555555-5555-5555-5555-555555555555")
    private val session = OfflineSession(userId, "test-access-token", "installation-a")

    // ------------------------------------------------------------------
    // Pure store semantics — OfflineAnswerListOps
    // ------------------------------------------------------------------

    @Test
    fun `merge replaces the unsynced draft under the same attempt key and never duplicates`() {
        val first = answer(questionId, selectedOptionId = optionId)
        val edited = first.copy(selectedOptionId = optionIdB, durationSeconds = 99)

        val merged = OfflineAnswerListOps.mergeAnswerDraft(listOf(first), edited)

        assertEquals(1, merged.size)
        assertEquals(optionIdB, merged.single().selectedOptionId)
        assertEquals(99, merged.single().durationSeconds)
        // The attempt identity is stable across the edit — the redelivered key is the same.
        assertEquals(first.effectiveAttemptKey, merged.single().effectiveAttemptKey)
    }

    @Test
    fun `merge appends a fresh attempt and never replaces a synced answer`() {
        val synced = answer(questionId, selectedOptionId = optionId, synced = true)
        val retake = answer(questionId, selectedOptionId = optionIdB)

        val merged = OfflineAnswerListOps.mergeAnswerDraft(listOf(synced), retake)

        assertEquals(2, merged.size) // a NEW attempt identity appends…
        assertTrue(merged[0].synced) // …and the acknowledged one is never replaced.
        assertFalse(merged[0].effectiveAttemptKey == merged[1].effectiveAttemptKey)
    }

    @Test
    fun `removeAcknowledged removes only the accepted answers and keeps the rejected`() {
        val a = answer(questionId, selectedOptionId = optionId)
        val b = answer(questionIdB, selectedOptionId = optionIdB)

        val remaining = OfflineAnswerListOps.removeAcknowledged(listOf(a, b), listOf(a))

        assertEquals(listOf(b), remaining)
    }

    // ------------------------------------------------------------------
    // Coordinator capture — latest-wins through the real store seam
    // ------------------------------------------------------------------

    @Test
    fun `capturing an edited answer keeps ONE pending draft with the final payload`() {
        val fixture = Fixture(active = true)
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))
        assertNotNull(fixture.coordinator.openOnline(session, packageId, subjectId))

        assertTrue(fixture.coordinator.captureStructuredAnswer(session, packageId, questionId, 10, singleOptionId = optionId))
        assertTrue(fixture.coordinator.captureStructuredAnswer(session, packageId, questionId, 25, singleOptionId = optionIdB))

        val pending = fixture.store.pendingAnswers(packageId, userId, session.installationId)
        assertEquals(1, pending.size)
        assertEquals(optionIdB, pending.single().selectedOptionId)
    }

    @Test
    fun `structured captures persist every per-type payload`() {
        val fixture = Fixture(active = true)
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))
        assertNotNull(fixture.coordinator.openOnline(session, packageId, subjectId))

        assertTrue(fixture.coordinator.captureStructuredAnswer(session, packageId, questionId, 10, selectedOptionIds = listOf(optionId, optionIdB)))
        assertTrue(fixture.coordinator.captureStructuredAnswer(session, packageId, questionIdB, 10, matchingPairs = listOf(OfflineAnswerPair(promptId, targetId))))
        assertTrue(fixture.coordinator.captureStructuredAnswer(session, packageId, questionIdB, 20, essayText = "نص التحرير"))

        val byQuestion = fixture.store.pendingAnswers(packageId, userId, session.installationId).associateBy { it.questionId }
        assertEquals(listOf(optionId, optionIdB), byQuestion[questionId]!!.selectedOptionIds)
        // The وصل edit REPLACED the pairs draft with the essay draft under the same attempt.
        assertEquals("نص التحرير", byQuestion[questionIdB]!!.essayText)
        assertEquals(null, byQuestion[questionIdB]!!.matchingPairs)
    }

    // ------------------------------------------------------------------
    // Sync flow — network loss / partial ack / retry / retake
    // ------------------------------------------------------------------

    @Test
    fun `a network failure keeps every pending answer`() {
        val fixture = Fixture(active = true)
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))
        assertNotNull(fixture.coordinator.openOnline(session, packageId, subjectId))
        fixture.coordinator.captureStructuredAnswer(session, packageId, questionId, 10, singleOptionId = optionId)
        fixture.coordinator.captureStructuredAnswer(session, packageId, questionIdB, 10, essayText = "نص")
        fixture.syncFailure = true

        val outcome = fixture.coordinator.sync(session, packageId)

        assertEquals(OfflineSyncDisposition.NETWORK_FAILURE, outcome.disposition)
        assertEquals(2, fixture.store.pendingAnswers(packageId, userId, session.installationId).size)
    }

    @Test
    fun `a partial acknowledgment removes only the accepted answers`() {
        val fixture = Fixture(active = true)
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))
        assertNotNull(fixture.coordinator.openOnline(session, packageId, subjectId))
        fixture.coordinator.captureStructuredAnswer(session, packageId, questionId, 10, singleOptionId = optionId)
        fixture.coordinator.captureStructuredAnswer(session, packageId, questionIdB, 10, essayText = "نص")
        // The server accepts questionId but rejects questionIdB (e.g. the question was removed).
        fixture.syncResults = listOf(OfflineAnswerResult(questionId, true), OfflineAnswerResult(questionIdB, false, "السؤال غير موجود"))

        val outcome = fixture.coordinator.sync(session, packageId)

        assertEquals(OfflineSyncDisposition.SYNCED, outcome.disposition)
        val pending = fixture.store.pendingAnswers(packageId, userId, session.installationId)
        assertEquals(listOf(questionIdB), pending.map { it.questionId })
        assertEquals("نص", pending.single().essayText)
    }

    @Test
    fun `a retry after a partial acknowledgment delivers only the rejected remainder`() {
        val fixture = Fixture(active = true)
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))
        assertNotNull(fixture.coordinator.openOnline(session, packageId, subjectId))
        fixture.coordinator.captureStructuredAnswer(session, packageId, questionId, 10, singleOptionId = optionId)
        fixture.coordinator.captureStructuredAnswer(session, packageId, questionIdB, 10, essayText = "نص")
        fixture.syncResults = listOf(OfflineAnswerResult(questionId, true), OfflineAnswerResult(questionIdB, false, "مؤقت"))
        fixture.coordinator.sync(session, packageId)
        fixture.syncResults = listOf(OfflineAnswerResult(questionIdB, true))
        fixture.syncRequests.clear()

        val outcome = fixture.coordinator.sync(session, packageId)

        assertEquals(OfflineSyncDisposition.SYNCED, outcome.disposition)
        assertEquals(1, fixture.syncRequests.single().answers.size)
        assertEquals(questionIdB, fixture.syncRequests.single().answers.single().questionId)
        assertTrue(fixture.store.pendingAnswers(packageId, userId, session.installationId).isEmpty())
    }

    @Test
    fun `a rejected redelivery keeps its stable attempt key for idempotent retry`() {
        val fixture = Fixture(active = true)
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))
        assertNotNull(fixture.coordinator.openOnline(session, packageId, subjectId))
        fixture.coordinator.captureStructuredAnswer(session, packageId, questionId, 10, singleOptionId = optionId)
        fixture.syncResults = listOf(OfflineAnswerResult(questionId, false, "مؤقت"))
        fixture.coordinator.sync(session, packageId)
        val firstKey = fixture.syncRequests.single().answers.single().effectiveAttemptKey

        fixture.syncResults = listOf(OfflineAnswerResult(questionId, true))
        fixture.coordinator.sync(session, packageId)

        val secondDelivery = fixture.syncRequests[1].answers.single()
        assertEquals(firstKey, secondDelivery.effectiveAttemptKey)
        assertTrue(fixture.store.pendingAnswers(packageId, userId, session.installationId).isEmpty())
    }

    @Test
    fun `an intentional retake after a full acknowledgment is a second attempt`() {
        val fixture = Fixture(active = true)
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))
        assertNotNull(fixture.coordinator.openOnline(session, packageId, subjectId))
        fixture.coordinator.captureStructuredAnswer(session, packageId, questionId, 10, singleOptionId = optionId)
        fixture.syncResults = listOf(OfflineAnswerResult(questionId, true))
        fixture.coordinator.sync(session, packageId)
        assertTrue(fixture.store.pendingAnswers(packageId, userId, session.installationId).isEmpty())

        // The acknowledged attempt is gone — a re-answer starts a NEW attempt identity.
        fixture.coordinator.captureStructuredAnswer(session, packageId, questionId, 30, singleOptionId = optionIdB)
        val pending = fixture.store.pendingAnswers(packageId, userId, session.installationId)
        assertEquals(1, pending.size)
        val firstKey = fixture.syncRequests.single().answers.single().effectiveAttemptKey
        assertNotEquals(firstKey, pending.single().effectiveAttemptKey)
    }

    @Test
    fun `a pre-f4 server result without acks clears only when nothing failed`() {
        val fixture = Fixture(active = true)
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))
        assertNotNull(fixture.coordinator.openOnline(session, packageId, subjectId))
        fixture.coordinator.captureStructuredAnswer(session, packageId, questionId, 10, singleOptionId = optionId)
        // Legacy aggregate: one failure → nothing is acknowledged, everything stays pending.
        fixture.syncResults = null
        fixture.legacySyncResult = OfflineSyncResult(1, 0, 1, listOf("خطأ"))

        val outcome = fixture.coordinator.sync(session, packageId)

        assertEquals(OfflineSyncDisposition.SYNCED, outcome.disposition)
        assertEquals(1, fixture.store.pendingAnswers(packageId, userId, session.installationId).size)

        // Legacy aggregate all-success: everything is acknowledged (server-side idempotent).
        fixture.legacySyncResult = OfflineSyncResult(1, 1, 0, emptyList())
        fixture.coordinator.sync(session, packageId)
        assertTrue(fixture.store.pendingAnswers(packageId, userId, session.installationId).isEmpty())
    }

    @Test
    fun `every delivery carries the per-type payload and the attempt key`() {
        val fixture = Fixture(active = true)
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))
        assertNotNull(fixture.coordinator.openOnline(session, packageId, subjectId))
        fixture.coordinator.captureStructuredAnswer(session, packageId, questionId, 10, selectedOptionIds = listOf(optionId, optionIdB))
        fixture.coordinator.captureStructuredAnswer(session, packageId, questionIdB, 10, matchingPairs = listOf(OfflineAnswerPair(promptId, targetId)))

        fixture.coordinator.sync(session, packageId)

        val delivered = fixture.syncRequests.single().answers
        assertEquals(2, delivered.size)
        val setAnswer = delivered.first { it.questionId == questionId }
        assertEquals(listOf(optionId, optionIdB), setAnswer.selectedOptionIds)
        assertEquals("${setAnswer.localAttemptId}:$questionId", setAnswer.effectiveAttemptKey)
        val pairsAnswer = delivered.first { it.questionId == questionIdB }
        assertEquals(listOf(OfflineAnswerPair(promptId, targetId)), pairsAnswer.matchingPairs)
    }

    @Test
    fun `an uncertain trusted clock denies capture - fail closed, never a wall-clock stamp (F12)`() {
        // Pre-fix: capture stamped answeredAt with the RAW wall clock and the
        // store's expiry gate used it too — a rewound device clock kept accepting
        // answers past the trusted expiry and an unanchored clock never denied.
        val fixture = Fixture(active = true)
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))
        assertNotNull(fixture.coordinator.openOnline(session, packageId, subjectId))

        val uncertain = fixture.coordinatorWith(fixture.uncertainClock())
        assertFalse(
            "capture must fail closed while trusted time is uncertain",
            uncertain.captureStructuredAnswer(session, packageId, questionId, 10, singleOptionId = optionId)
        )
        assertTrue(
            "no answer may be persisted from a denied capture",
            fixture.store.pendingAnswers(packageId, userId, session.installationId).isEmpty()
        )
    }

    @Test
    fun `answeredAt is stamped from the trusted clock when the caller passes none (F4)`() {
        val fixture = Fixture(active = true)
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))
        assertNotNull(fixture.coordinator.openOnline(session, packageId, subjectId))

        // The coordinator stamps the TRUSTED now (this fixture's clock is anchored
        // at `now` with elapsed frozen at 0 → trustedNow == now), never raw wall.
        assertTrue(fixture.coordinator.captureStructuredAnswer(session, packageId, questionId, 10, singleOptionId = optionId))
        val persisted = fixture.store.pendingAnswers(packageId, userId, session.installationId).single()
        assertEquals(now, persisted.answeredAt)
    }

    // ------------------------------------------------------------------
    // W1a — the wire shape: orderedOptionIds reaches the sync request JSON
    // (regression for review finding C1: the hand-built per-answer body
    // silently dropped the new field)
    // ------------------------------------------------------------------

    @Test
    fun `the built sync request json carries orderedOptionIds in the submitted order (C1 regression)`() {
        val fixture = Fixture(active = true)
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))
        assertNotNull(fixture.coordinator.openOnline(session, packageId, subjectId))

        // A three-option arrangement in an order that is neither the payload order
        // nor its reverse — the wire array must be EXACTLY the submitted sequence.
        val studentOrder = listOf(optionIdC, optionId, optionIdB)
        assertTrue(fixture.coordinator.captureStructuredAnswer(session, packageId, questionId, 10, orderedOptionIds = studentOrder))
        fixture.coordinator.sync(session, packageId)

        // The C1 finding: HttpsOfflinePackageClient built each answer's JSON
        // field-by-field, so a new structured field that only the model carried
        // would never reach the server DTO. Assert the RAW wire JSON — parsed
        // back from the exact builder the client posts through.
        val delivered = fixture.syncRequests.single()
        assertEquals(listOf(questionId), delivered.answers.map { it.questionId })
        assertEquals(studentOrder, delivered.answers.single().orderedOptionIds)

        val body = buildOfflineSyncRequestBody(Gson(), delivered)
        assertEquals(packageId.toString(), body.get("packageId").asString)
        val answerJson = body.getAsJsonArray("answers").single().asJsonObject
        assertEquals(questionId.toString(), answerJson.get("questionId").asString)
        assertEquals(
            "the wire array preserves THE STUDENT'S ORDER verbatim",
            studentOrder.map(UUID::toString),
            answerJson.getAsJsonArray("orderedOptionIds").map { it.asString }
        )
    }

    @Test
    fun `the built sync request json keeps every existing per-type shape and omits orderedOptionIds when absent`() {
        val fixture = Fixture(active = true)
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))
        assertNotNull(fixture.coordinator.openOnline(session, packageId, subjectId))
        fixture.coordinator.captureStructuredAnswer(session, packageId, questionId, 10, singleOptionId = optionId)
        fixture.coordinator.captureStructuredAnswer(session, packageId, questionIdB, 10, essayText = "نص")
        fixture.coordinator.sync(session, packageId)

        val body = buildOfflineSyncRequestBody(Gson(), fixture.syncRequests.single())
        val answers = body.getAsJsonArray("answers").map { it.asJsonObject }
        assertEquals(2, answers.size)
        val single = answers.first { it.get("questionId").asString == questionId.toString() }
        assertEquals(optionId.toString(), single.get("selectedOptionId").asString)
        assertFalse(
            "an answer without an ordering payload OMITS the key (never an empty array)",
            single.has("orderedOptionIds")
        )
        val essay = answers.first { it.get("questionId").asString == questionIdB.toString() }
        assertEquals("نص", essay.get("essayText").asString)
        assertFalse(essay.has("orderedOptionIds"))
        // The shared per-answer envelope fields stay exactly as before.
        assertTrue(single.get("isCorrect").asBoolean.not())
        assertTrue(single.has("attemptKey"))
        assertTrue(single.has("durationSeconds"))
        assertTrue(single.has("answeredAt"))
    }

    // ------------------------------------------------------------------
    // Fixture — the coordinator graph over an honest store fake
    // ------------------------------------------------------------------

    private inner class Fixture(active: Boolean) {
        val store = HonestStore()
        val syncRequests = mutableListOf<OfflineSyncRequest>()
        var syncFailure = false
        var syncResults: List<OfflineAnswerResult>? = null
        var legacySyncResult: OfflineSyncResult? = null
        private val cache = CachedOfflineRevocationStatusProvider()
        /** F12 — the trusted clock anchored at this fixture's `now` (elapsed frozen). */
        private val trustedClock = TrustedClock(
            FakeTrustedClockAnchorStore(),
            wallClock = { now },
            elapsedRealtime = { 0L }
        ).apply { anchor(now) }
        private val envelope = OfflinePackageEnvelope(
            OfflinePackageManifest(packageId, userId, session.installationId, 2, listOf(subjectId), now.minusSeconds(10), now.plusSeconds(600), "nonce", "aad", "signature"),
            "ciphertext", "tag", "wrapped", "release"
        )
        private val client = object : IOfflinePackageClient, ISyncClient {
            override fun issueEntitlement(session: OfflineSession) = "entitlement"
            override fun download(session: OfflineSession, entitlementToken: String, request: OfflinePackageRequest, devicePublicKeySpkiBase64: String): OfflinePackageEnvelope = envelope
            override fun sync(session: OfflineSession, request: OfflineSyncRequest): OfflineSyncResult {
                if (syncFailure) throw OfflineTransportException(statusCode = null, message = "network unavailable")
                syncRequests += request
                return syncResults?.let { results ->
                    OfflineSyncResult(request.answers.size, results.count { it.accepted }, results.count { !it.accepted }, emptyList(), results)
                } ?: legacySyncResult ?: OfflineSyncResult(request.answers.size, request.answers.size, 0, emptyList())
            }
        }
        private val statusApi = OfflinePackageStatusApi { id, _ ->
            if (active) OfflinePackageStatus(id, "active", now.plusSeconds(600), null, now)
            else OfflinePackageStatus(id, "revoked", now.plusSeconds(600), now, now)
        }
        val coordinator = coordinatorWith(trustedClock)

        /** F12 (M1) tests: a second coordinator over the SAME graph but a different clock. */
        fun coordinatorWith(clock: TrustedClock): OfflineRuntimeCoordinator = OfflineRuntimeCoordinator(
            trustConfiguration = OfflineTrustConfiguration(true, "test-public-key", "test-alias"),
            verifier = IOfflinePackageDecryptor { _, _, _, _, _ -> questionsJson().toByteArray(StandardCharsets.UTF_8) },
            packageClient = client,
            syncClient = client,
            packageStore = store,
            revocationCache = cache,
            revocationRefresher = OfflineRevocationRefresher(statusApi, cache),
            trustedClock = clock,
            publicKeyProvider = { "test-device-public-key" }
        )

        /** F12 (M1): a clock that never anchored — trusted time is UNCERTAIN (null → fail closed). */
        fun uncertainClock(): TrustedClock = TrustedClock(
            FakeTrustedClockAnchorStore(),
            wallClock = { now },
            elapsedRealtime = { 0L }
        ) // no anchor: now() answers null

        /** Two indexed questions (Mcq + Essay) — the index is what recordAnswer validates. */
        private fun questionsJson() =
            """[{"id":"$questionId","text":"سؤال","type":"Mcq","difficulty":"Easy","tags":[],
                "options":[{"id":"$optionId","letter":"A","text":"خيار"},{"id":"$optionIdB","letter":"B","text":"خيار آخر"},{"id":"$optionIdC","letter":"C","text":"خيار ثالث"}],"images":[],"omittedImageCount":0},
               {"id":"$questionIdB","text":"مقال","type":"Essay","difficulty":"Easy","tags":[],
                "options":[],"images":[],"omittedImageCount":0}]"""
    }

    /**
     * The honest store fake — the SAME pure answer-list semantics as the
     * keystore-backed store (latest-wins merge, acknowledgment removal), so the
     * flow tests exercise the real dedup/ack contract end to end.
     */
    private class HonestStore : IOfflinePackageStore {
        private val records = mutableMapOf<UUID, StoredOfflinePackage>()

        override fun saveEnvelope(envelope: OfflinePackageEnvelope, userId: UUID, installationId: String) {
            records[envelope.manifest.packageId] = StoredOfflinePackage(1, envelope, RevocationStatus.UNKNOWN, null, emptyList())
        }

        override fun load(packageId: UUID, userId: UUID, installationId: String): StoredOfflinePackage? =
            records[packageId]?.takeIf {
                it.envelope.manifest.userId == userId && it.envelope.manifest.installationId == installationId
            }

        override fun listAll(userId: UUID, installationId: String): List<StoredOfflinePackage> =
            records.values.filter {
                it.envelope.manifest.userId == userId && it.envelope.manifest.installationId == installationId
            }

        override fun replaceQuestionIndex(packageId: UUID, questionIds: Collection<UUID>, userId: UUID, installationId: String) {
            val current = records[packageId] ?: return
            records[packageId] = current.copy(questionIds = questionIds.toList())
        }

        /** W3 (incomplete images) — mirrors the encrypted store's guards; the flow never parses plaintext itself. */
        override fun recordImageOmissionSummary(packageId: UUID, omittedImageCount: Int, userId: UUID, installationId: String) {
            val current = records[packageId]?.takeIf {
                it.envelope.manifest.userId == userId && it.envelope.manifest.installationId == installationId
            } ?: return
            records[packageId] = current.copy(omittedImageCount = omittedImageCount)
        }

        override fun recordAnswer(answer: OfflineAnswer, userId: UUID, installationId: String): Boolean {
            val current = records[answer.packageId] ?: return false
            if (current.envelope.manifest.userId != userId || current.envelope.manifest.installationId != installationId ||
                current.lastConfirmedStatus != RevocationStatus.ACTIVE || answer.questionId !in current.questionIds ||
                !current.envelope.manifest.expiresAt.isAfter(Instant.now())) return false
            records[answer.packageId] = current.copy(answers = OfflineAnswerListOps.mergeAnswerDraft(current.answers, answer))
            return true
        }

        override fun pendingAnswers(packageId: UUID, userId: UUID, installationId: String): List<OfflineAnswer> =
            load(packageId, userId, installationId)?.answers?.filterNot { it.synced } ?: emptyList()

        override fun markAnswersSynced(packageId: UUID, localAttemptIds: Collection<UUID>, userId: UUID, installationId: String) = Unit

        override fun acknowledgeAnswers(accepted: List<OfflineAnswer>, userId: UUID, installationId: String) {
            if (accepted.isEmpty()) return
            accepted.groupBy(OfflineAnswer::packageId).forEach { (packageId, acknowledged) ->
                val current = records[packageId]?.takeIf {
                    it.envelope.manifest.userId == userId && it.envelope.manifest.installationId == installationId
                } ?: return@forEach
                records[packageId] = current.copy(answers = OfflineAnswerListOps.removeAcknowledged(current.answers, acknowledged))
            }
        }

        override fun updateConfirmedStatus(packageId: UUID, status: RevocationStatus, confirmedAt: Instant?, userId: UUID, installationId: String) {
            val current = records[packageId] ?: return
            records[packageId] = current.copy(lastConfirmedStatus = status, lastConfirmedAt = confirmedAt)
        }

        override fun invalidate(packageId: UUID, userId: UUID, installationId: String) { records.remove(packageId) }
        override fun wipeAll() { records.clear() }
        override fun totalBytes(): Long = 0L
    }

    private fun answer(
        questionId: UUID,
        selectedOptionId: UUID? = null,
        synced: Boolean = false
    ): OfflineAnswer = if (selectedOptionId != null) {
        OfflineAnswer(
            localAttemptId = UUID.randomUUID(),
            packageId = packageId,
            questionId = questionId,
            selectedOptionId = selectedOptionId,
            answeredAt = now,
            durationSeconds = 12,
            installationId = session.installationId,
            synced = synced
        )
    } else {
        OfflineAnswer(
            localAttemptId = UUID.randomUUID(),
            packageId = packageId,
            questionId = questionId,
            selectedOptionId = null,
            answeredAt = now,
            durationSeconds = 12,
            installationId = session.installationId,
            synced = synced,
            essayText = "مسودة"
        )
    }
}
