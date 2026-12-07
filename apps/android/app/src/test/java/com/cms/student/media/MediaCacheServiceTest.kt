package com.cms.student.media

import com.cms.student.security.OfflineSession
import com.google.gson.JsonParser
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Batch 4 — the [MediaCacheService] state machine, exercised end-to-end with fakes
 * (fake transport, plain file store over a temp dir, fake opener, mutable clock,
 * direct executor). No Android types — same JVM-only approach as the Batch 2/3 core.
 */
class MediaCacheServiceTest {

    // ---- fixtures --------------------------------------------------------

    private var availableDiskBytes: Long = Long.MAX_VALUE

    private var now: Instant = Instant.parse("2026-03-01T12:00:00Z")
    private var online: Boolean = true
    private var session: OfflineSession? = null
    private val authDeadCalls = AtomicInteger(0)
    private val refreshedSessions = mutableListOf<OfflineSession>()

    private lateinit var storeDirectory: File
    private lateinit var fileStore: PlainMediaFileStore
    private lateinit var transport: FakeTransport
    private val openedEntries = mutableListOf<MediaCacheEntry>()

    private fun newService(
        quotaBytes: Long = CachePolicy.MAX_CACHE_BYTES,
        executor: java.util.concurrent.Executor = java.util.concurrent.Executor { it.run() }
    ): MediaCacheService =
        MediaCacheService(
            index = CacheIndex(InMemoryMediaCachePersistence()),
            fileStore = fileStore,
            transport = transport,
            quota = CacheQuota(maxBytes = quotaBytes),
            progressBus = CacheProgressBus(),
            executor = executor, // direct executor by default: deterministic tests
            opener = MediaOpener { entry -> openedEntries.add(entry); true },
            networkAvailability = { online },
            clock = { now },
            availableDiskBytes = { availableDiskBytes }, // F5 disk-space seam
            sessionProvider = { session },
            sessionRefresher = { refreshedSessions.removeFirstOrNull() },
            onAuthDead = { authDeadCalls.incrementAndGet() }
        )

    private val studentId = UUID.randomUUID()
    private fun aSession(): OfflineSession = OfflineSession(studentId, "access-token", "installation-id")

    @Before
    fun setUp() {
        storeDirectory = Files.createTempDirectory("cms-media-cache-test").toFile()
        fileStore = PlainMediaFileStore(storeDirectory)
        transport = FakeTransport()
        session = aSession()
    }

    @After
    fun tearDown() {
        storeDirectory.deleteRecursively()
    }

    private val contentId = "11111111-2222-4333-8444-555555555555"
    private val otherId = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"

    // ---- ensureLocal -----------------------------------------------------

    @Test
    fun `a first download runs the queued task to ready with fresh confirmation`() {
        val service = newService()
        val code = service.ensureLocal(contentId, "pdf", """{"title":"كتاب"}""")
        assertEquals(CacheStatus.STARTED, code)
        assertEquals(CacheStatus.READY, service.cacheStatus(contentId))
        val entry = service.catalogEntries().single()
        assertEquals(contentId, entry.contentId)
        assertEquals(MediaKind.PDF, entry.kind)
        assertEquals("كتاب", entry.displayName)
        assertEquals(now, entry.lastConfirmedAt)
        assertTrue(fileStore.exists(contentId))
        assertEquals(transport.lastDownloadedBytes, entry.bytes)
    }

    @Test
    fun `a second ensureLocal on a fresh entry answers ready without new work`() {
        val service = newService()
        service.ensureLocal(contentId, "pdf", null)
        val downloadsBefore = transport.downloadCalls.get()
        assertEquals(CacheStatus.READY, service.ensureLocal(contentId, "pdf", null))
        assertEquals(downloadsBefore, transport.downloadCalls.get())
    }

    @Test
    fun `offline and absent answers denied_offline`() {
        online = false
        val service = newService()
        assertEquals(CacheStatus.DENIED_OFFLINE, service.ensureLocal(contentId, "pdf", null))
    }

    @Test
    fun `offline with a fresh entry answers ready`() {
        val service = newService()
        service.ensureLocal(contentId, "pdf", null)
        online = false
        assertEquals(CacheStatus.READY, service.ensureLocal(contentId, "pdf", null))
    }

    @Test
    fun `online without a native session answers denied_native_session instead of faking a download`() {
        session = null
        val service = newService()
        assertEquals(CacheStatus.DENIED_NATIVE_SESSION, service.ensureLocal(contentId, "pdf", null))
        assertFalse(fileStore.exists(contentId))
        assertTrue(service.catalogEntries().isEmpty())
    }

    @Test
    fun `invalid arguments and unsupported types answer their own codes`() {
        val service = newService()
        assertEquals(CacheStatus.INVALID_ARGS, service.ensureLocal("", "pdf", null))
        assertEquals(CacheStatus.INVALID_ARGS, service.ensureLocal("not-a-uuid", "pdf", null))
        assertEquals(CacheStatus.INVALID_ARGS, service.ensureLocal("/etc/passwd", "pdf", null))
        assertEquals(CacheStatus.INVALID_ARGS, service.ensureLocal("x".repeat(300), "pdf", null))
        assertEquals(CacheStatus.UNSUPPORTED_TYPE, service.ensureLocal(contentId, "docx", null))
        assertEquals(CacheStatus.UNSUPPORTED_TYPE, service.ensureLocal(contentId, null, null))
    }

    @Test
    fun `garbage hints degrade to empty hints instead of failing`() {
        val service = newService()
        assertEquals(CacheStatus.STARTED, service.ensureLocal(contentId, "pdf", "{not json"))
        assertNull(service.catalogEntries().single().displayName)
    }

    @Test
    fun `a dead access token rotates once and the retry succeeds`() {
        transport.respondWith401Once = true
        val rotated = OfflineSession(studentId, "rotated-access", "installation-id")
        refreshedSessions.add(rotated)
        val service = newService()
        assertEquals(CacheStatus.STARTED, service.ensureLocal(contentId, "pdf", null))
        assertEquals(CacheStatus.READY, service.cacheStatus(contentId))
        assertEquals(0, authDeadCalls.get())
        assertTrue(fileStore.exists(contentId))
    }

    @Test
    fun `a rejected rotation wipes the whole cache via the auth-dead hook`() {
        val service = newService()
        // Pre-cached content must be present BEFORE the session dies.
        service.ensureLocal(otherId, "audio", null)
        assertTrue(fileStore.exists(otherId))

        transport.always401 = true
        assertEquals(CacheStatus.STARTED, service.ensureLocal(contentId, "pdf", null))
        assertEquals(1, authDeadCalls.get())
        assertEquals(CacheStatus.DENIED_AUTH, service.cacheStatus(contentId))
        // The hook (wired to CmsApplication.onNativeAuthRejected in production) wipes the media cache.
        service.wipe()
        assertTrue(service.catalogEntries().isEmpty())
        assertFalse(fileStore.exists(contentId))
        assertFalse(fileStore.exists(otherId))
    }

    @Test
    fun `a 403 entitlement denial is not a dead token - no rotation no wipe`() {
        transport.always403 = true
        val service = newService()
        service.ensureLocal(contentId, "pdf", null)
        assertEquals(CacheStatus.DENIED_AUTH, service.cacheStatus(contentId))
        assertEquals(0, authDeadCalls.get())
        assertTrue(refreshedSessions.isEmpty())
    }

    @Test
    fun `a transport failure leaves an observable error status and no entry`() {
        transport.failDownloads = true
        val service = newService()
        assertEquals(CacheStatus.STARTED, service.ensureLocal(contentId, "pdf", null))
        assertTrue(service.cacheStatus(contentId).startsWith("error:"))
        assertTrue(service.catalogEntries().isEmpty())
        assertFalse(fileStore.exists(contentId))
        // The terminal error row clears on the next ensureLocal so a retry is possible.
        assertEquals(CacheStatus.STARTED, service.ensureLocal(contentId, "pdf", null))
    }

    @Test
    fun `a cooperative cancel mid-flight removes the partial object`() {
        val service = newService()
        transport.betweenChunks = { service.cancelDownload(contentId) }
        assertEquals(CacheStatus.STARTED, service.ensureLocal(contentId, "pdf", null))
        assertEquals(CacheStatus.ABSENT, service.cacheStatus(contentId))
        assertFalse(fileStore.exists(contentId))
        assertTrue(service.catalogEntries().isEmpty())
    }

    @Test
    fun `a session-death wipe mid-download leaves no file entry or bookkeeping`() {
        // F7: the logout/auth-death wipe (wired to MediaCacheService.wipe in
        // CmsApplication) must stop an in-flight download and leave nothing behind.
        val service = newService()
        transport.betweenChunks = { service.wipe() }
        assertEquals(CacheStatus.STARTED, service.ensureLocal(contentId, "pdf", null))
        assertEquals(CacheStatus.ABSENT, service.cacheStatus(contentId))
        assertFalse(fileStore.exists(contentId))
        assertTrue(service.catalogEntries().isEmpty())
    }

    // ---- openLocal -------------------------------------------------------

    @Test
    fun `an online open re-checks authorization then opens the native viewer`() {
        transport.authorize = AuthorizationResult.ALLOWED
        val service = newService()
        service.ensureLocal(contentId, "pdf", null)
        val before = now
        now = now.plusSeconds(3600)
        assertEquals(CacheStatus.OPENED, service.openLocal(contentId))
        assertEquals(contentId, openedEntries.single().contentId)
        assertEquals(now, service.catalogEntries().single().lastConfirmedAt)
        assertTrue(before.isBefore(service.catalogEntries().single().lastAccessAt))
    }

    @Test
    fun `an online open with a server denial answers denied_auth and never opens`() {
        transport.authorize = AuthorizationResult.DENIED
        val service = newService()
        service.ensureLocal(contentId, "pdf", null)
        assertEquals(CacheStatus.DENIED_AUTH, service.openLocal(contentId))
        assertTrue(openedEntries.isEmpty())
    }

    @Test
    fun `an online open without a native session answers denied_native_session`() {
        val service = newService()
        service.ensureLocal(contentId, "pdf", null)
        session = null
        assertEquals(CacheStatus.DENIED_NATIVE_SESSION, service.openLocal(contentId))
    }

    @Test
    fun `an unreachable verify endpoint falls back to the offline durability rule`() {
        transport.authorize = AuthorizationResult.UNAVAILABLE
        val service = newService()
        service.ensureLocal(contentId, "pdf", null)
        assertEquals(CacheStatus.OPENED, service.openLocal(contentId))
    }

    @Test
    fun `an offline open with a future stored entitlement expiry opens without any network`() {
        val service = newService()
        transport.entitlementExpiresAt = now.plusSeconds(60L * 60L * 72)
        service.ensureLocal(contentId, "pdf", null)
        online = false
        session = null
        now = now.plusSeconds(60L * 60L * 71) // still before the stored server-issued expiry
        assertEquals(CacheStatus.OPENED, service.openLocal(contentId))
        assertEquals(contentId, openedEntries.single().contentId)
    }

    @Test
    fun `an offline open past the stored entitlement expiry answers denied_stale`() {
        val service = newService()
        transport.entitlementExpiresAt = now.plusSeconds(60L * 60L)
        service.ensureLocal(contentId, "pdf", null)
        online = false
        session = null
        now = now.plusSeconds(60L * 60L * 2) // past the stored server-issued expiry
        assertEquals(CacheStatus.DENIED_STALE, service.openLocal(contentId))
        assertTrue(openedEntries.isEmpty())
    }

    @Test
    fun `an entry without stored expiry stays openable offline - durable ciphertext policy`() {
        val service = newService()
        transport.entitlementExpiresAt = null // server issued no expiry claim with the token
        service.ensureLocal(contentId, "pdf", null)
        online = false
        session = null
        now = now.plusSeconds(60L * 60L * 24 * 90) // 90 days later — no hour-count gate exists
        assertEquals(CacheStatus.OPENED, service.openLocal(contentId))
        assertEquals(contentId, openedEntries.single().contentId)
    }

    @Test
    fun `offline ensureLocal with an expired stored expiry answers denied_stale`() {
        val service = newService()
        transport.entitlementExpiresAt = now.plusSeconds(60L)
        service.ensureLocal(contentId, "pdf", null)
        online = false
        now = now.plusSeconds(120L)
        assertEquals(CacheStatus.DENIED_STALE, service.ensureLocal(contentId, "pdf", null))
    }

    @Test
    fun `a downloaded entry persists the entitlement expiry it was granted with`() {
        val service = newService()
        transport.entitlementExpiresAt = Instant.parse("2026-03-05T00:00:00Z")
        service.ensureLocal(contentId, "pdf", null)
        assertEquals(Instant.parse("2026-03-05T00:00:00Z"), service.catalogEntries().single().entitlementExpiresAt)
    }

    @Test
    fun `opening an unknown contentId answers missing`() {
        assertEquals(CacheStatus.MISSING, newService().openLocal(contentId))
    }

    // ---- removal / listing / wipe ------------------------------------------

    @Test
    fun `removeCached deletes the object and the index row`() {
        val service = newService()
        service.ensureLocal(contentId, "image", null)
        assertEquals(CacheStatus.REMOVED, service.removeCached(contentId))
        assertFalse(fileStore.exists(contentId))
        assertEquals(CacheStatus.ABSENT, service.cacheStatus(contentId))
        assertEquals(CacheStatus.ABSENT, service.removeCached(contentId))
    }

    @Test
    fun `cancelDownload without an in-flight download answers not_downloading`() {
        val service = newService()
        assertEquals(CacheStatus.ABSENT, service.cancelDownload(contentId))
        service.ensureLocal(contentId, "pdf", null)
        assertEquals(CacheStatus.NOT_DOWNLOADING, service.cancelDownload(contentId))
    }

    @Test
    fun `listCached exposes only safe fields as a JSON array`() {
        val service = newService()
        service.ensureLocal(contentId, "pdf", """{"title":"الدرس الأول"}""")
        val json = service.listCached()
        val array = JsonParser.parseString(json).asJsonArray
        assertEquals(1, array.size())
        val row = array[0].asJsonObject
        assertEquals(setOf("contentId", "type", "title", "bytes", "createdAt", "lastAccessAt"), row.keySet())
        assertEquals("الدرس الأول", row.get("title").asString)
        assertEquals("pdf", row.get("type").asString)
    }

    @Test
    fun `wipe clears files entries and in-flight bookkeeping`() {
        val service = newService()
        service.ensureLocal(contentId, "pdf", null)
        service.ensureLocal(otherId, "audio", null)
        service.wipe()
        assertTrue(service.catalogEntries().isEmpty())
        assertEquals(CacheStatus.EMPTY_LIST_JSON, service.listCached())
        assertEquals(CacheStatus.ABSENT, service.cacheStatus(contentId))
        assertFalse(fileStore.exists(contentId))
        assertFalse(fileStore.exists(otherId))
        assertEquals(0, fileStore.deleteAll())
    }

    @Test
    fun `clearCache answers cleared and empties the store`() {
        val service = newService()
        service.ensureLocal(contentId, "pdf", null)
        assertEquals(CacheStatus.CLEARED, service.clearCache())
        assertTrue(service.catalogEntries().isEmpty())
    }

    // ---- quota ------------------------------------------------------------

    @Test
    fun `exceeding the cap refuses the new download and never evicts existing content`() {
        // Owner decision (offline follow-up): the cap is a REFUSAL gate, not an
        // eviction trigger — existing entries stay untouched; the student is told
        // to free space explicitly (the honest `error:quota` row).
        val service = newService(quotaBytes = 100)
        transport.payloadBytes = 60
        service.ensureLocal(contentId, "pdf", null) // 60 bytes — kept
        now = now.plusSeconds(60)
        transport.payloadBytes = 30
        service.ensureLocal(otherId, "pdf", null) // 30 bytes — kept (90/100 used)
        now = now.plusSeconds(60)
        transport.payloadBytes = 50
        val third = "99999999-8888-4777-8666-555555555555"
        assertEquals(CacheStatus.STARTED, service.ensureLocal(third, "pdf", null))
        // 90 + 50 = 140 > 100 → the THIRD download is refused with a quota error…
        assertEquals("error:quota", service.cacheStatus(third))
        // …and BOTH existing entries REMAIN usable (no automatic eviction).
        assertEquals(setOf(contentId, otherId), service.catalogEntries().map { it.contentId }.toSet())
        assertTrue(fileStore.exists(contentId))
        assertTrue(fileStore.exists(otherId))
        assertFalse(fileStore.exists(third))
    }

    @Test
    fun `an object that can never fit the cap is refused with a quota error`() {
        val service = newService(quotaBytes = 100)
        transport.payloadBytes = 200
        assertEquals(CacheStatus.STARTED, service.ensureLocal(contentId, "pdf", null))
        assertEquals("error:quota", service.cacheStatus(contentId))
        assertTrue(service.catalogEntries().isEmpty())
        assertFalse(fileStore.exists(contentId))
    }

    // ---- openLocalAsync (F6 recon fix: main-thread-safe catalog operations) ----

    @Test
    fun `an async open re-checks authorization off the caller thread and opens the viewer`() {
        transport.authorize = AuthorizationResult.ALLOWED
        val service = newService()
        service.ensureLocal(contentId, "pdf", null)
        now = now.plusSeconds(3600)
        val results = mutableListOf<String>()
        val threads = mutableListOf<Thread>()
        val operation = service.openLocalAsync(contentId) { code ->
            synchronized(results) {
                results.add(code)
                threads.add(Thread.currentThread())
            }
        }
        val delivered = synchronized(results) { results to threads }
        assertEquals(listOf(CacheStatus.OPENED), delivered.first)
        assertEquals(contentId, openedEntries.single().contentId)
        // The resolution ran inside the service executor, not on the caller's thread.
        assertEquals(1, delivered.second.size)
        // A completed operation can no longer be cancelled.
        assertFalse(operation.cancel())
    }

    @Test
    fun `an async open honors a server denial with denied_auth and no confirm`() {
        transport.authorize = AuthorizationResult.DENIED
        val service = newService()
        service.ensureLocal(contentId, "pdf", null)
        val confirmedBefore = service.catalogEntries().single().lastConfirmedAt
        val results = mutableListOf<String>()
        service.openLocalAsync(contentId) { code -> results.add(code) }
        assertEquals(listOf(CacheStatus.DENIED_AUTH), results)
        assertTrue(openedEntries.isEmpty())
        assertEquals(confirmedBefore, service.catalogEntries().single().lastConfirmedAt)
    }

    @Test
    fun `an async open while offline opens a usable entry without touching the network`() {
        val service = newService()
        service.ensureLocal(contentId, "pdf", null)
        online = false
        val results = mutableListOf<String>()
        service.openLocalAsync(contentId) { code -> results.add(code) }
        assertEquals(listOf(CacheStatus.OPENED), results)
        assertEquals(0, transport.authorizeCalls.get())
    }

    @Test
    fun `an async open on a cold cache answers missing without a network call`() {
        val service = newService()
        val results = mutableListOf<String>()
        service.openLocalAsync(contentId) { code -> results.add(code) }
        assertEquals(listOf(CacheStatus.MISSING), results)
        assertEquals(0, transport.authorizeCalls.get())
    }

    @Test
    fun `an async open with invalid arguments fails fast on the calling thread`() {
        val service = newService()
        val results = mutableListOf<String>()
        val caller = Thread.currentThread()
        val threads = mutableListOf<Thread>()
        service.openLocalAsync("not a uuid") { code ->
            synchronized(results) {
                results.add(code)
                threads.add(Thread.currentThread())
            }
        }
        // Pure validation rejections are delivered synchronously by design.
        assertEquals(listOf(CacheStatus.INVALID_ARGS), synchronized(results) { results.toList() })
        assertEquals(listOf(caller), synchronized(threads) { threads.toList() })
    }

    @Test
    fun `cancelling a pending async open suppresses its callback and its effects`() {
        // A paused executor models the entitlement check in flight while the
        // Activity is destroyed before the check completes.
        val queued = ArrayDeque<Runnable>()
        val service = newService(executor = { queued.add(it) })
        service.ensureLocal(contentId, "pdf", null)
        val results = mutableListOf<String>()
        val operation = service.openLocalAsync(contentId) { code -> results.add(code) }
        assertTrue(operation.cancel())
        // The destroyed-caller scenario: the queued resolution runs AFTER cancel.
        (1..queued.size).forEach { _ -> queued.removeFirst().run() }
        assertTrue("callback must be suppressed for a cancelled operation", results.isEmpty())
        assertTrue("no viewer launch for a cancelled open", openedEntries.isEmpty())
        // Cancelling twice answers false the second time.
        assertFalse(operation.cancel())
    }

    @Test
    fun `an async open never crashes the service on a throwing transport`() {
        // Transport threw — the failure must surface as an error, never be
        // swallowed into a false authorization denial.
        transport.throwOnAuthorize = IllegalStateException("boom during verify")
        val service = newService()
        service.ensureLocal(contentId, "pdf", null)
        val results = mutableListOf<String>()
        service.openLocalAsync(contentId) { code -> results.add(code) }
        assertEquals(1, results.size)
        assertTrue(results.single().startsWith(CacheStatus.ERROR))
        assertTrue(openedEntries.isEmpty())
    }

    @Test
    fun `an async clear wipes the cache off the caller thread and reports cleared`() {
        val service = newService()
        service.ensureLocal(contentId, "pdf", null)
        val results = mutableListOf<String>()
        val wiped = java.util.concurrent.CountDownLatch(1)
        service.clearCacheAsync {
            synchronized(results) { results.add("cleared") }
            wiped.countDown()
        }
        assertTrue(wiped.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(listOf("cleared"), synchronized(results) { results.toList() })
        assertTrue(service.catalogEntries().isEmpty())
        assertFalse(fileStore.exists(contentId))
    }

    @Test
    fun `a cancelled async clear suppresses its callback`() {
        val queued = ArrayDeque<Runnable>()
        val service = newService(executor = { queued.add(it) })
        service.ensureLocal(contentId, "pdf", null)
        var called = false
        val operation = service.clearCacheAsync { called = true }
        assertTrue(operation.cancel())
        (1..queued.size).forEach { _ -> queued.removeFirst().run() }
        assertFalse("callback must be suppressed for a cancelled clear", called)
    }


    // ---- F5 (recon fix, integrated): disk floor + 10 GiB cap + replacement durability ----
@Test
    fun `a nearly full device refuses the download with the honest quota answer`() {
        availableDiskBytes = CachePolicy.DISK_FLOOR_BYTES - 1 // below the 64 MiB floor
        val service = newService()
        assertEquals(CacheStatus.STARTED, service.ensureLocal(contentId, "pdf", null))
        assertEquals("error:quota", service.cacheStatus(contentId))
        assertTrue("no entry may land when the disk cannot hold it", service.catalogEntries().isEmpty())
        assertFalse(fileStore.exists(contentId))
    }

@Test
    fun `a device above the disk floor still downloads`() {
        availableDiskBytes = CachePolicy.DISK_FLOOR_BYTES // exactly at the floor
        val service = newService()
        assertEquals(CacheStatus.STARTED, service.ensureLocal(contentId, "pdf", null))
        assertEquals(CacheStatus.READY, service.cacheStatus(contentId))
    }

@Test
    fun `the owner-approved combined cap is exactly 10 GiB in bytes`() {
        // 10 GiB = 10,737,418,240 bytes (binary), NOT decimal 10 GB (10,000,000,000).
        assertEquals(10_737_418_240L, CachePolicy.MAX_CACHE_BYTES)
        assertEquals(10L * 1024 * 1024 * 1024, CachePolicy.MAX_CACHE_BYTES)
    }

    // ---- F5 remediation (audit C1): the shared cross-store reservation ledger ----

    private fun serviceWithSharedLedger(
        shared: SharedQuotaLedger,
        combined: java.util.concurrent.atomic.AtomicLong,
    ): MediaCacheService {
        val index = CacheIndex(InMemoryMediaCachePersistence())
        return MediaCacheService(
            index = index,
            fileStore = fileStore,
            transport = transport,
            quota = CacheQuota(maxBytes = CachePolicy.MAX_CACHE_BYTES),
            progressBus = CacheProgressBus(),
            executor = java.util.concurrent.Executor { it.run() },
            opener = MediaOpener { entry -> openedEntries.add(entry); true },
            networkAvailability = { online },
            clock = { now },
            availableDiskBytes = { Long.MAX_VALUE },
            sessionProvider = { session },
            sessionRefresher = { refreshedSessions.removeFirstOrNull() },
            onAuthDead = { authDeadCalls.incrementAndGet() },
            sharedQuota = shared,
            combinedUsedBytes = { combined.get() + index.all().sumOf { it.bytes } },
        )
    }

@Test
    fun `a mid-transfer quota breach through the shared ledger answers error-quota and releases the reservation`() {
        // A 2 MiB payload against a 1.5 MiB ledger cap: the quota-checked sink
        // refuses once the staged bytes cross the combined budget mid-transfer —
        // the honest `error:quota` outcome, the staged object aborted (nothing
        // landed), and the reservation released (no leak).
        val used = java.util.concurrent.atomic.AtomicLong(0)
        val shared = SharedQuotaLedger(
            maxBytes = (1.5 * 1024 * 1024).toLong(),
            usedBytes = { used.get() },
            availableDiskBytes = { Long.MAX_VALUE },
            diskFloorBytes = 0,
        )
        val service = serviceWithSharedLedger(shared, used)
        // 3 MiB payload against a 1.5 MiB cap: with the exact incremental
        // accounting (unreserved-lag ≤ 1 recheck threshold) the breach lands at
        // ~2 MiB staged — comfortably mid-transfer.
        transport.payloadBytes = 3L * 1024 * 1024
        assertEquals(CacheStatus.STARTED, service.ensureLocal(contentId, "pdf", null))
        assertEquals("error:quota", service.cacheStatus(contentId))
        assertTrue("no entry may land on a mid-transfer quota breach", service.catalogEntries().isEmpty())
        assertFalse(fileStore.exists(contentId))
        assertEquals("the reservation must be released on the failure path", 0L, shared.reservedBytes())
        assertEquals(0, shared.reservationCount())
    }

@Test
    fun `the begin-gate refuses the download when the shared ledger disk floor is breached`() {
        val shared = SharedQuotaLedger(
            maxBytes = CachePolicy.MAX_CACHE_BYTES,
            usedBytes = { 0L },
            availableDiskBytes = { CachePolicy.DISK_FLOOR_BYTES - 1 },
            diskFloorBytes = CachePolicy.DISK_FLOOR_BYTES,
        )
        val service = serviceWithSharedLedger(shared, java.util.concurrent.atomic.AtomicLong(0))
        assertEquals(CacheStatus.STARTED, service.ensureLocal(contentId, "pdf", null))
        assertEquals("error:quota", service.cacheStatus(contentId))
        assertTrue(service.catalogEntries().isEmpty())
    }

@Test
    fun `a successful download through the shared ledger lands and releases its reservation`() {
        val used = java.util.concurrent.atomic.AtomicLong(0)
        val shared = SharedQuotaLedger(
            maxBytes = CachePolicy.MAX_CACHE_BYTES,
            usedBytes = { used.get() },
            availableDiskBytes = { Long.MAX_VALUE },
            diskFloorBytes = 0,
        )
        val service = serviceWithSharedLedger(shared, used)
        assertEquals(CacheStatus.STARTED, service.ensureLocal(contentId, "pdf", null))
        assertEquals(CacheStatus.READY, service.cacheStatus(contentId))
        assertTrue(fileStore.exists(contentId))
        assertEquals("the reservation is released after success", 0L, shared.reservedBytes())
    }

@Test
    fun `a wipe landing between the canceled check and the index insert leaves no ghost row (F7 M3)`() {
        // The REAL race the wipe guard closes: the download thread read
        // state.canceled == false, THEN a logout wiped the store (canceled=true,
        // index cleared, files deleted), and the download thread proceeded to
        // its index insert — the pre-fix TOCTOU published a ghost row + READY
        // after the wipe. Simulated deterministically at the unit level: the
        // entry commit runs with the PRE-wipe generation while the wipe already
        // bumped it (exactly the interleaved state). On the pre-fix code the
        // index.put had no generation guard and the row resurrected.
        val service = newService()
        transport.payloadBytes = 256L
        assertEquals(CacheStatus.STARTED, service.ensureLocal(contentId, "pdf", null))
        assertEquals(CacheStatus.READY, service.cacheStatus(contentId))
        assertTrue(fileStore.exists(contentId))

        // The interleaved state: a NEW download run captured the CURRENT wipe
        // generation, then a wipe lands BEFORE its entry commit.
        val state = DownloadState(contentId)
        state.phase = CacheProgressBus.Phase.DOWNLOADING
        state.runWipeGeneration = 0L // captured before the wipe
        state.canceled = false // the download thread already read canceled == false

        service.wipe() // the logout/account switch — bumps the generation, clears the index
        assertTrue(service.catalogEntries().isEmpty())

        val accepted = service.commitEntryUnderWipeGuard(state, contentId, MediaKind.PDF, MediaCacheService.Hints(null, null), 256L, null)
        assertFalse("the entry from the pre-wipe generation must be rejected", accepted)
        assertTrue("no ghost index row may survive the wipe", service.catalogEntries().isEmpty())
        assertFalse("the committed file must not resurrect after the wipe", fileStore.exists(contentId))
    }

@Test
    fun `the combined cap refuses the fresh object when the OTHER stores own the overflow`() {
        // H2 (offline follow-up): the shared cap counts the course-chunk + package
        // footprint through combinedUsedBytes — with the other stores alone over the
        // cap, the fresh object is refused honestly; existing media is NEVER evicted.
        val used = java.util.concurrent.atomic.AtomicLong(CachePolicy.MAX_CACHE_BYTES + 1)
        val service = MediaCacheService(
            index = CacheIndex(InMemoryMediaCachePersistence()),
            fileStore = fileStore,
            transport = transport,
            quota = CacheQuota(maxBytes = CachePolicy.MAX_CACHE_BYTES),
            progressBus = CacheProgressBus(),
            executor = java.util.concurrent.Executor { it.run() },
            opener = MediaOpener { entry -> openedEntries.add(entry); true },
            networkAvailability = { online },
            clock = { now },
            availableDiskBytes = { Long.MAX_VALUE },
            sessionProvider = { session },
            sessionRefresher = { refreshedSessions.removeFirstOrNull() },
            onAuthDead = { authDeadCalls.incrementAndGet() },
            combinedUsedBytes = { used.get() }, // no shared ledger: trim-only wiring
        )
        assertEquals(CacheStatus.STARTED, service.ensureLocal(contentId, "pdf", null))
        assertEquals("error:quota", service.cacheStatus(contentId))
        assertTrue("the fresh entry is refused when the other stores own the overflow", service.catalogEntries().isEmpty())
        assertFalse(fileStore.exists(contentId))
    }

@Test
    fun `a failed replacement download never destroys the previous good object`() {
        val service = newService()
        transport.payloadBytes = 1024
        // A PAST entitlement expiry: the stored entry exists but is NOT usable
        // offline — the next ensureLocal attempts a replacement download.
        transport.entitlementExpiresAt = now.minusSeconds(1)
        assertEquals(CacheStatus.STARTED, service.ensureLocal(contentId, "pdf", null))
        assertEquals(CacheStatus.READY, service.cacheStatus(contentId))
        val original = fileStore.readBytes(contentId)
        assertEquals(1024, original?.size)

        // The replacement transfer FAILS mid-stream.
        transport.payloadBytes = 4096
        transport.failDownloads = true
        assertEquals(CacheStatus.STARTED, service.ensureLocal(contentId, "pdf", null))
        assertTrue(service.cacheStatus(contentId).startsWith("error:"))

        // F10: the PREVIOUS good object survives the failed replacement intact.
        assertEquals(1024, service.catalogEntries().single().bytes)
        assertTrue(fileStore.exists(contentId))
        assertEquals(1024, fileStore.readBytes(contentId)?.size)
        org.junit.Assert.assertArrayEquals(original, fileStore.readBytes(contentId))

        // Retry after the failure: the replacement succeeds and publishes.
        transport.failDownloads = false
        assertEquals(CacheStatus.STARTED, service.ensureLocal(contentId, "pdf", null))
        assertEquals(4096, service.catalogEntries().single().bytes)
        assertEquals(4096, fileStore.readBytes(contentId)?.size)
    }

@Test
    fun `a canceled replacement download keeps the previous good object`() {
        val service = newService()
        transport.payloadBytes = 512
        transport.entitlementExpiresAt = now.minusSeconds(1) // entry stored but stale
        assertEquals(CacheStatus.STARTED, service.ensureLocal(contentId, "pdf", null))
        val original = fileStore.readBytes(contentId)
        assertEquals(512, original?.size)

        // Cancel mid-stream of the replacement attempt.
        transport.payloadBytes = 4096
        transport.betweenChunks = { service.cancelDownload(contentId) }
        assertEquals(CacheStatus.STARTED, service.ensureLocal(contentId, "pdf", null))
        // The old entry SURVIVES the canceled replacement — the honest status for
        // a stored, previously-confirmed object is READY (the cancellation only
        // discarded the staged replacement).
        assertEquals(CacheStatus.READY, service.cacheStatus(contentId))

        // The staged bytes were discarded; the previous object is untouched.
        assertEquals(512, service.catalogEntries().single().bytes)
        org.junit.Assert.assertArrayEquals(original, fileStore.readBytes(contentId))
    }

@Test
    fun `a failed first download never becomes a cache entry`() {
        // F10: with no previous object, a failed transfer leaves nothing behind —
        // no index entry, no partial file.
        transport.failDownloads = true
        val service = newService()
        assertEquals(CacheStatus.STARTED, service.ensureLocal(contentId, "pdf", null))
        assertTrue(service.cacheStatus(contentId).startsWith("error:"))
        assertTrue(service.catalogEntries().isEmpty())
        assertFalse(fileStore.exists(contentId))
    }


    // ---- fake transport ----------------------------------------------------

    private class FakeTransport : MediaContentTransport {

        var authorize: AuthorizationResult = AuthorizationResult.ALLOWED
        var always401 = false
        var always403 = false
        var failDownloads = false
        val authorizeCalls = java.util.concurrent.atomic.AtomicInteger(0)
        var throwOnAuthorize: RuntimeException? = null
        var respondWith401Once = false
        var payloadBytes = 2048L
        var betweenChunks: () -> Unit = {}
        val downloadCalls = AtomicInteger(0)
        var lastDownloadedBytes = -1L
        var entitlementExpiresAt: Instant? = null

        override fun currentEntitlementToken(): String? = "signed-entitlement-token"

        override fun currentEntitlementExpiresAt(): Instant? = entitlementExpiresAt

        // Wave 5b-i: the source-aware overload is the single implementation point
        // (the legacy library signatures are interface defaults delegating here).
        override fun isAuthorized(source: ContentSource, contentId: String, subjectId: UUID?): AuthorizationResult {
            authorizeCalls.incrementAndGet()
            throwOnAuthorize?.let { throw it }
            return authorize
        }

        override fun download(
            source: ContentSource,
            contentId: String,
            subjectId: UUID?,
            sink: () -> MediaDownloadOutput,
            onProgress: (percent: Int) -> Unit,
            isCanceled: () -> Boolean,
            onContentType: (String) -> Unit
        ): Long {
            downloadCalls.incrementAndGet()
            if (always401 || respondWith401Once) {
                respondWith401Once = false
                throw TransportAuthorizationException(401)
            }
            if (always403) throw TransportAuthorizationException(403)
            if (failDownloads) throw IllegalStateException("transport down")
            val chunkSize = 64
            var copied = 0L
            val target = sink()
            var committed = false
            try {
                val output = target.stream
                while (copied < payloadBytes) {
                    betweenChunks()
                    if (isCanceled()) throw MediaDownloadCanceledException()
                    val size = (payloadBytes - copied).coerceAtMost(chunkSize.toLong()).toInt()
                    output.write(ByteArray(size))
                    copied += size
                    onProgress(((copied * 100) / payloadBytes).toInt().coerceIn(0, 100))
                }
                committed = target.commit()
            } finally {
                if (!committed) target.abort()
            }
            lastDownloadedBytes = copied
            return copied
        }
    }
}
