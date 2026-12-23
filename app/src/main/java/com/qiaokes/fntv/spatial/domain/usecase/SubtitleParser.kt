package com.qiaokes.fntv.spatial.domain.usecase

import com.qiaokes.fntv.spatial.domain.model.SubtitleCue
import java.nio.charset.Charset

/** SRT, ASS and WebVTT text cues from sidecars and NAS subtitle segments. */
object SubtitleParser {
    private val lineBreak = Regex("""(?i)<br\s*/?>|\\n""")
    // Android's ICU parser requires the closing literal brace to be escaped too.
    private val tags = Regex("""<[^>]+>|\{[^}]*\}""")

    fun parse(content: ByteArray, declaredCharset: Charset? = null): List<SubtitleCue> =
        parse(SubtitleTextDecoder.decode(content, declaredCharset))

    fun parse(text: String): List<SubtitleCue> {
        if (text.isBlank()) return emptyList()
        val cues = when {
            text.contains("[Events]", ignoreCase = true) || text.contains("Dialogue:", ignoreCase = true) ->
                parseAss(text)
            text.contains("-->") -> parseSrt(text)
            else -> emptyList()
        }
        return IndexedCues(cues.sortedBy { it.startMs })
    }

    private fun parseSrt(text: String): List<SubtitleCue> {
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n').removePrefix("\uFEFF")
        val blocks = normalized.split(Regex("\\n\\s*\\n"))
        val cues = mutableListOf<SubtitleCue>()
        blocks.forEach { block ->
            val lines = block.lines().filter { it.isNotBlank() }
            if (lines.isEmpty()) return@forEach
            val timeLineIndex = lines.indexOfFirst { it.contains("-->") }
            if (timeLineIndex < 0) return@forEach
            val times = lines[timeLineIndex].split("-->")
            if (times.size < 2) return@forEach
            val start = parseTimestamp(times[0].trim())
            val end = parseTimestamp(times[1].trim().substringBefore(' ').trim())
            if (start < 0 || end <= start) return@forEach
            val textLines = lines.drop(timeLineIndex + 1).joinToString("\n").stripTags()
            if (textLines.isBlank()) return@forEach
            cues += SubtitleCue(start, end, textLines)
        }
        return cues
    }

    private fun parseAss(text: String): List<SubtitleCue> {
        val lines = text.replace("\r\n", "\n").replace('\r', '\n').lines()
        val cues = mutableListOf<SubtitleCue>()
        var inEvents = false
        var format = listOf("Layer", "Start", "End", "Style", "Name", "MarginL", "MarginR", "MarginV", "Effect", "Text")
        lines.forEach { raw ->
            val line = raw.trim()
            when {
                line.startsWith("[") -> inEvents = line.equals("[Events]", true)
                inEvents && line.startsWith("Format:", true) -> {
                    format = line.substringAfter(':').split(',').map { it.trim() }
                }
                inEvents && line.startsWith("Dialogue:", true) -> {
                    val payload = line.substringAfter(':').trim()
                    val parts = payload.split(',', limit = format.size)
                    if (parts.size < format.size) return@forEach
                    val startIndex = format.indexOfFirst { it.equals("Start", true) }
                    val endIndex = format.indexOfFirst { it.equals("End", true) }
                    val textIndex = format.indexOfFirst { it.equals("Text", true) }
                    if (startIndex < 0 || endIndex < 0 || textIndex < 0) return@forEach
                    val start = parseTimestamp(parts[startIndex])
                    val end = parseTimestamp(parts[endIndex])
                    val content = parts[textIndex].stripTags()
                    if (start >= 0 && end > start && content.isNotBlank()) {
                        cues += SubtitleCue(start, end, content)
                    }
                }
            }
        }
        return cues
    }

    private fun parseTimestamp(value: String): Long {
        val cleaned = value.trim().replace(',', '.')
        val parts = cleaned.split(':')
        return try {
            when (parts.size) {
                3 -> {
                    val hours = parts[0].toLong()
                    val minutes = parts[1].toLong()
                    val seconds = parts[2].toDouble()
                    ((hours * 3600 + minutes * 60) * 1000 + (seconds * 1000)).toLong()
                }
                2 -> {
                    val minutes = parts[0].toLong()
                    val seconds = parts[1].toDouble()
                    ((minutes * 60) * 1000 + (seconds * 1000)).toLong()
                }
                else -> -1L
            }
        } catch (_: Throwable) {
            -1L
        }
    }

    private fun String.stripTags(): String {
        val withoutDrawings = SubtitleTextDecoder.stripAssDrawings(this)
        val withoutTags = withoutDrawings
            .replace(lineBreak, "\n")
            .replace("\\h", " ")
            .replace(tags, "")
        val decoded = SubtitleTextDecoder.decodeHtmlEntities(withoutTags)
        return SubtitleTextDecoder.stripControlChars(decoded)
            .lines()
            .joinToString("\n") { it.trim() }
            .trim()
    }

    // End times are not sorted when short translations overlap a longer cue.
    // Index their running maximum once, so even a backwards seek can skip every
    // expired prefix without scanning the entire episode on each player tick.
    private class IndexedCues(private val cues: List<SubtitleCue>) : AbstractList<SubtitleCue>() {
        override val size get() = cues.size
        override fun get(index: Int) = cues[index]
        private val latestEnd = LongArray(size).apply {
            for (i in indices) this[i] = maxOf(cues[i].endMs, if (i == 0) 0L else this[i - 1])
        }

        fun firstPossibleCue(positionMs: Long): Int {
            var low = 0
            var high = size
            while (low < high) {
                val mid = (low + high) ushr 1
                if (latestEnd[mid] <= positionMs) low = mid + 1 else high = mid
            }
            return low
        }
    }

    fun cueAt(
        cues: List<SubtitleCue>,
        positionMs: Long,
        previous: List<SubtitleCue> = emptyList(),
        next: List<SubtitleCue> = emptyList(),
    ): String {
        val active = mutableListOf<SubtitleCue>()
        fun collect(segment: List<SubtitleCue>) {
            val start = (segment as? IndexedCues)?.firstPossibleCue(positionMs) ?: 0
            for (i in start until segment.size) {
                val cue = segment[i]
                if (cue.startMs > positionMs) break
                if (positionMs < cue.endMs) active += cue
            }
        }
        // NAS WebVTT segments can repeat a cue or split a bilingual pair.
        collect(previous)
        collect(cues)
        collect(next)
        return when (active.size) {
            0 -> ""
            1 -> active[0].text
            else -> active.sortedBy { it.startMs }.distinctBy { it.text }.joinToString("\n") { it.text }
        }
    }
}
