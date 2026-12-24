package com.cms.student.bridge

/** Official assessments are online-only; offline packages are practice content. */
object OfflineExamLaunchPolicy {
    const val DENIED_CODE = "official_exam_online_only"
    const val PRACTICE_CONTENT_VERSION = 3

    /** Kept explicit so every native launch surface shares the same fail-closed rule. */
    fun canLaunchOfficialExamOffline(): Boolean = false

    /** Only the dedicated practice contract may be opened from saved content. */
    fun isOfflinePracticePackage(contentVersion: Int?): Boolean = contentVersion == PRACTICE_CONTENT_VERSION
}
