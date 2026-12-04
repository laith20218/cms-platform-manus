package com.cms.student.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.spec.MGF1ParameterSpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource

/**
 * Owns an RSA key pair inside Android Keystore. The private key is never exported
 * and is used only to unwrap an Offline package key encrypted for this installation.
 *
 * F11 (recon fix, 2026-12): the key now authorizes BOTH SHA-256 and SHA-1 digests.
 * Reason (diagnosed on the CI emulator matrix): legacy keymaster (API 29/30 — the
 * owner's Android-10 acceptance floor) supports RSA-OAEP ONLY with MGF1-SHA-1;
 * keystore2 additionally requires the MGF1 digest to be among the key's authorized
 * digests. Authorizing both digests lets one key serve the cross-version OAEP
 * contract: main digest SHA-256 + MGF1 digest SHA-1.
 */
object OfflineKeystoreKeyManager {
    private const val KEYSTORE = "AndroidKeyStore"

    fun getOrCreatePublicKeySpki(alias: String): String {
        require(alias.isNotBlank()) { "Keystore alias is required" }
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        val certificate = store.getCertificate(alias)
        if (certificate != null) return Base64.getEncoder().encodeToString(certificate.publicKey.encoded)

        val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, KEYSTORE)
        generator.initialize(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(2048)
                // F11: both digests are authorized so the MGF1-SHA1 unwrap works on
                // API 29/30 keymaster AND keystore2.
                .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA1)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_OAEP)
                .build()
        )
        val keyPair = generator.generateKeyPair()
        return Base64.getEncoder().encodeToString(keyPair.public.encoded)
    }
}

/**
 * Production key provider for an Android installation. It accepts only RSA-OAEP
 * wrapped keys (main digest SHA-256, MGF1 digest SHA-1 — the only combination the
 * AndroidKeyStore supports across API 29+; see OfflineKeystoreKeyManager) and wipes
 * the transient plaintext key once the caller has finished.
 */
class AndroidKeystorePackageKeyProvider(private val alias: String) : PackageKeyProvider {
    override fun withPackageKey(envelope: OfflinePackageEnvelope, use: (ByteArray) -> ByteArray): ByteArray? = runCatching {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val privateKey = store.getKey(alias, null) ?: return null
        val wrappedKey = Base64.getUrlDecoder().decode(envelope.wrappedKeyBase64Url)
        val cipher = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding")
        // F11: main SHA-256 + MGF1 SHA-1 — the cross-version AndroidKeyStore OAEP
        // contract (MGF1-SHA-256 is unsupported on API 29/30 keymaster and was the
        // root cause of the red connected matrix).
        cipher.init(
            Cipher.DECRYPT_MODE,
            privateKey,
            OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT)
        )
        val packageKey = cipher.doFinal(wrappedKey)
        require(packageKey.size == 32) { "Invalid package key length" }
        try {
            use(packageKey)
        } finally {
            packageKey.fill(0)
        }
    }.getOrNull()
}
