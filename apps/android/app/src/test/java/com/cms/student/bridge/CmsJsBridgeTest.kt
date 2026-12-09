package com.cms.student.bridge

import android.webkit.JavascriptInterface
import com.cms.student.media.CachePolicy
import com.cms.student.media.CacheStatus
import com.cms.student.media.MediaKind
import com.cms.student.session.TokenSeal
import com.cms.student.shell.ShellUrlPolicy
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Batch 3 + Batch 4 + W2 (UX 3C) + Phase P + Wave 5b-i JVM tests for [CmsJsBridge]
 * — pure logic, no Robolectric (the project does not use it). The current-URL
 * provider is a fake lambda standing in for `webView.url`, exactly like the
 * wiring in ShellActivity; the cache + packages + courses + web-session-end
 * APIs are fakes recording calls.
 */
class CmsJsBridgeTest {

    private val policy = ShellUrlPolicy.fromBaseUrl("https://app.cms.example.com")
        ?: error("fixture base URL must be usable")
    private val installationId = UUID.randomUUID().toString()
    private val appVersion = "0.1.0"
    private val packageId = "55555555-5555-5555-5555-555555555555"
    private val episodeId = "66666666-6666-4666-8666-666666666666"

    private val cacheCalls = mutableListOf<String>()
    private val fakeCacheApi = object : CmsNativeCacheApi {
        /** Mirrors the service contract: shape-validated ids, lenient hints, stable codes. */
        private fun validId(contentId: String): String? {
            val trimmed = contentId.trim()
            if (trimmed.isBlank() || trimmed.length > CachePolicy.MAX_INPUT_LENGTH) return null
            return if (CachePolicy.CONTENT_ID_PATTERN.matches(trimmed)) trimmed else null
        }

        override fun listCached(): String = "[]"
        override fun ensureLocal(contentId: String, type: String?, hintsJson: String?): String {
            val id = validId(contentId) ?: return CacheStatus.INVALID_ARGS
            if (MediaKind.fromWireName(type) == null) return CacheStatus.UNSUPPORTED_TYPE
            cacheCalls.add("ensureLocal:$id:$type:$hintsJson")
            return CacheStatus.READY
        }
        override fun openLocal(contentId: String): String {
            val id = validId(contentId) ?: return CacheStatus.INVALID_ARGS
            cacheCalls.add("openLocal:$id")
            return CacheStatus.OPENED
        }
        override fun cacheStatus(contentId: String): String =
            if (validId(contentId) == null) CacheStatus.INVALID_ARGS else CacheStatus.READY
        override fun cancelDownload(contentId: String): String =
            if (validId(contentId) == null) CacheStatus.INVALID_ARGS else CacheStatus.CANCELED
        override fun removeCached(contentId: String): String =
            if (validId(contentId) == null) CacheStatus.INVALID_ARGS else CacheStatus.REMOVED
        override fun clearCache(): String = CacheStatus.CLEARED
    }

    /** D-JS-AUTH fakes: identity-style seal for round trips, plus failing/throwing variants. */
    private val sealCalls = mutableListOf<String>()
    private val fakeSeal = object : TokenSeal {
        override fun seal(plaintext: String): String? {
            sealCalls.add("seal:$plaintext")
            return "v1:$plaintext"
        }
        override fun unseal(sealed: String): String? {
            sealCalls.add("unseal:$sealed")
            return sealed.removePrefix("v1:").takeIf { sealed.startsWith("v1:") }
        }
    }
    private val failingSeal = object : TokenSeal {
        override fun seal(plaintext: String): String? = null
        override fun unseal(sealed: String): String? = null
    }
    private val throwingSeal = object : TokenSeal {
        override fun seal(plaintext: String): String? = error("boom")
        override fun unseal(sealed: String): String? = error("boom")
    }

    /** W2 (UX 3C) fake packages surface — records calls, answers canned codes. */
    private val packageCalls = mutableListOf<String>()
    private val fakePackageApi = object : OfflinePackageBridgeSurface {
        override fun listOfflinePackages(): String = "[]"
        override fun downloadOfflinePackage(requestJson: String?): String {
            packageCalls.add("download:$requestJson")
            return OfflinePackageBridgeService.QUEUED
        }
        override fun offlinePackageRequestStatus(requestJson: String?): String {
            packageCalls.add("requestStatus:$requestJson")
            return OfflinePackageBridgeService.ABSENT
        }
        override fun offlinePackageStatus(packageId: String?): String {
            packageCalls.add("status:$packageId")
            return OfflinePackageBridgeService.READY
        }
        override fun removeOfflinePackage(packageId: String?): String {
            packageCalls.add("remove:$packageId")
            return OfflinePackageBridgeService.CONFIRM_REQUIRED
        }
        override fun removeOfflinePackageConfirmed(packageId: String?): String {
            packageCalls.add("remove-confirmed:$packageId")
            return OfflinePackageBridgeService.REMOVED
        }
        override fun openOfflineExam(packageId: String?): String {
            packageCalls.add("open:$packageId")
            return OfflinePackageBridgeService.OPENING
        }
        override fun listOfflineAdminRevocations(): String {
            packageCalls.add("revocations")
            return "[]"
        }
    }

    /** Wave 5b-i fake courses surface — records calls, answers canned codes. */
    private val courseCalls = mutableListOf<String>()
    private val fakeCourseApi = object : OfflineCourseBridgeSurface {
        override fun listOfflineCourseEpisodes(): String = "[]"
        override fun ensureCourseEpisodeLocal(episodeJson: String?): String {
            courseCalls.add("ensure:$episodeJson")
            return OfflineCourseBridgeService.QUEUED
        }
        override fun courseEpisodeStatus(episodeId: String?): String {
            courseCalls.add("status:$episodeId")
            return OfflineCourseBridgeService.READY
        }
        override fun removeOfflineCourseEpisode(episodeId: String?): String {
            courseCalls.add("remove:$episodeId")
            return OfflineCourseBridgeService.REMOVED
        }
        override fun openOfflineCourseEpisode(episodeId: String?): String {
            courseCalls.add("open:$episodeId")
            return "${OfflineCourseBridgeService.ERROR}:player_launch_failed"
        }
    }

    /** Phase P fake — counts calls, answers a canned wipe code. */
    private var webSessionEndCalls = 0
    private val fakeWebSessionEnd = WebSessionEndApi {
        webSessionEndCalls++
        OfflinePackageBridgeService.WIPED
    }

    private fun bridge(
        cacheApi: CmsNativeCacheApi = fakeCacheApi,
        packageApi: OfflinePackageBridgeSurface = fakePackageApi,
        courseApi: OfflineCourseBridgeSurface = fakeCourseApi,
        tokenSeal: TokenSeal = fakeSeal,
        webSessionEnd: WebSessionEndApi = fakeWebSessionEnd,
        studentIdentityPublisher: (String?) -> Boolean = { false },
        currentUrl: () -> String?
    ): CmsJsBridge =
        CmsJsBridge(
            urlPolicy = policy,
            currentUrl = currentUrl,
            installationId = { installationId },
            appVersion = { appVersion },
            cacheApi = cacheApi,
            packageApi = packageApi,
            courseApi = courseApi,
            tokenSeal = tokenSeal,
            webSessionEnd = webSessionEnd,
            studentIdentityPublisher = studentIdentityPublisher
        )

    @Test
    fun `shell detection platform and version are returned on the allowlisted origin`() {
        val bridge = bridge { "https://app.cms.example.com/dashboard" }
        assertTrue(bridge.hasNativeShell())
        assertEquals("android", bridge.getPlatform())
        assertEquals(appVersion, bridge.getAppVersion())
    }

    @Test
    fun `installation id is returned non blank and uuid shaped on the allowlisted origin`() {
        val bridge = bridge { "https://app.cms.example.com/" }
        val id = bridge.getInstallationId()
        assertTrue(id.isNotBlank())
        assertEquals(installationId, id)
        // InstallationIdProvider generates a UUID v4; the value must stay UUID-shaped
        // so downstream header consumers can rely on the format.
        assertTrue(
            id.matches(Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"))
        )
    }

    @Test
    fun `every method returns safe defaults when the current origin is not allowlisted`() {
        val deniedUrls = listOf(
            "https://evil.example.com/dashboard",
            "https://app.cms.example.com.evil.com/",
            "http://app.cms.example.com/dashboard",
            "https://app.cms.example.com:8443/dashboard",
            "file:///etc/passwd",
            "",
            null
        )
        deniedUrls.forEach { url ->
            val bridge = bridge { url }
            assertFalse("hasNativeShell must be false for '$url'", bridge.hasNativeShell())
            assertEquals("platform must be empty for '$url'", "", bridge.getPlatform())
            assertEquals("version must be empty for '$url'", "", bridge.getAppVersion())
            assertEquals("installation id must be empty for '$url'", "", bridge.getInstallationId())
            // Batch 4 surface: queries answer absent/empty, actions are denied, no
            // cache call ever reaches the service.
            assertEquals("listCached must be empty for '$url'", CacheStatus.EMPTY_LIST_JSON, bridge.listCached())
            assertEquals("ensureLocal must be denied for '$url'", CacheStatus.DENIED_ORIGIN, bridge.ensureLocal("11111111-2222-4333-8444-555555555555", "pdf", null))
            assertEquals("openLocal must be denied for '$url'", CacheStatus.DENIED_ORIGIN, bridge.openLocal("11111111-2222-4333-8444-555555555555"))
            assertEquals("cacheStatus must be absent for '$url'", CacheStatus.ABSENT, bridge.cacheStatus("11111111-2222-4333-8444-555555555555"))
            assertEquals("cancelDownload must be absent for '$url'", CacheStatus.ABSENT, bridge.cancelDownload("11111111-2222-4333-8444-555555555555"))
            assertEquals("removeCached must be absent for '$url'", CacheStatus.ABSENT, bridge.removeCached("11111111-2222-4333-8444-555555555555"))
            assertEquals("clearCache must be denied for '$url'", CacheStatus.DENIED_ORIGIN, bridge.clearCache())
            // D-JS-AUTH: the seal must answer empty outside the allowlisted origin.
            assertEquals("seal must be empty for '$url'", "", bridge.sealForLocalPersistence("token-blob"))
            assertEquals("unseal must be empty for '$url'", "", bridge.unsealForLocalPersistence("v1:token-blob"))
            // W2 packages surface: listing stays empty, queries absent, actions denied.
            assertEquals("listOfflinePackages must be empty for '$url'", OfflinePackageBridgeService.EMPTY_LIST_JSON, bridge.listOfflinePackages())
            assertEquals("downloadOfflinePackage must be denied for '$url'", CacheStatus.DENIED_ORIGIN, bridge.downloadOfflinePackage("""{"subjectId":"$packageId"}"""))
            assertEquals("offlinePackageStatus must be absent for '$url'", OfflinePackageBridgeService.ABSENT, bridge.offlinePackageStatus(packageId))
            assertEquals("removeOfflinePackage must be absent for '$url'", OfflinePackageBridgeService.ABSENT, bridge.removeOfflinePackage(packageId))
            assertEquals("removeOfflinePackageConfirmed must be absent for '$url'", OfflinePackageBridgeService.ABSENT, bridge.removeOfflinePackageConfirmed(packageId))
            assertEquals("openOfflineExam must be denied for '$url'", CacheStatus.DENIED_ORIGIN, bridge.openOfflineExam(packageId))
            // Phase P: a foreign page must NEVER trigger the web-session-end wipe.
            assertEquals("notifyWebSessionEnded must be denied for '$url'", CacheStatus.DENIED_ORIGIN, bridge.notifyWebSessionEnded())
            // Wave 5b-i courses surface: listing stays empty, queries absent, actions denied.
            assertEquals("listOfflineCourseEpisodes must be empty for '$url'", OfflineCourseBridgeService.EMPTY_LIST_JSON, bridge.listOfflineCourseEpisodes())
            assertEquals("ensureCourseEpisodeLocal must be denied for '$url'", CacheStatus.DENIED_ORIGIN, bridge.ensureCourseEpisodeLocal("""{"episodeId":"$episodeId"}"""))
            assertEquals("courseEpisodeStatus must be absent for '$url'", OfflineCourseBridgeService.ABSENT, bridge.courseEpisodeStatus(episodeId))
            assertEquals("removeOfflineCourseEpisode must be absent for '$url'", OfflineCourseBridgeService.ABSENT, bridge.removeOfflineCourseEpisode(episodeId))
            assertEquals("openOfflineCourseEpisode must be denied for '$url'", CacheStatus.DENIED_ORIGIN, bridge.openOfflineCourseEpisode(episodeId))
        }
        assertTrue(cacheCalls.isEmpty())
        assertTrue(sealCalls.isEmpty())
        assertTrue(packageCalls.isEmpty())
        assertTrue(courseCalls.isEmpty())
        assertEquals(0, webSessionEndCalls)
    }

    @Test
    fun `origin guard fails closed with a blocking policy even for the configured origin`() {
        val blockingPolicy = ShellUrlPolicy.allowNothing()
        val bridge = CmsJsBridge(
            urlPolicy = blockingPolicy,
            currentUrl = { "https://app.cms.example.com/" },
            installationId = { installationId },
            appVersion = { appVersion },
            cacheApi = fakeCacheApi,
            packageApi = fakePackageApi,
            courseApi = fakeCourseApi,
            tokenSeal = fakeSeal,
            webSessionEnd = fakeWebSessionEnd
        )
        assertFalse(bridge.hasNativeShell())
        assertEquals("", bridge.getPlatform())
        assertEquals("", bridge.getAppVersion())
        assertEquals("", bridge.getInstallationId())
        assertEquals(CacheStatus.EMPTY_LIST_JSON, bridge.listCached())
        assertEquals(CacheStatus.DENIED_ORIGIN, bridge.clearCache())
        assertEquals("", bridge.sealForLocalPersistence("token-blob"))
        assertEquals("", bridge.unsealForLocalPersistence("v1:token-blob"))
        assertEquals(OfflinePackageBridgeService.EMPTY_LIST_JSON, bridge.listOfflinePackages())
        assertEquals(CacheStatus.DENIED_ORIGIN, bridge.downloadOfflinePackage("""{"subjectId":"$packageId"}"""))
        assertEquals(CacheStatus.DENIED_ORIGIN, bridge.notifyWebSessionEnded())
        assertEquals(OfflineCourseBridgeService.EMPTY_LIST_JSON, bridge.listOfflineCourseEpisodes())
        assertEquals(CacheStatus.DENIED_ORIGIN, bridge.ensureCourseEpisodeLocal("""{"episodeId":"$episodeId"}"""))
        assertEquals(CacheStatus.DENIED_ORIGIN, bridge.openOfflineCourseEpisode(episodeId))
        assertTrue(packageCalls.isEmpty())
        assertTrue(courseCalls.isEmpty())
        assertEquals(0, webSessionEndCalls)
    }

    @Test
    fun `the js surface is exactly the twenty nine approved methods`() {
        val jsMethodNames = CmsJsBridge::class.java.methods
            .filter { it.isAnnotationPresent(JavascriptInterface::class.java) }
            .map { it.name }
            .toSet()
        assertEquals(
            setOf(
                "hasNativeShell", "getPlatform", "getAppVersion", "getInstallationId",
                "listCached", "ensureLocal", "openLocal", "cacheStatus",
                "cancelDownload", "removeCached", "clearCache",
                "sealForLocalPersistence", "unsealForLocalPersistence",
                "listOfflinePackages", "downloadOfflinePackage", "offlinePackageStatus",
                "removeOfflinePackage", "removeOfflinePackageConfirmed", "openOfflineExam", "notifyWebSessionEnded",
                "listOfflineCourseEpisodes", "ensureCourseEpisodeLocal", "courseEpisodeStatus",
                "removeOfflineCourseEpisode", "openOfflineCourseEpisode",
                // Offline follow-up (reqs. 17 + 25): the admin-revocation notices
                // (safe rows only) + the truthful shared storage summary (numbers only).
                "listOfflineAdminRevocations", "getOfflineStorageSummary",
                // Offline completion follow-up (Owner decisions 3 + 11): the READ-ONLY
                // request-scope status — safe status codes only, never starts a download.
                "offlinePackageRequestStatus",
                // Offline completion follow-up (Owner decision 10): the page's
                // name/number publish for the NATIVE watermark (display-only).
                "publishStudentIdentity"
            ),
            jsMethodNames
        )
        // D1 / D-JS-AUTH / W2 / Phase P / W5b-i: no method may expose tokens,
        // passwords, or native session material — the seal pair handles
        // page-owned blobs, the packages surface only ever ACCEPTS a web token
        // (never returns one), the Phase P wipe notification carries no
        // arguments and no data back, and the courses surface returns only
        // status codes and safe metadata rows (never chunk bytes or paths).
        // W2 revocation-confirm adds the confirmed remove — a pure deletion
        // trigger, no new readable surface.
        val forbidden = listOf(
            "getAccessToken", "getRefreshToken", "getToken", "getTokens",
            "getPassword", "getNativeSession", "setAccessToken", "setRefreshToken",
            "readChunk", "getChunk", "getEpisodePath"
        )
        forbidden.forEach { name ->
            assertFalse("bridge must never expose '$name'", jsMethodNames.contains(name))
        }
    }

    @Test
    fun `js name and platform constants are stable for the documented web contract`() {
        assertEquals("CmsNative", CmsJsBridge.JS_NAME)
        assertEquals("android", CmsJsBridge.PLATFORM)
    }

    @Test
    fun `cache calls reach the service with trimmed ids on the allowlisted origin`() {
        val bridge = bridge { "https://app.cms.example.com/library" }
        val id = "11111111-2222-4333-8444-555555555555"
        assertEquals(CacheStatus.READY, bridge.ensureLocal("  $id ", "pdf", """{"title":"الدرس"}"""))
        assertEquals(CacheStatus.OPENED, bridge.openLocal(" $id\t"))
        assertEquals(listOf("ensureLocal:$id:pdf:{\"title\":\"الدرس\"}", "openLocal:$id"), cacheCalls)
    }

    @Test
    fun `malformed cache inputs answer invalid_args and never reach the service`() {
        val bridge = bridge { "https://app.cms.example.com/library" }
        assertEquals(CacheStatus.INVALID_ARGS, bridge.ensureLocal("", "pdf", null))
        assertEquals(CacheStatus.INVALID_ARGS, bridge.ensureLocal("not-a-uuid", "pdf", null))
        assertEquals(CacheStatus.INVALID_ARGS, bridge.ensureLocal(null, "pdf", null))
        assertEquals(CacheStatus.INVALID_ARGS, bridge.openLocal(""))
        assertEquals(CacheStatus.INVALID_ARGS, bridge.openLocal("../../etc/passwd"))
        assertEquals(CacheStatus.INVALID_ARGS, bridge.cacheStatus("x".repeat(300)))
        assertEquals(CacheStatus.INVALID_ARGS, bridge.cancelDownload(null))
        assertEquals(CacheStatus.INVALID_ARGS, bridge.removeCached(" "))
        assertTrue(cacheCalls.isEmpty())
    }

    @Test
    fun `a throwing cache api degrades to the documented fallbacks instead of surfacing to js`() {
        val throwingCache = object : CmsNativeCacheApi {
            override fun listCached(): String = error("boom")
            override fun ensureLocal(contentId: String, type: String?, hintsJson: String?): String = error("boom")
            override fun openLocal(contentId: String): String = error("boom")
            override fun cacheStatus(contentId: String): String = error("boom")
            override fun cancelDownload(contentId: String): String = error("boom")
            override fun removeCached(contentId: String): String = error("boom")
            override fun clearCache(): String = error("boom")
        }
        val bridge = CmsJsBridge(
            urlPolicy = policy,
            currentUrl = { "https://app.cms.example.com/" },
            installationId = { installationId },
            appVersion = { appVersion },
            cacheApi = throwingCache,
            packageApi = fakePackageApi,
            courseApi = fakeCourseApi,
            tokenSeal = throwingSeal,
            webSessionEnd = fakeWebSessionEnd
        )
        assertEquals(CacheStatus.EMPTY_LIST_JSON, bridge.listCached())
        assertEquals(CacheStatus.ERROR, bridge.ensureLocal("11111111-2222-4333-8444-555555555555", "pdf", null))
        assertEquals(CacheStatus.ERROR, bridge.openLocal("11111111-2222-4333-8444-555555555555"))
        assertEquals(CacheStatus.ABSENT, bridge.cacheStatus("11111111-2222-4333-8444-555555555555"))
        assertEquals(CacheStatus.ABSENT, bridge.cancelDownload("11111111-2222-4333-8444-555555555555"))
        assertEquals(CacheStatus.ABSENT, bridge.removeCached("11111111-2222-4333-8444-555555555555"))
        assertEquals(CacheStatus.ERROR, bridge.clearCache())
        // A throwing seal degrades to empty strings, never an exception to JS.
        assertEquals("", bridge.sealForLocalPersistence("token-blob"))
        assertEquals("", bridge.unsealForLocalPersistence("v1:token-blob"))
    }

    // ------------------------------------------------------------------
    // D-JS-AUTH (debt closure, 2026-11-24) — the remember-me token seal.
    // ------------------------------------------------------------------

    @Test
    fun `seal and unseal round trip on the allowlisted origin`() {
        val bridge = bridge { "https://app.cms.example.com/" }
        val sealed = bridge.sealForLocalPersistence("""{"accessToken":"a","refreshToken":"r"}""")
        assertEquals("v1:" + """{"accessToken":"a","refreshToken":"r"}""", sealed)
        assertEquals("""{"accessToken":"a","refreshToken":"r"}""", bridge.unsealForLocalPersistence(sealed))
    }

    @Test
    fun `seal failures degrade to the empty string so the web keeps its raw fallback`() {
        val bridge = bridge(tokenSeal = failingSeal) { "https://app.cms.example.com/" }
        assertEquals("", bridge.sealForLocalPersistence("token-blob"))
        assertEquals("", bridge.unsealForLocalPersistence("v1:token-blob"))
    }

    @Test
    fun `blank or oversized seal inputs never reach the seal`() {
        val bridge = bridge { "https://app.cms.example.com/" }
        assertEquals("", bridge.sealForLocalPersistence(null))
        assertEquals("", bridge.sealForLocalPersistence(""))
        assertEquals("", bridge.sealForLocalPersistence("x".repeat(CmsJsBridge.MAX_SEAL_PLAINTEXT_CHARS + 1)))
        assertEquals("", bridge.unsealForLocalPersistence(null))
        assertEquals("", bridge.unsealForLocalPersistence(""))
        assertEquals("", bridge.unsealForLocalPersistence("v1:" + "x".repeat(CmsJsBridge.MAX_SEALED_CHARS + 1)))
        assertTrue(sealCalls.isEmpty())
    }

    @Test
    fun `seal input bounds accept any realistic token pair payload`() {
        val bridge = bridge { "https://app.cms.example.com/" }
        // Two long-lived JWTs are a few KiB each — 16 KiB of plaintext must pass.
        val realisticPair = "x".repeat(CmsJsBridge.MAX_SEAL_PLAINTEXT_CHARS)
        assertEquals("v1:$realisticPair", bridge.sealForLocalPersistence(realisticPair))
    }

    // ------------------------------------------------------------------
    // W2 (UX 3C) — the offline question packages surface.
    // ------------------------------------------------------------------

    @Test
    fun `package calls reach the service with the request json intact on the allowlisted origin`() {
        val bridge = bridge { "https://app.cms.example.com/exams" }
        val request = """{"subjectId":"$packageId","examId":null,"accessToken":"web.jwt.value","title":"حزمة"}"""
        assertEquals(OfflinePackageBridgeService.QUEUED, bridge.downloadOfflinePackage(request))
        assertEquals(OfflinePackageBridgeService.READY, bridge.offlinePackageStatus("  $packageId "))
        // W2 revocation-confirm: the plain remove surfaces the fake's refusal code.
        assertEquals(OfflinePackageBridgeService.CONFIRM_REQUIRED, bridge.removeOfflinePackage("\t$packageId\n"))
        assertEquals(OfflinePackageBridgeService.REMOVED, bridge.removeOfflinePackageConfirmed(" $packageId "))
        assertEquals(OfflinePackageBridgeService.OPENING, bridge.openOfflineExam(" $packageId "))
        assertEquals(
            listOf("download:$request", "status:$packageId", "remove:$packageId", "remove-confirmed:$packageId", "open:$packageId"),
            packageCalls
        )
    }

    @Test
    fun `a non allowlisted origin answers absent for the confirmed package removal too`() {
        // W2 revocation-confirm: the destructive method joins the same origin
        // guard — a foreign page can neither probe nor delete anything.
        val bridge = bridge { "https://evil.example.com/" }
        assertEquals(OfflinePackageBridgeService.ABSENT, bridge.removeOfflinePackageConfirmed(packageId))
        assertTrue(packageCalls.isEmpty())
    }

    @Test
    fun `malformed package inputs answer invalid_args and never reach the service`() {
        val bridge = bridge { "https://app.cms.example.com/exams" }
        assertEquals(OfflinePackageBridgeService.INVALID_ARGS, bridge.downloadOfflinePackage(null))
        assertEquals(OfflinePackageBridgeService.INVALID_ARGS, bridge.downloadOfflinePackage(""))
        assertEquals(OfflinePackageBridgeService.INVALID_ARGS, bridge.downloadOfflinePackage("   "))
        assertEquals(OfflinePackageBridgeService.INVALID_ARGS, bridge.downloadOfflinePackage("x".repeat(CmsJsBridge.MAX_PACKAGE_REQUEST_JSON_CHARS + 1)))
        assertEquals(OfflinePackageBridgeService.INVALID_ARGS, bridge.offlinePackageStatus(""))
        assertEquals(OfflinePackageBridgeService.INVALID_ARGS, bridge.offlinePackageStatus(null))
        assertEquals(OfflinePackageBridgeService.INVALID_ARGS, bridge.removeOfflinePackage("x".repeat(300)))
        assertEquals(OfflinePackageBridgeService.INVALID_ARGS, bridge.removeOfflinePackageConfirmed("../../etc/passwd"))
        assertEquals(OfflinePackageBridgeService.INVALID_ARGS, bridge.openOfflineExam("../../etc/passwd"))
        assertTrue(packageCalls.isEmpty())
    }

    @Test
    fun `a throwing packages api degrades to the documented fallbacks instead of surfacing to js`() {
        val throwingPackages = object : OfflinePackageBridgeSurface {
            override fun listOfflinePackages(): String = error("boom")
            override fun downloadOfflinePackage(requestJson: String?): String = error("boom")
            override fun offlinePackageRequestStatus(requestJson: String?): String = error("boom")
            override fun offlinePackageStatus(packageId: String?): String = error("boom")
            override fun removeOfflinePackage(packageId: String?): String = error("boom")
            override fun removeOfflinePackageConfirmed(packageId: String?): String = error("boom")
            override fun openOfflineExam(packageId: String?): String = error("boom")
            override fun listOfflineAdminRevocations(): String = error("boom")
        }
        val bridge = bridge(packageApi = throwingPackages) { "https://app.cms.example.com/" }
        assertEquals(OfflinePackageBridgeService.EMPTY_LIST_JSON, bridge.listOfflinePackages())
        assertEquals(OfflinePackageBridgeService.ERROR, bridge.downloadOfflinePackage("""{"subjectId":"$packageId"}"""))
        assertEquals(OfflinePackageBridgeService.ABSENT, bridge.offlinePackageStatus(packageId))
        assertEquals(OfflinePackageBridgeService.ABSENT, bridge.removeOfflinePackage(packageId))
        assertEquals(OfflinePackageBridgeService.ABSENT, bridge.removeOfflinePackageConfirmed(packageId))
        assertEquals(OfflinePackageBridgeService.ERROR, bridge.openOfflineExam(packageId))
    }

    // ------------------------------------------------------------------
    // Wave 5b-i — the hosted course-episode surface.
    // ------------------------------------------------------------------

    @Test
    fun `course calls reach the service with the request json and trimmed ids on the allowlisted origin`() {
        val bridge = bridge { "https://app.cms.example.com/courses" }
        val request = """{"episodeId":"$episodeId","courseId":"c1","subjectId":"s1","title":"الحلقة","assetType":"video"}"""
        assertEquals(OfflineCourseBridgeService.QUEUED, bridge.ensureCourseEpisodeLocal(request))
        assertEquals(OfflineCourseBridgeService.READY, bridge.courseEpisodeStatus("  $episodeId "))
        assertEquals(OfflineCourseBridgeService.REMOVED, bridge.removeOfflineCourseEpisode("\t$episodeId\n"))
        assertEquals("${OfflineCourseBridgeService.ERROR}:player_launch_failed", bridge.openOfflineCourseEpisode(" $episodeId "))
        assertEquals(
            listOf("ensure:$request", "status:$episodeId", "remove:$episodeId", "open:$episodeId"),
            courseCalls
        )
    }

    @Test
    fun `malformed course inputs answer invalid_args and never reach the service`() {
        val bridge = bridge { "https://app.cms.example.com/courses" }
        assertEquals(OfflineCourseBridgeService.INVALID_ARGS, bridge.ensureCourseEpisodeLocal(null))
        assertEquals(OfflineCourseBridgeService.INVALID_ARGS, bridge.ensureCourseEpisodeLocal(""))
        assertEquals(OfflineCourseBridgeService.INVALID_ARGS, bridge.ensureCourseEpisodeLocal("   "))
        assertEquals(
            OfflineCourseBridgeService.INVALID_ARGS,
            bridge.ensureCourseEpisodeLocal("x".repeat(CmsJsBridge.MAX_EPISODE_REQUEST_JSON_CHARS + 1))
        )
        assertEquals(OfflineCourseBridgeService.INVALID_ARGS, bridge.courseEpisodeStatus(""))
        assertEquals(OfflineCourseBridgeService.INVALID_ARGS, bridge.courseEpisodeStatus(null))
        assertEquals(OfflineCourseBridgeService.INVALID_ARGS, bridge.removeOfflineCourseEpisode("not-a-uuid"))
        assertEquals(OfflineCourseBridgeService.INVALID_ARGS, bridge.removeOfflineCourseEpisode("x".repeat(300)))
        assertEquals(OfflineCourseBridgeService.INVALID_ARGS, bridge.openOfflineCourseEpisode("../../etc/passwd"))
        assertTrue(courseCalls.isEmpty())
    }

    @Test
    fun `a throwing courses api degrades to the documented fallbacks instead of surfacing to js`() {
        val throwingCourses = object : OfflineCourseBridgeSurface {
            override fun listOfflineCourseEpisodes(): String = error("boom")
            override fun ensureCourseEpisodeLocal(episodeJson: String?): String = error("boom")
            override fun courseEpisodeStatus(episodeId: String?): String = error("boom")
            override fun removeOfflineCourseEpisode(episodeId: String?): String = error("boom")
            override fun openOfflineCourseEpisode(episodeId: String?): String = error("boom")
        }
        val bridge = bridge(courseApi = throwingCourses) { "https://app.cms.example.com/" }
        assertEquals(OfflineCourseBridgeService.EMPTY_LIST_JSON, bridge.listOfflineCourseEpisodes())
        assertEquals(OfflineCourseBridgeService.ERROR, bridge.ensureCourseEpisodeLocal("""{"episodeId":"$episodeId"}"""))
        assertEquals(OfflineCourseBridgeService.ABSENT, bridge.courseEpisodeStatus(episodeId))
        assertEquals(OfflineCourseBridgeService.ABSENT, bridge.removeOfflineCourseEpisode(episodeId))
        assertEquals(OfflineCourseBridgeService.ERROR, bridge.openOfflineCourseEpisode(episodeId))
    }

    // ------------------------------------------------------------------
    // Phase P (containment) — the web-session-end wipe notification.
    // ------------------------------------------------------------------

    @Test
    fun `notifyWebSessionEnded delegates to the seam and returns its code on the allowlisted origin`() {
        val bridge = bridge { "https://app.cms.example.com/library" }
        assertEquals(OfflinePackageBridgeService.WIPED, bridge.notifyWebSessionEnded())
        assertEquals(1, webSessionEndCalls)
    }

    @Test
    fun `a throwing web session end seam degrades to the error code instead of surfacing to js`() {
        val bridge = bridge(webSessionEnd = WebSessionEndApi { error("boom") }) { "https://app.cms.example.com/" }
        assertEquals(OfflinePackageBridgeService.ERROR, bridge.notifyWebSessionEnded())
    }

    // ===== Offline completion follow-up (Owner decision 10) — the identity publish =====

    @Test
    fun `the identity publish reaches the publisher only on the allowlisted origin`() {
        var published: String? = null
        val bridge = bridge(studentIdentityPublisher = { json ->
            published = json
            true
        }) { "https://app.cms.example.com/dashboard" }
        assertEquals("published", bridge.publishStudentIdentity("""{"fullName":"طالب","studentNumber":"2026"}"""))
        assertEquals("""{"fullName":"طالب","studentNumber":"2026"}""", published)

        // A foreign origin never reaches the publisher — no identity stamp.
        val foreign = bridge(studentIdentityPublisher = { json ->
            published = json
            true
        }) { "https://evil.example.com/dashboard" }
        assertEquals(OfflinePackageBridgeService.INVALID_ARGS, foreign.publishStudentIdentity("""{"fullName":"طالب"}"""))
    }

    @Test
    fun `the identity publish fails closed on oversized blank and rejected payloads`() {
        val bridge = bridge(studentIdentityPublisher = { true }) { "https://app.cms.example.com/" }
        assertEquals(OfflinePackageBridgeService.INVALID_ARGS, bridge.publishStudentIdentity(null))
        assertEquals(OfflinePackageBridgeService.INVALID_ARGS, bridge.publishStudentIdentity("  "))
        assertEquals(
            OfflinePackageBridgeService.INVALID_ARGS,
            bridge.publishStudentIdentity("""{"fullName":"${"x".repeat(4000)}"}""")
        )
        // The publisher's own rejection (fail-closed parse downstream) answers invalid_args.
        val rejecting = bridge(studentIdentityPublisher = { false }) { "https://app.cms.example.com/" }
        assertEquals(OfflinePackageBridgeService.INVALID_ARGS, rejecting.publishStudentIdentity("""{"fullName":"طالب"}"""))
    }
}
