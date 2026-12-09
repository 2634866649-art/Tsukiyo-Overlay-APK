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
        assertEquals(3_000L, parsed[0].endMs)
        assertEquals("first line\nsecond line", parsed[0].text)
        assertEquals(4_250L, parsed[1].timeMs)
        assertEquals(5_000L, parsed[1].endMs)
    }

    @Test
    fun webVttAcceptsHoursTimestamp() {
        val parsed = parseSubtitle(
            "WEBVTT\n\n01:02:03.456 --> 01:02:04.000\nhello"
        )

        assertEquals(1, parsed.size)
        assertEquals(3_723_456L, parsed.single().timeMs)
        assertEquals(3_724_000L, parsed.single().endMs)
    }

    @Test
    fun srtCommaMillisecondsAndMultilineCueAreSupported() {
        val parsed = parseSubtitle(
            "1\n00:00:01,250 --> 00:00:03,000\nfirst\nsecond\n"
        )

        assertEquals(1, parsed.size)
        assertEquals(1_250L, parsed.single().timeMs)
        assertEquals(3_000L, parsed.single().endMs)
        assertEquals("first\nsecond", parsed.single().text)
    }

    @Test
    fun lrcContinuationLinesAndDuplicateTimestampsArePreserved() {
        val parsed = parseSubtitle(
            """
            [ti:Sample]
            [00:01.00]first line
            continuation
            [00:05.00]Japanese
            [00:05.00]Chinese
            """.trimIndent()
        )

        assertEquals(2, parsed.size)
        assertEquals("first line\ncontinuation", parsed[0].text)
        assertEquals("Japanese\nChinese", parsed[1].text)
        assertEquals(5_000L, parsed[1].timeMs)
    }

    @Test
    fun lrcContinuationLinesCanBeTranslatedWithoutLosingStructure() {
        val source = "[00:01.00]おはよう\n今日もよろしく\n[00:05.00]おやすみ"
        val extracted = SubtitleTranslate.extract("lrc", source)
        assertEquals(listOf("おはよう", "今日もよろしく", "おやすみ"), extracted)
        val rebuilt = SubtitleTranslate.rebuild(
            "lrc",
            source,
            listOf("早上好", "今天也请多关照", "晚安")
        )
        assertEquals("[00:01.00]早上好\n今天也请多关照\n[00:05.00]晚安", rebuilt)
    }

    @Test
    fun vttToLrcAcceptsHourlessTimestamp() {
        val converted = vttToLrc(
            "WEBVTT\n\n00:01.500 --> 00:03.000\nhello\n"
        )

        assertTrue(converted.contains("[00:01.50]hello"))
    }
}
