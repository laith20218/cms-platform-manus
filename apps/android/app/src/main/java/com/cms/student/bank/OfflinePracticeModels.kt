package com.cms.student.bank

import com.cms.student.security.OfflineAnswerPair
import java.util.UUID

/**
 * The student's answer to ONE offline practice question, in the ONLINE practice
 * wire shape (exactly one populated per type — mirrors the server's contract):
 *  - single: [singleOptionId];
 *  - set: [selectedOptionIds];
 *  - matching: [matchingPairs];
 *  - essay: [essayText];
 *  - ordering: [orderedOptionIds] (the student's exact arrangement).
 */
data class OfflinePracticeAttempt(
    val questionId: UUID,
    val singleOptionId: UUID? = null,
    val selectedOptionIds: List<UUID>? = null,
    val matchingPairs: List<OfflineAnswerPair>? = null,
    val essayText: String? = null,
    val orderedOptionIds: List<UUID>? = null,
    val durationSeconds: Int = 0
) {
    /** Exactly-one-shape validation (the same rule the server enforces per answer). */
    fun hasExactlyOneShape(): Boolean {
        val populated = listOf(
            singleOptionId != null,
            !selectedOptionIds.isNullOrEmpty(),
            !matchingPairs.isNullOrEmpty(),
            !essayText.isNullOrBlank(),
            !orderedOptionIds.isNullOrEmpty()
        ).count { it }
        return populated == 1
    }
}
