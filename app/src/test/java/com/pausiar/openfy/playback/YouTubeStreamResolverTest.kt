package com.pausiar.openfy.playback

import org.junit.Assert.assertEquals
import org.junit.Test

class YouTubeStreamResolverTest {

    @Test
    fun buildFallbackQueriesSplitsCollaboratorsAndAddsOfficialAudio() {
        assertEquals(
            listOf(
                "EsDeeKid, fakemink, Rico Ace - LV Sandals",
                "EsDeeKid - LV Sandals",
                "EsDeeKid - LV Sandals official audio",
            ),
            YouTubeStreamResolver.buildFallbackQueries("EsDeeKid, fakemink, Rico Ace - LV Sandals"),
        )
    }

    @Test
    fun buildFallbackQueriesCleansStrayPunctuationInTitle() {
        assertEquals(
            listOf(
                "fakemink - Night , Blooming Jasmine .",
                "fakemink - Night Blooming Jasmine",
                "fakemink - Night Blooming Jasmine official audio",
            ),
            YouTubeStreamResolver.buildFallbackQueries("fakemink - Night , Blooming Jasmine ."),
        )
    }

    @Test
    fun buildFallbackQueriesHandlesFeatAmpersandAndSpacedX() {
        assertEquals(
            listOf("Artist feat. Guest - Song", "Artist - Song", "Artist - Song official audio"),
            YouTubeStreamResolver.buildFallbackQueries("Artist feat. Guest - Song"),
        )
        assertEquals(
            listOf("Artist & Friend - Song", "Artist - Song", "Artist - Song official audio"),
            YouTubeStreamResolver.buildFallbackQueries("Artist & Friend - Song"),
        )
        assertEquals(
            listOf("Artist x Other - Song", "Artist - Song", "Artist - Song official audio"),
            YouTubeStreamResolver.buildFallbackQueries("Artist x Other - Song"),
        )
    }

    @Test
    fun buildFallbackQueriesDoesNotDuplicateCleanSingleArtistQuery() {
        assertEquals(
            listOf(
                "fakemink - LV Sandals",
                "fakemink - LV Sandals official audio",
            ),
            YouTubeStreamResolver.buildFallbackQueries("fakemink - LV Sandals"),
        )
    }

    @Test
    fun buildFallbackQueriesReturnsEmptyForBlankQuery() {
        assertEquals(emptyList<String>(), YouTubeStreamResolver.buildFallbackQueries("   "))
    }
}
