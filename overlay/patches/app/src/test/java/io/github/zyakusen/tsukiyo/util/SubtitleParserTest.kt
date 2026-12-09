package io.github.zyakusen.tsukiyo.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleParserTest {

    @Test
    fun webVttAcceptsHourlessTimestampAndMultilineCue() {
        val parsed = parseSubtitle(
            """
            WEBVTT

            00:01.500 --> 00:03.000
            first line
            second line

            00:04.250 --> 00:05.000
            next cue
            """.trimIndent()
        )

        assertEquals(2, parsed.size)
        assertEquals(1_500L, parsed[0].timeMs)
        assertEquals("first line\nsecond line", parsed[0].text)
        assertEquals(4_250L, parsed[1].timeMs)
    }

    @Test
    fun webVttAcceptsHoursTimestamp() {
        val parsed = parseSubtitle(
            "WEBVTT\n\n01:02:03.456 --> 01:02:04.000\nhello"
        )

        assertEquals(1, parsed.size)
        assertEquals(3_723_456L, parsed.single().timeMs)
    }

    @Test
    fun srtCommaMillisecondsAndMultilineCueAreSupported() {
        val parsed = parseSubtitle(
            "1\n00:00:01,250 --> 00:00:03,000\nfirst\nsecond\n"
        )

        assertEquals(1, parsed.size)
        assertEquals(1_250L, parsed.single().timeMs)
        assertEquals("first\nsecond", parsed.single().text)
    }

    @Test
    fun vttToLrcAcceptsHourlessTimestamp() {
        val converted = vttToLrc(
            "WEBVTT\n\n00:01.500 --> 00:03.000\nhello\n"
        )

        assertTrue(converted.contains("[00:01.50]hello"))
    }
}
