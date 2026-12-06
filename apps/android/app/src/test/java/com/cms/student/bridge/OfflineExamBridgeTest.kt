package com.cms.student.bridge

import android.webkit.JavascriptInterface
import com.cms.student.security.OfflineAnswerLimits
import com.cms.student.shell.ShellUrlPolicy
import com.google.gson.JsonParser
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W3 (UX 2A) JVM tests for [OfflineExamBridge] — pure logic, no Robolectric (the
 * project does not use it). The current-URL provider is a fake lambda standing in
 * for `webView.url`, exactly like CmsJsBridgeTest; the payload provider / capture /
 * submit / sync-status seams are recording fakes standing in for the activity's
 * runner wiring.
 */
class OfflineExamBridgeTest {

    private val policy = ShellUrlPolicy.fromBaseUrl("https://app.cms.example.com")
        ?: error("fixture base URL must be usable")
    private val allowedUrl = "https://app.cms.example.com/offline-exam/55555555-5555-5555-5555-555555555555"
    private val packageId = "55555555-5555-5555-5555-555555555555"
    private val subjectId = "22222222-2222-4222-8222-222222222222"
    private val questionId = UUID.fromString("11111111-2222-4333-8444-555555555555")
    private val questionIdString = "11111111-2222-4333-8444-555555555555"
    private val optionId = UUID.fromString("aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee")
    private val optionIdString = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"
    private val otherOptionIdString = "99999999-8888-4777-8666-555555555555"

    private val captureCalls = mutableListOf<Triple<UUID, UUID, Int>>()
    private var captureResult = true
    private var captureThrows = false
    private var submitCount = 0
    private var submitThrows = false
    private var syncAnswer = OfflineExamSessionRunner.SYNC_IDLE
    private var syncThrows = false

    /** F4 — the structured-capture fake seam: one recorded call + its parsed capture. */
    private data class StructuredCaptureCall(val question: UUID, val capture: ExamAnswerCapture, val duration: Int)
    private val structuredCaptureCalls = mutableListOf<StructuredCaptureCall>()
    private var structuredCaptureResult = true
    private var structuredCaptureThrows = false
    private var ackAnswer = ""
    private var ackThrows = false

    private fun bridge(
        currentUrl: () -> String?,
        state: ExamPayloadState = ExamPayloadState.Loading
    ): OfflineExamBridge = OfflineExamBridge(
        currentUrl = currentUrl,
        urlPolicy = policy,
        payloadProvider = { state },
        answerCapture = { question, option, durationSeconds ->
            if (captureThrows) error("boom")
            captureCalls.add(Triple(question, option, durationSeconds))
            captureResult
        },
        submitRequest = {
            if (submitThrows) error("boom")
            submitCount++
        },
        syncStatus = {
            if (syncThrows) error("boom")
            syncAnswer
        },
        structuredAnswerCapture = { question, capture, durationSeconds ->
            if (structuredCaptureThrows) error("boom")
            structuredCaptureCalls.add(StructuredCaptureCall(question, capture, durationSeconds))
            structuredCaptureResult
        },
        syncAck = {
            if (ackThrows) error("boom")
            ackAnswer
        }
    )

    private fun payloadFixture(): ExamPayload = ExamPayload(
        packageId = packageId,
        subjectIds = listOf(subjectId),
        expiresAt = "2027-01-01T00:00:00Z",
        questions = listOf(
            ExamQuestionPayload(
                id = questionIdString,
                text = "ما هو العرض الكلاسيكي لاحتشاء العضلة القلبية؟",
                type = "Mcq",
                difficulty = "medium",
                tags = listOf("cardiology"),
                options = listOf(
                    ExamQuestionOptionPayload(optionIdString, "A", "ألم صدري ضاغط"),
                    ExamQuestionOptionPayload(otherOptionIdString, "B", "طنين في الأذن")
                )
            )
        ),
        pendingAnswers = listOf(
            ExamPendingAnswerPayload(questionIdString, otherOptionIdString)
        )
    )

    // ------------------------------------------------------------------
    // Payload JSON — the exact W3 web contract shape
    // ------------------------------------------------------------------

    @Test
    fun `payload json carries the exact web contract field names for every phase`() {
        val loadingRoot = JsonParser.parseString(bridge({ allowedUrl }).getOfflineExamPayload()).asJsonObject
        assertEquals(OfflineExamBridge.PHASE_LOADING, loadingRoot.get(OfflineExamBridge.PHASE).asString)
        assertEquals(1, loadingRoot.size())

        val deniedRoot = JsonParser.parseString(
            bridge({ allowedUrl }, ExamPayloadState.Denied(OfflineExamSessionRunner.DENIED_SESSION)).getOfflineExamPayload()
        ).asJsonObject
        assertEquals(OfflineExamBridge.PHASE_DENIED, deniedRoot.get(OfflineExamBridge.PHASE).asString)
        assertEquals(OfflineExamSessionRunner.DENIED_SESSION, deniedRoot.get("code").asString)

        val readyRoot = JsonParser.parseString(
            bridge({ allowedUrl }, ExamPayloadState.Ready(payloadFixture())).getOfflineExamPayload()
        ).asJsonObject
        assertEquals(OfflineExamBridge.PHASE_READY, readyRoot.get(OfflineExamBridge.PHASE).asString)
        val payload = readyRoot.get("payload").asJsonObject
        assertEquals(packageId, payload.get("packageId").asString)
        assertEquals(listOf(subjectId), payload.get("subjectIds").asJsonArray.map { it.asString })
        assertEquals("2027-01-01T00:00:00Z", payload.get("expiresAt").asString)

        val question = payload.get("questions").asJsonArray.single().asJsonObject
        assertEquals(questionIdString, question.get("id").asString)
        assertEquals("ما هو العرض الكلاسيكي لاحتشاء العضلة القلبية؟", question.get("text").asString)
        assertEquals("Mcq", question.get("type").asString)
        assertEquals("medium", question.get("difficulty").asString)
        assertEquals(listOf("cardiology"), question.get("tags").asJsonArray.map { it.asString })
        val option = question.get("options").asJsonArray[0].asJsonObject
        assertEquals(optionIdString, option.get("id").asString)
        assertEquals("A", option.get("letter").asString)
        assertEquals("ألم صدري ضاغط", option.get("text").asString)

        val pending = payload.get("pendingAnswers").asJsonArray.single().asJsonObject
        assertEquals(questionIdString, pending.get("questionId").asString)
        assertEquals(otherOptionIdString, pending.get("selectedOptionId").asString)

        // No token, path, or envelope material ever crosses in a payload.
        val serialized = readyRoot.toString().lowercase()
        assertFalse(serialized.contains("token"))
        assertFalse(serialized.contains("ciphertext"))
        assertFalse(serialized.contains("wrapped"))
    }

    @Test
    fun `a throwing payload provider degrades to the denied phase instead of surfacing to js`() {
        val throwing = OfflineExamBridge(
            currentUrl = { allowedUrl },
            urlPolicy = policy,
            payloadProvider = { error("boom") },
            answerCapture = { _, _, _ -> true },
            submitRequest = {},
            syncStatus = { OfflineExamSessionRunner.SYNC_IDLE },
            structuredAnswerCapture = { _, _, _ -> true },
            syncAck = { "" }
        )
        val root = JsonParser.parseString(throwing.getOfflineExamPayload()).asJsonObject
        assertEquals(OfflineExamBridge.PHASE_DENIED, root.get(OfflineExamBridge.PHASE).asString)
        assertEquals(OfflineExamBridge.DENIED, root.get("code").asString)
    }

    @Test
    fun `payload json carries the f3 content-complete fields camelCase and never synthesizes matching`() {
        val payload = ExamPayload(
            packageId = packageId,
            subjectIds = listOf(subjectId),
            expiresAt = "2027-01-01T00:00:00Z",
            questions = listOf(
                ExamQuestionPayload(
                    id = questionIdString,
                    text = "سؤال غني",
                    type = "Mcq",
                    difficulty = "Hard",
                    tags = listOf("cardiology"),
                    options = listOf(
                        ExamQuestionOptionPayload(optionIdString, "A", "ألم صدري ضاغط", textHtml = "<b>ألم</b>", imageUrl = "data:image/png;base64,AAAA"),
                        ExamQuestionOptionPayload(otherOptionIdString, "B", "طنين في الأذن")
                    ),
                    textHtml = "<p>نص غني</p>",
                    year = 2024,
                    paragraphTag = "الفصل الأول",
                    reference = "مرجع",
                    explanation = "شرح عادي",
                    explanationHtml = "<p>شرح غني</p>",
                    matching = ExamMatchingPayload(
                        prompts = listOf(ExamMatchingItemPayload("p1", "الأول", 0), ExamMatchingItemPayload("p2", "الثاني", 1)),
                        targets = listOf(ExamMatchingItemPayload("t1", "الأولى", 0), ExamMatchingItemPayload("t2", "الثانية", 1)),
                        allowMultiMap = true,
                        promptNumbering = "digits",
                        targetNumbering = "arabicLetters"
                    ),
                    images = listOf(
                        ExamQuestionImagePayload("img1", "data:image/png;base64,iVBORw0KGgo", altText = "وصف بديل", caption = "تعليق", sortOrder = 3)
                    ),
                    omittedImageCount = 2
                ),
                // An Essay row: no optional fields, no matching — the serializer must
                // not synthesize keys the question never carried.
                ExamQuestionPayload(
                    id = UUID.randomUUID().toString(),
                    text = "اكتب مقالاً",
                    type = "Essay",
                    difficulty = "Easy",
                    tags = emptyList(),
                    options = emptyList()
                )
            ),
            pendingAnswers = emptyList()
        )
        val root = JsonParser.parseString(serializeExamPayload(payload)).asJsonObject
        val rich = root.get("questions").asJsonArray[0].asJsonObject
        assertEquals("<p>نص غني</p>", rich.get("textHtml").asString)
        assertEquals(2024, rich.get("year").asInt)
        assertEquals("الفصل الأول", rich.get("paragraphTag").asString)
        assertEquals("مرجع", rich.get("reference").asString)
        assertEquals("شرح عادي", rich.get("explanation").asString)
        assertEquals("<p>شرح غني</p>", rich.get("explanationHtml").asString)
        val matchingPayload = rich.get("matching").asJsonObject
        assertTrue(matchingPayload.get("allowMultiMap").asBoolean)
        assertEquals("digits", matchingPayload.get("promptNumbering").asString)
        assertEquals("arabicLetters", matchingPayload.get("targetNumbering").asString)
        assertEquals("الأول", matchingPayload.get("prompts").asJsonArray[0].asJsonObject.get("text").asString)
        assertEquals(1, matchingPayload.get("prompts").asJsonArray[1].asJsonObject.get("sortOrder").asInt)
        assertEquals(2, matchingPayload.get("targets").asJsonArray.size())
        val option = rich.get("options").asJsonArray[0].asJsonObject
        assertEquals("<b>ألم</b>", option.get("textHtml").asString)
        assertEquals("data:image/png;base64,AAAA", option.get("imageUrl").asString)
        val image = rich.get("images").asJsonArray.single().asJsonObject
        assertEquals("img1", image.get("id").asString)
        assertEquals("data:image/png;base64,iVBORw0KGgo", image.get("imageUrl").asString)
        assertEquals("وصف بديل", image.get("altText").asString)
        assertEquals("تعليق", image.get("caption").asString)
        assertEquals(3, image.get("sortOrder").asInt)
        assertEquals(2, rich.get("omittedImageCount").asInt)

        val essay = root.get("questions").asJsonArray[1].asJsonObject
        assertFalse("matching must never be synthesized", essay.has("matching"))
        assertFalse("null fields must be omitted, not serialized", essay.has("textHtml"))
        assertFalse(essay.has("year"))
        assertEquals(0, essay.get("images").asJsonArray.size())
        assertEquals(0, essay.get("omittedImageCount").asInt)
    }

    // ------------------------------------------------------------------
    // Origin guard — every method fails closed outside the allowlist
    // ------------------------------------------------------------------

    @Test
    fun `every method returns safe defaults when the current origin is not allowlisted`() {
        val deniedUrls = listOf(
            "https://evil.example.com/offline-exam/$packageId",
            "https://app.cms.example.com.evil.com/",
            "http://app.cms.example.com/offline-exam/$packageId",
            "https://app.cms.example.com:8443/offline-exam/$packageId",
            "file:///etc/passwd",
            "",
            null
        )
        deniedUrls.forEach { url ->
            val bridge = bridge({ url }, ExamPayloadState.Ready(payloadFixture()))
            val root = JsonParser.parseString(bridge.getOfflineExamPayload()).asJsonObject
            assertEquals("payload must deny for '$url'", OfflineExamBridge.PHASE_DENIED, root.get(OfflineExamBridge.PHASE).asString)
            assertEquals("payload must carry the origin code for '$url'", OfflineExamBridge.DENIED_ORIGIN, root.get("code").asString)
            assertEquals("capture must be denied for '$url'", OfflineExamBridge.DENIED, bridge.captureOfflineAnswer(questionIdString, optionIdString, 0))
            assertEquals("submit must be denied for '$url'", OfflineExamBridge.DENIED, bridge.submitOfflineExam())
            assertEquals("sync status must stay idle for '$url'", OfflineExamSessionRunner.SYNC_IDLE, bridge.getOfflineExamSyncStatus())
        }
        assertTrue(captureCalls.isEmpty())
        assertEquals(0, submitCount)
    }

    @Test
    fun `origin guard fails closed with a blocking policy even for the configured origin`() {
        val blockingPolicy = ShellUrlPolicy.allowNothing()
        val bridge = OfflineExamBridge(
            currentUrl = { allowedUrl },
            urlPolicy = blockingPolicy,
            payloadProvider = { ExamPayloadState.Ready(payloadFixture()) },
            answerCapture = { _, _, _ -> true },
            submitRequest = { submitCount++ },
            syncStatus = { "synced" },
            structuredAnswerCapture = { _, _, _ -> true },
            syncAck = { "[]" }
        )
        val root = JsonParser.parseString(bridge.getOfflineExamPayload()).asJsonObject
        assertEquals(OfflineExamBridge.PHASE_DENIED, root.get(OfflineExamBridge.PHASE).asString)
        assertEquals(OfflineExamBridge.DENIED, bridge.captureOfflineAnswer(questionIdString, optionIdString, 0))
        assertEquals(OfflineExamBridge.DENIED, bridge.submitOfflineExam())
        assertEquals(OfflineExamSessionRunner.SYNC_IDLE, bridge.getOfflineExamSyncStatus())
        assertEquals(0, submitCount)
    }

    // ------------------------------------------------------------------
    // captureOfflineAnswer — arg validation + result mapping
    // ------------------------------------------------------------------

    @Test
    fun `malformed uuid or out of bounds duration answers invalid_args and never reaches the runner`() {
        val bridge = bridge({ allowedUrl })
        assertEquals(OfflineExamBridge.INVALID_ARGS, bridge.captureOfflineAnswer(null, optionIdString, 0))
        assertEquals(OfflineExamBridge.INVALID_ARGS, bridge.captureOfflineAnswer("", optionIdString, 0))
        assertEquals(OfflineExamBridge.INVALID_ARGS, bridge.captureOfflineAnswer("not-a-uuid", optionIdString, 0))
        assertEquals(OfflineExamBridge.INVALID_ARGS, bridge.captureOfflineAnswer("../../etc/passwd", optionIdString, 0))
        assertEquals(OfflineExamBridge.INVALID_ARGS, bridge.captureOfflineAnswer("x".repeat(300), optionIdString, 0))
        assertEquals(OfflineExamBridge.INVALID_ARGS, bridge.captureOfflineAnswer(" $questionIdString ", null, 0))
        assertEquals(OfflineExamBridge.INVALID_ARGS, bridge.captureOfflineAnswer(questionIdString, "not-a-uuid", 0))
        assertEquals(OfflineExamBridge.INVALID_ARGS, bridge.captureOfflineAnswer(questionIdString, optionIdString, -1))
        assertEquals(OfflineExamBridge.INVALID_ARGS, bridge.captureOfflineAnswer(questionIdString, optionIdString, OfflineExamBridge.MAX_DURATION_SECONDS + 1))
        assertTrue(captureCalls.isEmpty())
    }

    @Test
    fun `the duration bounds accept zero and the full day cap with trimmed uuids`() {
        val bridge = bridge({ allowedUrl })
        assertEquals(OfflineExamBridge.RECORDED, bridge.captureOfflineAnswer("  $questionIdString ", "\t$optionIdString", 0))
        assertEquals(OfflineExamBridge.RECORDED, bridge.captureOfflineAnswer(questionIdString, optionIdString, OfflineExamBridge.MAX_DURATION_SECONDS))
        assertEquals(
            listOf(Triple(questionId, optionId, 0), Triple(questionId, optionId, OfflineExamBridge.MAX_DURATION_SECONDS)),
            captureCalls
        )
    }

    @Test
    fun `capture success and denial map to recorded and denied`() {
        val bridge = bridge({ allowedUrl })
        assertEquals(OfflineExamBridge.RECORDED, bridge.captureOfflineAnswer(questionIdString, optionIdString, 42))
        captureResult = false
        assertEquals(OfflineExamBridge.DENIED, bridge.captureOfflineAnswer(questionIdString, optionIdString, 42))
        assertEquals(2, captureCalls.size)
    }

    @Test
    fun `a throwing capture degrades to denied instead of surfacing to js`() {
        captureThrows = true
        val bridge = bridge({ allowedUrl })
        assertEquals(OfflineExamBridge.DENIED, bridge.captureOfflineAnswer(questionIdString, optionIdString, 42))
    }

    // ------------------------------------------------------------------
    // submitOfflineExam + getOfflineExamSyncStatus
    // ------------------------------------------------------------------

    @Test
    fun `submit answers submitting and invokes the activity submit request exactly once`() {
        val bridge = bridge({ allowedUrl })
        assertEquals(OfflineExamBridge.SUBMITTING, bridge.submitOfflineExam())
        assertEquals(1, submitCount)
    }

    @Test
    fun `a throwing submit request degrades to denied`() {
        submitThrows = true
        val bridge = bridge({ allowedUrl })
        assertEquals(OfflineExamBridge.DENIED, bridge.submitOfflineExam())
        assertEquals(0, submitCount)
    }

    @Test
    fun `sync status passes the runner answer through unchanged`() {
        val bridge = bridge({ allowedUrl })
        assertEquals(OfflineExamSessionRunner.SYNC_IDLE, bridge.getOfflineExamSyncStatus())
        listOf("submitting", "synced", "auth_rejected", "forbidden", "conflict", "rate_limited", "network_failure", "retryable_failure", "no_pending_answers").forEach { code ->
            syncAnswer = code
            assertEquals(code, bridge.getOfflineExamSyncStatus())
        }
    }

    @Test
    fun `a throwing sync status degrades to idle`() {
        syncThrows = true
        assertEquals(OfflineExamSessionRunner.SYNC_IDLE, bridge({ allowedUrl }).getOfflineExamSyncStatus())
    }

    // ------------------------------------------------------------------
    // Surface audit — name + exact method set
    // ------------------------------------------------------------------

    @Test
    fun `js name and surface are stable for the documented web contract`() {
        assertEquals("CmsOfflineExam", OfflineExamBridge.JS_NAME)
        val jsMethodNames = OfflineExamBridge::class.java.methods
            .filter { it.isAnnotationPresent(JavascriptInterface::class.java) }
            .map { it.name }
            .toSet()
        assertEquals(
            setOf(
                "getOfflineExamPayload", "captureOfflineAnswer", "submitOfflineExam", "getOfflineExamSyncStatus",
                // F4 — the additive structured-capture + per-answer-ack surface.
                "captureOfflineStructuredAnswer", "getOfflineExamSyncAck"
            ),
            jsMethodNames
        )
    }

    // ------------------------------------------------------------------
    // F4 — captureOfflineStructuredAnswer
    // ------------------------------------------------------------------

    @Test
    fun `structured capture parses every well-formed single shape and reaches the runner`() {
        val bridge = bridge({ allowedUrl })
        val setJson = """{"selectedOptionIds":["$optionIdString","$otherOptionIdString"]}"""
        val pairsJson =
            """{"matchingPairs":[{"promptId":"$optionIdString","targetId":"$otherOptionIdString"}]}"""

        assertEquals(OfflineExamBridge.RECORDED, bridge.captureOfflineStructuredAnswer(questionIdString, "{\"selectedOptionId\":\"$optionIdString\"}", 7))
        assertEquals(OfflineExamBridge.RECORDED, bridge.captureOfflineStructuredAnswer(questionIdString, setJson, 8))
        assertEquals(OfflineExamBridge.RECORDED, bridge.captureOfflineStructuredAnswer(questionIdString, pairsJson, 9))
        assertEquals(OfflineExamBridge.RECORDED, bridge.captureOfflineStructuredAnswer(questionIdString, "{\"essayText\":\"الضغط الشعري\"}", 10))

        assertEquals(
            listOf(
                StructuredCaptureCall(questionId, ExamAnswerCapture(singleOptionId = optionId), 7),
                StructuredCaptureCall(questionId, ExamAnswerCapture(selectedOptionIds = listOf(optionId, UUID.fromString(otherOptionIdString))), 8),
                StructuredCaptureCall(
                    questionId,
                    ExamAnswerCapture(matchingPairs = listOf(com.cms.student.security.OfflineAnswerPair(optionId, UUID.fromString(otherOptionIdString)))),
                    9
                ),
                StructuredCaptureCall(questionId, ExamAnswerCapture(essayText = "الضغط الشعري"), 10)
            ),
            structuredCaptureCalls
        )
        assertTrue(captureCalls.isEmpty()) // the legacy single capture stays untouched
    }

    @Test
    fun `structured capture rejects malformed multi-shape empty and junk payloads without reaching the runner`() {
        val bridge = bridge({ allowedUrl })
        val invalid = listOf(
            null,
            "",
            "   ",
            "not json at all",
            "[1,2,3]",
            "{}",
            "{\"selectedOptionId\":\"$optionIdString\",\"essayText\":\"نص\"}",
            "{\"selectedOptionIds\":[]}",
            "{\"matchingPairs\":[]}",
            "{\"essayText\":\"\"",
            "{\"selectedOptionId\":\"not-a-uuid\"}",
            "{\"selectedOptionIds\":[\"$optionIdString\",\"$optionIdString\"]}",
            "{\"matchingPairs\":[{\"promptId\":\"$optionIdString\"}]}",
            "{\"unknown\":\"shape\"}",
            "{\"essayText\":\"${"أ".repeat(OfflineAnswerLimits.MAX_ESSAY_TEXT_LENGTH + 1)}\"}",
            "x".repeat(OfflineExamBridge.MAX_ANSWER_JSON_CHARS + 1) // raw oversized payload
        )
        invalid.forEach { payload ->
            assertEquals("invalid payload must answer invalid_args: '$payload'", OfflineExamBridge.INVALID_ARGS, bridge.captureOfflineStructuredAnswer(questionIdString, payload, 5))
        }
        // duration bounds answer invalid_args too
        assertEquals(OfflineExamBridge.INVALID_ARGS, bridge.captureOfflineStructuredAnswer(questionIdString, "{\"essayText\":\"نص\"}", -1))
        assertEquals(OfflineExamBridge.INVALID_ARGS, bridge.captureOfflineStructuredAnswer(questionIdString, "{\"essayText\":\"نص\"}", OfflineExamBridge.MAX_DURATION_SECONDS + 1))
        assertTrue(structuredCaptureCalls.isEmpty())
    }

    @Test
    fun `structured capture success denial and throw map to recorded denied denied`() {
        val bridge = bridge({ allowedUrl })
        val payload = "{\"selectedOptionId\":\"$optionIdString\"}"
        assertEquals(OfflineExamBridge.RECORDED, bridge.captureOfflineStructuredAnswer(questionIdString, payload, 42))
        structuredCaptureResult = false
        assertEquals(OfflineExamBridge.DENIED, bridge.captureOfflineStructuredAnswer(questionIdString, payload, 42))
        structuredCaptureThrows = true
        // The throwing fake records nothing — the guarded wrapper still degrades to DENIED.
        assertEquals(OfflineExamBridge.DENIED, bridge.captureOfflineStructuredAnswer(questionIdString, payload, 42))
        assertEquals(2, structuredCaptureCalls.size)
    }

    @Test
    fun `structured capture stays denied outside the allowlisted origin`() {
        val bridge = bridge({ "https://evil.example.com/" })
        assertEquals(OfflineExamBridge.DENIED, bridge.captureOfflineStructuredAnswer(questionIdString, "{\"essayText\":\"نص\"}", 1))
        assertTrue(structuredCaptureCalls.isEmpty())
    }

    // ------------------------------------------------------------------
    // F4 — getOfflineExamSyncAck
    // ------------------------------------------------------------------

    @Test
    fun `sync ack passes the runner answer through and empty stays empty`() {
        val bridge = bridge({ allowedUrl })
        assertEquals("", bridge.getOfflineExamSyncAck())
        ackAnswer = """[{"questionId":"$questionIdString","accepted":true}]"""
        assertEquals(ackAnswer, bridge.getOfflineExamSyncAck())
    }

    @Test
    fun `a throwing ack degrades to empty and stays origin-guarded`() {
        ackThrows = true
        assertEquals("", bridge({ allowedUrl }).getOfflineExamSyncAck())
        assertEquals("", bridge({ "https://evil.example.com/" }).getOfflineExamSyncAck())
    }

    // ------------------------------------------------------------------
    // F4 — structured pendingAnswers serialization
    // ------------------------------------------------------------------

    @Test
    fun `pending answers serialize every structured shape and omit absent fields`() {
        val payload = ExamPayload(
            packageId = packageId,
            subjectIds = listOf(subjectId),
            expiresAt = "2027-01-01T00:00:00Z",
            questions = emptyList(),
            pendingAnswers = listOf(
                ExamPendingAnswerPayload(questionId = questionIdString, selectedOptionId = optionIdString),
                ExamPendingAnswerPayload(questionIdString, selectedOptionIds = listOf(optionIdString, otherOptionIdString)),
                ExamPendingAnswerPayload(
                    questionIdString,
                    matchingPairs = listOf(ExamPendingPairPayload(optionIdString, otherOptionIdString))
                ),
                ExamPendingAnswerPayload(questionIdString, essayText = "نص التحرير"),
                ExamPendingAnswerPayload(questionIdString)
            )
        )
        val root = JsonParser.parseString(serializeExamPayload(payload)).asJsonObject
        val pending = root.get("pendingAnswers").asJsonArray

        val single = pending[0].asJsonObject
        assertEquals(questionIdString, single.get("questionId").asString)
        assertEquals(optionIdString, single.get("selectedOptionId").asString)
        assertFalse(single.has("selectedOptionIds"))
        assertFalse(single.has("matchingPairs"))
        assertFalse(single.has("essayText"))

        val set = pending[1].asJsonObject
        assertFalse(set.has("selectedOptionId"))
        assertEquals(listOf(optionIdString, otherOptionIdString), set.get("selectedOptionIds").asJsonArray.map { it.asString })

        val pairs = pending[2].asJsonObject
        val pair = pairs.get("matchingPairs").asJsonArray.single().asJsonObject
        assertEquals(optionIdString, pair.get("promptId").asString)
        assertEquals(otherOptionIdString, pair.get("targetId").asString)

        assertEquals("نص التحرير", pending[3].asJsonObject.get("essayText").asString)
        // A structurally empty pending answer serializes only its question id.
        val empty = pending[4].asJsonObject
        assertEquals(1, empty.size())
        assertEquals(questionIdString, empty.get("questionId").asString)
    }

    // ------------------------------------------------------------------
    // W1a — the ordered (Ordering) structured shape: parse + serialize
    // ------------------------------------------------------------------

    @Test
    fun `ordered capture parses a valid ordered array preserving the student's order`() {
        val bridge = bridge({ allowedUrl })
        // Deliberately NOT the fixture's natural option order — the sequence must
        // survive verbatim, never sorted or distincted.
        val orderedJson = """{"orderedOptionIds":["$otherOptionIdString","$optionIdString"]}"""

        assertEquals(OfflineExamBridge.RECORDED, bridge.captureOfflineStructuredAnswer(questionIdString, orderedJson, 12))
        val call = structuredCaptureCalls.single()
        assertEquals(questionId, call.question)
        assertEquals(12, call.duration)
        val capture = call.capture
        assertEquals(listOf(UUID.fromString(otherOptionIdString), optionId), capture.orderedOptionIds)
        assertNull("exactly one shape: the other payload fields stay null", capture.singleOptionId)
        assertNull(capture.selectedOptionIds)
        assertNull(capture.matchingPairs)
        assertNull(capture.essayText)
        assertTrue(captureCalls.isEmpty()) // the legacy single capture stays untouched
    }

    @Test
    fun `parseStructuredAnswer rejects duplicate empty oversized and non-uuid ordered arrays`() {
        val duplicateJson = """{"orderedOptionIds":["$optionIdString","$otherOptionIdString","$optionIdString"]}"""
        val emptyJson = """{"orderedOptionIds":[]}"""
        val nonUuidJson = """{"orderedOptionIds":["$optionIdString","not-a-uuid"]}"""
        val tooManyIds = (1..OfflineExamBridge.MAX_STRUCTURED_ITEMS + 1)
            .map { index -> UUID.nameUUIDFromBytes("w1a-ordering-$index".toByteArray()).toString() }
        val oversizedJson = """{"orderedOptionIds":[${tooManyIds.joinToString(",") { "\"$it\"" }}]}"""

        assertNull("duplicates are invalid — an arrangement is a permutation", bridge({ allowedUrl }).parseStructuredAnswer(duplicateJson))
        assertNull("an empty arrangement is not an answer", bridge({ allowedUrl }).parseStructuredAnswer(emptyJson))
        assertNull("every element must be a canonical UUID", bridge({ allowedUrl }).parseStructuredAnswer(nonUuidJson))
        assertNull("more than MAX_STRUCTURED_ITEMS entries is invalid", bridge({ allowedUrl }).parseStructuredAnswer(oversizedJson))
        assertTrue(structuredCaptureCalls.isEmpty())
    }

    @Test
    fun `parseStructuredAnswer accepts the ordered shape at exactly the 64-item cap`() {
        val ids = (1..OfflineExamBridge.MAX_STRUCTURED_ITEMS)
            .map { index -> UUID.nameUUIDFromBytes("w1a-ordering-cap-$index".toByteArray()).toString() }
        val capture = bridge({ allowedUrl }).parseStructuredAnswer("""{"orderedOptionIds":[${ids.joinToString(",") { "\"$it\"" }}]}""")
        assertEquals("the 1..MAX bound is inclusive at the cap", ids.map(UUID::fromString), capture?.orderedOptionIds)
    }

    @Test
    fun `parseStructuredAnswer rejects the ordered shape combined with any other shape`() {
        val twoShapes = listOf(
            """{"orderedOptionIds":["$optionIdString"],"selectedOptionId":"$optionIdString"}""",
            """{"orderedOptionIds":["$optionIdString"],"selectedOptionIds":["$optionIdString"]}""",
            """{"orderedOptionIds":["$optionIdString"],"matchingPairs":[{"promptId":"$optionIdString","targetId":"$otherOptionIdString"}]}""",
            """{"orderedOptionIds":["$optionIdString"],"essayText":"نص"}"""
        )
        twoShapes.forEach { payload ->
            assertNull("exactly ONE shape per capture: '$payload'", bridge({ allowedUrl }).parseStructuredAnswer(payload))
        }
        assertTrue(structuredCaptureCalls.isEmpty())
    }

    @Test
    fun `a pending ordering answer serializes orderedOptionIds in the student's order and omits it when absent`() {
        val payload = ExamPayload(
            packageId = packageId,
            subjectIds = listOf(subjectId),
            expiresAt = "2027-01-01T00:00:00Z",
            questions = emptyList(),
            pendingAnswers = listOf(
                ExamPendingAnswerPayload(questionId = questionIdString, orderedOptionIds = listOf(otherOptionIdString, optionIdString)),
                ExamPendingAnswerPayload(questionIdString, selectedOptionId = optionIdString)
            )
        )
        val root = JsonParser.parseString(serializeExamPayload(payload)).asJsonObject
        val pending = root.get("pendingAnswers").asJsonArray

        // The restored sequence rides the payload VERBATIM — in the student's order.
        val ordered = pending[0].asJsonObject
        assertEquals(questionIdString, ordered.get("questionId").asString)
        assertEquals(listOf(otherOptionIdString, optionIdString), ordered.getAsJsonArray("orderedOptionIds").map { it.asString })
        assertFalse("exactly one shape: the sibling payload fields are omitted", ordered.has("selectedOptionId"))
        assertFalse(ordered.has("selectedOptionIds"))
        assertFalse(ordered.has("matchingPairs"))
        assertFalse(ordered.has("essayText"))

        // An answer without an ordering payload OMITS the key (never an empty array
        // or JSON null) — the wrapper treats absence as "no arrangement".
        val plain = pending[1].asJsonObject
        assertFalse(plain.has("orderedOptionIds"))
        assertEquals(optionIdString, plain.get("selectedOptionId").asString)
    }
}
