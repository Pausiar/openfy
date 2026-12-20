package com.pausiar.openfy.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class YouTubeHttpTest {

    @Test
    fun playbackHeadersUseVisionOsUserAgentForVisionOsAndHlsUrls() {
        val expected = mapOf(YouTubeHttp.HEADER_USER_AGENT to YouTubeHttp.VISIONOS_USER_AGENT)

        assertEquals(expected, YouTubeHttp.playbackHeadersFor("https://rr1.googlevideo.com/videoplayback?c=VISIONOS&itag=140"))
        assertEquals(expected, YouTubeHttp.playbackHeadersFor("https://rr1.googlevideo.com/videoplayback/c/VISIONOS/itag/234"))
        assertEquals(
            expected,
            YouTubeHttp.playbackHeadersFor("https://manifest.googlevideo.com/api/manifest/hls_playlist/expire/1900000000/itag/234/index.m3u8"),
        )
    }

    @Test
    fun playbackHeadersKeepIosAndroidAndDefaultBehavior() {
        assertEquals(
            mapOf(YouTubeHttp.HEADER_USER_AGENT to YouTubeHttp.IOS_USER_AGENT),
            YouTubeHttp.playbackHeadersFor("https://rr1.googlevideo.com/videoplayback?c=IOS"),
        )
        assertEquals(
            mapOf(YouTubeHttp.HEADER_USER_AGENT to YouTubeHttp.ANDROID_USER_AGENT),
            YouTubeHttp.playbackHeadersFor("https://rr1.googlevideo.com/videoplayback?c=ANDROID"),
        )
        assertEquals(
            YouTubeHttp.defaultHeaders + (YouTubeHttp.HEADER_USER_AGENT to YouTubeHttp.USER_AGENT),
            YouTubeHttp.playbackHeadersFor("https://rr1.googlevideo.com/videoplayback?c=WEB"),
        )
    }

    @Test
    fun expiryForParsesHlsPathExpireParameter() {
        val nowMs = 1_700_000_000_000L
        val expireSec = (nowMs / 1000L) + 3_600L
        val hlsUrl = "https://manifest.googlevideo.com/api/manifest/hls_playlist/expire/$expireSec/itag/234/index.m3u8"

        val expected = expireSec * 1000L - 10L * 60L * 1000L
        assertEquals(expected, YouTubeHttp.expiryFor(hlsUrl, nowMs))
    }

    @Test
    fun isHlsUrlDetectsManifestPathsAndM3u8() {
        assertTrue(YouTubeHttp.isHlsUrl("https://manifest.googlevideo.com/api/manifest/hls_variant/foo"))
        assertTrue(YouTubeHttp.isHlsUrl("https://example.com/audio/master.m3u8?token=abc"))
        assertFalse(YouTubeHttp.isHlsUrl("https://rr1.googlevideo.com/videoplayback?itag=140&mime=audio%2Fmp4"))
    }
}
