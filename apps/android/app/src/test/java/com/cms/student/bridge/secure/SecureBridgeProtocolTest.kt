package com.cms.student.bridge.secure

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The secure-bridge protocol validator — the JVM matrix of the fail-closed
 * contract (Owner decision 2026-12: replace the privileged injected interface
 * with a narrowly scoped, typed message channel).
 *
 * Every clause is the NEGATIVE space of an attack the old surface could not
 * express: oversized payloads, non-JSON junk, non-object roots, wrong protocol
 * version, malformed/absent correlation ids, arbitrary capability names
 * (the allowlist), wrong argument types, oversized string arguments smuggled
 * through unknown fields.
 */
class SecureBridgeProtocolTest {

    private val validId = "corr-1234"

    private fun envelope(id: String = validId, cap: String = "shell.info", argsJson: String? = null): String {
        val args = argsJson ?: "{}"
        return """{"v":1,"id":"$id","cap":"$cap","args":$args}"""
    }

    // ===== accepted shapes =====

    @Test
    fun `valid request with no args passes and carries the capability`() {
        val verdict = SecureBridgeProtocol.validate(envelope())
        assertTrue(verdict is SecureBridgeProtocol.Either.Validated)
        val request = (verdict as SecureBridgeProtocol.Either.Validated).request
        assertEquals("shell.info", request.capability)
        assertEquals(validId, request.id)
    }

    @Test
    fun `valid request with string args passes`() {
        val verdict = SecureBridgeProtocol.validate(envelope(cap = "cache.status", argsJson = """{"contentId":"0f8ddc46-6c56-4c85-bf8d-1a2b3c4d5e6f"}"""))
        assertTrue(verdict is SecureBridgeProtocol.Either.Validated)
        val request = (verdict as SecureBridgeProtocol.Either.Validated).request
        assertEquals("0f8ddc46-6c56-4c85-bf8d-1a2b3c4d5e6f", SecureBridgeProtocol.stringArg(request, "contentId"))
    }

    @Test
    fun `valid request with object arg passes`() {
        val verdict = SecureBridgeProtocol.validate(envelope(cap = "identity.publish", argsJson = """{"identityJson":{"fullName":"أحمد","studentNumber":"123"}}"""))
        assertTrue(verdict is SecureBridgeProtocol.Either.Validated)
    }

    @Test
    fun `unknown extra fields are tolerated - forward compatibility`() {
        val verdict = SecureBridgeProtocol.validate(envelope(cap = "shell.info", argsJson = """{"futureField":"x","another":42}"""))
        assertTrue(verdict is SecureBridgeProtocol.Either.Validated)
    }

    @Test
    fun `args omitted entirely is accepted for no-arg capabilities`() {
        val verdict = SecureBridgeProtocol.validate("""{"v":1,"id":"corr-1234","cap":"cache.list"}""")
        assertTrue(verdict is SecureBridgeProtocol.Either.Validated)
    }

    // ===== rejected shapes (fail closed, exact codes) =====

    @Test
    fun `null and blank messages reject with not_json`() {
        for (message in listOf<String?>(null, "", "   ")) {
            assertEquals(SecureBridgeProtocol.Codes.NOT_JSON, rejectionCode(SecureBridgeProtocol.validate(message)))
        }
    }

    @Test
    fun `non-JSON strings reject fail closed`() {
        // "{not json" (unquoted key) and a truncated document are NOT_JSON
        // (strict mode parse failures); a bare word is rejected as a
        // non-object primitive — the security property under test is that
        // EVERY malformed shape is REJECTED, never interpreted.
        assertEquals(SecureBridgeProtocol.Codes.NOT_JSON, rejectionCode(SecureBridgeProtocol.validate("{not json")))
        assertEquals(SecureBridgeProtocol.Codes.NOT_JSON, rejectionCode(SecureBridgeProtocol.validate("{\"v\":1,")))
        assertEquals(SecureBridgeProtocol.Codes.NOT_OBJECT, rejectionCode(SecureBridgeProtocol.validate("hello")))
        assertEquals(SecureBridgeProtocol.Codes.NOT_JSON, rejectionCode(SecureBridgeProtocol.validate("")))
    }

    @Test
    fun `non-object roots reject with not_object`() {
        for (message in listOf("[1,2,3]", "\"a string\"", "42", "true")) {
            assertEquals(SecureBridgeProtocol.Codes.NOT_OBJECT, rejectionCode(SecureBridgeProtocol.validate(message)))
        }
    }

    @Test
    fun `oversized envelope rejects with oversized`() {
        val huge = envelope(cap = "persistence.seal", argsJson = """{"plaintext":"${"a".repeat(SecureBridgeProtocol.MAX_ARG_CHARS + 1)}}"}""")
        assertEquals(SecureBridgeProtocol.Codes.OVERSIZED, rejectionCode(SecureBridgeProtocol.validate(huge)))
        val gigantic = "a".repeat(SecureBridgeProtocol.MAX_MESSAGE_CHARS + 1)
        assertEquals(SecureBridgeProtocol.Codes.OVERSIZED, rejectionCode(SecureBridgeProtocol.validate(gigantic)))
    }

    @Test
    fun `oversized string smuggled through an unknown field rejects`() {
        val args = """{"whatever":"${"b".repeat(SecureBridgeProtocol.MAX_ARG_CHARS + 1)}}"}"""
        assertEquals(SecureBridgeProtocol.Codes.OVERSIZED, rejectionCode(SecureBridgeProtocol.validate(envelope(cap = "shell.info", argsJson = args))))
    }

    @Test
    fun `wrong protocol version rejects`() {
        assertEquals(
            SecureBridgeProtocol.Codes.BAD_VERSION,
            rejectionCode(SecureBridgeProtocol.validate("""{"v":2,"id":"corr-1234","cap":"shell.info"}"""))
        )
        assertEquals(
            SecureBridgeProtocol.Codes.BAD_VERSION,
            rejectionCode(SecureBridgeProtocol.validate("""{"id":"corr-1234","cap":"shell.info"}"""))
        )
    }

    @Test
    fun `correlation id must exist and be bounded`() {
        assertEquals(SecureBridgeProtocol.Codes.MISSING_ID, rejectionCode(SecureBridgeProtocol.validate("""{"v":1,"cap":"shell.info"}""")))
        assertEquals(SecureBridgeProtocol.Codes.BAD_ID, rejectionCode(SecureBridgeProtocol.validate("""{"v":1,"id":"","cap":"shell.info"}""")))
        assertEquals(SecureBridgeProtocol.Codes.BAD_ID, rejectionCode(SecureBridgeProtocol.validate("""{"v":1,"id":"short","cap":"shell.info"}""")))
        assertEquals(
            SecureBridgeProtocol.Codes.BAD_ID,
            rejectionCode(SecureBridgeProtocol.validate("""{"v":1,"id":"${"x".repeat(65)}","cap":"shell.info"}"""))
        )
    }

    @Test
    fun `capability must be in the allowlist`() {
        assertEquals(SecureBridgeProtocol.Codes.MISSING_CAP, rejectionCode(SecureBridgeProtocol.validate("""{"v":1,"id":"corr-1234"}""")))
        assertEquals(
            SecureBridgeProtocol.Codes.UNKNOWN_CAP,
            rejectionCode(SecureBridgeProtocol.validate(envelope(cap = "token.getAccessToken")))
        )
        assertEquals(
            SecureBridgeProtocol.Codes.UNKNOWN_CAP,
            rejectionCode(SecureBridgeProtocol.validate(envelope(cap = "shell")))
        )
        assertEquals(
            SecureBridgeProtocol.Codes.UNKNOWN_CAP,
            rejectionCode(SecureBridgeProtocol.validate(envelope(cap = "file.read")))
        )
        // The allowlist is frozen: its exact names only.
        assertEquals(
            SecureBridgeProtocol.Codes.UNKNOWN_CAP,
            rejectionCode(SecureBridgeProtocol.validate(envelope(cap = "SHELL.INFO")))
        )
    }

    @Test
    fun `required argument must exist with the exact type`() {
        assertEquals(SecureBridgeProtocol.Codes.BAD_ARGS, rejectionCode(SecureBridgeProtocol.validate(envelope(cap = "cache.status", argsJson = "{}"))))
        assertEquals(
            SecureBridgeProtocol.Codes.BAD_ARGS,
            rejectionCode(SecureBridgeProtocol.validate(envelope(cap = "cache.status", argsJson = """{"contentId":42}""")))
        )
        assertEquals(
            SecureBridgeProtocol.Codes.BAD_ARGS,
            rejectionCode(SecureBridgeProtocol.validate(envelope(cap = "cache.status", argsJson = """{"contentId":""}""")))
        )
        assertEquals(
            SecureBridgeProtocol.Codes.BAD_ARGS,
            rejectionCode(SecureBridgeProtocol.validate(envelope(cap = "identity.publish", argsJson = """{"identityJson":"a string not object"}""")))
        )
    }

    @Test
    fun `args must be an object when present`() {
        assertEquals(
            SecureBridgeProtocol.Codes.BAD_ARGS,
            rejectionCode(SecureBridgeProtocol.validate(envelope(cap = "cache.list", argsJson = """["not","object"]""")))
        )
    }

    // ===== reply envelopes =====

    @Test
    fun `success envelope echoes the correlation id and carries the result`() {
        val reply = SecureBridgeProtocol.success(validId, "ready")
        assertTrue(reply.contains("\"id\":\"$validId\""))
        assertTrue(reply.contains("\"ok\":true"))
        assertTrue(reply.contains("\"result\":\"ready\""))
        assertTrue(reply.contains("\"v\":1"))
    }

    @Test
    fun `failure envelope carries the machine code and never echoes a malformed id`() {
        val reply = SecureBridgeProtocol.failure(validId, SecureBridgeProtocol.Codes.OVERSIZED)
        assertTrue(reply.contains("\"ok\":false"))
        assertTrue(reply.contains("\"code\":\"oversized\""))
        assertTrue(reply.contains("\"id\":\"$validId\""))

        val noEcho = SecureBridgeProtocol.failure("bad id!", SecureBridgeProtocol.Codes.OVERSIZED)
        assertTrue("a malformed id is never echoed back", noEcho.contains("\"id\":\"\""))
    }

    @Test
    fun `json escaping in replies is exact - no envelope injection through values`() {
        val evilResult = "x\"},\"injected\":true,\"other\":\""
        val reply = SecureBridgeProtocol.success(validId, evilResult)
        assertNull(Regex("\"injected\":true").find(reply)?.value)
        assertTrue("quotes inside values are escaped", reply.contains("\\\""))
    }

    // ===== helpers =====

    private fun rejectionCode(verdict: SecureBridgeProtocol.Either): String? =
        (verdict as? SecureBridgeProtocol.Either.Rejected)?.rejection?.code
}
