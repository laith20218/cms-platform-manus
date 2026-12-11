package com.cms.student.bank

import com.cms.student.security.OfflineAnswerKeyWire
import com.cms.student.security.OfflineAnswerPair
import com.cms.student.security.OfflineMatchingItem
import com.cms.student.security.OfflineMatchingPayload
import com.cms.student.security.OfflineQuestion
import com.cms.student.security.OfflineQuestionOption
import com.cms.student.security.OfflineQuestionTypes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/**
 * The offline practice GRADING engine matrix (Owner decision 2026-12:
 * immediate offline correctness feedback). Every question type the online
 * practice bank supports, graded LOCALLY with exactly the server's rules:
 *
 *  - single choice: exact id equality;
 *  - set choice (MultipleSelect/Clinical/ImageBased/Interactive): exact SET
 *    equality — subset/superset/duplicates are WRONG;
 *  - ordering: element-wise SEQUENCE equality (the same items in another
 *    order are a different answer; duplicates/foreign ids wrong, never error);
 *  - matching (single-map): per-prompt bijection — a second target for the
 *    same prompt, a missing prompt, or a foreign prompt grades wrong;
 *  - matching (multi-map): per-prompt submitted target SET equality;
 *  - essay: NEVER locally graded (verdict Essay + model answer disclosure);
 *  - missing/incomplete keys: Unsupported — disclosed, never guessed.
 */
class OfflinePracticeGradingTest {

    private fun option(id: UUID, letter: String = "أ") = OfflineQuestionOption(id, letter, "خيار $letter", null, null)

    private fun question(
        type: String,
        options: List<OfflineQuestionOption>,
        key: OfflineAnswerKeyWire? = null,
        matching: OfflineMatchingPayload? = null
    ) = OfflineQuestion(
        id = UUID.randomUUID(),
        text = "سؤال",
        type = type,
        difficulty = "Medium",
        tags = emptyList(),
        options = options,
        explanation = "شرح السؤال",
        answerKey = key,
        matching = matching
    )

    // ===== single choice (Mcq / TrueFalse) =====

    @Test
    fun `mcq correct and incorrect`() {
        val correctId = UUID.randomUUID()
        val otherId = UUID.randomUUID()
        val q = question(
            OfflineQuestionTypes.MCQ,
            listOf(option(correctId, "أ"), option(otherId, "ب")),
            OfflineAnswerKeyWire(correctOptionId = correctId)
        )
        assertEquals(
            OfflinePracticeGrading.Verdict.Graded(true),
            OfflinePracticeGrading.grade(q, OfflinePracticeAttempt(q.id, singleOptionId = correctId))
        )
        assertEquals(
            OfflinePracticeGrading.Verdict.Graded(false),
            OfflinePracticeGrading.grade(q, OfflinePracticeAttempt(q.id, singleOptionId = otherId))
        )
    }

    @Test
    fun `true_false grades through the single path`() {
        val correctId = UUID.randomUUID()
        val q = question(
            OfflineQuestionTypes.TRUE_FALSE,
            listOf(option(correctId, "صح"), option(UUID.randomUUID(), "خطأ")),
            OfflineAnswerKeyWire(correctOptionId = correctId)
        )
        assertEquals(
            OfflinePracticeGrading.Verdict.Graded(true),
            OfflinePracticeGrading.grade(q, OfflinePracticeAttempt(q.id, singleOptionId = correctId))
        )
    }

    // ===== set choice (MultipleSelect + the offline-exam family) =====

    @Test
    fun `multiple_select exact set equality`() {
        val a = UUID.randomUUID(); val b = UUID.randomUUID(); val c = UUID.randomUUID()
        val q = question(
            OfflineQuestionTypes.MULTIPLE_SELECT,
            listOf(option(a), option(b), option(c)),
            OfflineAnswerKeyWire(correctOptionIds = listOf(a, b))
        )
        // exact set (order irrelevant)
        assertEquals(
            OfflinePracticeGrading.Verdict.Graded(true),
            OfflinePracticeGrading.grade(q, OfflinePracticeAttempt(q.id, selectedOptionIds = listOf(b, a)))
        )
        // subset → wrong
        assertEquals(
            OfflinePracticeGrading.Verdict.Graded(false),
            OfflinePracticeGrading.grade(q, OfflinePracticeAttempt(q.id, selectedOptionIds = listOf(a)))
        )
        // superset → wrong
        assertEquals(
            OfflinePracticeGrading.Verdict.Graded(false),
            OfflinePracticeGrading.grade(q, OfflinePracticeAttempt(q.id, selectedOptionIds = listOf(a, b, c)))
        )
    }

    @Test
    fun `clinical image_based interactive grade through the set path`() {
        for (type in listOf(OfflineQuestionTypes.CLINICAL, OfflineQuestionTypes.IMAGE_BASED, OfflineQuestionTypes.INTERACTIVE)) {
            val a = UUID.randomUUID(); val b = UUID.randomUUID()
            val q = question(type, listOf(option(a), option(b)), OfflineAnswerKeyWire(correctOptionIds = listOf(a, b)))
            assertEquals(
                "set grading for $type",
                OfflinePracticeGrading.Verdict.Graded(true),
                OfflinePracticeGrading.grade(q, OfflinePracticeAttempt(q.id, selectedOptionIds = listOf(a, b)))
            )
        }
    }

    @Test
    fun `duplicate selections in a set answer are wrong`() {
        val a = UUID.randomUUID(); val b = UUID.randomUUID()
        val q = question(
            OfflineQuestionTypes.MULTIPLE_SELECT,
            listOf(option(a), option(b)),
            OfflineAnswerKeyWire(correctOptionIds = listOf(a, b))
        )
        assertEquals(
            OfflinePracticeGrading.Verdict.Graded(false),
            OfflinePracticeGrading.grade(q, OfflinePracticeAttempt(q.id, selectedOptionIds = listOf(a, a, b)))
        )
    }

    // ===== ordering (sequence) =====

    @Test
    fun `ordering grades element wise - same items another order is wrong`() {
        val a = UUID.randomUUID(); val b = UUID.randomUUID(); val c = UUID.randomUUID()
        val q = question(
            OfflineQuestionTypes.ORDERING,
            listOf(option(a), option(b), option(c)),
            OfflineAnswerKeyWire(correctOrderOptionIds = listOf(a, b, c))
        )
        assertEquals(
            OfflinePracticeGrading.Verdict.Graded(true),
            OfflinePracticeGrading.grade(q, OfflinePracticeAttempt(q.id, orderedOptionIds = listOf(a, b, c)))
        )
        assertEquals(
            OfflinePracticeGrading.Verdict.Graded(false),
            OfflinePracticeGrading.grade(q, OfflinePracticeAttempt(q.id, orderedOptionIds = listOf(a, c, b)))
        )
        // a duplicate in the sequence is a wrong answer, never an error
        assertEquals(
            OfflinePracticeGrading.Verdict.Graded(false),
            OfflinePracticeGrading.grade(q, OfflinePracticeAttempt(q.id, orderedOptionIds = listOf(a, a, c)))
        )
    }

    // ===== matching =====

    private fun matchingFixture(multiMap: Boolean): OfflinePracticeFixture {
        val p1 = UUID.randomUUID(); val p2 = UUID.randomUUID()
        val t1 = UUID.randomUUID(); val t2 = UUID.randomUUID()
        val payload = OfflineMatchingPayload(
            prompts = listOf(OfflineMatchingItem(p1, "أ", 1), OfflineMatchingItem(p2, "ب", 2)),
            targets = listOf(OfflineMatchingItem(t1, "١", 1), OfflineMatchingItem(t2, "٢", 2)),
            allowMultiMap = multiMap
        )
        val key = OfflineAnswerKeyWire(
            correctPairs = listOf(OfflineAnswerPair(p1, t2), OfflineAnswerPair(p2, t1))
        )
        val q = question(OfflineQuestionTypes.MATCHING, emptyList(), key, payload)
        return OfflinePracticeFixture(q, p1, p2, t1, t2)
    }

    private data class OfflinePracticeFixture(
        val q: OfflineQuestion,
        val p1: UUID, val p2: UUID, val t1: UUID, val t2: UUID
    )

    @Test
    fun `matching single map - bijection semantics`() {
        val f = matchingFixture(multiMap = false)
        // correct: p1→t2, p2→t1
        assertEquals(
            OfflinePracticeGrading.Verdict.Graded(true),
            OfflinePracticeGrading.grade(
                f.q,
                OfflinePracticeAttempt(
                    f.q.id,
                    matchingPairs = listOf(OfflineAnswerPair(f.p1, f.t2), OfflineAnswerPair(f.p2, f.t1))
                )
            )
        )
        // one pair wrong
        assertEquals(
            OfflinePracticeGrading.Verdict.Graded(false),
            OfflinePracticeGrading.grade(
                f.q,
                OfflinePracticeAttempt(
                    f.q.id,
                    matchingPairs = listOf(OfflineAnswerPair(f.p1, f.t1), OfflineAnswerPair(f.p2, f.t1))
                )
            )
        )
        // a missing pair (p2 unanswered) is wrong
        assertEquals(
            OfflinePracticeGrading.Verdict.Graded(false),
            OfflinePracticeGrading.grade(
                f.q,
                OfflinePracticeAttempt(f.q.id, matchingPairs = listOf(OfflineAnswerPair(f.p1, f.t2)))
            )
        )
        // a SECOND target for the same prompt is wrong (sentinel mismatch)
        assertEquals(
            OfflinePracticeGrading.Verdict.Graded(false),
            OfflinePracticeGrading.grade(
                f.q,
                OfflinePracticeAttempt(
                    f.q.id,
                    matchingPairs = listOf(
                        OfflineAnswerPair(f.p1, f.t1), OfflineAnswerPair(f.p1, f.t2),
                        OfflineAnswerPair(f.p2, f.t1)
                    )
                )
            )
        )
        // a foreign prompt in the submission is wrong
        assertEquals(
            OfflinePracticeGrading.Verdict.Graded(false),
            OfflinePracticeGrading.grade(
                f.q,
                OfflinePracticeAttempt(
                    f.q.id,
                    matchingPairs = listOf(
                        OfflineAnswerPair(f.p1, f.t2), OfflineAnswerPair(f.p2, f.t1),
                        OfflineAnswerPair(UUID.randomUUID(), f.t1)
                    )
                )
            )
        )
    }

    @Test
    fun `matching missing prompt answer key is unsupported`() {
        val f = matchingFixture(multiMap = false)
        val incomplete = question(
            OfflineQuestionTypes.MATCHING,
            emptyList(),
            OfflineAnswerKeyWire(correctPairs = listOf(OfflineAnswerPair(f.p1, f.t2))),
            f.q.matching
        )

        assertEquals(
            OfflinePracticeGrading.Verdict.Unsupported,
            OfflinePracticeGrading.grade(
                incomplete,
                OfflinePracticeAttempt(
                    incomplete.id,
                    matchingPairs = listOf(OfflineAnswerPair(f.p1, f.t2), OfflineAnswerPair(f.p2, f.t1))
                )
            )
        )
    }

    @Test
    fun `matching multi map - per prompt set equality`() {
        // multi-map: p1 correctly maps to {t1}; the student submitted {t1, t2} → wrong.
        val p1 = UUID.randomUUID(); val p2 = UUID.randomUUID()
        val t1 = UUID.randomUUID(); val t2 = UUID.randomUUID()
        val payload = OfflineMatchingPayload(
            prompts = listOf(OfflineMatchingItem(p1, "أ", 1), OfflineMatchingItem(p2, "ب", 2)),
            targets = listOf(OfflineMatchingItem(t1, "١", 1), OfflineMatchingItem(t2, "٢", 2)),
            allowMultiMap = true
        )
        val key = OfflineAnswerKeyWire(
            correctPairs = listOf(OfflineAnswerPair(p1, t1), OfflineAnswerPair(p2, t2))
        )
        val q = question(OfflineQuestionTypes.MATCHING, emptyList(), key, payload)

        assertEquals(
            OfflinePracticeGrading.Verdict.Graded(true),
            OfflinePracticeGrading.grade(
                q,
                OfflinePracticeAttempt(q.id, matchingPairs = listOf(OfflineAnswerPair(p1, t1), OfflineAnswerPair(p2, t2)))
            )
        )
        assertEquals(
            OfflinePracticeGrading.Verdict.Graded(false),
            OfflinePracticeGrading.grade(
                q,
                OfflinePracticeAttempt(
                    q.id,
                    matchingPairs = listOf(OfflineAnswerPair(p1, t1), OfflineAnswerPair(p1, t2), OfflineAnswerPair(p2, t2))
                )
            )
        )
    }

    // ===== essay =====

    @Test
    fun `essay is recorded never graded - model answer disclosed`() {
        val q = question(
            OfflineQuestionTypes.ESSAY,
            emptyList(),
            OfflineAnswerKeyWire(essayModelAnswer = "الإجابة النموذجية")
        )
        val verdict = OfflinePracticeGrading.grade(q, OfflinePracticeAttempt(q.id, essayText = "إجابة الطالب"))
        assertTrue(verdict is OfflinePracticeGrading.Verdict.Essay)
        assertEquals("الإجابة النموذجية", OfflinePracticeGrading.essayModelAnswerOf(q))
    }

    // ===== unsupported / ungraded =====

    @Test
    fun `missing key is unsupported - never guessed`() {
        val q = question(OfflineQuestionTypes.MCQ, listOf(option(UUID.randomUUID()), option(UUID.randomUUID())), key = null)
        assertEquals(
            OfflinePracticeGrading.Verdict.Unsupported,
            OfflinePracticeGrading.grade(q, OfflinePracticeAttempt(q.id, singleOptionId = UUID.randomUUID()))
        )
    }

    @Test
    fun `incomplete key shape is unsupported`() {
        // an MCQ with a SET-shaped key: the shapes do not match → unsupported,
        // never a guessed interpretation.
        val a = UUID.randomUUID()
        val q = question(
            OfflineQuestionTypes.MCQ,
            listOf(option(a), option(UUID.randomUUID())),
            OfflineAnswerKeyWire(correctOptionIds = listOf(a))
        )
        assertEquals(
            OfflinePracticeGrading.Verdict.Unsupported,
            OfflinePracticeGrading.grade(q, OfflinePracticeAttempt(q.id, singleOptionId = a))
        )
    }

    @Test
    fun `multi-shape attempt is unsupported`() {
        val a = UUID.randomUUID()
        val q = question(
            OfflineQuestionTypes.MCQ,
            listOf(option(a), option(UUID.randomUUID())),
            OfflineAnswerKeyWire(correctOptionId = a)
        )
        val both = OfflinePracticeAttempt(q.id, singleOptionId = a, essayText = "also an essay")
        assertEquals(OfflinePracticeGrading.Verdict.Unsupported, OfflinePracticeGrading.grade(q, both))
    }

    @Test
    fun `explanation uses plain text with html fallback`() {
        val plain = question(OfflineQuestionTypes.MCQ, emptyList(), null, explanation = "النص")
        assertEquals("النص", OfflinePracticeGrading.explanationOf(plain))
        val htmlOnly = question(OfflineQuestionTypes.MCQ, emptyList(), null, explanation = null, explanationHtml = "<b>شرح</b>")
        assertEquals("<b>شرح</b>", OfflinePracticeGrading.explanationOf(htmlOnly))
        val none = question(OfflineQuestionTypes.MCQ, emptyList(), null, explanation = null, explanationHtml = null)
        assertNull(OfflinePracticeGrading.explanationOf(none))
        assertNotNull(none)
    }
}

/** Local helper: the question() factory with optional explanation overrides. */
private fun question(
    type: String,
    options: List<OfflineQuestionOption>,
    key: OfflineAnswerKeyWire?,
    matching: OfflineMatchingPayload? = null,
    explanation: String? = "شرح السؤال",
    explanationHtml: String? = null
) = OfflineQuestion(
    id = UUID.randomUUID(),
    text = "سؤال",
    type = type,
    difficulty = "Medium",
    tags = emptyList(),
    options = options,
    explanation = explanation,
    explanationHtml = explanationHtml,
    answerKey = key,
    matching = matching
)
