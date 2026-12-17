package dev.t3talk.security

import java.nio.charset.StandardCharsets
import java.security.InvalidKeyException
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DeviceStoreTest {

    @Test
    fun emptyStoreReturnsNullAndClearIsIdempotent() {
        val harness = TestHarness()

        assertNull(harness.store.load())
        harness.store.clear()
        assertNull(harness.store.load())
    }

    @Test
    fun saveCanonicalizesUrlEncryptsBothFieldsAndRoundTrips() {
        val harness = TestHarness()
        val rawUrl = "HTTPS://Talk.Example.COM:443/subpath/"
        val placeholderToken = "synthetic_placeholder_token.v1_alpha-01"

        harness.store.save(rawUrl, placeholderToken)

        val persistedEnvelope = harness.storage.rawEnvelope
        assertNotNull(persistedEnvelope)
        val rawBytes = Base64.getDecoder().decode(persistedEnvelope)
        val rawLatin1 = String(rawBytes, StandardCharsets.ISO_8859_1)

        // Neither URL nor token may appear in cleartext inside the persisted envelope.
        assertFalse(persistedEnvelope!!.contains("example.com"))
        assertFalse(persistedEnvelope.contains(placeholderToken))
        assertFalse(rawLatin1.contains("example.com"))
        assertFalse(rawLatin1.contains(placeholderToken))
        assertTrue(harness.storage.writeCommits == 1)

        val loaded = harness.store.load()
        assertNotNull(loaded)
        assertEquals("https://talk.example.com/subpath", loaded!!.baseUrl)
        assertEquals(placeholderToken, loaded.token)
    }

    @Test
    fun repeatedSavesProduceDistinctRandomizedIvsAndCiphertexts() {
        val harness = TestHarness()
        val url = "https://talk.example.com"
        val placeholderToken = "synthetic_placeholder_token_same"

        harness.store.save(url, placeholderToken)
        val firstEnvelope = harness.storage.rawEnvelope!!

        harness.store.save(url, placeholderToken)
        val secondEnvelope = harness.storage.rawEnvelope!!

        assertNotEquals(firstEnvelope, secondEnvelope)
        assertEquals(DeviceCredentials(url, placeholderToken), harness.store.load())
    }

    @Test
    fun backupRestoreWithMissingKeyFailsClosedAndWipesStaleCiphertext() {
        val harness = TestHarness()
        harness.store.save("https://talk.example.com", "synthetic_placeholder_token_restore1")
        assertNotNull(harness.storage.rawEnvelope)

        // Simulate cloud/device backup restore: ciphertext was restored, keystore key is absent.
        harness.crypto.simulateKeyLoss()

        val loaded = harness.store.load()
        assertNull(loaded)
        assertNull("Stale restored ciphertext must be wiped via commit()", harness.storage.rawEnvelope)
        assertTrue(harness.storage.clearCommits >= 1)
    }

    @Test
    fun backupRestoreOverDifferentExistingKeyFailsClosedAndWipesStaleCiphertext() {
        val harness = TestHarness()
        harness.store.save("https://talk.example.com", "synthetic_placeholder_token_restore2")

        // Simulate a newly generated device key that does not match restored preferences.
        harness.crypto.rotateToUnrelatedKey()

        assertNull(harness.store.load())
        assertNull(harness.storage.rawEnvelope)
    }

    @Test
    fun brokenKeyDuringSaveRotatesOnceAndRecoversCleanly() {
        val harness = TestHarness()
        harness.store.save("https://talk.example.com", "synthetic_placeholder_token_old")

        // Simulate hardware key permanent invalidation on first encrypt attempt.
        harness.crypto.failNextEncryptIfUsingExistingKey = true

        harness.store.save("https://talk.example.org/voice", "synthetic_placeholder_token_new")

        val loaded = harness.store.load()
        assertEquals(
            DeviceCredentials("https://talk.example.org/voice", "synthetic_placeholder_token_new"),
            loaded,
        )
    }

    @Test
    fun unrecoverableKeyErrorDuringLoadFailsClosedWipesStorageAndDestroysBrokenKey() {
        val harness = TestHarness()
        harness.store.save("https://talk.example.com", "synthetic_placeholder_token_broken_load")

        harness.crypto.failNextDecryptWithInvalidKey = true

        assertNull(harness.store.load())
        assertNull(harness.storage.rawEnvelope)
        assertFalse("Broken key should be destroyed", harness.crypto.hasKey)
    }

    @Test
    fun tamperedEnvelopeOrAadMismatchFailsClosedAndCleansStorage() {
        val harness = TestHarness()
        harness.store.save("https://talk.example.com", "synthetic_placeholder_token_tamper")
        val validEnvelope = harness.storage.rawEnvelope!!
        val validRaw = Base64.getDecoder().decode(validEnvelope)

        // 1. Flip a bit in the GCM tag/ciphertext.
        val flippedCipher = validRaw.copyOf()
        flippedCipher[flippedCipher.lastIndex] =
            (flippedCipher[flippedCipher.lastIndex].toInt() xor 0x01).toByte()
        harness.storage.rawEnvelope = Base64.getEncoder().encodeToString(flippedCipher)
        assertNull(harness.store.load())
        assertNull(harness.storage.rawEnvelope)

        // 2. Flip envelope version byte.
        val wrongVersion = validRaw.copyOf()
        wrongVersion[0] = 0x02
        harness.storage.rawEnvelope = Base64.getEncoder().encodeToString(wrongVersion)
        assertNull(harness.store.load())
        assertNull(harness.storage.rawEnvelope)

        // 3. Corrupt Base64 string.
        harness.storage.rawEnvelope = "%%%not-valid-base64%%%"
        assertNull(harness.store.load())
        assertNull(harness.storage.rawEnvelope)

        // 4. Simulate tampered SharedPreferences schema (unexpected extra key / non-String type).
        harness.storage.rawEnvelope = validEnvelope
        harness.storage.forceCorruptedRead = true
        assertNull(harness.store.load())
        assertNull(harness.storage.rawEnvelope)

        // 5. Wrong AAD scope (e.g., cross-package transplant attempt).
        harness.storage.rawEnvelope = validEnvelope
        val otherScopeStore = DeviceStore(
            storage = harness.storage,
            crypto = harness.crypto,
            aad = DeviceStore.buildAadForScope("dev.t3talk.other"),
        )
        assertNull(otherScopeStore.load())
        assertNull(harness.storage.rawEnvelope)
    }

    @Test
    fun commitFailureOnSaveFailsClosedAndNeverLeaksSecrets() {
        val harness = TestHarness()
        harness.store.save("https://talk.example.com", "synthetic_placeholder_initial")

        val newSecretToken = "synthetic_placeholder_uncommitted_secret"
        harness.storage.nextWriteReturnsFalse = true

        val error = try {
            harness.store.save("https://talk.example.org", newSecretToken)
            fail("Expected IllegalStateException when commit() returns false")
            throw AssertionError()
        } catch (e: IllegalStateException) {
            e
        }

        val message = error.message ?: ""
        assertTrue(message.isNotBlank())
        assertNull(error.cause)
        assertFalse(message.contains(newSecretToken))
        assertFalse(error.stackTraceToString().contains(newSecretToken))

        // Failed replacement fails closed rather than silently retaining previous credentials.
        assertFalse(harness.crypto.hasKey)
        assertNull(harness.store.load())
    }

    @Test
    fun commitFailureOnClearStillCryptographicallyErasesKey() {
        val harness = TestHarness()
        harness.store.save("https://talk.example.com", "synthetic_placeholder_to_clear")

        harness.storage.nextClearReturnsFalse = true

        try {
            harness.store.clear()
            fail("Expected IllegalStateException when storage clear commit() returns false")
        } catch (e: IllegalStateException) {
            assertTrue((e.message ?: "").isNotBlank())
            assertNull(e.cause)
        }

        // Even though disk commit failed, the key was destroyed so ciphertext is permanently dead.
        assertFalse(harness.crypto.hasKey)
        assertNull(harness.store.load())
    }

    @Test
    fun validationFailureOnSavePreservesExistingCredentialsAndHidesSecrets() {
        val harness = TestHarness()
        val original = DeviceCredentials(
            baseUrl = "https://talk.example.com",
            token = "synthetic_placeholder_preserved",
        )
        harness.store.save(original.baseUrl, original.token)

        val badSecretToken = "synthetic_bad_token\r\nX-Injected:1"
        val tokenError = try {
            harness.store.save("https://talk.example.org", badSecretToken)
            fail("Expected IllegalArgumentException for header-injection token")
            throw AssertionError()
        } catch (e: IllegalArgumentException) {
            e
        }
        assertFalse((tokenError.message ?: "").contains("synthetic_bad_token"))
        assertNull(tokenError.cause)

        val urlError = try {
            harness.store.save("http://talk.example.org", "synthetic_placeholder_other")
            fail("Expected IllegalArgumentException for non-loopback HTTP")
            throw AssertionError()
        } catch (e: IllegalArgumentException) {
            e
        }
        assertFalse((urlError.message ?: "").contains("synthetic_placeholder_other"))
        assertNull(urlError.cause)

        // Existing valid credentials remain untouched when pre-flight validation rejects input.
        assertEquals(original, harness.store.load())
    }

    @Test
    fun deviceCredentialsToStringRedactsTokenAndUntrustedUrl() {
        val secretToken = "synthetic_placeholder_secret_999"
        val creds = DeviceCredentials(
            baseUrl = "https://talk.example.com:8443/sub",
            token = secretToken,
        )
        val rendered = creds.toString()

        assertEquals(
            "DeviceCredentials(baseUrl=https://talk.example.com:8443/sub, token=[REDACTED])",
            rendered,
        )
        assertFalse(rendered.contains(secretToken))

        val swapped = DeviceCredentials(baseUrl = secretToken, token = "https://talk.example.com")
        val swappedRendered = swapped.toString()
        assertFalse(swappedRendered.contains(secretToken))
        assertEquals("DeviceCredentials(baseUrl=[REDACTED], token=[REDACTED])", swappedRendered)
    }

    private class TestHarness {
        val storage = InMemoryKeyValueStorage()
        val crypto = JcaAesGcmSecretBox()
        val store = DeviceStore(
            storage = storage,
            crypto = crypto,
            aad = DeviceStore.buildAadForScope("dev.t3talk"),
        )
    }

    private class InMemoryKeyValueStorage : DeviceStore.KeyValueStorage {
        var rawEnvelope: String? = null
        var forceCorruptedRead: Boolean = false
        var nextWriteReturnsFalse: Boolean = false
        var nextClearReturnsFalse: Boolean = false
        var writeCommits: Int = 0
        var clearCommits: Int = 0

        override fun readEnvelope(): DeviceStore.StorageRead {
            if (forceCorruptedRead) {
                forceCorruptedRead = false
                return DeviceStore.StorageRead.Corrupted
            }
            val current = rawEnvelope
            return if (current == null) {
                DeviceStore.StorageRead.Empty
            } else {
                DeviceStore.StorageRead.Present(current)
            }
        }

        override fun writeEnvelope(envelope: String): Boolean {
            if (nextWriteReturnsFalse) {
                nextWriteReturnsFalse = false
                return false
            }
            rawEnvelope = envelope
            writeCommits++
            return true
        }

        override fun clear(): Boolean {
            if (nextClearReturnsFalse) {
                nextClearReturnsFalse = false
                return false
            }
            rawEnvelope = null
            clearCommits++
            return true
        }
    }

    @Test
    fun directAndPairedEndpointsAreDifferentEvenWithTheSameUrl() {
        val store = TestHarness().store
        val resource = "https://t3.example.org/mcp"
        store.save(resource, "linked")
        assertEquals(DeviceCredentials(resource, "linked"), store.load())
        store.save(resource, "oauth", direct = true)
        assertEquals(DeviceCredentials(resource, "oauth", true), store.load())
        assertTrue(runCatching { store.save("https://t3.example.org", "invalid", direct = true) }.isFailure)
        assertEquals("oauth", store.load()?.token)
    }

    @Test
    fun expiredCredentialCannotEraseNewLogin() {
        val store = TestHarness().store
        store.save("https://t3.example.org/mcp", "previous")
        val previous = requireNotNull(store.load())
        store.save(previous.baseUrl, "replacement")
        store.clearIf(previous)
        assertEquals("replacement", store.load()?.token)
        store.clearIf(DeviceCredentials(previous.baseUrl, "replacement"))
        assertNull(store.load())
    }

    internal class JcaAesGcmSecretBox : DeviceStore.SecretBox {
        private var currentKey: SecretKey? = null
        var failNextEncryptIfUsingExistingKey: Boolean = false
        var failNextDecryptWithInvalidKey: Boolean = false

        val hasKey: Boolean
            get() = currentKey != null

        fun simulateKeyLoss() {
            currentKey = null
        }

        fun rotateToUnrelatedKey() {
            currentKey = generateAes256Key()
        }

        override fun encrypt(plaintext: ByteArray, aad: ByteArray): DeviceStore.EncryptedBlob {
            val existing = currentKey
            if (existing != null) {
                if (failNextEncryptIfUsingExistingKey) {
                    failNextEncryptIfUsingExistingKey = false
                    // Mirror AndroidKeyStoreSecretBox behavior: wipe invalidated key and rotate once.
                    currentKey = null
                } else {
                    return encryptWith(existing, plaintext, aad)
                }
            }
            val fresh = generateAes256Key()
            currentKey = fresh
            return encryptWith(fresh, plaintext, aad)
        }

        override fun decrypt(blob: DeviceStore.EncryptedBlob, aad: ByteArray): ByteArray? {
            val key = currentKey ?: return null
            if (failNextDecryptWithInvalidKey) {
                failNextDecryptWithInvalidKey = false
                currentKey = null
                throw InvalidKeyException("Simulated hardware key invalidation")
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                key,
                GCMParameterSpec(DeviceStore.GCM_TAG_LENGTH_BITS, blob.iv),
            )
            cipher.updateAAD(aad)
            return cipher.doFinal(blob.ciphertextWithTag)
        }

        override fun destroyKey() {
            currentKey = null
        }

        private fun encryptWith(
            key: SecretKey,
            plaintext: ByteArray,
            aad: ByteArray,
        ): DeviceStore.EncryptedBlob {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(aad)
            val ciphertext = cipher.doFinal(plaintext)
            return DeviceStore.EncryptedBlob(iv = cipher.iv, ciphertextWithTag = ciphertext)
        }

        private fun generateAes256Key(): SecretKey {
            val generator = KeyGenerator.getInstance("AES")
            generator.init(256)
            return generator.generateKey()
        }
    }
}
