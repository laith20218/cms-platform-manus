package com.cms.student.bridge

import com.cms.student.security.OfflineAnswer
import com.cms.student.security.OfflineSession
import com.cms.student.security.OfflineTransportException
import com.cms.student.security.RevocationStatus
import com.cms.student.security.StoredOfflinePackage
import com.google.gson.JsonParser
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Executor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W2 (UX 3C) JVM tests for [OfflinePackageBridgeService] — pure fakes, no
 * Android types. The web-token path uses a REAL hand-built unsigned JWT
 * ("header.payload.sig", base64url payload) exactly like the student-web
 * session token the W1 CTA forwards; the facade/store fakes mirror the
 * coordinator contracts.
 */
class OfflinePackageBridgeServiceTest {

    private val userId = UUID.fromString("11111111-1111-1111-1111-111111111111")
    private val subjectId = UUID.fromString("22222222-2222-2222-2222-222222222222")
    private val otherSubjectId = UUID.fromString("33333333-3333-3333-3333-333333333333")
    private val packageId = UUID.fromString("55555555-5555-5555-5555-555555555555")
    private val examId = UUID.fromString("66666666-6666-6666-6666-666666666666")
    private val installation = "installation-a"
    private val now = Instant.parse("2026-12-01T12:00:00Z")

    // ------------------------------------------------------------------
    // Fakes
    // ------------------------------------------------------------------

    /** Binding-checked in-memory store; invalidations + wipes counted for remove/wipe assertions. */
    private class FakeStore(initial: List<StoredOfflinePackage> = emptyList()) : com.cms.student.security.IOfflinePackageStore {
        private val records = initial.associateBy { it.envelope.manifest.packageId }.toMutableMap()
        var invalidations = 0
        var wipeAllCalls = 0
            private set

        val size: Int get() = records.size

        private fun binding(record: StoredOfflinePackage, userId: UUID, installationId: String) =
            record.envelope.manifest.userId == userId && record.envelope.manifest.installationId == installationId

        override fun saveEnvelope(envelope: com.cms.student.security.OfflinePackageEnvelope, userId: UUID, installationId: String) {
            records[envelope.manifest.packageId] = StoredOfflinePackage(1, envelope, RevocationStatus.UNKNOWN, null, emptyList())
        }

        override fun load(packageId: UUID, userId: UUID, installationId: String): StoredOfflinePackage? =
            records[packageId]?.takeIf { binding(it, userId, installationId) }

        override fun listAll(userId: UUID, installationId: String): List<StoredOfflinePackage> =
            records.values.filter { binding(it, userId, installationId) }
                .sortedByDescending { it.envelope.manifest.issuedAt }

        override fun replaceQuestionIndex(packageId: UUID, questionIds: Collection<UUID>, userId: UUID, installationId: String) {
            val current = records[packageId]?.takeIf { binding(it, userId, installationId) } ?: return
            records[packageId] = current.copy(questionIds = questionIds.toList())
        }

        /** W3 — mirrors the encrypted store's guards; the packages surface itself never calls it. */
        override fun recordImageOmissionSummary(packageId: UUID, omittedImageCount: Int, userId: UUID, installationId: String) {
            val current = records[packageId]?.takeIf { binding(it, userId, installationId) } ?: return
            records[packageId] = current.copy(omittedImageCount = omittedImageCount)
        }

        override fun recordAnswer(answer: OfflineAnswer, userId: UUID, installationId: String): Boolean = false

        /** W2 revocation-confirm: real pending answers so the confirm gate is testable. */
        override fun pendingAnswers(packageId: UUID, userId: UUID, installationId: String): List<OfflineAnswer> =
            load(packageId, userId, installationId)?.answers?.filterNot { it.synced } ?: emptyList()

        override fun markAnswersSynced(packageId: UUID, localAttemptIds: Collection<UUID>, userId: UUID, installationId: String) = Unit

        /** F4 — the packages surface never acknowledges answers (no exam flow here). */
        override fun acknowledgeAnswers(accepted: List<OfflineAnswer>, userId: UUID, installationId: String) = Unit

        override fun updateConfirmedStatus(packageId: UUID, status: RevocationStatus, confirmedAt: Instant?, userId: UUID, installationId: String) {
            val current = records[packageId] ?: return
            records[packageId] = current.copy(lastConfirmedStatus = status, lastConfirmedAt = confirmedAt)
        }

        override fun invalidate(packageId: UUID, userId: UUID, installationId: String) {
            val record = records[packageId] ?: return
            if (binding(record, userId, installationId) && records.remove(packageId) != null) invalidations++
        }

        /** Phase P (containment): counted full wipe — mirrors the production
         *  EncryptedOfflinePackageStore contract (clears every record, never throws). */
        override fun wipeAll() {
            wipeAllCalls++
            records.clear()
        }
        override fun totalBytes(): Long = 0L
    }

    /** Facade that records every call; the outcome lambda fakes the coordinator result. */
    private class RecordingFacade(
        private val outcome: (OfflineSession, UUID?, UUID?) -> UUID?
    ) : AuthenticatedOfflineRuntimeFacade {
        val sessions = mutableListOf<OfflineSession>()
        val subjects = mutableListOf<UUID?>()
        val exams = mutableListOf<UUID?>()

        override fun download(session: OfflineSession, subjectId: UUID?, examId: UUID?): UUID? {
            sessions += session
            subjects += subjectId
            exams += examId
            return outcome(session, subjectId, examId)
        }
    }

    /** Executor that never runs anything — proves the fast path stays offline. */
    private class FrozenExecutor : Executor {
        val runnables = mutableListOf<Runnable>()
        override fun execute(command: Runnable) {
            runnables += command
        }
    }

    // ------------------------------------------------------------------
    // Fixtures
    // ------------------------------------------------------------------

    private fun envelope(
        pkgId: UUID = packageId,
        owner: UUID = userId,
        subjects: List<UUID> = listOf(subjectId),
        contentVersion: Int = 1,
        issuedAt: Instant = now.minusSeconds(60),
        expiresAt: Instant = now.plusSeconds(3600)
    ) = com.cms.student.security.OfflinePackageEnvelope(
        com.cms.student.security.OfflinePackageManifest(pkgId, owner, installation, contentVersion, subjects, issuedAt, expiresAt, "nonce", "aad", "signature"),
        "ciphertext", "tag", "wrapped", "release-token"
    )

    private fun storedPackage(
        pkgId: UUID = packageId,
        status: RevocationStatus = RevocationStatus.ACTIVE,
        expiresAt: Instant = now.plusSeconds(3600),
        questionIds: List<UUID> = emptyList(),
        answers: List<OfflineAnswer> = emptyList(),
        /** W3 — the persisted omitted-image aggregate; null (default) = legacy/not-yet-parsed record. */
        omittedImageCount: Int? = null,
        contentVersion: Int = 1
    ): StoredOfflinePackage = StoredOfflinePackage(
        version = 1,
        envelope = envelope(pkgId = pkgId, contentVersion = contentVersion, expiresAt = expiresAt),
        lastConfirmedStatus = status,
        lastConfirmedAt = now,
        answers = answers,
        questionIds = questionIds,
        omittedImageCount = omittedImageCount
    )

    /** A realistic unsynced answer for [storedPackage] fixtures. */
    private fun pendingAnswer(
        pkgId: UUID = packageId,
        questionId: UUID = UUID.fromString("77777777-7777-4777-8777-777777777777")
    ): OfflineAnswer = OfflineAnswer(
        localAttemptId = UUID.randomUUID(),
        packageId = pkgId,
        questionId = questionId,
        selectedOptionId = UUID.randomUUID(),
        answeredAt = now,
        durationSeconds = 12,
        installationId = installation,
        synced = false
    )

    /** Real unsigned JWT shape: base64url(header).base64url(payload).signature. */
    private fun webJwt(subject: String, expiresAtEpochSeconds: Long = 9_999_999_999L): String {
        val header = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"alg":"none"}""".toByteArray())
        val payload = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("""{"sub":"$subject","exp":$expiresAtEpochSeconds}""".toByteArray())
        return "$header.$payload.sig"
    }

    private fun service(
        runtime: () -> AuthenticatedOfflineRuntimeFacade? = { RecordingFacade { _, _, _ -> null } },
        store: FakeStore = FakeStore(),
        nativeSession: OfflineSession? = null,
        executor: Executor = Executor { it.run() },
        listMax: Int = 200,
        examLauncher: (String) -> Unit = {},
        practiceLauncher: ((String, String) -> Unit)? = null,
        combinedUsedBytes: () -> Long = { -1L },
        availableDiskBytes: () -> Long = { Long.MAX_VALUE },
        sharedQuota: com.cms.student.media.SharedQuotaLedger? = null,
        networkAvailable: () -> Boolean = { true }
    ): OfflinePackageBridgeService = OfflinePackageBridgeService(
        runtime = runtime,
        packageStore = store,
        sessionProvider = { nativeSession },
        installationId = { installation },
        executor = executor,
        clock = { now },
        examLauncher = examLauncher,
        practiceLauncher = practiceLauncher,
        packageListMax = listMax,
        combinedUsedBytes = combinedUsedBytes,
        availableDiskBytes = availableDiskBytes,
        networkAvailable = networkAvailable,
        sharedQuota = sharedQuota
    )

    private fun requestJson(subject: UUID, examId: UUID? = null, accessToken: String? = null): String {
        val fields = mutableListOf("\"subjectId\":\"$subject\"")
        examId?.let { fields += "\"examId\":\"$it\"" }
        accessToken?.let { fields += "\"accessToken\":\"$it\"" }
        return "{${fields.joinToString(",")}}"
    }

    /** The exam-only request shape the exam-page CTA sends (F8): examId, no subjectId. */
    private fun examOnlyRequestJson(examId: UUID, accessToken: String? = null): String {
        val fields = mutableListOf("\"examId\":\"$examId\"")
        accessToken?.let { fields += "\"accessToken\":\"$it\"" }
        return "{${fields.joinToString(",")}}"
    }

    // ------------------------------------------------------------------
    // Fail-closed gates
    // ------------------------------------------------------------------

    @Test
    fun `a disabled runtime denies downloads before any session or network work`() {
        val executor = FrozenExecutor()
        val service = service(runtime = { null }, executor = executor)
        assertEquals(
            OfflinePackageBridgeService.DENIED_DISABLED,
            service.downloadOfflinePackage(requestJson(subjectId))
        )
        assertTrue(executor.runnables.isEmpty())
    }

    @Test
    fun `practice download uses its dedicated facade and cannot enter through generic endpoint`() {
        var practiceSubject: UUID? = null
        var genericCalls = 0
        val facade = object : AuthenticatedOfflineRuntimeFacade {
            override fun download(session: OfflineSession, subjectId: UUID?, examId: UUID?): UUID? {
                genericCalls++
                return packageId
            }

            override fun downloadPractice(session: OfflineSession, subjectId: UUID, onProgress: (Int) -> Unit): UUID? {
                practiceSubject = subjectId
                return packageId
            }
        }
        val service = service(runtime = { facade }, nativeSession = OfflineSession(userId, "native-token", installation))
        val request = """{"subjectId":"$subjectId","practice":true}"""
        assertEquals(OfflinePackageBridgeService.INVALID_ARGS, service.downloadOfflinePackage(request))
        assertEquals(OfflinePackageBridgeService.QUEUED, service.downloadOfflinePracticePackage(request))
        assertEquals(subjectId, practiceSubject)
        assertEquals(0, genericCalls)
    }

    @Test
    fun `a nearly full device refuses the package download up front (F5 H3 disk floor)`() {
        val facade = RecordingFacade { _, _, _ -> packageId }
        val service = service(
            runtime = { facade },
            nativeSession = OfflineSession(userId, "token", installation),
            combinedUsedBytes = { 0L },
            availableDiskBytes = { com.cms.student.media.CachePolicy.DISK_FLOOR_BYTES - 1 },
        )
        assertEquals(OfflinePackageBridgeService.QUEUED, service.downloadOfflinePackage(requestJson(subjectId)))
        assertEquals("${OfflinePackageBridgeService.ERROR}:quota", service.downloadOfflinePackage(requestJson(subjectId)))
    }

    @Test
    fun `a combined-budget pre-gate breach refuses the package download and releases the reservation`() {
        // F5 remediation (H3/C1): with the other stores' footprint at the cap, the
        // pre-gate (ledger grow) refuses the download before any network work and
        // the reservation is released.
        val facade = RecordingFacade { _, _, _ -> packageId }
        val shared = com.cms.student.media.SharedQuotaLedger(
            maxBytes = com.cms.student.media.CachePolicy.MAX_CACHE_BYTES,
            usedBytes = { com.cms.student.media.CachePolicy.MAX_CACHE_BYTES }, // other stores own the whole budget
            availableDiskBytes = { Long.MAX_VALUE },
            diskFloorBytes = 0,
        )
        val service = service(
            runtime = { facade },
            nativeSession = OfflineSession(userId, "token", installation),
            combinedUsedBytes = { com.cms.student.media.CachePolicy.MAX_CACHE_BYTES },
            sharedQuota = shared,
        )
        assertEquals(OfflinePackageBridgeService.QUEUED, service.downloadOfflinePackage(requestJson(subjectId)))
        assertEquals("${OfflinePackageBridgeService.ERROR}:quota", service.downloadOfflinePackage(requestJson(subjectId)))
        assertEquals("the reservation is released after the refusal", 0L, shared.reservedBytes())
    }

    @Test
    fun `a persisted envelope that pushes the combined footprint over the cap is invalidated (H3 post-gate)`() {
        // The facade downloads fine, but the post-persist footprint (combined
        // usage read AFTER the envelope landed) exceeds the cap → the fresh
        // package is invalidated and the row answers the honest quota error.
        val facade = RecordingFacade { _, _, _ -> packageId }
        val store = FakeStore()
        val service = service(
            runtime = { facade },
            store = store,
            nativeSession = OfflineSession(userId, "token", installation),
            combinedUsedBytes = { com.cms.student.media.CachePolicy.MAX_CACHE_BYTES + 1 },
        )
        assertEquals(OfflinePackageBridgeService.QUEUED, service.downloadOfflinePackage(requestJson(subjectId)))
        assertEquals("${OfflinePackageBridgeService.ERROR}:quota", service.downloadOfflinePackage(requestJson(subjectId)))
    }

    @Test
    fun `no native session and no web token answers denied_native_session and an honest empty listing`() {
        val executor = FrozenExecutor()
        val facade = RecordingFacade { _, _, _ -> packageId }
        val service = service(runtime = { facade }, nativeSession = null, executor = executor, store = FakeStore(listOf(storedPackage())))
        assertEquals(
            OfflinePackageBridgeService.DENIED_NATIVE_SESSION,
            service.downloadOfflinePackage(requestJson(subjectId))
        )
        assertEquals(OfflinePackageBridgeService.EMPTY_LIST_JSON, service.listOfflinePackages())
        assertTrue(facade.sessions.isEmpty())
        assertTrue(executor.runnables.isEmpty())
    }

    @Test
    fun `malformed or non uuid requests answer invalid_args`() {
        val service = service()
        assertEquals(OfflinePackageBridgeService.INVALID_ARGS, service.downloadOfflinePackage(null))
        assertEquals(OfflinePackageBridgeService.INVALID_ARGS, service.downloadOfflinePackage("   "))
        assertEquals(OfflinePackageBridgeService.INVALID_ARGS, service.downloadOfflinePackage("{not-json"))
        // F8: an exam-only request is VALID now (the server derives the subject) —
        // the exam-only shape is covered by its own tests below.
        assertEquals(OfflinePackageBridgeService.INVALID_ARGS, service.downloadOfflinePackage("""{"subjectId":"not-a-uuid"}"""))
        assertEquals(
            OfflinePackageBridgeService.INVALID_ARGS,
            service.downloadOfflinePackage("""{"subjectId":"$subjectId","title":"${"x".repeat(257)}"}""")
        )
        assertEquals(OfflinePackageBridgeService.INVALID_ARGS, service.offlinePackageStatus(null))
        assertEquals(OfflinePackageBridgeService.INVALID_ARGS, service.offlinePackageStatus("../../etc/passwd"))
        assertEquals(OfflinePackageBridgeService.INVALID_ARGS, service.removeOfflinePackage(""))
        assertEquals(OfflinePackageBridgeService.INVALID_ARGS, service.openOfflineExam(" "))
    }

    // ------------------------------------------------------------------
    // F8 (recon fix) — exam-scoped downloads
    // ------------------------------------------------------------------

    @Test
    fun `an exam-only request is accepted and reaches the facade with a null subject and the exam id`() {
        val facade = RecordingFacade { _, _, _ -> packageId }
        val service = service(runtime = { facade }, nativeSession = OfflineSession(userId, "token", installation))
        assertEquals(OfflinePackageBridgeService.QUEUED, service.downloadOfflinePackage(examOnlyRequestJson(examId)))
        assertEquals(1, facade.sessions.size)
        // The facade saw subjectId == null (the server derives the subject) + the exam id.
        assertEquals(null, facade.subjects.single())
        assertEquals(examId, facade.exams.single())
    }

    @Test
    fun `an exam-only request never matches a stored subject package fast path`() {
        // The exam CTA cannot prove a stored SUBJECT package covers the exam — the
        // exam-only request must always ask the server instead of answering ready
        // from a subject-scoped store hit.
        val facade = RecordingFacade { _, _, _ -> packageId }
        val service = service(
            runtime = { facade },
            store = FakeStore(listOf(storedPackage())),
            nativeSession = OfflineSession(userId, "token", installation)
        )
        assertEquals(OfflinePackageBridgeService.QUEUED, service.downloadOfflinePackage(examOnlyRequestJson(examId)))
        assertEquals(1, facade.sessions.size)
    }

    @Test
    fun `an exam-only request answers ready from its own completed in-memory download`() {
        // After one exam-scoped download completes, the in-memory READY state answers
        // ready without a second download (duplicate-download avoidance).
        val facade = RecordingFacade { _, _, _ -> packageId }
        val service = service(runtime = { facade }, nativeSession = OfflineSession(userId, "token", installation))
        assertEquals(OfflinePackageBridgeService.QUEUED, service.downloadOfflinePackage(examOnlyRequestJson(examId)))
        assertEquals(OfflinePackageBridgeService.READY, service.downloadOfflinePackage(examOnlyRequestJson(examId)))
        assertEquals(1, facade.sessions.size)
    }

    @Test
    fun `a request with neither scope id answers invalid_args`() {
        val service = service()
        assertEquals(OfflinePackageBridgeService.INVALID_ARGS, service.downloadOfflinePackage("{}"))
        assertEquals(OfflinePackageBridgeService.INVALID_ARGS, service.downloadOfflinePackage("""{"accessToken":"x"}"""))
        assertEquals(OfflinePackageBridgeService.INVALID_ARGS, service.downloadOfflinePackage("""{"examId":"not-a-uuid"}"""))
    }

    // ------------------------------------------------------------------
    // The web-token (ephemeral session) download path
    // ------------------------------------------------------------------

    @Test
    fun `a web token resolves an ephemeral session that reaches the facade and becomes ready`() {
        val token = webJwt(userId.toString())
        val store = FakeStore()
        val facade = RecordingFacade { session, _, _ ->
            // Mirrors the coordinator: the envelope is persisted before the id returns.
            store.saveEnvelope(envelope(), session.studentId, session.installationId)
            packageId
        }
        val service = service(runtime = { facade }, store = store, nativeSession = null)

        assertEquals(OfflinePackageBridgeService.QUEUED, service.downloadOfflinePackage(requestJson(subjectId, accessToken = token)))

        // The facade saw the EPHEMERAL session: web subject, the page's own token, this install.
        assertEquals(1, facade.sessions.size)
        assertEquals(userId, facade.sessions.single().studentId)
        assertEquals(token, facade.sessions.single().accessToken)
        assertEquals(installation, facade.sessions.single().installationId)
        assertEquals(subjectId, facade.subjects.single())

        assertEquals(OfflinePackageBridgeService.READY, service.offlinePackageStatus(packageId.toString()))
    }

    @Test
    fun `an in-flight subject scope answers downloading instead of enqueueing twice`() {
        val executor = FrozenExecutor()
        val service = service(nativeSession = OfflineSession(userId, "native-token", installation), executor = executor)
        assertEquals(OfflinePackageBridgeService.QUEUED, service.downloadOfflinePackage(requestJson(subjectId)))
        assertEquals(OfflinePackageBridgeService.DOWNLOADING, service.downloadOfflinePackage(requestJson(subjectId)))
        assertEquals(1, executor.runnables.size)
    }

    @Test
    fun `a native session wins over the web token when both are present`() {
        val facade = RecordingFacade { _, _, _ -> packageId }
        val native = OfflineSession(userId, "native-token", installation)
        val service = service(runtime = { facade }, store = FakeStore(), nativeSession = native)
        assertEquals(OfflinePackageBridgeService.QUEUED, service.downloadOfflinePackage(requestJson(subjectId, accessToken = webJwt(userId.toString()))))
        assertEquals(1, facade.sessions.size)
        assertEquals("native-token", facade.sessions.single().accessToken)
    }

    @Test
    fun `transport failures map to the documented deny and error codes`() {
        fun serviceFor(statusCode: Int?) = service(
            runtime = { RecordingFacade { _, _, _ -> throw OfflineTransportException(statusCode, "boom") } },
            nativeSession = OfflineSession(userId, "native-token", installation)
        )
        // The start answers queued; the terminal code surfaces on the NEXT call
        // for the same scope (a failed download has no packageId to poll).
        val unauthorized = serviceFor(401)
        assertEquals(OfflinePackageBridgeService.QUEUED, unauthorized.downloadOfflinePackage(requestJson(subjectId)))
        assertEquals(OfflinePackageBridgeService.DENIED_AUTH, unauthorized.downloadOfflinePackage(requestJson(subjectId)))
        assertEquals(OfflinePackageBridgeService.QUEUED, unauthorized.downloadOfflinePackage(requestJson(subjectId)))

        val forbidden = serviceFor(403)
        forbidden.downloadOfflinePackage(requestJson(subjectId))
        assertEquals(OfflinePackageBridgeService.DENIED_AUTH, forbidden.downloadOfflinePackage(requestJson(subjectId)))

        val rateLimited = serviceFor(429)
        rateLimited.downloadOfflinePackage(requestJson(subjectId))
        assertEquals("error:rate_limited", rateLimited.downloadOfflinePackage(requestJson(subjectId)))

        val network = serviceFor(null)
        network.downloadOfflinePackage(requestJson(subjectId))
        assertEquals("error:network", network.downloadOfflinePackage(requestJson(subjectId)))

        val server = serviceFor(503)
        server.downloadOfflinePackage(requestJson(subjectId))
        assertEquals("error:http_503", server.downloadOfflinePackage(requestJson(subjectId)))
    }

    @Test
    fun `a null facade result is a download failure not a silent success`() {
        val service = service(nativeSession = OfflineSession(userId, "native-token", installation))
        assertEquals(OfflinePackageBridgeService.QUEUED, service.downloadOfflinePackage(requestJson(subjectId)))
        assertEquals("error:download_failed", service.downloadOfflinePackage(requestJson(subjectId)))
    }

    // ------------------------------------------------------------------
    // The ready fast path (pure store read, no network)
    // ------------------------------------------------------------------

    @Test
    fun `a pre-stored active package answers ready from the web token without running the executor`() {
        val executor = FrozenExecutor()
        val facade = RecordingFacade { _, _, _ -> packageId }
        val service = service(
            runtime = { facade },
            store = FakeStore(listOf(storedPackage())),
            nativeSession = null,
            executor = executor
        )
        assertEquals(
            OfflinePackageBridgeService.READY,
            service.downloadOfflinePackage(requestJson(subjectId, accessToken = webJwt(userId.toString())))
        )
        assertEquals(OfflinePackageBridgeService.READY, service.offlinePackageStatus(packageId.toString()))
        assertTrue(facade.sessions.isEmpty())
        assertTrue(executor.runnables.isEmpty())
    }

    @Test
    fun `the last web student keeps the fast path working for other subjects once the web session disappears`() {
        val token = webJwt(userId.toString())
        val otherPackageId = UUID.randomUUID()
        val store = FakeStore(
            listOf(
                // Pre-stored package for ANOTHER subject, bound to the same web student.
                storedPackage(pkgId = otherPackageId).copy(
                    envelope = envelope(pkgId = otherPackageId, subjects = listOf(otherSubjectId))
                )
            )
        )
        val facade = RecordingFacade { session, _, _ ->
            store.saveEnvelope(envelope(), session.studentId, session.installationId)
            packageId
        }
        // Runs inline AND records — proves the second download enqueues nothing.
        val executor = object : Executor {
            val executed = mutableListOf<Runnable>()
            override fun execute(command: Runnable) {
                executed += command
                command.run()
            }
        }
        val service = service(runtime = { facade }, store = store, nativeSession = null, executor = executor)

        // First download carries the web token, runs to completion, and binds
        // the last web student on success.
        assertEquals(OfflinePackageBridgeService.QUEUED, service.downloadOfflinePackage(requestJson(subjectId, accessToken = token)))
        assertEquals(1, facade.sessions.size)

        // The web page then drops its session (no token) and asks for the OTHER
        // subject — the last web-bound student still resolves the store binding
        // for the pure store read; no network, no executor.
        assertEquals(OfflinePackageBridgeService.READY, service.downloadOfflinePackage(requestJson(otherSubjectId)))
        assertEquals(1, facade.sessions.size)
        assertEquals(1, executor.executed.size) // only the first, token-carrying download ran
    }

    @Test
    fun `the fast path refuses unknown revoked or expired store packages`() {
        val executor = FrozenExecutor()
        val facade = RecordingFacade { _, _, _ -> packageId }
        val service = service(
            runtime = { facade },
            store = FakeStore(
                listOf(
                    storedPackage(status = RevocationStatus.REVOKED),
                    storedPackage(pkgId = UUID.randomUUID(), status = RevocationStatus.UNKNOWN),
                    storedPackage(pkgId = UUID.randomUUID(), expiresAt = now.minusSeconds(1))
                )
            ),
            nativeSession = OfflineSession(userId, "native-token", installation),
            executor = executor
        )
        assertEquals(OfflinePackageBridgeService.QUEUED, service.downloadOfflinePackage(requestJson(subjectId)))
        assertEquals(1, executor.runnables.size)
    }

    // ------------------------------------------------------------------
    // Listing rows — the exact W1 web contract shape
    // ------------------------------------------------------------------

    @Test
    fun `listing rows carry exactly the W1 web contract fields and no token or path material`() {
        val questionId = UUID.randomUUID()
        val answer = OfflineAnswer(
            localAttemptId = UUID.randomUUID(),
            packageId = packageId,
            questionId = questionId,
            selectedOptionId = UUID.randomUUID(),
            answeredAt = now,
            durationSeconds = 12,
            installationId = installation,
            synced = false
        )
        val store = FakeStore(listOf(storedPackage(questionIds = listOf(questionId), answers = listOf(answer))))
        val service = service(store = store, nativeSession = OfflineSession(userId, "native-token", installation))

        val raw = service.listOfflinePackages()
        val rows = JsonParser.parseString(raw).asJsonArray
        assertEquals(1, rows.size())
        val row = rows.single().asJsonObject
        assertEquals(packageId.toString(), row.get("packageId").asString)
        assertEquals(listOf(subjectId.toString()), row.get("subjectIds").asJsonArray.map { it.asString })
        assertEquals("active", row.get("status").asString)
        assertEquals(now.plusSeconds(3600).toString(), row.get("expiresAt").asString)
        assertEquals(1, row.get("contentVersion").asInt)
        assertEquals(1, row.get("questionCount").asInt)
        assertEquals(1, row.get("pendingAnswerCount").asInt)
        assertEquals(now.minusSeconds(60).toString(), row.get("downloadedAt").asString)
        // The envelope carries no display title — the field is OMITTED (the W1
        // web validator treats absence as undefined), never faked.
        assertFalse(row.has("title"))
        // No token or filesystem material ever crosses in a row.
        val serialized = raw.lowercase()
        assertFalse(serialized.contains("token"))
        assertFalse(serialized.contains("/"))
        assertFalse(serialized.contains("ciphertext"))
    }

    @Test
    fun `questionCount stays omitted while the question index is empty pre-open`() {
        val store = FakeStore(listOf(storedPackage()))
        val service = service(store = store, nativeSession = OfflineSession(userId, "native-token", installation))
        val row = JsonParser.parseString(service.listOfflinePackages()).asJsonArray.single().asJsonObject
        assertFalse(row.has("questionCount"))
        assertEquals(0, row.get("pendingAnswerCount").asInt)
    }

    // W3 (incomplete images) — the listing row carries the stored aggregate so a
    // package with omitted images is never listed exactly like a complete one.

    @Test
    fun `a stored omitted-image aggregate rides the listing row`() {
        val store = FakeStore(listOf(storedPackage(omittedImageCount = 3)))
        val service = service(store = store, nativeSession = OfflineSession(userId, "native-token", installation))
        val row = JsonParser.parseString(service.listOfflinePackages()).asJsonArray.single().asJsonObject
        assertEquals(3, row.get("omittedImageCount").asInt)
    }

    @Test
    fun `a fully successful aggregate of zero rides the row explicitly (honest zero, never a guess)`() {
        val store = FakeStore(listOf(storedPackage(omittedImageCount = 0)))
        val service = service(store = store, nativeSession = OfflineSession(userId, "native-token", installation))
        val row = JsonParser.parseString(service.listOfflinePackages()).asJsonArray.single().asJsonObject
        assertEquals(0, row.get("omittedImageCount").asInt)
    }

    @Test
    fun `the row omits omittedImageCount when the aggregate is unknown (legacy record)`() {
        // A record written before the field existed (or an envelope saved but
        // never parsed) has NO aggregate — the row must OMIT the field rather
        // than guess 0: the web panel then shows no chip instead of "complete".
        val store = FakeStore(listOf(storedPackage(omittedImageCount = null)))
        val service = service(store = store, nativeSession = OfflineSession(userId, "native-token", installation))
        val row = JsonParser.parseString(service.listOfflinePackages()).asJsonArray.single().asJsonObject
        assertFalse(row.has("omittedImageCount"))
    }

    @Test
    fun `the listing honors the row cap`() {
        val many = (1..3).map { index ->
            storedPackage(pkgId = UUID.randomUUID(), expiresAt = now.plusSeconds(index.toLong()))
        }
        val service = service(store = FakeStore(many), nativeSession = OfflineSession(userId, "native-token", installation), listMax = 2)
        assertEquals(2, JsonParser.parseString(service.listOfflinePackages()).asJsonArray.size())
    }

    // ------------------------------------------------------------------
    // Remove + open
    // ------------------------------------------------------------------

    @Test
    fun `remove invalidates a held package and status then reports absent`() {
        val store = FakeStore(listOf(storedPackage()))
        val service = service(store = store, nativeSession = OfflineSession(userId, "native-token", installation))
        assertEquals(OfflinePackageBridgeService.REMOVED, service.removeOfflinePackage(packageId.toString()))
        assertEquals(1, store.invalidations)
        assertEquals(OfflinePackageBridgeService.ABSENT, service.offlinePackageStatus(packageId.toString()))
        assertEquals(OfflinePackageBridgeService.ABSENT, service.removeOfflinePackage(packageId.toString()))
    }

    @Test
    fun `remove without any resolvable binding answers denied_native_session`() {
        val service = service(store = FakeStore(listOf(storedPackage())), nativeSession = null)
        assertEquals(OfflinePackageBridgeService.DENIED_NATIVE_SESSION, service.removeOfflinePackage(packageId.toString()))
    }

    // ------------------------------------------------------------------
    // W2 (revocation-confirm, Owner decision B) — unsynced answers require
    // the student's EXPLICIT confirmation before any deletion.
    // ------------------------------------------------------------------

    @Test
    fun `remove with pending answers answers confirm_required and never deletes`() {
        val store = FakeStore(listOf(storedPackage(answers = listOf(pendingAnswer(), pendingAnswer()))))
        val service = service(store = store, nativeSession = OfflineSession(userId, "native-token", installation))

        assertEquals(OfflinePackageBridgeService.CONFIRM_REQUIRED, service.removeOfflinePackage(packageId.toString()))
        assertEquals("the record (envelope + answers) must survive the refusal", 1, store.size)
        // The record is still observable (not absent) — the confirm UI has something to present.
        assertNotEquals(OfflinePackageBridgeService.ABSENT, service.offlinePackageStatus(packageId.toString()))
        // Repeated plain removes stay confirm_required — never a silent deletion.
        repeat(3) {
            assertEquals(OfflinePackageBridgeService.CONFIRM_REQUIRED, service.removeOfflinePackage(packageId.toString()))
        }
        assertEquals(0, store.invalidations)
        assertEquals(1, store.size)
    }

    @Test
    fun `remove with pending answers on a revoked package also answers confirm_required`() {
        // A revoked record holding unsynced answers is exactly the owner-decision
        // case: the destructive warning must appear BEFORE anything is deleted.
        val store = FakeStore(listOf(storedPackage(status = RevocationStatus.REVOKED, answers = listOf(pendingAnswer()))))
        val service = service(store = store, nativeSession = OfflineSession(userId, "native-token", installation))
        assertEquals(OfflinePackageBridgeService.CONFIRM_REQUIRED, service.removeOfflinePackage(packageId.toString()))
        assertEquals(0, store.invalidations)
        assertEquals(1, store.size)
    }

    @Test
    fun `removeConfirmed deletes the record unconditionally and absent ids answer absent`() {
        val store = FakeStore(listOf(storedPackage(answers = listOf(pendingAnswer()))))
        val service = service(store = store, nativeSession = OfflineSession(userId, "native-token", installation))

        assertEquals(OfflinePackageBridgeService.REMOVED, service.removeOfflinePackageConfirmed(packageId.toString()))
        assertEquals(1, store.invalidations)
        assertEquals(0, store.size)
        assertEquals("a second confirmed remove of the now-missing record answers absent", OfflinePackageBridgeService.ABSENT, service.removeOfflinePackageConfirmed(packageId.toString()))
    }

    @Test
    fun `removeConfirmed keeps the fail-closed gates of the plain remove`() {
        // Malformed id never reaches the store; a missing binding denies.
        val store = FakeStore(listOf(storedPackage(answers = listOf(pendingAnswer()))))
        assertEquals(OfflinePackageBridgeService.INVALID_ARGS, service(store = store, nativeSession = OfflineSession(userId, "native-token", installation)).removeOfflinePackageConfirmed("not-a-uuid"))
        assertEquals(OfflinePackageBridgeService.DENIED_NATIVE_SESSION, service(store = store, nativeSession = null).removeOfflinePackageConfirmed(packageId.toString()))
        assertEquals(0, store.invalidations)
    }

    @Test
    fun `remove with only synced answers still removes directly`() {
        // Synced answers are history, not pending work — no destructive warning.
        val synced = pendingAnswer().copy(synced = true)
        val store = FakeStore(listOf(storedPackage(answers = listOf(synced))))
        val service = service(store = store, nativeSession = OfflineSession(userId, "native-token", installation))
        assertEquals(OfflinePackageBridgeService.REMOVED, service.removeOfflinePackage(packageId.toString()))
        assertEquals(1, store.invalidations)
    }

    @Test
    fun `offlinePackageStatus answers revoked for a stored revoked record`() {
        val store = FakeStore(listOf(storedPackage(status = RevocationStatus.REVOKED, answers = listOf(pendingAnswer()))))
        val service = service(store = store, nativeSession = OfflineSession(userId, "native-token", installation))
        assertEquals(OfflinePackageBridgeService.REVOKED, service.offlinePackageStatus(packageId.toString()))
    }

    @Test
    fun `offlinePackageStatus keeps ready for an active unexpired record and absent once removed`() {
        val store = FakeStore(listOf(storedPackage()))
        val service = service(store = store, nativeSession = OfflineSession(userId, "native-token", installation))
        assertEquals(OfflinePackageBridgeService.READY, service.offlinePackageStatus(packageId.toString()))
        assertEquals(OfflinePackageBridgeService.REMOVED, service.removeOfflinePackage(packageId.toString()))
        assertEquals(OfflinePackageBridgeService.ABSENT, service.offlinePackageStatus(packageId.toString()))
    }

    @Test
    fun `the listing includes a revoked row with its pending answer count for the confirm UI`() {
        // W2 (revocation-confirm): listAll keeps the revoked record, rowJson maps
        // the stored status honestly ("revoked") and carries pendingAnswerCount —
        // exactly what the panel's destructive warning needs to present.
        val store = FakeStore(
            listOf(
                storedPackage(status = RevocationStatus.REVOKED, answers = listOf(pendingAnswer(), pendingAnswer())),
                storedPackage(pkgId = UUID.randomUUID())
            )
        )
        val service = service(store = store, nativeSession = OfflineSession(userId, "native-token", installation))
        val rows = JsonParser.parseString(service.listOfflinePackages()).asJsonArray
        assertEquals(2, rows.size())
        val revokedRow = rows.map { it.asJsonObject }.single { it.get("packageId").asString == packageId.toString() }
        assertEquals("revoked", revokedRow.get("status").asString)
        assertEquals(2, revokedRow.get("pendingAnswerCount").asInt)
    }

    @Test
    fun `openOfflineExam hands the launch to the exam launcher seam and answers opening`() {
        val launches = mutableListOf<String>()
        val service = service(
            store = FakeStore(listOf(storedPackage())),
            nativeSession = OfflineSession(userId, "native-token", installation),
            examLauncher = { launches += it }
        )
        assertEquals(OfflinePackageBridgeService.OPENING, service.openOfflineExam(packageId.toString()))
        assertEquals(listOf(packageId.toString()), launches)
    }

    @Test
    fun `contentVersion 3 opens practice player while v2 stays on the existing player`() {
        val examLaunches = mutableListOf<String>()
        val practiceLaunches = mutableListOf<Pair<String, String>>()
        val session = OfflineSession(userId, "native-token", installation)
        val practiceService = service(
            store = FakeStore(listOf(storedPackage(contentVersion = OfflineExamLaunchPolicy.PRACTICE_CONTENT_VERSION))),
            nativeSession = session,
            examLauncher = { examLaunches += it },
            practiceLauncher = { launchedPackageId, launchedSubjectId ->
                practiceLaunches += launchedPackageId to launchedSubjectId
            }
        )
        assertEquals(OfflinePackageBridgeService.OPENING, practiceService.openOfflineExam(packageId.toString()))
        assertEquals(listOf(packageId.toString() to subjectId.toString()), practiceLaunches)
        assertTrue(examLaunches.isEmpty())

        val legacyService = service(
            store = FakeStore(listOf(storedPackage(pkgId = otherSubjectId, contentVersion = 2))),
            nativeSession = session,
            examLauncher = { examLaunches += it },
            practiceLauncher = { launchedPackageId, launchedSubjectId ->
                practiceLaunches += launchedPackageId to launchedSubjectId
            }
        )
        assertEquals(OfflinePackageBridgeService.OPENING, legacyService.openOfflineExam(otherSubjectId.toString()))
        assertEquals(listOf(otherSubjectId.toString()), examLaunches)
        assertEquals(1, practiceLaunches.size)
    }

    @Test
    fun `openOfflineExam fails closed on every deny path and never fires the launcher`() {
        val launches = mutableListOf<String>()
        // Disabled runtime (BuildConfig OFF) denies regardless of session or store.
        val disabled = service(
            runtime = { null },
            store = FakeStore(listOf(storedPackage())),
            nativeSession = OfflineSession(userId, "native-token", installation),
            examLauncher = { launches += it }
        )
        assertEquals(OfflinePackageBridgeService.DENIED_DISABLED, disabled.openOfflineExam(packageId.toString()))
        // No resolvable store binding: no native session and no last web student.
        val unbound = service(store = FakeStore(listOf(storedPackage())), nativeSession = null, examLauncher = { launches += it })
        assertEquals(OfflinePackageBridgeService.DENIED_NATIVE_SESSION, unbound.openOfflineExam(packageId.toString()))
        // Bound student but no stored record for THIS package id.
        val absent = service(
            store = FakeStore(listOf(storedPackage(pkgId = UUID.randomUUID()))),
            nativeSession = OfflineSession(userId, "native-token", installation),
            examLauncher = { launches += it }
        )
        assertEquals(OfflinePackageBridgeService.ABSENT, absent.openOfflineExam(packageId.toString()))
        // A stored record whose manifest window already closed.
        val stale = service(
            store = FakeStore(listOf(storedPackage(expiresAt = now.minusSeconds(1)))),
            nativeSession = OfflineSession(userId, "native-token", installation),
            examLauncher = { launches += it }
        )
        assertEquals(OfflinePackageBridgeService.DENIED_STALE, stale.openOfflineExam(packageId.toString()))
        // Malformed id never reaches any gate.
        assertEquals(OfflinePackageBridgeService.INVALID_ARGS, absent.openOfflineExam("not-a-uuid"))
        assertEquals(0, launches.size)
    }

    @Test
    fun `openOfflineExam never launches a server-confirmed REVOKED record - H4`() {
        // W2 review finding H4: the runner denies a revoked package anyway, but the
        // bridge must not START the misleading "opening" funnel for content whose
        // data can never be used again. The record (and its pending answers) stays
        // for the explicit destructive-removal decision.
        val launches = mutableListOf<String>()
        // A stored record whose last server verdict was REVOKED (the coordinator
        // writes this via updateConfirmedStatus on a confirmed non-active refresh).
        val service = service(
            store = FakeStore(listOf(storedPackage(status = RevocationStatus.REVOKED))),
            nativeSession = OfflineSession(userId, "native-token", installation),
            examLauncher = { launches += it }
        )
        assertEquals(OfflinePackageBridgeService.REVOKED, service.openOfflineExam(packageId.toString()))
        assertEquals(0, launches.size)
    }

    @Test
    fun `the onWebStudentBound seam reports every successful web session binding`() {
        val token = webJwt(userId.toString())
        // The run-download path reports the web student after a successful download.
        val downloadBindings = mutableListOf<UUID>()
        val store = FakeStore()
        val facade = RecordingFacade { session, _, _ ->
            store.saveEnvelope(envelope(), session.studentId, session.installationId)
            packageId
        }
        val service = OfflinePackageBridgeService(
            runtime = { facade },
            packageStore = store,
            sessionProvider = { null },
            installationId = { installation },
            executor = Executor { it.run() },
            clock = { now },
            onWebStudentBound = { downloadBindings += it }
        )
        assertEquals(OfflinePackageBridgeService.QUEUED, service.downloadOfflinePackage(requestJson(subjectId, accessToken = token)))
        assertEquals(listOf(userId), downloadBindings)

        // The pure-store fast path reports the token-resolved binding too — a
        // FRESH service (no in-process download state) with a pre-stored package.
        val fastBindings = mutableListOf<UUID>()
        val fastFacade = RecordingFacade { _, _, _ -> packageId }
        val fastService = OfflinePackageBridgeService(
            runtime = { fastFacade },
            packageStore = FakeStore(listOf(storedPackage())),
            sessionProvider = { null },
            installationId = { installation },
            executor = Executor { it.run() },
            clock = { now },
            onWebStudentBound = { fastBindings += it }
        )
        assertEquals(OfflinePackageBridgeService.READY, fastService.downloadOfflinePackage(requestJson(subjectId, accessToken = token)))
        assertEquals(listOf(userId), fastBindings)
    }

    // ------------------------------------------------------------------
    // Phase P (containment) — session-death wipes
    // ------------------------------------------------------------------

    @Test
    fun `web session end with no native session wipes the store and fires the full-wipe hook`() {
        val token = webJwt(userId.toString())
        val store = FakeStore()
        val facade = RecordingFacade { session, _, _ ->
            store.saveEnvelope(envelope(), session.studentId, session.installationId)
            packageId
        }
        var fullWipes = 0
        val service = OfflinePackageBridgeService(
            runtime = { facade },
            packageStore = store,
            sessionProvider = { null },
            installationId = { installation },
            executor = Executor { it.run() },
            clock = { now },
            onFullWipe = { fullWipes++ }
        )
        // A successful web-token download binds the web student + store record.
        assertEquals(OfflinePackageBridgeService.QUEUED, service.downloadOfflinePackage(requestJson(subjectId, accessToken = token)))
        assertEquals(1, store.size)
        assertEquals(OfflinePackageBridgeService.READY, service.offlinePackageStatus(packageId.toString()))

        // The web session ends with NO surviving native session → full wipe.
        assertEquals(OfflinePackageBridgeService.WIPED, service.onWebSessionEnded())
        assertEquals(1, store.wipeAllCalls)
        assertEquals(0, store.size)
        assertEquals(1, fullWipes)
        // Runtime state + web binding are gone: no state row, no store binding → absent.
        assertEquals(OfflinePackageBridgeService.ABSENT, service.offlinePackageStatus(packageId.toString()))
        assertEquals(OfflinePackageBridgeService.EMPTY_LIST_JSON, service.listOfflinePackages())
    }

    // ------------------------------------------------------------------
    // F7 (recon fix) — session death during in-flight package downloads
    // ------------------------------------------------------------------

    @Test
    fun `a session death during an in-flight web download never publishes ready or rebinds the dead session`() {
        val token = webJwt(userId.toString())
        val store = FakeStore()
        lateinit var serviceRef: OfflinePackageBridgeService
        val facade = RecordingFacade { session, _, _ ->
            // The coordinator persists the envelope mid-facade (production behavior)…
            store.saveEnvelope(envelope(), session.studentId, session.installationId)
            // …then the full web-session wipe lands BEFORE the facade returns.
            serviceRef.onWebSessionEnded()
            packageId
        }
        var webBindings = 0
        val service = OfflinePackageBridgeService(
            runtime = { facade },
            packageStore = store,
            sessionProvider = { null },
            installationId = { installation },
            executor = Executor { it.run() },
            clock = { now },
            onWebStudentBound = { webBindings++ }
        )
        serviceRef = service

        assertEquals(OfflinePackageBridgeService.QUEUED, service.downloadOfflinePackage(requestJson(subjectId, accessToken = token)))

        // The envelope that landed during the dead download must be INVALIDATED
        // (never restored after the wipe), no state may answer ready, and the dead
        // web session must not be re-bound.
        assertEquals("the dead download's envelope must be invalidated after the wipe", 0, store.size)
        assertEquals(OfflinePackageBridgeService.ABSENT, service.offlinePackageStatus(packageId.toString()))
        assertEquals(OfflinePackageBridgeService.EMPTY_LIST_JSON, service.listOfflinePackages())
        assertEquals("a wiped session must never be re-bound", 0, webBindings)
    }

    @Test
    fun `a native logout reset during an in-flight download abandons the state instead of publishing ready`() {
        val store = FakeStore()
        lateinit var serviceRef: OfflinePackageBridgeService
        val facade = RecordingFacade { session, _, _ ->
            store.saveEnvelope(envelope(), session.studentId, session.installationId)
            serviceRef.reset() // native session death mid-download (logout/401)
            packageId
        }
        val service = OfflinePackageBridgeService(
            runtime = { facade },
            packageStore = store,
            sessionProvider = { null },
            installationId = { installation },
            executor = Executor { it.run() },
            clock = { now }
        )
        serviceRef = service

        assertEquals(OfflinePackageBridgeService.QUEUED, service.downloadOfflinePackage(requestJson(subjectId, accessToken = webJwt(userId.toString()))))
        // reset() cleared the state map mid-run: the run must abandon (invalidate the
        // freshly persisted envelope) instead of flipping the orphaned state to READY.
        assertEquals(0, store.size)
        assertEquals(OfflinePackageBridgeService.ABSENT, service.offlinePackageStatus(packageId.toString()))
    }

    @Test
    fun `web session end with no native session and nothing bound still runs the full wipe`() {
        val store = FakeStore(listOf(storedPackage()))
        var fullWipes = 0
        val service = OfflinePackageBridgeService(
            runtime = { RecordingFacade { _, _, _ -> null } },
            packageStore = store,
            sessionProvider = { null },
            installationId = { installation },
            executor = Executor { it.run() },
            clock = { now },
            onFullWipe = { fullWipes++ }
        )
        // Phase P: a logout with nothing bound is a no-op WIPE, not a skipped one —
        // containment never depends on prior state.
        assertEquals(OfflinePackageBridgeService.WIPED, service.onWebSessionEnded())
        assertEquals(1, store.wipeAllCalls)
        assertEquals(0, store.size)
        assertEquals(1, fullWipes)
    }

    @Test
    fun `web session end with a live native session wipes only the web user's packages`() {
        val nativeStudentId = UUID.fromString("99999999-9999-9999-9999-999999999999")
        val nativePackageId = UUID.fromString("88888888-8888-8888-8888-888888888888")
        val store = FakeStore(
            listOf(
                // A record owned by the OTHER (native) student must survive untouched.
                storedPackage(pkgId = nativePackageId).copy(
                    envelope = envelope(pkgId = nativePackageId, owner = nativeStudentId)
                )
            )
        )
        val facade = RecordingFacade { session, _, _ ->
            store.saveEnvelope(envelope(), session.studentId, session.installationId)
            packageId
        }
        var native: OfflineSession? = null
        var fullWipes = 0
        val service = OfflinePackageBridgeService(
            runtime = { facade },
            packageStore = store,
            sessionProvider = { native },
            installationId = { installation },
            executor = Executor { it.run() },
            clock = { now },
            onFullWipe = { fullWipes++ }
        )
        // The web student downloads while no native session exists (binding = userId).
        assertEquals(OfflinePackageBridgeService.QUEUED, service.downloadOfflinePackage(requestJson(subjectId, accessToken = webJwt(userId.toString()))))
        assertEquals(2, store.size)
        // A DIFFERENT student's native session is now live.
        native = OfflineSession(nativeStudentId, "native-token", installation)

        assertEquals(OfflinePackageBridgeService.KEPT_NATIVE_SESSION, service.onWebSessionEnded())
        // The web user's package was invalidated; the native user's record stayed;
        // no full wipe, no media-cache hook (the native session owns its own wipe).
        assertEquals(1, store.invalidations)
        assertEquals(1, store.size)
        assertEquals(0, store.wipeAllCalls)
        assertEquals(0, fullWipes)
        // The surviving record is bound to the native student (binding now = native).
        val rows = JsonParser.parseString(service.listOfflinePackages()).asJsonArray
        assertEquals(1, rows.size())
        assertEquals(nativePackageId.toString(), rows.single().asJsonObject.get("packageId").asString)
    }

    @Test
    fun `web session end with the binding matching the native student keeps the packages`() {
        val store = FakeStore()
        val facade = RecordingFacade { session, _, _ ->
            store.saveEnvelope(envelope(), session.studentId, session.installationId)
            packageId
        }
        var native: OfflineSession? = null
        var fullWipes = 0
        val service = OfflinePackageBridgeService(
            runtime = { facade },
            packageStore = store,
            sessionProvider = { native },
            installationId = { installation },
            executor = Executor { it.run() },
            clock = { now },
            onFullWipe = { fullWipes++ }
        )
        // The web-token download binds the SAME student that later holds the native session.
        assertEquals(OfflinePackageBridgeService.QUEUED, service.downloadOfflinePackage(requestJson(subjectId, accessToken = webJwt(userId.toString()))))
        native = OfflineSession(userId, "native-token", installation)

        assertEquals(OfflinePackageBridgeService.KEPT_NATIVE_SESSION, service.onWebSessionEnded())
        // Nothing to selectively invalidate (the binding IS the native student), and
        // the native session keeps owning its data.
        assertEquals(0, store.invalidations)
        assertEquals(1, store.size)
        assertEquals(0, store.wipeAllCalls)
        assertEquals(0, fullWipes)
        // State rows were reset, but the native binding still resolves the store record.
        assertEquals(OfflinePackageBridgeService.READY, service.offlinePackageStatus(packageId.toString()))
    }

    @Test
    fun `reset clears the runtime state without any store writes`() {
        val store = FakeStore()
        val facade = RecordingFacade { session, _, _ ->
            store.saveEnvelope(envelope(), session.studentId, session.installationId)
            packageId
        }
        var fullWipes = 0
        val service = OfflinePackageBridgeService(
            runtime = { facade },
            packageStore = store,
            sessionProvider = { null },
            installationId = { installation },
            executor = Executor { it.run() },
            clock = { now },
            onFullWipe = { fullWipes++ }
        )
        assertEquals(OfflinePackageBridgeService.QUEUED, service.downloadOfflinePackage(requestJson(subjectId, accessToken = webJwt(userId.toString()))))
        assertEquals(OfflinePackageBridgeService.READY, service.offlinePackageStatus(packageId.toString()))

        // Native auth-death reset: memory only — the application-level wipe owns the store.
        service.reset()
        assertEquals(0, store.wipeAllCalls)
        assertEquals(0, store.invalidations)
        assertEquals(1, store.size)
        assertEquals(0, fullWipes)
        // No download state, no web binding left → status degrades to absent.
        assertEquals(OfflinePackageBridgeService.ABSENT, service.offlinePackageStatus(packageId.toString()))
        assertEquals(OfflinePackageBridgeService.EMPTY_LIST_JSON, service.listOfflinePackages())
    }
}

// ===========================================================================
// Offline completion follow-up (Owner decisions 3, 6, 11) — the honest offline
// pre-check, the READ-ONLY request-status surface, the truthful stream percent
// and replacement-on-success.
// ===========================================================================

class OfflinePackageCompletionTest {

    private val userId = UUID.fromString("11111111-1111-1111-1111-111111111111")
    private val subjectId = UUID.fromString("22222222-2222-2222-2222-222222222222")
    private val otherSubjectId = UUID.fromString("33333333-3333-3333-3333-333333333333")
    private val oldPackageId = UUID.fromString("44444444-4444-4444-4444-444444444444")
    private val newPackageId = UUID.fromString("55555555-5555-5555-5555-555555555555")
    private val installation = "installation-a"
    private val now = Instant.parse("2026-12-01T12:00:00Z")
    private val session = OfflineSession(userId, "native-token", installation)

    private class CompletionFakeStore(initial: List<StoredOfflinePackage> = emptyList()) : com.cms.student.security.IOfflinePackageStore {
        private val records = initial.associateBy { it.envelope.manifest.packageId }.toMutableMap()
        var invalidations = 0
            private set

        private fun binding(record: StoredOfflinePackage, userId: UUID, installationId: String) =
            record.envelope.manifest.userId == userId && record.envelope.manifest.installationId == installationId

        override fun saveEnvelope(envelope: com.cms.student.security.OfflinePackageEnvelope, userId: UUID, installationId: String) {
            records[envelope.manifest.packageId] = StoredOfflinePackage(1, envelope, RevocationStatus.ACTIVE, Instant.now(), emptyList())
        }

        override fun load(packageId: UUID, userId: UUID, installationId: String): StoredOfflinePackage? =
            records[packageId]?.takeIf { binding(it, userId, installationId) }

        override fun listAll(userId: UUID, installationId: String): List<StoredOfflinePackage> =
            records.values.filter { binding(it, userId, installationId) }.sortedByDescending { it.envelope.manifest.issuedAt }

        override fun replaceQuestionIndex(packageId: UUID, questionIds: Collection<UUID>, userId: UUID, installationId: String) = Unit
        override fun recordImageOmissionSummary(packageId: UUID, omittedImageCount: Int, userId: UUID, installationId: String) = Unit
        override fun recordAnswer(answer: OfflineAnswer, userId: UUID, installationId: String): Boolean = false
        override fun pendingAnswers(packageId: UUID, userId: UUID, installationId: String): List<OfflineAnswer> =
            load(packageId, userId, installationId)?.answers?.filterNot { it.synced } ?: emptyList()
        override fun markAnswersSynced(packageId: UUID, localAttemptIds: Collection<UUID>, userId: UUID, installationId: String) = Unit
        override fun acknowledgeAnswers(accepted: List<OfflineAnswer>, userId: UUID, installationId: String) = Unit
        override fun updateConfirmedStatus(packageId: UUID, status: RevocationStatus, confirmedAt: Instant?, userId: UUID, installationId: String) = Unit
        override fun invalidate(packageId: UUID, userId: UUID, installationId: String) {
            val record = records[packageId] ?: return
            if (binding(record, userId, installationId) && records.remove(packageId) != null) invalidations++
        }
        override fun wipeAll() = records.clear()
        override fun totalBytes(): Long = 0L
    }

    private fun envelope(
        pkgId: UUID,
        owner: UUID = userId,
        subjects: List<UUID> = listOf(subjectId),
        issuedAt: Instant = now.minusSeconds(600),
        expiresAt: Instant = now.plusSeconds(3600)
    ) = com.cms.student.security.OfflinePackageEnvelope(
        com.cms.student.security.OfflinePackageManifest(pkgId, owner, installation, 1, subjects, issuedAt, expiresAt, "nonce", "aad", "signature"),
        "ciphertext", "tag", "wrapped", "release-token"
    )

    private fun stored(
        pkgId: UUID,
        subjects: List<UUID> = listOf(subjectId),
        status: RevocationStatus = RevocationStatus.ACTIVE,
        issuedAt: Instant = now.minusSeconds(600),
        expiresAt: Instant = now.plusSeconds(3600),
        answers: List<OfflineAnswer> = emptyList()
    ): StoredOfflinePackage = StoredOfflinePackage(1, envelope(pkgId, subjects = subjects, issuedAt = issuedAt, expiresAt = expiresAt), status, now, answers)

    private fun pendingAnswerFor(pkgId: UUID): OfflineAnswer = OfflineAnswer(
        localAttemptId = UUID.randomUUID(), packageId = pkgId, questionId = UUID.randomUUID(),
        selectedOptionId = UUID.randomUUID(), answeredAt = now, durationSeconds = 10,
        installationId = installation, synced = false
    )

    private fun service(
        runtime: () -> AuthenticatedOfflineRuntimeFacade? = { null },
        store: CompletionFakeStore = CompletionFakeStore(),
        executor: Executor = Executor { it.run() },
        networkAvailable: () -> Boolean = { true }
    ): OfflinePackageBridgeService = OfflinePackageBridgeService(
        runtime = runtime,
        packageStore = store,
        sessionProvider = { session },
        installationId = { installation },
        executor = executor,
        clock = { now },
        combinedUsedBytes = { -1L },
        networkAvailable = networkAvailable
    )

    private fun request(subject: UUID = subjectId): String = """{"subjectId":"$subject"}"""

    /** A coordinator-shaped facade: persists the envelope (like the real one) and streams the percent. */
    private class PersistingProgressFacade(
        private val store: CompletionFakeStore,
        private val newPackageId: UUID,
        private val subjects: List<UUID>,
        private val freshEnvelope: com.cms.student.security.OfflinePackageEnvelope,
        private val percentTicks: List<Int> = emptyList()
    ) : AuthenticatedOfflineRuntimeFacade {
        var facadeCalls = 0
            private set

        override fun download(session: OfflineSession, subjectId: UUID?, examId: UUID?): UUID? {
            facadeCalls++
            store.saveEnvelope(freshEnvelope, session.studentId, session.installationId)
            return newPackageId
        }

        override fun downloadWithProgress(session: OfflineSession, subjectId: UUID?, examId: UUID?, onProgress: (Int) -> Unit): UUID? {
            facadeCalls++
            percentTicks.forEach(onProgress)
            store.saveEnvelope(freshEnvelope, session.studentId, session.installationId)
            return newPackageId
        }
    }

    // --- Owner decision 11: the honest offline fast-fail ---

    @Test
    fun `offline download attempt answers denied_offline without touching the network`() {
        val store = CompletionFakeStore()
        var facadeCalls = 0
        val runtime = {
            object : AuthenticatedOfflineRuntimeFacade {
                override fun download(session: OfflineSession, subjectId: UUID?, examId: UUID?): UUID? {
                    facadeCalls++
                    return null
                }
            }
        }
        val service = service(runtime = runtime, store = store, networkAvailable = { false })
        assertEquals(OfflinePackageBridgeService.DENIED_OFFLINE, service.downloadOfflinePackage(request()))
        assertEquals(0, facadeCalls)
        assertEquals(0, store.invalidations)
    }

    @Test
    fun `offline with a usable stored package still answers ready from the store fast path`() {
        val store = CompletionFakeStore(listOf(stored(newPackageId)))
        val service = service(store = store, networkAvailable = { false })
        assertEquals(OfflinePackageBridgeService.READY, service.downloadOfflinePackage(request()))
        // The stored package is also openable offline (the pre-check never blocks reads).
        assertEquals(OfflinePackageBridgeService.READY, service.offlinePackageRequestStatus(request()))
    }

    // --- Owner decision 3: the READ-ONLY request-status surface ---

    @Test
    fun `request status surfaces the in-flight percent and never starts a download`() {
        val store = CompletionFakeStore()
        var observedMidDownload: String? = null
        lateinit var service: OfflinePackageBridgeService
        val runtime = {
            object : AuthenticatedOfflineRuntimeFacade {
                override fun download(session: OfflineSession, subjectId: UUID?, examId: UUID?): UUID? = newPackageId
                override fun downloadWithProgress(session: OfflineSession, subjectId: UUID?, examId: UUID?, onProgress: (Int) -> Unit): UUID? {
                    onProgress(42)
                    observedMidDownload = service.offlinePackageRequestStatus(request())
                    store.saveEnvelope(envelope(newPackageId), session.studentId, session.installationId)
                    return newPackageId
                }
            }
        }
        service = service(runtime = runtime, store = store)
        assertEquals(OfflinePackageBridgeService.QUEUED, service.downloadOfflinePackage(request()))
        assertEquals("downloading:42", observedMidDownload)
        // Terminal state after success.
        assertEquals(OfflinePackageBridgeService.READY, service.offlinePackageRequestStatus(request()))
    }

    @Test
    fun `request status without a percent stays indeterminate`() {
        val store = CompletionFakeStore()
        lateinit var service: OfflinePackageBridgeService
        val runtime = {
            object : AuthenticatedOfflineRuntimeFacade {
                override fun download(session: OfflineSession, subjectId: UUID?, examId: UUID?): UUID? = newPackageId
                override fun downloadWithProgress(session: OfflineSession, subjectId: UUID?, examId: UUID?, onProgress: (Int) -> Unit): UUID? {
                    onProgress(7)
                    assertEquals("downloading:7", service.offlinePackageRequestStatus(request()))
                    store.saveEnvelope(envelope(newPackageId), session.studentId, session.installationId)
                    return newPackageId
                }
            }
        }
        service = service(runtime = runtime, store = store)
        assertEquals(OfflinePackageBridgeService.QUEUED, service.downloadOfflinePackage(request()))
        assertEquals(OfflinePackageBridgeService.READY, service.offlinePackageRequestStatus(request()))
    }

    @Test
    fun `request status is read-only for the encrypted store fast path`() {
        var facadeCalls = 0
        val runtime = {
            object : AuthenticatedOfflineRuntimeFacade {
                override fun download(session: OfflineSession, subjectId: UUID?, examId: UUID?): UUID? {
                    facadeCalls++
                    return null
                }
            }
        }
        val store = CompletionFakeStore(
            listOf(
                stored(newPackageId),
                stored(UUID.randomUUID(), subjects = listOf(otherSubjectId), expiresAt = now.minusSeconds(60))
            )
        )
        val service = service(runtime = runtime, store = store)
        // Active + unexpired stored package covering the subject.
        assertEquals(OfflinePackageBridgeService.READY, service.offlinePackageRequestStatus(request()))
        // Polling NEVER started a download.
        assertEquals(0, facadeCalls)
        assertEquals(0, store.invalidations)
        // A different subject with only an expired record answers absent (nothing usable).
        assertEquals(OfflinePackageBridgeService.ABSENT, service.offlinePackageRequestStatus(request(otherSubjectId)))
    }

    @Test
    fun `request status names a server-confirmed revocation`() {
        val store = CompletionFakeStore(listOf(stored(newPackageId, status = RevocationStatus.REVOKED)))
        val service = service(store = store)
        assertEquals(OfflinePackageBridgeService.REVOKED, service.offlinePackageRequestStatus(request()))
    }

    @Test
    fun `request status does not treat unknown or expired records as usable`() {
        val unknown = stored(newPackageId, status = RevocationStatus.UNKNOWN)
        val service = service(store = CompletionFakeStore(listOf(unknown)))
        assertEquals(OfflinePackageBridgeService.ABSENT, service.offlinePackageRequestStatus(request()))

        val expired = stored(newPackageId, expiresAt = now)
        val expiredService = service(store = CompletionFakeStore(listOf(expired)))
        assertEquals(OfflinePackageBridgeService.ABSENT, expiredService.offlinePackageRequestStatus(request()))
    }

    @Test
    fun `request status stored verdict overrides stale in-memory ready and newest overlap wins`() {
        val unknown = stored(oldPackageId, status = RevocationStatus.UNKNOWN)
        val service = service(
            runtime = {
                object : AuthenticatedOfflineRuntimeFacade {
                    override fun download(session: OfflineSession, subjectId: UUID?, examId: UUID?): UUID? = newPackageId
                }
            },
            store = CompletionFakeStore(listOf(unknown))
        )
        assertEquals(OfflinePackageBridgeService.QUEUED, service.downloadOfflinePackage(request()))
        // The synchronous fake runtime publishes an in-memory READY state; the
        // persisted UNKNOWN verdict still means there is no usable package.
        assertEquals(OfflinePackageBridgeService.ABSENT, service.offlinePackageRequestStatus(request()))

        val active = stored(newPackageId, issuedAt = now.minusSeconds(120))
        val olderRevoked = stored(oldPackageId, status = RevocationStatus.REVOKED, issuedAt = now.minusSeconds(600))
        val overlapService = service(store = CompletionFakeStore(listOf(olderRevoked, active)))
        assertEquals(OfflinePackageBridgeService.READY, overlapService.offlinePackageRequestStatus(request()))
        val newerRevoked = stored(oldPackageId, status = RevocationStatus.REVOKED, issuedAt = now.minusSeconds(60))
        val reversedOverlapService = service(store = CompletionFakeStore(listOf(active, newerRevoked)))
        assertEquals(OfflinePackageBridgeService.REVOKED, reversedOverlapService.offlinePackageRequestStatus(request()))
    }

    @Test
    fun `request status keeps a terminal failure observable until the next attempt`() {
        val store = CompletionFakeStore()
        val runtime = {
            object : AuthenticatedOfflineRuntimeFacade {
                override fun download(session: OfflineSession, subjectId: UUID?, examId: UUID?): UUID? =
                    throw OfflineTransportException(null, message = "offline")
            }
        }
        val service = service(runtime = runtime, store = store)
        assertEquals(OfflinePackageBridgeService.QUEUED, service.downloadOfflinePackage(request()))
        assertEquals("error:network", service.offlinePackageRequestStatus(request()))
        // Still observable on the next poll — unlike downloadOfflinePackage, the
        // read-only surface never clears it (the retry does).
        assertEquals("error:network", service.offlinePackageRequestStatus(request()))
    }

    @Test
    fun `request status rejects malformed requests with invalid_args`() {
        val service = service()
        assertEquals(OfflinePackageBridgeService.INVALID_ARGS, service.offlinePackageRequestStatus("not-json"))
        assertEquals(OfflinePackageBridgeService.INVALID_ARGS, service.offlinePackageRequestStatus(null))
        assertEquals(OfflinePackageBridgeService.INVALID_ARGS, service.offlinePackageRequestStatus("{}"))
    }

    // --- Owner decision 6: replacement-on-success ---

    @Test
    fun `a successful re-download supersedes the older overlapping package`() {
        // The re-download scenario: the OLD package expired (that's why the student
        // re-downloads) — the store fast path is skipped and the download runs.
        val old = stored(oldPackageId, expiresAt = now.minusSeconds(60))
        val store = CompletionFakeStore(listOf(old))
        val facade = PersistingProgressFacade(store, newPackageId, listOf(subjectId), envelope(newPackageId), percentTicks = listOf(25, 60, 90))
        val service = service(runtime = { facade }, store = store)
        assertEquals(OfflinePackageBridgeService.QUEUED, service.downloadOfflinePackage(request()))
        assertEquals(OfflinePackageBridgeService.READY, service.offlinePackageStatus(newPackageId.toString()))
        // The OLD overlapping package is gone — no stale duplicate row.
        assertEquals(OfflinePackageBridgeService.ABSENT, service.offlinePackageStatus(oldPackageId.toString()))
        assertEquals(1, store.invalidations)
    }

    @Test
    fun `an older package holding unsynced answers is NEVER auto-deleted`() {
        // The old package expired while answers were still unsynced — the row (and
        // its answers) must survive the replacement until the student confirms.
        val old = stored(oldPackageId, expiresAt = now.minusSeconds(60), answers = listOf(pendingAnswerFor(oldPackageId)))
        val store = CompletionFakeStore(listOf(old))
        val facade = PersistingProgressFacade(store, newPackageId, listOf(subjectId), envelope(newPackageId))
        val service = service(runtime = { facade }, store = store)
        assertEquals(OfflinePackageBridgeService.QUEUED, service.downloadOfflinePackage(request()))
        assertEquals(OfflinePackageBridgeService.READY, service.offlinePackageStatus(newPackageId.toString()))
        // The old row (and its unsynced answers) survives until the student confirms:
        // an expired record answers `absent` on the per-id status (honest — it is
        // not usable offline anymore) but is STILL LISTED with its pending answers.
        assertTrue(service.listOfflinePackages().contains(oldPackageId.toString()))
        assertEquals(OfflinePackageBridgeService.CONFIRM_REQUIRED, service.removeOfflinePackage(oldPackageId.toString()))
        assertEquals(0, store.invalidations)
    }

    @Test
    fun `a non-overlapping subject's package is never superseded`() {
        val other = stored(UUID.randomUUID(), subjects = listOf(otherSubjectId))
        val store = CompletionFakeStore(listOf(other))
        val facade = PersistingProgressFacade(store, newPackageId, listOf(subjectId), envelope(newPackageId))
        val service = service(runtime = { facade }, store = store)
        assertEquals(OfflinePackageBridgeService.QUEUED, service.downloadOfflinePackage(request()))
        assertEquals(OfflinePackageBridgeService.READY, service.offlinePackageRequestStatus(request()))
        assertEquals(OfflinePackageBridgeService.READY, service.offlinePackageRequestStatus(request(otherSubjectId)))
        assertEquals(0, store.invalidations)
    }
}
