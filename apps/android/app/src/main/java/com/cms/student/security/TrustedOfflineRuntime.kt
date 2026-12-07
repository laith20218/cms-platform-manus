package com.cms.student.security

import java.time.Instant
import java.util.UUID

/** Build-time or securely delivered public trust configuration. No private signing material is accepted here. */
data class OfflineTrustConfiguration(
    val offlineEnabled: Boolean,
    val manifestSigningPublicKeySpkiBase64: String?,
    val keystoreAlias: String
)

/**
 * Updates local revocation state only from a recent confirmed backend response matching the
 * requested package. Any mismatch or stale/future confirmation becomes
 * UNKNOWN, which OfflinePackageVerifier rejects. This prevents a stale ACTIVE cache entry from
 * authorising use after a failed refresh.
 *
 * F2 (recon fix, 2026-12): the outcome is now TYPED — [Outcome.Confirmed] carries the
 * server-confirmed verdict (active or not), while [Outcome.Unreachable] means no server verdict
 * was obtainable (transport failure, or an HTTP status that is NOT a revocation decision).
 * Callers must never convert [Outcome.Unreachable] into a fake revocation/forbidden verdict,
 * and must never destroy previously-confirmed state because of it. An HTTP verdict that IS a
 * server decision is surfaced as [Outcome.Unreachable] with a non-null [Outcome.Unreachable.statusCode]
 * (401 = rejected session; 403 = confirmed package denial) so the caller can map it honestly.
 */
class OfflineRevocationRefresher(
    private val api: OfflinePackageStatusApi,
    private val cache: CachedOfflineRevocationStatusProvider,
    private val maximumConfirmationAgeSeconds: Long = 300
) {

    /** The typed refresh verdict — see the class doc for the honesty contract. */
    sealed interface Outcome {
        /** The SERVER answered: [active] is its verdict for this package right now. */
        data class Confirmed(val active: Boolean, val revocationSource: String? = null) : Outcome

        /**
         * No usable server verdict: transport failure ([statusCode] == null), a rejected
         * session (401), or a confirmed denial status (403). NOT a revocation verdict —
         * callers must keep local state and pending data intact and surface the honest
         * disposition instead.
         */
        data class Unreachable(val statusCode: Int? = null) : Outcome

        /**
         * F12 (integrated): the server ANSWERED but the verdict failed the freshness
         * window (a confirmedAt older than the policy window, a future-issued
         * confirmation, or a mismatched package). Distinct from [Unreachable]:
         * a transport failure keeps the persisted confirmation untouched (F2 —
         * airplane mode must not destroy offline continuation), while a stale
         * response degrades the persisted state to UNKNOWN so continuation fails
         * closed — without invalidating the envelope (a later fresh confirmation
         * can still re-activate it).
         */
        data class Stale(val statusCode: Int? = null) : Outcome
    }

    fun refresh(packageId: UUID, installationId: String, now: Instant = Instant.now()): Outcome {
        val status = try {
            api.getStatus(packageId, installationId)
        } catch (error: OfflineTransportException) {
            cache.applyConfirmedStatus(packageId, RevocationStatus.UNKNOWN)
            return Outcome.Unreachable(error.statusCode)
        } catch (_: Exception) {
            cache.applyConfirmedStatus(packageId, RevocationStatus.UNKNOWN)
            return Outcome.Unreachable(null)
        }

        val confirmationCutoff = now.minusSeconds(maximumConfirmationAgeSeconds)
        if (
            status.packageId != packageId ||
            status.confirmedAt.isBefore(confirmationCutoff) ||
            status.confirmedAt.isAfter(now.plusSeconds(maximumConfirmationAgeSeconds))
        ) {
            cache.applyConfirmedStatus(packageId, RevocationStatus.UNKNOWN)
            return Outcome.Stale(null)
        }

        val active = status.status.equals("active", ignoreCase = true) &&
            status.revokedAt == null &&
            status.expiresAt.isAfter(now)
        cache.applyConfirmedStatus(packageId, if (active) RevocationStatus.ACTIVE else RevocationStatus.REVOKED)
        // Offline follow-up (req. 17): the CONFIRMED verdict carries the authoritative
        // revocation SOURCE so the coordinator can separate the immediate
        // administrator-revocation deletion from the ordinary student-confirmation flow.
        return Outcome.Confirmed(active, status.revocationSource)
    }
}

/** Creates the only production verifier configuration. Missing trust material deliberately returns null. */
object TrustedOfflineVerifierFactory {
    fun create(configuration: OfflineTrustConfiguration, revocations: CachedOfflineRevocationStatusProvider): OfflinePackageVerifier? {
        if (!configuration.offlineEnabled || configuration.manifestSigningPublicKeySpkiBase64.isNullOrBlank() || configuration.keystoreAlias.isBlank()) return null
        return runCatching {
            OfflinePackageVerifier(
                enabled = true,
                manifestSignatureVerifier = PinnedEcdsaManifestSignatureVerifier(configuration.manifestSigningPublicKeySpkiBase64),
                keyReleaseTokenVerifier = OpaqueKeyReleaseReceiptVerifier,
                revocationStatusProvider = revocations,
                packageKeyProvider = AndroidKeystorePackageKeyProvider(configuration.keystoreAlias)
            )
        }.getOrNull()
    }
}
