package com.cms.student

import android.app.Application
import android.os.Handler
import android.os.Looper
import com.cms.student.media.CacheIndex
import com.cms.student.media.CacheProgressBus
import com.cms.student.media.CacheQuota
import com.cms.student.media.ChunkedFileStore
import com.cms.student.media.ConnectivityNetworkAvailability
import com.cms.student.media.EncryptedChunkedFileStore
import com.cms.student.media.EncryptedMediaCachePersistence
import com.cms.student.media.EncryptedMediaFileStore
import com.cms.student.media.HttpsMediaContentTransport
import com.cms.student.media.MediaCacheService
import com.cms.student.media.MediaFileStore
import com.cms.student.media.NativeMediaOpener
import com.cms.student.bridge.AuthenticatedOfflineRuntimeFacade
import com.cms.student.bridge.HttpsCourseEpisodeDownloadFacade
import com.cms.student.bridge.OfflineCourseBridgeService
import com.cms.student.bridge.OfflinePackageBridgeService
import com.cms.student.bridge.WebSessionEndApi
import com.cms.student.bank.OfflinePracticePlayerActivity
import com.cms.student.security.AndroidKeystorePackageKeyProvider
import com.cms.student.security.AndroidOfflineBuildConfiguration
import com.cms.student.security.AuthenticatedOfflinePackageStatusApi
import com.cms.student.security.CachedOfflineRevocationStatusProvider
import com.cms.student.security.EncryptedOfflinePackageStore
import com.cms.student.security.EncryptedTrustedClockAnchorStore
import com.cms.student.security.HttpsOfflinePackageClient
import com.cms.student.security.OfflineKeystoreKeyManager
import com.cms.student.security.OfflineRuntimeCoordinator
import com.cms.student.security.OfflineSession
import com.cms.student.security.OfflineTransportException
import com.cms.student.security.OfflineTrustConfiguration
import com.cms.student.security.TrustedClock
import com.cms.student.security.TrustedOfflineVerifierFactory
import com.cms.student.session.EncryptedInstallationIdStore
import com.cms.student.session.EncryptedTokenStore
import com.cms.student.session.InstallationIdProvider
import com.cms.student.session.KeystoreTokenSeal
import com.cms.student.session.NativeSessionManager
import com.cms.student.session.StoredNativeSession
import com.cms.student.session.TokenSeal
import com.cms.student.session.TokenStore
import com.cms.student.security.IOfflinePackageStore
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executors

class CmsApplication : Application() {
    companion object {
        /**
         * Trusted offline (question packages) is BuildConfig-driven (Owner decision
         * 2026-11-23): the repo default is OFF, and a release pipeline enables it by
         * building with OFFLINE_TRUSTED_CLIENT_IMPLEMENTED=true plus the full public
         * configuration — gradle fails closed on incomplete combinations, and the
         * runtime reader throws as a backstop. No private key material ever enters
         * the repo or the APK.
         */
        const val offlineEnabled = BuildConfig.OFFLINE_TRUSTED_CLIENT_IMPLEMENTED
        /** Notices ring bound — the panel renders at most a handful. */
        const val MAX_ADMIN_REVOCATION_NOTICES = 20
    }

    private lateinit var installationId: String
    private var activeSession: OfflineSession? = null
    private var runtime: OfflineRuntimeCoordinator? = null
    /** Session-scope identity (Batch 1): stable UUID per install, encrypted at rest. */
    private val installationIdProvider by lazy { InstallationIdProvider(EncryptedInstallationIdStore(this)) }
    /** Batch 2: native login tokens (access + refresh) encrypted at rest, never plaintext, never logged. */
    private val tokenStore: TokenStore by lazy { EncryptedTokenStore(this) }
    // Offline follow-up (req. 14): an auth rejection (401/expired native session)
    // wipes the TOKENS only — the media cache (and every other offline store)
    // survives per the durable offline policy; only an explicit LOGOUT wipes it.
    private val sessionManager by lazy {
        NativeSessionManager(tokenStore) { cause ->
            if (cause == NativeSessionManager.TokensClearedCause.LOGGED_OUT) mediaCacheService.wipe()
        }
    }
    @Volatile private var sessionVerifiedThisProcess = false
    /**
     * D-PIN (debt closure, 2026-11-24): the SPKI pin set parsed ONCE for every
     * native HTTPS client (session/offline + media). Fail-closed at first use when
     * mandatory pinning is compiled in but the set is empty — the runtime backstop
     * behind the gradle release gate (see AndroidOfflineBuildConfiguration.enforcePins).
     */
    private val apiCertificatePins: Set<String> by lazy {
        AndroidOfflineBuildConfiguration.enforcePins(
            BuildConfig.OFFLINE_API_SPKI_PINS_MANDATORY,
            BuildConfig.OFFLINE_API_SPKI_PINS_BASE64
        )
    }
    private val apiClient: HttpsOfflinePackageClient? by lazy {
        AndroidOfflineBuildConfiguration
            .apiBaseUrl(BuildConfig.OFFLINE_API_BASE_URL, BuildConfig.API_BASE_URL)
            .takeIf(String::isNotBlank)?.let { baseUrl ->
            // F12 — every successful response of this client re-anchors the
            // trusted clock, so every offline expiry decision downstream uses
            // server-anchored time instead of the device wall clock.
            HttpsOfflinePackageClient(baseUrl, apiCertificatePins, trustedClock)
        }
    }

    /**
     * F12 — the single server-time-anchored clock for every offline expiry
     * decision. Anchored after every successful server response (see
     * [apiClient]); the anchor is persisted (encrypted) so a process restart
     * re-derives trusted time from the LAST server confirmation, and a device
     * clock that contradicts it beyond the ±301 s policy tolerance makes the
     * clock UNCERTAIN (fail closed) until the next server contact.
     */
    private val trustedClock: TrustedClock by lazy { TrustedClock(EncryptedTrustedClockAnchorStore(this)) }

    /** The trusted clock (server-anchored time source) behind the offline graph. */
    fun trustedClock(): TrustedClock = trustedClock

    /** Trusted 'now', or null when the clock is uncertain (F12) — callers must deny closed on null. */
    fun trustedNow(): Instant? = trustedClock.now()

    override fun onCreate() {
        super.onCreate()
        installationId = installationIdProvider.installationId()
        runtime = createRuntimeOrNull()
        // F5 remediation (audit H5): the startup orphan sweep — restore the
        // previous good object of any publish that died mid-window, drop the
        // staged garbage. Background thread: never file I/O on the main thread.
        java.util.concurrent.Executors.newSingleThreadExecutor().let { sweeper ->
            sweeper.execute {
                runCatching {
                    com.cms.student.media.OfflineStoreOrphanSweeper.sweepAtomicPublishDirectory(File(filesDir, "offline-envelopes"))
                    com.cms.student.media.OfflineStoreOrphanSweeper.sweepAtomicPublishDirectory(File(filesDir, "media-cache"))
                    com.cms.student.media.OfflineStoreOrphanSweeper.sweepChunkStoreRoot(File(filesDir, "media-chunks"))
                }
            }
            sweeper.shutdown() // review finding 16: one-shot — no idle thread for the process lifetime
        }
    }

    /** Establishes an authenticated in-memory session from the backend login contract. */
    @Throws(OfflineTransportException::class)
    fun loginStudent(phone: String, password: String, deviceName: String? = null): Boolean {
        val client = apiClient ?: return false
        val result = try {
            client.login(phone, password, installationId, deviceName)
        } catch (error: OfflineTransportException) {
            // Wrong credentials (401) must not leave a previous account's tokens behind.
            if (error.statusCode == 401) sessionManager.onAuthRejected()
            throw error
        }
        synchronized(nativeSessionLock) { // F7 (review finding 7): bump + persist atomically vs the wipe
            nativeSessionDeathGeneration++ // a fresh identity supersedes in-flight rotations
            sessionManager.onLoginSucceeded(
                StoredNativeSession(result.studentId, result.accessToken, result.refreshToken)
            )
        }
        sessionVerifiedThisProcess = true
        return bindAuthenticatedStudent(result.studentId, result.accessToken)
    }

    /** Login code must call this only after the backend returns an authenticated student access token. */
    fun bindAuthenticatedStudent(studentId: UUID, accessToken: String): Boolean {
        if (accessToken.isBlank()) return false
        activeSession = OfflineSession(studentId, accessToken, installationId)
        return true
    }

    /** Logout, password reset, or device revoke must remove the in-memory Offline authorisation context. */
    fun clearAuthenticatedStudent() {
        activeSession = null
        sessionVerifiedThisProcess = false
        sessionManager.onLoggedOut()
        wipeOfflineStoresForNativeSessionDeath()
    }

    /**
     * A 401 from any offline/API client means the stored tokens are dead — wipe the
     * TOKENS only. Offline follow-up (Owner decision, req. 14): a dead/expired
     * native session alone must NOT delete saved offline content or pending
     * answers — they stay usable per their own validity policy (stored entitlement
     * expiry, package expiresAt, trusted clock) until an explicit student-confirmed
     * logout or a server-confirmed administrator revocation. The student re-logs-in
     * (or re-exchanges) to renew NEW downloads/sync; the full wipe stays on the
     * logout/device-revoke path only.
     */
    fun onNativeAuthRejected() {
        activeSession = null
        sessionVerifiedThisProcess = false
        sessionManager.onAuthRejected()
    }

    /**
     * Phase P (containment): a NATIVE session death is a full offline wipe —
     * sessionManager (above) already wiped the media cache through its
     * onTokensCleared hook; here the question-package envelopes go too
     * ([EncryptedOfflinePackageStore.wipeAll]) along with the W2/W3 bridge
     * runtime state (download states, package-id map, the last web-student
     * binding), and Wave 5b-i adds the hosted-course chunk store: the course
     * bridge state resets and `media-chunks` is wiped wholesale. Nothing
     * offline outlives a dead native session.
     */
    private fun wipeOfflineStoresForNativeSessionDeath() = synchronized(nativeSessionLock) {
        nativeSessionDeathGeneration++
        offlinePackageBridgeService.reset()
        runCatching { offlinePackageStore.wipeAll() }
        lastWebStudentId = null
        offlineCourseBridgeService.reset()
        runCatching { courseChunkStore.deleteAll() }
        // Offline completion follow-up (Owner decision 10): the watermark identity
        // belongs to the logged-out student — never inheritable by the next account.
        runCatching { studentIdentityStore.clear() }
        // Offline audio players: the saved positions/bookmarks/rates belong to
        // the same logged-out student — never inheritable by the next account.
        runCatching { playbackState.wipeAll() }

// Offline question-bank: the per-student bank state (favorite marks +
        // accepted-answer acks) dies with the same session — never inheritable.
        runCatching { bankStateStore.wipeAll() }
    }

    /**
     * F7 remediation (audit H1): monotonically increasing native-session death
     * generation. Bumped by every full wipe ([wipeOfflineStoresForNativeSessionDeath])
     * and by a NEW login (a fresh identity supersedes any in-flight token rotation
     * of the previous account). In-flight refreshes capture it before the network
     * call and re-check after — a wipe mid-refresh must never be overwritten by
     * the dead account's rotated tokens.
     */
    @Volatile private var nativeSessionDeathGeneration = 0L

    /**
     * F7 remediation (review finding 7): the lock shared by the wipe and every
     * generation-guarded token PERSIST. The rotation's re-check-then-persist is
     * now ATOMIC against the wipe (the network refresh itself stays outside the
     * lock — only the verdict + persist critical section is covered).
     */
    private val nativeSessionLock = Any()

    // =====================================================================
    // W3 (UX 2A) — offline exam webview session graph
    // =====================================================================

    /**
     * Last student bound by a successful WEB-session package download — the
     * memory-only mirror of OfflinePackageBridgeService's binding (the service
     * reports every binding through its [OfflinePackageBridgeService]
     * onWebStudentBound seam). Never persisted; process death forgets it and the
     * next web-token download re-binds.
     */
    @Volatile
    var lastWebStudentId: UUID? = null
        private set

    // =====================================================================
    // Offline follow-up (Owner decisions, reqs. 13/17/22/25)
    // =====================================================================

    /** Safe per-type storage totals surfaced through the bridge (no paths, no tokens). */
    data class StorageSummary(
        val mediaBytes: Long,
        val episodeBytes: Long,
        val packageBytes: Long,
        val capBytes: Long
    )

    /**
     * Total offline-content bytes on this installation: library media + chunked
     * course episodes + stored question packages. Read-only aggregation, safe from
     * any thread; each store computes its own total (legacy packages count by
     * their real at-rest bytes — never faked as zero).
     */
    fun totalOfflineBytes(): Long = offlineStorageSummary().let {
        it.mediaBytes + it.episodeBytes + it.packageBytes
    }

    /** Per-type offline byte totals for the truthful storage summary surface. */
    fun offlineStorageSummary(): StorageSummary = StorageSummary(
        mediaBytes = runCatching { mediaCache().catalogEntries().sumOf { it.bytes } }.getOrDefault(0L),
        // Offline completion follow-up: episodes account by the SAME REAL
        // directory bytes the 10 GiB budget enforces (the previous meta-total
        // sum could drift from the enforced figure — never fake a summary).
        episodeBytes = courseChunkStoreDirectoryBytes(),
        packageBytes = runCatching { offlinePackageStore.totalBytes() }.getOrDefault(0L),
        capBytes = com.cms.student.media.CachePolicy.MAX_CACHE_BYTES
    )

    /** The bridge-facing JSON form of [offlineStorageSummary] (stable keys, numbers only). */
    fun offlineStorageSummaryJson(): String {
        val summary = offlineStorageSummary()
        return com.google.gson.Gson().toJson(
            linkedMapOf(
                "mediaBytes" to summary.mediaBytes,
                "episodeBytes" to summary.episodeBytes,
                "packageBytes" to summary.packageBytes,
                "capBytes" to summary.capBytes
            )
        )
    }

    /**
     * Offline follow-up (req. 17): recent server-confirmed ADMIN revocations —
     * bounded in-memory ring (the web panel reads them while the process lives;
     * process death forgets, which is correct: the deletion already happened).
     */
    private val adminRevocationNotices =
        java.util.concurrent.ConcurrentLinkedDeque<com.cms.student.security.AdminRevocationNotice>()

    /** The recent admin-revocation notices, newest first, bounded. */
    fun recentAdminRevocations(): List<com.cms.student.security.AdminRevocationNotice> =
        adminRevocationNotices.toList().takeLast(MAX_ADMIN_REVOCATION_NOTICES).asReversed()

    /** The native-session exchange seam (reqs. 13/22) with its backoff policy. */
    private val nativeSessionExchangePolicy = com.cms.student.session.NativeSessionExchangePolicy()
    private val nativeSessionExchangeLock = Any()

    /**
     * Offline follow-up (Owner decisions, reqs. 13 + 22): swaps a SHORT-LIVED web
     * access token for the ACCESS-ONLY 24-hour native session (POST
     * auth/native-exchange) and binds it in memory. Renewal policy: the session is
     * REUSED until it expires — never re-exchanged on every request; after a
     * failed exchange no further attempt for [NATIVE_EXCHANGE_BACKOFF_MS] (no retry
     * loop). The web token is used once server-side and never stored; the exchanged
     * access token is bound in memory only (process death re-exchanges on the next
     * web-token bridge call — the web layer re-authenticates then). An expired
     * session keeps saved offline content (req. 14) — it only gates new
     * downloads/online opens.
     */
    fun exchangeNativeSession(webAccessToken: String): com.cms.student.security.OfflineSession? {
        val client = apiClient ?: return null
        synchronized(nativeSessionExchangeLock) {
            if (!nativeSessionExchangePolicy.shouldAttempt()) return null
        }
        return try {
            val exchanged = client.exchangeNativeSession(webAccessToken, installationId)
            bindAuthenticatedStudent(exchanged.studentId, exchanged.accessToken)
            activeSession
        } catch (_: Exception) {
            // 401/expiry/network: honest null — the caller falls back to the
            // raw-token ephemeral path; the backoff window above throttles retries.
            null
        }
    }

    /**
     * The student binding the offline exam webview resolves: the native session
     * (in-memory or stored token pair), else the last web-bound student as a
     * TOKEN-LESS [OfflineSession] (empty accessToken). Opening and answering stay
     * fully offline with that binding; sync then fails honestly (auth-rejected —
     * the answers stay encrypted locally) because no usable token exists.
     */
    fun offlineExamSession(): OfflineSession? =
        activeSessionForMedia() ?: lastWebStudentId?.let { OfflineSession(it, "", installationId) }

    /**
     * W3 (UX 2A) — session + runtime pair the exam activity resolves ONCE: the
     * coordinator behind the runtime is the same graph the native fallback
     * (OfflineExamActivity) uses. Null (no session OR trusted-offline disabled)
     * maps to the runner's honest `denied_session` phase.
     */
    fun offlineExamRuntimeBinding(): OfflineExamRuntimeBinding? {
        val coordinator = runtime ?: return null
        val session = offlineExamSession() ?: return null
        return OfflineExamRuntimeBinding(AuthenticatedOfflineRuntime(coordinator, session), session)
    }

    /** The shared encrypted package store (subject resolution in the exam runner). */
    fun offlinePackageStoreForExams(): IOfflinePackageStore = offlinePackageStore

    // =====================================================================
    // Offline completion follow-up — published student identity + wipe impact
    // =====================================================================

    /** The encrypted name/student-number store the watermark renders (Owner decision 10). */
    private val studentIdentityStore by lazy { com.cms.student.session.StudentIdentityStore(this) }

    /**
     * The web page's identity publish for the native WATERMARK. Display-only
     * data, validated fail-closed (malformed/oversized → false, nothing stored).
     */
    fun publishStudentIdentity(rawJson: String?): Boolean {
        val identity = com.cms.student.bridge.OfflineOpenDecisions.StudentIdentity.fromJson(rawJson) ?: return false
        studentIdentityStore.save(identity)
        return true
    }

    /** The published identity (null → the native surfaces render no watermark). */
    fun nativeStudentIdentity(): com.cms.student.bridge.OfflineOpenDecisions.StudentIdentity? = studentIdentityStore.load()

    /**
     * Owner decision 9 — the counted offline losses a native logout would cause,
     * feeding the mandatory confirmation dialog. Pure counts, no store reads on
     * the UI thread beyond the bounded listings below.
     */
    fun offlineWipeImpact(): com.cms.student.bridge.OfflineOpenDecisions.WipeImpactCounts {
        val session = offlineExamSession()
        val packages = session?.let {
            runCatching { offlinePackageStore.listAll(it.studentId, it.installationId) }.getOrDefault(emptyList())
        } ?: emptyList()
        val pendingAnswers = packages.sumOf { stored ->
            runCatching { offlinePackageStore.pendingAnswers(stored.envelope.manifest.packageId, session!!.studentId, session.installationId) }
                .getOrDefault(emptyList()).size
        }
        return com.cms.student.bridge.OfflineOpenDecisions.WipeImpactCounts(
            savedPackages = packages.size,
            pendingAnswers = pendingAnswers,
            cachedFiles = runCatching { mediaCache().catalogEntries().size }.getOrDefault(0),
            downloadedEpisodes = runCatching { courseChunkStore.listMetas().size }.getOrDefault(0)
        )
    }

    /**
     * Offline completion follow-up (Owner decision 12): the pure open decision for
     * a stored package — the exam WEBVIEW fallback button and the offline catalog
     * render exactly what this returns (open the NATIVE player / honest refusal).
     */
    fun storedPackageOpenDecision(packageId: UUID): com.cms.student.bridge.OfflineOpenDecisions.StoredPackageOpenFallback? {
        val session = offlineExamSession() ?: return null
        val stored = runCatching { offlinePackageStore.load(packageId, session.studentId, session.installationId) }.getOrNull()
            ?: return com.cms.student.bridge.OfflineOpenDecisions.StoredPackageOpenFallback.Refused(
                com.cms.student.bridge.OfflineOpenDecisions.StoredPackageOpenFallback.Reason.NO_SUBJECT_SCOPE
            )
        val now = trustedClock().now() ?: return null // uncertain clock → no verdict, never a guess
        return com.cms.student.bridge.OfflineOpenDecisions.openFallback(
            packageId,
            stored.lastConfirmedStatus,
            stored.envelope.manifest.expiresAt,
            stored.envelope.manifest.allowedSubjects,
            now
        )
    }

    /**
     * F3 — the stored manifest's contentVersion for the CURRENT native session, or
     * null when there is no session / no bound record / an unreadable store. Lets
     * the native fallback exam screen distinguish "this package uses a content
     * contract newer than this build" (honest unsupported-version message) from a
     * generic open rejection — the native twin of the runner's
     * `unsupported_version` deny code.
     */
    fun storedOfflinePackageContentVersion(packageId: UUID): Int? {
        val session = activeSession ?: return null
        return runCatching {
            offlinePackageStore.load(packageId, session.studentId, session.installationId)
                ?.envelope?.manifest?.contentVersion
        }.getOrNull()
    }


    /** Local encrypted read only — safe on the main thread; used to decide whether to attempt a restore. */
    fun hasStoredNativeSession(): Boolean = tokenStore.read() != null

    /**
     * Rehydrates the native session after process death (Batch 2). Must run off the
     * main thread. On success the caller can use [authenticatedOfflineRuntime] without
     * a fresh login; on auth rejection the store is wiped and the caller shows the
     * login screen again.
     */
    fun restoreNativeSession(): NativeSessionManager.RestoreResult {
        activeSession?.let { session ->
            // Already authenticated in this process (e.g. activity rotation) — no network needed.
            val stored = tokenStore.read()
                ?: return NativeSessionManager.RestoreResult.NoStoredSession
            return NativeSessionManager.RestoreResult.Restored(stored, sessionVerifiedThisProcess)
        }
        val client = apiClient ?: return NativeSessionManager.RestoreResult.NoStoredSession
        val result = sessionManager.restore { stored ->
            val rotated = client.refresh(stored.refreshToken, installationId)
            StoredNativeSession(stored.studentId, rotated.accessToken, rotated.refreshToken)
        }
        if (result is NativeSessionManager.RestoreResult.Restored) {
            sessionVerifiedThisProcess = result.verifiedByServer
            bindAuthenticatedStudent(result.session.studentId, result.session.accessToken)
        }
        if (result is NativeSessionManager.RestoreResult.AuthRejected) {
            // F7 remediation (audit M2): a server-REJECTED stored session is a
            // confirmed native-session death — the full Phase P containment wipe
            // runs (tokens + media already cleared by the manager's hook; the
            // question-package envelopes, the bridge runtime state and the
            // course-chunk store join them). Nothing offline outlives a dead
            // native session, including one that died while the process was gone.
            activeSession = null
            sessionVerifiedThisProcess = false
            wipeOfflineStoresForNativeSessionDeath()
        }
        return result
    }

    fun authenticatedOfflineRuntime(): AuthenticatedOfflineRuntime? {
        val coordinator = runtime ?: return null
        val session = activeSession ?: return null
        return AuthenticatedOfflineRuntime(coordinator, session)
    }

    fun installationId(): String = installationId

    /** Session identity provider for header injection (X-Installation-Id); not exposed to JS. */
    fun installationIdProvider(): InstallationIdProvider = installationIdProvider

    /**
     * D-JS-AUTH (debt closure, 2026-11-24): AndroidKeyStore-backed seal the bridge
     * uses for the student-web remember-me token blobs. Sealing tokens at rest is
     * the seal's ONLY purpose — never a token getter (D1 unchanged).
     */
    private val webViewTokenSeal: TokenSeal by lazy { KeystoreTokenSeal() }

    /** The bridge-facing token seal (window.CmsNative D-JS-AUTH methods). */
    fun webTokenSeal(): TokenSeal = webViewTokenSeal

    // =====================================================================
    // Batch 4 — encrypted media cache graph (files + index + quota + transport)
    // =====================================================================

    private val mediaExecutor by lazy { Executors.newSingleThreadExecutor() }
    private val mediaProgressBus by lazy { CacheProgressBus() }
    private val mediaFileStore: MediaFileStore by lazy { EncryptedMediaFileStore(this) }

    /**
     * ONE shared HTTPS media transport — the library cache AND the Wave 5b-i
     * course-episode adapter (same session provider, same pins, same base URL).
     */
    private val mediaTransport: HttpsMediaContentTransport by lazy {
        val baseApiUrl = AndroidOfflineBuildConfiguration.apiBaseUrl(BuildConfig.OFFLINE_API_BASE_URL, BuildConfig.API_BASE_URL)
        check(baseApiUrl.isNotBlank()) { "Media cache requires the HTTPS API base URL (BuildConfig validation guarantees one)" }
        HttpsMediaContentTransport(
            baseApiUrl,
            apiCertificatePins
        ) { activeSessionForMedia() }
    }

    /**
     * Offline completion follow-up: the SHARED connectivity probe — the media
     * cache and the package-bridge service consume the same ConnectivityManager
     * read (`denied_offline` semantics stay identical across surfaces).
     */
    private val networkAvailability by lazy { ConnectivityNetworkAvailability(this) }

    private val mediaCacheService: MediaCacheService by lazy {
        MediaCacheService(
            index = CacheIndex(EncryptedMediaCachePersistence(this)),
            fileStore = mediaFileStore,
            transport = mediaTransport,
            quota = CacheQuota(),
            progressBus = mediaProgressBus,
            executor = mediaExecutor,
            opener = NativeMediaOpener(this),
            networkAvailability = networkAvailability,
            clock = Instant::now,
            sessionProvider = ::activeSessionForMedia,
            sessionRefresher = ::rotateNativeSessionForMedia,
            onAuthDead = ::onNativeAuthRejected,
            // F5 (recon fix): the device's own free storage joins the 10 GiB budget.
            availableDiskBytes = { availableDeviceStorageBytes() },
            // F5 remediation (audit C1/H2): the shared cross-store reservation
            // ledger + the COMBINED on-disk usage of every offline store — the
            // media path now reserves before it writes and sees the other two
            // stores when it trims.
            sharedQuota = offlineSharedQuotaLedger,
            combinedUsedBytes = { offlineCombinedUsedBytes() }
        )
    }

    /** F5 (recon fix): real free-storage probe via StatFs on the app's files volume. */
    private fun availableDeviceStorageBytes(): Long = runCatching {
        val stats = android.os.StatFs(filesDir.absolutePath)
        stats.availableBlocksLong * stats.blockSizeLong
    }.getOrDefault(Long.MAX_VALUE)

    /** The bridge-facing cache API (window.CmsNative Batch-4 methods). */
    fun mediaCache(): MediaCacheService = mediaCacheService

    /** The encrypted object store, shared with the viewer activities. */
    fun mediaFileStore(): MediaFileStore = mediaFileStore

    // =====================================================================
    // Wave 5b-i — hosted course-episode chunked AV bridge graph
    // =====================================================================

    /** Encrypted CHUNKED store for hosted course episodes (Phase Q: 4 MiB chunks). */
    private val courseChunkStore: ChunkedFileStore by lazy { EncryptedChunkedFileStore(this) }

    /** Dedicated single-thread executor for course-episode downloads (never the media/package executors). */
    private val courseExecutor by lazy { Executors.newSingleThreadExecutor() }

    private val offlineCourseBridgeService: OfflineCourseBridgeService by lazy {
        OfflineCourseBridgeService(
            // Pure JVM adapter over the SHARED media transport's course-episode
            // overload — the sink callback is bridged into the ChunkWriter so
            // no complete clear media file ever exists on disk.
            transport = HttpsCourseEpisodeDownloadFacade(mediaTransport),
            chunkStore = courseChunkStore,
            sessionProvider = ::activeSessionForMedia,
            installationId = { installationId },
            executor = courseExecutor,
            clock = Instant::now,
            // F5 (recon fix): the HONEST combined cap counts EVERY offline store
            // — library cache bytes + course-episode chunks + question-package
            // envelopes (including their temporary replacement files) — against
            // the owner-approved 10 GiB CachePolicy.MAX_CACHE_BYTES budget.
            // F5 remediation (H1): the HONEST combined cap counts EVERY offline
            // store's REAL on-disk bytes — library cache ciphertext + index,
            // course-episode chunks (incl. staging/aside) and question-package
            // envelopes (incl. tmp leftovers) — each store exactly ONCE against
            // the owner-approved 10 GiB CachePolicy.MAX_CACHE_BYTES budget (the
            // media index plaintext sum was replaced by the real directory walk;
            // the old course trim double-counted chunks on top of it).
            mediaBytesUsed = { offlineCombinedUsedBytes() },
            // F5 remediation (H4): the disk floor gate for episode downloads.
            availableDiskBytes = { availableDeviceStorageBytes() },
            // F5 remediation (C1): the shared cross-store reservation ledger.
            sharedQuota = offlineSharedQuotaLedger,
            // W5b-ii (F1 recon fix): the chunked player activity launches on the
            // MAIN thread (FLAG_SECURE OfflineCoursePlayerActivity; its
            // in-process MediaDataSource over the encrypted chunks lives inside
            // that activity and dies with it).
            playerLauncher = { episodeId ->
                Handler(Looper.getMainLooper()).post {
                    runCatching {
                        startActivity(OfflineCoursePlayerActivity.intent(this, episodeId))
                    }
                }
            }
        )
    }

    /** The bridge-facing hosted-course surface (window.CmsNative Wave 5b-i methods). */
    fun offlineCourseBridge(): OfflineCourseBridgeService = offlineCourseBridgeService

    /** The encrypted chunked episode store — shared by the bridge service and the W5b-ii player. */
    fun courseEpisodeStore(): com.cms.student.media.ChunkedFileStore = courseChunkStore

    // =====================================================================
    // F5 (recon fix) — shared 10 GiB budget accounting: every offline store's
    // on-disk bytes count against CachePolicy.MAX_CACHE_BYTES, including
    // indexes, metadata and temporary replacement files.
    // =====================================================================

    /** Bytes used by the encrypted offline package envelopes (incl. tmp leftovers + records). */
    private fun offlinePackageStoreDirectoryBytes(): Long = directorySize(File(filesDir, "offline-envelopes"))

    /** Bytes used by the encrypted course-episode chunks (incl. staging + aside leftovers). */
    private fun courseChunkStoreDirectoryBytes(): Long = directorySize(File(filesDir, "media-chunks"))

    /** F5 remediation (M2): bytes used by the library media cache (ciphertext + index; staged .tmp is ledger-reserved). */
    private fun mediaCacheDirectoryBytes(): Long = directorySize(File(filesDir, "media-cache"))

    /**
     * F5 remediation (C1/H1/H2/M2 + review findings 4/5): the COMBINED on-disk
     * usage of every offline store, each counted exactly once by REAL directory
     * bytes — media cache + course chunks + package envelopes (ciphertext,
     * indexes, metas). STAGED bytes are deliberately EXCLUDED: an in-flight
     * transfer's .tmp / .tmp-<id> staging files and transient .aside copies are
     * accounted by the SharedQuotaLedger's RESERVATIONS instead (counting both
     * would double-count every in-flight byte and refuse downloads at ~half the
     * owner-approved budget). A short TTL cache bounds the walk cost: the ledger
     * consults usage on every growth check (every 1 MiB of a transfer), and an
     * uncached three-tree walk under the ledger lock would serialize all three
     * store executors on a low-end device; with the cache the lock section is
     * arithmetic-only and the walk re-runs at most every 2 seconds.
     */
    private val combinedUsageCache = CombinedUsageCache()

    private fun offlineCombinedUsedBytes(): Long = combinedUsageCache.get {
        mediaCacheDirectoryBytes() + courseChunkStoreDirectoryBytes() + offlinePackageStoreDirectoryBytes()
    }

    /** TTL-cached, staging-aware directory walk (review findings 4/5). */
    private class CombinedUsageCache(
        private val ttlNanos: Long = 2_000_000_000L, // 2 s
        private val clockNanos: () -> Long = System::nanoTime,
    ) {
        @Volatile private var cachedAtNanos = Long.MIN_VALUE
        @Volatile private var cachedBytes = 0L
        fun get(recompute: () -> Long): Long {
            val now = clockNanos()
            val stamp = cachedAtNanos
            if (stamp != Long.MIN_VALUE && now - stamp in 0..ttlNanos) return cachedBytes
            val fresh = recompute()
            cachedBytes = fresh
            cachedAtNanos = now
            return fresh
        }
    }

    /**
     * F5 remediation (audit C1): the ONE shared cross-store quota reservation
     * ledger — media, course-episode and package downloads all reserve through
     * it before they write, so three concurrent transfers (three executors) can
     * never jointly overshoot the 10 GiB budget or the disk floor.
     */
    private val offlineSharedQuotaLedger by lazy {
        com.cms.student.media.SharedQuotaLedger(
            usedBytes = { offlineCombinedUsedBytes() },
            availableDiskBytes = { availableDeviceStorageBytes() },
        )
    }

    private fun directorySize(root: File): Long = runCatching {
        root.walkBottomUp()
            .filter { it.isFile && !isStagingArtifact(it.name) }
            .sumOf { it.length() }
    }.getOrDefault(0L)

    /** Review finding 4: staged/aside bytes are ledger territory — never walk-count them. */
    private fun isStagingArtifact(name: String): Boolean =
        name.endsWith(KeystoreTmpArtifact.TMP_SUFFIX) ||
            name.endsWith(KeystoreTmpArtifact.ASIDE_SUFFIX) ||
            name.startsWith(".tmp-") ||
            name.startsWith(".aside-")

    /** The engine's staging suffixes, reachable without the security package's internals. */
    private object KeystoreTmpArtifact {
        const val TMP_SUFFIX = ".tmp"
        const val ASIDE_SUFFIX = ".aside"
    }

    /** Native session for media downloads: the in-memory session, else the stored pair. */
    private fun activeSessionForMedia(): OfflineSession? {
        activeSession?.let { return it }
        val stored = tokenStore.read() ?: return null
        return OfflineSession(stored.studentId, stored.accessToken, installationId)
    }

    /** Rotates the stored pair once when a media download 401s; a rejected refresh wipes the session. */
    private fun rotateNativeSessionForMedia(): OfflineSession? {
        val client = apiClient ?: return null
        val stored = tokenStore.read() ?: return null
        // F7 remediation (audit H1 — the token-resurrection race): capture the
        // session-death generation BEFORE the network refresh. A logout/account
        // switch landing MID-REFRESH wipes the stores and bumps the generation;
        // persisting the rotated tokens and rebinding the session AFTER that
        // would resurrect account A after a process restart. The re-check below
        // refuses exactly that.
        val generationAtRefreshStart = nativeSessionDeathGeneration
        return try {
            val rotated = client.refresh(stored.refreshToken, installationId)
            // Review finding 7: re-check + persist ATOMICALLY against the wipe —
            // a wipe landing in the (previously unprotected) check→persist gap
            // could still resurrect account A's tokens. The lock closes it.
            synchronized(nativeSessionLock) {
                if (nativeSessionDeathGeneration != generationAtRefreshStart) {
                    // The session this rotation belongs to died mid-refresh: do NOT
                    // persist the rotated tokens, do NOT rebind — the wipe stands.
                    return null
                }
                val next = StoredNativeSession(stored.studentId, rotated.accessToken, rotated.refreshToken)
                sessionManager.onLoginSucceeded(next)
                bindAuthenticatedStudent(next.studentId, next.accessToken)
                activeSession
            }
        } catch (error: OfflineTransportException) {
            if (error.statusCode == 401) onNativeAuthRejected()
            null
        }
    }

    private fun createRuntimeOrNull(): OfflineRuntimeCoordinator? {
        val configuration = AndroidOfflineBuildConfiguration.trustConfiguration(
            enabled = BuildConfig.OFFLINE_TRUSTED_CLIENT_IMPLEMENTED,
            offlineApiBaseUrl = BuildConfig.OFFLINE_API_BASE_URL,
            fallbackApiBaseUrl = BuildConfig.API_BASE_URL,
            manifestSigningPublicKeySpkiBase64 = BuildConfig.OFFLINE_MANIFEST_SIGNING_PUBLIC_KEY_SPKI_BASE64,
            keystoreAlias = BuildConfig.OFFLINE_KEYSTORE_ALIAS
        )
        if (!configuration.offlineEnabled) return null
        val cache = CachedOfflineRevocationStatusProvider()
        val verifier = TrustedOfflineVerifierFactory.create(configuration, cache) ?: return null
        val client = apiClient ?: return null
        val alias = configuration.keystoreAlias
        return OfflineRuntimeCoordinator(
            trustConfiguration = configuration,
            verifier = verifier,
            packageClient = client,
            syncClient = client,
            packageStore = offlinePackageStore,
            revocationCache = cache,
            revocationRefresher = com.cms.student.security.OfflineRevocationRefresher(
                AuthenticatedOfflinePackageStatusApi(client) { activeSession },
                cache
            ),
            trustedClock = trustedClock,
            publicKeyProvider = { OfflineKeystoreKeyManager.getOrCreatePublicKeySpki(alias) },
            // Offline follow-up (req. 17): server-confirmed ADMIN revocations — the
            // coordinator deleted the package AND its pending answers immediately;
            // the notice ring feeds the bridge surface the web panel reads.
            onAdminRevocation = { notice ->
                adminRevocationNotices.addLast(notice)
                while (adminRevocationNotices.size > MAX_ADMIN_REVOCATION_NOTICES) {
                    adminRevocationNotices.pollFirst()
                }
            }
        )
    }

    // =====================================================================
    // W2 (UX 3C) — offline question packages bridge graph
    // =====================================================================

    /**
     * ONE shared encrypted envelope store — the runtime AND the packages bridge
     * read the same bytes. F12 remediation (M1): its answer-capture expiry gate
     * consumes TRUSTED time (an uncertain clock denies capture, fail closed).
     */
    private val offlinePackageStore by lazy { EncryptedOfflinePackageStore(this) { trustedClock().now() } }

    /** Dedicated single-thread executor for package downloads (never the media executor). */
    private val packageExecutor by lazy { Executors.newSingleThreadExecutor() }

    private val offlinePackageBridgeService: OfflinePackageBridgeService by lazy {
        OfflinePackageBridgeService(
            // Null runtime (BuildConfig OFF) → the whole packages surface fails closed.
            runtime = {
                runtime?.let { coordinator ->
                    // Offline completion follow-up: the facade overrides the
                    // progress-aware acquisition so the bridge state streams the
                    // coordinator's truthful percent (no fake numbers — no
                    // Content-Length means no percent callbacks at all).
                    object : AuthenticatedOfflineRuntimeFacade {
                        override fun download(session: OfflineSession, subjectId: UUID?, examId: UUID?): UUID? =
                            coordinator.download(session, subjectId, examId)

                        override fun downloadWithProgress(session: OfflineSession, subjectId: UUID?, examId: UUID?, onProgress: (Int) -> Unit): UUID? =
                            coordinator.download(session, subjectId, examId, onProgress)

                        override fun downloadPractice(session: OfflineSession, subjectId: UUID, onProgress: (Int) -> Unit): UUID? =
                            coordinator.downloadPractice(session, subjectId, onProgress)
                    }
                }
            },
            packageStore = offlinePackageStore,
            sessionProvider = ::activeSessionForMedia,
            installationId = { installationId },
            executor = packageExecutor,
            // F12 remediation (audit M2 + review finding 1): the packages
            // bridge's expiry decisions (READY / DENIED_STALE / the store fast
            // path) consume TRUSTED time. An uncertain clock maps to a FAR-FUTURE
            // instant so every `expiresAt.isAfter(clock())` answers FALSE — the
            // honest fail-CLOSED (not ready / denied-stale). (The epoch was the
            // inverted choice: every real expiry is after 1970, which failed
            // OPEN and presented expired packages as ready.) The final open
            // remains trusted-gated downstream in the coordinator.
            clock = { trustedClock().now() ?: Instant.MAX },
            // W3 (UX 2A): mirror the service's web-student binding into the
            // application so the exam webview can resolve a token-less session.
            onWebStudentBound = { lastWebStudentId = it },
            // W3 (UX 2A): the panel's «بدء الامتحان» launches the hardened exam
            // webview — posted to the MAIN thread because openOfflineExam runs on
            // the shell WebView's JavaBridge thread; NEW_TASK because this is an
            // Application-context start (see OfflineExamWebActivity.intent).
            examLauncher = { packageId ->
                Handler(Looper.getMainLooper()).post {
                    runCatching {
                        startActivity(OfflineExamWebActivity.intent(this, UUID.fromString(packageId)))
                    }
                }
            },
            // contentVersion 3 is training-bank content, never an official exam.
            practiceLauncher = { packageId, subjectId ->
                Handler(Looper.getMainLooper()).post {
                    runCatching {
                        startActivity(OfflinePracticePlayerActivity.intent(this, UUID.fromString(packageId), UUID.fromString(subjectId)))
                    }
                }
            },
            // Phase P (containment): a web-session end with NO surviving native
            // session is a full wipe — this seam lets the bridge service order the
            // media cache wipe in the same instant (the cache is installation-scoped,
            // so it is wiped from the application graph, not from inside the service).
            // Wave 5b-i: the hosted-course chunk store joins the full wipe (state
            // reset + wholesale media-chunks deletion).
            onFullWipe = {
                mediaCacheService.wipe()
                offlineCourseBridgeService.reset()
                runCatching { courseChunkStore.deleteAll() }
                // Phase P full wipe (web session ended, no native session survived):
                // the web student's identity publish dies with its session too.
                runCatching { studentIdentityStore.clear() }
                // Offline audio players: playback state joins the same Phase-P
                // full wipe (the media cache dies in the same seam).
                runCatching { playbackState.wipeAll() }

// Offline question-bank: the per-student bank state joins the same
                // Phase-P full wipe (no native session survived to own it).
                runCatching { bankStateStore.wipeAll() }
            },
            // F5 remediation (audit H3/C1): package downloads join the 10 GiB
            // combined budget — disk-floor + combined-usage pre-gate, the shared
            // reservation ledger, and the post-persist footprint check.
            combinedUsedBytes = { offlineCombinedUsedBytes() },
            // Offline follow-up (reqs. 13 + 22): when no native session is bound, a
            // web access token riding a package download is EXCHANGED server-side
            // for the access-only 24-hour native session (60 s backoff window,
            // no retry loop); null keeps the raw-token ephemeral fallback.
            nativeSessionExchange = { webToken, _ ->
                exchangeNativeSession(webToken)
            },
            // Offline follow-up (req. 17): the recent server-confirmed ADMIN
            // revocation notices (package + pending answers already deleted).
            adminRevocationNotices = { recentAdminRevocations() },
            availableDiskBytes = { availableDeviceStorageBytes() },
            // Offline completion follow-up (Owner decision 11): the same
            // connectivity probe the media cache uses — offline devices fail NEW
            // package downloads fast with `denied_offline` instead of a doomed
            // network attempt.
            networkAvailable = { networkAvailability() },
            sharedQuota = offlineSharedQuotaLedger
        )
    }

    /** The bridge-facing offline packages surface (window.CmsNative W2 methods). */
    fun offlinePackageBridge(): OfflinePackageBridgeService = offlinePackageBridgeService

    /**
     * Offline audio players — the shared playback-state store (positions,
     * rates, A-B points, bookmark labels ONLY — no content, no tokens) and
     * the best-effort remote sync seam (progress + bookmarks through the
     * media endpoints when online; the store stays the UI's source of truth).
     */
    private val playbackState by lazy {
        com.cms.student.media.playback.PlaybackStateStore(java.io.File(filesDir, "media-playback-state"))
    }

    /**
     * The playback WORK executor — a PROCESS-lifetime single thread (not the
     * owning activity's): a last persistAt/push that races the activity's
     * onDestroy must never be rejected by a pool that is shutting down (the
     * API-29 CI failure taught exactly this). Activity-scoped executors keep
     * only the decrypt/prepare work.
     */
    private val playbackWorkExecutor by lazy { java.util.concurrent.Executors.newSingleThreadExecutor() }

    fun playbackExecutor(): java.util.concurrent.Executor = playbackWorkExecutor

    fun playbackStateStore(): com.cms.student.media.playback.PlaybackStateStore = playbackState

    fun playbackRemoteSync(executor: java.util.concurrent.Executor): com.cms.student.media.playback.HttpsPlaybackRemoteSync =
        com.cms.student.media.playback.HttpsPlaybackRemoteSync(this, executor)

    /** The offline players' shared HTTPS client (progress + bookmarks + entitlement issue). */
    fun offlineApiClient(): HttpsOfflinePackageClient? = apiClient

    /** The shared connectivity probe (honest online/offline sync decisions). */
    fun networkOnline(): Boolean = networkAvailability()

    /**
     * Offline question-bank — the app-graph seams the native bank consumes:
     * the per-student bank state store (favorites + accepted-answer acks),
     * the shared HTTPS offline client (favorites sync + entitlement issue),
     * and the shared connectivity probe (honest online/offline UI states).
     */
    fun bankStateStore(): com.cms.student.bank.OfflineBankStateStore = bankStateStore

    private val bankStateStore by lazy { com.cms.student.bank.OfflineBankStateStore(this) }

    /**
     * The app-singleton bank repository (favorites + accepted-answer acks live
     * in its in-process state cache, so the bank and question screens share
     * one honest view). All heavy work rides its single background executor.
     */
    fun bankRepository(): com.cms.student.bank.OfflineBankRepository = bankRepository

    fun practiceRepository(): com.cms.student.bank.OfflinePracticeRepository = practiceRepository

    private val bankRepository by lazy { com.cms.student.bank.OfflineBankRepository(this) }
    private val practiceRepository by lazy { com.cms.student.bank.OfflinePracticeRepository(this) }

    /**
     * Phase P (containment) — the WebSessionEndApi the shell bridge delegates
     * `notifyWebSessionEnded()` to: the full wipe policy for a dead WEB session
     * (see [OfflinePackageBridgeService.onWebSessionEnded]).
     */
    fun webSessionEndApi(): WebSessionEndApi = WebSessionEndApi { offlinePackageBridgeService.onWebSessionEnded() }
}

/** Session-bound facade used by Activities and ViewModels; raw JWT is never exposed after binding. */
class AuthenticatedOfflineRuntime internal constructor(
    private val coordinator: OfflineRuntimeCoordinator,
    private val session: OfflineSession
) {
    fun download(subjectId: UUID, examId: UUID? = null): UUID? = coordinator.download(session, subjectId, examId)

    /**
     * contentVersion 3 — the offline PRACTICE package download (subject-only;
     * the answers of a practice package MUST sync through the practice-history
     * endpoint — see [com.cms.student.bank.OfflinePracticeRepository]).
     */
    fun downloadPractice(subjectId: UUID, onProgress: (Int) -> Unit = { }): UUID? =
        coordinator.downloadPractice(session, subjectId, onProgress)
    fun openOnline(packageId: UUID, subjectId: UUID) = coordinator.openOnline(session, packageId, subjectId)
    fun continueOffline(packageId: UUID, subjectId: UUID) = coordinator.continueOffline(session, packageId, subjectId)
    fun captureAnswer(packageId: UUID, questionId: UUID, selectedOptionId: UUID, durationSeconds: Int) =
        coordinator.captureAnswer(session, packageId, questionId, selectedOptionId, durationSeconds)

    /**
     * F4 — the structured per-type capture (single option / option SET / matching
     * pairs / essay). W1a — [orderedOptionIds] is the Ordering shape: the option
     * ids in THE STUDENT'S ORDER (sequence semantics, preserved verbatim).
     */
    fun captureStructuredAnswer(
        packageId: UUID,
        questionId: UUID,
        durationSeconds: Int,
        singleOptionId: UUID? = null,
        selectedOptionIds: List<UUID>? = null,
        matchingPairs: List<com.cms.student.security.OfflineAnswerPair>? = null,
        essayText: String? = null,
        orderedOptionIds: List<UUID>? = null
    ) = coordinator.captureStructuredAnswer(
        session, packageId, questionId, durationSeconds,
        singleOptionId = singleOptionId,
        selectedOptionIds = selectedOptionIds,
        matchingPairs = matchingPairs,
        essayText = essayText,
        orderedOptionIds = orderedOptionIds
    )
    fun pendingAnswers(packageId: UUID) = coordinator.pendingAnswers(session, packageId)
    fun sync(packageId: UUID, examSessionId: UUID? = null) = coordinator.sync(session, packageId, examSessionId)

    /**
     * contentVersion 3 — the offline PRACTICE sync (practice-history records
     * only; never the legacy exam sync path). Null = honest no-op (no pending
     * answers, uncertain clock, or transport failure — nothing was claimed).
     */
    fun syncPractice(packageId: UUID) = coordinator.syncPractice(session, packageId)
    fun refreshStatus(packageId: UUID) = coordinator.refreshStatus(session, packageId)

    /**
     * The bound student's id ONLY — the session's raw JWT stays private
     * (D1 unchanged); the offline question-bank consumes this for its
     * per-student state scoping.
     */
    fun studentId(): UUID = session.studentId

    /** The session the practice download client authenticates against (never its tokens). */
    fun session(): com.cms.student.security.OfflineSession = session
}

/** W3 (UX 2A) — the exam activity's one-shot resolution: runtime + its session binding. */
data class OfflineExamRuntimeBinding(
    val runtime: AuthenticatedOfflineRuntime,
    val session: OfflineSession
)
