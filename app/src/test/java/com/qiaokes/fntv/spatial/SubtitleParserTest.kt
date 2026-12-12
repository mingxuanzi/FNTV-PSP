package com.qiaokes.fntv.spatial

import com.qiaokes.fntv.spatial.domain.usecase.SubtitleParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleParserTest {
    @Test
    fun parsesSrt() {
        val srt = """
            1
            00:00:01,000 --> 00:00:03,500
            你好，空间影院！

            2
            00:00:04,000 --> 00:00:06,000
            {\an8}<i>第二句字幕</i>
        """.trimIndent()
        val cues = SubtitleParser.parse(srt.toByteArray())
        assertEquals(2, cues.size)
        assertEquals(1000L, cues[0].startMs)
        assertEquals(3500L, cues[0].endMs)
        assertEquals("你好，空间影院！", cues[0].text)
        assertEquals("第二句字幕", cues[1].text)
        assertEquals("第二句字幕", SubtitleParser.cueAt(cues, 4500L))
        assertEquals("", SubtitleParser.cueAt(cues, 9000L))
    }

    @Test
    fun parsesAssDialogue() {
        val ass = """
            [Script Info]
            Title: test
            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:01.00,0:00:03.00,Default,,0,0,0,,{\an8}顶部字幕
        """.trimIndent()
        val cues = SubtitleParser.parse(ass.toByteArray())
        assertEquals(1, cues.size)
        assertEquals("顶部字幕", cues[0].text)
        assertTrue(cues[0].startMs == 1000L)
    }

    @Test
    fun simultaneousAssDialoguePreservesBothLanguagesAndIgnoresDuplicateLayers() {
        val cues = SubtitleParser.parse("""
            [Events]
            Dialogue: 0,0:00:01.00,0:00:03.00,CHS,,0,0,0,,{\an2}出发！
            Dialogue: 0,0:00:01.00,0:00:03.00,ENG,,0,0,0,,Let's go!
            Dialogue: 1,0:00:01.00,0:00:03.00,ENG,,0,0,0,,{\b1}Let's go!
        """.trimIndent().toByteArray())
        assertEquals("出发！\nLet's go!", SubtitleParser.cueAt(cues, 1000))
        assertEquals("出发！\nLet's go!", SubtitleParser.cueAt(cues, 2999))
    }

    @Test
    fun nestedWebVttCuesSurviveSeekingAndDoNotBleedIntoTheNextLine() {
        val cues = SubtitleParser.parse("""
            WEBVTT

            00:01.000 --> 00:07.000
            <c.zh>等等</c>

            00:01.500 --> 00:02.000
            Wait

            00:03.000 --> 00:04.000
            Wait again

            00:07.000 --> 00:08.000
            下一句
        """.trimIndent().toByteArray())
        assertEquals("等等", SubtitleParser.cueAt(cues, 6000))
        assertEquals("等等\nWait", SubtitleParser.cueAt(cues, 1500))
        assertEquals("等等", SubtitleParser.cueAt(cues, 2000))
        assertEquals("等等\nWait again", SubtitleParser.cueAt(cues, 3500))
        assertEquals("下一句", SubtitleParser.cueAt(cues, 7000))
        assertEquals("", SubtitleParser.cueAt(cues, 8000))
    }

    @Test
    fun mixedSrtAndAssLineBreaksStayOnSeparateLines() {
        val cues = SubtitleParser.parse("""
            1
            00:00:01,000 --> 00:00:03,000
            <i>等等</i><br />Wait

            2
            00:00:03,000 --> 00:00:04,000
            走吧\NLet's go
        """.trimIndent().toByteArray())
        assertEquals("等等\nWait", SubtitleParser.cueAt(cues, 1500))
        assertEquals("走吧\nLet's go", SubtitleParser.cueAt(cues, 3500))
    }

    @Test
    fun adjacentSegmentsContributeMissingTranslationsWithoutRepeatingSharedCues() {
        val previous = SubtitleParser.parse("WEBVTT\n\n00:04.000 --> 00:06.000\n出发".toByteArray())
        val current = SubtitleParser.parse("WEBVTT\n\n00:05.000 --> 00:07.000\nGo".toByteArray())
        assertEquals("出发\nGo", SubtitleParser.cueAt(current, 5000, previous, current))
        assertEquals("Go", SubtitleParser.cueAt(current, 6000, previous, current))
        assertEquals("出发", SubtitleParser.cueAt(emptyList(), 4500, previous))
    }

    @Test
    fun emptyInputIsSafe() {
        assertTrue(SubtitleParser.parse(ByteArray(0)).isEmpty())
        assertTrue(SubtitleParser.parse("not a subtitle".toByteArray()).isEmpty())
    }
}
