package com.cms.student.bank

import com.cms.student.security.OfflineQuestion
import com.cms.student.security.OfflineQuestionTypes

/**
 * Offline question-bank state — the NATIVE review experience over saved,
 * verified question packages (see docs/reports/offline-experience-implementation.md).
 *
 * The persisted shape is deliberately STRING-KEYED (UUID strings) because Gson
 * cannot round-trip maps with non-string complex keys; the repository converts
 * at the edges. What the state holds — and what it deliberately does NOT:
 *
 *  - `favoriteQuestionIds` — the locally known favorite marks for questions.
 *    FLAGS ONLY: no answer text, no question content, no tokens. The server
 *    stays the merge authority (every remote op is an idempotent add/remove,
 *    never a list replace), so a student's existing web favorites can never
 *    be clobbered by the offline bank.
 *  - `pendingFavoriteOps` — the desired-but-not-yet-synced add/remove ops
 *    (per-question LATEST-WINS), with an attempts counter for honest status.
 *  - `acceptedAckByPackage` — the questions whose offline answers were
 *    ACCEPTED by the server (removed from the encrypted store's pending
 *    list by a sync acknowledgment). This is the ONLY key that unlocks a
 *    question's explanation in the offline bank: the package payload never
 *    carries the answer key, grading is server-side, so the explanation
 *    only appears once the answer became immutable (server-accepted).
 *
 * The state binds to (userId, installationId): one file per student, checked
 * at load. Both full-wipe seams (native-session death + Phase-P web-session
 * end with no surviving native session) wipe it together with the packages.
 */
data class PersistedBankState(
    /** Binding: records the installation the state belongs to; a mismatch is discarded. */
    val installationId: String = "",
    /** Question UUID strings the student marked as favorite. */
    val favoriteQuestionIds: Set<String> = emptySet(),
    /** Desired-but-unsynced favorite ops: question UUID string → op. */
    val pendingFavoriteOps: Map<String, PersistedFavoriteOp> = emptyMap(),
    /** package UUID string → question UUID strings whose answers the server accepted. */
    val acceptedAckByPackage: Map<String, Set<String>> = emptyMap()
)

/** One desired favorite state transition, queued until the server confirms. */
data class PersistedFavoriteOp(
    /** true = the student wants it favorited; false = removed. */
    val add: Boolean = true,
    /** Honest retry bookkeeping — how many sync passes already attempted it. */
    val attempts: Int = 0
)

/**
 * PURE state transitions for [PersistedBankState] — no Android types, fully
 * JVM-testable (the keystore/file-bound store itself cannot run off-device).
 * Every op returns a NEW state (immutable data class); the caller persists.
 */
object OfflineBankStateOps {

    /**
     * Toggles the local favorite mark and REPLACES any pending op with the
     * new desired state (latest-wins per question — flip-flopping never
     * queues two contradicting ops).
     */
    fun toggleFavorite(state: PersistedBankState, questionId: String): PersistedBankState {
        val nextMarked = if (questionId in state.favoriteQuestionIds) {
            state.favoriteQuestionIds - questionId
        } else {
            state.favoriteQuestionIds + questionId
        }
        val nextOps = state.pendingFavoriteOps.toMutableMap()
        nextOps[questionId] = PersistedFavoriteOp(add = questionId in nextMarked, attempts = nextOps[questionId]?.attempts ?: 0)
        return state.copy(favoriteQuestionIds = nextMarked, pendingFavoriteOps = nextOps)
    }

    /** The server confirmed the desired op — drop it from the queue. */
    fun favoriteSyncSucceeded(state: PersistedBankState, questionId: String): PersistedBankState {
        if (questionId !in state.pendingFavoriteOps) return state
        return state.copy(pendingFavoriteOps = state.pendingFavoriteOps - questionId)
    }

    /** The sync pass failed for this op — keep it queued, bump the attempt counter. */
    fun favoriteSyncFailed(state: PersistedBankState, questionId: String): PersistedBankState {
        val op = state.pendingFavoriteOps[questionId] ?: return state
        return state.copy(pendingFavoriteOps = state.pendingFavoriteOps + (questionId to op.copy(attempts = op.attempts + 1)))
    }

    /**
     * Records the per-answer acknowledgments of a package sync: `before` are
     * the question ids that were pending BEFORE the sync, `after` the ones
     * still pending after it. With a SYNCED disposition the server's ack
     * REMOVED the accepted answers from the store, so
     * `accepted = before − after`; rejected answers stay pending (retryable)
     * and are NOT unlocked. Any other disposition keeps the state unchanged —
     * a network failure or rejection must never unlock explanations.
     */
    fun recordAcceptedAcks(
        state: PersistedBankState,
        packageId: String,
        beforePendingQuestionIds: Set<String>,
        afterPendingQuestionIds: Set<String>,
        answersSynced: Boolean
    ): PersistedBankState {
        if (!answersSynced) return state
        val accepted = beforePendingQuestionIds - afterPendingQuestionIds
        if (accepted.isEmpty()) return state
        val merged = state.acceptedAckByPackage.toMutableMap()
        merged[packageId] = (merged[packageId] ?: emptySet()) + accepted
        return state.copy(acceptedAckByPackage = merged)
    }

    /** True when the question's explanation may be shown (server-accepted answer). */
    fun explanationUnlocked(state: PersistedBankState, packageId: String, questionId: String): Boolean =
        state.acceptedAckByPackage[packageId]?.contains(questionId) == true
}

/**
 * PURE filtering/facets for the bank browse screen — derived ONLY from data
 * the saved package actually carries (question fields), so the UI never
 * invents a scope the payload does not support. Available dimensions:
 * year (دورات السنوات), tag/paragraph classification (التصنيفات), question
 * type, difficulty, and free-text search. Anything the package does not
 * carry simply never appears as a filter chip.
 */
object OfflineBankFiltering {

    /** The union of a question's classification values: its tags + paragraph tag. */
    fun tagValuesOf(question: OfflineQuestion): List<String> =
        (question.tags + listOfNotNull(question.paragraphTag)).map(String::trim).filter(String::isNotEmpty).distinct()

    data class Facets(
        val years: List<Int>,
        val tags: List<String>,
        val types: List<String>,
        val difficulties: List<String>
    )

    fun facetsOf(questions: List<OfflineQuestion>): Facets = Facets(
        years = questions.mapNotNull { it.year }.distinct().sortedDescending(),
        tags = questions.flatMap(::tagValuesOf).distinct().sorted(),
        types = questions.map { it.type }.distinct().sorted(),
        difficulties = questions.map { it.difficulty }.distinct().sorted()
    )

    data class Filter(
        val year: Int? = null,
        val tag: String? = null,
        val type: String? = null,
        val difficulty: String? = null,
        val search: String? = null
    )

    /** Applies the filter; a null/blank dimension selects everything. */
    fun apply(questions: List<OfflineQuestion>, filter: Filter): List<OfflineQuestion> {
        val needle = filter.search?.trim()?.lowercase()?.takeIf(String::isNotEmpty)
        return questions.filter { question ->
            (filter.year == null || question.year == filter.year) &&
                (filter.tag == null || tagValuesOf(question).contains(filter.tag)) &&
                (filter.type == null || question.type == filter.type) &&
                (filter.difficulty == null || question.difficulty == filter.difficulty) &&
                (needle == null || question.text.lowercase().contains(needle))
        }
    }

    /** Honest human label for a wire question type in the bank rows. */
    fun typeLabel(type: String): String = when (type) {
        OfflineQuestionTypes.MCQ -> "اختيار من متعدد"
        OfflineQuestionTypes.TRUE_FALSE -> "صح/خطأ"
        OfflineQuestionTypes.MULTIPLE_SELECT -> "اختيار متعدد"
        OfflineQuestionTypes.ORDERING -> "ترتيب"
        OfflineQuestionTypes.MATCHING -> "وصل"
        OfflineQuestionTypes.CLINICAL -> "سريري"
        OfflineQuestionTypes.IMAGE_BASED -> "صورية"
        OfflineQuestionTypes.INTERACTIVE -> "تفاعلي"
        OfflineQuestionTypes.ESSAY -> "مقالي"
        else -> type
    }

    /** Honest human label for a wire difficulty. */
    fun difficultyLabel(difficulty: String): String = when (difficulty.lowercase()) {
        "easy" -> "سهل"
        "medium" -> "متوسط"
        "hard" -> "صعب"
        else -> difficulty
    }
}
