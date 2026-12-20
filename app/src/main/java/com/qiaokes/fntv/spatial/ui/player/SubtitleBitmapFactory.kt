package com.qiaokes.fntv.spatial.ui.player

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.text.LineBreaker
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint

/**
 * Rasterises the current subtitle cue into a transparent bitmap for the
 * stereo renderer. The planar window's Compose overlay is monoscopic, so a 3D
 * cue must be composited into the SBS surface where each eye can receive its
 * own parallax-shifted copy.
 */
internal object SubtitleBitmapFactory {
    private const val BITMAP_WIDTH = 1400
    private const val MAX_BITMAP_HEIGHT = 420
    private const val HORIZONTAL_PADDING = 52f

    fun create(text: String, fontScale: Float): Bitmap? {
        val cue = text.trim()
        if (cue.isEmpty()) return null

        val textWidth = (BITMAP_WIDTH - HORIZONTAL_PADDING * 2f).toInt().coerceAtLeast(320)
        val fill = TextPaint(TextPaint.ANTI_ALIAS_FLAG or TextPaint.SUBPIXEL_TEXT_FLAG).apply {
            color = Color.WHITE
            textSize = 44f * fontScale
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
        }
        var fillLayout = buildLayout(cue, fill, textWidth)
        // Fit the whole bilingual block before creating the matching outline.
        while (fillLayout.height > MAX_BITMAP_HEIGHT - 16 && fill.textSize > 16f) {
            fill.textSize = (fill.textSize - 4f).coerceAtLeast(16f)
            fillLayout = buildLayout(cue, fill, textWidth)
        }
        val stroke = TextPaint(fill).apply {
            color = Color.BLACK
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = 7f * textSize / 44f
            strokeJoin = android.graphics.Paint.Join.ROUND
        }
        val strokeLayout = buildLayout(cue, stroke, textWidth)

        // The renderer handles placement. Only reserve enough room here for the outline.
        val bitmapHeight = (fillLayout.height + 16).coerceAtMost(MAX_BITMAP_HEIGHT)
        val bitmap = Bitmap.createBitmap(BITMAP_WIDTH, bitmapHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.translate(HORIZONTAL_PADDING, ((bitmapHeight - fillLayout.height) / 2f))
        strokeLayout.draw(canvas)
        fillLayout.draw(canvas)
        return bitmap
    }

    private fun buildLayout(text: String, paint: TextPaint, width: Int): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(6f * paint.textSize / 44f, 1f)
            .setIncludePad(false)
            .setBreakStrategy(LineBreaker.BREAK_STRATEGY_HIGH_QUALITY)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
            .build()
}
