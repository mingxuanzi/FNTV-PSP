package com.qiaokes.fntv.spatial.domain.model

/** Height is measured along the space left after fitting the whole cue. */
data class SubtitleSettings(
    val heightPercent: Int = DEFAULT_HEIGHT,
    val delayMs: Int = 0,
    val fontSizePercent: Int = DEFAULT_FONT_SIZE,
) {
    fun bounded() = copy(
        heightPercent = heightPercent.coerceIn(0, 100),
        delayMs = delayMs.coerceIn(-MAX_DELAY_MS, MAX_DELAY_MS),
        fontSizePercent = fontSizePercent.coerceIn(MIN_FONT_SIZE, MAX_FONT_SIZE),
    )

    val heightFraction: Float get() = heightPercent / 100f
    val fontScale: Float get() = fontSizePercent / 100f

    // PGS glyphs are already rasterised. Scale both axes together around the
    // original horizontal centre, leaving room for per-eye parallax.
    fun bitmapBounds(
        position: Float,
        width: Float,
        height: Float,
        maxWidth: Float = 1f,
        maxHeight: Float = 1f,
    ): SubtitleBounds {
        val scale = minOf(fontScale, maxWidth / width, maxHeight / height)
        val w = (width * scale).coerceAtMost(maxWidth)
        val h = (height * scale).coerceAtMost(maxHeight)
        val centre = if (position in 0f..1f) position + width / 2 else 0.5f
        return SubtitleBounds((centre - w / 2).coerceIn(0f, 1f - w), w, h)
    }

    // OpenGL bottom is -1 and top is +1. Leave room for every line at both ends.
    fun bottomNdc(cueHeight: Float): Float = -1f + (2f - cueHeight) * heightFraction

    // A positive delay shows an earlier cue. Keep negative times before the first cue.
    fun cueTimeMs(mediaTimeMs: Long): Long = mediaTimeMs - delayMs

    fun cueTimeUs(mediaTimeUs: Long): Long = mediaTimeUs - delayMs * 1_000L

    companion object {
        const val DEFAULT_HEIGHT = 2
        const val DEFAULT_FONT_SIZE = 100
        const val MIN_FONT_SIZE = 50
        const val MAX_FONT_SIZE = 200
        const val FONT_SIZE_STEP = 5
        const val MAX_DELAY_MS = 10_000
        const val STEP_MS = 100
    }
}

data class SubtitleBounds(val left: Float, val width: Float, val height: Float)
