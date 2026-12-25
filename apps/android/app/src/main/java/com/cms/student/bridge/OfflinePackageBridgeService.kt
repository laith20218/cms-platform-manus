package com.cms.student.bridge

import com.cms.student.media.CachePolicy
import com.cms.student.media.SharedQuotaLedger
import com.cms.student.security.IOfflinePackageStore
import com.cms.student.security.OfflineSession
import com.cms.student.security.OfflineTransportException
import com.cms.student.security.RevocationStatus
import com.cms.student.security.StoredOfflinePackage
import com.cms.student.security.WebJwtClaims
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor

/**
 * W2 (UX 3C) — the online package-download facade the bridge service adapts
 * onto the existing [com.cms.student.security.OfflineRuntimeCoordinator] graph.
 * A null facade result is a security/download rejection; transport failures
 * propagate as [OfflineTransportException] for the caller's status mapping.
 * CmsApplication builds this lambda from its nullable runtime — null runtime
 * (BuildConfig OFFLINE_TRUSTED_CLIENT_IMPLEMENTED=false) means the whole
 * surface fails closed with `denied_disabled`.
 */
fun interface AuthenticatedOfflineRuntimeFacade {
    /**
     * Server-side package acquisition; returns the persisted packageId, or null on
     * rejection. F8 (recon fix): [subjectId] is nullable for EXAM-ONLY requests —
     * the server derives the subject from the (published) exam and validates it;
     * the client cannot know the subject the exam page's CTA never carried.
     */
    fun download(session: OfflineSession, subjectId: UUID?, examId: UUID?): UUID?

    /**
     * Offline completion follow-up — the PROGRESS-aware acquisition. Default
     * implementation keeps the progressless semantics (existing SAM lambdas and
     * test fakes stay source-compatible; no fake percent is ever reported — the
     * bridge state stays indeterminate). The production facade overrides it to
     * stream the coordinator's truthful percent.
     */
    fun downloadWithProgress(session: OfflineSession, subjectId: UUID?, examId: UUID?, onProgress: (Int) -> Unit): UUID? =
        download(session, subjectId, examId)

    /** Dedicated subject-only practice endpoint; default rejects for legacy fakes/facades. */
    fun downloadPractice(session: OfflineSession, subjectId: UUID, onProgress: (Int) -> Unit): UUID? = null
}

/** Download bookkeeping for one subjectId(+optional examId) request key. */
internal class PackageDownloadState(val key: PackageDownloadKey) {
    enum class Phase { QUEUED, DOWNLOADING, READY, DENIED_AUTH, ERROR }

    @Volatile var phase: Phase = Phase.QUEUED
    @Volatile var packageId: UUID? = null
    @Volatile var errorCode: String? = null

    /**
     * Offline completion follow-up — the truthful stream percent (0..100) the
     * HTTP layer reports while the envelope downloads; null when the server sent
     * no Content-Length (an honest indeterminate download, never a fake number).
     */
    @Volatile var percent: Int? = null
}

/** Requests are keyed by subject scope exactly like MediaCacheService keys by contentId. */
internal data class PackageDownloadKey(val subjectId: UUID?, val examId: UUID?, val practice: Boolean = false)

/**
 * W2 (UX 3C) — orchestrator for the six offline-package bridge methods (the
 * plain + confirmed remove pair carries the revocation-confirm contract,
 * Owner decision B). Pure JVM (all dependencies are injectable
 * lambdas/interfaces — no Android types), mirroring
 * [com.cms.student.media.MediaCacheService]: a ConcurrentHashMap of
 * download states keyed by subject scope, an executor for network work, stable
 * string status codes, and fail-closed deny codes.
 *
 * Sessions, honestly:
 *  - Native session ([sessionProvider], the same source the media cache uses)
 *    always wins for downloads.
 *  - Otherwise the WEB page may supply its own accessToken (the W1 CTA passes
 *    it from student-web's session store). [WebJwtClaims] turns it into an
 *    EPHEMERAL [OfflineSession] that lives in memory only for the duration of
 *    one download — the token is never stored, logged, or returned to JS, and
 *    the SERVER remains its verifier (web→native direction is allowed; the
 *    native→web token direction stays forbidden, D1).
 *  - With no resolvable session a download answers `denied_native_session` —
 *    nothing is faked.
 *  - Store listing (`listOfflinePackages` / status / remove) resolves the
 *    store-bound student as `sessionProvider()?.studentId` else the LAST
 *    web-bound student of a successful web-session download (in-memory only).
 *    When both are null the listing answers `[]` / `absent` / `denied_native_session`
 *    — an honest empty: the store is installation-bound anyway, and logout
 *    wipes it (Wave 4). Process death forgets the last web student; the web
 *    page re-passes its token on the next CTA, which restores the binding.
 *    Every web binding is reported through the [onWebStudentBound] constructor
 *    seam so the host application can mirror it (W3: the offline exam webview
 *    resolves a token-less session from that mirror when no native session
 *    exists — the server stays the only token verifier).
 *
 * Threading model: every public method may run on the WebView JavaBridge
 * thread; none of them performs unbounded work — `downloadOfflinePackage`
 * only enqueues onto [executor], and list/status/remove perform at most
 * bounded encrypted-store reads (the same contract `listCached` already
 * follows). Network work (entitlement issue + package download + status
 * refresh) runs on [executor] (single-threaded in production, distinct from
 * the media executor).
 *
 * Rows NEVER carry tokens, filesystem paths, or key material — only the safe
 * metadata the W1 web contract validates (packageId, subjectIds, status,
 * expiresAt, questionCount, pendingAnswerCount, downloadedAt).
 */
class OfflinePackageBridgeService(
    private val runtime: () -> AuthenticatedOfflineRuntimeFacade?,
    private val packageStore: IOfflinePackageStore,
    private val sessionProvider: () -> OfflineSession?,
    private val installationId: () -> String,
    private val executor: Executor,
    private val clock: () -> Instant,
    private val onWebStudentBound: (UUID) -> Unit = {},
    private val examLauncher: (String) -> Unit = {},
    /** Phase P (containment): fired when a web-session end triggers the FULL wipe. */
    private val onFullWipe: () -> Unit = {},
    private val packageListMax: Int = DEFAULT_PACKAGE_LIST_MAX,
    /**
     * F5 remediation (audit H3): the COMBINED on-disk usage of every offline store
     * (real directory bytes). Package downloads finally join the 10 GiB budget:
     * the pre-gate refuses a download when the combined usage (+ other stores'
     * live reservations) already leaves no headroom, and the post-gate deletes the
     * fresh envelope when its persisted bytes push the footprint over the cap.
     * Default: -1 disables the gates (legacy tests); production always injects it.
     */
    private val combinedUsedBytes: () -> Long = { -1L },
    /** F5 remediation (H3): device free-storage floor (StatFs in production). */
    private val availableDiskBytes: () -> Long = { Long.MAX_VALUE },
    /**
     * Offline completion follow-up (Owner decision 11): the connectivity probe —
     * a false answer fails a NEW package download fast with `denied_offline`
     * instead of a doomed network attempt (the media cache surface uses the same
     * seam). Default true keeps legacy tests and the offline-start honest-open
     * paths intact.
     */
    private val networkAvailable: () -> Boolean = { true },
    /** F5 remediation (C1): the shared cross-store reservation ledger. */
    private val sharedQuota: SharedQuotaLedger? = null,
    /**
     * Offline follow-up (Owner decisions, reqs. 13 + 22): the NATIVE SESSION
     * EXCHANGE seam. When no native session is bound, a web access token riding a
     * download request is swapped server-side for an ACCESS-ONLY 24-hour native
     * session; the raw web token is used once and never stored. Null (older
     * graphs/tests) → the raw-token ephemeral fallback below, exactly as before.
     */
    private val nativeSessionExchange: NativeSessionExchange? = null,
    /**
     * Offline follow-up (req. 17): the recent server-confirmed ADMIN revocation
     * notices the application recorded (package + pending answers already deleted).
     */
    private val adminRevocationNotices: () -> List<com.cms.student.security.AdminRevocationNotice> = { emptyList() },
    /** Starts the dedicated contentVersion-3 player from an Application context. */
    private val practiceLauncher: ((String, String) -> Unit)? = null
) : OfflinePackageBridgeSurface {

    private val states = ConcurrentHashMap<PackageDownloadKey, PackageDownloadState>()
    private val packageIdToKey = ConcurrentHashMap<UUID, PackageDownloadKey>()

    /** Last student bound by a successful web-session download (memory only, never persisted). */
    @Volatile private var lastWebStudentId: UUID? = null

    /**
     * F7 (recon fix, 2026-12): session-death generation guard, bumped by [reset]
     * and [onWebSessionEnded]. A download captures its generation at start and
     * re-checks after the facade returns — a wipe mid-download must never let
     * the in-flight task publish READY, rebind a dead web session, or leave the
     * envelope it just persisted behind after the wipe.
     */
    @Volatile private var generation = 0L

    // =====================================================================
    // Bridge-facing API (string codes — see companion constants)
    // =====================================================================

    /**
     * Offline follow-up (req. 17): recent server-confirmed ADMIN revocations —
     * packages (and their pending answers) already deleted by the coordinator's
     * immediate-deletion path. Safe rows only; the web panel renders the clear
     * "removed because of an administrator's revocation" message from them.
     * Titles are NOT retained after deletion — the web renders its honest
     * generic label («حزمة أسئلة»).
     */
    override fun listOfflineAdminRevocations(): String {
        val notices = adminRevocationNotices()
        if (notices.isEmpty()) return EMPTY_LIST_JSON
        return notices.joinToString(separator = ",", prefix = "[", postfix = "]") { notice ->
            val row = JsonObject()
            row.addProperty("packageId", notice.packageId.toString())
            row.addProperty("occurredAt", notice.occurredAt.toString())
            row.addProperty("removedPendingAnswers", notice.removedPendingAnswers)
            row.toString()
        }
    }

    override fun listOfflinePackages(): String {
        val user = storeBoundStudentId() ?: return EMPTY_LIST_JSON
        val stored = runCatching { packageStore.listAll(user, installationId()) }.getOrDefault(emptyList())
        if (stored.isEmpty()) return EMPTY_LIST_JSON
        val rows = stored.asSequence()
            .take(packageListMax.coerceAtLeast(0))
            .map(::rowJson)
            .toList()
        if (rows.isEmpty()) return EMPTY_LIST_JSON
        return rows.joinToString(separator = ",", prefix = "[", postfix = "]")
    }

    override fun downloadOfflinePackage(requestJson: String?): String {
        val request = parseDownloadRequest(requestJson, forcePractice = false) ?: return INVALID_ARGS
        return startDownload(request)
    }

    override fun downloadOfflinePracticePackage(requestJson: String?): String {
        val request = parseDownloadRequest(requestJson, forcePractice = true) ?: return INVALID_ARGS
        return startDownload(request)
    }

    private fun startDownload(request: DownloadRequest): String {
        if (request.practice && (request.subjectId == null || request.examId != null)) return INVALID_ARGS
        val key = PackageDownloadKey(request.subjectId, request.examId, request.practice)

        states[key]?.let { state ->
            when (state.phase) {
                PackageDownloadState.Phase.QUEUED, PackageDownloadState.Phase.DOWNLOADING -> return DOWNLOADING
                // A completed download answers ready without re-hitting the server.
                PackageDownloadState.Phase.READY -> return READY
                // Terminal failure rows stay observable exactly once — the next CTA
                // click surfaces the deny/error code (the packages analog of
                // MediaCacheService's observable terminal rows; a package download
                // has no id the page could poll). The call after that retries fresh.
                PackageDownloadState.Phase.DENIED_AUTH -> {
                    states.remove(key)
                    return DENIED_AUTH
                }
                PackageDownloadState.Phase.ERROR -> {
                    states.remove(key)
                    return "$ERROR:${state.errorCode ?: "unknown"}"
                }
            }
        }

        // Fast path (Owner UX decision, honest by construction): a package the
        // SERVER already confirmed ACTIVE, whose manifest expiry is still in
        // the future and whose allowedSubjects covers the request, answers
        // "ready" with a PURE STORE READ — no network, no executor, no facade.
        // Exam-scoped requests are treated the same: manifest scope is by
        // subject; exam binding is a server-side concern.
        // F8 (recon fix): an EXAM-ONLY request (no subjectId) cannot be matched
        // against manifest subjects (the client never knew the subject), so it
        // takes the in-memory READY-state path below instead of this store read.
        if (request.subjectId != null && readyPackageInStore(request)) {
            // The fast path re-confirms the store binding for this student — a
            // web-token-resolved student is remembered so status/list/remove
            // keep answering without any live session (binding = memory only).
            if (sessionProvider() == null) {
                resolveSession(request.accessToken)?.let {
                    lastWebStudentId = it.studentId
                    onWebStudentBound(it.studentId)
                }
            }
            return READY
        }

        // Fail-closed feature gate first: a disabled runtime denies regardless of session.
        val facade = runtime() ?: return DENIED_DISABLED
        // Offline completion follow-up (Owner decision 11): an offline device must
        // NOT pretend a server download started — the honest fast-fail answers
        // `denied_offline` exactly like the media cache surface, instead of waiting
        // for a doomed HTTP connect timeout. A USABLE stored package already
        // answered `ready` on the store fast path above (it stays openable offline).
        if (!networkAvailable()) return DENIED_OFFLINE
        val session = resolveSession(request.accessToken) ?: return DENIED_NATIVE_SESSION

        val state = PackageDownloadState(key)
        states[key] = state
        val fromWebSession = sessionProvider() == null
        executor.execute { runDownload(facade, session, state, fromWebSession) }
        return QUEUED
    }

    /**
     * Offline completion follow-up (Owner decisions 3 + 11) — the READ-ONLY status
     * of one request scope: the same vocabulary as [downloadOfflinePackage], but
     * answering NEVER starts, restarts or queues anything. The web CTA polls this
     * to render its truthful inline states; unlike downloadOfflinePackage a
     * terminal failure row stays observable here until the student's next
     * download attempt clears it.
     *
     * Resolution order:
     *  1. non-READY in-memory request state (queued / downloading(:<pct>) /
     *     denied_auth / error:<code>);
     *  2. the newest matching encrypted-store record determines the current
     *     request-scope status; only ACTIVE and unexpired permits `ready`;
     *  3. otherwise `absent`. In-memory READY is only a download-history fact,
     *     never a substitute for the store's current server-confirmed verdict.
     */
    override fun offlinePackageRequestStatus(requestJson: String?): String {
        val request = parseDownloadRequest(requestJson) ?: return INVALID_ARGS
        val key = PackageDownloadKey(request.subjectId, request.examId, request.practice)
        states[key]?.let { if (it.phase != PackageDownloadState.Phase.READY) return stateCode(it) }
        val subject = request.subjectId ?: return ABSENT // exam-only scopes cannot match a manifest
        val user = resolveSession(request.accessToken)?.studentId ?: lastWebStudentId ?: return ABSENT
        val now = clock()
        val stored = runCatching { packageStore.listAll(user, installationId()) }.getOrNull() ?: return ABSENT
        val latest = stored.asSequence()
            .filter {
                subject in it.envelope.manifest.allowedSubjects &&
                    (it.envelope.manifest.contentVersion == OfflineExamLaunchPolicy.PRACTICE_CONTENT_VERSION) == request.practice
            }
            .maxWithOrNull(
                compareBy<StoredOfflinePackage> { it.envelope.manifest.issuedAt }
                    .thenBy { it.envelope.manifest.packageId.toString() }
            ) ?: return ABSENT
        return when {
            latest.lastConfirmedStatus == RevocationStatus.REVOKED -> REVOKED
            latest.lastConfirmedStatus != RevocationStatus.ACTIVE -> ABSENT
            !latest.envelope.manifest.expiresAt.isAfter(now) -> ABSENT
            else -> READY
        }
    }

    override fun offlinePackageStatus(packageId: String?): String {
        val id = packageUuid(packageId) ?: return INVALID_ARGS
        // W2 (revocation-confirm) honesty: a stored record the SERVER confirmed
        // REVOKED answers "revoked" — BEFORE any in-process download state is
        // consulted (a READY download state only proves the download happened,
        // never the current server verdict; the coordinator may have flipped the
        // record to REVOKED while the state map still holds READY).
        val user = storeBoundStudentId()
        val stored = user?.let { runCatching { packageStore.load(id, it, installationId()) }.getOrNull() }
        if (stored?.lastConfirmedStatus == RevocationStatus.REVOKED) return REVOKED
        packageIdToKey[id]?.let { key -> states[key]?.let { return stateCode(it) } }
        // No in-process state: a package persisted by an earlier download/process.
        if (stored == null) return ABSENT
        return if (stored.envelope.manifest.expiresAt.isAfter(clock())) READY else ABSENT
    }

    /**
     * W2 (revocation-confirm, Owner decision B): the PLAIN remove is no longer
     * unconditional. A record holding UNSYNCED answers is NOT deleted — the
     * call answers [CONFIRM_REQUIRED] and the record (envelope + answers)
     * survives untouched, so the web UI can present the destructive warning.
     * Only an answer-free record (or one whose answers all synced) is removed
     * directly, exactly like the pre-W2 behavior. Repeated calls stay
     * `confirm_required` — nothing is ever deleted without the explicit
     * [removeOfflinePackageConfirmed] confirmation.
     */
    override fun removeOfflinePackage(packageId: String?): String {
        val id = packageUuid(packageId) ?: return INVALID_ARGS
        val user = storeBoundStudentId() ?: return DENIED_NATIVE_SESSION
        val stored = runCatching { packageStore.load(id, user, installationId()) }.getOrNull() ?: return ABSENT
        val pending = runCatching { packageStore.pendingAnswers(id, user, installationId()) }.getOrDefault(emptyList())
        if (pending.isNotEmpty()) return CONFIRM_REQUIRED
        packageIdToKey.remove(id)?.let { key -> states.remove(key) }
        runCatching { packageStore.invalidate(id, user, installationId()) }
        return REMOVED
    }

    /**
     * W2 (revocation-confirm): the EXPLICIT confirmation path — the student saw
     * the destructive warning ("the package AND its unsynced answers will be
     * deleted") and pressed the destructive button. The record is invalidated
     * unconditionally: envelope, question index, synced AND unsynced answers.
     * Same argument validation and return codes as [removeOfflinePackage]
     * (`removed` / `absent` / `invalid_args` / `denied_native_session`).
     */
    override fun removeOfflinePackageConfirmed(packageId: String?): String {
        val id = packageUuid(packageId) ?: return INVALID_ARGS
        packageIdToKey.remove(id)?.let { key -> states.remove(key) }
        val user = storeBoundStudentId() ?: return DENIED_NATIVE_SESSION
        runCatching { packageStore.load(id, user, installationId()) }.getOrNull() ?: return ABSENT
        runCatching { packageStore.invalidate(id, user, installationId()) }
        return REMOVED
    }

    override fun openOfflineExam(packageId: String?): String {
        val id = packageUuid(packageId) ?: return INVALID_ARGS
        // Fail-closed feature gate: a disabled runtime denies regardless of session.
        if (runtime() == null) return DENIED_DISABLED
        // Store binding: native session, else the last web-bound student.
        val user = storeBoundStudentId() ?: return DENIED_NATIVE_SESSION
        val stored = runCatching { packageStore.load(id, user, installationId()) }.getOrNull() ?: return ABSENT
        if (!stored.envelope.manifest.expiresAt.isAfter(clock())) return DENIED_STALE
        // W2 (review finding H4): a server-confirmed REVOKED record is never
        // launched — the runner would deny it anyway (openOnline refreshes, and
        // continueOffline requires an ACTIVE confirmation), but "opening" a
        // package whose content can never be used again is a misleading funnel.
        // The record itself (and its pending answers) stays until the student
        // explicitly confirms the destructive removal (removeOfflinePackage /
        // removeOfflinePackageConfirmed).
        if (stored.lastConfirmedStatus == RevocationStatus.REVOKED) return REVOKED
        if (stored.envelope.manifest.contentVersion == OfflineExamLaunchPolicy.PRACTICE_CONTENT_VERSION) {
            val subjectId = stored.envelope.manifest.allowedSubjects.singleOrNull() ?: return INVALID_ARGS
            (practiceLauncher ?: return DENIED_DISABLED).invoke(id.toString(), subjectId.toString())
        } else {
            // Legacy v1/v2 packages stay on their existing exam player path.
            examLauncher(id.toString())
        }
        return OPENING
    }

    // =====================================================================
    // Phase P (containment) — session-death wipes
    // =====================================================================

    /**
     * Phase P (containment) policy — the WEB session inside the shell WebView
     * just ended (student-web logout, or a 401 verdict routed through its
     * session-store choke point). Pure logic, no Android types, testable.
     *
     *  - `native = sessionProvider()` is null (no live native session, no
     *    stored-token session) → FULL wipe: [IOfflinePackageStore.wipeAll],
     *    every in-memory download state + package-id map dropped,
     *    [lastWebStudentId] cleared, and the [onFullWipe] seam fired so the
     *    host application can wipe its other installation-scoped stores
     *    (CmsApplication wires the media cache wipe there). Answers [WIPED].
     *    A logout with nothing bound is still a full wipe — a no-op wipe, not
     *    a skipped one (Phase P: containment never depends on prior state).
     *  - Native session present → the WEB user's OWN packages must still go:
     *    when [lastWebStudentId] is set and differs from the native student,
     *    every package bound to the web student is selectively invalidated
     *    (the native user's records stay — the NATIVE logout owns their wipe).
     *    The runtime state, package-id map, and web binding are always reset
     *    (the web binding is gone by definition). The media-cache hook is NOT
     *    fired. Answers [KEPT_NATIVE_SESSION].
     *
     * Honest limitations, by design:
     *  - The media cache rows are INSTALLATION-scoped, not user-tagged, so with
     *    a live native session this hook CANNOT selectively wipe media — that
     *    native user's cached media persists until the native session itself
     *    dies (its own wipe hook covers the whole cache then). With no native
     *    session the full wipe (via [onFullWipe]) covers it.
     *  - No data flows web→native here: the page signals ITS session ended; the
     *    only direction of effect is native data DESTRUCTION.
     */
    fun onWebSessionEnded(): String {
        val native = sessionProvider()
        if (native == null) {
            runCatching { packageStore.wipeAll() }
            states.clear()
            packageIdToKey.clear()
            lastWebStudentId = null
            generation++ // F7: any in-flight download belongs to the dead session
            onFullWipe()
            return WIPED
        }
        val webStudent = lastWebStudentId
        if (webStudent != null && webStudent != native.studentId) {
            runCatching {
                packageStore.listAll(webStudent, installationId()).forEach { stored ->
                    packageStore.invalidate(stored.envelope.manifest.packageId, webStudent, installationId())
                }
            }
        }
        states.clear()
        packageIdToKey.clear()
        lastWebStudentId = null
        generation++ // F7: same containment semantics for the web binding death
        return KEPT_NATIVE_SESSION
    }

    /**
     * Phase P (containment) — NATIVE session death (logout / auth rejection):
     * clears every in-memory runtime state (download states, package-id map,
     * the last web-student binding) with NO store writes — CmsApplication's
     * native session-death path owns the full store wipe
     * ([IOfflinePackageStore.wipeAll]) and the media-cache wipe. Pure state
     * reset, safe to call from any thread.
     *
     * F7 (recon fix): also bumps the generation guard so an in-flight download
     * cannot publish READY or rebind a dead web session after this reset.
     */
    fun reset() {
        states.clear()
        packageIdToKey.clear()
        lastWebStudentId = null
        generation++
    }

    // =====================================================================
    // Download engine (executor thread)
    // =====================================================================

    private fun runDownload(
        facade: AuthenticatedOfflineRuntimeFacade,
        session: OfflineSession,
        state: PackageDownloadState,
        fromWebSession: Boolean
    ) {
        if (states[state.key] !== state) return // removed while queued — abandon silently
        val runGeneration = generation // F7: the wipe-generation this run belongs to
        state.phase = PackageDownloadState.Phase.DOWNLOADING
        // F5 remediation (H3): package downloads join the 10 GiB combined budget.
        // Pre-gate: the disk floor + the combined usage + other stores' live
        // reservations must leave headroom for the incoming envelope (the server
        // bounds package sizes — images ≤ 8 MiB + the question payload).
        val reservationId = "package:${if (state.key.practice) "practice" else "general"}:${state.key.subjectId}:${state.key.examId ?: "all"}"
        val quotaLedger = sharedQuota
        if (combinedUsedBytes() >= 0) {
            if (availableDiskBytes() < CachePolicy.DISK_FLOOR_BYTES) {
                return fail(state, QUOTA)
            }
            if (quotaLedger != null && !quotaLedger.begin(reservationId)) {
                return fail(state, QUOTA)
            }
            if (quotaLedger != null && !quotaLedger.grow(reservationId, PACKAGE_RESERVATION_HEADROOM_BYTES)) {
                quotaLedger.release(reservationId)
                return fail(state, QUOTA)
            }
        }
        try {
            val onProgress: (Int) -> Unit = { percent ->
                // Only truthful 0..99 stream progress — 100 arrives with READY below.
                state.percent = percent.coerceIn(0, 99)
            }
            val packageId = if (state.key.practice) {
                val subjectId = state.key.subjectId ?: return fail(state, INVALID_ARGS)
                facade.downloadPractice(session, subjectId, onProgress)
            } else {
                facade.downloadWithProgress(session, state.key.subjectId, state.key.examId, onProgress)
            } ?: return fail(state, ERROR_DOWNLOAD_FAILED)
            // F7: a session death during the facade download must not publish READY,
            // rebind the dead web session, or keep the envelope that just landed —
            // the coordinator persisted it inside the facade, so the envelope is
            // invalidated here (the store was already wiped at reset time).
            if (generation != runGeneration || states[state.key] !== state) {
                runCatching { packageStore.invalidate(packageId, session.studentId, session.installationId) }
                return
            }
            // F5 remediation (H3): post-gate — the persisted envelope's real bytes
            // must keep the COMBINED footprint under the cap; if they do not, the
            // fresh package is deleted and the row answers the honest quota error
            // (packages are never auto-evicted; only the fresh one is refused).
            val combined = combinedUsedBytes()
            if (combined >= 0 && combined > CachePolicy.MAX_CACHE_BYTES) {
                runCatching { packageStore.invalidate(packageId, session.studentId, session.installationId) }
                return fail(state, QUOTA)
            }
            state.packageId = packageId
            packageIdToKey[packageId] = state.key
            state.percent = null
            state.phase = PackageDownloadState.Phase.READY
            // Offline completion follow-up (Owner decision 6 — replacement-on-success):
            // the fresh package is downloaded, server-confirmed and VERIFIED, so it
            // supersedes every older stored package covering the same subjects —
            // the panel no longer lists a stale duplicate for the subject. A record
            // still holding UNSYNCED answers is NEVER deleted here (Owner decision 9:
            // unsent answers are only destroyed behind the student's explicit
            // confirmation) — its row simply stays until it syncs or is removed.
            runCatching { invalidateSupersededPackages(packageId, session) }
            if (fromWebSession) {
                lastWebStudentId = session.studentId
                onWebStudentBound(session.studentId)
            }
        } catch (transport: OfflineTransportException) {
            when (transport.statusCode) {
                401, 403 -> state.phase = PackageDownloadState.Phase.DENIED_AUTH
                429 -> fail(state, ERROR_RATE_LIMITED)
                null -> fail(state, ERROR_NETWORK)
                else -> fail(state, "$ERROR_HTTP_PREFIX${transport.statusCode}")
            }
        } catch (error: Exception) {
            fail(state, ERROR_DOWNLOAD_FAILED)
        } finally {
            // F5 remediation (C1): the reservation is released on every exit path.
            quotaLedger?.release(reservationId)
        }
    }

    private fun fail(state: PackageDownloadState, errorCode: String) {
        state.phase = PackageDownloadState.Phase.ERROR
        state.errorCode = errorCode
        state.percent = null
    }

    /**
     * Owner decision 6 — invalidates every OLDER stored package whose subject
     * scope overlaps the fresh verified package's (same student + installation),
     * EXCEPT records holding unsynced answers (Owner decision 9 keeps them until
     * the student explicitly confirms their destructive removal). Runs only on
     * the success path, so the current usable package was retained the whole way
     * through the new one's download + verification.
     */
    private fun invalidateSupersededPackages(newPackageId: UUID, session: OfflineSession) {
        val fresh = packageStore.load(newPackageId, session.studentId, session.installationId) ?: return
        val freshSubjects = fresh.envelope.manifest.allowedSubjects.toSet()
        val freshIsPractice = fresh.envelope.manifest.contentVersion == OfflineExamLaunchPolicy.PRACTICE_CONTENT_VERSION
        if (freshSubjects.isEmpty()) return
        packageStore.listAll(session.studentId, session.installationId).forEach { stored ->
            val id = stored.envelope.manifest.packageId
            if (id == newPackageId) return@forEach
            // A training-bank refresh must not invalidate a different package contract.
            if ((stored.envelope.manifest.contentVersion == OfflineExamLaunchPolicy.PRACTICE_CONTENT_VERSION) != freshIsPractice) return@forEach
            val overlaps = stored.envelope.manifest.allowedSubjects.any { it in freshSubjects }
            if (!overlaps) return@forEach
            val pending = runCatching { packageStore.pendingAnswers(id, session.studentId, session.installationId) }
                .getOrDefault(emptyList())
            if (pending.isNotEmpty()) return@forEach
            runCatching { packageStore.invalidate(id, session.studentId, session.installationId) }
            packageIdToKey.remove(id)?.let { key -> states.remove(key) }
        }
    }

    // =====================================================================
    // Session + store binding resolution
    // =====================================================================

    /** Native session wins; else the web token routes an ephemeral session (server verifies it). */
    private fun resolveSession(accessToken: String?): OfflineSession? {
        sessionProvider()?.let { return it }
        val token = accessToken ?: return null
        val claims = WebJwtClaims.parse(token) ?: return null
        if (!WebJwtClaims.SUBJECT_UUID_PATTERN.matches(claims.subject)) return null
        val studentId = runCatching { UUID.fromString(claims.subject) }.getOrNull() ?: return null
        // Offline follow-up (reqs. 13 + 22): when an EXCHANGE seam is wired, the web
        // token is swapped server-side for an ACCESS-ONLY 24-hour native session —
        // the web token itself is used once (by the server) and never persisted
        // here. Null (no seam / exchange refused / backoff window) → the
        // raw-token ephemeral fallback below, exactly as before.
        nativeSessionExchange?.exchange(token, installationId())?.let { return it }
        return OfflineSession(studentId, token, installationId())
    }

    /** Student binding for store reads: native session, else the last web-bound student. */
    private fun storeBoundStudentId(): UUID? = sessionProvider()?.studentId ?: lastWebStudentId

    /**
     * Pure store read behind the download fast path. Uses the same identity
     * resolution as the listing (native session, last web student, or the
     * request's own ephemeral web session) — the read is bounded and never
     * touches the network, the facade, or the executor.
     */
    private fun readyPackageInStore(request: DownloadRequest): Boolean {
        val subject = request.subjectId ?: return false // exam-only requests cannot match a subject scope
        val user = resolveSession(request.accessToken)?.studentId ?: lastWebStudentId ?: return false
        val now = clock()
        return runCatching {
            packageStore.listAll(user, installationId()).any { stored ->
                subject in stored.envelope.manifest.allowedSubjects &&
                    (stored.envelope.manifest.contentVersion == OfflineExamLaunchPolicy.PRACTICE_CONTENT_VERSION) == request.practice &&
                    stored.lastConfirmedStatus == RevocationStatus.ACTIVE &&
                    stored.envelope.manifest.expiresAt.isAfter(now)
            }
        }.getOrDefault(false)
    }

    // =====================================================================
    // Request parsing + row serialization (lenient where the contract is
    // optional, fail-closed on anything malformed)
    // =====================================================================

    private data class DownloadRequest(val subjectId: UUID?, val examId: UUID?, val accessToken: String?, val practice: Boolean)

    private fun parseDownloadRequest(raw: String?, forcePractice: Boolean? = null): DownloadRequest? {
        if (raw.isNullOrBlank() || raw.length > MAX_REQUEST_JSON_CHARS) return null
        val root = runCatching { JsonParser.parseString(raw) }.getOrNull() ?: return null
        if (!root.isJsonObject) return null
        val parsed = root.asJsonObject

        val practice = if (parsed.has("practice")) {
            val value = parsed.get("practice")
            if (value.isJsonNull || !value.isJsonPrimitive || !value.asJsonPrimitive.isBoolean) return null
            val requested = value.asBoolean
            if (forcePractice != null && requested != forcePractice) return null
            requested
        } else {
            forcePractice ?: false
        }

        // F8 (recon fix): the exam-page CTA only knows the exam id — subjectId is
        // OPTIONAL when examId is present (the server derives the exam's subject
        // and validates it). A request with NEITHER scope id stays invalid_args.
        var subjectId: UUID? = null
        parsed.get("subjectId")?.takeUnless { it.isJsonNull }?.let { element ->
            if (!element.isJsonPrimitive) return null
            subjectId = uuidOrNull(element.asString.trim()) ?: return null
        }

        var examId: UUID? = null
        parsed.get("examId")?.takeUnless { it.isJsonNull }?.let { element ->
            if (!element.isJsonPrimitive) return null
            examId = uuidOrNull(element.asString.trim()) ?: return null
        }

        if (subjectId == null && examId == null) return null
        if (practice && (subjectId == null || examId != null)) return null

        var accessToken: String? = null
        parsed.get("accessToken")?.takeUnless { it.isJsonNull }?.let { element ->
            if (!element.isJsonPrimitive) return null
            val token = element.asString.trim()
            if (token.length > MAX_ACCESS_TOKEN_CHARS) return null
            accessToken = token.takeIf { it.isNotBlank() }
        }

        // Display hint only: shape-validated (≤256 chars), then deliberately
        // ignored — the envelope carries no display title and the W1 web row
        // makes `title` optional.
        parsed.get("title")?.takeUnless { it.isJsonNull }?.let { element ->
            if (!element.isJsonPrimitive) return null
            if (element.asString.trim().length > MAX_TITLE_CHARS) return null
        }

        return DownloadRequest(subjectId, examId, accessToken, practice)
    }

    /**
     * W1 web contract row: safe metadata only; `questionCount` omitted while the
     * index is empty. W3 (incomplete images): `omittedImageCount` rides the row
     * whenever the stored aggregate is NON-NULL (0 = parsed and fully successful;
     * the field is OMITTED for legacy/pre-parse records where it is unknown — the
     * row never guesses a count, and the web panel renders its warning chip from
     * this field without touching the package).
     */
    private fun rowJson(stored: StoredOfflinePackage): String {
        val manifest = stored.envelope.manifest
        val row = JsonObject()
        row.addProperty("packageId", manifest.packageId.toString())
        row.add(
            "subjectIds",
            JsonArray().apply { manifest.allowedSubjects.forEach { add(it.toString()) } }
        )
        row.addProperty("status", stored.lastConfirmedStatus.name.lowercase())
        row.addProperty("expiresAt", manifest.expiresAt.toString())
        row.addProperty("contentVersion", manifest.contentVersion)
        if (stored.questionIds.isNotEmpty()) row.addProperty("questionCount", stored.questionIds.size)
        stored.omittedImageCount?.let { row.addProperty("omittedImageCount", it) }
        row.addProperty("pendingAnswerCount", stored.answers.count { !it.synced })
        row.addProperty("downloadedAt", manifest.issuedAt.toString())
        return row.toString()
    }

    private fun stateCode(state: PackageDownloadState): String = when (state.phase) {
        PackageDownloadState.Phase.QUEUED -> QUEUED
        PackageDownloadState.Phase.DOWNLOADING -> state.percent?.let { "$DOWNLOADING:$it" } ?: DOWNLOADING
        PackageDownloadState.Phase.READY -> READY
        PackageDownloadState.Phase.DENIED_AUTH -> DENIED_AUTH
        PackageDownloadState.Phase.ERROR -> "$ERROR:${state.errorCode ?: "unknown"}"
    }

    private fun packageUuid(raw: String?): UUID? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        if (trimmed.length > MAX_PACKAGE_ID_CHARS || !PACKAGE_ID_PATTERN.matches(trimmed)) return null
        return runCatching { UUID.fromString(trimmed) }.getOrNull()
    }

    private fun uuidOrNull(raw: String): UUID? =
        if (raw.isBlank() || raw.length > MAX_PACKAGE_ID_CHARS || !PACKAGE_ID_PATTERN.matches(raw)) null
        else runCatching { UUID.fromString(raw) }.getOrNull()

    companion object {
        // downloadOfflinePackage(requestJson) →
        const val INVALID_ARGS = "invalid_args"                 // blank/oversized/malformed request or ids
        const val DENIED_NATIVE_SESSION = "denied_native_session" // no native session AND no usable web token
        const val DENIED_DISABLED = "denied_disabled"           // BuildConfig offline trusted client is OFF (fail closed)
        const val DENIED_AUTH = "denied_auth"                   // server answered 401/403 for the resolved session
        /** Offline completion follow-up (Owner decision 11): no connectivity — a server download cannot start. */
        const val DENIED_OFFLINE = "denied_offline"             // the honest fast-fail before any network attempt
        const val QUEUED = "queued"                             // download enqueued on the executor
        const val DOWNLOADING = "downloading"                   // already in flight for this subject scope ("downloading:<pct>" when the stream reports one)
        const val READY = "ready"                               // stored, server-confirmed ACTIVE, expiry in the future
        const val ERROR = "error"                               // terminal engine failure ("error:<code>")

        // offlinePackageStatus(packageId) → (plus the codes above)
        const val ABSENT = "absent"
        /** W2 (revocation-confirm): the stored record is server-confirmed REVOKED. */
        const val REVOKED = "revoked"

        // openOfflineExam(packageId) →
        const val OPENING = "opening"                        // exam webview launch handed to the examLauncher seam
        const val DENIED_STALE = "denied_stale"              // stored manifest already expired at open time

        // removeOfflinePackage(packageId) →
        const val REMOVED = "removed"

        /**
         * W2 (revocation-confirm): removeOfflinePackage refused to delete — the
         * record holds UNSYNCED answers and needs the student's EXPLICIT
         * confirmation (removeOfflinePackageConfirmed) first.
         */
        const val CONFIRM_REQUIRED = "confirm_required"

        // onWebSessionEnded() (Phase P — via WebSessionEndApi / bridge method #19) →
        const val WIPED = "wiped"                     // no native session survived: the FULL offline wipe ran
        const val KEPT_NATIVE_SESSION = "kept_native_session" // a live native session owns its data; only the web binding + runtime state were dropped

        /** Empty JSON array — the safe `listOfflinePackages()` answer without a store binding. */
        const val EMPTY_LIST_JSON = "[]"

        /** Row cap for one listing (defensive; the W1 web side caps again at 500). */
        const val DEFAULT_PACKAGE_LIST_MAX = 200

        /** Bridge request payload bound (subject/exam UUIDs + web token + title fit comfortably). */
        const val MAX_REQUEST_JSON_CHARS = 8 * 1024

        /** Web session token bound — mirrors the bridge-level request cap. */
        const val MAX_ACCESS_TOKEN_CHARS = 8 * 1024

        /** Display-title bound (validated then ignored). */
        const val MAX_TITLE_CHARS = 256

        /** Package id bound (the W1 web contract accepts the same 256-char opaque cap). */
        const val MAX_PACKAGE_ID_CHARS = 256

        /** Canonical hyphenated UUID shape — blocks path tricks before UUID parsing. */
        val PACKAGE_ID_PATTERN: Regex =
            Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

        private const val ERROR_DOWNLOAD_FAILED = "download_failed"
        private const val ERROR_RATE_LIMITED = "rate_limited"
        private const val ERROR_NETWORK = "network"
        private const val ERROR_HTTP_PREFIX = "http_"

        /** F5 remediation (H3): the honest quota refusal code for package downloads. */
        private const val QUOTA = "quota"

        /**
         * F5 remediation (C1): the per-package reservation headroom taken before the
         * envelope download starts — the server's own package caps bound an envelope
         * (images ≤ 8 MiB inline + the question payload), so reserving a conservative
         * 128 MiB slice keeps concurrent package downloads from jointly overshooting
         * while never blocking a legitimate download.
         */
        private const val PACKAGE_RESERVATION_HEADROOM_BYTES: Long = 128L * 1024 * 1024
    }
}


/** Offline follow-up (reqs. 13 + 22): swaps a web access token for an access-only native session. */
fun interface NativeSessionExchange {
    /**
     * Returns the exchanged session, or null when the exchange is unavailable,
     * refused, or inside a backoff window — the caller falls back to the
     * raw-token ephemeral path.
     */
    fun exchange(webAccessToken: String, installationId: String): com.cms.student.security.OfflineSession?
}
