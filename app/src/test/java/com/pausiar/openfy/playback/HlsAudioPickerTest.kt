package com.pausiar.openfy.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Base64

class HlsAudioPickerTest {

    @Test
    fun singleLanguagePicks234Over233() {
        val manifest = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="233",NAME="Default",DEFAULT=YES,URI="https://manifest.googlevideo.com/api/manifest/hls_playlist/itag/233/index.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="234",NAME="Default",DEFAULT=YES,URI="https://manifest.googlevideo.com/api/manifest/hls_playlist/itag/234/index.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=500000,AUDIO="234"
            https://manifest.googlevideo.com/api/manifest/hls_playlist/itag/93/index.m3u8
        """.trimIndent()

        assertEquals(
            "https://manifest.googlevideo.com/api/manifest/hls_playlist/itag/234/index.m3u8",
            HlsAudioPicker.pickBestAudioPlaylist(manifest),
        )
    }

    @Test
    fun multiLanguagePrefersOriginalOverDubbedEvenWhenDubbedIsDefault() {
        val manifest = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="234",NAME="English (dubbed)",DEFAULT=YES,YT-EXT-AUDIO-CONTENT-ID="en.3",URI="https://example.com/itag/234/dubbed-en.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="233",NAME="Spanish (original)",DEFAULT=NO,YT-EXT-AUDIO-CONTENT-ID="es.4",URI="https://example.com/itag/233/orig-es.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="234",NAME="Spanish (original)",DEFAULT=NO,YT-EXT-AUDIO-CONTENT-ID="es.4",URI="https://example.com/itag/234/orig-es.m3u8"
        """.trimIndent()

        assertEquals(
            "https://example.com/itag/234/orig-es.m3u8",
            HlsAudioPicker.pickBestAudioPlaylist(manifest),
        )
    }

    @Test
    fun emptyOrNoAudioReturnsNull() {
        assertNull(HlsAudioPicker.pickBestAudioPlaylist(""))
        val videoOnly = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",NAME="English",URI="https://example.com/subs.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=1000000
            https://example.com/video.m3u8
        """.trimIndent()
        assertNull(HlsAudioPicker.pickBestAudioPlaylist(videoOnly))
    }

    @Test
    fun unknownItagsPreferNonDubbedAndDefaultYes() {
        val manifest = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a1",NAME="French dubbed",DEFAULT=YES,URI="https://example.com/fr-dub.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a2",NAME="German",DEFAULT=NO,URI="https://example.com/de.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a3",NAME="English",DEFAULT=YES,URI="https://example.com/en-default.m3u8"
        """.trimIndent()

        assertEquals(
            "https://example.com/en-default.m3u8",
            HlsAudioPicker.pickBestAudioPlaylist(manifest),
        )
    }

    @Test
    fun quotedAttributesContainingCommasAreParsedSafely() {
        val xtagsOriginal = Base64.getEncoder().encodeToString("lang=es;track=original".toByteArray(Charsets.UTF_8))
        val manifest = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="234",NAME="English, US (dubbed)",DEFAULT=YES,YT-EXT-AUDIO-CONTENT-ID="en.3",URI="https://example.com/dub,en/itag/234/index.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="234",NAME="Spanish, ES",DEFAULT=NO,YT-EXT-XTAGS="$xtagsOriginal",URI="https://example.com/orig,es/itag/234/index.m3u8"
        """.trimIndent()

        assertEquals(
            "https://example.com/orig,es/itag/234/index.m3u8",
            HlsAudioPicker.pickBestAudioPlaylist(manifest),
        )
    }
}
