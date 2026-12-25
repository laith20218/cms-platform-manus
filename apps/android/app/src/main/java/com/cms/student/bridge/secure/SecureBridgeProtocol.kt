package com.cms.student.bridge.secure

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.StringReader

/**
 * SECURE MESSAGE BRIDGE — the wire protocol between student-web (inside the
 * hardened shell WebView) and Kotlin over androidx.webkit's
 * `WebViewCompat.addWebMessageListener` (Owner decision, 2026-12 — replaces
 * the privileged `addJavascriptInterface` surface of the shell).
 *
 * This object is the PURE, JVM-testable validator of the protocol: the
 * [androidx.webkit.WebMessageListener] callback ([SecureMessageBridge]) hands
 * every incoming message here BEFORE any capability runs, and a message that
 * does not validate is rejected with a machine-readable error code —
 * fail closed, never an exception, never a guessed interpretation.
 *
 * Wire contract (JSON over string [androidx.webkit.WebMessage]s):
 *
 * Request  (web → native):
 * `{"v":1,"id":"<correlation-id>","cap":"<capability>","args":{...}}`
 *
 * Response (native → web, via the reply proxy):
 * `{"v":1,"id":"<same id>","ok":true,"result":"<capability status string>"}`
 * `{"v":1,"id":"<same id>","ok":false,"code":"<error code>"}`
 *
 * Security invariants this protocol ENFORCES (on top of the WebMessageListener
 * origin/main-frame guarantees, which [SecureMessageBridge] also re-checks —
 * defense in depth):
 *  1. ONE message = ONE request: bounded size, single JSON object, exactly
 *     the envelope keys, protocol version exactly 1.
 *  2. `id` is an opaque correlation token (8..64 chars) — echoed verbatim in
 *     the response, never interpreted, never used as data.
 *  3. `cap` MUST be in the explicit capability allowlist ([Capabilities]) —
 *     there is no generic method invocation, no arbitrary names, no eval.
 *  4. `args` is validated PER CAPABILITY: required fields present, types
 *     exact, lengths bounded by the SAME caps the old bridge enforced (plus a
 *     hard envelope cap). Unknown fields are ignored (forward compatibility),
 *     never rejected — the allowlist, not strictness of the whole shape, is
 *     the security boundary.
 *  5. No URLs, no filesystem paths, no executable code, no tokens ride
 *     `args` — the capability handlers reject anything of the sort; the
 *     validator bounds every string by [MAX_ARG_CHARS] before a handler sees
 *     it.
 */
object SecureBridgeProtocol {

    /** The only protocol version this build speaks. */
    const val PROTOCOL_VERSION = 1

    /** Hard envelope cap: one request must fit in 64 KiB (a generous multiple of the largest legal capability payload). */
    const val MAX_MESSAGE_CHARS = 64 * 1024

    /** Cap for any single string argument (a uniform ceiling above every per-arg cap the handlers enforce). */
    const val MAX_ARG_CHARS = 16 * 384

    /** Correlation id bounds: opaque token, 8..64 chars. */
    private const val MIN_ID_CHARS = 8
    private const val MAX_ID_CHARS = 64

    /** Machine-readable rejection codes (the web client maps them to Arabic copy). */
    object Codes {
        const val OVERSIZED = "oversized"
        const val NOT_JSON = "not_json"
        const val NOT_OBJECT = "not_object"
        const val BAD_VERSION = "bad_version"
        const val MISSING_ID = "missing_id"
        const val BAD_ID = "bad_id"
        const val MISSING_CAP = "missing_cap"
        const val UNKNOWN_CAP = "unknown_capability"
        const val BAD_CAP = "bad_cap"
        const val BAD_ARGS = "bad_args"
        const val DENIED_ORIGIN = "denied_origin"
        const val NOT_MAIN_FRAME = "not_main_frame"
        const val INTERNAL = "internal"
    }

    /** A validated request — exactly one capability with checked arguments. */
    data class Request(
        /** The correlation id, echoed verbatim in the response. */
        val id: String,
        /** The capability to execute. */
        val capability: String,
        /** The validated args object (read-only view; string caps already enforced). */
        val args: JsonObject
    )

    /** A protocol-level rejection — carries the machine code for the reply. */
    data class Rejection(val code: String)

    /** Either a validated request or a rejection — never both, never neither. */
    sealed interface Either {
        data class Validated(val request: Request) : Either
        data class Rejected(val rejection: Rejection) : Either
    }

    enum class ArgType { STRING, OBJECT }

    /**
     * Validates one incoming message string. Returns either a [Request] or a
     * [Rejection] — never throws, never guesses: any deviation from the
     * contract above is a rejection with its exact code.
     */
    fun validate(message: String?): Either {
        if (message == null) return Either.Rejected(Rejection(Codes.NOT_JSON))
        if (message.length > MAX_MESSAGE_CHARS) return Either.Rejected(Rejection(Codes.OVERSIZED))
        if (message.isBlank()) return Either.Rejected(Rejection(Codes.NOT_JSON))
        val root = try {
            // STRICT parsing: Gson's default is LENIENT (it accepts unquoted
            // junk like `{not json` as a partial object) — a hostile payload
            // must never be interpreted by guessing. Strict mode makes every
            // malformed document a NOT_JSON rejection.
            com.google.gson.stream.JsonReader(StringReader(message)).apply {
                // STRICT document mode: JsonParser.parseReader alone is LENIENT
                // (it accepts unquoted junk); strict mode makes every malformed
                // document a parse failure → NOT_JSON.
                setLenient(false)
            }.let { reader ->
                val element = JsonParser.parseReader(reader)
                reader.hasNext() // trailing garbage after a complete document → throw → NOT_JSON
                element
            }
        } catch (_: Exception) {
            return Either.Rejected(Rejection(Codes.NOT_JSON))
        }
        if (!root.isJsonObject) return Either.Rejected(Rejection(Codes.NOT_OBJECT))
        val envelope = root.asJsonObject

        val versionElement = envelope.get("v")?.takeIf { it.isJsonPrimitive } ?: return Either.Rejected(Rejection(Codes.BAD_VERSION))
        if (!versionElement.asJsonPrimitive.isNumber) return Either.Rejected(Rejection(Codes.BAD_VERSION))
        val version = runCatching { versionElement.asInt }.getOrNull()
        if (version != PROTOCOL_VERSION) return Either.Rejected(Rejection(Codes.BAD_VERSION))

        val idElement = envelope.get("id") ?: return Either.Rejected(Rejection(Codes.MISSING_ID))
        if (!idElement.isJsonPrimitive || !idElement.asJsonPrimitive.isString) return Either.Rejected(Rejection(Codes.BAD_ID))
        val id = idElement.asString
        if (id.length < MIN_ID_CHARS || id.length > MAX_ID_CHARS) return Either.Rejected(Rejection(Codes.BAD_ID))

        val capElement = envelope.get("cap") ?: return Either.Rejected(Rejection(Codes.MISSING_CAP))
        if (!capElement.isJsonPrimitive || !capElement.asJsonPrimitive.isString) return Either.Rejected(Rejection(Codes.BAD_CAP))
        val capability = capElement.asString
        val spec = Capabilities.byName(capability) ?: return Either.Rejected(Rejection(Codes.UNKNOWN_CAP))

        val argsElement = envelope.get("args")
        val args: JsonObject = when {
            argsElement == null || argsElement.isJsonNull ->
                if (spec.required.isEmpty()) JsonObject() else return Either.Rejected(Rejection(Codes.BAD_ARGS))
            !argsElement.isJsonObject -> return Either.Rejected(Rejection(Codes.BAD_ARGS))
            else -> argsElement.asJsonObject
        }

        // Per-capability argument validation: required fields present, types
        // exact, string lengths bounded.
        for ((name, type) in spec.required) {
            val value = args.get(name) ?: return Either.Rejected(Rejection(Codes.BAD_ARGS))
            when (type) {
                ArgType.STRING -> {
                    if (!value.isJsonPrimitive || value.isJsonNull) return Either.Rejected(Rejection(Codes.BAD_ARGS))
                    // A STRING arg must be a JSON STRING primitive: Gson's
                    // `asString` stringifies numbers/booleans (contentId: 42
                    // would flow through as "42"), so the primitive kind is
                    // checked explicitly — never a guessed type.
                    if (!value.asJsonPrimitive.isString) return Either.Rejected(Rejection(Codes.BAD_ARGS))
                    val text = value.asString
                    if (text.isEmpty()) return Either.Rejected(Rejection(Codes.BAD_ARGS))
                    if (text.length > MAX_ARG_CHARS) return Either.Rejected(Rejection(Codes.OVERSIZED))
                }
                ArgType.OBJECT -> if (!value.isJsonObject) return Either.Rejected(Rejection(Codes.BAD_ARGS))
            }
        }
        // Every string field in args (required or optional) is hard-capped so a
        // hostile page cannot smuggle an oversized payload through an unknown
        // field name a handler might forward.
        for ((key, value) in args.entrySet()) {
            if (key.length > MAX_ID_CHARS) return Either.Rejected(Rejection(Codes.BAD_ARGS))
            if (value.isJsonPrimitive && !value.isJsonNull) {
                val text = runCatching { value.asString }.getOrNull()
                if (text != null && text.length > MAX_ARG_CHARS) return Either.Rejected(Rejection(Codes.OVERSIZED))
            }
        }

        return Either.Validated(Request(id, capability, args))
    }

    /** Builds the SUCCESS reply envelope for a correlation id + capability result string. */
    fun success(id: String, result: String): String =
        "{\"v\":1,\"id\":${jsonString(id)},\"ok\":true,\"result\":${jsonString(result)}}"

    /** Builds the FAILURE reply envelope for a correlation id + machine code. */
    fun failure(id: String?, code: String): String {
        val safeId = when {
            id == null -> ""
            id.length in MIN_ID_CHARS..MAX_ID_CHARS -> id
            else -> ""
        }
        return "{\"v\":1,\"id\":${jsonString(safeId)},\"ok\":false,\"code\":${jsonString(code)}}"
    }

    private fun jsonString(value: String): String {
        val builder = StringBuilder("\"")
        for (character in value) {
            when {
                character == '"' -> builder.append("\\\"")
                character == '\\' -> builder.append("\\\\")
                character == '\n' -> builder.append("\\n")
                character == '\r' -> builder.append("\\r")
                character == '\t' -> builder.append("\\t")
                character < ' ' -> builder.append("\\u%04x".format(character.code))
                else -> builder.append(character)
            }
        }
        return builder.append('"').toString()
    }

    /** Extracts a required string arg (validated present + capped by [validate]). */
    fun stringArg(request: Request, name: String): String? =
        request.args.get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    /** Extracts an optional string arg (capped when present). */
    fun optionalStringArg(request: Request, name: String): String? =
        request.args.get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    /** Extracts an arbitrary arg element (for capabilities whose handler re-parses its own JSON). */
    fun arg(request: Request, name: String): JsonElement? = request.args.get(name)

    /**
     * The explicit capability allowlist — the ONLY invokable surface. Each
     * entry declares its required arguments. There is deliberately NO generic
     * "invoke", NO URL argument, NO path argument, NO token argument anywhere
     * in the allowlist.
     */
    object Capabilities {
        const val SHELL_INFO = "shell.info"
        const val CACHE_LIST = "cache.list"
        const val CACHE_ENSURE = "cache.ensure"
        const val CACHE_OPEN = "cache.open"
        const val CACHE_STATUS = "cache.status"
        const val CACHE_CANCEL = "cache.cancel"
        const val CACHE_REMOVE = "cache.remove"
        const val CACHE_CLEAR = "cache.clear"
        const val PERSISTENCE_SEAL = "persistence.seal"
        const val PERSISTENCE_UNSEAL = "persistence.unseal"
        const val PACKAGES_LIST = "packages.list"
        const val PACKAGES_DOWNLOAD = "packages.download"
        const val PACKAGES_DOWNLOAD_PRACTICE = "packages.downloadPractice"
        const val PACKAGES_STATUS = "packages.status"
        const val PACKAGES_REQUEST_STATUS = "packages.requestStatus"
        const val PACKAGES_REMOVE = "packages.remove"
        const val PACKAGES_REMOVE_CONFIRMED = "packages.removeConfirmed"
        const val PACKAGES_OPEN = "packages.open"
        const val PACKAGES_REVOCATIONS = "packages.revocations"
        const val PACKAGES_STORAGE_SUMMARY = "packages.storageSummary"
        const val COURSES_LIST = "courses.list"
        const val COURSES_ENSURE = "courses.ensure"
        const val COURSES_STATUS = "courses.status"
        const val COURSES_REMOVE = "courses.remove"
        const val COURSES_OPEN = "courses.open"
        const val SESSION_WEB_ENDED = "session.webEnded"
        const val IDENTITY_PUBLISH = "identity.publish"

        private val registry: Map<String, Map<String, ArgType>> = mapOf(
            SHELL_INFO to emptyMap(),
            CACHE_LIST to emptyMap(),
            CACHE_ENSURE to mapOf("contentId" to ArgType.STRING),
            CACHE_OPEN to mapOf("contentId" to ArgType.STRING),
            CACHE_STATUS to mapOf("contentId" to ArgType.STRING),
            CACHE_CANCEL to mapOf("contentId" to ArgType.STRING),
            CACHE_REMOVE to mapOf("contentId" to ArgType.STRING),
            CACHE_CLEAR to emptyMap(),
            PERSISTENCE_SEAL to mapOf("plaintext" to ArgType.STRING),
            PERSISTENCE_UNSEAL to mapOf("sealed" to ArgType.STRING),
            PACKAGES_LIST to emptyMap(),
            PACKAGES_DOWNLOAD to mapOf("requestJson" to ArgType.STRING),
            PACKAGES_DOWNLOAD_PRACTICE to mapOf("requestJson" to ArgType.STRING),
            PACKAGES_STATUS to mapOf("packageId" to ArgType.STRING),
            PACKAGES_REQUEST_STATUS to mapOf("requestJson" to ArgType.STRING),
            PACKAGES_REMOVE to mapOf("packageId" to ArgType.STRING),
            PACKAGES_REMOVE_CONFIRMED to mapOf("packageId" to ArgType.STRING),
            PACKAGES_OPEN to mapOf("packageId" to ArgType.STRING),
            PACKAGES_REVOCATIONS to emptyMap(),
            PACKAGES_STORAGE_SUMMARY to emptyMap(),
            COURSES_LIST to emptyMap(),
            COURSES_ENSURE to mapOf("episodeJson" to ArgType.STRING),
            COURSES_STATUS to mapOf("episodeId" to ArgType.STRING),
            COURSES_REMOVE to mapOf("episodeId" to ArgType.STRING),
            COURSES_OPEN to mapOf("episodeId" to ArgType.STRING),
            SESSION_WEB_ENDED to emptyMap(),
            IDENTITY_PUBLISH to mapOf("identityJson" to ArgType.OBJECT),
        )

        /** The immutable allowlist names (for tests and logging). */
        val names: Set<String> = registry.keys

        fun byName(name: String): CapabilitySpec? {
            val required = registry[name] ?: return null
            return CapabilitySpec(name, required)
        }
    }

    /** One allowlisted capability with its required-argument shape. */
    data class CapabilitySpec(val name: String, val required: Map<String, ArgType>)
}
