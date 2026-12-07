package com.cms.student.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.UUID

/**
 * F12 (2026-12) — clock-skew-tolerant but FAIL-CLOSED offline expiry, through the
 * real coordinator seam:
 *
 *  - EXPIRY BOUNDARY: trusted time at exactly the manifest expiry denies; one
 *    second before allows;
 *  - TOLERANT: a restart whose device wall clock is skewed backwards WITHIN the
 *    ±301 s policy tolerance still re-derives trusted time and continues offline;
 *  - FAIL-CLOSED: a never-anchored clock (+ offline) denies; a restart whose wall
 *    clock jumped backward beyond the tolerance denies; a forward jump beyond the
 *    remaining validity denies; a stale status confirmation denies; a confirmed
 *    revocation denies.
 */
class OfflineClockSkewExpiryTest {
    private val now = Instant.parse("2026-12-15T10:00:00Z")
    private val userId = UUID.fromString("11111111-1111-1111-1111-111111111111")
    private val subjectId = UUID.fromString("22222222-2222-2222-2222-222222222222")
    private val questionId = UUID.fromString("33333333-3333-3333-3333-333333333333")
    private val optionId = UUID.fromString("44444444-4444-4444-4444-444444444444")
    private val optionIdB = UUID.fromString("66666666-6666-4666-8666-666666666666")
    private val packageId = UUID.fromString("55555555-5555-5555-5555-555555555555")
    private val session = OfflineSession(userId, "test-access-token", "installation-a")

    // ------------------------------------------------------------------
    // Offline continuation within validity — the tolerant path
    // ------------------------------------------------------------------

    @Test
    fun `offline continuation within validity works after a restart re-derivation`() {
        val fixture = Fixture(manifestValiditySeconds = 3600)
        // Process restart: elapsed resets, the honest wall advanced 30 minutes.
        val restarted = fixture.restart(wall = now.plusSeconds(30 * 60))
        val questions = restarted.continueOffline(session, packageId, subjectId)
        assertNotNull("A re-derived trusted time inside the window must continue offline", questions)
        assertEquals(questionId, questions!!.single().id)
    }

    @Test
    fun `a device wall clock skewed backwards within the 301 second tolerance still continues`() {
        val fixture = Fixture(manifestValiditySeconds = 3600)
        // Restart 301 s skewed backwards (NTP-grade): tolerated, NOT falsely denied.
        val skewed = fixture.restart(wall = now.minusSeconds(301))
        assertNotNull(skewed.continueOffline(session, packageId, subjectId))
    }

    // ------------------------------------------------------------------
    // Expiry boundary at exactly the trusted time
    // ------------------------------------------------------------------

    @Test
    fun `continuation at exactly the manifest expiry denies and one second before allows`() {
        val fixture = Fixture(manifestValiditySeconds = 600)

        // Trusted time re-derived one second before the expiry: allowed.
        val beforeExpiry = fixture.restart(wall = now.plusSeconds(599))
        assertNotNull(beforeExpiry.continueOffline(session, packageId, subjectId))

        // Trusted time exactly AT the expiry (wall delta = the whole window): denied.
        val atExpiry = fixture.restart(wall = now.plusSeconds(600))
        assertNull(atExpiry.continueOffline(session, packageId, subjectId))
    }

    // ------------------------------------------------------------------
    // Fail-closed — uncertain / jumped clock
    // ------------------------------------------------------------------

    @Test
    fun `a never-anchored clock offline denies continuation, open and refresh without any network call`() {
        val fixture = Fixture(manifestValiditySeconds = 3600, anchor = false)
        assertNull(fixture.coordinator.continueOffline(session, packageId, subjectId))
        assertNull(fixture.coordinator.openOnline(session, packageId, subjectId))
        assertFalse(fixture.coordinator.refreshStatus(session, packageId))
        assertEquals("An uncertain clock must deny before any network attempt", 0, fixture.statusCalls)
    }

    @Test
    fun `a restart whose wall clock jumped backward beyond the tolerance denies continuation`() {
        val fixture = Fixture(manifestValiditySeconds = 3600)
        // The package itself is valid + confirmed ACTIVE — but the device clock was
        // rewound an hour: uncertain → fail closed until a fresh server anchor.
        val rewound = fixture.restart(wall = now.minusSeconds(3600))
        assertNull(rewound.continueOffline(session, packageId, subjectId))
    }

    @Test
    fun `a forward jump beyond the remaining validity denies continuation`() {
        val fixture = Fixture(manifestValiditySeconds = 7 * 86_400) // the server's max issuance window
        // Wall jumped 8 days forward: the re-derived trusted time is beyond the
        // manifest expiry — fail closed exactly like a genuinely expired package.
        val jumped = fixture.restart(wall = now.plusSeconds(8 * 86_400))
        assertNull(jumped.continueOffline(session, packageId, subjectId))
    }

    // ------------------------------------------------------------------
    // Fail-closed — stale status / confirmed revocation (unchanged policy,
    // now evaluated against trusted time)
    // ------------------------------------------------------------------

    @Test
    fun `a status confirmation staler than the policy window denies continuation`() {
        val fixture = Fixture(manifestValiditySeconds = 3600)
        // A status response confirmed 301 s ago — beyond the 300 s freshness window.
        fixture.statusResponse = { id ->
            OfflinePackageStatus(id, "active", now.plusSeconds(3600), null, now.minusSeconds(301))
        }
        assertFalse(fixture.coordinator.refreshStatus(session, packageId))
        assertNull(fixture.coordinator.continueOffline(session, packageId, subjectId))
    }

    @Test
    fun `a confirmed revocation denies continuation and invalidates the stored envelope`() {
        val fixture = Fixture(manifestValiditySeconds = 3600)
        fixture.statusResponse = { id ->
            OfflinePackageStatus(id, "revoked", now.plusSeconds(3600), now, now)
        }
        assertFalse(fixture.coordinator.refreshStatus(session, packageId))
        assertNull("A revoked package must fail closed", fixture.coordinator.continueOffline(session, packageId, subjectId))
        assertNull("The stored envelope is invalidated, not merely rejected", fixture.store.load(packageId, userId, session.installationId))
    }

    // ------------------------------------------------------------------
    // Fixture — coordinator graph over a controllable trusted clock
    // ------------------------------------------------------------------

    private inner class Fixture(
        manifestValiditySeconds: Long,
        anchor: Boolean = true
    ) {
        val store = ClockSkewStore()
        val anchorStore = FakeTrustedClockAnchorStore()
        var wall = now
        var elapsed = 0L
        var statusCalls = 0
        var statusResponse: (UUID) -> OfflinePackageStatus = { id ->
            OfflinePackageStatus(id, "active", now.plusSeconds(manifestValiditySeconds), null, now)
        }
        private val trustedClock = TrustedClock(anchorStore, wallClock = { wall }, elapsedRealtime = { elapsed })
        private val envelope = OfflinePackageEnvelope(
            OfflinePackageManifest(
                packageId, userId, session.installationId, 1, listOf(subjectId),
                now.minusSeconds(10), now.plusSeconds(manifestValiditySeconds),
                "nonce", "aad", "signature"
            ),
            "ciphertext", "tag", "wrapped", "release"
        )
        private val client = object : IOfflinePackageClient, ISyncClient {
            override fun issueEntitlement(session: OfflineSession) = "entitlement"
            override fun download(session: OfflineSession, entitlementToken: String, request: OfflinePackageRequest, devicePublicKeySpkiBase64: String) = envelope
            override fun sync(session: OfflineSession, request: OfflineSyncRequest) = OfflineSyncResult(request.answers.size, request.answers.size, 0, emptyList())
        }
        private val statusApi = OfflinePackageStatusApi { id, _ ->
            statusCalls++
            statusResponse(id)
        }
        val coordinator = buildCoordinator(trustedClock)

        init {
            store.saveEnvelope(envelope, userId, session.installationId)
            store.updateConfirmedStatus(packageId, RevocationStatus.ACTIVE, now, userId, session.installationId)
            if (anchor) trustedClock.anchor(now)
        }

        /** A NEW process: fresh elapsed, the given wall reading, the SAME persisted anchor. */
        fun restart(wall: Instant): OfflineRuntimeCoordinator = buildCoordinator(
            TrustedClock(anchorStore, wallClock = { wall }, elapsedRealtime = { 0L })
        )

        private fun buildCoordinator(clock: TrustedClock): OfflineRuntimeCoordinator {
            val cache = CachedOfflineRevocationStatusProvider()
            return OfflineRuntimeCoordinator(
                trustConfiguration = OfflineTrustConfiguration(true, "test-public-key", "test-alias"),
                verifier = IOfflinePackageDecryptor { _, _, _, _, _ -> questionJson().toByteArray(StandardCharsets.UTF_8) },
                packageClient = client,
                syncClient = client,
                packageStore = store,
                revocationCache = cache,
                revocationRefresher = OfflineRevocationRefresher(statusApi, cache),
                trustedClock = clock,
                publicKeyProvider = { "test-device-public-key" }
            )
        }
    }

    /** Compact in-memory store fake — same binding checks as the JVM coordinator fixture. */
    private class ClockSkewStore : IOfflinePackageStore {
        private val records = mutableMapOf<UUID, StoredOfflinePackage>()
        override fun saveEnvelope(envelope: OfflinePackageEnvelope, userId: UUID, installationId: String) {
            records[envelope.manifest.packageId] = StoredOfflinePackage(1, envelope, RevocationStatus.UNKNOWN, null, emptyList())
        }
        override fun load(packageId: UUID, userId: UUID, installationId: String): StoredOfflinePackage? = records[packageId]?.takeIf {
            it.envelope.manifest.userId == userId && it.envelope.manifest.installationId == installationId
        }
        override fun listAll(userId: UUID, installationId: String): List<StoredOfflinePackage> =
            records.values.filter { it.envelope.manifest.userId == userId && it.envelope.manifest.installationId == installationId }
        override fun replaceQuestionIndex(packageId: UUID, questionIds: Collection<UUID>, userId: UUID, installationId: String) {
            val current = load(packageId, userId, installationId) ?: return
            records[packageId] = current.copy(questionIds = questionIds.toList())
        }
        /** W3 (incomplete images) — mirrors the encrypted store's guards; the skew fixture never parses plaintext. */
        override fun recordImageOmissionSummary(packageId: UUID, omittedImageCount: Int, userId: UUID, installationId: String) {
            val current = load(packageId, userId, installationId) ?: return
            records[packageId] = current.copy(omittedImageCount = omittedImageCount)
        }
        override fun recordAnswer(answer: OfflineAnswer, userId: UUID, installationId: String): Boolean {
            val current = load(answer.packageId, userId, installationId) ?: return false
            records[answer.packageId] = current.copy(answers = OfflineAnswerListOps.mergeAnswerDraft(current.answers, answer))
            return true
        }
        override fun pendingAnswers(packageId: UUID, userId: UUID, installationId: String): List<OfflineAnswer> =
            load(packageId, userId, installationId)?.answers?.filterNot { it.synced } ?: emptyList()
        override fun markAnswersSynced(packageId: UUID, localAttemptIds: Collection<UUID>, userId: UUID, installationId: String) = Unit
        override fun acknowledgeAnswers(accepted: List<OfflineAnswer>, userId: UUID, installationId: String) = Unit
        override fun updateConfirmedStatus(packageId: UUID, status: RevocationStatus, confirmedAt: Instant?, userId: UUID, installationId: String) {
            val current = records[packageId] ?: return
            records[packageId] = current.copy(lastConfirmedStatus = status, lastConfirmedAt = confirmedAt)
        }
        override fun invalidate(packageId: UUID, userId: UUID, installationId: String) { records.remove(packageId) }
        override fun wipeAll() { records.clear() }
        override fun totalBytes(): Long = 0L
    }

    private fun questionJson() =
        """[{"id":"$questionId","text":"سؤال حقيقي","type":"SingleChoice","difficulty":"Easy","tags":[],"options":[{"id":"$optionId","letter":"A","text":"خيار"},{"id":"$optionIdB","letter":"B","text":"خيار آخر"}]}]"""
}
