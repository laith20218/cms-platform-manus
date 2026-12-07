package com.cms.student.session

import com.cms.student.security.OfflineTransportException

/**
 * Pure (no Android types) state machine that binds [TokenStore] to login/refresh
 * outcomes. CmsApplication delegates here so the token lifecycle is unit-testable
 * on the JVM:
 *
 *  - login success          → tokens persisted
 *  - auth rejection (401)   → tokens wiped (stale credentials must not survive)
 *  - logout                 → tokens wiped
 *  - process death          → [restore] rebuilds the session from the encrypted store
 *
 * Offline follow-up (Owner decision, req. 14): the [onTokensCleared] hook now carries
 * the CAUSE — an auth rejection (401 / expired native session) wipes the TOKENS only,
 * because an expired native session alone must not delete saved offline content or
 * pending answers; they stay usable per their own validity policy. Only a LOGGOUT
 * clears the media cache with the tokens (the full Phase-P store wipe rides the
 * application's logout/device-revoke path).
 */
class NativeSessionManager(
    private val store: TokenStore,
    private val onTokensCleared: (TokensClearedCause) -> Unit = {}
) {

    /** Why the stored tokens were cleared — drives the wipe policy of the hook. */
    enum class TokensClearedCause {
        /** A 401/expiry verdict: tokens dead; offline content and answers are KEPT (req. 14). */
        AUTH_REJECTED,

        /** Explicit logout: the full account-context teardown applies. */
        LOGGED_OUT
    }

    sealed interface RestoreResult {
        /** A usable session exists; [verifiedByServer] is true only when a fresh refresh succeeded. */
        data class Restored(val session: StoredNativeSession, val verifiedByServer: Boolean) : RestoreResult

        /** The stored refresh token was rejected by the server; the store is now wiped. */
        object AuthRejected : RestoreResult

        /** Nothing usable was stored; the caller must show the login screen. */
        object NoStoredSession : RestoreResult
    }

    /** Persists tokens only after the backend confirmed a successful login. */
    fun onLoginSucceeded(session: StoredNativeSession) {
        check(store.save(session)) { "Unable to persist native session tokens" }
    }

    /** A 401 from login or any offline client means the tokens are dead — wipe them (content survives, req. 14). */
    fun onAuthRejected() {
        store.clear()
        onTokensCleared(TokensClearedCause.AUTH_REJECTED)
    }

    /** Explicit logout wipes both tokens. */
    fun onLoggedOut() {
        store.clear()
        onTokensCleared(TokensClearedCause.LOGGED_OUT)
    }

    /**
     * Rehydrates the native session across process death. [refresh] rotates the token
     * pair against `/auth/refresh`; it must throw [OfflineTransportException] with
     * `statusCode == 401` for an auth rejection and any other
     * [OfflineTransportException] for a transport/network failure.
     */
    fun restore(refresh: (StoredNativeSession) -> StoredNativeSession): RestoreResult {
        val stored = store.read() ?: return RestoreResult.NoStoredSession
        return try {
            val rotated = refresh(stored)
            check(store.save(rotated)) { "Unable to persist rotated native session tokens" }
            RestoreResult.Restored(rotated, verifiedByServer = true)
        } catch (error: OfflineTransportException) {
            if (error.statusCode == 401) {
                store.clear()
                onTokensCleared(TokensClearedCause.AUTH_REJECTED)
                RestoreResult.AuthRejected
            } else {
                // Transient network failure: keep the stored pair and proceed with the
                // stored access token. If it is dead the next authenticated call 401s
                // and the caller clears then — honest, never silently fake.
                RestoreResult.Restored(stored, verifiedByServer = false)
            }
        }
    }
}
