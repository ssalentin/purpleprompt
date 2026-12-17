package dev.t3talk.direct

import android.content.SharedPreferences
import dev.t3talk.Problem
import dev.t3talk.security.DeviceCredentials
import dev.t3talk.security.DeviceStore
import java.security.MessageDigest
import java.util.Base64

internal interface DirectStore {
    fun read(name: String): String?
    fun write(name: String, data: String?)
    fun clear()
}

/**
 * Per sign-in at rest. Every field has its own authenticated purpose. No transcript or
 * tool results are persisted. A separate alias protects the T3 bearer in DeviceStore.
 */
internal class EncryptedDirectStore(
    private val prefs: SharedPreferences,
    credentials: DeviceCredentials,
    private val keys: DeviceStore.SecretBox = DeviceStore.AndroidKeyStoreSecretBox("dev.t3talk.direct.v1"),
) : DirectStore {
    private val scope = MessageDigest.getInstance("SHA-256")
        .digest(("dev.t3talk.direct.v1\u0000" + credentials.baseUrl + "\u0000" + credentials.token).toByteArray())
    private val prefix = "mcp." + Base64.getUrlEncoder().withoutPadding().encodeToString(scope) + "."
    private var closed = false

    @Synchronized override fun read(name: String): String? {
        check(!closed)
        val raw = prefs.getString(prefix + name, null) ?: return null
        return try {
            require(raw.length < 1_048_576)
            val bytes = Base64.getDecoder().decode(raw)
            val n = DeviceStore.GCM_IV_LENGTH_BYTES
            val blob = DeviceStore.EncryptedBlob(bytes.copyOfRange(0, n), bytes.copyOfRange(n, bytes.size))
            val clear = checkNotNull(keys.decrypt(blob, scope + name.toByteArray()))
            try { String(clear, Charsets.UTF_8) } finally { clear.fill(0) }
        } catch (_: Exception) {
            throw Problem("keystore", "Android konnte die gespeicherte Verbindung nicht entschlüsseln. Bitte neu anmelden.")
        }
    }

    @Synchronized override fun write(name: String, data: String?) {
        check(!closed)
        try {
            val edit = prefs.edit()
            if (data == null) edit.remove(prefix + name) else {
                val clear = data.toByteArray()
                try {
                    val blob = keys.encrypt(clear, scope + name.toByteArray())
                    edit.putString(prefix + name, Base64.getEncoder().encodeToString(blob.iv + blob.ciphertextWithTag))
                } finally { clear.fill(0) }
            }
            check(edit.commit())
        } catch (_: Exception) {
            throw Problem("keystore", "Android konnte die Einstellungen nicht sicher speichern.")
        }
    }

    @Synchronized override fun clear() {
        if (closed) return
        val edit = prefs.edit()
        for (key in prefs.all.keys) if (key.startsWith(prefix)) edit.remove(key)
        check(edit.commit())
        closed = true
    }
}
