package io.github.zyakusen.tsukiyo.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 字幕解析与文件名工具：纯字符串处理，最容易在边界上「看着能跑、实际错位」。
 */
class PlayableTest {

    @Test
    fun `parses mm ss centisecond timestamps`() {
        val lines = parseLrc("[00:01.50]hello\n[00:02.00]world")
        assertEquals(2, lines.size)
        assertEquals(1500L, lines[0].timeMs)
        assertEquals("hello", lines[0].text)
        assertEquals("world", lines[1].text)
    }

    @Test
    fun `parses hh mm ss timestamps`() {
        val lines = parseLrc("[01:02:03.25]x")
        assertEquals(3_723_250L, lines[0].timeMs)
    }

    /** VTT 的毫秒是点号、SRT 是逗号，两者都要吃下。 */
    @Test
    fun `vtt parser accepts srt comma milliseconds`() {
        val lines = parseVtt("1\n00:00:01,000 --> 00:00:02,000\nhi\n")
        assertEquals(1, lines.size)
        assertEquals(1000L, lines[0].timeMs)
        assertEquals("hi", lines[0].text)
    }

    @Test
    fun `vtt to lrc writes mm ss centiseconds`() {
        assertEquals(
            "[00:01.50]hello",
            vttToLrc("WEBVTT\n\n00:00:01.500 --> 00:00:02.000\nhello\n")
        )
    }

    /** 多重扩展名要全部剥掉：`a.b.flac` → `a.b`（不能只去一层就停）。 */
    @Test
    fun `baseName strips multiple extensions`() {
        assertEquals("a.b", baseName("a.b.flac"))
        assertEquals("01", baseName("01.mp3"))
        assertEquals("01", baseName("01.mp3.vtt"))
    }

    @Test
    fun `isAudioFile accepts mp4 webm and is case insensitive`() {
        assertTrue(isAudioFile("A.MP4"))
        assertTrue(isAudioFile("b.WebM"))
        assertTrue(!isAudioFile("c.png"))
    }

    /** 没有 WEBVTT 头但含 `-->` 的内容也按 VTT 解析（SRT 就长这样）。 */
    @Test
    fun `parseSubtitle auto detects vtt by arrow`() {
        val lines = parseSubtitle("NOTE x\n00:00:05.000 --> 00:00:06.000\nyo")
        assertEquals(5000L, lines[0].timeMs)
        assertEquals("yo", lines[0].text)
    }

    @Test
    fun `parseSubtitle strips UTF8 BOM from LRC`() {
        val lines = parseSubtitle("\uFEFF[00:01.00]hello")
        assertEquals(1, lines.size)
        assertEquals("hello", lines.single().text)
    }

    @Test
    fun `SRT parser preserves multi line cue text and accepts comma milliseconds`() {
        val content = "\uFEFF1\n00:00:01,000 --> 00:00:02,000\nfirst line\nsecond line\n\n2\n00:00:03,000 --> 00:00:04,000\nnext"
        val lines = parseSubtitle(content)
        assertEquals(2, lines.size)
        assertEquals(1000L, lines[0].timeMs)
        assertEquals("first line\nsecond line", lines[0].text)
        assertEquals(3000L, lines[1].timeMs)
    }

    @Test
    fun `VTT parser flushes a cue when next timestamp follows without blank line`() {
        val content = "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\none\n00:00:02.000 --> 00:00:03.000\ntwo"
        val lines = parseSubtitle(content)
        assertEquals(listOf("one", "two"), lines.map { it.text })
    }

    @Test
    fun `currentLrcIndex returns the last line at or before the position`() {
        val lines = parseLrc("[00:00.00]a\n[00:01.00]b\n[00:02.00]c")
        assertEquals(-1, currentLrcIndex(lines, -1))
        assertEquals(0, currentLrcIndex(lines, 500))
        assertEquals(1, currentLrcIndex(lines, 1500))
        assertEquals(2, currentLrcIndex(lines, 9999))
        assertEquals(-1, currentLrcIndex(emptyList(), 1000))
    }

    @Test
    fun `WebVTT parser accepts minute second timestamps without hours`() {
        val lines = parseSubtitle("WEBVTT\n\n01:23.456 --> 01:25.000\nhello")
        assertEquals(1, lines.size)
        assertEquals(83_456L, lines.single().timeMs)
        assertEquals("hello", lines.single().text)
    }

    @Test
    fun `ASS parser reads dialogue events and strips formatting tags`() {
        val content = """
            [Script Info]
            Title: sample
            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:01.23,0:00:03.45,Default,,0,0,0,,{\i1}hello{\i0}\Nworld, with comma
        """.trimIndent()
        val lines = parseSubtitle(content)
        assertEquals(1, lines.size)
        assertEquals(1230L, lines.single().timeMs)
        assertEquals("hello\nworld, with comma", lines.single().text)
    }

    @Test
    fun `ASS parser ignores format declarations outside Events section`() {
        val content = """
            [Script Info]
            Format: Start, Text
            [V4+ Styles]
            Format: Name, Fontname, Fontsize
            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,event text
        """.trimIndent()
        val lines = parseSubtitle(content)
        assertEquals(1, lines.size)
        assertEquals(1000L, lines.single().timeMs)
        assertEquals("event text", lines.single().text)
    }

    @Test
    fun `SSA parser supports custom event field order`() {
        val content = """
            [Events]
            Format: Start, End, Text, Layer, Style
            Dialogue: 0:00:02.50,0:00:04.00,second line,0,Default
        """.trimIndent()
        val lines = parseSubtitle(content)
        assertEquals(1, lines.size)
        assertEquals(2500L, lines.single().timeMs)
        assertEquals("second line", lines.single().text)
    }

}
