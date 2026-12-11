package com.cms.student.bank

import com.cms.student.security.OfflineAnswerKeyWire
import com.cms.student.security.OfflineQuestion
import java.util.UUID

/**
 * The PURE offline practice GRADING engine (Owner decision 2026-12: immediate
 * offline correctness feedback). One implementation, fully JVM-testable — no
 * Android types. The semantics mirror the SERVER's per-type grading rules
 * EXACTLY (they are what the offline bank runs while disconnected; the server
 * re-grades authoritatively at practice-history sync):
 *
 *  - Mcq / TrueFalse: the single submitted option id must equal the key id.
 *  - MultipleSelect / Clinical / ImageBased / Interactive: exact SET equality
 *    between the submitted ids and the key ids (a subset or superset is
 *    wrong — never partially credited).
 *  - Ordering: the submitted SEQUENCE is graded element-wise against the key
 *    sequence (the same items in a different order are a different answer).
 *  - Matching (single-map): every prompt's submitted target must equal its
 *    correct target; a missing pair or a second target for the same prompt
 *    grades that prompt wrong (the server's bijection semantics).
 *  - Matching (multi-map): per prompt, the submitted target SET must equal
 *    the correct target set (the server's multi-map semantics).
 *  - Essay: NEVER graded locally — the verdict is null ("compare with the
 *    model answer"), parity with the online practice disclosure (D13).
 *
 * A question with a missing/incomplete key is NOT guessed: the verdict is
 * [Verdict.Unsupported] — the UI discloses the limitation instead of
 * presenting a fabricated grade.
 */
object OfflinePracticeGrading {

    /** The verdict of one graded attempt. */
    sealed interface Verdict {
        /** Graded: correct or incorrect (the immediate feedback the owner requires). */
        data class Graded(val isCorrect: Boolean) : Verdict

        /** Essay: recorded, never locally graded — the model answer is disclosed for self-comparison. */
        data object Essay : Verdict

        /** The question cannot be graded offline (missing/incomplete key) — disclosed, never guessed. */
        data object Unsupported : Verdict
    }

    /** Grades one attempt against the question's key. Pure; never throws. */
    fun grade(question: OfflineQuestion, attempt: OfflinePracticeAttempt): Verdict {
        if (!attempt.hasExactlyOneShape()) return Verdict.Unsupported
        val key = question.answerKey ?: return Verdict.Unsupported
        val type = normalizedType(question.type)
        return when (type) {
            "mcq", "truefalse" -> gradeSingle(attempt, key)
            "multipleselect", "clinical", "imagebased", "interactive" -> gradeSet(attempt, key)
            "ordering" -> gradeSequence(attempt, key)
            "matching" -> gradeMatching(question, attempt, key)
            "essay" -> if (!key.essayModelAnswer.isNullOrBlank()) Verdict.Essay else Verdict.Unsupported
            else -> Verdict.Unsupported
        }
    }

    /** The disclosed explanation of a question (plain text preferred, HTML fallback). */
    fun explanationOf(question: OfflineQuestion): String? =
        question.explanation?.takeIf { it.isNotBlank() } ?: question.explanationHtml?.takeIf { it.isNotBlank() }

    /** The model answer of an essay question (self-comparison only — never a grade). */
    fun essayModelAnswerOf(question: OfflineQuestion): String? =
        question.answerKey?.essayModelAnswer?.takeIf { it.isNotBlank() }

    private fun gradeSingle(attempt: OfflinePracticeAttempt, key: OfflineAnswerKeyWire): Verdict {
        val correct = key.correctOptionId ?: return Verdict.Unsupported
        val submitted = attempt.singleOptionId ?: return Verdict.Unsupported
        return Verdict.Graded(submitted == correct)
    }

    private fun gradeSet(attempt: OfflinePracticeAttempt, key: OfflineAnswerKeyWire): Verdict {
        val correct = key.correctOptionIds?.takeIf { it.isNotEmpty() } ?: return Verdict.Unsupported
        val submitted = attempt.selectedOptionIds?.takeIf { it.isNotEmpty() } ?: return Verdict.Unsupported
        // Set equality — duplicates on the student side are a wrong answer,
        // never a coincidence of counts.
        if (submitted.distinct().size != submitted.size) return Verdict.Graded(false)
        return Verdict.Graded(submitted.toSet() == correct.toSet())
    }

    private fun gradeSequence(attempt: OfflinePracticeAttempt, key: OfflineAnswerKeyWire): Verdict {
        val correct = key.correctOrderOptionIds?.takeIf { it.size >= 2 } ?: return Verdict.Unsupported
        val submitted = attempt.orderedOptionIds ?: return Verdict.Unsupported
        // A valid arrangement is a permutation of the question's options — a
        // duplicate or a foreign id is a wrong answer, never an error.
        if (submitted.size != correct.size || submitted.distinct().size != submitted.size) return Verdict.Graded(false)
        if (!correct.containsAll(submitted)) return Verdict.Graded(false)
        // Element-wise sequence equality (Decision A).
        return Verdict.Graded(submitted == correct)
    }

    private fun gradeMatching(question: OfflineQuestion, attempt: OfflinePracticeAttempt, key: OfflineAnswerKeyWire): Verdict {
        val correctPairs = key.correctPairs?.takeIf { it.isNotEmpty() } ?: return Verdict.Unsupported
        val submittedPairs = attempt.matchingPairs ?: return Verdict.Unsupported
        val multiMap = question.matching?.allowMultiMap == true

        // Correct map: prompt → target set.
        val correctByPrompt: Map<UUID, Set<UUID>> = correctPairs.groupBy({ it.promptId }, { it.targetId })
            .mapValues { (_, targets) -> targets.toSet() }
        // Submitted map — single-map mode: a second target for the same prompt
        // marks that prompt wrong (sentinel mismatch), mirroring the server's
        // first-wins-then-sentinel semantics.
        val submittedByPrompt: Map<UUID, Set<UUID>> =
            if (multiMap) {
                submittedPairs.groupBy({ it.promptId }, { it.targetId })
                    .mapValues { (_, targets) -> targets.toSet() }
            } else {
                val flat = mutableMapOf<UUID, MutableSet<UUID>>()
                val duplicates = mutableSetOf<UUID>()
                for (pair in submittedPairs) {
                    val targets = flat.getOrPut(pair.promptId) { mutableSetOf() }
                    if (pair.targetId in targets) duplicates.add(pair.promptId)
                    targets.add(pair.targetId)
                }
                for (prompt in duplicates) flat[prompt] = mutableSetOf(UUID(0, 0))
                flat
            }

        // Every prompt of the question must be answered correctly; a submitted
        // pair referencing an UNKNOWN prompt/target simply grades wrong.
        val prompts = question.matching?.prompts.orEmpty().map { it.id }.takeIf { it.isNotEmpty() }
            ?: correctByPrompt.keys.toList()
        var allCorrect = true
        for (prompt in prompts) {
            // An incomplete answer key is not evidence of correctness. Keep the
            // whole question unsupported instead of silently skipping this prompt.
            val correctTargets = correctByPrompt[prompt] ?: return Verdict.Unsupported
            val submittedTargets = submittedByPrompt[prompt]
            if (submittedTargets != correctTargets) allCorrect = false
        }
        if (submittedByPrompt.keys.any { it !in correctByPrompt }) allCorrect = false
        return Verdict.Graded(allCorrect)
    }

    /** The case-insensitive type probe (the wire values are PascalCase; the online bank probes case-insensitively). */
    internal fun normalizedType(type: String?): String = type?.trim()?.lowercase() ?: ""
}
