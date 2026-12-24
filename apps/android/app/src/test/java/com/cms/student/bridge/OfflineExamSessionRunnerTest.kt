package com.cms.student.bridge

import com.cms.student.security.OfflineAnswer
import com.cms.student.security.OfflineAnswerResult
import com.cms.student.security.OfflineMatchingItem
import com.cms.student.security.OfflineMatchingPayload
import com.cms.student.security.OfflinePackageEnvelope
import com.cms.student.security.OfflinePackageManifest
import com.cms.student.security.OfflineQuestion
import com.cms.student.security.OfflineQuestionImage
import com.cms.student.security.OfflineQuestionOption
import com.cms.student.security.OfflineSession
import com.cms.student.security.OfflineSyncDisposition
import com.cms.student.security.OfflineSyncOutcome
import com.cms.student.security.OfflineSyncResult
import com.cms.student.security.RevocationStatus
import com.cms.student.security.StoredOfflinePackage
import com.google.gson.JsonParser
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W3 (UX 2A) JVM tests for [OfflineExamSessionRunner] — the pure state machine
 * OfflineExamWebActivity delegates to. All runtime seams are recording fakes
 * (exactly the lambdas the activity builds over its resolved binding); the store
 * fake mirrors OfflinePackageBridgeServiceTest's binding-checked in-memory store.
 */
class OfflineExamSessionRunnerTest {

    private val userId = UUID.fromString("11111111-1111-1111-1111-111111111111")
    private val subjectId = UUID.fromString("22222222-2222-4222-8222-222222222222")
    private val packageId = UUID.fromString("55555555-5555-5555-5555-555555555555")
    private val questionId = UUID.fromString("aaaaaaaa-1111-4222-8333-444444444444")
    private val optionId = UUID.fromString("bbbbbbbb-1111-4222-8333-444444444444")
    private val optionIdB = UUID.fromString("bbbbbbbb-2222-4222-8333-444444444444")
    private val installation = "installation-a"
    private val now = Instant.parse("2026-12-01T12:00:00Z")
    private val session = OfflineSession(userId, "native-token", installation)

    // ------------------------------------------------------------------
    // Fakes
    // ------------------------------------------------------------------

    /** Binding-checked in-memory store with a load counter (absent-path assertions). */
    private class FakeStore(initial: List<StoredOfflinePackage> = emptyList()) : com.cms.student.security.IOfflinePackageStore {
        private val records = initial.associateBy { it.envelope.manifest.packageId }.toMutableMap()
        var loadCalls = 0
        var wipeAllCalls = 0
            private set

        val size: Int get() = records.size

        private fun binding(record: StoredOfflinePackage, userId: UUID, installationId: String) =
            record.envelope.manifest.userId == userId && record.envelope.manifest.installationId == installationId

        override fun saveEnvelope(envelope: OfflinePackageEnvelope, userId: UUID, installationId: String) {
            records[envelope.manifest.packageId] = StoredOfflinePackage(1, envelope, RevocationStatus.UNKNOWN, null, emptyList())
        }

        override fun load(packageId: UUID, userId: UUID, installationId: String): StoredOfflinePackage? {
            loadCalls++
            return records[packageId]?.takeIf { binding(it, userId, installationId) }
        }

        override fun listAll(userId: UUID, installationId: String): List<StoredOfflinePackage> =
            records.values.filter { binding(it, userId, installationId) }.sortedByDescending { it.envelope.manifest.issuedAt }

        override fun replaceQuestionIndex(packageId: UUID, questionIds: Collection<UUID>, userId: UUID, installationId: String) = Unit

        /** W3 (incomplete images): the runner never parses plaintext; no-op default for the new store seam. */
        override fun recordImageOmissionSummary(packageId: UUID, omittedImageCount: Int, userId: UUID, installationId: String) = Unit

        override fun recordAnswer(answer: OfflineAnswer, userId: UUID, installationId: String): Boolean = false

        override fun pendingAnswers(packageId: UUID, userId: UUID, installationId: String): List<OfflineAnswer> = emptyList()

        override fun markAnswersSynced(packageId: UUID, localAttemptIds: Collection<UUID>, userId: UUID, installationId: String) = Unit

        /** F4 — the runner syncs through the runtime facade, never through the store. */
        override fun acknowledgeAnswers(accepted: List<OfflineAnswer>, userId: UUID, installationId: String) = Unit

        override fun updateConfirmedStatus(packageId: UUID, status: RevocationStatus, confirmedAt: Instant?, userId: UUID, installationId: String) = Unit

        override fun invalidate(packageId: UUID, userId: UUID, installationId: String) = Unit

        /** Phase P (containment): counted wipe — the runner never calls it, the
         *  count stays 0 and proves no hidden full-wipe path exists. */
        override fun wipeAll() {
            wipeAllCalls++
            records.clear()
        }
        override fun totalBytes(): Long = 0L
    }

    /** One recorded capture facade call (package, question, option, duration). */
    private data class CaptureCall(val pkg: UUID, val question: UUID, val option: UUID, val duration: Int)

    /** F4 — one recorded structured capture call. */
    private data class StructuredCall(val pkg: UUID, val question: UUID, val capture: ExamAnswerCapture, val duration: Int)

    /** Recording facade standing in for the activity's AuthenticatedOfflineRuntime lambdas. */
    private class RuntimeFakes(questions: List<OfflineQuestion>, pending: List<OfflineAnswer>) {
        var openOnlineResult: List<OfflineQuestion>? = questions
        var continueOfflineResult: List<OfflineQuestion>? = null
        var captureResult = true
        var captureThrows = false
        var structuredCaptureResult = true
        var structuredCaptureThrows = false
        var syncOutcome = OfflineSyncOutcome(OfflineSyncDisposition.SYNCED)
        var syncThrows = false
        val captureCalls = mutableListOf<CaptureCall>()
        val structuredCalls = mutableListOf<StructuredCall>()
        var openOnlineCalls = 0
        var continueOfflineCalls = 0
        var pendingCalls = 0
        var syncCalls = 0
        val pending: List<OfflineAnswer> = pending
    }

    private fun runner(
        store: com.cms.student.security.IOfflinePackageStore,
        session: OfflineSession?,
        fakes: RuntimeFakes,
        executor: Executor = Executor { it.run() }
    ): OfflineExamSessionRunner = OfflineExamSessionRunner(
        packageId = packageId,
        session = session,
        store = store,
        openOnline = { pkg, subject ->
            fakes.openOnlineCalls++
            assertEquals(packageId, pkg)
            assertEquals(subjectId, subject)
            fakes.openOnlineResult
        },
        continueOffline = { _, _ ->
            fakes.continueOfflineCalls++
            fakes.continueOfflineResult
        },
        captureAnswer = { pkg, question, option, duration ->
            if (fakes.captureThrows) error("boom")
            fakes.captureCalls.add(CaptureCall(pkg, question, option, duration))
            fakes.captureResult
        },
        pendingAnswers = { _ ->
            fakes.pendingCalls++
            fakes.pending
        },
        sync = { _ ->
            fakes.syncCalls++
            if (fakes.syncThrows) error("boom")
            fakes.syncOutcome
        },
        executor = executor,
        clock = { now },
        structuredCapture = { pkg, question, capture, duration ->
            if (fakes.structuredCaptureThrows) error("boom")
            fakes.structuredCalls.add(StructuredCall(pkg, question, capture, duration))
            fakes.structuredCaptureResult
        }
    )

    // ------------------------------------------------------------------
    // Fixtures
    // ------------------------------------------------------------------

    private fun questions(): List<OfflineQuestion> = listOf(
        OfflineQuestion(
            id = questionId,
            text = "ما هو العرض الكلاسيكي لاحتشاء العضلة القلبية؟",
            type = "Mcq",
            difficulty = "medium",
            tags = listOf("cardiology"),
            options = listOf(
                OfflineQuestionOption(optionId, "A", "ألم صدري ضاغط"),
                OfflineQuestionOption(UUID.randomUUID(), "B", "طنين في الأذن")
            )
        )
    )

    /** F3 — content-complete questions in every shape the runner must pass through untouched. */
    private fun v2Questions(): List<OfflineQuestion> = listOf(
        OfflineQuestion(
            id = questionId,
            text = "سؤال غني",
            type = "Mcq",
            difficulty = "Hard",
            tags = listOf("cardiology"),
            options = listOf(
                OfflineQuestionOption(optionId, "A", "ألم صدري ضاغط", textHtml = "<b>ألم</b>", imageUrl = "data:image/png;base64,AAAA"),
                OfflineQuestionOption(UUID.randomUUID(), "B", "طنين في الأذن")
            ),
            textHtml = "<p>نص غني</p>",
            year = 2024,
            paragraphTag = "قلب",
            reference = "مرجع",
            explanation = "شرح",
            explanationHtml = "<p>شرح</p>",
            images = listOf(
                OfflineQuestionImage(
                    id = UUID.fromString("99999999-9999-4999-8999-999999999999"),
                    imageUrl = "data:image/png;base64,iVBORw0KGgo",
                    altText = "وصف",
                    caption = "تعليق",
                    sortOrder = 2
                )
            ),
            omittedImageCount = 1
        ),
        OfflineQuestion(
            id = UUID.fromString("cccccccc-cccc-4ccc-8ccc-cccccccccccc"),
            text = "صل كل عضلة بعصبها",
            type = "Matching",
            difficulty = "Easy",
            tags = emptyList(),
            options = emptyList(),
            matching = OfflineMatchingPayload(
                prompts = listOf(
                    OfflineMatchingItem(UUID.fromString("11111111-1111-4111-8111-111111111111"), "أ", 0),
                    OfflineMatchingItem(UUID.fromString("22222222-2222-4222-8222-222222222222"), "ب", 1)
                ),
                targets = listOf(
                    OfflineMatchingItem(UUID.fromString("33333333-3333-4333-8333-333333333333"), "س", 0),
                    OfflineMatchingItem(UUID.fromString("44444444-4444-4444-8444-444444444444"), "ص", 1)
                ),
                allowMultiMap = false,
                promptNumbering = "digits",
                targetNumbering = null
            )
        ),
        OfflineQuestion(
            id = UUID.fromString("dddddddd-dddd-4ddd-8ddd-dddddddddddd"),
            text = "اكتب مقالاً",
            type = "Essay",
            difficulty = "Hard",
            tags = emptyList(),
            options = emptyList()
        )
    )

    private fun pendingAnswer(question: UUID = questionId, option: UUID = optionId): OfflineAnswer = OfflineAnswer(
        localAttemptId = UUID.randomUUID(),
        packageId = packageId,
        questionId = question,
        selectedOptionId = option,
        answeredAt = now,
        durationSeconds = 12,
        installationId = installation,
        synced = false
    )

    private fun storedPackage(
        expiresAt: Instant = now.plusSeconds(3600),
        subjects: List<UUID> = listOf(subjectId),
        contentVersion: Int = 1
    ): StoredOfflinePackage {
        val envelope = OfflinePackageEnvelope(
            OfflinePackageManifest(packageId, userId, installation, contentVersion, subjects, now.minusSeconds(60), expiresAt, "nonce", "aad", "signature"),
            "ciphertext", "tag", "wrapped", "release-token"
        )
        return StoredOfflinePackage(1, envelope, RevocationStatus.ACTIVE, now, emptyList())
    }

    // ------------------------------------------------------------------
    // State machine — absent / denied_session / denied_package / ready
    // ------------------------------------------------------------------

    @Test
    fun `an absent store record denies with absent before any runtime work`() {
        val store = FakeStore()
        val fakes = RuntimeFakes(questions(), listOf(pendingAnswer()))
        val runner = runner(store, session, fakes)
        runner.start()
        assertEquals(OfflineExamSessionRunner.DENIED_ABSENT, (runner.stateSnapshot() as ExamPayloadState.Denied).code)
        assertEquals(1, store.loadCalls)
        assertEquals(0, fakes.openOnlineCalls)
        assertEquals(0, fakes.continueOfflineCalls)
    }

    @Test
    fun `a null session denies with denied_session before any store read`() {
        val store = FakeStore(listOf(storedPackage()))
        val fakes = RuntimeFakes(questions(), listOf(pendingAnswer()))
        val runner = runner(store, null, fakes)
        runner.start()
        assertEquals(OfflineExamSessionRunner.DENIED_SESSION, (runner.stateSnapshot() as ExamPayloadState.Denied).code)
        assertEquals(0, store.loadCalls)
        assertEquals(0, fakes.openOnlineCalls)
    }

    @Test
    fun `a stored package with an unsupported content version denies with unsupported_version`() {
        val store = FakeStore(listOf(storedPackage(contentVersion = 3)))
        val fakes = RuntimeFakes(questions(), emptyList())
        val runner = runner(store, session, fakes)
        runner.start()
        assertEquals(
            OfflineExamSessionRunner.DENIED_UNSUPPORTED_VERSION,
            (runner.stateSnapshot() as ExamPayloadState.Denied).code
        )
        // Denied before any open attempt — the coordinator would fail closed anyway.
        assertEquals(0, fakes.openOnlineCalls)
        assertEquals(0, fakes.continueOfflineCalls)
    }

    @Test
    fun `a content-complete v2 payload serializes the new fields camelCase and never synthesizes matching`() {
        val store = FakeStore(listOf(storedPackage(contentVersion = 2)))
        val fakes = RuntimeFakes(v2Questions(), emptyList())
        val runner = runner(store, session, fakes)
        runner.start()
        val ready = runner.stateSnapshot() as ExamPayloadState.Ready
        val root = JsonParser.parseString(ready.json).asJsonObject
        val rich = root.get("questions").asJsonArray[0].asJsonObject
        assertEquals("<p>نص غني</p>", rich.get("textHtml").asString)
        assertEquals(2024, rich.get("year").asInt)
        assertEquals("قلب", rich.get("paragraphTag").asString)
        assertEquals("مرجع", rich.get("reference").asString)
        assertEquals("شرح", rich.get("explanation").asString)
        assertEquals("<p>شرح</p>", rich.get("explanationHtml").asString)
        // An Mcq question carries NO matching key — the payload never synthesizes one.
        assertFalse("matching must never be synthesized for a non-matching question", rich.has("matching"))
        val option = rich.get("options").asJsonArray[0].asJsonObject
        assertEquals("<b>ألم</b>", option.get("textHtml").asString)
        assertEquals("data:image/png;base64,AAAA", option.get("imageUrl").asString)
        val image = rich.get("images").asJsonArray.single().asJsonObject
        assertEquals("data:image/png;base64,iVBORw0KGgo", image.get("imageUrl").asString)
        assertEquals("وصف", image.get("altText").asString)
        assertEquals("تعليق", image.get("caption").asString)
        assertEquals(2, image.get("sortOrder").asInt)
        assertEquals(1, rich.get("omittedImageCount").asInt)

        val matching = root.get("questions").asJsonArray[1].asJsonObject
        val matchingPayload = matching.get("matching").asJsonObject
        assertEquals("digits", matchingPayload.get("promptNumbering").asString)
        assertFalse(matchingPayload.get("allowMultiMap").asBoolean)
        assertFalse(matchingPayload.has("targetNumbering")) // null fields are omitted, never JSON null
        val prompt = matchingPayload.get("prompts").asJsonArray[0].asJsonObject
        assertEquals("أ", prompt.get("text").asString)
        assertEquals(0, prompt.get("sortOrder").asInt)
        assertEquals(2, matchingPayload.get("targets").asJsonArray.size())

        // The Essay row keeps the legacy shape: no optional keys, empty images, zero omissions.
        val essay = root.get("questions").asJsonArray[2].asJsonObject
        assertFalse(essay.has("matching"))
        assertFalse(essay.has("textHtml"))
        assertFalse(essay.has("explanation"))
        assertEquals(0, essay.get("images").asJsonArray.size())
        assertEquals(0, essay.get("omittedImageCount").asInt)
    }

    @Test
    fun `openOnline success publishes a ready payload with pending answers`() {
        val store = FakeStore(listOf(storedPackage()))
        val fakes = RuntimeFakes(questions(), listOf(pendingAnswer()))
        val runner = runner(store, session, fakes)
        runner.start()
        val ready = runner.stateSnapshot() as ExamPayloadState.Ready
        val root = JsonParser.parseString(ready.json).asJsonObject
        assertEquals(packageId.toString(), root.get("packageId").asString)
        assertEquals(listOf(subjectId.toString()), root.get("subjectIds").asJsonArray.map { it.asString })
        assertEquals(now.plusSeconds(3600).toString(), root.get("expiresAt").asString)
        val question = root.get("questions").asJsonArray.single().asJsonObject
        assertEquals(questionId.toString(), question.get("id").asString)
        assertEquals("ما هو العرض الكلاسيكي لاحتشاء العضلة القلبية؟", question.get("text").asString)
        assertEquals("Mcq", question.get("type").asString)
        assertEquals("medium", question.get("difficulty").asString)
        assertEquals(listOf("cardiology"), question.get("tags").asJsonArray.map { it.asString })
        val option = question.get("options").asJsonArray[0].asJsonObject
        assertEquals(optionId.toString(), option.get("id").asString)
        assertEquals("A", option.get("letter").asString)
        assertEquals("ألم صدري ضاغط", option.get("text").asString)
        val pending = root.get("pendingAnswers").asJsonArray.single().asJsonObject
        assertEquals(questionId.toString(), pending.get("questionId").asString)
        assertEquals(optionId.toString(), pending.get("selectedOptionId").asString)
        // Online opening won: the offline continuation was never attempted.
        assertEquals(1, fakes.openOnlineCalls)
        assertEquals(0, fakes.continueOfflineCalls)
        assertEquals(1, fakes.pendingCalls)
    }

    @Test
    fun `official exam is denied when online opening fails and offline fallback is never called`() {
        val store = FakeStore(listOf(storedPackage()))
        val fakes = RuntimeFakes(questions(), emptyList())
        fakes.openOnlineResult = null
        fakes.continueOfflineResult = questions()
        val runner = runner(store, session, fakes)
        runner.start()
        assertEquals(
            OfflineExamSessionRunner.DENIED_ONLINE_REQUIRED,
            (runner.stateSnapshot() as ExamPayloadState.Denied).code
        )
        assertEquals(1, fakes.openOnlineCalls)
        assertEquals(0, fakes.continueOfflineCalls)
    }

    @Test
    fun `a pending ordering answer restores its exact ordered sequence in the payload`() {
        // W1a — the student's arrangement must round-trip through the web-contract
        // payload VERBATIM: the restored sequence is what the page re-renders.
        val studentOrder = listOf(optionIdB, optionId)
        val pending = pendingAnswer().copy(selectedOptionId = null, orderedOptionIds = studentOrder)
        val store = FakeStore(listOf(storedPackage()))
        val fakes = RuntimeFakes(questions(), listOf(pending))
        val runner = runner(store, session, fakes)
        runner.start()
        val ready = runner.stateSnapshot() as ExamPayloadState.Ready
        val root = JsonParser.parseString(ready.json).asJsonObject
        val pendingJson = root.get("pendingAnswers").asJsonArray.single().asJsonObject
        assertEquals(questionId.toString(), pendingJson.get("questionId").asString)
        assertEquals(studentOrder.map(UUID::toString), pendingJson.getAsJsonArray("orderedOptionIds").map { it.asString })
        assertFalse("exactly one shape: the sibling payload keys are omitted", pendingJson.has("selectedOptionId"))
        assertFalse(pendingJson.has("selectedOptionIds"))
        assertFalse(pendingJson.has("matchingPairs"))
        assertFalse(pendingJson.has("essayText"))
    }

    @Test
    fun `online package rejection denies without trying a locally cached official exam`() {
        val store = FakeStore(listOf(storedPackage()))
        val fakes = RuntimeFakes(questions(), emptyList())
        fakes.openOnlineResult = null
        fakes.continueOfflineResult = null
        val runner = runner(store, session, fakes)
        runner.start()
        assertEquals(OfflineExamSessionRunner.DENIED_ONLINE_REQUIRED, (runner.stateSnapshot() as ExamPayloadState.Denied).code)
        assertEquals(1, fakes.openOnlineCalls)
        assertEquals(0, fakes.continueOfflineCalls)
    }

    @Test
    fun `an expired manifest denies without attempting any open`() {
        val store = FakeStore(listOf(storedPackage(expiresAt = now.minusSeconds(1))))
        val fakes = RuntimeFakes(questions(), emptyList())
        val runner = runner(store, session, fakes)
        runner.start()
        assertEquals(OfflineExamSessionRunner.DENIED_PACKAGE, (runner.stateSnapshot() as ExamPayloadState.Denied).code)
        assertEquals(1, store.loadCalls)
        assertEquals(0, fakes.openOnlineCalls)
        assertEquals(0, fakes.continueOfflineCalls)
    }

    @Test
    fun `a store record without allowed subjects denies with denied_package`() {
        val store = FakeStore(listOf(storedPackage(subjects = emptyList())))
        val fakes = RuntimeFakes(questions(), emptyList())
        val runner = runner(store, session, fakes)
        runner.start()
        assertEquals(OfflineExamSessionRunner.DENIED_PACKAGE, (runner.stateSnapshot() as ExamPayloadState.Denied).code)
        assertEquals(0, fakes.openOnlineCalls)
    }

    @Test
    fun `a throwing store read denies closed instead of surfacing`() {
        val fakes = RuntimeFakes(questions(), emptyList())
        val runner = runner(ThrowingStore(), session, fakes)
        runner.start()
        assertEquals(OfflineExamSessionRunner.DENIED_ABSENT, (runner.stateSnapshot() as ExamPayloadState.Denied).code)
        assertEquals(0, fakes.openOnlineCalls)
    }

    // ------------------------------------------------------------------
    // Capture — facade passthrough + bound validation
    // ------------------------------------------------------------------

    @Test
    fun `capture passes ids and duration to the facade and returns its boolean`() {
        val store = FakeStore(listOf(storedPackage()))
        val fakes = RuntimeFakes(questions(), emptyList())
        val runner = runner(store, session, fakes)
        assertTrue(runner.captureAnswer(questionId, optionId, 30))
        assertEquals(listOf(CaptureCall(packageId, questionId, optionId, 30)), fakes.captureCalls)
        fakes.captureResult = false
        assertFalse(runner.captureAnswer(questionId, optionId, 30))
        assertEquals(2, fakes.captureCalls.size)
    }

    @Test
    fun `out of bounds duration fails closed without a facade call`() {
        val store = FakeStore(listOf(storedPackage()))
        val fakes = RuntimeFakes(questions(), emptyList())
        val runner = runner(store, session, fakes)
        assertFalse(runner.captureAnswer(questionId, optionId, -1))
        assertFalse(runner.captureAnswer(questionId, optionId, OfflineExamSessionRunner.MAX_DURATION_SECONDS + 1))
        assertTrue(fakes.captureCalls.isEmpty())
    }

    @Test
    fun `a throwing capture degrades to denied`() {
        val store = FakeStore(listOf(storedPackage()))
        val fakes = RuntimeFakes(questions(), emptyList())
        fakes.captureThrows = true
        val runner = runner(store, session, fakes)
        assertFalse(runner.captureAnswer(questionId, optionId, 5))
    }

    // ------------------------------------------------------------------
    // Submit — disposition mapping onto syncStatus
    // ------------------------------------------------------------------

    @Test
    fun `sync dispositions surface lowercase on syncStatus`() {
        val store = FakeStore(listOf(storedPackage()))
        val fakes = RuntimeFakes(questions(), emptyList())
        val runner = runner(store, session, fakes)
        assertEquals(OfflineExamSessionRunner.SYNC_IDLE, runner.syncStatus())
        OfflineSyncDisposition.entries.forEach { disposition ->
            fakes.syncOutcome = OfflineSyncOutcome(disposition)
            runner.requestSubmit()
            assertEquals(disposition.name.lowercase(), runner.syncStatus())
        }
        assertEquals(OfflineSyncDisposition.entries.size, fakes.syncCalls)
    }

    @Test
    fun `a throwing sync surfaces retryable_failure and keeps the answers local`() {
        val store = FakeStore(listOf(storedPackage()))
        val fakes = RuntimeFakes(questions(), emptyList())
        fakes.syncThrows = true
        val runner = runner(store, session, fakes)
        runner.requestSubmit()
        assertEquals("retryable_failure", runner.syncStatus())
    }

    // ------------------------------------------------------------------
    // F4 — structured capture passthrough + ack publication
    // ------------------------------------------------------------------

    @Test
    fun `structured capture passes the parsed capture to the facade and returns its boolean`() {
        val store = FakeStore(listOf(storedPackage()))
        val fakes = RuntimeFakes(questions(), emptyList())
        val runner = runner(store, session, fakes)
        val capture = ExamAnswerCapture(
            matchingPairs = listOf(
                com.cms.student.security.OfflineAnswerPair(
                    UUID.fromString("11111111-1111-4111-8111-111111111111"),
                    UUID.fromString("33333333-3333-4333-8333-333333333333")
                )
            )
        )
        assertTrue(runner.captureStructured(questionId, capture, 20))
        assertEquals(listOf(StructuredCall(packageId, questionId, capture, 20)), fakes.structuredCalls)
        assertTrue(fakes.captureCalls.isEmpty()) // the legacy single capture is never consulted
        fakes.structuredCaptureResult = false
        assertFalse(runner.captureStructured(questionId, capture, 20))
        assertEquals(2, fakes.structuredCalls.size)
    }

    @Test
    fun `structured capture out of bounds duration fails closed and a throw degrades to denied`() {
        val store = FakeStore(listOf(storedPackage()))
        val fakes = RuntimeFakes(questions(), emptyList())
        val runner = runner(store, session, fakes)
        val capture = ExamAnswerCapture(essayText = "نص")
        assertFalse(runner.captureStructured(questionId, capture, -1))
        assertFalse(runner.captureStructured(questionId, capture, OfflineExamSessionRunner.MAX_DURATION_SECONDS + 1))
        assertTrue(fakes.structuredCalls.isEmpty())
        fakes.structuredCaptureThrows = true
        assertFalse(runner.captureStructured(questionId, capture, 5))
    }

    @Test
    fun `structured capture passes an ordered arrangement to the facade verbatim`() {
        val store = FakeStore(listOf(storedPackage()))
        val fakes = RuntimeFakes(questions(), emptyList())
        val runner = runner(store, session, fakes)
        // W1a — the ordered SEQUENCE is the capture: the exact order the student
        // left (never sorted/distincted) reaches the runtime facade unchanged.
        val capture = ExamAnswerCapture(orderedOptionIds = listOf(optionIdB, optionId))
        assertTrue(runner.captureStructured(questionId, capture, 15))
        assertEquals(listOf(StructuredCall(packageId, questionId, capture, 15)), fakes.structuredCalls)
        assertTrue(fakes.captureCalls.isEmpty()) // the legacy single capture is never consulted
    }

    @Test
    fun `a sync with per-answer acks publishes the ack json in submission order`() {
        val store = FakeStore(listOf(storedPackage()))
        val fakes = RuntimeFakes(questions(), emptyList())
        fakes.syncOutcome = OfflineSyncOutcome(
            OfflineSyncDisposition.SYNCED,
            OfflineSyncResult(
                2, 1, 1, listOf("خطأ"),
                listOf(
                    OfflineAnswerResult(questionId, true),
                    OfflineAnswerResult(optionId, false, "الإجابة لا تنتمي إلى خيارات السؤال")
                )
            )
        )
        val runner = runner(store, session, fakes)
        assertEquals("", runner.syncAck()) // nothing before a sync settles
        runner.requestSubmit()
        val ack = JsonParser.parseString(runner.syncAck()).asJsonArray
        assertEquals(2, ack.size())
        assertEquals(questionId.toString(), ack[0].asJsonObject.get("questionId").asString)
        assertTrue(ack[0].asJsonObject.get("accepted").asBoolean)
        assertFalse(ack[0].asJsonObject.has("reason")) // an accepted entry carries no reason key
        assertEquals(optionId.toString(), ack[1].asJsonObject.get("questionId").asString)
        assertFalse(ack[1].asJsonObject.get("accepted").asBoolean)
        assertEquals("الإجابة لا تنتمي إلى خيارات السؤال", ack[1].asJsonObject.get("reason").asString)
    }

    @Test
    fun `a sync without per-answer acks publishes an empty ack`() {
        val store = FakeStore(listOf(storedPackage()))
        val fakes = RuntimeFakes(questions(), emptyList())
        fakes.syncOutcome = OfflineSyncOutcome(OfflineSyncDisposition.NETWORK_FAILURE)
        val runner = runner(store, session, fakes)
        runner.requestSubmit()
        assertEquals("network_failure", runner.syncStatus())
        assertEquals("", runner.syncAck())
    }

    /** A store whose load() throws — proves the runner's runCatching fail-closed posture. */
    private class ThrowingStore : com.cms.student.security.IOfflinePackageStore {
        override fun saveEnvelope(envelope: OfflinePackageEnvelope, userId: UUID, installationId: String) = Unit
        override fun load(packageId: UUID, userId: UUID, installationId: String): StoredOfflinePackage? = error("boom")
        override fun listAll(userId: UUID, installationId: String): List<StoredOfflinePackage> = emptyList()
        override fun replaceQuestionIndex(packageId: UUID, questionIds: Collection<UUID>, userId: UUID, installationId: String) = Unit
        /** W3 (incomplete images): the throwing store stays a no-op here (load is the only path under test). */
        override fun recordImageOmissionSummary(packageId: UUID, omittedImageCount: Int, userId: UUID, installationId: String) = Unit
        override fun recordAnswer(answer: OfflineAnswer, userId: UUID, installationId: String): Boolean = false
        override fun pendingAnswers(packageId: UUID, userId: UUID, installationId: String): List<OfflineAnswer> = emptyList()
        override fun markAnswersSynced(packageId: UUID, localAttemptIds: Collection<UUID>, userId: UUID, installationId: String) = Unit
        override fun acknowledgeAnswers(accepted: List<OfflineAnswer>, userId: UUID, installationId: String) = Unit
        override fun updateConfirmedStatus(packageId: UUID, status: RevocationStatus, confirmedAt: Instant?, userId: UUID, installationId: String) = Unit
        override fun invalidate(packageId: UUID, userId: UUID, installationId: String) = Unit
        override fun wipeAll() = Unit
        override fun totalBytes(): Long = 0L
    }
}
