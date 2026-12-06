package com.cms.student.bridge

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W1a JVM tests for [OrderingArrangement] — the pure ordering-arrangement logic
 * of the Ordering question type (the native fallback player renders from it,
 * so every decision here is the decision the student sees).
 *
 * The FNV-1a expectations below were computed INDEPENDENTLY of the
 * implementation (a separate FNV-1a 32-bit script over the same
 * "questionId:optionId" strings) — they pin the exact shuffle, not merely its
 * stability.
 */
class OrderingArrangementTest {

    private val questionId = UUID.fromString("11111111-2222-4333-8444-555555555555")
    private val otherQuestionId = UUID.fromString("22222222-2222-4222-8222-222222222222")
    private val optionA = UUID.fromString("aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee")
    private val optionB = UUID.fromString("99999999-8888-4777-8666-555555555555")
    private val optionC = UUID.fromString("cccccccc-cccc-4ccc-8ccc-cccccccccccc")

    // ------------------------------------------------------------------
    // The deterministic initial-display shuffle
    // ------------------------------------------------------------------

    @Test
    fun `the initial display order is the fnv-1a stable sort with the pinned hash values`() {
        // Computed independently: FNV-1a 32 of "questionId:optionId".
        // A -> 0xab4df247, B -> 0x57427bc9, C -> 0x3c9463b6  => order C, B, A.
        assertEquals(0xab4df247L, OrderingArrangement.stableOptionHash(questionId, optionA))
        assertEquals(0x57427bc9L, OrderingArrangement.stableOptionHash(questionId, optionB))
        assertEquals(0x3c9463b6L, OrderingArrangement.stableOptionHash(questionId, optionC))

        // The shuffle sorts by (hash, optionId string) — the pinned order for this
        // question is C (smallest hash), then B, then A.
        assertEquals(
            listOf(optionC, optionB, optionA),
            OrderingArrangement.initialDisplayOrder(questionId, listOf(optionA, optionB, optionC))
        )
    }

    @Test
    fun `the initial display order is stable across invocations and input order`() {
        val options = listOf(optionA, optionB, optionC)
        val first = OrderingArrangement.initialDisplayOrder(questionId, options)
        val second = OrderingArrangement.initialDisplayOrder(questionId, options)
        val reordered = OrderingArrangement.initialDisplayOrder(questionId, options.reversed())

        assertEquals("same question + same options => the same order every time", first, second)
        assertEquals("the payload order feeds a stable SORT — input order never leaks", first, reordered)
    }

    @Test
    fun `the initial display order is a permutation of the option ids and differs from the payload order`() {
        val options = listOf(optionA, optionB, optionC)
        val shuffled = OrderingArrangement.initialDisplayOrder(questionId, options)

        assertEquals("the shuffle is a permutation (same items, same count)", options.sorted(), shuffled.sorted())
        assertNotEquals(
            "a well-chosen fixture where the shuffle must NOT be the payload order " +
                "(the payload order is never the answer — this pins the defense against bank-order packages)",
            options,
            shuffled
        )
    }

    @Test
    fun `different question ids may shuffle the same options differently`() {
        val options = listOf(optionA, optionB, optionC)
        val forQuestion = OrderingArrangement.initialDisplayOrder(questionId, options)
        val forOtherQuestion = OrderingArrangement.initialDisplayOrder(otherQuestionId, options)

        // Both are permutations; this fixture was chosen (independently computed)
        // so the two orders differ — the shuffle is bound to the QUESTION, not a
        // global constant an attacker could precompute once for all questions.
        assertEquals(options.sorted(), forQuestion.sorted())
        assertEquals(options.sorted(), forOtherQuestion.sorted())
        assertNotEquals(forQuestion, forOtherQuestion)
    }

    // ------------------------------------------------------------------
    // Restore — a pending answer's sequence beats the shuffle
    // ------------------------------------------------------------------

    @Test
    fun `a restored pending sequence wins over the shuffle and is returned verbatim`() {
        val options = listOf(optionA, optionB, optionC)
        val studentOrder = listOf(optionB, optionC, optionA)

        assertEquals(
            "the student's own arrangement renders back exactly as they left it — never re-sorted",
            studentOrder,
            OrderingArrangement.restoredOrInitial(questionId, options, studentOrder)
        )
        assertNotEquals(
            "and it is NOT the deterministic shuffle it overrides",
            OrderingArrangement.initialDisplayOrder(questionId, options),
            OrderingArrangement.restoredOrInitial(questionId, options, studentOrder)
        )
    }

    @Test
    fun `a stale or partial restored sequence falls back to the deterministic initial display`() {
        val options = listOf(optionA, optionB, optionC)
        val expectedFallback = OrderingArrangement.initialDisplayOrder(questionId, options)

        // A foreign id (an option from an older package), a partial sequence, a
        // duplicated id, null and empty all degrade to the same safe initial order.
        assertEquals(expectedFallback, OrderingArrangement.restoredOrInitial(questionId, options, listOf(optionA, optionB, UUID.randomUUID())))
        assertEquals(expectedFallback, OrderingArrangement.restoredOrInitial(questionId, options, listOf(optionA, optionB)))
        assertEquals(expectedFallback, OrderingArrangement.restoredOrInitial(questionId, options, listOf(optionA, optionA, optionB)))
        assertEquals(expectedFallback, OrderingArrangement.restoredOrInitial(questionId, options, null))
        assertEquals(expectedFallback, OrderingArrangement.restoredOrInitial(questionId, options, emptyList()))
    }

    // ------------------------------------------------------------------
    // Moves — up/down with boundaries
    // ------------------------------------------------------------------

    @Test
    fun `moving up swaps with the previous slot and moving down with the next`() {
        val arrangement = listOf(optionA, optionB, optionC)

        // move optionB (position 1) up => B, A, C
        assertEquals(listOf(optionB, optionA, optionC), OrderingArrangement.moveOption(arrangement, 1, -1))
        // move optionB (position 1) down => A, C, B
        assertEquals(listOf(optionA, optionC, optionB), OrderingArrangement.moveOption(arrangement, 1, +1))
    }

    @Test
    fun `moves at the boundaries leave the arrangement unchanged`() {
        val arrangement = listOf(optionA, optionB, optionC)

        assertEquals("no slot above the first option", arrangement, OrderingArrangement.moveOption(arrangement, 0, -1))
        assertEquals("no slot below the last option", arrangement, OrderingArrangement.moveOption(arrangement, 2, +1))
        assertEquals("an out-of-bounds position is a no-op", arrangement, OrderingArrangement.moveOption(arrangement, 7, -1))
        assertEquals("a zero delta is a no-op", arrangement, OrderingArrangement.moveOption(arrangement, 1, 0))
        assertEquals("an empty arrangement stays empty", emptyList<UUID>(), OrderingArrangement.moveOption(emptyList(), 0, +1))
    }

    @Test
    fun `a move never adds or removes an option - the arrangement stays a permutation`() {
        var arrangement = listOf(optionA, optionB, optionC)
        // Walk every legal move from every position: the multiset of ids is invariant.
        for (position in arrangement.indices) {
            for (delta in listOf(-1, +1)) {
                val moved = OrderingArrangement.moveOption(arrangement, position, delta)
                assertEquals(arrangement.sorted(), moved.sorted())
                assertEquals(arrangement.size, moved.size)
            }
        }
        // A chain of moves keeps it a permutation too (a partial arrangement can
        // never exist, so a partial capture can never happen).
        arrangement = OrderingArrangement.moveOption(arrangement, 2, -1)
        arrangement = OrderingArrangement.moveOption(arrangement, 0, +1)
        arrangement = OrderingArrangement.moveOption(arrangement, 1, -1)
        assertEquals(listOf(optionA, optionB, optionC).sorted(), arrangement.sorted())
        assertTrue(arrangement.containsAll(listOf(optionA, optionB, optionC)))
        assertFalse("no duplicate can appear through moves", arrangement.size != arrangement.distinct().size)
    }
}
