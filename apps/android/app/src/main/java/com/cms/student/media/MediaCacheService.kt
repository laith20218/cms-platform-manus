package com.cms.student.media

import com.cms.student.bridge.CmsNativeCacheApi
import com.cms.student.security.OfflineSession
import com.google.gson.JsonParser
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor

/** Native opener seam — launches the in-app viewer for one entry (Android impl starts the Activity). */
fun interface MediaOpener {
    /** Returns false only when the viewer could not be launched at all. */
    fun open(entry: MediaCacheEntry): Boolean
}

/**
 * F6 (recon fix, 2026-12) — cancellation handle for an async cache operation.
 * [cancel] answers true when the operation had NOT completed yet and its
 * result callback was suppressed (the caller — e.g. a destroyed Activity —
 * will never be called back); false when the operation already ran to
 * completion. Cancellation is best-effort cooperative: an entitlement check
 * already in flight is not interrupted mid-HTTP (the transport is bounded at
 * [CachePolicy.VERIFY_TIMEOUT_MILLIS]), but its callback is dropped when the
 * cancel wins the race.
 */
fun interface CacheOperation {
    fun cancel(): Boolean
}

/**
 * Bookkeeping of one async operation's cancellation state — the flag doubles
 * as the "already decided" marker: whoever sets it first (cancel or the
 * completing task) wins, exactly once.
 */
internal class AsyncCancelFlag {
    private val decided = java.util.concurrent.atomic.AtomicBoolean(false)

    /** True exactly once — for the first caller (the operation may proceed). */
    fun tryClaim(): Boolean = !decided.getAndSet(true)

    /** True once cancel() claimed the decision (the callback is suppressed). */
    fun isCanceled(): Boolean = decided.get() && !completed

    @Volatile private var completed = false

    /** Marks the completing task as the winner (callback delivery allowed). */
    fun markCompleted() {
        completed = true
    }
}

/**
 * Mutable download bookkeeping for one contentId. Guarded by [MediaCacheService.states]
 * (a ConcurrentHashMap keyed by contentId; terminal error rows stay observable via
 * `cacheStatus` until the next ensureLocal/openLocal clears them).
 */
internal class DownloadState(val contentId: String) {
    @Volatile var phase: CacheProgressBus.Phase = CacheProgressBus.Phase.QUEUED
    @Volatile var percent: Int = 0
    @Volatile var errorCode: String? = null
    @Volatile var canceled: Boolean = false

    /** F7 (M3): the wipe generation this run started under. */
    @Volatile var runWipeGeneration: Long = 0L
}

/**
 * Batch 4 orchestrator — the single place that binds index, encrypted store, quota,
 * transport, progress bus and the opener into the bridge-facing cache API. Pure JVM
 * (Android types appear only in the injected seams), so the whole state machine is
 * unit-testable with fakes, exactly like the Batch 2/3 core classes.
 *
 * Threading model:
 *  - Every public method may run on the WebView JavaBridge thread; none of them
 *    performs unbounded work: [ensureLocal] only enqueues onto [executor]; [openLocal]
 *    performs at most one bounded (2.5s) entitlement re-check when online.
 *  - Download work (entitlement issue + GET content + encrypted write + quota trim)
 *    runs on [executor] (single-threaded in production).
 *
 * Honest behaviors:
 *  - No native session (D1: the WebView's sessionStorage tokens are deliberately
 *    unreachable) → downloads answer `denied_native_session`; nothing is faked.
 *  - A dead access token triggers ONE rotation attempt via [sessionRefresher]
 *    (wired to the Batch-2 refresh path); when that fails the [onAuthDead] hook
 *    wipes the native session — and with it, per the session-integration contract,
 *    the whole media cache.
 *  - 403 from the entitlement/content gates is an entitlement denial for THIS
 *    student, not a dead token: no wipe, just `denied_auth`.
 *  - Durable offline policy (Owner decision 2026-11-23): offline opens are NOT
 *    gated by an hour count. The local ciphertext stays openable until a wipe
 *    (logout / auth rejection / user clear) or until the server-issued entitlement
 *    expiry stored with the entry ([MediaCacheEntry.entitlementExpiresAt]) has
 *    passed (`denied_stale`). Entries without stored expiry stay usable offline —
 *    an online open still re-checks the server, so rights are never faked.
 *  - Over-cap (5 GiB) downloads evict LRU completed entries; protected (in-flight)
 *    entries are never evicted; an un-trimmable plan refuses the download (`quota`).
 */
class MediaCacheService(
    private val index: CacheIndex,
    private val fileStore: MediaFileStore,
    private val transport: MediaContentTransport,
    private val quota: CacheQuota,
    private val progressBus: CacheProgressBus,
    private val executor: Executor,
    private val opener: MediaOpener,
    private val networkAvailability: () -> Boolean,
    private val clock: () -> Instant,
    private val sessionProvider: () -> OfflineSession?,
    private val sessionRefresher: () -> OfflineSession?,
    private val onAuthDead: () -> Unit,
    /** F5 (recon fix): available device storage bytes (StatFs in production); the download refuses to start when the disk is nearly full. */
    private val availableDiskBytes: () -> Long = { Long.MAX_VALUE },
    /**
     * F5 remediation (audit C1/H2): the SHARED cross-store reservation ledger.
     * Null (default) keeps the legacy post-hoc-only behavior for old tests; the
     * production wiring (CmsApplication) injects the single shared ledger so a
     * media download, a course episode and a package download racing on their
     * three executors can never jointly overshoot the 10 GiB combined budget —
     * the reservation is taken BEFORE bytes land and released on abort/failure.
     */
    private val sharedQuota: SharedQuotaLedger? = null,
    /**
     * F5 remediation (H2): the COMBINED on-disk usage of EVERY offline store
     * (media + course chunks + package envelopes, real directory bytes). The
     * LRU trim decision uses it so the media path is no longer blind to the
     * other two stores. Default: this store only (legacy behavior for tests).
     */
    private val combinedUsedBytes: () -> Long = { -1L }
) : CmsNativeCacheApi {

    private val states = ConcurrentHashMap<String, DownloadState>()

    /**
     * F7 remediation (audit M3 — the ghost index row): monotonically increasing
     * wipe generation, bumped by [wipe]. A download captures it at start and the
     * FINAL index insert + READY publish happen under the service monitor with a
     * re-check — a wipe landing between the transfer's completion and the insert
     * can no longer leave a ghost index row + READY event after the wipe.
     */
    @Volatile private var wipeGeneration = 0L

    // =====================================================================
    // Bridge-facing API (string codes — see CacheStatus)
    // =====================================================================

    override fun listCached(): String = index.all().joinToString(
        separator = ",",
        prefix = "[",
        postfix = "]"
    ) { it.toSafeJson() }

    override fun ensureLocal(contentId: String, type: String?, hintsJson: String?): String {
        val id = validatedContentId(contentId) ?: return CacheStatus.INVALID_ARGS
        val kind = MediaKind.fromWireName(type) ?: return CacheStatus.UNSUPPORTED_TYPE
        val hints = parseHints(hintsJson)

        states[id]?.let { state ->
            if (state.phase == CacheProgressBus.Phase.QUEUED || state.phase == CacheProgressBus.Phase.DOWNLOADING) {
                return CacheStatus.DOWNLOADING
            }
            // Terminal bookkeeping (error / denied / canceled): clear it and retry fresh.
            states.remove(id)
        }

        val entry = index.get(id)
        if (!networkAvailability()) {
            return when {
                entry == null -> CacheStatus.DENIED_OFFLINE
                isOfflineUsable(entry) -> CacheStatus.READY
                else -> CacheStatus.DENIED_STALE
            }
        }
        if (entry != null && isOfflineUsable(entry)) return CacheStatus.READY
        if (sessionProvider() == null) return CacheStatus.DENIED_NATIVE_SESSION

        val state = DownloadState(id)
        states[id] = state
        progressBus.publish(id, CacheProgressBus.Phase.QUEUED)
        executor.execute { runDownload(state, id, kind, hints) }
        return CacheStatus.STARTED
    }

    override fun openLocal(contentId: String): String {
        val id = validatedContentId(contentId) ?: return CacheStatus.INVALID_ARGS
        return openLocalResolved(id)
    }

    /**
     * F6 (recon fix, 2026-12) — the OFF-CALLER-THREAD open for main-thread
     * callers (the offline catalog). Before this, the catalog called
     * [openLocal] directly on the UI thread: with the device online the
     * entitlement re-check is a real network call, which Android forbids on
     * the main thread — the framework-thrown NetworkOnMainThreadException was
     * swallowed by the transport's defensive runCatching and silently degraded
     * into UNAVAILABLE, so an online open NEVER confirmed entitlement and
     * could surface a false `denied_stale` after the stored expiry passed.
     *
     * The resolution now runs on [executor] (the same single-threaded executor
     * downloads use): the bounded re-check actually executes, its verdict is
     * honored (ALLOWED → confirm + open; DENIED → denied_auth; UNAVAILABLE →
     * the offline-usable rule), and the result code is delivered to
     * [onResult] on the EXECUTOR'S thread — callers marshal to the main
     * thread themselves (the catalog uses runOnUiThread).
     *
     * Cancellation/lifecycle: the returned [CacheOperation.cancel] suppresses
     * the callback for a caller that goes away (Activity destroyed while the
     * check is pending). A cancel that wins the race also skips the
     * confirmation write; an operation that already completed answers false.
     * A throwing transport surfaces [CacheStatus.ERROR] instead of a crash —
 * an exceptional failure is never converted into an authorization verdict.
     */
    fun openLocalAsync(contentId: String, onResult: (String) -> Unit): CacheOperation {
        val id = validatedContentId(contentId)
        if (id == null) {
            // Pure validation rejection — no executor hop needed, no side effects.
            onResult(CacheStatus.INVALID_ARGS)
            return CacheOperation { false }
        }
        val flag = AsyncCancelFlag()
        executor.execute {
            if (flag.isCanceled()) return@execute
            val code = try {
                openLocalResolved(id)
            } catch (error: Exception) {
                // Honest transport/storage failure — never a fake denial verdict.
                "${CacheStatus.ERROR}:${error.javaClass.simpleName}"
            }
            flag.markCompleted()
            if (flag.tryClaim()) onResult(code)
        }
        return CacheOperation { flag.tryClaim() }
    }

    /**
     * F6 (recon fix) — the offline catalog's clear-all runs its full file wipe
     * (encrypted store + index) on [executor] instead of the UI thread; the
     * result is delivered to [onResult] on the executor's thread.
     */
    fun clearCacheAsync(onResult: () -> Unit): CacheOperation {
        val flag = AsyncCancelFlag()
        executor.execute {
            if (flag.isCanceled()) return@execute
            wipe()
            flag.markCompleted()
            if (flag.tryClaim()) onResult()
        }
        return CacheOperation { flag.tryClaim() }
    }

    /** The shared open resolution (entitlement verdict + confirm + opener). */
    private fun openLocalResolved(id: String): String {
        states.remove(id) // terminal bookkeeping from a previous attempt does not block an open
        val entry = index.get(id) ?: return CacheStatus.MISSING
        val now = clock()

        if (networkAvailability()) {
            if (sessionProvider() == null) return CacheStatus.DENIED_NATIVE_SESSION
            when (transport.isAuthorized(id)) {
                AuthorizationResult.ALLOWED -> {
                    index.confirm(id, now)
                    return if (opener.open(entry)) CacheStatus.OPENED else CacheStatus.ERROR
                }
                AuthorizationResult.DENIED -> return CacheStatus.DENIED_AUTH
                AuthorizationResult.UNAVAILABLE -> {
                    // Bounded check could not reach the server — apply the offline rule below.
                }
            }
        }
        return if (isOfflineUsable(entry)) {
            if (opener.open(entry)) CacheStatus.OPENED else CacheStatus.ERROR
        } else {
            CacheStatus.DENIED_STALE
        }
    }

    override fun cacheStatus(contentId: String): String {
        val id = validatedContentId(contentId) ?: return CacheStatus.INVALID_ARGS
        states[id]?.let { state ->
            return when (state.phase) {
                CacheProgressBus.Phase.QUEUED -> CacheStatus.QUEUED
                CacheProgressBus.Phase.DOWNLOADING -> "${CacheStatus.DOWNLOADING}:${state.percent.coerceIn(0, 100)}"
                CacheProgressBus.Phase.DENIED_AUTH -> CacheStatus.DENIED_AUTH
                CacheProgressBus.Phase.ERROR -> "${CacheStatus.ERROR}:${state.errorCode ?: "unknown"}"
                else -> CacheStatus.ABSENT
            }
        }
        return if (index.get(id) != null) CacheStatus.READY else CacheStatus.ABSENT
    }

    override fun cancelDownload(contentId: String): String {
        val id = validatedContentId(contentId) ?: return CacheStatus.INVALID_ARGS
        val state = states[id] ?: return if (index.get(id) != null) CacheStatus.NOT_DOWNLOADING else CacheStatus.ABSENT
        state.canceled = true
        return CacheStatus.CANCELED
    }

    override fun removeCached(contentId: String): String {
        val id = validatedContentId(contentId) ?: return CacheStatus.INVALID_ARGS
        states[id]?.let { it.canceled = true }
        states.remove(id)
        val entry = index.remove(id) ?: return CacheStatus.ABSENT
        fileStore.delete(entry.contentId)
        return CacheStatus.REMOVED
    }

    override fun clearCache(): String {
        wipe()
        return CacheStatus.CLEARED
    }

    // =====================================================================
    // Native-facing helpers (offline catalog, openers, session integration)
    // =====================================================================

    /** Catalog rows (most recently accessed first). */
    fun catalogEntries(): List<MediaCacheEntry> = index.all()

    /** Live progress stream (the offline catalog subscribes). */
    fun progressBus(): CacheProgressBus = progressBus

    /** True when a native session exists (the offline catalog offers a login entry when false). */
    fun hasNativeSession(): Boolean = sessionProvider() != null

    /** Whether a cached entry is usable offline under the durable policy (catalog badge). */
    fun isUsableOffline(contentId: String): Boolean = index.get(contentId)?.let { isOfflineUsable(it) } ?: false

    /** Synchronous wipe of every cached file + the index — logout / auth-reject / clearCache. */
    @Synchronized
    fun wipe() {
        wipeGeneration++ // F7 (M3): in-flight completions after this point are ghosts
        states.values.forEach { it.canceled = true }
        states.clear()
        index.clear()
        fileStore.deleteAll()
    }

    // =====================================================================
    // Download engine
    // =====================================================================

    private fun runDownload(state: DownloadState, contentId: String, kind: MediaKind, hints: Hints) {
        if (state.canceled) {
            abandon(state, contentId, CacheStatus.CANCELED)
            return
        }
        // F5 (recon fix): the device's own storage is part of the budget — a nearly
        // full disk refuses the download with the honest quota answer instead of
        // failing halfway with ENOSPC.
        if (availableDiskBytes() < CachePolicy.DISK_FLOOR_BYTES) {
            fail(state, contentId, CacheProgressBus.Phase.ERROR, CacheStatus.QUOTA)
            return
        }
        // F5 remediation (audit C1): RESERVATION-BEFORE-WRITE. The shared ledger
        // holds this transfer's staged bytes against the COMBINED 10 GiB budget
        // atomically with every other store's in-flight bytes; the quota-checked
        // output re-verifies as bytes land (unknown Content-Length covered), and
        // the finally block releases the reservation on EVERY exit path.
        val quotaLedger = sharedQuota
        if (quotaLedger != null && !quotaLedger.begin(contentId)) {
            fail(state, contentId, CacheProgressBus.Phase.ERROR, CacheStatus.QUOTA)
            return
        }
        state.runWipeGeneration = wipeGeneration
        state.phase = CacheProgressBus.Phase.DOWNLOADING
        progressBus.publish(contentId, CacheProgressBus.Phase.DOWNLOADING, 0)
        try {
            val bytes = downloadWithRotation(state, contentId)
            if (state.canceled) throw MediaDownloadCanceledException()

            // Review finding 12: the entitlement expiry (a bounded network call
            // when online) resolves BEFORE the monitor — never inside it, where
            // it would block a concurrent wipe()/clearCache() for the HTTP
            // timeout budget.
            val entitlementExpiresAt = transport.currentEntitlementExpiresAt()

            // F7 remediation (M3): the index insert + trim + READY publish are
            // ATOMIC with wipe() under the service monitor, gated on the wipe
            // generation — a wipe racing this window rejects the entry instead
            // of resurrecting a ghost row after the wipe.
            val accepted = commitEntryUnderWipeGuard(state, contentId, kind, hints, bytes, entitlementExpiresAt)
            if (!accepted) {
                runCatching { fileStore.delete(contentId) }
                abandon(state, contentId, CacheStatus.CANCELED)
                return
            }
            trimToQuota(contentId)
            states.remove(contentId)
            progressBus.publish(contentId, CacheProgressBus.Phase.READY, 100)
        } catch (auth: TransportAuthorizationException) {
            fail(state, contentId, CacheProgressBus.Phase.DENIED_AUTH, CacheStatus.DENIED_AUTH)
        } catch (quota: MediaQuotaExceededException) {
            // trimToQuota removed the fresh entry; the staged target aborted itself —
            // a previous good object (when this was a replacement) survives.
            fail(state, contentId, CacheProgressBus.Phase.ERROR, CacheStatus.QUOTA)
        } catch (canceled: MediaDownloadCanceledException) {
            abandon(state, contentId, CacheStatus.CANCELED)
        } catch (error: Exception) {
            fail(state, contentId, CacheProgressBus.Phase.ERROR, "${CacheStatus.ERROR}:${error.javaClass.simpleName}")
        } finally {
            quotaLedger?.release(contentId)
        }
    }

    /**
     * F7 remediation (audit M3): inserts the completed entry under the service
     * monitor (mutually exclusive with [wipe], which is @Synchronized too) and
     * only while no wipe landed since the download started. False → the entry is
     * a ghost (the wipe owns the store now); the caller deletes the staged file
     * and answers CANCELED.
     */
    @Synchronized
    internal fun commitEntryUnderWipeGuard(
        state: DownloadState,
        contentId: String,
        kind: MediaKind,
        hints: Hints,
        bytes: Long,
        entitlementExpiresAt: Instant?,
    ): Boolean {
        if (state.canceled) return false
        if (wipeGeneration != state.runWipeGeneration) return false
        val now = clock()
        index.put(
            MediaCacheEntry(
                contentId = contentId,
                kind = kind,
                storedFileName = storedFileNameFor(contentId),
                sourcePath = contentPathFor(contentId),
                bytes = bytes,
                createdAt = now,
                lastConfirmedAt = now,
                lastAccessAt = now,
                displayName = hints.title?.takeIf { it.isNotBlank() },
                subjectId = hints.subjectId?.takeIf { it.isNotBlank() },
                entitlementExpiresAt = entitlementExpiresAt
            )
        )
        return true
    }

    /** One rotation attempt when the first pass 401s; refresh-rejection triggers the auth-dead hook. */
    private fun downloadWithRotation(state: DownloadState, contentId: String): Long {
        val quotaLedger = sharedQuota
        fun sink(): MediaDownloadOutput {
            val target = fileStore.openOutput(contentId)
            // F5 remediation (C1): the sink's stream re-checks the shared ledger as
            // bytes land — known AND unknown Content-Length — and its abort()
            // releases the reservation (the finally block is the backstop).
            return if (quotaLedger == null) target
            else QuotaCheckedDownloadOutput(target, quotaLedger, contentId)
        }
        try {
            return transport.download(
                contentId = contentId,
                sink = ::sink,
                onProgress = { percent ->
                    state.percent = percent
                    progressBus.publish(contentId, CacheProgressBus.Phase.DOWNLOADING, percent)
                },
                isCanceled = { state.canceled }
            )
        } catch (auth: TransportAuthorizationException) {
            if (auth.statusCode != 401) throw auth
            val rotated = sessionRefresher()
            if (rotated == null) {
                onAuthDead()
                throw auth
            }
            return transport.download(
                contentId = contentId,
                sink = ::sink,
                onProgress = { percent ->
                    state.percent = percent
                    progressBus.publish(contentId, CacheProgressBus.Phase.DOWNLOADING, percent)
                },
                isCanceled = { state.canceled }
            )
        }
    }

    /**
     * LRU eviction pass after a successful insert; refuses the fresh object when the
     * cap cannot hold it. F5 remediation (H2): when a COMBINED usage seam is
     * injected, the decision counts EVERY offline store (media + course chunks +
     * package envelopes) against the 10 GiB budget — the media path is no longer
     * blind to the other two stores (media stays the only EVICTABLE store:
     * packages are never auto-deleted and course chunks keep their own trim).
     */
    private fun trimToQuota(freshContentId: String) {
        val protected = states.keys.toSet() + freshContentId
        val combined = combinedUsedBytes()
        if (combined >= 0) {
            // Combined-budget mode: evict LRU media until the WHOLE offline footprint
            // fits; when media alone cannot bring it under (the other stores own the
            // overflow), refuse the fresh object honestly.
            if (combined <= CachePolicy.MAX_CACHE_BYTES) return
            var overBy = combined - CachePolicy.MAX_CACHE_BYTES
            val evictable = index.all()
                .filter { it.contentId !in protected }
                .sortedBy { it.lastAccessAt }
            for (entry in evictable) {
                if (overBy <= 0) break
                if (index.remove(entry.contentId) != null) {
                    fileStore.delete(entry.contentId)
                    overBy -= entry.bytes
                }
            }
            if (overBy > 0) {
                index.remove(freshContentId)
                fileStore.delete(freshContentId)
                throw MediaQuotaExceededException()
            }
            return
        }
        val plan = quota.planEviction(index.all(), incomingBytes = 0, protectedIds = protected)
        if (!plan.sufficient) {
            // The cap cannot hold even after evicting every unprotected entry — refuse the new object.
            index.remove(freshContentId)
            fileStore.delete(freshContentId)
            throw MediaQuotaExceededException()
        }
        plan.evictIds.forEach { evictId ->
            if (index.remove(evictId) != null) fileStore.delete(evictId)
        }
    }

    private fun fail(state: DownloadState, contentId: String, phase: CacheProgressBus.Phase, code: String) {
        // F10 (recon fix): the staged download target aborts itself — a FAILED or
        // canceled transfer never touches the previously stored object. The old
        // code deleted the store object here, which destroyed the previous GOOD
        // copy whenever a replacement download failed mid-stream.
        state.phase = phase
        state.errorCode = code
        progressBus.publish(contentId, phase)
    }

    private fun abandon(state: DownloadState, contentId: String, code: String) {
        // F10: the staged target aborted; the previous object (if any) survives.
        states.remove(contentId)
        progressBus.publish(contentId, CacheProgressBus.Phase.CANCELED)
    }

    /**
     * Durable offline rule (Owner decision 2026-11-23): no hour-count gate. An entry
     * stays openable offline until the server-issued entitlement expiry stored with
     * it has passed; entries without stored expiry stay usable until an online
     * re-check (or a logout/auth wipe) says otherwise — rights are never faked.
     */
    private fun isOfflineUsable(entry: MediaCacheEntry): Boolean {
        val expiresAt = entry.entitlementExpiresAt ?: return true
        return clock().isBefore(expiresAt)
    }

    private fun validatedContentId(raw: String?): String? {
        val trimmed = raw?.trim() ?: return null
        if (trimmed.length > CachePolicy.MAX_INPUT_LENGTH) return null
        return if (CachePolicy.CONTENT_ID_PATTERN.matches(trimmed)) trimmed else null
    }

    private fun storedFileNameFor(contentId: String): String = "$contentId.bin"

    private fun contentPathFor(contentId: String): String = "library/$contentId/content"

    // =====================================================================
    // Hints parsing (lenient: garbage JSON degrades to empty hints, never fails)
    // =====================================================================

    internal data class Hints(val title: String?, val subjectId: String?)

    private fun parseHints(raw: String?): Hints = runCatching {
        if (raw.isNullOrBlank()) return Hints(null, null)
        val parsed = JsonParser.parseString(raw).takeIf { it.isJsonObject }?.asJsonObject ?: return Hints(null, null)
        fun field(name: String): String? = parsed.get(name)?.takeUnless { it.isJsonNull }?.asString
            ?.trim()?.takeIf { it.isNotBlank() && it.length <= CachePolicy.MAX_INPUT_LENGTH }
        Hints(title = field("title"), subjectId = field("subjectId"))
    }.getOrDefault(Hints(null, null))

    /** Convenience used by tests/PR documentation to assert the JSON shape stays closed. */
    internal fun safeListFieldNames(): List<String> =
        listOf("contentId", "type", "title", "bytes", "createdAt", "lastAccessAt")
}
