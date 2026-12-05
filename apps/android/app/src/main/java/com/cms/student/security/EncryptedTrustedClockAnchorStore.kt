package com.cms.student.security

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.time.Instant

/**
 * F12 — EncryptedSharedPreferences-backed [TrustedClockAnchorStore] (the same
 * pattern as the installation identity store: AndroidKeyStore master key,
 * AES256-GCM values). The anchor holds no secrets — only server/wall-clock
 * timestamps — but it is integrity-critical for offline expiry, so it stays in
 * the encrypted store: a tampered or forged anchor must not be able to extend
 * package validity. Tolerates no partial reads: an unparseable or incomplete
 * record is treated as ABSENT (the clock becomes uncertain → fail closed).
 */
class EncryptedTrustedClockAnchorStore(context: Context) : TrustedClockAnchorStore {

    private val prefs: SharedPreferences by lazy { create(context.applicationContext) }

    override fun read(): TrustedClockAnchor? = runCatching {
        val serverConfirmedAt = prefs.getString(KEY_SERVER_CONFIRMED_AT, null)?.let(Instant::parse)
        val anchoredWallClock = prefs.getString(KEY_ANCHORED_WALL_CLOCK, null)?.let(Instant::parse)
        val wallClockHighWater = prefs.getString(KEY_WALL_CLOCK_HIGH_WATER, null)?.let(Instant::parse)
        if (serverConfirmedAt == null || anchoredWallClock == null) return null
        TrustedClockAnchor(
            serverConfirmedAt = serverConfirmedAt,
            anchoredWallClock = anchoredWallClock,
            wallClockHighWater = wallClockHighWater ?: anchoredWallClock
        )
    }.getOrNull()

    override fun write(anchor: TrustedClockAnchor): Boolean = runCatching {
        prefs.edit()
            .putString(KEY_SERVER_CONFIRMED_AT, anchor.serverConfirmedAt.toString())
            .putString(KEY_ANCHORED_WALL_CLOCK, anchor.anchoredWallClock.toString())
            .putString(KEY_WALL_CLOCK_HIGH_WATER, anchor.wallClockHighWater.toString())
            .commit()
    }.getOrDefault(false)

    private fun create(context: Context): SharedPreferences {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            context,
            FILE,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    /** Test seam: the backing file name (the F12 device test corrupts a key through it). */
    fun preferencesNameForTest(): String = FILE

    private companion object {
        const val FILE = "cms_trusted_clock_anchor"
        const val KEY_SERVER_CONFIRMED_AT = "server_confirmed_at"
        const val KEY_ANCHORED_WALL_CLOCK = "anchored_wall_clock"
        const val KEY_WALL_CLOCK_HIGH_WATER = "wall_clock_high_water"
    }
}
