package com.pausiar.openfy.playback

import com.pausiar.openfy.playback.YouTubeMatchPicker.Candidate
import org.junit.Assert.assertEquals
import org.junit.Test

class YouTubeMatchPickerTest {

    private fun c(id: String, sec: Long, short: Boolean = false) = Candidate(id, sec, short)

    @Test
    fun shortsAreNeverPicked() {
        val result = YouTubeMatchPicker.pick(listOf(c("s", 200, short = true), c("a", 201)), 200_000L)
        assertEquals(listOf("a"), result)
    }

    @Test
    fun closeDurationsComeFirstAndOutliersDropped() {
        val result = YouTubeMatchPicker.pick(
            listOf(c("a", 25), c("b", 260), c("c", 201)),
            200_000L,
        )
        assertEquals(listOf("c", "b"), result)
    }

    @Test
    fun hourLongVideoIsDropped() {
        val result = YouTubeMatchPicker.pick(listOf(c("long", 3600)), 200_000L)
        assertEquals(emptyList<String>(), result)
    }

    @Test
    fun unknownExpectedDurationKeepsFullLengthAndUnknownOnes() {
        val result = YouTubeMatchPicker.pick(listOf(c("a", 20), c("b", 0), c("c", 180)), null)
        assertEquals(listOf("b", "c"), result)
    }

    @Test
    fun returnsAtMostFiveCandidates() {
        val result = YouTubeMatchPicker.pick(
            listOf(
                c("1", 200),
                c("2", 201),
                c("3", 202),
                c("4", 203),
                c("5", 204),
                c("6", 205),
                c("7", 206),
            ),
            200_000L,
        )
        assertEquals(listOf("1", "2", "3", "4", "5"), result)
    }

    @Test
    fun longIntroOfficialMvFallbackKeepsReasonableLengthAndDropsHourLong() {
        val result = YouTubeMatchPicker.pick(
            listOf(
                c("hour", 3600),
                c("mv_far", 700),
                c("mv_closer", 450),
                c("teaser", 30),
                c("short_mv", 450, short = true),
            ),
            180_000L,
        )
        assertEquals(listOf("mv_closer", "mv_far"), result)
    }

    @Test
    fun emptyInputGivesEmptyOutput() {
        assertEquals(emptyList<String>(), YouTubeMatchPicker.pick(emptyList(), 200_000L))
    }

    @Test
    fun previewLengthExpectedDurationIsIgnored() {
        val result = YouTubeMatchPicker.pick(listOf(c("a", 25), c("b", 200)), 30_000L)
        assertEquals(listOf("b"), result)
    }
}
