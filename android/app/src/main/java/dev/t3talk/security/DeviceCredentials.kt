package dev.t3talk.security

/**
 * Persisted credentials for connecting to a paired Purple Prompt server.
 *
 * [toString] never exposes [token] (and redacts [baseUrl] if it is not a strictly valid
 * canonical server URL, protecting against accidental parameter swaps).
 */
data class DeviceCredentials(
    val baseUrl: String,
    val token: String,
    val direct: Boolean = false,
) {
    override fun toString(): String {
        val safeUrl = ServerUrlValidator.redactForDisplay(baseUrl)
        return "DeviceCredentials(baseUrl=$safeUrl, token=[REDACTED])"
    }
}
