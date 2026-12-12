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
import java.io.ByteArrayOutputStream
import java.util.zip.Inflater
import kotlin.math.roundToInt

@OptIn(UnstableApi::class)
internal class CinemaSubtitleParserFactory(
    private val defaults: SubtitleParser.Factory = DefaultSubtitleParserFactory(),
) : SubtitleParser.Factory by defaults {
    override fun create(format: Format): SubtitleParser =
        if (format.sampleMimeType == MimeTypes.APPLICATION_PGS) PgsSubtitleParser() else defaults.create(format)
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
