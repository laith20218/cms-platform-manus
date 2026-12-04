package com.cms.student.security

import android.content.Context
import androidx.security.crypto.EncryptedFile
import androidx.security.crypto.MasterKey
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.MGF1ParameterSpec
import javax.crypto.spec.PSource
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * F-CI baseline diagnostics (2026-12, recon fix): the connected matrix has been
 * red since the instrumentation suite was introduced —
 * OfflineRuntimeInstrumentationTest's keystore-envelope and encrypted-store
 * tests fail on EVERY API level (29 and 35) while production swallows the
 * exceptions behind runCatching. This diagnostic test repeats the SAME
 * primitives WITHOUT swallowing: any failure asserts with the full root-cause
 * stack trace in the report, so the connected XML shows what actually breaks.
 * Once the root cause is fixed this file stays as the honest regression guard.
 */
@RunWith(AndroidJUnit4::class)
class OfflineRuntimeDiagnosticsInstrumentationTest {

    private val alias = "fci-diag-${System.nanoTime()}"

    @Test
    fun diagnoseRsaOaepWrapUnwrapRoundTripThroughAndroidKeystore() {
        try {
            val devicePublicSpki = OfflineKeystoreKeyManager.getOrCreatePublicKeySpki(alias)
            val publicKey = KeyFactory.getInstance("RSA")
                .generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(devicePublicSpki))) as java.security.interfaces.RSAPublicKey

            // Exactly the production wrap: RSA/ECB/OAEPWithSHA-256AndMGF1Padding + explicit OAEP spec.
            val secret = ByteArray(32) { (it + 11).toByte() }
            val wrapped = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding").run {
                init(Cipher.ENCRYPT_MODE, publicKey, OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT))
                doFinal(secret)
            }

            // Exactly the production unwrap (AndroidKeystorePackageKeyProvider).
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val privateKey = store.getKey(alias, null) as PrivateKey
            val unwrapped = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding").run {
                init(Cipher.DECRYPT_MODE, privateKey, OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT))
                doFinal(wrapped)
            }
            assertTrue("RSA-OAEP round trip must return the same 32 bytes", secret.contentEquals(unwrapped))
        } catch (error: Throwable) {
            fail("RSA-OAEP round trip root cause: ${error.javaClass.name}: ${error.message}\n${error.stackTraceToString()}")
        }
    }

    @Test
    fun diagnoseEcdsaManifestSignatureVerify() {
        try {
            // The fixture's signer + the production verify primitive (SHA256withECDSA
            // over EC P-256), no swallowing.
            val signer = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
            val message = "diagnostic manifest bytes".toByteArray(Charsets.UTF_8)
            val signature = Signature.getInstance("SHA256withECDSA").run {
                initSign(signer.private)
                update(message)
                sign()
            }
            val verified = Signature.getInstance("SHA256withECDSA").run {
                initVerify(signer.public)
                update(message)
                verify(signature)
            }
            assertTrue("ECDSA verify must succeed for a genuine signature", verified)
        } catch (error: Throwable) {
            fail("ECDSA verify root cause: ${error.javaClass.name}: ${error.message}\n${error.stackTraceToString()}")
        }
    }

    @Test
    fun diagnoseAndroidxEncryptedFileWriteThenReadRoundTrip() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val directory = File(context.filesDir, "diag-encrypted-file").apply { mkdirs() }
        val target = File(directory, "roundtrip.bin")
        try {
            try {
                val masterKey = MasterKey.Builder(context)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build()
                val encryptedFile = { file: File ->
                    EncryptedFile.Builder(
                        context, file, masterKey,
                        EncryptedFile.FileEncryptionScheme.AES256_GCM_HKDF_4KB
                    ).build()
                }
                val payload = "diagnostic-payload-${System.nanoTime()}"
                encryptedFile(target).openFileOutput().bufferedWriter(Charsets.UTF_8).use { it.write(payload) }
                val readBack = encryptedFile(target).openFileInput().bufferedReader(Charsets.UTF_8).use { it.readText() }
                assertTrue("EncryptedFile round trip must return the same payload", readBack == payload)
            } catch (error: Throwable) {
                fail("androidx security-crypto EncryptedFile round trip root cause: " +
                    "${error.javaClass.name}: ${error.message}\n${error.stackTraceToString()}")
            }
        } finally {
            target.delete()
            directory.deleteRecursively()
        }
    }

    @Test
    fun diagnoseEncryptedOfflinePackageStoreRoundTrip() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = EncryptedOfflinePackageStore(context)
        val packageId = java.util.UUID.randomUUID()
        val userId = java.util.UUID.randomUUID()
        val now = java.time.Instant.now()
        val envelope = OfflinePackageEnvelope(
            OfflinePackageManifest(
                packageId, userId, "diag-installation", 1, listOf(java.util.UUID.randomUUID()),
                now.minusSeconds(5), now.plusSeconds(300), "nonce", "aad", "signature"
            ),
            "ciphertext", "tag", "wrapped", "release-token"
        )
        try {
            store.saveEnvelope(envelope, userId, "diag-installation")
            val loaded = store.load(packageId, userId, "diag-installation")
            assertTrue("store round trip must reload the envelope", loaded != null)
        } catch (error: Throwable) {
            fail("EncryptedOfflinePackageStore round trip root cause: ${error.javaClass.name}: ${error.message}\n${error.stackTraceToString()}")
        } finally {
            store.invalidate(packageId, userId, "diag-installation")
        }
    }

    @Test
    fun diagnoseAesGcmWithKeystoreUnwrappedKey() {
        try {
            // The envelope decrypt path: AES-GCM with the RSA-unwrapped key.
            val devicePublicSpki = OfflineKeystoreKeyManager.getOrCreatePublicKeySpki(alias + "-aes")
            val publicKey = KeyFactory.getInstance("RSA")
                .generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(devicePublicSpki)))
            val keyBytes = ByteArray(32) { (it + 3).toByte() }
            val wrapped = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding").run {
                init(Cipher.ENCRYPT_MODE, publicKey, OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT))
                doFinal(keyBytes)
            }
            val keystore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val privateKey = keystore.getKey(alias + "-aes", null) as PrivateKey
            val unwrapped = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding").run {
                init(Cipher.DECRYPT_MODE, privateKey, OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT))
                doFinal(wrapped)
            }
            val nonce = ByteArray(12) { (it + 1).toByte() }
            val aad = "diagnostic-aad".toByteArray(Charsets.UTF_8)
            val plaintext = "secret plaintext".toByteArray(Charsets.UTF_8)
            val sealed = Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, nonce))
                updateAAD(aad)
                doFinal(plaintext)
            }
            val opened = Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(unwrapped, "AES"), GCMParameterSpec(128, nonce))
                updateAAD(aad)
                doFinal(sealed)
            }
            assertTrue("AES-GCM with the RSA-unwrapped key must round trip", plaintext.contentEquals(opened))
        } catch (error: Throwable) {
            fail("AES-GCM + RSA unwrap root cause: ${error.javaClass.name}: ${error.message}\n${error.stackTraceToString()}")
        }
    }
}
