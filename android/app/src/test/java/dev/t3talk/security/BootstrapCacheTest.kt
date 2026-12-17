package dev.t3talk.security

import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BootstrapCacheTest {
    private val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("catalog-test", Context.MODE_PRIVATE)
    private val device = DeviceCredentials("https://voice.example.org", "local-credential")
    private val box = DeviceStoreTest.JcaAesGcmSecretBox()
    private var now = 100L
    private fun cache(d: DeviceCredentials = device) = BootstrapCache(prefs, d, box) { now }

    @Test fun catalogIsEncryptedScopedToTheCredentialAndExpiresWithoutAffectingPairing() {
        val content = """{"projects":["Vertraulicher Projektname"]}"""
        cache().store(content)
        assertFalse(prefs.all.values.toString().contains("Vertraulicher Projektname"))
        assertFalse(prefs.all.values.toString().contains(device.token))
        assertEquals(content, cache().load())
        assertNull(cache(device.copy(baseUrl = "https://other.example.org")).load())
        assertNull(cache(device.copy(token = "other-credential")).load())
        now = 10
        assertNull(cache().load())
        now = 86_400_101
        assertNull(cache().load())
        now = 100
        assertEquals(content, cache().load())
        box.rotateToUnrelatedKey()
        assertNull(cache().load())
    }

    @Test fun tamperingAndKeyLossTakeColdPath() {
        cache().store("not-a-secret")
        val raw = requireNotNull(prefs.getString("catalog.v1", null))
        // Change an actual byte in each part, even if a random IV starts with "XX".
        val original = java.util.Base64.getDecoder().decode(raw)
        for (index in intArrayOf(0, DeviceStore.GCM_IV_LENGTH_BYTES, original.lastIndex)) {
            val changed = original.copyOf()
            changed[index] = (changed[index].toInt() xor 1).toByte()
            val encoded = java.util.Base64.getEncoder().encodeToString(changed)
            assertNotEquals(raw, encoded)
            assertTrue(prefs.edit().putString("catalog.v1", encoded).commit())
            assertNull(cache().load())
        }
        cache().store("cache")
        box.simulateKeyLoss()
        assertNull(cache().load())
        cache().store("restored")
        assertEquals("restored", cache().load())
    }
}
