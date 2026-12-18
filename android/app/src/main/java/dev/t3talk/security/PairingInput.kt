package dev.t3talk.security

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Strict parser for Purple Prompt pairing deep links and web pairing URLs, hardened against hostile
 * Android `Intent` payloads, parameter pollution, parser differentials, and secret leakage.
 *
 * Accepted formats:
 * 1. `t3talk://pair?server=<percent-encoded>&code=<percent-encoded>`
 * 2. `https://<hostname>[:port][/optional-subpath]/#pair=<code>` (with optional trailing slash
 *    before `#pair=<code>`, and `http://` permitted strictly for local loopback `adb` dev).
 */
object PairingInput {
    internal const val MAX_RAW_INPUT_LENGTH = 4096
    internal const val MIN_CODE_LENGTH = 8
    internal const val MAX_CODE_LENGTH = 128

    /**
     * Parses, validates, and canonicalizes [text] into [PairingData].
     *
     * @throws IllegalArgumentException with a German validation message (containing no secrets
     *   or untrusted input fragments) if [text] is malformed or violates security constraints.
     */
    fun parse(text: String): PairingData {
        if (text.length > MAX_RAW_INPUT_LENGTH) {
            throw IllegalArgumentException("Kopplungsdaten überschreiten die maximale Länge.")
        }

        val trimmed = trimOuterAsciiWhitespace(text)
        if (trimmed.isEmpty()) {
            throw IllegalArgumentException("Kopplungsdaten dürfen nicht leer sein.")
        }

        if (ServerUrlValidator.containsForbiddenUrlChars(trimmed)) {
            throw IllegalArgumentException(
                "Kopplungsdaten enthalten ungültige Steuerzeichen oder Leerzeichen.",
            )
        }

        val colonIdx = trimmed.indexOf(':')
        if (
            colonIdx <= 0 ||
            !ServerUrlValidator.isValidSchemeSyntax(trimmed, colonIdx) ||
            !trimmed.startsWith("//", colonIdx + 1)
        ) {
            throw IllegalArgumentException(
                "Ungültiges Kopplungsformat. Erwartet wird ein t3talk://-Link oder eine https://-Adresse mit Kopplungscode.",
            )
        }

        val scheme = trimmed.substring(0, colonIdx).lowercase(Locale.ROOT)
        val remainder = trimmed.substring(colonIdx + 3)

        return when (scheme) {
            "t3talk" -> parseDeepLink(remainder)
            "https", "http" -> parseWebPairingUrl(scheme, remainder)
            else -> throw IllegalArgumentException(
                "Ungültiges Kopplungsformat. Erwartet wird ein t3talk://-Link oder eine https://-Adresse mit Kopplungscode.",
            )
        }
    }

    private fun parseDeepLink(remainder: String): PairingData {
        if (!remainder.all { it.code in 0x21..0x7E }) {
            throw IllegalArgumentException("Ungültiger t3talk://-Kopplungslink.")
        }
        if (remainder.indexOf('#') >= 0) {
            throw IllegalArgumentException(
                "Ungültiger t3talk://-Kopplungslink. Fragmente sind nicht erlaubt.",
            )
        }

        val queryIdx = remainder.indexOf('?')
        if (queryIdx <= 0) {
            throw IllegalArgumentException(
                "Ungültige Parameter im Kopplungslink. Erforderlich sind genau 'server' und 'code'.",
            )
        }

        val authorityAndPath = remainder.substring(0, queryIdx).lowercase(Locale.ROOT)
        if (authorityAndPath != "pair" && authorityAndPath != "pair/") {
            throw IllegalArgumentException("Ungültiger t3talk://-Kopplungslink.")
        }

        val rawQuery = remainder.substring(queryIdx + 1)
        if (rawQuery.isEmpty()) {
            throw IllegalArgumentException(
                "Ungültige Parameter im Kopplungslink. Erforderlich sind genau 'server' und 'code'.",
            )
        }

        var rawServer: String? = null
        var rawCode: String? = null

        for (part in rawQuery.split('&')) {
            if (part.isEmpty()) {
                throw IllegalArgumentException(
                    "Ungültige Parameter im Kopplungslink. Erforderlich sind genau 'server' und 'code'.",
                )
            }
            val eqIdx = part.indexOf('=')
            if (eqIdx <= 0) {
                throw IllegalArgumentException(
                    "Ungültige Parameter im Kopplungslink. Erforderlich sind genau 'server' und 'code'.",
                )
            }
            val key = part.substring(0, eqIdx)
            val value = part.substring(eqIdx + 1)

            when (key) {
                "server" -> {
                    if (rawServer != null) {
                        throw IllegalArgumentException(
                            "Doppelter Parameter 'server' im Kopplungslink ist nicht erlaubt.",
                        )
                    }
                    rawServer = value
                }
                "code" -> {
                    if (rawCode != null) {
                        throw IllegalArgumentException(
                            "Doppelter Parameter 'code' im Kopplungslink ist nicht erlaubt.",
                        )
                    }
                    rawCode = value
                }
                else -> throw IllegalArgumentException(
                    "Ungültige Parameter im Kopplungslink. Erforderlich sind genau 'server' und 'code'.",
                )
            }
        }

        val serverParam = rawServer
        val codeParam = rawCode
        if (serverParam == null || codeParam == null) {
            throw IllegalArgumentException(
                "Ungültige Parameter im Kopplungslink. Erforderlich sind genau 'server' und 'code'.",
            )
        }

        val decodedServer = percentDecodeUtf8(serverParam)
        val decodedCode = percentDecodeUtf8(codeParam)

        val canonicalUrl = ServerUrlValidator.canonicalize(decodedServer)
        val validatedCode = validatePairingCode(decodedCode)

        return PairingData(baseUrl = canonicalUrl, code = validatedCode)
    }

    private fun parseWebPairingUrl(scheme: String, remainder: String): PairingData {
        val hashIdx = remainder.indexOf('#')
        if (hashIdx < 0) {
            // Validate the server portion first so security violations (e.g. non-loopback HTTP)
            // report accurate errors before reporting the missing #pair= fragment.
            ServerUrlValidator.canonicalize("$scheme://$remainder")
            throw IllegalArgumentException(
                "Kopplungscode fehlt im Adress-Fragment (#pair=...).",
            )
        }

        val serverPart = remainder.substring(0, hashIdx)
        val rawFragment = remainder.substring(hashIdx + 1)

        val canonicalUrl = ServerUrlValidator.canonicalize("$scheme://$serverPart")

        if (rawFragment.isEmpty()) {
            throw IllegalArgumentException(
                "Kopplungscode fehlt im Adress-Fragment (#pair=...).",
            )
        }
        if (rawFragment.indexOf('#') >= 0 || !rawFragment.all { it.code in 0x21..0x7E }) {
            throw IllegalArgumentException("Ungültiges Adress-Fragment für die Kopplung.")
        }
        if (!rawFragment.startsWith(FRAGMENT_PAIR_PREFIX)) {
            throw IllegalArgumentException("Ungültiges Adress-Fragment für die Kopplung.")
        }

        val rawCode = rawFragment.substring(FRAGMENT_PAIR_PREFIX.length)
        if (rawCode.isEmpty()) {
            throw IllegalArgumentException("Kopplungscode fehlt.")
        }
        if (rawCode.indexOf('&') >= 0 || rawCode.indexOf('=') >= 0) {
            throw IllegalArgumentException("Ungültiges Adress-Fragment für die Kopplung.")
        }

        val decodedCode = percentDecodeUtf8(rawCode)
        val validatedCode = validatePairingCode(decodedCode)

        return PairingData(baseUrl = canonicalUrl, code = validatedCode)
    }

    internal fun validatePairingCode(code: String): String {
        if (code.isEmpty()) {
            throw IllegalArgumentException("Kopplungscode fehlt.")
        }
        if (code.length !in MIN_CODE_LENGTH..MAX_CODE_LENGTH) {
            throw IllegalArgumentException(
                "Ungültige Länge des Kopplungscodes. Erlaubt sind 8 bis 128 Zeichen.",
            )
        }
        for (c in code) {
            val allowed =
                (c in 'A'..'Z') ||
                    (c in 'a'..'z') ||
                    (c in '0'..'9') ||
                    c == '_' ||
                    c == '-'
            if (!allowed) {
                throw IllegalArgumentException(
                    "Kopplungscode enthält ungültige Zeichen. Erlaubt sind nur Buchstaben, Ziffern, '-' und '_'.",
                )
            }
        }
        return code
    }

    /**
     * Strict RFC 3986 UTF-8 percent-decoder. Does not convert `+` to space, rejects malformed
     * `%XX` sequences, and rejects invalid/overlong UTF-8 byte sequences.
     */
    internal fun percentDecodeUtf8(encoded: String): String {
        if (encoded.indexOf('%') < 0) {
            for (c in encoded) {
                if (c.code !in 0x21..0x7E) {
                    throw IllegalArgumentException("Ungültige Zeichen im Kopplungslink.")
                }
            }
            return encoded
        }

        val bytes = ByteArray(encoded.length)
        var byteCount = 0
        try {
            var i = 0
            while (i < encoded.length) {
                val c = encoded[i]
                if (c == '%') {
                    if (i + 2 >= encoded.length) {
                        throw IllegalArgumentException(
                            "Ungültige Prozentkodierung im Kopplungslink.",
                        )
                    }
                    val hi = hexDigitValue(encoded[i + 1])
                    val lo = hexDigitValue(encoded[i + 2])
                    if (hi < 0 || lo < 0) {
                        throw IllegalArgumentException(
                            "Ungültige Prozentkodierung im Kopplungslink.",
                        )
                    }
                    bytes[byteCount++] = ((hi shl 4) or lo).toByte()
                    i += 3
                } else {
                    if (c.code !in 0x21..0x7E) {
                        throw IllegalArgumentException("Ungültige Zeichen im Kopplungslink.")
                    }
                    bytes[byteCount++] = c.code.toByte()
                    i++
                }
            }

            val decoder = StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            return try {
                decoder.decode(ByteBuffer.wrap(bytes, 0, byteCount)).toString()
            } catch (ignored: Exception) {
                throw IllegalArgumentException("Ungültige UTF-8-Kodierung im Kopplungslink.")
            }
        } finally {
            bytes.fill(0, 0, byteCount)
        }
    }

    private fun trimOuterAsciiWhitespace(s: String): String {
        var start = 0
        var end = s.length
        while (start < end && isTrimmableAsciiWhitespace(s[start])) {
            start++
        }
        while (end > start && isTrimmableAsciiWhitespace(s[end - 1])) {
            end--
         }
        return if (start == 0 && end == s.length) s else s.substring(start, end)
    }

    private fun isTrimmableAsciiWhitespace(c: Char): Boolean =
        c == ' ' || c == '\t' || c == '\r' || c == '\n'

    private fun hexDigitValue(c: Char): Int =
        when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            in 'A'..'F' -> c - 'A' + 10
            else -> -1
        }

    private const val FRAGMENT_PAIR_PREFIX = "pair="
}
