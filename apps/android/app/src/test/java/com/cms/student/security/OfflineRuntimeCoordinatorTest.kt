package com.cms.student.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.UUID

/** JVM-only logic tests. Android Keystore/runtime proof remains the responsibility of instrumentation. */
class OfflineRuntimeCoordinatorTest {
    private val now = Instant.now()
    private val userId = UUID.fromString("11111111-1111-1111-1111-111111111111")
    private val subjectId = UUID.fromString("22222222-2222-2222-2222-222222222222")
    private val questionId = UUID.fromString("33333333-3333-3333-3333-333333333333")
    private val optionId = UUID.fromString("44444444-4444-4444-4444-444444444444")
    private val packageId = UUID.fromString("55555555-5555-5555-5555-555555555555")
    private val session = OfflineSession(userId, "test-access-token", "installation-a")

    @Test fun `active package opens, captures a bound answer, then syncs exactly one pending answer`() {
        val fixture = Fixture(active = true)
        val downloaded = fixture.coordinator.download(session, subjectId)
        assertEquals(packageId, downloaded)

        val questions = fixture.coordinator.openOnline(session, packageId, subjectId)
        assertNotNull(questions)
        assertEquals(questionId, questions!!.single().id)
        assertTrue(fixture.coordinator.captureAnswer(session, packageId, questionId, optionId, 12, now))
        assertEquals(1, fixture.store.pendingAnswers(packageId, userId, session.installationId).size)

        val outcome = fixture.coordinator.sync(session, packageId)
        assertEquals(OfflineSyncDisposition.SYNCED, outcome.disposition)
        assertEquals(1, fixture.syncRequests.size)
        assertEquals(1, fixture.syncRequests.single().answers.size)
        assertTrue(fixture.store.pendingAnswers(packageId, userId, session.installationId).isEmpty())
    }

    @Test fun `network failure preserves the confirmed package, pending answers and answers network_failure`() {
        val fixture = Fixture(active = true)
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))
        assertNotNull(fixture.coordinator.openOnline(session, packageId, subjectId))
        assertTrue(fixture.coordinator.captureAnswer(session, packageId, questionId, optionId, 12, now))
        fixture.statusFailure = true // airplane mode: no server verdict obtainable

        // F2: the sync attempt reports the honest NETWORK failure — never 'revoked/forbidden'.
        assertEquals(OfflineSyncDisposition.NETWORK_FAILURE, fixture.coordinator.sync(session, packageId).disposition)
        assertTrue("the sync client must not be reached without a server verdict", fixture.syncRequests.isEmpty())
        // F2: pending answers survive the failed attempt untouched.
        assertEquals(1, fixture.store.pendingAnswers(packageId, userId, session.installationId).size)
        assertNotNull("the envelope must survive a network failure", fixture.store.load(packageId, userId, session.installationId))
    }

    @Test fun `network failure no longer destroys offline continuation of a confirmed package`() {
        // F2 regression: the pre-fix code overwrote the persisted ACTIVE status with
        // UNKNOWN on every transport failure — airplane mode destroyed valid offline access.
        val fixture = Fixture(active = true)
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))
        assertNotNull(fixture.coordinator.openOnline(session, packageId, subjectId))
        fixture.statusFailure = true

        assertFalse("refresh without a server verdict is not a confirmation", fixture.coordinator.refreshStatus(session, packageId))
        assertNotNull(
            "offline continuation must survive an unreachable refresh (previously denied)",
            fixture.coordinator.continueOffline(session, packageId, subjectId, now.plusSeconds(1))
        )
    }

    @Test fun `a 401 status verdict answers auth_rejected and preserves answers`() {
        val fixture = Fixture(active = true)
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))
        assertNotNull(fixture.coordinator.openOnline(session, packageId, subjectId)) // populates the question index
        assertTrue(fixture.coordinator.captureAnswer(session, packageId, questionId, optionId, 9, now))
        fixture.statusRejectAuth = true // the server rejected the session — NOT a revocation

        assertEquals(OfflineSyncDisposition.AUTH_REJECTED, fixture.coordinator.sync(session, packageId).disposition)
        assertTrue(fixture.syncRequests.isEmpty())
        assertEquals(1, fixture.store.pendingAnswers(packageId, userId, session.installationId).size)
        assertNotNull(fixture.store.load(packageId, userId, session.installationId))
    }

    @Test fun `a server-confirmed revocation answers forbidden and invalidates the envelope`() {
        val fixture = Fixture(active = true)
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))
        assertNotNull(fixture.coordinator.openOnline(session, packageId, subjectId)) // populates the question index
        assertTrue(fixture.coordinator.captureAnswer(session, packageId, questionId, optionId, 9, now))
        fixture.active = false // the SERVER confirms the revocation

        assertEquals(OfflineSyncDisposition.FORBIDDEN, fixture.coordinator.sync(session, packageId).disposition)
        assertTrue(fixture.syncRequests.isEmpty())
        assertNull("a server-confirmed revocation invalidates the local envelope", fixture.store.load(packageId, userId, session.installationId))
    }

    @Test fun `a retry after connectivity restoration syncs the preserved answers`() {
        val fixture = Fixture(active = true)
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))
        assertNotNull(fixture.coordinator.openOnline(session, packageId, subjectId))
        assertTrue(fixture.coordinator.captureAnswer(session, packageId, questionId, optionId, 12, now))

        // Airplane mode …
        fixture.statusFailure = true
        assertEquals(OfflineSyncDisposition.NETWORK_FAILURE, fixture.coordinator.sync(session, packageId).disposition)

        // … connectivity restored: the SAME pending answers sync on the retry.
        fixture.statusFailure = false
        assertEquals(OfflineSyncDisposition.SYNCED, fixture.coordinator.sync(session, packageId).disposition)
        assertEquals(1, fixture.syncRequests.size)
        assertEquals(questionId, fixture.syncRequests.single().answers.single().questionId)
        assertTrue(fixture.store.pendingAnswers(packageId, userId, session.installationId).isEmpty())
    }

    @Test fun `revoked response invalidates package and prevents opening or capture`() {
        val fixture = Fixture(active = true)
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))
        fixture.active = false

        assertFalse(fixture.coordinator.refreshStatus(session, packageId))
        assertNull(fixture.coordinator.openOnline(session, packageId, subjectId))
        assertFalse(fixture.coordinator.captureAnswer(session, packageId, questionId, optionId, 3, now))
    }

    @Test fun `disabled configuration never calls package client`() {
        val fixture = Fixture(active = true, enabled = false)
        assertNull(fixture.coordinator.download(session, subjectId))
        assertEquals(0, fixture.downloadCalls)
    }

    @Test fun `offline continuation is bound to the embedded server expiry, not a short window`() {
        // Five hours after the confirmation — far past the retired 15-minute gate;
        // the manifest stays valid for 7 days, mirroring the server's issued expiry.
        val longLived = Fixture(active = true, manifestValiditySeconds = 60L * 60L * 24L * 7L)
        assertEquals(packageId, longLived.coordinator.download(session, subjectId))
        val questions = longLived.coordinator.continueOffline(
            session, packageId, subjectId, now.plusSeconds(60L * 60L * 5L)
        )
        assertNotNull(questions)
        assertEquals(questionId, questions!!.single().id)
    }

    @Test fun `offline continuation refuses a package past its embedded expiry`() {
        val fixture = Fixture(active = true) // manifest expires 600 s after `now`
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))
        assertNull(fixture.coordinator.continueOffline(session, packageId, subjectId, now.plusSeconds(601)))
        // The confirmation timestamp alone never extends rights once the expiry passed.
        assertNull(fixture.coordinator.continueOffline(session, packageId, subjectId, now.plusSeconds(60L * 60L * 24L)))
    }

    private inner class Fixture(active: Boolean, enabled: Boolean = true, manifestValiditySeconds: Long = 600) {
        var active = active
        var statusFailure = false
        var statusRejectAuth = false
        var downloadCalls = 0
        val store = InMemoryStore()
        val syncRequests = mutableListOf<OfflineSyncRequest>()
        private val cache = CachedOfflineRevocationStatusProvider()
        private val envelope = envelope(validitySeconds = manifestValiditySeconds)
        private val client = object : IOfflinePackageClient, ISyncClient {
            override fun issueEntitlement(session: OfflineSession) = "entitlement"
            override fun download(session: OfflineSession, entitlementToken: String, request: OfflinePackageRequest, devicePublicKeySpkiBase64: String): OfflinePackageEnvelope {
                downloadCalls++
                return envelope
            }
            override fun sync(session: OfflineSession, request: OfflineSyncRequest): OfflineSyncResult {
                syncRequests += request
                return OfflineSyncResult(request.answers.size, request.answers.size, 0, emptyList())
            }
        }
        private val statusApi = OfflinePackageStatusApi { id, _ ->
            if (statusFailure) throw OfflineTransportException(message = "network unavailable")
            if (statusRejectAuth) throw OfflineTransportException(401, message = "unauthorized")
            OfflinePackageStatus(id, if (this.active) "active" else "revoked", now.plusSeconds(600), if (this.active) null else now, now)
        }
        private val decryptor = IOfflinePackageDecryptor { _, _, _, _, _ -> questionJson().toByteArray(StandardCharsets.UTF_8) }
        val coordinator = OfflineRuntimeCoordinator(
            trustConfiguration = OfflineTrustConfiguration(enabled, "test-public-key", "test-alias"),
            verifier = decryptor,
            packageClient = client,
            syncClient = client,
            packageStore = store,
            revocationCache = cache,
            revocationRefresher = OfflineRevocationRefresher(statusApi, cache),
            publicKeyProvider = { "test-device-public-key" }
        )
    }

    /** JVM fake of the encrypted store — binding-checked, question index kept inside the domain record (W2). */
    private class InMemoryStore : IOfflinePackageStore {
        private val records = mutableMapOf<UUID, StoredOfflinePackage>()
        override fun saveEnvelope(envelope: OfflinePackageEnvelope, userId: UUID, installationId: String) {
            records[envelope.manifest.packageId] = StoredOfflinePackage(1, envelope, RevocationStatus.UNKNOWN, null, emptyList())
        }
        override fun load(packageId: UUID, userId: UUID, installationId: String): StoredOfflinePackage? = records[packageId]?.takeIf {
            it.envelope.manifest.userId == userId && it.envelope.manifest.installationId == installationId
        }
        override fun listAll(userId: UUID, installationId: String): List<StoredOfflinePackage> =
            records.values.filter {
                it.envelope.manifest.userId == userId && it.envelope.manifest.installationId == installationId
            }.sortedByDescending { it.envelope.manifest.issuedAt }
        override fun replaceQuestionIndex(packageId: UUID, questionIds: Collection<UUID>, userId: UUID, installationId: String) {
            val current = records[packageId]?.takeIf {
                it.envelope.manifest.userId == userId && it.envelope.manifest.installationId == installationId
            } ?: return
            records[packageId] = current.copy(questionIds = questionIds.toSet().toList())
        }
        override fun recordAnswer(answer: OfflineAnswer, userId: UUID, installationId: String): Boolean {
            val current = records[answer.packageId] ?: return false
            if (current.envelope.manifest.userId != userId || current.envelope.manifest.installationId != installationId ||
                current.lastConfirmedStatus != RevocationStatus.ACTIVE || answer.questionId !in current.questionIds ||
                !current.envelope.manifest.expiresAt.isAfter(Instant.now())) return false
            records[answer.packageId] = current.copy(answers = current.answers + answer)
            return true
        }
        override fun pendingAnswers(packageId: UUID, userId: UUID, installationId: String): List<OfflineAnswer> =
            load(packageId, userId, installationId)?.answers?.filterNot { it.synced } ?: emptyList()
        override fun markAnswersSynced(packageId: UUID, localAttemptIds: Collection<UUID>, userId: UUID, installationId: String) {
            val current = records[packageId] ?: return
            val ids = localAttemptIds.toSet()
            records[packageId] = current.copy(answers = current.answers.map { if (it.localAttemptId in ids) it.copy(synced = true) else it })
        }
        override fun updateConfirmedStatus(packageId: UUID, status: RevocationStatus, confirmedAt: Instant?, userId: UUID, installationId: String) {
            val current = records[packageId] ?: return
            records[packageId] = current.copy(lastConfirmedStatus = status, lastConfirmedAt = confirmedAt)
        }
        override fun invalidate(packageId: UUID, userId: UUID, installationId: String) { records.remove(packageId) }

        /** Phase P: records the wipe for assertions; the fake never throws. */
        override fun wipeAll() {
            wipeAllCalls++
            records.clear()
        }

        var wipeAllCalls = 0
            private set
    }

    private fun envelope(validitySeconds: Long = 600) = OfflinePackageEnvelope(
        OfflinePackageManifest(packageId, userId, session.installationId, 1, listOf(subjectId), now.minusSeconds(10), now.plusSeconds(validitySeconds), "nonce", "aad", "signature"),
        "ciphertext", "tag", "wrapped", "receipt"
    )

    private fun questionJson() = """[{"id":"$questionId","text":"سؤال حقيقي من حزمة مفكوكة","type":"SingleChoice","difficulty":"Easy","tags":["phase45"],"options":[{"id":"$optionId","letter":"A","text":"خيار"}]}]"""
}
