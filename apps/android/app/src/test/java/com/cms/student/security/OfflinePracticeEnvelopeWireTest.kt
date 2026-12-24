package com.cms.student.security

import com.google.gson.Gson
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflinePracticeEnvelopeWireTest {
    private val gson = Gson()

    @Test
    fun `accepts only practice envelope with supported schema version`() {
        val supported = gson.fromJson(
            """{"kind":"practice","schemaVersion":3,"questions":[]}""",
            OfflinePracticeEnvelopeWire::class.java
        )
        assertTrue(supported.hasSupportedSchema)

        val missingVersion = gson.fromJson(
            """{"kind":"practice","questions":[]}""",
            OfflinePracticeEnvelopeWire::class.java
        )
        assertFalse(missingVersion.hasSupportedSchema)

        val futureVersion = gson.fromJson(
            """{"kind":"practice","schemaVersion":4,"questions":[]}""",
            OfflinePracticeEnvelopeWire::class.java
        )
        assertFalse(futureVersion.hasSupportedSchema)

        val wrongKind = gson.fromJson(
            """{"kind":"exam","schemaVersion":3,"questions":[]}""",
            OfflinePracticeEnvelopeWire::class.java
        )
        assertFalse(wrongKind.hasSupportedSchema)
    }
}
