package dev.t3talk.security

import org.junit.Assert.*
import org.junit.Test
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class OpenAiKeyStoreTest {
    private class MemoryStorage : DeviceStore.KeyValueStorage {
        var value: String? = null
        override fun readEnvelope(): DeviceStore.StorageRead =
            value?.let { DeviceStore.StorageRead.Present(it) } ?: DeviceStore.StorageRead.Empty
        override fun writeEnvelope(envelope: String): Boolean { value = envelope; return true }
        override fun clear(): Boolean { value = null; return true }
    }

    private class FakeSecretBox : DeviceStore.SecretBox {
        private var key: SecretKey? = null
        private val rng = SecureRandom()
        private fun ensureKey(): SecretKey = key ?: KeyGenerator.getInstance("AES").run {
            init(256, rng); generateKey().also { key = it }
        }
        override fun encrypt(plaintext: ByteArray, aad: ByteArray): DeviceStore.EncryptedBlob {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val iv = ByteArray(12).also(rng::nextBytes)
            cipher.init(Cipher.ENCRYPT_MODE, ensureKey(), GCMParameterSpec(128, iv))
            cipher.updateAAD(aad)
            return DeviceStore.EncryptedBlob(iv, cipher.doFinal(plaintext))
        }
        override fun decrypt(blob: DeviceStore.EncryptedBlob, aad: ByteArray): ByteArray? {
            val k = key ?: return null
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, blob.iv))
            cipher.updateAAD(aad)
            return cipher.doFinal(blob.ciphertextWithTag)
        }
        override fun destroyKey() { key = null }
    }

    private val sampleKey = "sk-proj-TestOnlyFakeKey1234567890abcdef"
    private val aad = OpenAiKeyStore.buildAadForScope("dev.t3talk.test")

    @Test fun roundTripSaveLoadAndClear() {
        val storage = MemoryStorage()
        val store = OpenAiKeyStore(storage, FakeSecretBox(), aad)
        assertNull(store.load())
        assertFalse(store.hasKey())

        store.save("  $sampleKey\n")
        assertTrue(store.hasKey())
        assertEquals(sampleKey, store.load())
        assertFalse(storage.value!!.contains(sampleKey))
        assertFalse(store.toString().contains(sampleKey))

        store.clear()
        assertNull(store.load())
        assertFalse(store.hasKey())
        assertNull(storage.value)
    }

    @Test fun validationRejectsAdminBlankAndMalformedKeys() {
        assertThrows(IllegalArgumentException::class.java) { OpenAiKeyStore.validateKey("") }
        assertThrows(IllegalArgumentException::class.java) { OpenAiKeyStore.validateKey("not-a-key-123456789012345") }
        assertThrows(IllegalArgumentException::class.java) { OpenAiKeyStore.validateKey("sk-short") }
        assertThrows(IllegalArgumentException::class.java) { OpenAiKeyStore.validateKey("sk-proj-bad key with spaces 1234") }
        val admin = assertThrows(IllegalArgumentException::class.java) {
            OpenAiKeyStore.validateKey("sk-admin-12345678901234567890")
        }
        assertTrue(admin.message!!.contains("Admin"))
    }

    @Test fun maskingAndFingerprintAreStableAndLeakFree() {
        val masked = OpenAiKeyStore.masked(sampleKey)
        assertEquals("sk-proj-…cdef", masked)
        assertFalse(masked.contains("TestOnlyFake"))
        val fp1 = OpenAiKeyStore.fingerprint(sampleKey)
        val fp2 = OpenAiKeyStore.fingerprint(" $sampleKey ")
        assertEquals(12, fp1.length)
        assertEquals(fp1, fp2)
        assertNotEquals(fp1, OpenAiKeyStore.fingerprint("sk-proj-AnotherFakeKey1234567890xyz"))
    }

    @Test fun corruptedCiphertextFailsClosedAndCleansStorage() {
        val storage = MemoryStorage()
        val box = FakeSecretBox()
        val store = OpenAiKeyStore(storage, box, aad)
        store.save(sampleKey)
        storage.value = "corrupted!!!"
        assertNull(store.load())
        assertNull(storage.value)

        // Wrong AAD also fails closed.
        store.save(sampleKey)
        val other = OpenAiKeyStore(storage, box, OpenAiKeyStore.buildAadForScope("dev.t3talk.other"))
        assertNull(other.load())
        assertNull(storage.value)
    }
}
