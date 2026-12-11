package com.cms.student.bridge

/** Official assessments are online-only; offline packages are practice content. */
object OfflineExamLaunchPolicy {
    const val DENIED_CODE = "official_exam_online_only"

    /** Kept explicit so every native launch surface shares the same fail-closed rule. */
    fun canLaunchOfficialExamOffline(): Boolean = false
}
