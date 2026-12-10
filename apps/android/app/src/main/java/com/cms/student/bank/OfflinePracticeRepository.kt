package com.cms.student.bank

import com.cms.student.AuthenticatedOfflineRuntime
import com.cms.student.CmsApplication
import com.cms.student.security.OfflineAnswerPair
import com.cms.student.security.OfflinePracticeSyncResult
import com.cms.student.security.OfflineQuestion
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * The offline PRACTICE repository — the single facade the player and the bank
 * screens meet for the contentVersion-3 practice experience. It does NOT
 * reimplement anything: question loading rides the existing verified-decrypt
 * path ([AuthenticatedOfflineRuntime.openQuestions]), attempts persist through
 * the coordinator's encrypted-answer capture (same store, same
 * latest-wins-per-attemptKey semantics as the old bank), and the practice
 * sync routes through the PRACTICE endpoint only — the records land in
 * practice history, never an official exam record.
 */
class OfflinePracticeRepository(
    private val app: CmsApplication,
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
) {

    private fun onExecutor(block: () -> Unit) = executor.execute(block)

    private fun runOnUi(block: () -> Unit) =
        android.os.Handler(android.os.Looper.getMainLooper()).post(block)

    /** Loads the verified, decrypted practice questions (keys included for v3). */
    fun openQuestions(
        runtime: AuthenticatedOfflineRuntime,
        packageId: UUID,
        subjectId: UUID,
        onResult: (List<OfflineQuestion>?) -> Unit
    ) = onExecutor {
        val openedOnline = runCatching { runtime.openOnline(packageId, subjectId) }.getOrNull()
        val opened = openedOnline ?: runCatching { runtime.continueOffline(packageId, subjectId) }.getOrNull()
        runOnUi { onResult(opened) }
    }

    /** The package's pending (unsynced) practice answers — the draft restore source. */
    fun pendingAnswers(
        runtime: AuthenticatedOfflineRuntime,
        packageId: UUID,
        onResult: (List<com.cms.student.security.OfflineAnswer>) -> Unit
    ) = onExecutor {
        val pending = runCatching { runtime.pendingAnswers(packageId) }.getOrDefault(emptyList())
        runOnUi { onResult(pending) }
    }

    /**
     * Persists ONE practice attempt (latest-wins per attemptKey — a retry is a
     * new attempt identity). The capture is the same encrypted-store path the
     * old bank used; grading is LOCAL (immediate feedback) and the server
     * re-grades at sync.
     */
    fun captureAttempt(
        runtime: AuthenticatedOfflineRuntime,
        packageId: UUID,
        questionId: UUID,
        attempt: OfflinePracticeAttempt,
        durationSeconds: Int,
        onResult: (Boolean) -> Unit
    ) = onExecutor {
        val captured = runCatching {
            runtime.captureStructuredAnswer(
                packageId, questionId, durationSeconds,
                singleOptionId = attempt.singleOptionId,
                selectedOptionIds = attempt.selectedOptionIds,
                matchingPairs = attempt.matchingPairs?.map { pair ->
                    com.cms.student.security.OfflineAnswerPair(pair.promptId, pair.targetId)
                },
                essayText = attempt.essayText,
                orderedOptionIds = attempt.orderedOptionIds
            )
        }.getOrDefault(false)
        runOnUi { onResult(captured) }
    }

    /**
     * The PRACTICE-history sync: pending answers → practice records ONLY.
     * Null = honest no-op (nothing pending / uncertain clock / transport
     * failure — nothing was claimed, everything stays retryable).
     */
    fun syncPractice(
        runtime: AuthenticatedOfflineRuntime,
        packageId: UUID,
        onResult: (OfflinePracticeSyncResult?) -> Unit
    ) = onExecutor {
        val result = runCatching { runtime.syncPractice(packageId) }.getOrNull()
        runOnUi { onResult(result) }
    }

    /**
     * Downloads a contentVersion-3 practice package for a subject (the
     * offline entry point of the practice bank). Progress is the truthful
     * server-reported percent. Returns the persisted package id, or null on
     * any honest rejection.
     */
    fun downloadPracticePackage(
        runtime: AuthenticatedOfflineRuntime,
        subjectId: UUID,
        onProgress: (Int) -> Unit = { },
        onResult: (UUID?) -> Unit
    ) = onExecutor {
        val packageId = runCatching {
            runtime.downloadPractice(subjectId, onProgress)
        }.getOrNull()
        runOnUi { onResult(packageId) }
    }

    companion object {
        /** The contentVersion of the practice contract this repository speaks. */
        const val PRACTICE_CONTENT_VERSION = 3
    }
}
