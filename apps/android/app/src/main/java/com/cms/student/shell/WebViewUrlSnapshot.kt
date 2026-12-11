package com.cms.student.shell

import java.util.concurrent.atomic.AtomicReference

/** Thread-safe URL snapshot; JavaScript bridge threads must never query WebView directly. */
internal class WebViewUrlSnapshot {
    private val value = AtomicReference<String?>(null)

    fun publish(url: String?) {
        value.set(url)
    }

    fun current(): String? = value.get()
}
