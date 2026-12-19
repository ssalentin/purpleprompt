package dev.t3talk.security

import android.content.Context
import android.content.SharedPreferences
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64

/**
 * Encrypted persistent store for an optional user-supplied OpenAI API key backed by
 * `AndroidKeyStore` (AES-256-GCM) and synchronous `SharedPreferences` (`commit()`).
 *
 * Security properties mirror [DeviceStore]:
 * - Single AES-256-GCM ciphertext with app-scoped AAD and randomized IVs.
 * - Fails closed on corruption, tampering, or restore/key loss by wiping stale state.
 * - Wipes temporary plaintext byte arrays in `finally`.
 * - Never exposes raw keys in exceptions or `toString()`.
 */
class OpenAiKeyStore internal constructor(
    private val storage: DeviceStore.KeyValueStorage,
    private val crypto: DeviceStore.SecretBox,
    private val aad: ByteArray,
) {
    constructor(context: Context) : this(
        storage = SharedPrefsStorage(resolveContext(context)),
        crypto = DeviceStore.AndroidKeyStoreSecretBox(KEY_ALIAS),
        aad = buildAad(context),
    )

    fun save(rawKey: String) {
        val key = validateKey(rawKey)
        synchronized(LOCK) {
            var plaintext: ByteArray? = null
            try {
                val bytes = encodeStrictUtf8(key)
                plaintext = bytes
                val blob = crypto.encrypt(bytes, aad)
                val envelope = encodeEnvelope(blob)
                if (!storage.writeEnvelope(envelope)) {
                    throw IllegalStateException("Commit failed")
                }
            } catch (ignored: Exception) {
                failClosedCleanupQuietly()
                throw IllegalStateException("Der API-Schlüssel konnte nicht sicher gespeichert werden.")
            } finally {
                plaintext?.fill(0)
            }
        }
    }

    fun load(): String? {
        synchronized(LOCK) {
            val encoded = when (val read = storage.readEnvelope()) {
                is DeviceStore.StorageRead.Empty -> return null
                is DeviceStore.StorageRead.Corrupted -> {
                    storage.clearQuietly()
                    return null
                }
                is DeviceStore.StorageRead.Present -> read.envelope
            }
            var plaintext: ByteArray? = null
            return try {
                val blob = decodeEnvelope(encoded)
                val decrypted = crypto.decrypt(blob, aad)
                if (decrypted == null) {
                    storage.clearQuietly()
                    return null
                }
                plaintext = decrypted
                validateKey(decodeStrictUtf8(decrypted))
            } catch (ignored: Exception) {
                storage.clearQuietly()
                null
            } finally {
                plaintext?.fill(0)
            }
        }
    }

    fun hasKey(): Boolean = load() != null

    fun clear() {
        synchronized(LOCK) {
            var keyDestroyed = true
            try {
                crypto.destroyKey()
            } catch (ignored: Exception) {
                keyDestroyed = false
            }
            val storageCleared = try {
                storage.clear()
            } catch (ignored: Exception) {
                false
            }
            if (!keyDestroyed || !storageCleared) {
                throw IllegalStateException("Der API-Schlüssel konnte nicht sicher gelöscht werden.")
            }
        }
    }

    override fun toString(): String = "OpenAiKeyStore(configured=${runCatching { hasKey() }.getOrDefault(false)})"

    private fun failClosedCleanupQuietly() {
        try {
            crypto.destroyKey()
        } catch (ignored: Exception) {
        }
        storage.clearQuietly()
    }

    private class SharedPrefsStorage(private val context: Context) : DeviceStore.KeyValueStorage {
        private fun prefs(): SharedPreferences =
            context.getSharedPreferences(PREFS_FILE_NAME, Context.MODE_PRIVATE)

        override fun readEnvelope(): DeviceStore.StorageRead = try {
            val all = prefs().all
            when {
                all.isEmpty() -> DeviceStore.StorageRead.Empty
                all.size != 1 || !all.containsKey(PREFS_KEY_ENVELOPE) -> DeviceStore.StorageRead.Corrupted
                else -> {
                    val value = all[PREFS_KEY_ENVELOPE]
                    if (value is String && value.isNotEmpty()) DeviceStore.StorageRead.Present(value)
                    else DeviceStore.StorageRead.Corrupted
                }
            }
        } catch (ignored: Exception) {
            DeviceStore.StorageRead.Corrupted
        }

        override fun writeEnvelope(envelope: String): Boolean =
            prefs().edit().clear().putString(PREFS_KEY_ENVELOPE, envelope).commit()

        override fun clear(): Boolean =
            prefs().edit().clear().commit()
    }

    companion object {
        private val LOCK = Any()

        private const val KEY_ALIAS = "dev.t3talk.security.openai_key.v1"
        private const val PREFS_FILE_NAME = "dev.t3talk.security.openai_key.no_backup"
        private const val PREFS_KEY_ENVELOPE = "envelope_v1"

        private const val ENVELOPE_VERSION: Byte = 1
        private const val GCM_IV_BYTES = DeviceStore.GCM_IV_LENGTH_BYTES
        private const val GCM_TAG_BYTES = DeviceStore.GCM_TAG_LENGTH_BITS / 8
        private const val MIN_KEY_LENGTH = 20
        private const val MAX_KEY_LENGTH = 512
        private const val MAX_ENVELOPE_BYTES = 2048
        private const val MAX_ENCODED_ENVELOPE_LENGTH = 3072

        private const val AAD_PREFIX = "dev.t3talk.security.OpenAiKeyStore:v1:"
        private const val DEFAULT_AAD_SCOPE = "dev.t3talk"

        fun validateKey(rawKey: String): String {
            val trimmed = rawKey.trim()
            if (trimmed.isEmpty()) {
                throw IllegalArgumentException("Der OpenAI API-Schlüssel darf nicht leer sein.")
            }
            if (trimmed.startsWith("sk-admin-")) {
                throw IllegalArgumentException("Bitte einen Projekt- oder Standard-API-Schlüssel verwenden, keinen Admin-Schlüssel.")
            }
            if (!trimmed.startsWith("sk-")) {
                throw IllegalArgumentException("Der OpenAI API-Schlüssel muss mit „sk-“ beginnen.")
            }
            if (trimmed.length !in MIN_KEY_LENGTH..MAX_KEY_LENGTH) {
                throw IllegalArgumentException("Die Länge des API-Schlüssels ist ungültig.")
            }
            for (c in trimmed) {
                if (c.code !in 0x21..0x7E) {
                    throw IllegalArgumentException("Der API-Schlüssel enthält ungültige Zeichen.")
                }
            }
            return trimmed
        }

        fun fingerprint(apiKey: String): String {
            val bytes = apiKey.trim().toByteArray(StandardCharsets.UTF_8)
            return try {
                val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
                buildString(12) {
                    for (i in 0 until 6) {
                        val v = digest[i].toInt() and 0xFF
                        append("0123456789abcdef"[v ushr 4])
                        append("0123456789abcdef"[v and 0x0F])
                    }
                }
            } finally {
                bytes.fill(0)
            }
        }

        fun masked(apiKey: String): String {
            val key = apiKey.trim()
            if (key.length < 12) return "sk-…"
            val prefix = when {
                key.startsWith("sk-svcacct-") -> "sk-svcacct-"
                key.startsWith("sk-proj-") -> "sk-proj-"
                else -> "sk-"
            }
            return prefix + "…" + key.takeLast(4)
        }

        private fun resolveContext(context: Context): Context {
            if (context.isDeviceProtectedStorage) return context
            return context.applicationContext ?: context
        }

        private fun buildAad(context: Context): ByteArray {
            val pkg = try {
                context.packageName
            } catch (ignored: Exception) {
                null
            }
            return buildAadForScope(if (pkg.isNullOrBlank()) DEFAULT_AAD_SCOPE else pkg)
        }

        internal fun buildAadForScope(scope: String): ByteArray {
            val normalized = if (scope.isBlank()) DEFAULT_AAD_SCOPE else scope
            return "$AAD_PREFIX$normalized".toByteArray(StandardCharsets.UTF_8)
        }

        private fun encodeEnvelope(blob: DeviceStore.EncryptedBlob): String {
            require(blob.iv.size == GCM_IV_BYTES)
            require(blob.ciphertextWithTag.size > GCM_TAG_BYTES)
            val total = 2 + blob.iv.size + blob.ciphertextWithTag.size
            require(total <= MAX_ENVELOPE_BYTES)
            val out = ByteArray(total)
            out[0] = ENVELOPE_VERSION
            out[1] = blob.iv.size.toByte()
            System.arraycopy(blob.iv, 0, out, 2, blob.iv.size)
            System.arraycopy(blob.ciphertextWithTag, 0, out, 2 + blob.iv.size, blob.ciphertextWithTag.size)
            return Base64.getEncoder().encodeToString(out)
        }

        private fun decodeEnvelope(encoded: String): DeviceStore.EncryptedBlob {
            require(encoded.isNotEmpty() && encoded.length <= MAX_ENCODED_ENVELOPE_LENGTH)
            val raw = Base64.getDecoder().decode(encoded)
            val minSize = 2 + GCM_IV_BYTES + GCM_TAG_BYTES + MIN_KEY_LENGTH
            require(raw.size in minSize..MAX_ENVELOPE_BYTES)
            require(raw[0] == ENVELOPE_VERSION)
            val ivLen = raw[1].toInt() and 0xFF
            require(ivLen == GCM_IV_BYTES)
            require(raw.size - 2 - ivLen > GCM_TAG_BYTES)
            return DeviceStore.EncryptedBlob(
                raw.copyOfRange(2, 2 + ivLen),
                raw.copyOfRange(2 + ivLen, raw.size),
            )
        }

        private fun encodeStrictUtf8(text: String): ByteArray {
            val encoder = StandardCharsets.UTF_8.newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val buffer = encoder.encode(CharBuffer.wrap(text))
            val out = ByteArray(buffer.remaining())
            buffer.get(out)
            return out
        }

        private fun decodeStrictUtf8(bytes: ByteArray): String {
            val decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            return decoder.decode(ByteBuffer.wrap(bytes)).toString()
        }
    }
}
