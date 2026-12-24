package com.cms.student.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineExamLaunchPolicyTest {
    @Test
    fun `official exam launch is denied offline with explicit code`() {
        assertFalse(OfflineExamLaunchPolicy.canLaunchOfficialExamOffline())
        assertEquals("official_exam_online_only", OfflineExamLaunchPolicy.DENIED_CODE)
    }

    @Test
    fun `only the v3 practice package is an offline learning package`() {
        assertTrue(OfflineExamLaunchPolicy.isOfflinePracticePackage(3))
        assertFalse(OfflineExamLaunchPolicy.isOfflinePracticePackage(2))
        assertFalse(OfflineExamLaunchPolicy.isOfflinePracticePackage(null))
    }
}
