package com.cms.student.media.playback

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.io.File

/**
 * File-backed [PlaybackAssetState] store — one JSON per installation
 * (`media-playback-state/playback-state.json`), holding ONLY listening
 * positions, rates, A-B points and bookmark labels (no content, no tokens).
 *
 * Constructor takes the DIRECTORY (not a Context) so the JVM tests can drive
 * the real file logic against a temp dir. Atomicity: write to `.tmp` then
 * rename. Thread model: all mutations run on the caller's single executor
 * (the app singleton) — the store itself synchronizes the read/write lock.
 */
class PlaybackStateStore(private val directory: File) {

    private val gson = Gson()
    private val stateType = object : TypeToken<MutableMap<String, PlaybackAssetState>>() {}.type
    private val lock = Any()

    private val stateFile: File get() = File(directory, "playback-state.json")

    /** Loads the whole map; corrupt/missing yields an empty state (fresh start). */
    fun loadAll(): Map<String, PlaybackAssetState> = synchronized(lock) {
        if (!stateFile.isFile) return emptyMap()
        runCatching {
            gson.fromJson<Map<String, PlaybackAssetState>>(stateFile.readText(Charsets.UTF_8), stateType)
        }.getOrNull() ?: emptyMap()
    }

    fun load(assetKey: String): PlaybackAssetState =
        loadAll()[assetKey] ?: PlaybackAssetState()

    /** Loads + updates ONE asset's state atomically under the store lock. */
    fun mutate(assetKey: String, change: (PlaybackAssetState) -> PlaybackAssetState): PlaybackAssetState = synchronized(lock) {
        val all = loadAll().toMutableMap()
        val next = change(all[assetKey] ?: PlaybackAssetState())
        all[assetKey] = next
        persist(all)
        next
    }

    /** Wipes every saved position/bookmark (both full-wipe seams call this). */
    fun wipeAll() = synchronized(lock) {
        runCatching {
            stateFile.delete()
            File(directory, "${stateFile.name}.tmp").delete()
        }
    }

    private fun persist(all: Map<String, PlaybackAssetState>) {
        runCatching {
            directory.mkdirs()
            val staged = File(directory, "${stateFile.name}.tmp")
            staged.writeText(gson.toJson(all), Charsets.UTF_8)
            if (!staged.renameTo(stateFile)) staged.delete()
        }
    }
}
