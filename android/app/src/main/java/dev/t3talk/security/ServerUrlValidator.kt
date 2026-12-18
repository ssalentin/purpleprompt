package dev.t3talk.security

import java.net.IDN
import java.net.URI
import java.util.Locale

/**
 * Strict validator and canonicalizer for Purple Prompt server base URLs.
 *
 * Security invariants:
 * - Only `https://` is accepted for remote hosts; `http://` is restricted strictly to
 *   local loopback (`localhost`, `127.0.0.1`, and `[::1]`) for `adb reverse` development.
 *   Note: `*.localhost` subdomains are intentionally rejected for `http://` because Android's
 *   Bionic resolver does not hardcode `.localhost` subdomains in `/system/etc/hosts` and may
 *   query untrusted network DNS servers.
 * - Rejects userinfo (`user:pass@`), query strings (`?...`), fragments (`#...`), backslashes,
 *   control/whitespace/bidi-formatting characters, IPv6 zone IDs, IPv4-mapped/compatible IPv6
 *   literals, octal/hex/shortened IPv4 forms, unspecified (`0.0.0.0`, `[::]`), and multicast hosts.
 * - Performs zero DNS resolution (`InetAddress.getByName` is never called), preventing both
 *   `NetworkOnMainThreadException` and DNS-rebinding races during validation.
 * - Canonicalizes scheme and host to lowercase ASCII (IDN labels via STD3 ToASCII, IPv6 via
 *   RFC 5952), strips default ports (`:443` for `https`, `:80` for `http`), validates optional
 *   safe subpaths (`[A-Za-z0-9._~-]+` segments without dot-navigation or empty segments), and
 *   trims any single trailing slash.
 * - Never embeds raw input or secrets in exception messages or causes.
 */
internal object ServerUrlValidator {
    internal const val MAX_URL_LENGTH = 1024
    private const val MAX_DNS_HOST_LENGTH = 253
    private const val MAX_DNS_LABEL_LENGTH = 63
    private const val MAX_SUBPATH_LENGTH = 256
    private const val MAX_SUBPATH_SEGMENTS = 16
    private const val MAX_SUBPATH_SEGMENT_LENGTH = 128

    private data class HostResult(
        val canonicalHost: String,
        val isLoopback: Boolean,
    )

    fun canonicalize(rawUrl: String): String {
        if (rawUrl.isEmpty()) {
            throw IllegalArgumentException("Server-Adresse darf nicht leer sein.")
        }
        if (rawUrl.length > MAX_URL_LENGTH) {
            throw IllegalArgumentException("Die Server-Adresse überschreitet die maximale Länge.")
        }
        if (containsForbiddenUrlChars(rawUrl)) {
            throw IllegalArgumentException("Die Server-Adresse enthält ungültige Zeichen.")
        }

        val colonIdx = rawUrl.indexOf(':')
        if (
            colonIdx <= 0 ||
            !isValidSchemeSyntax(rawUrl, colonIdx) ||
            !rawUrl.startsWith("//", colonIdx + 1)
        ) {
            throw IllegalArgumentException(
                "Ungültige Server-Adresse. Ein gültiges Protokoll (https://) ist erforderlich.",
            )
        }

        val scheme = rawUrl.substring(0, colonIdx).lowercase(Locale.ROOT)
        if (scheme != "https" && scheme != "http") {
            throw IllegalArgumentException(
                "Ungültiges Protokoll der Server-Adresse. Nur HTTPS (oder lokales HTTP für die Entwicklung) ist erlaubt.",
            )
        }

        val afterScheme = rawUrl.substring(colonIdx + 3)
        if (afterScheme.indexOf('?') >= 0 || afterScheme.indexOf('#') >= 0) {
            throw IllegalArgumentException(
                "Die Server-Basisadresse darf keine Abfrageparameter oder Fragmente enthalten.",
            )
        }

        val slashIdx = afterScheme.indexOf('/')
        val authority = if (slashIdx >= 0) afterScheme.substring(0, slashIdx) else afterScheme
        val rawPath = if (slashIdx >= 0) afterScheme.substring(slashIdx) else ""

        if (authority.isEmpty()) {
            throw IllegalArgumentException("Ungültiger Server-Hostname.")
        }
        if (authority.indexOf('@') >= 0) {
            throw IllegalArgumentException("Anmeldedaten in der Server-Adresse sind nicht erlaubt.")
        }

        val (hostResult, rawPort) = parseAuthority(authority)
        val canonicalPort = parseAndCanonicalizePort(scheme, rawPort)

        if (scheme == "http" && !hostResult.isLoopback) {
            throw IllegalArgumentException(
                "Unverschlüsseltes HTTP ist nur für lokale Loopback-Adressen (localhost, 127.0.0.1, [::1]) erlaubt.",
            )
        }

        val canonicalPath = validateAndCanonicalizePath(rawPath)
        val portSuffix = if (canonicalPort != null) ":$canonicalPort" else ""
        val canonicalUrl = "$scheme://${hostResult.canonicalHost}$portSuffix$canonicalPath"

        if (canonicalUrl.length > MAX_URL_LENGTH) {
            throw IllegalArgumentException("Die Server-Adresse überschreitet die maximale Länge.")
        }

        // Final structural verification against java.net.URI without leaking input on failure.
        try {
            val verified = URI(canonicalUrl)
            if (verified.scheme == null || verified.rawAuthority == null) {
                throw IllegalArgumentException("Ungültige Server-Adresse.")
            }
        } catch (ignored: Exception) {
            throw IllegalArgumentException("Ungültige Server-Adresse.")
        }

        return canonicalUrl
    }

    /**
     * Produces a safe display form of [candidateUrl] for `toString()` implementations.
     * If [candidateUrl] is not a strictly valid server base URL (for example, if a secret token
     * was accidentally passed in the URL parameter or userinfo/query/fragment is present),
     * `[REDACTED]` is returned so secrets never leak into logs.
     */
    fun redactForDisplay(candidateUrl: String): String =
        try {
            canonicalize(candidateUrl)
        } catch (ignored: Exception) {
            "[REDACTED]"
        }

    internal fun containsForbiddenUrlChars(input: String): Boolean {
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            if (ch == '\\') return true
            if (ch.code <= 0x20 || ch.code == 0x7F || ch.code in 0x80..0x9F) return true
            if (ch.isHighSurrogate()) {
                if (i + 1 >= input.length || !input[i + 1].isLowSurrogate()) {
                    return true
                }
                val cp = Character.toCodePoint(ch, input[i + 1])
                if (isForbiddenCodePoint(cp)) return true
                i += 2
                continue
            } else if (ch.isLowSurrogate()) {
                return true
            }
            if (isForbiddenCodePoint(ch.code)) return true
            i++
        }
        return false
    }

    private fun isForbiddenCodePoint(cp: Int): Boolean {
        if (Character.isWhitespace(cp) || Character.isSpaceChar(cp) || Character.isISOControl(cp)) {
            return true
        }
        return when (Character.getType(cp)) {
            Character.CONTROL.toInt(),
            Character.FORMAT.toInt(),
            Character.PRIVATE_USE.toInt(),
            Character.SURROGATE.toInt(),
            Character.UNASSIGNED.toInt(),
            Character.LINE_SEPARATOR.toInt(),
            Character.PARAGRAPH_SEPARATOR.toInt(),
            Character.SPACE_SEPARATOR.toInt(),
            -> true
            else -> false
        }
    }

    internal fun isValidSchemeSyntax(input: String, schemeEndExclusive: Int): Boolean {
        if (schemeEndExclusive <= 0) return false
        val first = input[0]
        if (!isAsciiAlpha(first)) return false
        for (i in 1 until schemeEndExclusive) {
            val c = input[i]
            if (!isAsciiAlpha(c) && !isAsciiDigit(c) && c != '+' && c != '-' && c != '.') {
                return false
            }
        }
        return true
    }

    private fun parseAuthority(authority: String): Pair<HostResult, String?> {
        if (authority.startsWith("[")) {
            val closeBracket = authority.indexOf(']')
            if (closeBracket <= 1) {
                throw IllegalArgumentException("Ungültiger Server-Hostname.")
            }
            val rawIpv6 = authority.substring(1, closeBracket)
            if (rawIpv6.indexOf('[') >= 0 || rawIpv6.indexOf(']') >= 0) {
                throw IllegalArgumentException("Ungültiger Server-Hostname.")
            }
            val rawPort = when {
                closeBracket == authority.length - 1 -> null
                authority[closeBracket + 1] == ':' -> authority.substring(closeBracket + 2)
                else -> throw IllegalArgumentException("Ungültiger Server-Hostname.")
            }
            return parseIpv6Host(rawIpv6) to rawPort
        }

        if (authority.indexOf('[') >= 0 || authority.indexOf(']') >= 0) {
            throw IllegalArgumentException("Ungültiger Server-Hostname.")
        }

        val firstColon = authority.indexOf(':')
        if (firstColon >= 0 && authority.indexOf(':', firstColon + 1) >= 0) {
            // Unbracketed IPv6 or multiple port delimiters.
            throw IllegalArgumentException("Ungültiger Server-Hostname.")
        }

        val rawHost = if (firstColon >= 0) authority.substring(0, firstColon) else authority
        val rawPort = if (firstColon >= 0) authority.substring(firstColon + 1) else null
        return parseNonBracketedHost(rawHost) to rawPort
    }

    private fun parseNonBracketedHost(rawHost: String): HostResult {
        if (
            rawHost.isEmpty() ||
            rawHost.startsWith(".") ||
            rawHost.endsWith(".") ||
            rawHost.contains("..") ||
            rawHost.indexOf('%') >= 0
        ) {
            throw IllegalArgumentException("Ungültiger Server-Hostname.")
        }

        val rawLabels = rawHost.split('.')
        val asciiLabels = ArrayList<String>(rawLabels.size)
        for (rawLabel in rawLabels) {
            asciiLabels.add(toAsciiDnsLabelOrCandidate(rawLabel))
        }

        val lastLabel = asciiLabels.last()
        val isIpv4Candidate =
            lastLabel.all { isAsciiDigit(it) } || isHexIntegerLiteral(lastLabel)

        if (isIpv4Candidate) {
            return parseStrictIpv4Host(rawHost, rawLabels)
        }

        for (label in asciiLabels) {
            validateDnsLabel(label)
        }

        val canonicalHost = asciiLabels.joinToString(".")
        if (canonicalHost.length > MAX_DNS_HOST_LENGTH) {
            throw IllegalArgumentException("Ungültiger Server-Hostname.")
        }

        val isLoopback = canonicalHost == "localhost"
        return HostResult(canonicalHost = canonicalHost, isLoopback = isLoopback)
    }

    private fun toAsciiDnsLabelOrCandidate(rawLabel: String): String {
        if (rawLabel.isEmpty()) {
            throw IllegalArgumentException("Ungültiger Server-Hostname.")
        }
        val isPureAscii = rawLabel.all { it.code < 0x80 }
        if (isPureAscii) {
            return rawLabel.lowercase(Locale.ROOT)
        }
        val ascii = try {
            IDN.toASCII(rawLabel, IDN.USE_STD3_ASCII_RULES).lowercase(Locale.ROOT)
        } catch (ignored: Exception) {
            throw IllegalArgumentException("Ungültiger Server-Hostname.")
        }
        if (ascii.isEmpty() || ascii.indexOf('.') >= 0) {
            throw IllegalArgumentException("Ungültiger Server-Hostname.")
        }
        return ascii
    }

    private fun validateDnsLabel(asciiLabel: String) {
        if (asciiLabel.isEmpty() || asciiLabel.length > MAX_DNS_LABEL_LENGTH) {
            throw IllegalArgumentException("Ungültiger Server-Hostname.")
        }
        if (!isAsciiLowerAlnum(asciiLabel.first()) || !isAsciiLowerAlnum(asciiLabel.last())) {
            throw IllegalArgumentException("Ungültiger Server-Hostname.")
        }
        for (c in asciiLabel) {
            if (!isAsciiLowerAlnum(c) && c != '-') {
                throw IllegalArgumentException("Ungültiger Server-Hostname.")
            }
        }
        if (asciiLabel.startsWith("xn--")) {
            if (asciiLabel.length <= 4) {
                throw IllegalArgumentException("Ungültiger Server-Hostname.")
            }
            // IDN.toUnicode returns the input unchanged when punycode is malformed (RFC 3490 §4.2).
            val unicode = try {
                IDN.toUnicode(asciiLabel, IDN.USE_STD3_ASCII_RULES)
            } catch (ignored: Exception) {
                throw IllegalArgumentException("Ungültiger Server-Hostname.")
            }
            if (unicode.equals(asciiLabel, ignoreCase = true)) {
                throw IllegalArgumentException("Ungültiger Server-Hostname.")
            }
            val roundTripAscii = try {
                IDN.toASCII(unicode, IDN.USE_STD3_ASCII_RULES).lowercase(Locale.ROOT)
            } catch (ignored: Exception) {
                throw IllegalArgumentException("Ungültiger Server-Hostname.")
            }
            if (roundTripAscii != asciiLabel) {
                throw IllegalArgumentException("Ungültiger Server-Hostname.")
            }
        }
    }

    private fun parseStrictIpv4Host(rawHost: String, rawLabels: List<String>): HostResult {
        if (!rawHost.all { isAsciiDigit(it) || it == '.' } || rawLabels.size != 4) {
            throw IllegalArgumentException("Ungültige IPv4-Server-Adresse.")
        }
        val octets = parseStrictIpv4Octets(rawLabels)

        // Reject 0.0.0.0/8 ("this network" / unspecified) and multicast/reserved/broadcast >= 224.0.0.0.
        if (octets[0] == 0 || octets[0] >= 224) {
            throw IllegalArgumentException("Ungültige IPv4-Server-Adresse.")
        }
        // Reject loopback network (127.0.0.0) and loopback broadcast (127.255.255.255).
        if (octets[0] == 127) {
            val hostBitsAllZero = octets[1] == 0 && octets[2] == 0 && octets[3] == 0
            val hostBitsAllOne = octets[1] == 255 && octets[2] == 255 && octets[3] == 255
            if (hostBitsAllZero || hostBitsAllOne) {
                throw IllegalArgumentException("Ungültige IPv4-Server-Adresse.")
            }
        }

        val canonical = "${octets[0]}.${octets[1]}.${octets[2]}.${octets[3]}"
        return HostResult(canonicalHost = canonical, isLoopback = canonical == "127.0.0.1")
    }

    private fun parseStrictIpv4Octets(rawLabels: List<String>): IntArray {
        if (rawLabels.size != 4) {
            throw IllegalArgumentException("Ungültige IPv4-Server-Adresse.")
        }
        val octets = IntArray(4)
        for (i in 0 until 4) {
            val part = rawLabels[i]
            if (part.isEmpty() || part.length > 3 || !part.all { isAsciiDigit(it) }) {
                throw IllegalArgumentException("Ungültige IPv4-Server-Adresse.")
            }
            if (part.length > 1 && part[0] == '0') {
                // Reject octal / leading-zero IPv4 notation to prevent parser differentials.
                throw IllegalArgumentException("Ungültige IPv4-Server-Adresse.")
            }
            val value = part.toInt()
            if (value !in 0..255) {
                throw IllegalArgumentException("Ungültige IPv4-Server-Adresse.")
            }
            octets[i] = value
        }
        return octets
    }

    private fun parseIpv6Host(rawIpv6: String): HostResult {
        if (rawIpv6.isEmpty() || rawIpv6.length > 45 || rawIpv6.indexOf('%') >= 0) {
            throw IllegalArgumentException("Ungültige IPv6-Server-Adresse.")
        }
        if (rawIpv6.contains(":::")) {
            throw IllegalArgumentException("Ungültige IPv6-Server-Adresse.")
        }
        if (
            (rawIpv6.startsWith(":") && !rawIpv6.startsWith("::")) ||
            (rawIpv6.endsWith(":") && !rawIpv6.endsWith("::"))
        ) {
            throw IllegalArgumentException("Ungültige IPv6-Server-Adresse.")
        }

        val doubleColonIdx = rawIpv6.indexOf("::")
        if (doubleColonIdx >= 0 && rawIpv6.indexOf("::", doubleColonIdx + 2) >= 0) {
            throw IllegalArgumentException("Ungültige IPv6-Server-Adresse.")
        }

        val leftTokens: List<String>
        val rightTokens: List<String>
        val hasDoubleColon = doubleColonIdx >= 0
        if (hasDoubleColon) {
            val leftPart = rawIpv6.substring(0, doubleColonIdx)
            val rightPart = rawIpv6.substring(doubleColonIdx + 2)
            leftTokens = if (leftPart.isEmpty()) emptyList() else leftPart.split(':')
            rightTokens = if (rightPart.isEmpty()) emptyList() else rightPart.split(':')
        } else {
            leftTokens = rawIpv6.split(':')
            rightTokens = emptyList()
        }

        val leftWords = parseIpv6TokenSequence(
            tokens = leftTokens,
            allowTrailingIpv4 = !hasDoubleColon || rightTokens.isEmpty(),
        )
        val rightWords = parseIpv6TokenSequence(
            tokens = rightTokens,
            allowTrailingIpv4 = true,
        )

        val words = IntArray(8)
        if (hasDoubleColon) {
            if (leftWords.size + rightWords.size > 7) {
                throw IllegalArgumentException("Ungültige IPv6-Server-Adresse.")
            }
            for (i in leftWords.indices) {
                words[i] = leftWords[i]
            }
            val rightOffset = 8 - rightWords.size
            for (i in rightWords.indices) {
                words[rightOffset + i] = rightWords[i]
            }
        } else {
            if (leftWords.size != 8) {
                throw IllegalArgumentException("Ungültige IPv6-Server-Adresse.")
            }
            for (i in 0 until 8) {
                words[i] = leftWords[i]
            }
        }

        val prefix80Zero =
            words[0] == 0 && words[1] == 0 && words[2] == 0 && words[3] == 0 && words[4] == 0
        val isLoopback = prefix80Zero && words[5] == 0 && words[6] == 0 && words[7] == 1
        val isUnspecified = prefix80Zero && words[5] == 0 && words[6] == 0 && words[7] == 0
        val isIpv4Mapped = prefix80Zero && words[5] == 0xFFFF
        val isIpv4Compatible = prefix80Zero && words[5] == 0 && !isLoopback && !isUnspecified
        val isMulticast = (words[0] and 0xFF00) == 0xFF00

        if (isUnspecified || isIpv4Mapped || isIpv4Compatible || isMulticast) {
            throw IllegalArgumentException("Ungültige IPv6-Server-Adresse.")
        }

        return HostResult(
            canonicalHost = formatCanonicalIpv6(words),
            isLoopback = isLoopback,
        )
    }

    private fun parseIpv6TokenSequence(
        tokens: List<String>,
        allowTrailingIpv4: Boolean,
    ): List<Int> {
        if (tokens.isEmpty()) return emptyList()
        val words = ArrayList<Int>(tokens.size + 1)
        for (i in tokens.indices) {
            val token = tokens[i]
            if (token.indexOf('.') >= 0) {
                if (!allowTrailingIpv4 || i != tokens.lastIndex) {
                    throw IllegalArgumentException("Ungültige IPv6-Server-Adresse.")
                }
                val octets = parseStrictIpv4Octets(token.split('.'))
                words.add((octets[0] shl 8) or octets[1])
                words.add((octets[2] shl 8) or octets[3])
            } else {
                if (token.isEmpty() || token.length > 4 || !token.all { isAsciiHex(it) }) {
                    throw IllegalArgumentException("Ungültige IPv6-Server-Adresse.")
                }
                words.add(token.toInt(16))
            }
        }
        return words
    }

    /** Formats an 8-word IPv6 address per RFC 5952 inside `[...]` brackets. */
    private fun formatCanonicalIpv6(words: IntArray): String {
        var bestStart = -1
        var bestLen = 0
        var curStart = -1
        var curLen = 0
        for (i in 0 until 8) {
            if (words[i] == 0) {
                if (curStart == -1) {
                    curStart = i
                    curLen = 1
                } else {
                    curLen++
                }
                if (curLen >= 2 && curLen > bestLen) {
                    bestStart = curStart
                    bestLen = curLen
                }
            } else {
                curStart = -1
                curLen = 0
            }
        }

        val sb = StringBuilder("[")
        var i = 0
        while (i < 8) {
            if (i == bestStart) {
                sb.append("::")
                i += bestLen
                continue
            }
            if (i > 0 && (bestStart == -1 || i != bestStart + bestLen)) {
                sb.append(':')
            }
            sb.append(words[i].toString(16))
            i++
        }
        sb.append(']')
        return sb.toString()
    }

    private fun parseAndCanonicalizePort(scheme: String, rawPort: String?): Int? {
        if (rawPort == null) return null
        if (
            rawPort.isEmpty() ||
            rawPort.length > 5 ||
            rawPort[0] == '0' ||
            !rawPort.all { isAsciiDigit(it) }
        ) {
            throw IllegalArgumentException(
                "Ungültiger Server-Port. Erlaubt ist ein Bereich von 1 bis 65535.",
            )
        }
        val port = rawPort.toInt()
        if (port !in 1..65535) {
            throw IllegalArgumentException(
                "Ungültiger Server-Port. Erlaubt ist ein Bereich von 1 bis 65535.",
            )
        }
        val isDefaultPort = (scheme == "https" && port == 443) || (scheme == "http" && port == 80)
        return if (isDefaultPort) null else port
    }

    private fun validateAndCanonicalizePath(rawPath: String): String {
        if (rawPath.isEmpty() || rawPath == "/") {
            return ""
        }
        if (!rawPath.startsWith("/") || rawPath.endsWith("//")) {
            throw IllegalArgumentException(
                "Ungültiger Server-Unterpfad. Nur sichere Pfadsegmente ohne Pfadnavigation sind erlaubt.",
            )
        }

        val trimmedPath = if (rawPath.endsWith("/")) {
            rawPath.substring(0, rawPath.length - 1)
        } else {
            rawPath
        }

        if (trimmedPath.length > MAX_SUBPATH_LENGTH) {
            throw IllegalArgumentException("Der Server-Unterpfad überschreitet die maximale Länge.")
        }

        val segments = trimmedPath.substring(1).split('/')
        if (segments.isEmpty() || segments.size > MAX_SUBPATH_SEGMENTS) {
            throw IllegalArgumentException(
                "Ungültiger Server-Unterpfad. Nur sichere Pfadsegmente ohne Pfadnavigation sind erlaubt.",
            )
        }

        for (segment in segments) {
            if (
                segment.isEmpty() ||
                segment.length > MAX_SUBPATH_SEGMENT_LENGTH ||
                segment == "." ||
                segment == ".." ||
                segment.startsWith(".") ||
                segment.contains("..") ||
                !segment.all { isSafeSubpathChar(it) }
            ) {
                throw IllegalArgumentException(
                    "Ungültiger Server-Unterpfad. Nur sichere Pfadsegmente ohne Pfadnavigation sind erlaubt.",
                )
            }
        }

        return trimmedPath
    }

    private fun isHexIntegerLiteral(label: String): Boolean =
        label.length > 2 &&
            label.startsWith("0x") &&
            label.substring(2).all { isAsciiHex(it) }

    private fun isSafeSubpathChar(c: Char): Boolean =
        isAsciiAlpha(c) || isAsciiDigit(c) || c == '-' || c == '_' || c == '.' || c == '~'

    private fun isAsciiAlpha(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z'
    private fun isAsciiLowerAlnum(c: Char): Boolean = c in 'a'..'z' || c in '0'..'9'
    private fun isAsciiDigit(c: Char): Boolean = c in '0'..'9'
    private fun isAsciiHex(c: Char): Boolean =
        c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'
}
