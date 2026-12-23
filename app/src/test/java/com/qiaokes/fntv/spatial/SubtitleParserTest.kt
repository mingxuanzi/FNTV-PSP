package com.qiaokes.fntv.spatial

import com.qiaokes.fntv.spatial.domain.usecase.SubtitleParser
import com.qiaokes.fntv.spatial.domain.usecase.SubtitleTextDecoder
import java.nio.charset.Charset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Test
    fun decodesUtf16LeAndBeWithAndWithoutBom() {
        val ass = """
            [Script Info]
            Title: 异世界圣机师物语
            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:01.00,0:00:04.00,Default,,0,0,0,,一觉醒来就有了最强装备跟太空船
        """.trimIndent()
        val utf16LeBom = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + ass.toByteArray(Charsets.UTF_16LE)
        val utf16BeBom = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + ass.toByteArray(Charsets.UTF_16BE)
        val utf16LeNoBom = ass.toByteArray(Charsets.UTF_16LE)
        val utf16BeNoBom = ass.toByteArray(Charsets.UTF_16BE)

        for (payload in listOf(utf16LeBom, utf16BeBom, utf16LeNoBom, utf16BeNoBom)) {
            val cues = SubtitleParser.parse(payload)
            assertEquals(1, cues.size)
            assertEquals("一觉醒来就有了最强装备跟太空船", cues[0].text)
        }
    }

    @Test
    fun decodesGb18030Big5ShiftJisEucKrAndWindows1252WithoutMojibake() {
        val gbSrt = """
            1
            00:00:01,000 --> 00:00:03,000
            敌方太空盗贼舰船已击沉两艘，还剩下三艘舰船。
        """.trimIndent()
        val gbCues = SubtitleParser.parse(gbSrt.toByteArray(Charset.forName("GB18030")))
        assertEquals("敌方太空盗贼舰船已击沉两艘，还剩下三艘舰船。", gbCues.single().text)

        val big5Srt = """
            1
            00:00:01,000 --> 00:00:03,000
            敵方太空盜賊艦船已擊沉兩艘，這個裝備真的很厲害喔！
        """.trimIndent()
        val big5Cues = SubtitleParser.parse(big5Srt.toByteArray(Charset.forName("Big5")))
        assertEquals("敵方太空盜賊艦船已擊沉兩艘，這個裝備真的很厲害喔！", big5Cues.single().text)

        val sjisSrt = """
            1
            00:00:01,000 --> 00:00:03,000
            目覚めたら最強装備と宇宙船持ちだったので、一戸建て目指して傭兵として自由に生きたい
        """.trimIndent()
        val sjisCues = SubtitleParser.parse(sjisSrt.toByteArray(Charset.forName("Shift_JIS")))
        assertEquals(
            "目覚めたら最強装備と宇宙船持ちだったので、一戸建て目指して傭兵として自由に生きたい",
            sjisCues.single().text,
        )

        val krSrt = """
            1
            00:00:01,000 --> 00:00:03,000
            안녕하세요, 우주 해적 함선을 격침했습니다.
        """.trimIndent()
        val krCues = SubtitleParser.parse(krSrt.toByteArray(Charset.forName("EUC-KR")))
        assertEquals("안녕하세요, 우주 해적 함선을 격침했습니다.", krCues.single().text)

        val latinSrt = """
            1
            00:00:01,000 --> 00:00:03,000
            ¿Dónde está José? Café naïve über!
        """.trimIndent()
        val latinCues = SubtitleParser.parse(latinSrt.toByteArray(Charset.forName("windows-1252")))
        assertEquals("¿Dónde está José? Café naïve über!", latinCues.single().text)
    }

    @Test
    fun validUtf8ContainingReplacementCharNeverMutatesIntoGb18030Mojibake() {
        val input = "1\n00:00:01,000 --> 00:00:02,000\nhello \uFFFD\uFFFD world"
        val decoded = SubtitleTextDecoder.decode(input.toByteArray(Charsets.UTF_8))
        assertFalse(decoded.contains("锟斤拷"))
        assertEquals("hello \uFFFD\uFFFD world", SubtitleParser.parse(input.toByteArray(Charsets.UTF_8)).single().text)
    }

    @Test
    fun stripsAssVectorDrawingCommandsWhilePreservingPositionTagsAndDialogue() {
        val ass = """
            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:01.00,0:00:03.00,OP,,0,0,0,,{\an7\pos(0,0)\p1}m 0 0 l 1920 0 1920 1080 0 1080{\p0}
            Dialogue: 0,0:00:01.00,0:00:03.00,OP,,0,0,0,,{\p4\c&HFFFFFF&}m 10 20 b 30 40 50 60 70 80
            Dialogue: 0,0:00:01.00,0:00:03.00,Default,,0,0,0,,{\pos(320,300)\an8}标题\h字幕
            Dialogue: 0,0:00:04.00,0:00:06.00,Default,,0,0,0,,{\p1}m 0 0 l 10 10{\p0}正常台词&amp;测试&nbsp;1
        """.trimIndent()
        val cues = SubtitleParser.parse(ass.toByteArray(Charsets.UTF_8))
        assertEquals(2, cues.size)
        assertEquals("标题 字幕", cues[0].text)
        assertEquals("正常台词&测试 1", cues[1].text)
    }
}
