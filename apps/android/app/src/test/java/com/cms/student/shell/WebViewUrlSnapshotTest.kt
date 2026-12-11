package com.cms.student.shell

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Test

class WebViewUrlSnapshotTest {
    @Test
    fun `bridge worker reads published URL snapshot without touching WebView`() {
        val snapshot = WebViewUrlSnapshot()
        snapshot.publish("https://student.example.test/lesson")
        val worker = Executors.newSingleThreadExecutor()
        try {
            val url = worker.submit<String?> { snapshot.current() }.get(2, TimeUnit.SECONDS)
            assertEquals("https://student.example.test/lesson", url)
        } finally {
            worker.shutdownNow()
        }
    }
}
