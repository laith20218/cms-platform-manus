package com.cms.student.session

import com.cms.student.bridge.OfflineOpenDecisions
import org.junit.Assert.assertNull
import org.junit.Test

class StudentIdentityStoreTest {

    @Test
    fun `unavailable encrypted storage does not save or load identity`() {
        val store = StudentIdentityStore(preferences = null)

        store.save(OfflineOpenDecisions.StudentIdentity("Test Student", "123456"))

        assertNull(store.load())
        store.clear()
        assertNull(store.load())
    }
}
