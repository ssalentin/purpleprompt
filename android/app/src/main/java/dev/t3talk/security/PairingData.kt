package dev.t3talk.security

/**
 * Validated and canonicalized pairing parameters parsed by [PairingInput].
 *
 * [toString] never exposes [code] (and redacts [baseUrl] if it is not a strictly valid
 * canonical server URL).
 */
data class PairingData(
    val baseUrl: String,
    val code: String,
) {
    override fun toString(): String {
        val safeUrl = ServerUrlValidator.redactForDisplay(baseUrl)
        return "PairingData(baseUrl=$safeUrl, code=[REDACTED])"
    }
}
