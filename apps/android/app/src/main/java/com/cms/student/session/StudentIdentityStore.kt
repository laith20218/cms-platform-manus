package com.cms.student.session

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.cms.student.bridge.OfflineOpenDecisions

private fun createEncryptedStudentIdentityPreferences(context: Context): SharedPreferences? = runCatching {
    EncryptedSharedPreferences.create(
        context,
        "cms_student_identity",
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )
}.getOrNull()

/**
 * Offline completion follow-up (Owner decision 10) — the ENCRYPTED store for the
 * student identity the web page publishes for the native watermark (name +
 * institutional student number). Display-only data: never key material, never a
 * token, and cleared on every native-session death / logout wipe so a following
 * account can never inherit the previous student's watermark.
 */
class StudentIdentityStore internal constructor(private val preferences: SharedPreferences?) {

    constructor(context: Context) : this(createEncryptedStudentIdentityPreferences(context))

    fun save(identity: OfflineOpenDecisions.StudentIdentity) {
        runCatching {
            preferences?.edit()
                ?.putString(KEY_FULL_NAME, identity.fullName)
                ?.putString(KEY_STUDENT_NUMBER, identity.studentNumber)
                ?.apply()
        }
    }

    fun load(): OfflineOpenDecisions.StudentIdentity? {
        val name = preferences?.getString(KEY_FULL_NAME, null)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val number = preferences?.getString(KEY_STUDENT_NUMBER, null)?.trim()?.takeIf { it.isNotEmpty() }
        return OfflineOpenDecisions.StudentIdentity(name, number)
    }

    fun clear() {
        runCatching { preferences?.edit()?.clear()?.apply() }
    }

    private companion object {
        const val KEY_FULL_NAME = "fullName"
        const val KEY_STUDENT_NUMBER = "studentNumber"
    }
}
