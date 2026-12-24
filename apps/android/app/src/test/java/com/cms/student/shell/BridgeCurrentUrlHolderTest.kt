package com.cms.student.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * JVM tests for [BridgeCurrentUrlHolder] — the thread-safe main-frame URL
 * snapshot the two JS bridges read from the JavaBridge background thread.
 *
 * The holder is deliberately a plain [java.util.concurrent.atomic.AtomicReference]
 * wrapper so the WHOLE contract (UI-thread writes, JavaBridge-thread reads,
 * teardown clears) is provable on the JVM with real concurrent threads and no
 * Android types — the project does not use Robolectric, and none is needed
 * here: the production wiring (WebViewHost.onPageStarted → update, bridge →
 * current, Activity.onDestroy → clear) is pinned by
 * [com.cms.student.bridge.BridgeOriginGuardWiringTest] and by the connected
 * BridgeCurrentUrlInstrumentationTest.
 */
class BridgeCurrentUrlHolderTest {

    @Test
    fun `holder starts empty so a fresh screen answers denied`() {
        val holder = BridgeCurrentUrlHolder()
        assertNull(holder.current())
    }

    @Test
    fun `update then current round trips the url`() {
        val holder = BridgeCurrentUrlHolder()
        holder.update("https://app.cms.example.com/dashboard")
        assertEquals("https://app.cms.example.com/dashboard", holder.current())
    }

    @Test
    fun `clear empties the holder so a stale url never becomes an access grant`() {
        val holder = BridgeCurrentUrlHolder()
        holder.update("https://app.cms.example.com/offline-exam/55555555-5555-5555-5555-555555555555")
        holder.clear()
        assertNull(holder.current())
    }

    @Test
    fun `javaBridge-thread reads see only whole urls while the ui thread rewrites`() {
        val holder = BridgeCurrentUrlHolder()
        val allowed = "https://app.cms.example.com/study?tab=bank"
        val otherAllowed = "https://app.cms.example.com/library"
        holder.update(allowed)

        val errors = AtomicInteger(0)
        val observed: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        val pool: ExecutorService = Executors.newFixedThreadPool(5)
        try {
            // JavaBridge-thread stand-ins: poll current() in a tight loop and
            // verify every observation is one of the two WHOLE written values
            // (never a torn/mixed string — AtomicReference guarantees it) and
            // that no read ever throws. No start latch: the reads and the
            // rewrites overlap, which is exactly the production race.
            repeat(4) {
                pool.execute {
                    repeat(2_000) {
                        try {
                            val value = holder.current()
                            if (value != null && value != allowed && value != otherAllowed) {
                                errors.incrementAndGet()
                            }
                            value?.let { observed.add(it) }
                        } catch (_: Throwable) {
                            errors.incrementAndGet()
                        }
                    }
                }
            }
            // UI-thread stand-in: rewrite the URL the whole time.
            pool.execute {
                repeat(2_000) {
                    holder.update(allowed)
                    holder.update(otherAllowed)
                }
            }
        } finally {
            // shutdown() BEFORE awaitTermination() — ExecutorService only
            // terminates after shutdown; awaiting without it always times out.
            pool.shutdown()
        }
        assertTrue("holder traffic did not settle in time", pool.awaitTermination(15, TimeUnit.SECONDS))
        assertEquals("reader threads observed a torn or unexpected url", 0, errors.get())
        assertTrue("concurrent readers must observe at least one url", observed.isNotEmpty())
    }

    @Test
    fun `clear while a javaBridge thread reads never throws`() {
        val holder = BridgeCurrentUrlHolder()
        holder.update("https://app.cms.example.com/")
        val errors = AtomicInteger(0)
        val pool: ExecutorService = Executors.newSingleThreadExecutor()
        try {
            pool.execute {
                repeat(1_000) {
                    try {
                        holder.current()
                    } catch (_: Throwable) {
                        errors.incrementAndGet()
                    }
                }
            }
            repeat(1_000) { holder.clear(); holder.update("https://app.cms.example.com/x") }
        } finally {
            pool.shutdown()
        }
        assertTrue("holder reads did not settle in time", pool.awaitTermination(15, TimeUnit.SECONDS))
        assertEquals(0, errors.get())
    }
}
