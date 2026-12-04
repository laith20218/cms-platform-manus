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

    /**
     * The v2→v3 store-engine regression guard (matrix runs 47442279217 /
     * 47442333380): the ENGINE's own block round trip with the AndroidKeyStore
     * AES key — write, re-read through a FRESH read path, tamper rejection,
     * wrong-AAD rejection, and abort() preserving the previous object. This is
     * the exact primitive the two always-red store tests failed on; if it breaks
     * again the failure message carries the engine's captured root cause
     * (KeystoreSecureFile.lastWriteFailure / lastReadFailure), never a bare
     * "persistence failed".
     */
    @Test
    fun diagnoseKeystoreSecureFileEngineRoundTrip() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val directory = File(context.filesDir, "diag-keystore-secure-file").apply { mkdirs() }
        val target = File(directory, "engine-roundtrip.bin")
        val otherAad = File(directory, "engine-other-aad.bin")
        try {
            try {
                val payload = "engine-payload-${System.nanoTime()}".toByteArray(Charsets.UTF_8)
                val aad = "diag-engine-aad-v1"
                assertTrue(
                    "atomicWrite must publish (write failure: ${KeystoreSecureFile.lastWriteFailure})",
                    KeystoreSecureFile.atomicWrite(target, aad) { it.write(payload) }
                )
                assertTrue("the staged tmp file must be gone after commit", !File(directory, "engine-roundtrip.bin.tmp").exists())
                val readBack = KeystoreSecureFile.readAll(target, aad)
                assertTrue(
                    "readAll must decrypt the committed object (read failure: ${KeystoreSecureFile.lastReadFailure})",
                    readBack != null
                )
                assertTrue("engine round trip must return the same payload", payload.contentEquals(readBack))

                // Two-block payload (crosses the 1 MiB staging boundary): framing must decode in order.
                val big = ByteArray(KeystoreSecureFile.MAX_BLOCK_PLAINTEXT_FOR_TEST + 7) { (it % 251).toByte() }
                assertTrue(KeystoreSecureFile.atomicWrite(target, aad) { it.write(big) })
                val bigBack = KeystoreSecureFile.readAll(target, aad)
                assertTrue("multi-block round trip must return the same payload", bigBack != null && big.contentEquals(bigBack))

                // Tampered ciphertext must fail CLOSED (null), never wrong plaintext.
                val disk = target.readBytes()
                disk[disk.size - 1] = (disk[disk.size - 1].toInt() xor 0x01).toByte()
                val tampered = File(directory, "engine-tampered.bin")
                tampered.writeBytes(disk)
                assertTrue("tampered object must not decrypt", KeystoreSecureFile.readAll(tampered, aad) == null)

                // Wrong AAD (different object identity) must fail CLOSED.
                assertTrue(KeystoreSecureFile.atomicWrite(otherAad, "diag-engine-aad-OTHER") { it.write(payload) })
                assertTrue("wrong-AAD read must not decrypt", KeystoreSecureFile.readAll(otherAad, "diag-engine-aad-v1") == null)

                // abort() must leave the PREVIOUS good object untouched.
                val before = KeystoreSecureFile.readAll(target, aad)
                val writer = KeystoreSecureFile.openWriter(target, aad)
                assertTrue("openWriter must open", writer != null)
                writer!!.stream.write("partial-garbage-that-must-never-land".toByteArray(Charsets.UTF_8))
                writer.abort()
                val after = KeystoreSecureFile.readAll(target, aad)
                assertTrue("abort must preserve the previous object", before != null && after != null && before.contentEquals(after))
            } catch (error: Throwable) {
                fail("KeystoreSecureFile engine root cause: ${error.javaClass.name}: ${error.message}\n" +
                    "lastWriteFailure=${KeystoreSecureFile.lastWriteFailure}\n" +
                    "lastReadFailure=${KeystoreSecureFile.lastReadFailure}\n${error.stackTraceToString()}")
            }
        } finally {
            target.delete()
            otherAad.delete()
            File(directory, "engine-tampered.bin").delete()
            directory.deleteRecursively()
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
