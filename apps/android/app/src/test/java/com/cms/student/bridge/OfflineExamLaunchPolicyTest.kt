package com.cms.student.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class OfflineExamLaunchPolicyTest {
    @Test
    fun `official exam launch is denied offline with explicit code`() {
        assertFalse(OfflineExamLaunchPolicy.canLaunchOfficialExamOffline())
        assertEquals("official_exam_online_only", OfflineExamLaunchPolicy.DENIED_CODE)
    }
}
