package com.cms.student.media.playback

import com.cms.student.CmsApplication
import java.util.UUID
import java.util.concurrent.Executor

/**
 * The offline players' best-effort REMOTE sync: pushes the saved listening
 * position and the unsynced local bookmarks through the media progress /
 * bookmarks endpoints when a native session + connectivity allow it, and
 * fetches the server's saved position on restore.
 *
 * Honesty contract (mirrors the web player): the LOCAL store is what the UI
 * shows; a remote failure is silent data-wise (nothing lost, nothing claimed)
 * and the `synced` flag on a bookmark flips ONLY after the server confirms.
 * ONE entitlement token is issued per ~15 minutes (the API issues 20-minute
 * tokens; the client stays well inside) and reused for every call on the
 * executor — all calls run serialized on the injected single-thread executor,
 * so no lock is needed around the cached token.
 */
class HttpsPlaybackRemoteSync(
    private val app: CmsApplication,
    private val executor: Executor
) : AudioControlSurface.RemoteSync {

    @Volatile
    private var cachedEntitlement: String? = null
    @Volatile
    private var entitlementIssuedAtMillis: Long = 0

    // assetKey: "library-file:{uuid}" | "course-episode:{uuid}"
    private fun parse(assetKey: String): Pair<String, UUID>? {
        val separator = assetKey.indexOf(':')
        if (separator <= 0) return null
        val type = assetKey.substring(0, separator)
        if (type != "library-file" && type != "course-episode") return null
        val id = runCatching { UUID.fromString(assetKey.substring(separator + 1)) }.getOrNull() ?: return null
        return type to id
    }

    private fun entitlementNow(): String? {
        val client = app.offlineApiClient() ?: return null
        val session = app.offlineExamSession() ?: return null
        val cached = cachedEntitlement
        val fresh = cached != null &&
            System.currentTimeMillis() - entitlementIssuedAtMillis < ENTITLEMENT_REUSE_MILLIS
        if (fresh) return cached
        return runCatching { client.issueEntitlement(session) }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?.also {
                cachedEntitlement = it
                entitlementIssuedAtMillis = System.currentTimeMillis()
            }
    }

    override fun fetchServerPosition(assetKey: String, onResult: (Int?) -> Unit) {
        val asset = parse(assetKey) ?: return onResult(null)
        // runCatching: a rejected submission during process teardown is dropped
        // — nothing was claimed.
        runCatching {
            executor.execute {
                val position = runCatching {
                    val client = app.offlineApiClient() ?: return@execute onResult(null)
                    val session = app.offlineExamSession() ?: return@execute onResult(null)
                    if (!app.networkOnline()) return@execute onResult(null)
                    val entitlement = entitlementNow() ?: return@execute onResult(null)
                    client.mediaServerPosition(session, entitlement, asset.first, asset.second)
                }.getOrNull()
                onResult(position)
            }
        }
    }

    override fun pushProgress(assetKey: String, state: PlaybackAssetState) {
        val asset = parse(assetKey) ?: return
        runCatching {
            executor.execute {
                runCatching {
                    val client = app.offlineApiClient() ?: return@execute
                    val session = app.offlineExamSession() ?: return@execute
                    if (!app.networkOnline()) return@execute
                    val entitlement = entitlementNow() ?: return@execute
                    client.mediaSaveProgress(session, entitlement, asset.first, asset.second, state.positionSeconds, state.durationSeconds)
                }
            }
        }
    }

    override fun pushBookmark(assetKey: String, bookmark: PlaybackBookmark, onConfirmed: (Boolean) -> Unit) {
        val asset = parse(assetKey) ?: return onConfirmed(false)
        runCatching {
            executor.execute {
                val confirmed = runCatching {
                    val client = app.offlineApiClient() ?: return@execute onConfirmed(false)
                    val session = app.offlineExamSession() ?: return@execute onConfirmed(false)
                    if (!app.networkOnline()) return@execute onConfirmed(false)
                    val entitlement = entitlementNow() ?: return@execute onConfirmed(false)
                    client.mediaCreateBookmark(
                        session, entitlement, asset.first, asset.second,
                        bookmark.startSeconds, bookmark.startSeconds, bookmark.label
                    )
                }.getOrDefault(false)
                onConfirmed(confirmed)
            }
        }
    }

    private companion object {
        /** Reuse one entitlement token for 15 minutes (the API issues 20-minute tokens). */
        const val ENTITLEMENT_REUSE_MILLIS = 15 * 60 * 1000L
    }
}
