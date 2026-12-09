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
    private val optionIdB = UUID.fromString("66666666-6666-4666-8666-666666666666")
    private val matchingQuestionId = UUID.fromString("77777777-7777-4777-8777-777777777777")
    private val essayQuestionId = UUID.fromString("88888888-8888-4888-8888-888888888888")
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

    @Test fun `progress-aware download streams the client percent verbatim to the caller`() {
        val fixture = Fixture(active = true)
        fixture.progressTicks = listOf(11, 47, 98)
        val observed = mutableListOf<Int>()
        val downloaded = fixture.coordinator.download(session, subjectId, null) { percent -> observed += percent }
        assertEquals(packageId, downloaded)
        // The percent list rides through EXACTLY as the HTTP layer reported it —
        // no fake numbers, no clamping, no synthesized ticks.
        assertEquals(listOf(11, 47, 98), observed)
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

    @Test fun `a server-confirmed revocation answers forbidden but preserves the pending answers`() {
        // W2 (revocation-confirm, Owner decision B): the FORBIDDEN sync verdict is
        // unchanged, but the record — envelope AND every unsynced answer — now
        // SURVIVES the refusal; only the student's explicit confirmation
        // (removeOfflinePackageConfirmed) may delete them.
        val fixture = Fixture(active = true)
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))
        assertNotNull(fixture.coordinator.openOnline(session, packageId, subjectId)) // populates the question index
        assertTrue(fixture.coordinator.captureAnswer(session, packageId, questionId, optionId, 9, now))
        val before = fixture.store.pendingAnswers(packageId, userId, session.installationId)
        assertEquals(1, before.size)
        fixture.active = false // the SERVER confirms the revocation

        assertEquals(OfflineSyncDisposition.FORBIDDEN, fixture.coordinator.sync(session, packageId).disposition)
        assertTrue(fixture.syncRequests.isEmpty())
        val storedAfter = fixture.store.load(packageId, userId, session.installationId)
        assertNotNull("a revoked record with pending answers must survive the sync refusal", storedAfter)
        assertEquals(RevocationStatus.REVOKED, storedAfter!!.lastConfirmedStatus)
        assertEquals("every pending answer stays intact, exactly as captured", before, fixture.store.pendingAnswers(packageId, userId, session.installationId))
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

    // ------------------------------------------------------------------
    // W2 (revocation-confirm, Owner decision B) — pending answers survive a
    // server-confirmed revocation until the student explicitly confirms.
    // ------------------------------------------------------------------

    @Test fun `a server-confirmed revocation with pending answers preserves the record and repeated refreshes never delete`() {
        val fixture = Fixture(active = true)
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))
        assertNotNull(fixture.coordinator.openOnline(session, packageId, subjectId)) // populates the question index
        assertTrue(fixture.coordinator.captureAnswer(session, packageId, questionId, optionId, 12, now))
        val before = fixture.store.pendingAnswers(packageId, userId, session.installationId)
        assertEquals(1, before.size)
        fixture.active = false

        assertFalse("the revocation verdict still denies the refresh", fixture.coordinator.refreshStatus(session, packageId))
        val stored = fixture.store.load(packageId, userId, session.installationId)
        assertNotNull("the record (envelope + answers) must survive for the student's decision", stored)
        assertEquals(RevocationStatus.REVOKED, stored!!.lastConfirmedStatus)
        assertEquals(before, fixture.store.pendingAnswers(packageId, userId, session.installationId))

        // Repeated refreshes (open attempts, retries, panel sweeps) never delete.
        repeat(3) {
            assertFalse(fixture.coordinator.refreshStatus(session, packageId))
            assertNotNull(fixture.store.load(packageId, userId, session.installationId))
            assertEquals(before, fixture.store.pendingAnswers(packageId, userId, session.installationId))
        }
    }

    // ------------------------------------------------------------------
    // Offline follow-up (req. 17) — the ADMIN-revocation exception: the ONLY
    // verdict that deletes a package AND its pending answers without student
    // confirmation. Ordinary/student and unknown sources NEVER do.
    // ------------------------------------------------------------------

    @Test fun `a server-confirmed ADMIN revocation with pending answers deletes immediately and reports the notice`() {
        val fixture = Fixture(active = true)
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))
        assertNotNull(fixture.coordinator.openOnline(session, packageId, subjectId))
        assertTrue(fixture.coordinator.captureAnswer(session, packageId, questionId, optionId, 12, now))
        assertEquals(1, fixture.store.pendingAnswers(packageId, userId, session.installationId).size)
        fixture.active = false
        fixture.revocationSource = "admin"

        assertFalse(fixture.coordinator.refreshStatus(session, packageId))
        assertNull("the ADMIN-revoked package is deleted immediately (no confirmation)", fixture.store.load(packageId, userId, session.installationId))
        assertTrue("its pending answers died with it", fixture.store.pendingAnswers(packageId, userId, session.installationId).isEmpty())
        assertEquals(listOf(AdminRevocationNotice(packageId, 1, now)), fixture.adminRevocations)
    }

    @Test fun `an ORDINARY student-source revocation with pending answers still preserves the record`() {
        val fixture = Fixture(active = true)
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))
        assertNotNull(fixture.coordinator.openOnline(session, packageId, subjectId))
        assertTrue(fixture.coordinator.captureAnswer(session, packageId, questionId, optionId, 5, now))
        fixture.active = false
        fixture.revocationSource = "student"

        assertFalse(fixture.coordinator.refreshStatus(session, packageId))
        assertNotNull("an ordinary revocation keeps the record + answers for the W2 confirmation", fixture.store.load(packageId, userId, session.installationId))
        assertEquals(1, fixture.store.pendingAnswers(packageId, userId, session.installationId).size)
        assertTrue("no ADMIN notice is recorded for an ordinary revocation", fixture.adminRevocations.isEmpty())
    }

    @Test fun `an unknown revocation source with pending answers never deletes (fail closed)`() {
        val fixture = Fixture(active = true)
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))
        assertNotNull(fixture.coordinator.openOnline(session, packageId, subjectId))
        assertTrue(fixture.coordinator.captureAnswer(session, packageId, questionId, optionId, 9, now))
        fixture.active = false
        fixture.revocationSource = null // older API: source absent — NEVER treated as admin

        assertFalse(fixture.coordinator.refreshStatus(session, packageId))
        assertNotNull("an unknown source preserves the record + answers (fail closed)", fixture.store.load(packageId, userId, session.installationId))
        assertEquals(1, fixture.store.pendingAnswers(packageId, userId, session.installationId).size)
        assertTrue(fixture.adminRevocations.isEmpty())
    }

    @Test fun `an unreachable status verdict never deletes anything and never reports an admin revocation`() {
        val fixture = Fixture(active = true)
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))
        assertNotNull(fixture.coordinator.openOnline(session, packageId, subjectId))
        assertTrue(fixture.coordinator.captureAnswer(session, packageId, questionId, optionId, 6, now))
        fixture.statusFailure = true

        assertFalse(fixture.coordinator.refreshStatus(session, packageId))
        assertNotNull("no server verdict — no deletion, ever", fixture.store.load(packageId, userId, session.installationId))
        assertTrue(fixture.adminRevocations.isEmpty())
    }

    @Test fun `a server-confirmed revocation with zero pending answers invalidates immediately`() {
        // No pending answers → no destructive warning → the empty record is junk
        // and goes exactly as before (no preservation of an empty record).
        val fixture = Fixture(active = true)
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))
        assertNotNull(fixture.coordinator.openOnline(session, packageId, subjectId))
        assertTrue(fixture.store.pendingAnswers(packageId, userId, session.installationId).isEmpty())
        fixture.active = false

        assertFalse(fixture.coordinator.refreshStatus(session, packageId))
        assertNull("an answer-free revoked record is invalidated immediately", fixture.store.load(packageId, userId, session.installationId))
    }

    @Test fun `revocationDecision reports the stored verdict and pending count and null for absent packages`() {
        val fixture = Fixture(active = true)
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))
        assertNotNull(fixture.coordinator.openOnline(session, packageId, subjectId))
        assertTrue(fixture.coordinator.captureAnswer(session, packageId, questionId, optionId, 7, now))

        // ACTIVE record: revoked=false, one pending answer.
        val activeDecision = fixture.coordinator.revocationDecision(session, packageId)
        assertEquals(RevocationDecision(packageId, pendingAnswerCount = 1, revoked = false), activeDecision)

        // After the server-confirmed revocation: revoked=true, answers preserved.
        fixture.active = false
        assertFalse(fixture.coordinator.refreshStatus(session, packageId))
        assertEquals(RevocationDecision(packageId, pendingAnswerCount = 1, revoked = true), fixture.coordinator.revocationDecision(session, packageId))

        // No record at all → null (nothing to confirm, nothing to delete).
        assertNull(fixture.coordinator.revocationDecision(session, UUID.randomUUID()))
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

    // ------------------------------------------------------------------
    // F3 — contentVersion 2 (camelCase, content-complete) + v1 legacy
    // ------------------------------------------------------------------

    @Test fun `a mixed-type v2 package parses with every content-complete field camelCase`() {
        val fixture = Fixture(active = true, contentVersion = 2, plaintext = ::v2MixedQuestionJson)
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))

        val questions = fixture.coordinator.openOnline(session, packageId, subjectId)
        assertNotNull(questions)
        assertEquals(3, questions!!.size)

        val mcq = questions[0]
        assertEquals("Mcq", mcq.type)
        assertEquals("<p>نص غني</p>", mcq.textHtml)
        assertEquals(2024, mcq.year)
        assertEquals("الفصل الأول", mcq.paragraphTag)
        assertEquals("مرجع القلب", mcq.reference)
        assertEquals("شرح عادي", mcq.explanation)
        assertEquals("<p>شرح غني</p>", mcq.explanationHtml)
        assertEquals("<b>خيار غني</b>", mcq.options[0].textHtml)
        assertEquals("data:image/png;base64,BBBB", mcq.options[0].imageUrl)
        assertEquals(1, mcq.images!!.size)
        assertEquals("data:image/png;base64,iVBORw0KGgo", mcq.images!![0].imageUrl)
        assertEquals("وصف بديل", mcq.images!![0].altText)
        assertEquals("تعليق الصورة", mcq.images!![0].caption)
        assertEquals(0, mcq.images!![0].sortOrder)
        assertEquals(1, mcq.omittedImageCount)

        val matching = questions[1]
        assertEquals("Matching", matching.type)
        assertTrue(matching.options.isEmpty())
        assertEquals(2, matching.matching!!.prompts!!.size)
        assertEquals(2, matching.matching!!.targets!!.size)
        assertEquals("prompt-a", matching.matching!!.prompts!![0].text)
        assertEquals(1, matching.matching!!.prompts!![0].sortOrder)
        assertTrue(matching.matching!!.allowMultiMap)
        assertEquals("digits", matching.matching!!.promptNumbering)
        assertNull(matching.matching!!.targetNumbering)

        val essay = questions[2]
        assertEquals("Essay", essay.type)
        assertTrue(essay.options.isEmpty())
        assertNull(essay.matching)
    }

    @Test fun `a v1 legacy package with only the six camelCase fields still parses`() {
        val fixture = Fixture(active = true) // contentVersion 1, legacy questionJson()
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))

        val questions = fixture.coordinator.openOnline(session, packageId, subjectId)
        assertNotNull(questions)
        val question = questions!!.single()
        assertEquals(questionId, question.id)
        // Gson (no no-arg constructor on the model) leaves absent fields NULL — the
        // consumers must be null-safe; omittedImageCount is a primitive (0 default).
        assertNull(question.textHtml)
        assertNull(question.year)
        assertNull(question.paragraphTag)
        assertNull(question.reference)
        assertNull(question.explanation)
        assertNull(question.explanationHtml)
        assertNull(question.matching)
        assertNull(question.images)
        assertEquals(0, question.omittedImageCount)
        assertNull(question.options[0].textHtml)
        assertNull(question.options[0].imageUrl)
    }

    // ------------------------------------------------------------------
    // F3 — per-type validation
    // ------------------------------------------------------------------

    @Test fun `a Matching question without a matching payload is rejected`() {
        val fixture = Fixture(
            active = true,
            plaintext = { """[{"id":"$questionId","text":"صل العناصر","type":"Matching","difficulty":"Easy","tags":[],"options":[]}]""" }
        )
        // W3 (merged): the download verification PARSES the plaintext through the
        // same validation as every open — malformed content fails the download
        // closed (invalidate + null) instead of surfacing as a "downloaded but
        // unopenable" row. The open path keeps its own rejection as defense in depth.
        assertNull("Matching without prompts/targets must fail closed at download", fixture.coordinator.download(session, subjectId))
        assertNull(fixture.store.load(packageId, userId, session.installationId))
        assertNull(fixture.coordinator.openOnline(session, packageId, subjectId))
    }

    @Test fun `a Matching payload with a single target is rejected`() {
        val fixture = Fixture(active = true, plaintext = { oneTargetMatchingJson() })
        assertNull("a one-target وصل board is malformed content — fail closed at download", fixture.coordinator.download(session, subjectId))
        assertNull(fixture.store.load(packageId, userId, session.installationId))
        assertNull(fixture.coordinator.openOnline(session, packageId, subjectId))
    }

    @Test fun `an Essay question without options is accepted`() {
        val fixture = Fixture(active = true, plaintext = { essayJson() })
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))
        val questions = fixture.coordinator.openOnline(session, packageId, subjectId)
        assertNotNull(questions)
        assertEquals(essayQuestionId, questions!!.single().id)
    }

    @Test fun `an Mcq question with a single option is rejected`() {
        val fixture = Fixture(
            active = true,
            plaintext = { """[{"id":"$questionId","text":"سؤال","type":"Mcq","difficulty":"Easy","tags":[],"options":[{"id":"$optionId","letter":"A","text":"وحيد"}]}]""" }
        )
        assertNull("One option is never a valid choice set — fail closed at download", fixture.coordinator.download(session, subjectId))
        assertNull(fixture.store.load(packageId, userId, session.installationId))
        assertNull(fixture.coordinator.openOnline(session, packageId, subjectId))
    }

    @Test fun `a blank-option Mcq question is rejected`() {
        val fixture = Fixture(
            active = true,
            plaintext = {
                """[{"id":"$questionId","text":"سؤال","type":"Mcq","difficulty":"Easy","tags":[],""" +
                    """"options":[{"id":"$optionId","letter":"A","text":""},{"id":"$optionIdB","letter":"B","text":"خيار"}]}]"""
            }
        )
        assertNull("a blank option is malformed content — fail closed at download", fixture.coordinator.download(session, subjectId))
        assertNull(fixture.store.load(packageId, userId, session.installationId))
        assertNull(fixture.coordinator.openOnline(session, packageId, subjectId))
    }

    // ------------------------------------------------------------------
    // F3 — contentVersion compatibility guard
    // ------------------------------------------------------------------

    @Test fun `a contentVersion 3 manifest is rejected as an unsupported content contract`() {
        val fixture = Fixture(active = true, contentVersion = 3)
        assertNull("A manifest this build cannot parse must fail closed at download", fixture.coordinator.download(session, subjectId))
    }

    @Test fun `an already-stored contentVersion 3 package refuses to open or continue`() {
        val fixture = Fixture(active = true)
        // A v3 record that predates this build's download guard must fail closed at
        // BOTH open paths (decryptAndParse re-checks the stored manifest version).
        fixture.store.saveEnvelope(envelope(contentVersion = 3), session.studentId, session.installationId)
        fixture.store.updateConfirmedStatus(packageId, RevocationStatus.ACTIVE, now, session.studentId, session.installationId)
        assertNull(fixture.coordinator.openOnline(session, packageId, subjectId))
        assertNull(fixture.coordinator.continueOffline(session, packageId, subjectId))
    }

    @Test fun `a contentVersion 2 manifest downloads and opens`() {
        val fixture = Fixture(active = true, contentVersion = 2)
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))
        assertNotNull(fixture.coordinator.openOnline(session, packageId, subjectId))
    }

    // ------------------------------------------------------------------
    // W1a — the ordered (Ordering) capture shape
    // ------------------------------------------------------------------

    @Test fun `ordered capture persists the exact sequence and it round-trips from pendingAnswers`() {
        val fixture = Fixture(active = true)
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))
        assertNotNull(fixture.coordinator.openOnline(session, packageId, subjectId)) // populates the question index

        // Deliberately NOT the payload order — the student's order IS the answer.
        val studentOrder = listOf(optionIdB, optionId)
        assertTrue(fixture.coordinator.captureStructuredAnswer(session, packageId, questionId, 10, orderedOptionIds = studentOrder))

        val pending = fixture.store.pendingAnswers(packageId, userId, session.installationId)
        assertEquals(1, pending.size)
        // The EXACT sequence survives the coordinator→store path: not sorted, not
        // distincted (this is the restore path a recreated player consumes).
        assertEquals(studentOrder, pending.single().orderedOptionIds)
        assertNull("exactly one shape: the sibling payload fields stay null", pending.single().selectedOptionIds)
        assertNull(pending.single().matchingPairs)
        assertNull(pending.single().essayText)

        // LATEST-WINS: re-arranging replaces the draft with the NEW sequence.
        val rearranged = listOf(optionId, optionIdB)
        assertTrue(fixture.coordinator.captureStructuredAnswer(session, packageId, questionId, 20, orderedOptionIds = rearranged))
        val replaced = fixture.store.pendingAnswers(packageId, userId, session.installationId)
        assertEquals(1, replaced.size)
        assertEquals(rearranged, replaced.single().orderedOptionIds)
    }

    @Test fun `ordered capture with duplicate ids is rejected and nothing is persisted`() {
        val fixture = Fixture(active = true)
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))
        assertNotNull(fixture.coordinator.openOnline(session, packageId, subjectId))

        // An arrangement is a PERMUTATION of the question's options — a duplicate
        // id is a corrupt arrangement and fails CLOSED (never normalized away).
        assertFalse(
            fixture.coordinator.captureStructuredAnswer(
                session, packageId, questionId, 10, orderedOptionIds = listOf(optionId, optionIdB, optionId)
            )
        )
        assertTrue(
            "a rejected capture must not persist anything",
            fixture.store.pendingAnswers(packageId, userId, session.installationId).isEmpty()
        )
    }

    @Test fun `an empty ordered capture is treated as an absent shape and fails closed`() {
        val fixture = Fixture(active = true)
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))
        assertNotNull(fixture.coordinator.openOnline(session, packageId, subjectId))

        // An empty sequence is not an answer: the draft would carry NO payload
        // shape, which the exactly-one contract rejects.
        assertFalse(fixture.coordinator.captureStructuredAnswer(session, packageId, questionId, 10, orderedOptionIds = emptyList()))
        assertTrue(fixture.store.pendingAnswers(packageId, userId, session.installationId).isEmpty())
    }

    /**
     * W3 (incomplete images) — three Mcq questions carrying omittedImageCount
     * 2 + 0 + 1: the package-level aggregate must be 3 after EVERY parse
     * (download verification, openOnline, continueOffline — same sum, same
     * persistence, idempotent latest-wins).
     */
    private fun omittedImagesQuestionJson() = """[
        {"id":"$questionId","text":"سؤال بصورتين ناقصتين","type":"Mcq","difficulty":"Easy","tags":[],
         "options":[{"id":"$optionId","letter":"A","text":"خيار"},{"id":"$optionIdB","letter":"B","text":"خيار آخر"}],
         "images":[],"omittedImageCount":2},
        {"id":"$matchingQuestionId","text":"سؤال سليم","type":"Mcq","difficulty":"Easy","tags":[],
         "options":[{"id":"$optionId","letter":"A","text":"خيار"},{"id":"$optionIdB","letter":"B","text":"خيار آخر"}],
         "images":[],"omittedImageCount":0},
        {"id":"$essayQuestionId","text":"سؤال بصورة ناقصة","type":"Mcq","difficulty":"Easy","tags":[],
         "options":[{"id":"$optionId","letter":"A","text":"خيار"},{"id":"$optionIdB","letter":"B","text":"خيار آخر"}],
         "images":[],"omittedImageCount":1}
    ]"""

    @Test fun `download persists the package-level omitted-image aggregate alongside the question index`() {
        // W3 (Owner decision 3C): the verification decrypt inside download() PARSES
        // the plaintext (same validation as open) and persists the aggregate
        // immediately — a listing rendered right after download is already honest.
        val fixture = Fixture(active = true, contentVersion = 2, plaintext = ::omittedImagesQuestionJson)
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))

        assertEquals(listOf(packageId to 3), fixture.store.imageOmissionSummaries)
        val stored = fixture.store.load(packageId, userId, session.installationId)
        assertNotNull(stored)
        assertEquals(3, stored!!.omittedImageCount)
        assertEquals(3, stored.questionIds.size)
    }

    @Test fun `an unparseable plaintext fails the download closed instead of shipping an unopenable package`() {
        // W3: the download verification decrypt now parses — a package whose
        // plaintext cannot parse must fail the download (invalidate + null),
        // never surface as a "downloaded but unopenable" row.
        val fixture = Fixture(active = true, plaintext = { "not-json-at-all" })
        assertNull(fixture.coordinator.download(session, subjectId))
        assertNull(fixture.store.load(packageId, userId, session.installationId))
        assertTrue(fixture.store.imageOmissionSummaries.isEmpty())
    }

    @Test fun `reopening via continueOffline re-parses and re-persists the same aggregate`() {
        // W3 persistence: offline reopening re-derives the SAME sum from the SAME
        // envelope and re-writes it (idempotent latest-wins) — the incompleteness
        // status survives app death and airplane-mode reopens.
        val fixture = Fixture(active = true, contentVersion = 2, plaintext = ::omittedImagesQuestionJson)
        assertEquals(packageId, fixture.coordinator.download(session, subjectId))
        fixture.store.imageOmissionSummaries.clear()

        val reopened = fixture.coordinator.continueOffline(session, packageId, subjectId, now.plusSeconds(1))
        assertNotNull(reopened)
        assertEquals(3, reopened!!.sumOf { it.omittedImageCount })
        // The re-open re-persisted the aggregate (and only it — the sum is stable).
        assertEquals(listOf(packageId to 3), fixture.store.imageOmissionSummaries)
        assertEquals(3, fixture.store.load(packageId, userId, session.installationId)!!.omittedImageCount)
    }

    @Test fun `a legacy record without the aggregate field reads as null, never zero`() {
        // W3 Gson/Unsafe semantics: a record persisted before this field existed
        // has NO aggregate — null means "not computed yet" and must never be
        // consumed as 0 ("complete"). The bridge listing omits the row field then.
        val fixture = Fixture(active = true)
        fixture.store.saveEnvelope(envelope(contentVersion = 1), session.studentId, session.installationId)
        fixture.store.updateConfirmedStatus(packageId, RevocationStatus.ACTIVE, now, session.studentId, session.installationId)
        assertNull(fixture.store.load(packageId, userId, session.installationId)!!.omittedImageCount)
    }

    private inner class Fixture(
        active: Boolean,
        enabled: Boolean = true,
        manifestValiditySeconds: Long = 600,
        contentVersion: Int = 1,
        plaintext: () -> String = ::questionJson
    ) {
        var active = active
        var statusFailure = false
        var statusRejectAuth = false
        var downloadCalls = 0
        /** Offline completion follow-up: the progress ticks the fake client streams (defaults to a full 10/55/99 pass). */
        var progressTicks: List<Int>
            get() = client.progressTicks
            set(value) { client.progressTicks = value }
        /** Offline follow-up (req. 17): the revocation source the fake status API reports. */
        var revocationSource: String? = null
        /** Offline follow-up (req. 17): server-confirmed ADMIN revocation notices. */
        val adminRevocations = mutableListOf<AdminRevocationNotice>()
        val store = InMemoryStore()
        val syncRequests = mutableListOf<OfflineSyncRequest>()
        private val cache = CachedOfflineRevocationStatusProvider()
        /** F12 — the trusted clock anchored at this fixture's `now` (elapsed frozen). */
        private val trustedClock = TrustedClock(
            FakeTrustedClockAnchorStore(),
            wallClock = { now },
            elapsedRealtime = { 0L }
        ).apply { anchor(now) }
        private val envelope = envelope(validitySeconds = manifestValiditySeconds, contentVersion = contentVersion)
        private val client = object : IOfflinePackageClient, ISyncClient {
            override fun issueEntitlement(session: OfflineSession) = "entitlement"
            override fun download(session: OfflineSession, entitlementToken: String, request: OfflinePackageRequest, devicePublicKeySpkiBase64: String): OfflinePackageEnvelope {
                downloadCalls++
                return envelope
            }

            /** Offline completion follow-up: the progress-aware path the bridge streams. */
            var progressTicks = listOf(10, 55, 99)
            override fun downloadWithProgress(session: OfflineSession, entitlementToken: String, request: OfflinePackageRequest, devicePublicKeySpkiBase64: String, onProgress: (Int) -> Unit): OfflinePackageEnvelope {
                downloadCalls++
                progressTicks.forEach(onProgress)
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
            OfflinePackageStatus(id, if (this.active) "active" else "revoked", now.plusSeconds(600), if (this.active) null else now, now, revocationSource)
        }
        private val decryptor = IOfflinePackageDecryptor { _, _, _, _, _ -> plaintext().toByteArray(StandardCharsets.UTF_8) }
        val coordinator = OfflineRuntimeCoordinator(
            trustConfiguration = OfflineTrustConfiguration(enabled, "test-public-key", "test-alias"),
            verifier = decryptor,
            packageClient = client,
            syncClient = client,
            packageStore = store,
            revocationCache = cache,
            revocationRefresher = OfflineRevocationRefresher(statusApi, cache),
            trustedClock = trustedClock,
            publicKeyProvider = { "test-device-public-key" },
            // Offline follow-up (req. 17): the notices seam under test.
            onAdminRevocation = { notice -> adminRevocations.add(notice) }
        )
    }

    /** JVM fake of the encrypted store — binding-checked, question index kept inside the domain record (W2). */
    private class InMemoryStore : IOfflinePackageStore {
        private val records = mutableMapOf<UUID, StoredOfflinePackage>()
        /** W3 — every recordImageOmissionSummary call (packageId → aggregate), for idempotence assertions. */
        val imageOmissionSummaries = mutableListOf<Pair<UUID, Int>>()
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
        /** W3 — mirrors the encrypted store's replaceQuestionIndex guards; the aggregate rides the domain record (round-trip). */
        override fun recordImageOmissionSummary(packageId: UUID, omittedImageCount: Int, userId: UUID, installationId: String) {
            val current = records[packageId]?.takeIf {
                it.envelope.manifest.userId == userId && it.envelope.manifest.installationId == installationId
            } ?: return
            imageOmissionSummaries += packageId to omittedImageCount
            records[packageId] = current.copy(omittedImageCount = omittedImageCount)
        }
        override fun recordAnswer(answer: OfflineAnswer, userId: UUID, installationId: String): Boolean {
            val current = records[answer.packageId] ?: return false
            if (current.envelope.manifest.userId != userId || current.envelope.manifest.installationId != installationId ||
                current.lastConfirmedStatus != RevocationStatus.ACTIVE || answer.questionId !in current.questionIds ||
                !current.envelope.manifest.expiresAt.isAfter(Instant.now())) return false
            // F4 LATEST-WINS — the fake mirrors the encrypted store's merge
            // semantics (same pure ops), so the coordinator tests exercise the
            // real dedup/replace contract.
            records[answer.packageId] = current.copy(
                answers = OfflineAnswerListOps.mergeAnswerDraft(current.answers, answer)
            )
            return true
        }
        override fun pendingAnswers(packageId: UUID, userId: UUID, installationId: String): List<OfflineAnswer> =
            load(packageId, userId, installationId)?.answers?.filterNot { it.synced } ?: emptyList()
        override fun markAnswersSynced(packageId: UUID, localAttemptIds: Collection<UUID>, userId: UUID, installationId: String) {
            val current = records[packageId] ?: return
            val ids = localAttemptIds.toSet()
            records[packageId] = current.copy(answers = current.answers.map { if (it.localAttemptId in ids) it.copy(synced = true) else it })
        }
        /** F4 — removes ONLY the acknowledged answers; rejected/ambiguous stay pending. */
        override fun acknowledgeAnswers(accepted: List<OfflineAnswer>, userId: UUID, installationId: String) {
            if (accepted.isEmpty()) return
            accepted.groupBy(OfflineAnswer::packageId).forEach { (packageId, acknowledged) ->
                val current = records[packageId]?.takeIf {
                    it.envelope.manifest.userId == userId && it.envelope.manifest.installationId == installationId
                } ?: return@forEach
                val remaining = OfflineAnswerListOps.removeAcknowledged(current.answers, acknowledged)
                records[packageId] = current.copy(answers = remaining)
            }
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
        override fun totalBytes(): Long = 0L

        var wipeAllCalls = 0
            private set
    }

    private fun envelope(validitySeconds: Long = 600, contentVersion: Int = 1) = OfflinePackageEnvelope(
        OfflinePackageManifest(packageId, userId, session.installationId, contentVersion, listOf(subjectId), now.minusSeconds(10), now.plusSeconds(validitySeconds), "nonce", "aad", "signature"),
        "ciphertext", "tag", "wrapped", "receipt"
    )

    /** The v1 legacy shape: exactly the six camelCase fields, one choice (two options). */
    private fun questionJson() =
        """[{"id":"$questionId","text":"سؤال حقيقي من حزمة مفكوكة","type":"SingleChoice","difficulty":"Easy","tags":["phase45"],"options":[{"id":"$optionId","letter":"A","text":"خيار"},{"id":"$optionIdB","letter":"B","text":"خيار آخر"}]}]"""

    /** F3 — the contentVersion 2 shape: every field of the frozen camelCase contract, three question types. */
    private fun v2MixedQuestionJson() = """[
        {"id":"$questionId","text":"سؤال غني","textHtml":"<p>نص غني</p>","type":"Mcq","difficulty":"Hard","year":2024,
         "tags":["cardiology"],"paragraphTag":"الفصل الأول","reference":"مرجع القلب",
         "explanation":"شرح عادي","explanationHtml":"<p>شرح غني</p>","matching":null,
         "options":[{"id":"$optionId","letter":"A","text":"خيار أول","textHtml":"<b>خيار غني</b>","imageUrl":"data:image/png;base64,BBBB"},
                    {"id":"$optionIdB","letter":"B","text":"خيار ثانٍ","textHtml":null,"imageUrl":null}],
         "images":[{"id":"99999999-9999-4999-8999-999999999999","imageUrl":"data:image/png;base64,iVBORw0KGgo","altText":"وصف بديل","caption":"تعليق الصورة","sortOrder":0}],
         "omittedImageCount":1},
        {"id":"$matchingQuestionId","text":"صل كل عنصر بزوج","textHtml":null,"type":"Matching","difficulty":"Easy","year":null,
         "tags":[],"paragraphTag":null,"reference":null,"explanation":"","explanationHtml":null,
         "matching":{"prompts":[{"id":"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1","text":"prompt-a","sortOrder":1},
                            {"id":"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa2","text":"prompt-b","sortOrder":2}],
                  "targets":[{"id":"bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbb1","text":"target-x","sortOrder":1},
                            {"id":"bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbb2","text":"target-y","sortOrder":2}],
                  "allowMultiMap":true,"promptNumbering":"digits","targetNumbering":null},
         "options":[],"images":[],"omittedImageCount":0},
        {"id":"$essayQuestionId","text":"اكتب مقالاً عن...","textHtml":null,"type":"Essay","difficulty":"Medium","year":null,
         "tags":[],"paragraphTag":null,"reference":null,"explanation":"شرح المقال","explanationHtml":null,"matching":null,
         "options":[],"images":[],"omittedImageCount":0}
    ]"""

    private fun oneTargetMatchingJson() =
        """[{"id":"$matchingQuestionId","text":"صل","type":"Matching","difficulty":"Easy","tags":[],
            "matching":{"prompts":[{"id":"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1","text":"p1","sortOrder":0},
                              {"id":"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa2","text":"p2","sortOrder":1}],
                     "targets":[{"id":"bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbb1","text":"t1","sortOrder":0}],
                     "allowMultiMap":false,"promptNumbering":null,"targetNumbering":null},
            "options":[],"images":[],"omittedImageCount":0}]"""

    private fun essayJson() =
        """[{"id":"$essayQuestionId","text":"اكتب مقالاً","type":"Essay","difficulty":"Hard","tags":[],"options":[],"images":[],"omittedImageCount":0}]"""
}
