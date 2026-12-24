package com.cms.student.security

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.cms.student.media.batch.NativeLibraryFileRow
import com.cms.student.media.batch.NativeLibraryFilePage
import com.cms.student.media.batch.NativeLibraryFileDetail
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.time.Instant
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

/**
 * W1a (2026-12, review finding C1) — the `offline/sync` request body, extracted
 * from [HttpsOfflinePackageClient.sync] into a PURE builder so the JVM tests can
 * pin the exact per-answer wire shape. The body is hand-built field-by-field
 * (never whole-object Gson serialization), which is exactly why this is a
 * reviewed seam: a structured answer field missing from this builder is
 * SILENTLY DROPPED from the wire — the C1 finding was that `orderedOptionIds`
 * would never have reached the server DTO (the bridge/store/coordinator all
 * carried it, the wire did not). Every new structured shape MUST be added here
 * and pinned by a raw-JSON test in OfflineAnswerSyncFlowTest.
 */
internal fun buildOfflineSyncRequestBody(gson: Gson, request: OfflineSyncRequest): JsonObject = JsonObject().apply {
    addProperty("packageId", request.packageId.toString())
    request.examSessionId?.let { addProperty("examSessionId", it.toString()) }
    // F4 — every pending answer rides with its per-type payload (exactly ONE
    // shape per answer, the server's contract) + its stable AttemptKey: an
    // idempotent redelivery acks without a duplicate attempt log, and a new
    // attemptId (an intentional retake) is a new attempt identity.
    add("answers", gson.toJsonTree(request.answers.map { answer ->
        JsonObject().apply {
            addProperty("questionId", answer.questionId.toString())
            addProperty("durationSeconds", answer.durationSeconds)
            addProperty("answeredAt", answer.answeredAt.toString())
            // The server, not the client, calculates correctness. This field is kept false.
            addProperty("isCorrect", false)
            addProperty("attemptKey", answer.effectiveAttemptKey)
            answer.selectedOptionId?.let { addProperty("selectedOptionId", it.toString()) }
            answer.selectedOptionIds?.let { ids ->
                add("selectedOptionIds", gson.toJsonTree(ids.map(UUID::toString)))
            }
            // W1a (C1 fix) — the ORDERED sequence of an Ordering answer, in THE
            // STUDENT'S ORDER (order IS the answer; the server grades the
            // sequence against the expected order). Emitted exactly like the set
            // field above; omitted when the answer carries no ordering payload.
            answer.orderedOptionIds?.takeIf { it.isNotEmpty() }?.let { ids ->
                add("orderedOptionIds", gson.toJsonTree(ids.map(UUID::toString)))
            }
            answer.matchingPairs?.let { pairs ->
                add("matchingPairs", gson.toJsonTree(pairs.map { pair ->
                    JsonObject().apply {
                        addProperty("promptId", pair.promptId.toString())
                        addProperty("targetId", pair.targetId.toString())
                    }
                }))
            }
            answer.essayText?.let { addProperty("essayText", it) }
        }
    }))
}

/**
 * HTTPS-only implementation of every backend endpoint consumed by the Android Offline flow.
 * Callers must invoke it off the Android main thread. Tokens and envelopes are never logged.
 *
 * F12 — a non-null [trustedClock] is ANCHORED after EVERY successful server response
 * (2xx + valid JSON), so every offline expiry decision downstream consumes
 * server-anchored time instead of the device wall clock. The server's HTTP `Date`
 * header is used when present; otherwise the RESPONSE-ARRIVAL wall reading anchors,
 * with the documented tolerance: arrival may differ from the server's time by
 * network latency plus the device↔server skew, both bounded by the ±301 s policy
 * tolerance ([TrustedClock.CLOCK_SKEW_TOLERANCE_SECONDS]) — the anchor's accuracy
 * is within that window on either path.
 *
 * @param certificatePins SPKI SHA-256 pins (Batch 2); empty disables pinning so
 *   debug builds against placeholder domains keep working, non-empty enforces
 *   fail-closed. Release pipelines set OFFLINE_API_SPKI_PINS_MANDATORY=true so an
 *   empty set fails the build + runtime backstop instead (D-PIN closure, 2026-11-24).
 */
class HttpsOfflinePackageClient(
    baseApiUrl: String,
    certificatePins: Set<String> = emptySet(),
    private val trustedClock: TrustedClock? = null
) : IOfflinePackageClient, ISyncClient {
    private val baseUri: URI = normalizeBaseUri(baseApiUrl)
    private val gson = Gson()
    private val pinnedSocketFactory = OfflineCertificatePinning.socketFactoryIfPinned(certificatePins)

    /** Login establishes an in-memory OfflineSession; neither password nor refresh token is persisted here. */
    /**
     * Offline follow-up (Owner decisions, reqs. 13 + 22) — native session exchange:
     * swaps a SHORT-LIVED web access token (JWT) for an ACCESS-ONLY native session
     * bound to the same student + installation (POST auth/native-exchange), with
     * the approved 24-hour lifetime.
     *
     * Security shape:
     *  - The web token is used ONCE, server-side, and never stored on this side;
     *    the response carries NO refresh token, so no long-lived web credential
     *    ever persists inside Kotlin.
     *  - Renewal = a fresh exchange with a FRESH web access token; reuse the
     *    session until it expires — never re-exchange on every request.
     *  - Expiry of this session does NOT lock saved offline content — it only
     *    gates NEW downloads/opens-while-online (the durable offline policy).
     *  - Tokens are never logged and never returned to JavaScript.
     */
    fun exchangeNativeSession(webAccessToken: String, installationId: String): OfflineExchangeSession {
        require(webAccessToken.isNotBlank() && installationId.isNotBlank()) { "Exchange inputs are required" }
        val body = JsonObject().apply { addProperty("webAccessToken", webAccessToken) }
        val response = unauthenticatedRequest("POST", "auth/native-exchange", gson.toJson(body), OfflineRequestHeaders.installation(installationId))
        return OfflineExchangeSession(
            accessToken = response.requiredString("accessToken"),
            studentId = UUID.fromString(response.requiredString("studentId")),
            expiresInSeconds = response.get("expiresIn")?.takeUnless { it.isJsonNull }?.asInt ?: 86_400
        )
    }

    fun login(phone: String, password: String, installationId: String, deviceName: String?): OfflineLoginResult {
        require(phone.isNotBlank() && password.isNotBlank() && installationId.isNotBlank()) { "Login inputs are required" }
        val body = JsonObject().apply {
            addProperty("phone", phone)
            addProperty("password", password)
            addProperty("deviceFingerprint", installationId)
            deviceName?.takeIf(String::isNotBlank)?.let { addProperty("deviceName", it) }
        }
        // Batch 2: the login call carries the same installation identity headers as the
        // web client (the backend rate limiter keys on X-Installation-Id ?? X-Device-Fingerprint).
        val response = unauthenticatedRequest("POST", "auth/login", gson.toJson(body), OfflineRequestHeaders.installation(installationId))
        val accessToken = response.requiredString("accessToken")
        val refreshToken = response.requiredString("refreshToken")
        val studentId = UUID.fromString(response.getAsJsonObject("user")?.requiredString("id")
            ?: throw OfflineTransportException(message = "Login response omitted student identity"))
        return OfflineLoginResult(studentId, accessToken, refreshToken, installationId)
    }

    /** Rotates the token pair via POST auth/refresh (requires the X-Device-Fingerprint header). */
    fun refresh(refreshToken: String, installationId: String): OfflineTokenPair {
        require(refreshToken.isNotBlank() && installationId.isNotBlank()) { "Refresh inputs are required" }
        val body = JsonObject().apply { addProperty("refreshToken", refreshToken) }
        val response = unauthenticatedRequest("POST", "auth/refresh", gson.toJson(body), OfflineRequestHeaders.installation(installationId))
        return OfflineTokenPair(
            accessToken = response.requiredString("accessToken"),
            refreshToken = response.requiredString("refreshToken")
        )
    }

    override fun issueEntitlement(session: OfflineSession): String {
        val response = request("POST", "entitlements/issue", session, null, emptyMap())
        return response.get("token")?.asString?.takeIf(String::isNotBlank)
            ?: throw OfflineTransportException(message = "Entitlement response did not contain a token")
    }

    override fun download(
        session: OfflineSession,
        entitlementToken: String,
        request: OfflinePackageRequest,
        devicePublicKeySpkiBase64: String
    ): OfflinePackageEnvelope = downloadWithProgress(session, entitlementToken, request, devicePublicKeySpkiBase64) { }

    /**
     * Offline completion follow-up — the envelope download reports a truthful
     * percent when the server sends Content-Length: the response body is read in
     * bounded chunks (never a whole-package buffer) and the callback receives the
     * integer percent of the reported length. Without Content-Length the callback
     * simply never fires — the caller keeps its honest indeterminate state.
     */
    /**
     * The student's ENTITLED subject list (GET subjects/my-subjects) — the
     * practice-package download entry point. Bearer-only (no X-Entitlement):
     * the API derives the scopes from the student's active subscriptions.
     * Returns id + Arabic name pairs, newest-auth contract only — never tokens.
     */
    fun mySubjects(session: OfflineSession): List<Pair<java.util.UUID, String>> {
        val response = request("GET", "subjects/my-subjects", session, null, emptyMap())
        val items = response.getAsJsonArray("items") ?: return emptyList()
        return items.mapNotNull { element ->
            runCatching {
                val obj = element.asJsonObject
                val id = java.util.UUID.fromString(obj.get("id").asString)
                id to (obj.get("nameAr")?.takeUnless { it.isJsonNull }?.asString ?: "")
            }.getOrNull()
        }
    }

    /**
     * contentVersion 3 — the offline PRACTICE package download: same transport,
     * headers, and envelope contract as [downloadWithProgress], scoped to
     * SUBJECT-ONLY practice issuance (POST offline/practice/download). The
     * practice payload carries the offline answer key + explanations; its
     * synced activity lands in PRACTICE history only (never an official exam
     * record) — the practice sync endpoint, not offline/sync, handles it.
     */
    override fun downloadPracticeWithProgress(
        session: OfflineSession,
        entitlementToken: String,
        subjectId: java.util.UUID,
        devicePublicKeySpkiBase64: String,
        onProgress: (Int) -> Unit
    ): OfflinePackageEnvelope {
        require(entitlementToken.isNotBlank()) { "Entitlement token is required" }
        require(devicePublicKeySpkiBase64.isNotBlank()) { "Android package public key is required" }
        val body = JsonObject().apply {
            addProperty("subjectId", subjectId.toString())
        }
        val response = request(
            "POST",
            "offline/practice/download",
            session,
            gson.toJson(body),
            mapOf(
                "X-Entitlement" to entitlementToken,
                "X-Idempotency-Key" to java.util.UUID.randomUUID().toString(),
                "X-Offline-Package-Public-Key" to devicePublicKeySpkiBase64
            ),
            onProgress = onProgress
        )
        return parseEnvelope(response)
    }

    /**
     * Offline practice-history sync (Owner decision 2026-12): posts the
     * package's answers to the PRACTICE sync endpoint — the records land in
     * PracticeSession/PracticeAnswer ONLY (the API contract isolates them from
     * every official exam/grade surface). Per-answer acknowledgments in
     * submission order; the same OfflineAnswer structured payloads the legacy
     * exam sync carries, serialized here in the ONLINE practice wire shape
     * (single id / JSON array / JSON pairs / essay text / ordered array).
     */
    override fun syncPractice(
        session: OfflineSession,
        packageId: java.util.UUID,
        answers: List<OfflineAnswer>
    ): OfflinePracticeSyncResult {
        val answersArray = JsonArray().apply {
            answers.forEach { answer ->
                add(JsonObject().apply {
                    addProperty("questionId", answer.questionId.toString())
                    addProperty("selectedAnswer", practiceSelectedAnswerOf(answer))
                    addProperty("answeredAt", answer.answeredAt.toString())
                    addProperty("durationSeconds", answer.durationSeconds)
                    answer.attemptKey?.takeIf { it.isNotBlank() }?.let { addProperty("attemptKey", it) }
                })
            }
        }
        val body = JsonObject().apply {
            addProperty("packageId", packageId.toString())
            add("answers", answersArray)
        }
        val response = request(
            "POST",
            "offline/practice/sync",
            session,
            gson.toJson(body),
            mapOf("X-Idempotency-Key" to java.util.UUID.randomUUID().toString())
        )
        return OfflinePracticeSyncResult(
            totalSubmitted = response.requiredInt("totalSubmitted"),
            accepted = response.requiredInt("accepted"),
            rejected = response.requiredInt("rejected"),
            results = response.getAsJsonArray("results")?.mapNotNull { element ->
                if (!element.isJsonObject) null
                else element.asJsonObject.let { result ->
                    runCatching {
                        OfflinePracticeAnswerAck(
                            questionId = java.util.UUID.fromString(result.requiredString("questionId")),
                            accepted = result.get("accepted")?.takeUnless { it.isJsonNull }?.asBoolean ?: false,
                            isCorrect = result.get("isCorrect")?.takeUnless { it.isJsonNull }?.asBoolean,
                            reason = result.get("reason")?.takeUnless { it.isJsonNull }?.asString
                        )
                    }.getOrNull()
                }
            } ?: emptyList()
        )
    }

    /**
     * Maps one stored offline answer to the ONLINE practice `selectedAnswer`
     * wire string (exactly the shape the server grades): single option id,
     * JSON id array (set semantics), JSON pairs array, essay text, or ordered
     * JSON array (sequence semantics).
     */
    private fun practiceSelectedAnswerOf(answer: OfflineAnswer): String {
        answer.selectedOptionId?.let { return it.toString() }
        answer.selectedOptionIds?.let { ids -> return gson.toJson(ids.map { it.toString() }) }
        answer.matchingPairs?.let { pairs ->
            return gson.toJson(pairs.map { pair ->
                mapOf("promptId" to pair.promptId.toString(), "targetId" to pair.targetId.toString())
            })
        }
        answer.essayText?.let { return it }
        answer.orderedOptionIds?.let { ids -> return gson.toJson(ids.map { it.toString() }) }
        return ""
    }

    override fun downloadWithProgress(
        session: OfflineSession,
        entitlementToken: String,
        request: OfflinePackageRequest,
        devicePublicKeySpkiBase64: String,
        onProgress: (Int) -> Unit
    ): OfflinePackageEnvelope {
        require(entitlementToken.isNotBlank()) { "Entitlement token is required" }
        require(devicePublicKeySpkiBase64.isNotBlank()) { "Android package public key is required" }
        val body = JsonObject().apply {
            // F8: exam-only requests omit subjectId — the server derives the subject
            // from the (published) exam and validates the scope.
            request.subjectId?.let { addProperty("subjectId", it.toString()) }
            request.examId?.let { addProperty("examId", it.toString()) }
        }
        val response = request(
            "POST",
            "offline/download",
            session,
            gson.toJson(body),
            mapOf(
                "X-Entitlement" to entitlementToken,
                "X-Idempotency-Key" to request.idempotencyKey,
                "X-Offline-Package-Public-Key" to devicePublicKeySpkiBase64
            ),
            onProgress = onProgress
        )
        return parseEnvelope(response)
    }

    /**
     * Offline audio players — the server's saved listening position for one
     * media asset (GET media/{assetType}/{assetId}/progress). Requires the
     * signed-entitlement header pair; 204 (no progress yet) answers null.
     * Offline/transport failures answer null — the local saved position stays
     * authoritative.
     */
    fun mediaServerPosition(session: OfflineSession, entitlementToken: String, assetType: String, assetId: java.util.UUID): Int? {
        val response = mediaRequestOrNull(session, entitlementToken, "GET", "media/$assetType/$assetId/progress", null)
            ?: return null
        return response.get("lastPositionSeconds")?.takeUnless { it.isJsonNull }?.asInt
    }

    /**
     * Offline audio players — pushes the saved listening position
     * (POST media/{assetType}/{assetId}/progress, body
     * `{ positionSeconds, durationSeconds }`). Honest failure: false keeps
     * the LOCAL position authoritative; the next online pass retries.
     */
    fun mediaSaveProgress(
        session: OfflineSession,
        entitlementToken: String,
        assetType: String,
        assetId: java.util.UUID,
        positionSeconds: Int,
        durationSeconds: Int
    ): Boolean {
        val body = JsonObject().apply {
            addProperty("positionSeconds", positionSeconds.coerceAtLeast(0))
            if (durationSeconds > 0) addProperty("durationSeconds", durationSeconds)
        }
        return mediaRequestOrNull(session, entitlementToken, "POST", "media/$assetType/$assetId/progress", gson.toJson(body)) != null
    }

    /**
     * Offline audio players — pushes ONE local bookmark
     * (POST media/{assetType}/{assetId}/bookmarks, body
     * `{ startSeconds, endSeconds, label }`). True only on the server's 2xx
     * — the caller flips its synced flag EXACTLY then (never before).
     */
    fun mediaCreateBookmark(
        session: OfflineSession,
        entitlementToken: String,
        assetType: String,
        assetId: java.util.UUID,
        startSeconds: Int,
        endSeconds: Int,
        label: String
    ): Boolean {
        val body = JsonObject().apply {
            addProperty("startSeconds", startSeconds.coerceAtLeast(0))
            addProperty("endSeconds", endSeconds.coerceAtLeast(startSeconds.coerceAtLeast(0)))
            addProperty("label", label)
        }
        return mediaRequestOrNull(session, entitlementToken, "POST", "media/$assetType/$assetId/bookmarks", gson.toJson(body)) != null
    }

    /**
     * Shared transport for the media progress/bookmarks calls. Unlike
     * [request] this path TOLERATES an empty 204 (the GET-progress contract)
     * and returns null for it; any non-2xx also answers null (honest failure,
     * the caller keeps its local state).
     */
    private fun mediaRequestOrNull(
        session: OfflineSession,
        entitlementToken: String,
        method: String,
        path: String,
        body: String?
    ): JsonObject? {
        if (session.accessToken.isBlank() || session.installationId.isBlank() || entitlementToken.isBlank()) return null
        val url = baseUri.resolve(path).toURL()
        val connection = (url.openConnection() as? HttpsURLConnection)
            ?: throw OfflineTransportException(message = "Media playback transport requires HTTPS")
        try {
            connection.requestMethod = method
            connection.instanceFollowRedirects = false
            connection.connectTimeout = CONNECT_TIMEOUT_MILLIS
            connection.readTimeout = READ_TIMEOUT_MILLIS
            connection.useCaches = false
            connection.setRequestProperty("Accept", "application/json")
            OfflineCertificatePinning.applyTo(connection, pinnedSocketFactory)
            OfflineRequestHeaders.authenticated(session).forEach { (name, value) ->
                connection.setRequestProperty(name, value)
            }
            connection.setRequestProperty("X-Entitlement", entitlementToken)
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.outputStream.bufferedWriter(Charsets.UTF_8).use { it.write(body) }
            }
            val code = connection.responseCode
            connection.errorStream?.close()
            if (code == 204) return null
            if (code !in 200..299) return null
            val text = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            anchorFromServerResponse(connection)
            if (text.isBlank()) return null
            return runCatching {
                JsonParser.parseString(text).takeIf { it.isJsonObject }?.asJsonObject
            }.getOrNull()
        } catch (error: OfflineTransportException) {
            throw error
        } catch (error: Exception) {
            throw OfflineTransportException(cause = error, message = "Media playback HTTPS transport failed")
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Offline question-bank — adds one QUESTION favorite server-side
     * (POST favorites, body `{questionId}`). Requires the signed-entitlement
     * header pair (X-Entitlement + X-Installation-Id, validated against the
     * student). Idempotent by contract: 201 (new) or 200 (already present)
     * both answer true; a transport/4xx/5xx failure answers false and the
     * caller keeps its local desired-op queued (honest retry).
     */
    fun addQuestionFavorite(session: OfflineSession, entitlementToken: String, questionId: java.util.UUID): Boolean =
        favoriteRequest(session, entitlementToken, "POST", "favorites", questionId)

    /**
     * Offline question-bank — removes one QUESTION favorite server-side
     * (DELETE favorites/questions/{id}). Idempotent by contract (204 both when
     * present and when already gone). Same honest-failure semantics as
     * [addQuestionFavorite].
     */
    fun removeQuestionFavorite(session: OfflineSession, entitlementToken: String, questionId: java.util.UUID): Boolean =
        favoriteRequest(session, entitlementToken, "DELETE", "favorites/questions/$questionId", questionId)

    /**
     * Shared transport for the two favorites ops. Unlike [request] this path
     * TOLERATES an empty 204 response (the DELETE contract) and never tries
     * to parse a JSON body — only the status decides. 2xx = confirmed;
     * anything else keeps the caller's queued op untouched.
     */
    private fun favoriteRequest(
        session: OfflineSession,
        entitlementToken: String,
        method: String,
        path: String,
        questionId: java.util.UUID
    ): Boolean {
        if (session.accessToken.isBlank() || session.installationId.isBlank() || entitlementToken.isBlank()) {
            return false
        }
        val url = baseUri.resolve(path).toURL()
        val connection = (url.openConnection() as? HttpsURLConnection)
            ?: throw OfflineTransportException(message = "Favorites transport requires HTTPS")
        try {
            connection.requestMethod = method
            connection.instanceFollowRedirects = false
            connection.connectTimeout = CONNECT_TIMEOUT_MILLIS
            connection.readTimeout = READ_TIMEOUT_MILLIS
            connection.useCaches = false
            connection.setRequestProperty("Accept", "application/json")
            OfflineCertificatePinning.applyTo(connection, pinnedSocketFactory)
            OfflineRequestHeaders.authenticated(session).forEach { (name, value) ->
                connection.setRequestProperty(name, value)
            }
            connection.setRequestProperty("X-Entitlement", entitlementToken)
            if (method == "POST") {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.outputStream.bufferedWriter(Charsets.UTF_8).use {
                    it.write(gson.toJson(JsonObject().apply { addProperty("questionId", questionId.toString()) }))
                }
            }
            val code = connection.responseCode
            connection.errorStream?.close()
            if (code !in 200..299) return false
            // F12 — a confirmed favorites call is a successful server response:
            // re-anchor the trusted clock.
            anchorFromServerResponse(connection)
            return true
        } catch (error: OfflineTransportException) {
            throw error
        } catch (error: Exception) {
            throw OfflineTransportException(cause = error, message = "Favorites HTTPS transport failed")
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Offline library batch-download — the student's ENTITLED subject list
     * (GET subjects/my-subjects). Bearer-only (no X-Entitlement): the API
     * derives the scopes from the student's active subscriptions. Returns
     * id + Arabic name pairs, newest-auth contract only — never tokens.
     */
    fun mySubjects(session: OfflineSession): List<Pair<java.util.UUID, String>> {
        val response = request("GET", "subjects/my-subjects", session, null, emptyMap())
        val items = response.getAsJsonArray("items") ?: return emptyList()
        return items.mapNotNull { element ->
            runCatching {
                val obj = element.asJsonObject
                val id = java.util.UUID.fromString(obj.get("id").asString)
                id to (obj.get("nameAr")?.takeUnless { it.isJsonNull }?.asString ?: "")
            }.getOrNull()
        }
    }

    /**
     * Offline library batch-download — one subject's LIBRARY FILE LIST
     * (GET library/subject/{subjectId}?page&pageSize, X-Entitlement gated
     * against that subject). Returns the paged rows the batch screen
     * renders: id / PascalCase type / title / bytes / pagesCount.
     */
    fun librarySubjectFiles(
        session: OfflineSession,
        entitlementToken: String,
        subjectId: java.util.UUID,
        page: Int,
        pageSize: Int
    ): NativeLibraryFilePage {
        val response = request(
            "GET",
            "library/subject/$subjectId?page=$page&pageSize=$pageSize",
            session,
            null,
            mapOf("X-Entitlement" to entitlementToken)
        )
        val items = response.getAsJsonArray("items") ?: java.util.Collections.emptyList()
        val rows = items.mapNotNull { element ->
            runCatching {
                val obj = element.asJsonObject
                NativeLibraryFileRow(
                    id = java.util.UUID.fromString(obj.get("id").asString),
                    apiType = obj.get("type")?.takeUnless { it.isJsonNull }?.asString ?: "",
                    title = obj.get("title")?.takeUnless { it.isJsonNull }?.asString ?: "",
                    bytes = obj.get("fileSize")?.takeUnless { it.isJsonNull }?.asLong
                )
            }.getOrNull()
        }
        val total = response.get("total")?.takeUnless { it.isJsonNull }?.asInt ?: rows.size
        return NativeLibraryFilePage(rows, total)
    }

    /**
     * Offline library batch-download — one file's DETAIL (GET library/{id},
     * X-Entitlement gated) — the batch screen resolves the file's MIME
     * (`fileFormat`) so the cache downloads under the RIGHT MediaKind, exactly
     * the way the web bulk flow resolves types before ensureLocal.
     */
    fun libraryFileDetail(
        session: OfflineSession,
        entitlementToken: String,
        fileId: java.util.UUID
    ): NativeLibraryFileDetail? {
        val response = runCatching {
            request(
                "GET",
                "library/$fileId",
                session,
                null,
                mapOf("X-Entitlement" to entitlementToken)
            )
        }.getOrNull() ?: return null
        return NativeLibraryFileDetail(
            id = fileId,
            title = response.get("title")?.takeUnless { it.isJsonNull }?.asString,
            mime = response.get("fileFormat")?.takeUnless { it.isJsonNull }?.asString,
            subjectId = response.get("subjectId")?.takeUnless { it.isJsonNull }?.asString
                ?.let { runCatching { java.util.UUID.fromString(it) }.getOrNull() }
        )
    }

    override fun sync(session: OfflineSession, request: OfflineSyncRequest): OfflineSyncResult {
        // W1a — the body rides through the pure builder so the wire shape has
        // exactly one implementation (and its C1 regression test pins it).
        val body = buildOfflineSyncRequestBody(gson, request)
        val response = request(
            "POST",
            "offline/sync",
            session,
            gson.toJson(body),
            mapOf("X-Idempotency-Key" to request.idempotencyKey)
        )
        return OfflineSyncResult(
            totalSynced = response.requiredInt("totalSynced"),
            successCount = response.requiredInt("successCount"),
            failedCount = response.requiredInt("failedCount"),
            errors = response.getAsJsonArray("errors")?.mapNotNull { if (it.isJsonPrimitive) it.asString else null } ?: emptyList(),
            // F4 — per-answer acknowledgments, submission order (absent on a pre-F4 server).
            answerResults = response.getAsJsonArray("answerResults")?.mapNotNull { element ->
                if (!element.isJsonObject) null
                else element.asJsonObject.let { result ->
                    runCatching {
                        OfflineAnswerResult(
                            questionId = UUID.fromString(result.requiredString("questionId")),
                            accepted = result.get("accepted")?.takeUnless { it.isJsonNull }?.asBoolean ?: false,
                            reason = result.get("reason")?.takeUnless { it.isJsonNull }?.asString
                        )
                    }.getOrNull()
                }
            }
        )
    }

    fun status(session: OfflineSession, packageId: UUID): OfflinePackageStatus {
        val response = request("GET", "offline/packages/$packageId/status", session, null, emptyMap())
        return OfflinePackageStatus(
            packageId = UUID.fromString(response.requiredString("packageId")),
            status = response.requiredString("status"),
            expiresAt = Instant.parse(response.requiredString("expiresAt")),
            revokedAt = response.get("revokedAt")?.takeUnless { it.isJsonNull }?.asString?.let(Instant::parse),
            confirmedAt = Instant.parse(response.requiredString("confirmedAt")),
            // Offline follow-up (req. 17): the authoritative revocation source —
            // "student" | "admin" | null (absent on older APIs = unknown, never admin).
            revocationSource = response.get("revocationSource")?.takeUnless { it.isJsonNull }?.asString
        )
    }

    private fun unauthenticatedRequest(method: String, relativePath: String, body: String, headers: Map<String, String>): JsonObject {
        val url = baseUri.resolve(relativePath).toURL()
        val connection = (url.openConnection() as? HttpsURLConnection)
            ?: throw OfflineTransportException(message = "Authentication transport requires HTTPS")
        try {
            connection.requestMethod = method
            connection.instanceFollowRedirects = false
            connection.connectTimeout = CONNECT_TIMEOUT_MILLIS
            connection.readTimeout = READ_TIMEOUT_MILLIS
            connection.useCaches = false
            connection.doOutput = true
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            OfflineCertificatePinning.applyTo(connection, pinnedSocketFactory)
            headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            connection.outputStream.bufferedWriter(Charsets.UTF_8).use { it.write(body) }
            val code = connection.responseCode
            if (code !in 200..299) {
                connection.errorStream?.close()
                throw OfflineTransportException(code, "Authentication endpoint rejected request with HTTP $code")
            }
            val text = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val parsed = JsonParser.parseString(text).takeIf { it.isJsonObject }?.asJsonObject
                ?: throw OfflineTransportException(code, "Authentication endpoint returned invalid JSON")
            anchorFromServerResponse(connection)
            return parsed
        } catch (error: OfflineTransportException) {
            throw error
        } catch (error: Exception) {
            throw OfflineTransportException(cause = error, message = "Authentication HTTPS transport failed")
        } finally {
            connection.disconnect()
        }
    }

    private fun request(
        method: String,
        relativePath: String,
        session: OfflineSession,
        body: String?,
        extraHeaders: Map<String, String>,
        onProgress: ((Int) -> Unit)? = null
    ): JsonObject {
        if (session.accessToken.isBlank() || session.installationId.isBlank()) {
            throw OfflineTransportException(message = "Authenticated installation session is required")
        }
        val url = baseUri.resolve(relativePath).toURL()
        val connection = (url.openConnection() as? HttpsURLConnection)
            ?: throw OfflineTransportException(message = "Offline transport requires HTTPS")
        try {
            connection.requestMethod = method
            connection.instanceFollowRedirects = false
            connection.connectTimeout = CONNECT_TIMEOUT_MILLIS
            connection.readTimeout = READ_TIMEOUT_MILLIS
            connection.useCaches = false
            connection.setRequestProperty("Accept", "application/json")
            OfflineCertificatePinning.applyTo(connection, pinnedSocketFactory)
            // Batch 2: single place — Authorization: Bearer + X-Installation-Id +
            // X-Device-Fingerprint (compat) for every authenticated offline/API call.
            OfflineRequestHeaders.authenticated(session).forEach { (name, value) ->
                connection.setRequestProperty(name, value)
            }
            extraHeaders.forEach { (name, value) ->
                if (value.isBlank()) throw OfflineTransportException(message = "Required Offline request header is blank")
                connection.setRequestProperty(name, value)
            }
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.outputStream.bufferedWriter(Charsets.UTF_8).use { it.write(body) }
            }
            val code = connection.responseCode
            if (code !in 200..299) {
                connection.errorStream?.close()
                throw OfflineTransportException(code, "Offline endpoint rejected request with HTTP $code")
            }
            val contentType = connection.contentType.orEmpty().lowercase()
            if (!contentType.startsWith("application/json")) throw OfflineTransportException(code, "Offline endpoint returned an unexpected content type")
            val text = readBody(connection, onProgress)
            val parsed = JsonParser.parseString(text).takeIf { it.isJsonObject }?.asJsonObject
                ?: throw OfflineTransportException(code, "Offline endpoint returned an invalid JSON object")
            anchorFromServerResponse(connection)
            return parsed
        } catch (error: OfflineTransportException) {
            throw error
        } catch (error: Exception) {
            throw OfflineTransportException(cause = error, message = "Offline HTTPS transport failed")
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Offline completion follow-up — bounded-chunk body read. A null callback keeps
     * the simple readText path; a progress callback reads 64 KiB chunks and, when
     * the server sent Content-Length, reports the integer percent (monotonic —
     * only forward moves reach the callback).
     */
    private fun readBody(connection: HttpsURLConnection, onProgress: ((Int) -> Unit)?): String {
        val stream = connection.inputStream
        if (onProgress == null) {
            return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        }
        val total = connection.contentLengthLong
        if (total <= 0L) {
            // No Content-Length: an honest indeterminate download — the callback
            // never fires with a made-up percent.
            return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        }
        val buffer = ByteArray(64 * 1024)
        val payload = java.io.ByteArrayOutputStream()
        var read = 0L
        var lastPercent = -1
        stream.use { input ->
            while (true) {
                val chunk = input.read(buffer)
                if (chunk < 0) break
                payload.write(buffer, 0, chunk)
                read += chunk
                val percent = ((read * 100) / total).toInt().coerceIn(0, 100)
                if (percent > lastPercent) {
                    lastPercent = percent
                    onProgress(percent)
                }
            }
        }
        return payload.toString("UTF-8")
    }

    /**
     * F12 — anchors the trusted clock after every successful server response.
     * Server `Date` header when present (whole-second resolution — within the
     * ±301 s policy tolerance); else the response-arrival wall reading with the
     * same documented tolerance. Never throws: an anchoring failure must not
     * fail an otherwise-successful interaction; an un-anchored clock simply
     * denies the offline paths closed until the next anchor succeeds.
     */
    private fun anchorFromServerResponse(connection: HttpsURLConnection) {
        val clock = trustedClock ?: return
        val serverDateMillis = connection.date
        val serverTime = if (serverDateMillis > 0) {
            Instant.ofEpochMilli(serverDateMillis)
        } else {
            Instant.now()
        }
        runCatching { clock.anchor(serverTime) }
    }

    private fun parseEnvelope(response: JsonObject): OfflinePackageEnvelope {
        val manifestObject = response.getAsJsonObject("manifest")
            ?: throw OfflineTransportException(message = "Offline download response omitted manifest")
        val manifest = OfflinePackageManifest(
            packageId = UUID.fromString(manifestObject.requiredString("packageId")),
            userId = UUID.fromString(manifestObject.requiredString("userId")),
            installationId = manifestObject.requiredString("installationId"),
            contentVersion = manifestObject.requiredInt("contentVersion"),
            allowedSubjects = manifestObject.getAsJsonArray("allowedSubjects")?.map { UUID.fromString(it.asString) } ?: emptyList(),
            issuedAt = Instant.parse(manifestObject.requiredString("issuedAt")),
            expiresAt = Instant.parse(manifestObject.requiredString("expiresAt")),
            nonceBase64Url = manifestObject.requiredString("nonceBase64Url"),
            aadHashBase64Url = manifestObject.requiredString("aadHashBase64Url"),
            signatureBase64Url = manifestObject.requiredString("signatureBase64Url")
        )
        val envelope = OfflinePackageEnvelope(
            manifest = manifest,
            ciphertextBase64Url = response.requiredString("ciphertextBase64Url"),
            tagBase64Url = response.requiredString("tagBase64Url"),
            wrappedKeyBase64Url = response.requiredString("wrappedKeyBase64Url"),
            keyReleaseToken = response.requiredString("keyReleaseToken")
        )
        if (manifest.packageId != UUID.fromString(response.requiredString("packageId"))) {
            throw OfflineTransportException(message = "Offline response package identifier mismatch")
        }
        return envelope
    }

    private fun JsonObject.requiredString(name: String): String = get(name)?.takeUnless { it.isJsonNull }?.asString?.takeIf(String::isNotBlank)
        ?: throw OfflineTransportException(message = "Offline JSON field '$name' is missing")

    private fun JsonObject.requiredInt(name: String): Int = get(name)?.takeUnless { it.isJsonNull }?.asInt
        ?: throw OfflineTransportException(message = "Offline JSON field '$name' is missing")

    private fun normalizeBaseUri(value: String): URI {
        val parsed = URI(value.trim().let { if (it.endsWith('/')) it else "$it/" })
        require(parsed.scheme == "https" && !parsed.host.isNullOrBlank() && parsed.userInfo == null) { "Offline API base URL must be an absolute HTTPS URL" }
        return parsed
    }

    private companion object {
        const val CONNECT_TIMEOUT_MILLIS = 10_000
        const val READ_TIMEOUT_MILLIS = 15_000
    }
}

/** Authenticated status endpoint adapter consumed by OfflineRevocationRefresher. */
class AuthenticatedOfflinePackageStatusApi(
    private val client: HttpsOfflinePackageClient,
    private val sessionProvider: () -> OfflineSession?
) : OfflinePackageStatusApi {
    override fun getStatus(packageId: UUID, installationId: String): OfflinePackageStatus {
        val session = sessionProvider() ?: throw OfflineTransportException(message = "Offline session is unavailable")
        if (session.installationId != installationId) throw OfflineTransportException(message = "Offline status installation mismatch")
        return client.status(session, packageId)
    }
}
