package dev.t3talk

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class UpdatesTest {
    @Test fun comparesNumericComponentsAndRejectsOtherTags() {
        assertTrue(ReleaseVersion(0, 10, 0) > ReleaseVersion(0, 9, 12))
        assertTrue(ReleaseVersion(1, 0, 0) > ReleaseVersion(0, 99, 99))
        assertTrue(ReleaseVersion(1, 0, 11) > ReleaseVersion(1, 0, 2))
        val release = JSONObject().put("draft", false).put("prerelease", false).put("tag_name", "v0.10.0")
        assertEquals(ReleaseVersion(0, 10, 0), ReleaseFeed.parse(release))
        for (flag in listOf("draft", "prerelease")) {
            assertThrows(IllegalArgumentException::class.java) { ReleaseFeed.parse(release.put(flag, true)) }
            release.put(flag, false)
        }
        for (tag in listOf("v0.1", "v01.1.1", "v1.0.0-beta", "v1.2.3/../", "v99999999999999999.0.0")) {
            assertThrows(IllegalArgumentException::class.java) { ReleaseFeed.parse(release.put("tag_name", tag)) }
        }
    }

    @Test fun publicRequestIsIndependentOfThePairedDevice() {
        val request = ReleaseFeed.request()
        assertEquals("https://api.github.com/repos/ssalentin/purpleprompt/releases/latest", request.url.toString())
        assertEquals("GET", request.method)
        assertEquals(setOf("Accept", "User-Agent"), request.headers.names())
        assertNull(request.body)
    }
}
