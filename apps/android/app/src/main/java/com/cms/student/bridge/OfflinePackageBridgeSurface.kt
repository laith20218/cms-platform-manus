package com.cms.student.bridge

/**
 * W2 (UX 3C) — offline QUESTION PACKAGES surface exposed through
 * `window.CmsNative` by [CmsJsBridge]. Implemented by
 * [OfflinePackageBridgeService]; fakes drive the JVM bridge tests. Every
 * method returns a stable string status code (see [OfflinePackageBridgeService]
 * companion constants) — never throws, never exposes filesystem paths, tokens,
 * or package key material. The method names are the cross-wave contract with
 * apps/student-web/src/utils/native-packages.ts and must stay exact.
 */
interface OfflinePackageBridgeSurface {
    /** JSON array of safe package rows (identity, subject scope, status, content version and counts). */
    fun listOfflinePackages(): String

    /** Starts (or answers) a package download from the serialized web request JSON. */
    fun downloadOfflinePackage(requestJson: String?): String

    /** Starts a subject-scoped contentVersion-3 PRACTICE download, never an official exam package. */
    fun downloadOfflinePracticePackage(requestJson: String?): String =
        OfflinePackageBridgeService.DENIED_DISABLED

    /** `absent | queued | downloading | ready | revoked | denied_auth | error:<code>`. */
    fun offlinePackageStatus(packageId: String?): String

    /**
     * Deletes one persisted package (store invalidation bound to user + installation).
     * W2 (revocation-confirm): answers `confirm_required` — and deletes NOTHING —
     * while the record holds unsynced answers; the destructive confirmation then
     * rides [removeOfflinePackageConfirmed].
     */
    fun removeOfflinePackage(packageId: String?): String

    /**
     * W2 (revocation-confirm): the EXPLICIT post-warning deletion — removes the
     * persisted package (envelope + question index + synced AND unsynced answers)
     * unconditionally. Only the web UI's destructive confirm button may call it.
     */
    fun removeOfflinePackageConfirmed(packageId: String?): String

    /** Opens the offline exam player for a downloaded package. */
    fun openOfflineExam(packageId: String?): String

    /**
     * Offline completion follow-up (Owner decisions 3 + 11) — the READ-ONLY status
     * of one request scope ({@code subjectId}/{@code examId} request JSON, same
     * shape as [downloadOfflinePackage]). Vocabulary:
     * `absent | queued | downloading | downloading:<pct> | ready | revoked |
     * denied_* | error:<code>` — answering NEVER starts or restarts a download,
     * so the web CTA can poll it safely for its truthful inline states.
     */
    fun offlinePackageRequestStatus(requestJson: String?): String

    /**
     * Offline follow-up (Owner decision, req. 17): JSON array of recent
     * server-confirmed ADMIN revocation notices — packages (and their pending
     * answers) the shell already deleted after an administrator's revocation
     * through the admin panel. The web panel renders these as the clear removal
     * message. Safe rows only (packageId/title/occurredAt/removedPendingAnswers).
     */
    fun listOfflineAdminRevocations(): String
}
