package com.cms.student.bank

import android.content.Context
import com.google.gson.Gson
import java.io.File

/**
 * File-backed [PersistedBankState] store — one JSON per STUDENT, in the app's
 * private files dir (`offline-bank-state/{userId}.json`).
 *
 * Data protection posture: the state carries ONLY question/package UUID flags
 * and retry counters — never answer payloads, question content, tokens, or
 * secrets (those live in the encrypted package store / Keystore). A plain
 * private-dir file matches the app's handling of equally non-sensitive state
 * and keeps the bank decoupled from the keystore-bound store schema; the
 * full-wipe seams still clear it together with the packages.
 *
 * Atomicity: writes go to a `.tmp` sibling then rename over the target, so a
 * crash mid-write can never corrupt the previous good state (the same pattern
 * as the encrypted store's publishes — see OfflineStoreOrphanSweeper).
 * Thread-safety: all mutations happen under the repository's single executor
 * plus an in-process lock, so load/modify/save sequences are serialized.
 */
class OfflineBankStateStore(context: Context) {

    private val directory: File = File(context.filesDir, "offline-bank-state")
    private val gson: Gson = Gson()
    private val lock = Any()

    /** Loads the student's state; a missing/corrupt/misbound file yields a fresh state. */
    fun load(userId: java.util.UUID, installationId: String): PersistedBankState = synchronized(lock) {
        val file = stateFile(userId)
        if (!file.isFile) return freshState(installationId)
        val state = runCatching { gson.fromJson(file.readText(Charsets.UTF_8), PersistedBankState::class.java) }
            .getOrNull() ?: return freshState(installationId)
        // A state bound to a DIFFERENT installation is not this device's data.
        if (state.installationId != installationId) return freshState(installationId)
        return state
    }

    /** Atomically persists the student's state. */
    fun save(userId: java.util.UUID, state: PersistedBankState) = synchronized(lock) {
        runCatching {
            directory.mkdirs()
            val target = stateFile(userId)
            val staged = File(directory, "${target.name}.tmp")
            staged.writeText(gson.toJson(state), Charsets.UTF_8)
            if (!staged.renameTo(target)) {
                staged.delete()
            }
        }
    }

    /** Deletes every state file (both full-wipe seams call this with the packages wipe). */
    fun wipeAll() = synchronized(lock) {
        runCatching {
            directory.listFiles()?.forEach { file ->
                file.delete()
                File(directory, "${file.name}.tmp").delete()
            }
        }
    }

    private fun freshState(installationId: String) = PersistedBankState(installationId = installationId)

    private fun stateFile(userId: java.util.UUID) = File(directory, "$userId.json")
}
