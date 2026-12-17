package dev.t3talk.security

import android.content.SharedPreferences
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64

/**
 * Best-effort cache for the paired gateway's last catalogue only. A different pairing,
 * keystore reset, failed authentication or an expired snapshot always takes the cold path.
 * The alias is independent of the credential store, so cache failure cannot unpair a device.
 */
internal class BootstrapCache(
    private val prefs: SharedPreferences,
    credentials: DeviceCredentials,
    private val crypto: DeviceStore.SecretBox = DeviceStore.AndroidKeyStoreSecretBox("dev.t3talk.catalog.v1"),
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val aad = MessageDigest.getInstance("SHA-256").digest(
        ("dev.t3talk.catalog.v1\u0000" + credentials.baseUrl + "\u0000" + credentials.token).toByteArray(),
    )
    private val name = "catalog.v1"

    fun store(json: String) {
        if (json.length > 128 * 1024) return
        runCatching {
            val text = json.toByteArray()
            val data = ByteBuffer.allocate(8 + text.size).putLong(now()).put(text).array()
            try {
                val blob = crypto.encrypt(data, aad)
                val encoded = Base64.getEncoder().encodeToString(blob.iv + blob.ciphertextWithTag)
                prefs.edit().putString(name, encoded).apply()
            } finally {
                text.fill(0)
                data.fill(0)
            }
        }
    }

    fun load(): String? = runCatching {
        val raw = prefs.getString(name, null) ?: return null
        if (raw.length > 768 * 1024) return null
        val data = Base64.getDecoder().decode(raw)
        val n = DeviceStore.GCM_IV_LENGTH_BYTES
        if (data.size < n + 24) return null
        val decoded = crypto.decrypt(DeviceStore.EncryptedBlob(data.copyOfRange(0, n),
            data.copyOfRange(n, data.size)), aad) ?: return null
        try {
            if (now() - ByteBuffer.wrap(decoded).long !in 0L..86_400_000L) return null
            String(decoded, 8, decoded.size - 8, Charsets.UTF_8)
        } finally {
            decoded.fill(0)
        }
    }.getOrNull()
}
