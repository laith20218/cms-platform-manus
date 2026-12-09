package com.cms.student.bridge

import com.google.gson.JsonParser
import java.time.Instant
import java.util.UUID

/**
 * Offline completion follow-up — the PURE decisions behind the native offline
 * surfaces (JVM-testable; the Activities only render what these decide).
 *
 *  - [StoredPackageOpenFallback] (Owner decision 12): when the exam WEBVIEW
 *    cannot load (no connectivity), a stored, unexpired, non-revoked package
 *    still opens through the NATIVE fallback exam player — the saved copy is
 *    never held hostage to a network-loaded page.
 *  - [LogoutWipeImpact] (Owner decision 9): the native logout wipes this
 *    installation's offline content; the student must be warned FIRST whenever
 *    anything would be lost (saved content or unsynced answers), and only an
 *    explicit confirmation proceeds.
 *  - [StudentIdentity] (Owner decision 10): the name/student-number pair the
 *    web page publishes for the native WATERMARK — validated, never trusted
 *    beyond display, and only ever rendered as the tiled overlay.
 */
object OfflineOpenDecisions {

    /** The native-exam fallback verdict for a stored package record. */
    sealed interface StoredPackageOpenFallback {
        /** Open the native exam player for this subject scope. */
        data class OpenOffline(val packageId: UUID, val subjectId: UUID) : StoredPackageOpenFallback

        /** Honest refusals (the reasons the webview error overlay also names). */
        data class Refused(val reason: Reason) : StoredPackageOpenFallback

        enum class Reason { EXPIRED, REVOKED, NO_SUBJECT_SCOPE }
    }

    /**
     * Mirrors [com.cms.student.bridge.OfflinePackageBridgeService.openOfflineExam]'s
     * guards: expiry by the effective clock, server-confirmed revocation, and a
     * non-empty subject scope (the native player needs one subject id).
     */
    fun openFallback(
        packageId: UUID,
        lastConfirmedStatus: com.cms.student.security.RevocationStatus,
        expiresAt: Instant,
        allowedSubjects: List<UUID>,
        now: Instant
    ): StoredPackageOpenFallback = when {
        lastConfirmedStatus == com.cms.student.security.RevocationStatus.REVOKED ->
            StoredPackageOpenFallback.Refused(StoredPackageOpenFallback.Reason.REVOKED)
        !expiresAt.isAfter(now) ->
            StoredPackageOpenFallback.Refused(StoredPackageOpenFallback.Reason.EXPIRED)
        allowedSubjects.isEmpty() ->
            StoredPackageOpenFallback.Refused(StoredPackageOpenFallback.Reason.NO_SUBJECT_SCOPE)
        else -> StoredPackageOpenFallback.OpenOffline(packageId, allowedSubjects.first())
    }

    // =====================================================================
    // Owner decision 9 — the native logout wipe warning
    // =====================================================================

    /** The counted offline losses a native logout would cause. */
    data class WipeImpactCounts(
        val savedPackages: Int,
        val pendingAnswers: Int,
        val cachedFiles: Int,
        val downloadedEpisodes: Int
    ) {
        val anythingSaved: Boolean get() = savedPackages > 0 || cachedFiles > 0 || downloadedEpisodes > 0
        val needsConfirmation: Boolean get() = anythingSaved || pendingAnswers > 0
    }

    /**
     * The Arabic confirmation message for the native logout dialog. Mirrors the
     * WEB logout guard's semantics: warn about the unsynced answers AND the
     * saved offline content; only the explicit destructive button proceeds.
     */
    fun logoutWipeMessage(counts: WipeImpactCounts): String {
        val losses = mutableListOf<String>()
        if (counts.pendingAnswers > 0) losses.add("إجابات بانتظار المزامنة: ${counts.pendingAnswers}")
        if (counts.savedPackages > 0) losses.add("حزم أسئلة محفوظة: ${counts.savedPackages}")
        if (counts.cachedFiles > 0) losses.add("ملفات مكتبة محفوظة: ${counts.cachedFiles}")
        if (counts.downloadedEpisodes > 0) losses.add("حلقات كورسات محفوظة: ${counts.downloadedEpisodes}")
        if (losses.isEmpty()) return "لن يُحذف أي محتوى محفوظ."
        return "سيؤدي تسجيل الخروج إلى حذف:\n- ${losses.joinToString(separator = "\n- ")}\nيمكنك تسجيل الدخول مجدداً وتنزيلها عند توفر الاتصال."
    }

    // =====================================================================
    // Owner decision 10 — the published student identity (watermark source)
    // =====================================================================

    /**
     * The name + institutional student number the web page publishes for the
     * native watermark. Fail-closed parse: malformed/oversized input yields
     * null and no watermark is rendered (FLAG_SECURE remains the protection).
     */
    data class StudentIdentity(val fullName: String, val studentNumber: String?) {
        companion object {
            const val MAX_FIELD_CHARS = 256
            const val MAX_JSON_CHARS = 2048

            fun fromJson(raw: String?): StudentIdentity? {
                if (raw.isNullOrBlank() || raw.length > MAX_JSON_CHARS) return null
                return runCatching {
                    val root = JsonParser.parseString(raw)
                    if (!root.isJsonObject) return null
                    val obj = root.asJsonObject
                    val name = obj.get("fullName")?.takeUnless { it.isJsonNull }?.asString?.trim()
                        ?.takeIf { it.isNotEmpty() && it.length <= MAX_FIELD_CHARS } ?: return null
                    val number = obj.get("studentNumber")?.takeUnless { it.isJsonNull }?.asString?.trim()
                        ?.takeIf { it.isNotEmpty() && it.length <= MAX_FIELD_CHARS }
                    StudentIdentity(name, number)
                }.getOrNull()
            }
        }
    }

    /** The single watermark line rendered across the tiled native overlay. */
    fun watermarkLine(identity: StudentIdentity): String {
        val number = identity.studentNumber?.takeIf { it.isNotBlank() } ?: "غير متوفر"
        return "${identity.fullName} - $number - CMS"
    }
}
