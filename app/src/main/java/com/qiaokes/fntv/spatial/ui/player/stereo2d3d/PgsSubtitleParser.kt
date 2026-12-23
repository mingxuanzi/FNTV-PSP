package com.qiaokes.fntv.spatial.ui.player.stereo2d3d

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.text.Cue
import androidx.media3.common.util.Consumer
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.text.pgs.PgsParser
import com.qiaokes.fntv.spatial.domain.usecase.SubtitleTextDecoder
import java.io.ByteArrayOutputStream
import java.util.zip.Inflater
import kotlin.math.roundToInt

@OptIn(UnstableApi::class)
internal class CinemaSubtitleParserFactory(
    private val defaults: SubtitleParser.Factory = DefaultSubtitleParserFactory(),
) : SubtitleParser.Factory by defaults {
    override fun create(format: Format): SubtitleParser = when (format.sampleMimeType) {
        MimeTypes.APPLICATION_PGS -> PgsSubtitleParser()
        MimeTypes.TEXT_SSA -> {
            val normalizedFormat = normalizeSsaInitData(format)
            NormalizedTextSubtitleParser(MimeTypes.TEXT_SSA, format.language, defaults.create(normalizedFormat))
        }
        MimeTypes.APPLICATION_SUBRIP ->
            NormalizedTextSubtitleParser(MimeTypes.APPLICATION_SUBRIP, format.language, defaults.create(format))
        MimeTypes.TEXT_VTT ->
            NormalizedTextSubtitleParser(MimeTypes.TEXT_VTT, format.language, defaults.create(format))
        else -> defaults.create(format)
    }

    /**
     * Media3's `SsaParser(List<byte[]>)` decodes `CodecPrivate` strictly as UTF-8.
     * Transcode non-UTF-8 / UTF-16 ASS headers to UTF-8 so styles and format columns survive.
     */
    private fun normalizeSsaInitData(format: Format): Format {
        val initData = format.initializationData
        if (initData.isEmpty()) return format
        var changed = false
        val normalized = initData.map { bytes ->
            if (needsCharsetTranscode(bytes, 0, bytes.size)) {
                changed = true
                SubtitleTextDecoder.stripControlChars(
                    SubtitleTextDecoder.decode(bytes, languageHint = format.language),
                )
                    .toByteArray(Charsets.UTF_8)
            } else {
                bytes
            }
        }
        return if (changed) format.buildUpon().setInitializationData(normalized).build() else format
    }
}

/**
 * Normalizes embedded Media3 text subtitle samples before passing them to Media3's
 * `SubripParser` / `SsaParser` / `WebvttParser`:
 * 1. Transcodes non-UTF-8 embedded text (GB18030, Big5, Shift-JIS, EUC-KR, UTF-16)
 *    even behind MatroskaExtractor's synthetic ASCII timestamp prefixes.
 * 2. Strips ASS vector drawing spans (`{\p1}m 0 0 l 100 0...{\p0}`) so vector
 *    coordinates never render as garbled letters on screen.
 */
@OptIn(UnstableApi::class)
private class NormalizedTextSubtitleParser(
    private val mimeType: String,
    private val languageHint: String?,
    private val delegate: SubtitleParser,
) : SubtitleParser by delegate {
    override fun parse(
        data: ByteArray,
        offset: Int,
        length: Int,
        outputOptions: SubtitleParser.OutputOptions,
        output: Consumer<CuesWithTiming>,
    ) {
        if (length <= 0) {
            delegate.parse(data, offset, length, outputOptions, output)
            return
        }
        val prefixLen = detectMatroskaSyntheticPrefixLength(mimeType, data, offset, length)
        val payloadOffset = offset + prefixLen
        val payloadLength = length - prefixLen
        val needsTranscode = needsCharsetTranscode(data, payloadOffset, payloadLength)
        val mightHaveAssDrawing = mimeType == MimeTypes.TEXT_SSA &&
            containsAsciiBackslashP(data, payloadOffset, payloadLength)
        if (!needsTranscode && !mightHaveAssDrawing) {
            delegate.parse(data, offset, length, outputOptions, output)
            return
        }
        val decodedPayload = SubtitleTextDecoder.stripControlChars(
            SubtitleTextDecoder.decode(data, payloadOffset, payloadLength, languageHint = languageHint),
        )
        val cleanedPayload = if (mimeType == MimeTypes.TEXT_SSA) {
            sanitizeAssSample(decodedPayload, hasSyntheticPrefix = prefixLen > 0)
        } else {
            decodedPayload
        }
        if (cleanedPayload.isEmpty()) return
        val normalizedBytes = if (prefixLen > 0) {
            val prefix = String(data, offset, prefixLen, Charsets.US_ASCII)
            (prefix + cleanedPayload).toByteArray(Charsets.UTF_8)
        } else {
            cleanedPayload.toByteArray(Charsets.UTF_8)
        }
        delegate.parse(normalizedBytes, 0, normalizedBytes.size, outputOptions, output)
    }
}

private fun needsCharsetTranscode(bytes: ByteArray, offset: Int, length: Int): Boolean {
    if (length <= 0) return false
    if (length >= 2) {
        val b0 = bytes[offset].toInt() and 0xFF
        val b1 = bytes[offset + 1].toInt() and 0xFF
        if ((b0 == 0xFF && b1 == 0xFE) || (b0 == 0xFE && b1 == 0xFF)) return true
    }
    if (!SubtitleTextDecoder.isValidUtf8(bytes, offset, length)) return true
    val end = offset + length
    for (i in offset until end) {
        if (bytes[i] == 0.toByte()) return true
    }
    return false
}

private fun containsAsciiBackslashP(bytes: ByteArray, offset: Int, length: Int): Boolean {
    val end = offset + length - 1
    for (i in offset until end) {
        if (bytes[i] == '\\'.code.toByte() && bytes[i + 1] == 'p'.code.toByte()) return true
    }
    return false
}

/**
 * Matches the fixed-length ASCII headers prepended by Media3 `MatroskaExtractor`:
 * - SubRip: `1\n00:00:00,000 --> 00:00:00,000\n` (32 bytes)
 * - SSA/ASS: `Dialogue: 0:00:00:00,0:00:00:00,` (32 bytes)
 * - WebVTT: `WEBVTT\n\n00:00:00.000 --> 00:00:00.000\n` (38 bytes)
 */
private fun detectMatroskaSyntheticPrefixLength(
    mimeType: String,
    data: ByteArray,
    offset: Int,
    length: Int,
): Int = when (mimeType) {
    MimeTypes.APPLICATION_SUBRIP -> {
        if (length >= 32 &&
            data[offset] == '1'.code.toByte() &&
            data[offset + 1] == '\n'.code.toByte() &&
            data[offset + 15] == '-'.code.toByte() &&
            data[offset + 16] == '-'.code.toByte() &&
            data[offset + 17] == '>'.code.toByte() &&
            data[offset + 31] == '\n'.code.toByte()
        ) 32 else 0
    }
    MimeTypes.TEXT_SSA -> {
        if (length >= 32 &&
            matchesAsciiPrefix(data, offset, "Dialogue: ") &&
            data[offset + 20] == ','.code.toByte() &&
            data[offset + 31] == ','.code.toByte()
        ) 32 else 0
    }
    MimeTypes.TEXT_VTT -> {
        if (length >= 38 &&
            matchesAsciiPrefix(data, offset, "WEBVTT\n\n") &&
            data[offset + 21] == '-'.code.toByte() &&
            data[offset + 22] == '-'.code.toByte() &&
            data[offset + 23] == '>'.code.toByte() &&
            data[offset + 37] == '\n'.code.toByte()
        ) 38 else 0
    }
    else -> 0
}

private fun matchesAsciiPrefix(data: ByteArray, offset: Int, ascii: String): Boolean {
    if (offset + ascii.length > data.size) return false
    for (i in ascii.indices) {
        if (data[offset + i] != ascii[i].code.toByte()) return false
    }
    return true
}

/**
 * Strips ASS vector drawing commands (`{\p1}...{\p0}`) from either a single
 * Matroska-prefixed ASS payload (`ReadOrder,Layer,Style,...,Text`) or a full ASS document.
 */
private fun sanitizeAssSample(payload: String, hasSyntheticPrefix: Boolean): String {
    if (hasSyntheticPrefix) {
        // Matroska S_TEXT/ASS payload after `Dialogue: Start,End,` has 8 comma-separated
        // metadata fields before `Text`: ReadOrder,Layer,Style,Name,MarginL,MarginR,MarginV,Effect,Text.
        val textStart = indexAfterNthComma(payload, 8) ?: return SubtitleTextDecoder.stripAssDrawings(payload)
        val meta = payload.substring(0, textStart)
        val cleaned = SubtitleTextDecoder.stripAssDrawings(payload.substring(textStart))
        return if (cleaned.isBlank()) "" else meta + cleaned
    }
    return payload.lineSequence().mapNotNull { line ->
        val trimmed = line.trimStart()
        if (!trimmed.startsWith("Dialogue:", ignoreCase = true)) {
            line
        } else {
            val textStart = indexAfterNthComma(line, 9)
            if (textStart == null) {
                line
            } else {
                val cleaned = SubtitleTextDecoder.stripAssDrawings(line.substring(textStart))
                if (cleaned.isBlank()) null else line.substring(0, textStart) + cleaned
            }
        }
    }.joinToString("\n")
}

private fun indexAfterNthComma(text: String, count: Int): Int? {
    var seen = 0
    for (i in text.indices) {
        if (text[i] == ',') {
            seen++
            if (seen == count) return i + 1
        }
    }
    return null
}

/**
 * Media3 1.6.1 reads the first object's coordinates but keeps only the last
 * bitmap before END. Give its palette/RLE decoder one display set per object
 * within the same sample, preserving the timestamp and replacement behaviour.
 */
@OptIn(UnstableApi::class)
private class PgsSubtitleParser(private val decoder: SubtitleParser = PgsParser()) : SubtitleParser by decoder {
    private val input = ParsableByteArray()
    private val inflated = ParsableByteArray()
    private val inflater by lazy { Inflater() }

    override fun parse(
        data: ByteArray,
        offset: Int,
        length: Int,
        outputOptions: SubtitleParser.OutputOptions,
        output: Consumer<CuesWithTiming>,
    ) {
        input.reset(data, offset + length)
        input.position = offset
        val compressed = length > 0 && input.peekUnsignedByte() == 0x78
        val source = if (compressed && Util.maybeInflate(input, inflated, inflater)) inflated else input
        val expanded = splitPgsObjects(source.data, source.position, source.limit())
        if (expanded == null) {
            decoder.parse(source.data, source.position, source.bytesLeft(), outputOptions, output)
        } else {
            decoder.parse(expanded, 0, expanded.size, outputOptions, output)
        }
    }
}

private const val PRESENTATION = 0x16
private const val PALETTE = 0x14
private const val OBJECT = 0x15
private const val END = 0x80

/** The two objects can be encoded in either order and each can span several ODS sections. */
private fun splitPgsObjects(data: ByteArray, start: Int, limit: Int): ByteArray? {
    fun byte(i: Int) = data[i].toInt() and 0xff
    fun short(i: Int) = (byte(i) shl 8) or byte(i + 1)

    // PCS has an 11-byte header followed by up to two composition objects.
    if (limit - start < 14 || byte(start) != PRESENTATION || byte(start + 13) != 2) return null
    val pcsEnd = start + 3 + short(start + 1)
    if (pcsEnd > limit) return null
    val result = ByteArrayOutputStream(limit - start)
    var ref = start + 14
    var end = pcsEnd
    repeat(2) {
        if (ref + 8 > pcsEnd) return null
        val objectId = short(ref)
        // A cropped object carries an extra source rectangle.
        val refLength = if (byte(ref + 3) and 0x80 != 0) 16 else 8
        if (ref + refLength > pcsEnd) return null
        result.write(PRESENTATION)
        result.write(0)
        result.write(11 + refLength)
        result.write(data, start + 3, 10)
        result.write(1)
        result.write(data, ref, refLength)
        ref += refLength

        var found = false
        var pos = pcsEnd
        while (pos + 3 <= limit) {
            val type = byte(pos)
            val size = short(pos + 1)
            val next = pos + 3 + size
            if (next > limit || type == PRESENTATION) return null
            if (type == END) {
                result.write(data, pos, next - pos)
                end = next
                break
            }
            val matches = type == OBJECT && size >= 4 && short(pos + 3) == objectId
            if (matches) found = true
            if (type == PALETTE || matches) result.write(data, pos, next - pos)
            pos = next
        }
        if (!found || pos + 3 > limit) return null
    }
    result.write(data, end, limit - end)
    return result.toByteArray()
}

/** Compose the tight union, keeping the original spacing and one shared stereo offset. */
@OptIn(UnstableApi::class)
internal fun compositeBitmapCue(cues: List<Cue>): Cue? {
    val first = cues.firstOrNull { it.bitmap != null } ?: return null
    if (cues.size == 1 || first.size <= 0f || first.bitmapHeight <= 0f) return first
    val firstBitmap = checkNotNull(first.bitmap)
    val planeWidth = (firstBitmap.width / first.size).roundToInt()
    val planeHeight = (firstBitmap.height / first.bitmapHeight).roundToInt()
    if (planeWidth <= 0 || planeHeight <= 0) return first
    val layers = cues.filter { it.bitmap != null && it.position in 0f..1f && it.line in 0f..1f }
    if (layers.size < 2) return first
    fun Cue.x() = (position * planeWidth).roundToInt()
    fun Cue.y() = (line * planeHeight).roundToInt()
    val left = layers.minOf { it.x() }
    val top = layers.minOf { it.y() }
    val width = layers.maxOf { it.x() + it.bitmap!!.width } - left
    val height = layers.maxOf { it.y() + it.bitmap!!.height } - top
    if (width <= 0 || height <= 0 || width.toLong() * height > 4096L * 2160) return first
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    for (cue in layers) {
        canvas.drawBitmap(cue.bitmap!!, (cue.x() - left).toFloat(), (cue.y() - top).toFloat(), null)
    }
    return first.buildUpon()
        .setBitmap(bitmap)
        .setPosition(left.toFloat() / planeWidth)
        .setLine(top.toFloat() / planeHeight, Cue.LINE_TYPE_FRACTION)
        .setSize(width.toFloat() / planeWidth)
        .setBitmapHeight(height.toFloat() / planeHeight)
        .build()
}
