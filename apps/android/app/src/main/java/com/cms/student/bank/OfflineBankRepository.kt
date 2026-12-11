package com.cms.student.bank

import com.cms.student.AuthenticatedOfflineRuntime
import com.cms.student.CmsApplication
import com.cms.student.security.OfflineAnswer
import com.cms.student.security.OfflineQuestion
import com.cms.student.security.OfflineSession
import com.cms.student.security.OfflineSyncDisposition
import com.cms.student.security.OfflineSyncOutcome
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** The result of one bank sync pass: the honest disposition + what it accepted. */
data class BankSyncResult(
    val disposition: OfflineSyncDisposition,
    /** Questions whose answers the server accepted in THIS pass (explanations unlocked now). */
    val newlyAcceptedQuestionIds: Set<UUID>
)

/** The result of one favorites sync pass. */
data class BankFavoritesSyncResult(
    /** Ops the server confirmed in this pass. */
    val confirmed: Int,
    /** Ops still queued (honest: not synced yet). */
    val remaining: Int,
    /** True when at least one op failed to reach/confirm with the server. */
    val failed: Boolean
)

/**
 * The bank's session facade — the single place where the activities meet the
 * existing offline layers. It does NOT reimplement anything: questions load
 * through [AuthenticatedOfflineRuntime] (verify + decrypt, the same path the
 * exam player uses), answers capture through the coordinator's structured
 * latest-wins capture, package sync is the coordinator's idempotent sync
 * (attemptKey), and favorites queue + sync through the pure state ops + the
 * shared HTTPS client.
 *
 * Threading contract: every method either reads a volatile snapshot (UI thread
 * safe) or runs on the injected single-thread executor and marshals back via
 * [runOnUi] — the activities stay render-only. Cancellation mirrors the F6
 * pattern: pending operations are suppressed for a destroyed activity.
 */
class OfflineBankRepository(
    private val app: CmsApplication,
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
) {

    private var stateByStudent: MutableMap<UUID, PersistedBankState> = java.util.concurrent.ConcurrentHashMap()

    // =====================================================================
    // Package questions + answers (the existing runtime — no reimplementation)
    // =====================================================================

    /** Loads the verified, decrypted questions (openOnline ?: continueOffline — the exam path). */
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

    /** The package's pending (unsynced) answers — the draft restore source. */
    fun pendingAnswers(
        runtime: AuthenticatedOfflineRuntime,
        packageId: UUID,
        onResult: (List<OfflineAnswer>) -> Unit
    ) = onExecutor {
        val pending = runCatching { runtime.pendingAnswers(packageId) }.getOrDefault(emptyList())
        runOnUi { onResult(pending) }
    }

    /**
     * Captures one structured answer draft (latest-wins, attemptKey reuse —
     * the coordinator's semantics, server's exactly-one-shape contract).
     */
    fun captureAnswer(
        runtime: AuthenticatedOfflineRuntime,
        packageId: UUID,
        questionId: UUID,
        durationSeconds: Int,
        singleOptionId: UUID? = null,
        selectedOptionIds: List<UUID>? = null,
        matchingPairs: List<com.cms.student.security.OfflineAnswerPair>? = null,
        essayText: String? = null,
        orderedOptionIds: List<UUID>? = null,
        onResult: (Boolean) -> Unit
    ) = onExecutor {
        val captured = runCatching {
            runtime.captureStructuredAnswer(
                packageId, questionId, durationSeconds,
                singleOptionId = singleOptionId,
                selectedOptionIds = selectedOptionIds,
                matchingPairs = matchingPairs,
                essayText = essayText,
                orderedOptionIds = orderedOptionIds
            )
        }.getOrDefault(false)
        runOnUi { onResult(captured) }
    }

    /**
     * Syncs the package's pending answers through the coordinator (idempotent
     * attemptKey redelivery) and records which answers the server ACCEPTED:
     * before = question ids pending before the pass, after = ids still
     * pending after it. Only a SYNCED disposition unlocks — anything else
     * changes nothing (honest failure states, explanations stay locked).
     */
    fun syncPackage(
        runtime: AuthenticatedOfflineRuntime,
        packageId: UUID,
        onResult: (BankSyncResult) -> Unit
    ) = onExecutor {
        val before = runCatching { runtime.pendingAnswers(packageId) }
            .getOrDefault(emptyList()).map { it.questionId.toString() }.toSet()
        val outcome = runCatching { runtime.sync(packageId) }.getOrNull()
            ?: OfflineSyncOutcome(OfflineSyncDisposition.NETWORK_FAILURE)
        val after = runCatching { runtime.pendingAnswers(packageId) }
            .getOrDefault(emptyList()).map { it.questionId.toString() }.toSet()
        val synced = outcome.disposition == OfflineSyncDisposition.SYNCED
        val acceptedIds = if (synced) before - after else emptySet()
        if (synced && acceptedIds.isNotEmpty()) {
            mutateState(runtime.studentId()) { state ->
                OfflineBankStateOps.recordAcceptedAcks(state, packageId.toString(), before, after, synced)
            }
        }
        runOnUi {
            onResult(BankSyncResult(outcome.disposition, acceptedIds.map(UUID::fromString).toSet()))
        }
    }

    // =====================================================================
    // Per-question view state (draft + accepted + favorite flags)
    // =====================================================================

    /** True when the question's explanation may be shown (server-accepted answer). */
    fun explanationUnlocked(studentId: UUID, packageId: UUID, questionId: UUID): Boolean =
        OfflineBankStateOps.explanationUnlocked(state(studentId), packageId.toString(), questionId.toString())

    /** The questions whose answers the server ACCEPTED for this package (explanations unlocked). */
    fun acceptedQuestionIds(studentId: UUID, packageId: UUID): Set<UUID> =
        state(studentId).acceptedAckByPackage[packageId.toString()].orEmpty()
            .mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }
            .toSet()

    /** The locally known favorite marks + the still-queued ops (honest UI states). */
    fun favoriteSnapshot(studentId: UUID): Pair<Set<UUID>, Set<UUID>> {
        val snapshot = state(studentId)
        val favorites = snapshot.favoriteQuestionIds
            .mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }.toSet()
        val pending = snapshot.pendingFavoriteOps.keys
            .mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }.toSet()
        return favorites to pending
    }

    /** The locally known favorite mark + its honest sync state. */
    fun favoriteState(studentId: UUID, questionId: UUID): Pair<Boolean, Boolean> {
        val state = state(studentId)
        val marked = questionId.toString() in state.favoriteQuestionIds
        val pending = questionId.toString() in state.pendingFavoriteOps
        return marked to pending
    }

    /**
     * Toggles the favorite mark LOCALLY (persisted immediately — the student
     * sees the honest saved state) and queues the server op; when online with
     * a session + client the queue drains right away (best effort).
     */
    fun toggleFavorite(
        runtime: AuthenticatedOfflineRuntime?,
        studentId: UUID,
        questionId: UUID,
        onDone: (marked: Boolean, pendingSync: Boolean) -> Unit
    ) = onExecutor {
        val next = mutateState(studentId) { state ->
            OfflineBankStateOps.toggleFavorite(state, questionId.toString())
        }
        val marked = questionId.toString() in next.favoriteQuestionIds
        val pending = questionId.toString() in next.pendingFavoriteOps
        runOnUi { onDone(marked, pending) }
        if (pending) {
            val session = activeSession()
            if (session != null && app.networkOnline()) drainFavoritesQueue(session, studentId)
        }
    }

    /**
     * Drains the favorites queue: ONE entitlement issue per pass, then at
     * most [MAX_FAVORITE_OPS_PER_PASS] ops (the API rate-limits favorites at
     * 30/5 min — the pass stays well inside it). Confirmed ops drop from the
     * queue; failures stay queued with attempts+1 (honest retry).
     */
    fun syncPendingFavorites(
        runtime: AuthenticatedOfflineRuntime?,
        studentId: UUID,
        onResult: (BankFavoritesSyncResult) -> Unit
    ) = onExecutor {
        val session = activeSession()
        if (session == null || !app.networkOnline()) {
            val remaining = state(studentId).pendingFavoriteOps.size
            runOnUi { onResult(BankFavoritesSyncResult(0, remaining, failed = false)) }
            return@onExecutor
        }
        val result = drainFavoritesQueue(session, studentId)
        runOnUi { onResult(result) }
    }

    /** Server-backed favorite sync — the coordinator's HTTP client + entitlement. */
    private fun drainFavoritesQueue(session: OfflineSession, studentId: UUID): BankFavoritesSyncResult {
        val client = app.offlineApiClient()
            ?: return BankFavoritesSyncResult(0, state(studentId).pendingFavoriteOps.size, failed = true)
        var confirmed = 0
        var failedAny = false
        val snapshot = state(studentId)
        val ops = snapshot.pendingFavoriteOps.entries.take(MAX_FAVORITE_OPS_PER_PASS)
        if (ops.isEmpty()) return BankFavoritesSyncResult(0, 0, failed = false)
        val token = runCatching { client.issueEntitlement(session) }.getOrNull()
        if (token.isNullOrBlank()) {
            // Entitlement issue failed (offline/401) — every op stays queued honestly.
            ops.forEach { mutateState(studentId) { s -> OfflineBankStateOps.favoriteSyncFailed(s, it.key) } }
            return BankFavoritesSyncResult(0, state(studentId).pendingFavoriteOps.size, failed = true)
        }
        for ((questionId, op) in ops) {
            val id = runCatching { UUID.fromString(questionId) }.getOrNull() ?: continue
            val ok = runCatching {
                if (op.add) client.addQuestionFavorite(session, token, id) else client.removeQuestionFavorite(session, token, id)
            }.getOrDefault(false)
            if (ok) {
                mutateState(studentId) { s -> OfflineBankStateOps.favoriteSyncSucceeded(s, questionId) }
                confirmed++
            } else {
                mutateState(studentId) { s -> OfflineBankStateOps.favoriteSyncFailed(s, questionId) }
                failedAny = true
            }
        }
        return BankFavoritesSyncResult(confirmed, state(studentId).pendingFavoriteOps.size, failed = failedAny)
    }

    // =====================================================================
    // plumbing
    // =====================================================================

    private fun activeSession(): OfflineSession? = runCatching { app.offlineExamSession() }.getOrNull()

    private fun state(studentId: UUID): PersistedBankState =
        stateByStudent.getOrPut(studentId) { app.bankStateStore().load(studentId, app.installationId()) }

    private fun mutateState(studentId: UUID, change: (PersistedBankState) -> PersistedBankState): PersistedBankState {
        val next = change(state(studentId))
        stateByStudent[studentId] = next
        app.bankStateStore().save(studentId, next)
        return next
    }

    private fun onExecutor(work: () -> Unit) {
        executor.execute { runCatching(work) }
    }

    /** Marshals [work] back to the main looper (activities render on the UI thread). */
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private fun runOnUi(work: () -> Unit) {
        mainHandler.post(work)
    }

    private companion object {
        /** The favorites API rate limit is 30/5min; one pass stays well inside it. */
        const val MAX_FAVORITE_OPS_PER_PASS = 10
    }
}
