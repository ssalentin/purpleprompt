package dev.t3talk.security

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypted persistent store for [DeviceCredentials] backed by `AndroidKeyStore` (AES-256-GCM)
 * and synchronous `SharedPreferences` (`commit()`).
 *
 * Security properties:
 * - Both `baseUrl` and `token` are serialized into a single length-prefixed binary record and
 *   authenticated together in one AES-256-GCM ciphertext with 128-bit tag and app-scoped AAD,
 *   preventing ciphertext mix-and-match splicing between URL and token.
 * - IVs are always generated inside `AndroidKeyStore` (`RandomizedEncryptionRequired = true`).
 * - Backup restore / key loss / key invalidation is handled gracefully:
 *   - [load] fails closed (`null`), wipes unrecoverable or tampered preferences via `commit()`,
 *     and purges broken keystore entries without throwing or leaking secrets.
 *   - [save] validates inputs before touching state, automatically rotates a broken/invalidated
 *     keystore entry once if needed, uses synchronous `commit()`, wipes temporary plaintext
 *     buffers, and fails closed on storage/crypto errors with leak-free German error messages.
 *   - [clear] destroys the `AndroidKeyStore` key (cryptographic erasure) and clears preferences
 *     via synchronous `commit()`.
 */
class DeviceStore internal constructor(
    private val storage: KeyValueStorage,
    private val crypto: SecretBox,
    private val aad: ByteArray,
) {
    constructor(context: Context) : this(
        storage = SharedPreferencesStorage(resolveTargetContext(context)),
        crypto = AndroidKeyStoreSecretBox(KEY_ALIAS),
        aad = buildAad(context),
    )

    /**
     * Validates, canonicalizes, encrypts, and synchronously persists [baseUrl] and [token].
     *
     * @throws IllegalArgumentException with a German message (and no secrets) if [baseUrl] or
     *   [token] is invalid. Existing stored credentials are untouched on validation errors.
     * @throws IllegalStateException with a German message (and no secrets) if encryption or
     *   synchronous persistence fails; fails closed by wiping partial/stale state.
     */
    fun save(baseUrl: String, token: String, direct: Boolean = false) {
        val canonicalUrl = ServerUrlValidator.canonicalize(baseUrl)
        validateToken(token)
        require(!direct || canonicalUrl.endsWith("/mcp")) { "Ungültige MCP-Adresse." }

        synchronized(LOCK) {
            var plaintext: ByteArray? = null
            try {
                val encodedPayload = encodePayload(canonicalUrl, token, direct)
                plaintext = encodedPayload
                val blob = crypto.encrypt(encodedPayload, aad)
                val envelope = encodeEnvelope(blob)
                val committed = storage.writeEnvelope(envelope)
                if (!committed) {
                    throw IllegalStateException("Commit failed")
                }
            } catch (ignored: Exception) {
                failClosedCleanupQuietly()
                throw IllegalStateException("Anmeldedaten konnten nicht sicher gespeichert werden.")
            } finally {
                plaintext?.fill(0)
            }
        }
    }

    /**
     * Loads and decrypts persisted [DeviceCredentials], or returns `null` if none are stored
     * or if restore/key loss/tampering/corruption is detected (failing closed and cleaning up
     * unrecoverable state).
     */
    fun load(): DeviceCredentials? {
        synchronized(LOCK) {
            val encodedEnvelope = when (val read = storage.readEnvelope()) {
                is StorageRead.Empty -> return null
                is StorageRead.Corrupted -> {
                    storage.clearQuietly()
                    return null
                }
                is StorageRead.Present -> read.envelope
            }

            var plaintext: ByteArray? = null
            return try {
                val blob = decodeEnvelope(encodedEnvelope)
                val decrypted = crypto.decrypt(blob, aad)
                if (decrypted == null) {
                    // Key missing after backup/device restore; purge stale ciphertext.
                    storage.clearQuietly()
                    return null
                }
                plaintext = decrypted
                decodePayload(decrypted)
            } catch (ignored: Exception) {
                storage.clearQuietly()
                null
            } finally {
                plaintext?.fill(0)
            }
        }
    }

    /**
     * Cryptographically erases the `AndroidKeyStore` key and synchronously clears stored
     * ciphertext via `commit()`.
     *
     * @throws IllegalStateException with a German message if key destruction or synchronous
     *   storage deletion fails.
     */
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
                throw IllegalStateException("Anmeldedaten konnten nicht sicher gelöscht werden.")
            }
        }
    }

    /** A delayed 401 for a previous connection must not erase a later sign-in. */
    internal fun clearIf(expected: DeviceCredentials) {
        synchronized(LOCK) {
            if (load() == expected) clear()
        }
    }

    private fun failClosedCleanupQuietly() {
        try {
            crypto.destroyKey()
        } catch (ignored: Exception) {
            // Best-effort cryptographic erasure while failing closed.
        }
        storage.clearQuietly()
    }

    internal sealed class StorageRead {
        object Empty : StorageRead()
        object Corrupted : StorageRead()
        data class Present(val envelope: String) : StorageRead()
    }

    internal interface KeyValueStorage {
        fun readEnvelope(): StorageRead
        fun writeEnvelope(envelope: String): Boolean
        fun clear(): Boolean

        fun clearQuietly() {
            try {
                clear()
            } catch (ignored: Exception) {
                // Ignore cleanup failure when already failing closed.
            }
        }
    }

    internal class EncryptedBlob(
        val iv: ByteArray,
        val ciphertextWithTag: ByteArray,
    )

    internal interface SecretBox {
        fun encrypt(plaintext: ByteArray, aad: ByteArray): EncryptedBlob

        /**
         * Returns decrypted plaintext, or `null` when the backing key does not exist (e.g.,
         * after cloud/device backup restore where device-bound keystore keys are absent).
         * Throws on authentication failure, corrupted key material, or crypto provider errors.
         */
        fun decrypt(blob: EncryptedBlob, aad: ByteArray): ByteArray?

        fun destroyKey()
    }

    private class SharedPreferencesStorage(
        private val context: Context,
    ) : KeyValueStorage {
        private fun prefs(): SharedPreferences =
            context.getSharedPreferences(PREFS_FILE_NAME, Context.MODE_PRIVATE)

        override fun readEnvelope(): StorageRead =
            try {
                val allEntries = prefs().all
                when {
                    allEntries.isEmpty() -> StorageRead.Empty
                    allEntries.size != 1 || !allEntries.containsKey(PREFS_KEY_ENVELOPE) -> {
                        StorageRead.Corrupted
                    }
                    else -> {
                        val rawValue = allEntries[PREFS_KEY_ENVELOPE]
                        if (rawValue is String && rawValue.isNotEmpty()) {
                            StorageRead.Present(rawValue)
                        } else {
                            StorageRead.Corrupted
                        }
                    }
                }
            } catch (ignored: Exception) {
                StorageRead.Corrupted
            }

        override fun writeEnvelope(envelope: String): Boolean =
            prefs()
                .edit()
                .clear()
                .putString(PREFS_KEY_ENVELOPE, envelope)
                .commit()

        override fun clear(): Boolean =
            prefs()
                .edit()
                .clear()
                .commit()
    }

    internal class AndroidKeyStoreSecretBox(
        private val keyAlias: String,
    ) : SecretBox {
        override fun encrypt(plaintext: ByteArray, aad: ByteArray): EncryptedBlob {
            val keyStore = openKeyStore()
            val existingKey = loadExistingSecretKeyOrDeleteBroken(keyStore)
            if (existingKey != null) {
                try {
                    return encryptWithKey(existingKey, plaintext, aad)
                } catch (ignored: Exception) {
                    // Key was permanently invalidated or corrupted in hardware/TEE; rotate once.
                    deleteAliasQuietly(keyStore)
                }
            }
            val freshKey = generateSecretKey()
            return encryptWithKey(freshKey, plaintext, aad)
        }

        override fun decrypt(blob: EncryptedBlob, aad: ByteArray): ByteArray? {
            val keyStore = openKeyStore()
            val hasAlias = try {
                keyStore.containsAlias(keyAlias)
            } catch (e: Exception) {
                deleteAliasQuietly(keyStore)
                throw e
            }
            if (!hasAlias) {
                return null
            }

            val secretKey = try {
                val entryKey = keyStore.getKey(keyAlias, null)
                if (entryKey is SecretKey) {
                    entryKey
                } else {
                    deleteAliasQuietly(keyStore)
                    return null
                }
            } catch (e: Exception) {
                deleteAliasQuietly(keyStore)
                throw e
            }

            return try {
                val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    secretKey,
                    GCMParameterSpec(GCM_TAG_LENGTH_BITS, blob.iv),
                )
                cipher.updateAAD(aad)
                cipher.doFinal(blob.ciphertextWithTag)
            } catch (e: javax.crypto.AEADBadTagException) {
                // Ciphertext tampered or restored over a newly generated key; fail closed.
                throw e
            } catch (e: Exception) {
                // Invalidated/corrupted keystore key or provider error; drop broken key entry.
                deleteAliasQuietly(keyStore)
                throw e
            }
        }

        override fun destroyKey() {
            val keyStore = openKeyStore()
            if (keyStore.containsAlias(keyAlias)) {
                keyStore.deleteEntry(keyAlias)
            }
        }

        private fun openKeyStore(): KeyStore =
            KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

        private fun loadExistingSecretKeyOrDeleteBroken(keyStore: KeyStore): SecretKey? {
            val exists = try {
                keyStore.containsAlias(keyAlias)
            } catch (ignored: Exception) {
                deleteAliasQuietly(keyStore)
                return null
            }
            if (!exists) return null

            return try {
                val key = keyStore.getKey(keyAlias, null)
                if (key is SecretKey) {
                    key
                } else {
                    deleteAliasQuietly(keyStore)
                    null
                }
            } catch (ignored: Exception) {
                deleteAliasQuietly(keyStore)
                null
            }
        }

        private fun deleteAliasQuietly(keyStore: KeyStore) {
            try {
                if (keyStore.containsAlias(keyAlias)) {
                    keyStore.deleteEntry(keyAlias)
                }
            } catch (ignored: Exception) {
                // Best-effort removal of broken keystore alias.
            }
        }

        private fun generateSecretKey(): SecretKey {
            val keyGenerator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES,
                ANDROID_KEYSTORE,
            )
            val spec = KeyGenParameterSpec.Builder(
                keyAlias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(AES_KEY_SIZE_BITS)
                .setRandomizedEncryptionRequired(true)
                .build()
            keyGenerator.init(spec)
            return keyGenerator.generateKey()
        }

        private fun encryptWithKey(
            secretKey: SecretKey,
            plaintext: ByteArray,
            aad: ByteArray,
        ): EncryptedBlob {
            val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey)
            cipher.updateAAD(aad)
            val ciphertext = cipher.doFinal(plaintext)
            val iv: ByteArray? = cipher.iv
            if (iv == null || iv.size != GCM_IV_LENGTH_BYTES) {
                throw IllegalStateException("Unexpected GCM IV length")
            }
            return EncryptedBlob(iv = iv, ciphertextWithTag = ciphertext)
        }
    }

    companion object {
        private val LOCK = Any()

        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "dev.t3talk.security.device_credentials.v1"
        private const val PREFS_FILE_NAME = "dev.t3talk.security.device_store.no_backup"
        private const val PREFS_KEY_ENVELOPE = "envelope_v1"

        private const val CIPHER_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val AES_KEY_SIZE_BITS = 256
        internal const val GCM_IV_LENGTH_BYTES = 12
        internal const val GCM_TAG_LENGTH_BITS = 128
        private const val GCM_TAG_LENGTH_BYTES = GCM_TAG_LENGTH_BITS / 8

        private const val ENVELOPE_VERSION: Byte = 1
        private const val PAYLOAD_VERSION: Byte = 1
        // Kept inside the authenticated payload. A gateway URL is free to end in /mcp.
        private const val DIRECT_PAYLOAD: Byte = 2

        internal const val MAX_TOKEN_LENGTH = 4096
        private const val MAX_URL_BYTES = ServerUrlValidator.MAX_URL_LENGTH
        private const val MAX_TOKEN_BYTES = MAX_TOKEN_LENGTH
        private const val MAX_ENVELOPE_BYTES = 16_384
        private const val MAX_ENCODED_ENVELOPE_LENGTH = 24_576

        private const val AAD_PREFIX = "dev.t3talk.security.DeviceStore:v1:"
        private const val DEFAULT_AAD_SCOPE = "dev.t3talk"

        private fun resolveTargetContext(context: Context): Context {
            if (context.isDeviceProtectedStorage) {
                return context
            }
            val appCtx: Context? = context.applicationContext
            return appCtx ?: context
        }

        private fun buildAad(context: Context): ByteArray {
            val pkg: String? = try {
                context.packageName
            } catch (ignored: Exception) {
                null
            }
            val scope = if (pkg.isNullOrBlank()) DEFAULT_AAD_SCOPE else pkg
            return buildAadForScope(scope)
        }

        internal fun buildAadForScope(scope: String): ByteArray {
            val normalizedScope = if (scope.isBlank()) DEFAULT_AAD_SCOPE else scope
            return "$AAD_PREFIX$normalizedScope".toByteArray(StandardCharsets.UTF_8)
        }

        internal fun validateToken(token: String) {
            if (token.isBlank()) {
                throw IllegalArgumentException("Geräte-Token darf nicht leer sein.")
            }
            if (token.length > MAX_TOKEN_LENGTH) {
                throw IllegalArgumentException("Geräte-Token überschreitet die maximale Länge.")
            }
            for (c in token) {
                if (c.code !in 0x21..0x7E) {
                    throw IllegalArgumentException("Geräte-Token enthält ungültige Zeichen.")
                }
            }
        }

        private fun encodePayload(canonicalUrl: String, token: String, direct: Boolean): ByteArray {
            var urlBytes: ByteArray? = null
            var tokenBytes: ByteArray? = null
            try {
                val uBytes = encodeStrictUtf8(canonicalUrl)
                urlBytes = uBytes
                val tBytes = encodeStrictUtf8(token)
                tokenBytes = tBytes

                if (uBytes.isEmpty() || uBytes.size > MAX_URL_BYTES) {
                    throw IllegalArgumentException("Ungültige URL-Länge.")
                }
                if (tBytes.isEmpty() || tBytes.size > MAX_TOKEN_BYTES) {
                    throw IllegalArgumentException("Ungültige Token-Länge.")
                }

                val totalSize = 1 + 4 + uBytes.size + 4 + tBytes.size
                val out = ByteArray(totalSize)
                val buffer = ByteBuffer.wrap(out)
                buffer.put(if (direct) DIRECT_PAYLOAD else PAYLOAD_VERSION)
                buffer.putInt(uBytes.size)
                buffer.put(uBytes)
                buffer.putInt(tBytes.size)
                buffer.put(tBytes)
                return out
            } finally {
                urlBytes?.fill(0)
                tokenBytes?.fill(0)
            }
        }

        private fun decodePayload(plaintext: ByteArray): DeviceCredentials {
            // Minimum: 1 (version) + 4 (urlLen) + 1 (url) + 4 (tokenLen) + 1 (token) = 11 bytes.
            if (plaintext.size < 11) {
                throw IllegalArgumentException("Ungültiges Nutzdatenformat.")
            }
            val buffer = ByteBuffer.wrap(plaintext)
            val version = buffer.get()
            if (version != PAYLOAD_VERSION && version != DIRECT_PAYLOAD) {
                throw IllegalArgumentException("Nicht unterstützte Nutzdatenversion.")
            }

            val urlLen = buffer.int
            if (urlLen < 1 || urlLen > MAX_URL_BYTES || urlLen > buffer.remaining() - 5) {
                throw IllegalArgumentException("Ungültige URL-Länge.")
            }

            val urlBytes = ByteArray(urlLen)
            var tokenBytes: ByteArray? = null
            try {
                buffer.get(urlBytes)
                val tokenLen = buffer.int
                if (
                    tokenLen < 1 ||
                    tokenLen > MAX_TOKEN_BYTES ||
                    tokenLen != buffer.remaining()
                ) {
                    throw IllegalArgumentException("Ungültige Token-Länge.")
                }

                val tBytes = ByteArray(tokenLen)
                tokenBytes = tBytes
                buffer.get(tBytes)

                val decodedUrl = decodeStrictUtf8(urlBytes)
                val decodedToken = decodeStrictUtf8(tBytes)

                val canonicalUrl = ServerUrlValidator.canonicalize(decodedUrl)
                if (canonicalUrl != decodedUrl) {
                    throw IllegalArgumentException("Nicht-kanonische Server-Adresse im Speicher.")
                }
                validateToken(decodedToken)

                require(version != DIRECT_PAYLOAD || canonicalUrl.endsWith("/mcp"))
                return DeviceCredentials(canonicalUrl, decodedToken, direct = version == DIRECT_PAYLOAD)
            } finally {
                urlBytes.fill(0)
                tokenBytes?.fill(0)
            }
        }

        private fun encodeEnvelope(blob: EncryptedBlob): String {
            if (blob.iv.size != GCM_IV_LENGTH_BYTES) {
                throw IllegalStateException("Invalid IV length")
            }
            if (blob.ciphertextWithTag.size <= GCM_TAG_LENGTH_BYTES) {
                throw IllegalStateException("Invalid ciphertext length")
            }
            val totalSize = 2 + blob.iv.size + blob.ciphertextWithTag.size
            if (totalSize > MAX_ENVELOPE_BYTES) {
                throw IllegalStateException("Envelope exceeds maximum allowed size")
            }

            val out = ByteArray(totalSize)
            out[0] = ENVELOPE_VERSION
            out[1] = blob.iv.size.toByte()
            System.arraycopy(blob.iv, 0, out, 2, blob.iv.size)
            System.arraycopy(
                blob.ciphertextWithTag,
                0,
                out,
                2 + blob.iv.size,
                blob.ciphertextWithTag.size,
            )
            return Base64.getEncoder().encodeToString(out)
        }

        private fun decodeEnvelope(encodedEnvelope: String): EncryptedBlob {
            if (
                encodedEnvelope.isEmpty() ||
                encodedEnvelope.length > MAX_ENCODED_ENVELOPE_LENGTH
            ) {
                throw IllegalArgumentException("Ungültige Hüllgröße.")
            }
            val raw = Base64.getDecoder().decode(encodedEnvelope)
            // Minimum: 1 (version) + 1 (ivLen) + 12 (iv) + 16 (tag) + 11 (min plaintext) = 41 bytes.
            val minEnvelopeBytes = 2 + GCM_IV_LENGTH_BYTES + GCM_TAG_LENGTH_BYTES + 1
            if (raw.size < minEnvelopeBytes || raw.size > MAX_ENVELOPE_BYTES) {
                throw IllegalArgumentException("Ungültige Hülldaten.")
            }
            if (raw[0] != ENVELOPE_VERSION) {
                throw IllegalArgumentException("Nicht unterstützte Hüllversion.")
            }
            val ivLen = raw[1].toInt() and 0xFF
            if (ivLen != GCM_IV_LENGTH_BYTES) {
                throw IllegalArgumentException("Ungültige IV-Länge.")
            }
            val ciphertextLen = raw.size - 2 - ivLen
            if (ciphertextLen <= GCM_TAG_LENGTH_BYTES) {
                throw IllegalArgumentException("Ungültige Geheimtextlänge.")
            }

            val iv = raw.copyOfRange(2, 2 + ivLen)
            val ciphertext = raw.copyOfRange(2 + ivLen, raw.size)
            return EncryptedBlob(iv = iv, ciphertextWithTag = ciphertext)
        }

        private fun encodeStrictUtf8(text: String): ByteArray {
            val encoder = StandardCharsets.UTF_8
                .newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val buffer = encoder.encode(CharBuffer.wrap(text))
            val out = ByteArray(buffer.remaining())
            buffer.get(out)
            return out
        }

        private fun decodeStrictUtf8(bytes: ByteArray): String {
            val decoder = StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            return decoder.decode(ByteBuffer.wrap(bytes)).toString()
        }
    }
}
