package com.cms.student.bank

import com.cms.student.security.OfflineQuestion
import com.cms.student.security.OfflineQuestionOption
import com.cms.student.security.OfflineQuestionTypes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/**
 * JVM tests for the offline question-bank's PURE logic — the state ops
 * (favorites queue + accepted-answer acks that gate explanations) and the
 * payload-driven filtering/facets. No Android types, no Robolectric (the
 * project does not use it): the keystore/file-bound store cannot run
 * off-device, which is exactly why this logic lives in pure objects.
 */
class OfflineBankStateOpsTest {

    private fun state() = PersistedBankState(installationId = "install-1")

    // =====================================================================
    // Favorites — latest-wins local toggle + honest sync states
    // =====================================================================

    @Test
    fun `toggle marks a question and queues an add op`() {
        val questionId = UUID.randomUUID().toString()
        val next = OfflineBankStateOps.toggleFavorite(state(), questionId)
        assertTrue(questionId in next.favoriteQuestionIds)
        assertEquals(PersistedFavoriteOp(add = true, attempts = 0), next.pendingFavoriteOps[questionId])
    }

    @Test
    fun `toggle twice unmarks with a remove op queued and never two contradicting ops`() {
        val questionId = UUID.randomUUID().toString()
        val once = OfflineBankStateOps.toggleFavorite(state(), questionId)
        val twice = OfflineBankStateOps.toggleFavorite(once, questionId)
        assertTrue(questionId !in twice.favoriteQuestionIds)
        assertEquals(1, twice.pendingFavoriteOps.size)
        // LATEST-WINS: the remove op REPLACES the add op (never both queued);
        // the attempts counter carries over — only a sync failure grows it.
        assertEquals(PersistedFavoriteOp(add = false, attempts = 0), twice.pendingFavoriteOps[questionId])
    }

    @Test
    fun `rapid flip-flopping keeps exactly one desired op with a preserved attempt count`() {
        val questionId = UUID.randomUUID().toString()
        var current = state()
        // Mark, sync-fail once (attempts grows), then flip back and forth.
        current = OfflineBankStateOps.toggleFavorite(current, questionId)
        current = OfflineBankStateOps.favoriteSyncFailed(current, questionId)
        current = OfflineBankStateOps.toggleFavorite(current, questionId) // unmark
        current = OfflineBankStateOps.toggleFavorite(current, questionId) // mark again
        assertEquals(PersistedFavoriteOp(add = true, attempts = 1), current.pendingFavoriteOps[questionId])
        assertEquals(1, current.pendingFavoriteOps.size)
    }

    @Test
    fun `favoriteSyncSucceeded drops the op and favoriteSyncFailed bumps attempts`() {
        val questionId = UUID.randomUUID().toString()
        val queued = OfflineBankStateOps.toggleFavorite(state(), questionId)
        val failed = OfflineBankStateOps.favoriteSyncFailed(queued, questionId)
        assertEquals(PersistedFavoriteOp(add = true, attempts = 1), failed.pendingFavoriteOps[questionId])
        val succeeded = OfflineBankStateOps.favoriteSyncSucceeded(failed, questionId)
        assertTrue(questionId !in succeeded.pendingFavoriteOps)
        // The MARK stays — only the queue op is gone (the mark is local truth).
        assertTrue(questionId in succeeded.favoriteQuestionIds)
    }

    // =====================================================================
    // Accepted-answer acks — the explanation gate
    // =====================================================================

    @Test
    fun `a synced package unlocks only the answers the server accepted`() {
        val packageId = UUID.randomUUID().toString()
        val acceptedQuestion = UUID.randomUUID().toString()
        val rejectedQuestion = UUID.randomUUID().toString()
        val before = setOf(acceptedQuestion, rejectedQuestion)
        val after = setOf(rejectedQuestion) // still pending = the server refused it
        val next = OfflineBankStateOps.recordAcceptedAcks(state(), packageId, before, after, answersSynced = true)
        assertTrue(OfflineBankStateOps.explanationUnlocked(next, packageId, acceptedQuestion))
        assertFalse(OfflineBankStateOps.explanationUnlocked(next, packageId, rejectedQuestion))
    }

    @Test
    fun `a failed or rejected sync unlocks nothing`() {
        val packageId = UUID.randomUUID().toString()
        val question = UUID.randomUUID().toString()
        val next = OfflineBankStateOps.recordAcceptedAcks(
            state(), packageId, setOf(question), setOf(question), answersSynced = false
        )
        assertFalse(OfflineBankStateOps.explanationUnlocked(next, packageId, question))
    }

    @Test
    fun `accepted acks accumulate across passes and persist per package`() {
        val packageId = UUID.randomUUID().toString()
        val otherPackage = UUID.randomUUID().toString()
        val firstQuestion = UUID.randomUUID().toString()
        val secondQuestion = UUID.randomUUID().toString()
        var current = state()
        current = OfflineBankStateOps.recordAcceptedAcks(current, packageId, setOf(firstQuestion), emptySet(), true)
        current = OfflineBankStateOps.recordAcceptedAcks(current, packageId, setOf(secondQuestion), emptySet(), true)
        current = OfflineBankStateOps.recordAcceptedAcks(current, otherPackage, setOf(secondQuestion), emptySet(), true)
        assertTrue(OfflineBankStateOps.explanationUnlocked(current, packageId, firstQuestion))
        assertTrue(OfflineBankStateOps.explanationUnlocked(current, packageId, secondQuestion))
        assertFalse("the ack is package-scoped", OfflineBankStateOps.explanationUnlocked(current, otherPackage, firstQuestion))
    }

    @Test
    fun `no pending answers means no new unlocks and no state churn`() {
        val packageId = UUID.randomUUID().toString()
        val before = state()
        val next = OfflineBankStateOps.recordAcceptedAcks(before, packageId, emptySet(), emptySet(), answersSynced = true)
        assertEquals(before, next)
    }

    // =====================================================================
    // Payload-driven facets + filtering — no scope the package does not carry
    // =====================================================================

    private fun question(
        text: String,
        year: Int? = null,
        tags: List<String> = emptyList(),
        paragraphTag: String? = null,
        type: String = OfflineQuestionTypes.MCQ,
        difficulty: String = "Medium"
    ) = OfflineQuestion(
        id = UUID.randomUUID(),
        text = text,
        type = type,
        difficulty = difficulty,
        tags = tags,
        options = listOf(
            OfflineQuestionOption(UUID.randomUUID(), "A", "خيار أول"),
            OfflineQuestionOption(UUID.randomUUID(), "B", "خيار ثانٍ")
        ),
        year = year,
        paragraphTag = paragraphTag
    )

    @Test
    fun `facets derive only from what the questions carry`() {
        val questions = listOf(
            question("س1", year = 2024, tags = listOf("فرع عصبية"), paragraphTag = "الجمجمة"),
            question("س2", year = 2024, tags = listOf("فرع عصبية")),
            question("س3", year = 2023)
        )
        val facets = OfflineBankFiltering.facetsOf(questions)
        assertEquals(listOf(2024, 2023), facets.years)
        assertEquals(listOf("الجمجمة", "فرع عصبية"), facets.tags)
        assertEquals(listOf("Medium"), facets.difficulties)
        assertEquals(listOf("Mcq"), facets.types)
    }

    @Test
    fun `facets omit empty dimensions entirely`() {
        val questions = listOf(question("س1"))
        val facets = OfflineBankFiltering.facetsOf(questions)
        assertTrue(facets.years.isEmpty())
        assertTrue(facets.tags.isEmpty())
        assertEquals(1, facets.types.size)
    }

    @Test
    fun `year and tag and type filters narrow honestly and combine`() {
        val q2024Tagged = question("تشريح", year = 2024, tags = listOf("عصبية"))
        val q2024Untagged = question("فيزيولوجيا", year = 2024)
        val q2023 = question("نسيج", year = 2023, tags = listOf("عصبية"))
        val questions = listOf(q2024Tagged, q2024Untagged, q2023)

        assertEquals(listOf(q2024Tagged, q2024Untagged), OfflineBankFiltering.apply(questions, OfflineBankFiltering.Filter(year = 2024)))
        assertEquals(listOf(q2024Tagged, q2023), OfflineBankFiltering.apply(questions, OfflineBankFiltering.Filter(tag = "عصبية")))
        assertEquals(listOf(q2024Tagged), OfflineBankFiltering.apply(questions, OfflineBankFiltering.Filter(year = 2024, tag = "عصبية")))
        assertEquals(questions, OfflineBankFiltering.apply(questions, OfflineBankFiltering.Filter()))
    }

    @Test
    fun `search matches the question text case-insensitively and never throws`() {
        val q1 = question("ما هو الفرع العصبي للعين")
        val q2 = question("اذكر عضلات المضغ")
        val questions = listOf(q1, q2)
        assertEquals(listOf(q1), OfflineBankFiltering.apply(questions, OfflineBankFiltering.Filter(search = "عصبي")))
        assertEquals(listOf(q1), OfflineBankFiltering.apply(questions, OfflineBankFiltering.Filter(search = "  الفرع  ")))
        assertEquals(questions, OfflineBankFiltering.apply(questions, OfflineBankFiltering.Filter(search = "  ")))
        assertTrue(OfflineBankFiltering.apply(questions, OfflineBankFiltering.Filter(search = "غير موجود")).isEmpty())
    }

    @Test
    fun `type and difficulty labels are the honest Arabic bank vocabulary`() {
        assertEquals("وصل", OfflineBankFiltering.typeLabel(OfflineQuestionTypes.MATCHING))
        assertEquals("ترتيب", OfflineBankFiltering.typeLabel(OfflineQuestionTypes.ORDERING))
        assertEquals("مقالي", OfflineBankFiltering.typeLabel(OfflineQuestionTypes.ESSAY))
        assertEquals("UnknownType", OfflineBankFiltering.typeLabel("UnknownType"))
        assertEquals("سهل", OfflineBankFiltering.difficultyLabel("Easy"))
        assertEquals("صعب", OfflineBankFiltering.difficultyLabel("Hard"))
        assertEquals("متوسط", OfflineBankFiltering.difficultyLabel("medium"))
    }
}
