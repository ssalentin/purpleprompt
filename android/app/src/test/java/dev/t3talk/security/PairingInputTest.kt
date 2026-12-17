package dev.t3talk.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PairingInputTest {

    @Test
    fun parsesDeepLinkAndCanonicalizesUrl() {
        val code = "PairCode_Alpha-01"
        val input =
            "t3talk://pair?server=HTTPS%3A%2F%2FTalk.Example.COM%3A443%2Fvoice%2F&code=$code"

        val parsed = PairingInput.parse(input)

        assertEquals("https://talk.example.com/voice", parsed.baseUrl)
        assertEquals(code, parsed.code)
    }

    @Test
    fun parsesDeepLinkWithReversedParameterOrderAndCustomPort() {
        val code = "AbCdEfGh_12345678"
        val input =
            "T3TALK://PAIR/?code=$code&server=https%3A%2F%2Ftalk.example.org%3A8443%2Fapps%2Ft3_v1.2%2F~box%2F"

        val parsed = PairingInput.parse(input)

        assertEquals("https://talk.example.org:8443/apps/t3_v1.2/~box", parsed.baseUrl)
        assertEquals(code, parsed.code)
    }

    @Test
    fun parsesWebPairingUrlWithAndWithoutTrailingSlash() {
        val code = "ValidCode-987654"

        val withRootSlash = PairingInput.parse("https://talk.example.com/#pair=$code")
        assertEquals("https://talk.example.com", withRootSlash.baseUrl)
        assertEquals(code, withRootSlash.code)

        val withoutRootSlash = PairingInput.parse("https://talk.example.com#pair=$code")
        assertEquals("https://talk.example.com", withoutRootSlash.baseUrl)
        assertEquals(code, withoutRootSlash.code)

        val withSubpathSlash = PairingInput.parse("https://talk.example.com:9443/t3talk/#pair=$code")
        assertEquals("https://talk.example.com:9443/t3talk", withSubpathSlash.baseUrl)
        assertEquals(code, withSubpathSlash.code)

        val withoutSubpathSlash =
            PairingInput.parse("https://talk.example.com:9443/t3talk#pair=$code")
        assertEquals("https://talk.example.com:9443/t3talk", withoutSubpathSlash.baseUrl)
        assertEquals(code, withoutSubpathSlash.code)
    }

    @Test
    fun trimsOuterAsciiWhitespaceOnly() {
        val code = "TrimTest_12345"
        val parsed = PairingInput.parse("  \n\thttps://talk.example.com/#pair=$code\r\n ")

        assertEquals("https://talk.example.com", parsed.baseUrl)
        assertEquals(code, parsed.code)
    }

    @Test
    fun canonicalizesIdnAndIpv6Addresses() {
        val code = "IdnIpv6_Code01"

        val idnWeb = PairingInput.parse("https://Hören.Example.com/#pair=$code")
        assertEquals("https://xn--hren-5qa.example.com", idnWeb.baseUrl)

        val idnDeepLink = PairingInput.parse(
            "t3talk://pair?server=https%3A%2F%2Fh%C3%B6ren.example.com%2F&code=$code",
        )
        assertEquals("https://xn--hren-5qa.example.com", idnDeepLink.baseUrl)

        val ipv6Compressed = PairingInput.parse(
            "https://[2001:0DB8:0000:0000:0000:0000:0000:0001]:443/sub/#pair=$code",
        )
        assertEquals("https://[2001:db8::1]/sub", ipv6Compressed.baseUrl)

        // RFC 5952: single zero field is not shortened to "::", and ties prefer leftmost run.
        val ipv6SingleZero = PairingInput.parse(
            "https://[2001:db8:0:1:1:1:1:1]:8443/#pair=$code",
        )
        assertEquals("https://[2001:db8:0:1:1:1:1:1]:8443", ipv6SingleZero.baseUrl)

        val ipv6TieBreak = PairingInput.parse(
            "https://[2001:db8:0:0:1:0:0:1]/#pair=$code",
        )
        assertEquals("https://[2001:db8::1:0:0:1]", ipv6TieBreak.baseUrl)
    }

    @Test
    fun allowsHttpStrictlyForLoopbackAdbDevelopment() {
        val code = "AdbLoopback_01"

        val ipv4Loop = PairingInput.parse("http://127.0.0.1:8080/dev/#pair=$code")
        assertEquals("http://127.0.0.1:8080/dev", ipv4Loop.baseUrl)

        val localhostDefaultPort = PairingInput.parse("http://LOCALHOST:80/#pair=$code")
        assertEquals("http://localhost", localhostDefaultPort.baseUrl)

        val ipv6LoopShort = PairingInput.parse("http://[::1]:3000/#pair=$code")
        assertEquals("http://[::1]:3000", ipv6LoopShort.baseUrl)

        val ipv6LoopExpanded = PairingInput.parse("http://[0:0:0:0:0:0:0:1]:3000/#pair=$code")
        assertEquals("http://[::1]:3000", ipv6LoopExpanded.baseUrl)

        val deepLinkLoop = PairingInput.parse(
            "t3talk://pair?server=http%3A%2F%2F127.0.0.1%3A8080%2F&code=$code",
        )
        assertEquals("http://127.0.0.1:8080", deepLinkLoop.baseUrl)
    }

    @Test
    fun acceptsCodeBoundaryLengthsAndAllowedCharset() {
        val minCode = "Az09_-12" // 8 chars
        val maxCode = "A".repeat(64) + "z_-9".repeat(16) // 128 chars

        val minParsed = PairingInput.parse("https://talk.example.com/#pair=$minCode")
        assertEquals(minCode, minParsed.code)

        val maxParsed = PairingInput.parse("https://talk.example.com/#pair=$maxCode")
        assertEquals(maxCode, maxParsed.code)
    }

    @Test
    fun rejectsNonLoopbackHttpAndLoopbackBypassTricksWithoutLeakingSecret() {
        val secret = "SensitivePairCode_99"
        val rejectedUrls = listOf(
            "http://talk.example.com/#pair=$secret",
            "http://10.0.2.2:8080/#pair=$secret",
            "http://127.0.0.2:8080/#pair=$secret",
            "http://192.0.2.10:8080/#pair=$secret",
            "http://sub.localhost:8080/#pair=$secret",
            "http://localhost.example.com/#pair=$secret",
            "http://127.0.0.1.example.com/#pair=$secret",
            "http://0x7f000001:8080/#pair=$secret",
            "http://0x7f.0.0.1:8080/#pair=$secret",
            "http://2130706433:8080/#pair=$secret",
            "http://0177.0.0.1:8080/#pair=$secret",
            "http://127.1:8080/#pair=$secret",
            "http://127.0.0.0:8080/#pair=$secret",
            "http://127.255.255.255:8080/#pair=$secret",
            "http://0.0.0.0:8080/#pair=$secret",
            "https://0.0.0.0:8443/#pair=$secret",
            "http://[::]:8080/#pair=$secret",
            "https://[::]:8443/#pair=$secret",
            "http://[::ffff:127.0.0.1]:8080/#pair=$secret",
            "http://[::ffff:7f00:1]:8080/#pair=$secret",
            "http://[::1%25wlan0]:8080/#pair=$secret",
            "https://[ff02::1]:8443/#pair=$secret",
            "t3talk://pair?server=http%3A%2F%2Ftalk.example.com&code=$secret",
        )

        for (candidate in rejectedUrls) {
            assertInvalidWithoutLeak(candidate, secret)
        }
    }

    @Test
    fun rejectsHostileIntentsTraversalParameterPollutionAndSmuggling() {
        val secret = "HostileTest_Secret88"
        val hostileInputs = listOf(
            "",
            "   ",
            "javascript:alert(1)//#pair=$secret",
            "file:///data/data/dev.t3talk/shared_prefs/#pair=$secret",
            "intent://pair?server=https%3A%2F%2Ftalk.example.com&code=$secret",
            "https://user:pass@talk.example.com/#pair=$secret",
            "https://talk.example.com\\@evil.example.org/#pair=$secret",
            "https://talk.example.com/?redirect=https://evil.example.org#pair=$secret",
            "https://talk.example.com//#pair=$secret",
            "https://talk.example.com/a//b/#pair=$secret",
            "https://talk.example.com/../#pair=$secret",
            "https://talk.example.com/a/../b/#pair=$secret",
            "https://talk.example.com/./#pair=$secret",
            "https://talk.example.com/.well-known/#pair=$secret",
            "https://talk.example.com/a..b/#pair=$secret",
            "https://talk.example.com/sub%2f../#pair=$secret",
            "https://talk.example.com/sub;jsessionid=123/#pair=$secret",
            "https://talk.example.com:0/#pair=$secret",
            "https://talk.example.com:0443/#pair=$secret",
            "https://talk.example.com:65536/#pair=$secret",
            "https://talk.example.com:/#pair=$secret",
            "https://talk.example.com.",
            "https://talk.example.com",
            "https://talk.example.com/#",
            "https://talk.example.com/#PAIR=$secret",
            "https://talk.example.com/#other=$secret",
            "https://talk.example.com/#pair=$secret&extra=1",
            "https://talk.example.com/#pair=$secret#second",
            "https://talk\u3002example.com/#pair=$secret",
            "https://talk.example.com/\u202E/#pair=$secret",
            "https://talk.example.com/\u0000/#pair=$secret",
            "t3talk://evil?server=https%3A%2F%2Ftalk.example.com&code=$secret",
            "t3talk://user@pair?server=https%3A%2F%2Ftalk.example.com&code=$secret",
            "t3talk://pair:8080?server=https%3A%2F%2Ftalk.example.com&code=$secret",
            "t3talk://pair/extra?server=https%3A%2F%2Ftalk.example.com&code=$secret",
            "t3talk://pair?server=https%3A%2F%2Ftalk.example.com&code=$secret#frag",
            "t3talk://pair?server=https%3A%2F%2Ftalk.example.com&server=https%3A%2F%2Fevil.example.org&code=$secret",
            "t3talk://pair?server=https%3A%2F%2Ftalk.example.com&code=$secret&code=SecondCode_99",
            "t3talk://pair?server=https%3A%2F%2Ftalk.example.com&code=$secret&extra=1",
            "t3talk://pair?server=https%3A%2F%2Ftalk.example.com%23pair%3D$secret&code=$secret",
            "t3talk://pair?server=https%253A%252F%252Ftalk.example.com&code=$secret",
            "t3talk://pair?server=https%3A%2F%2Ftalk.example.com%2&code=$secret",
            "t3talk://pair?server=https%3A%2F%2Ftalk.example.com%GG&code=$secret",
            "t3talk://pair?server=https%3A%2F%2F%C0%AF.example.com&code=$secret",
            "https://talk.example.com/" + "a".repeat(PairingInput.MAX_RAW_INPUT_LENGTH) + "#pair=$secret",
        )

        for (hostile in hostileInputs) {
            assertInvalidWithoutLeak(hostile, secret)
        }
    }

    @Test
    fun rejectsInvalidPairingCodesWithoutLeakingCode() {
        val invalidCodes = listOf(
            "",
            "Short12", // 7 chars (< 8)
            "X".repeat(129), // 129 chars (> 128)
            "S9d73kN+Code1",
            "S9d73kN.Code1",
            "S9d73kN/Code1",
            "S9d73kN%20Code1",
            "S9d73kN:Code1",
        )

        for (badCode in invalidCodes) {
            val secretMarker = if (badCode.length >= 5) badCode.take(7) else null
            val error = try {
                PairingInput.parse("https://talk.example.com/#pair=$badCode")
                fail("Expected IllegalArgumentException for invalid code")
                throw AssertionError()
            } catch (e: IllegalArgumentException) {
                e
            }
            val message = error.message ?: ""
            assertTrue("Expected non-blank German validation message", message.isNotBlank())
            assertTrue("Cause must be null to prevent parser input leaks", error.cause == null)
            if (secretMarker != null && !secretMarker.contains('%')) {
                assertFalse(
                    "Validation error leaked pairing code fragment",
                    message.contains(secretMarker),
                )
                assertFalse(
                    "Stack trace leaked pairing code fragment",
                    error.stackTraceToString().contains(secretMarker),
                )
            }
        }
    }

    @Test
    fun pairingDataToStringRedactsCodeAndUntrustedBaseUrl() {
        val secretCode = "TopSecret_PairCode1"
        val valid = PairingData(baseUrl = "https://talk.example.com/voice", code = secretCode)
        val validText = valid.toString()

        assertEquals("PairingData(baseUrl=https://talk.example.com/voice, code=[REDACTED])", validText)
        assertFalse(validText.contains(secretCode))

        // Even if constructed directly with swapped arguments or embedded credentials, nothing leaks.
        val swappedSecret = "SwappedSecret_Value99"
        val unsafeConstructed = PairingData(baseUrl = swappedSecret, code = secretCode)
        val unsafeText = unsafeConstructed.toString()
        assertFalse(unsafeText.contains(swappedSecret))
        assertFalse(unsafeText.contains(secretCode))
        assertEquals("PairingData(baseUrl=[REDACTED], code=[REDACTED])", unsafeText)
    }

    private fun assertInvalidWithoutLeak(input: String, secret: String) {
        val error = try {
            PairingInput.parse(input)
            fail("Expected IllegalArgumentException for input")
            throw AssertionError()
        } catch (e: IllegalArgumentException) {
            e
        }
        val message = error.message ?: ""
        assertTrue("Expected German validation message", message.isNotBlank())
        assertTrue("Exception cause must be null to avoid leaking raw URI input", error.cause == null)
        assertFalse("Error message must never contain secret", message.contains(secret))
        assertFalse(
            "Stack trace must never contain secret",
            error.stackTraceToString().contains(secret),
        )
    }
}
