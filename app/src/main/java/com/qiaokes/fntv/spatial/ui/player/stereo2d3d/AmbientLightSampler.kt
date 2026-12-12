package com.qiaokes.fntv.spatial.ui.player.stereo2d3d

import com.qiaokes.fntv.spatial.domain.model.StereoMode

/** Smoothed display RGB. A new or unavailable video source emits no light. */
data class ScreenLight(val r: Float = 0f, val g: Float = 0f, val b: Float = 0f) {
    val luma: Float get() = r * 0.2126f + g * 0.7152f + b * 0.0722f
    val peak: Float get() = maxOf(r, g, b)

    fun opacity(brightness: Float): Float {
        // Black bars and near-black fades should never create a grey outline.
        val energy = (0.55f * luma + 0.45f * peak - 0.025f).coerceAtLeast(0f)
        return (energy * brightness * 0.46f).coerceIn(0f, 0.32f)
    }
}

data class AmbientLightSample(
    val left: ScreenLight = ScreenLight(),
    val right: ScreenLight = ScreenLight(),
    val top: ScreenLight = ScreenLight(),
    val bottom: ScreenLight = ScreenLight(),
)

/** Shares the renderer's tiny RGBA readback with the existing scene classifier. */
internal class AmbientLightSampler(private val width: Int, private val height: Int) {
    val luma = FloatArray(width * height)
    val saturation = FloatArray(width * height)
    private val left = Edge()
    private val right = Edge()
    private val top = Edge()
    private val bottom = Edge()

    fun sample(rgba: ByteArray, layout: StereoMode): AmbientLightSample {
        val eyeWidth = if (layout == StereoMode.SIDE_BY_SIDE) width / 2 else width
        val eyeHeight = if (layout == StereoMode.TOP_AND_DOWN) height / 2 else height
        for (y in 0 until height) {
            // GL readback starts at the bottom. Fold both eyes into the same display space.
            val v = ((y % eyeHeight) + 0.5f) / eyeHeight
            for (x in 0 until width) {
                val u = ((x % eyeWidth) + 0.5f) / eyeWidth
                val i = y * width + x
                val r = (rgba[i * 4].toInt() and 255) / 255f
                val g = (rgba[i * 4 + 1].toInt() and 255) / 255f
                val b = (rgba[i * 4 + 2].toInt() and 255) / 255f
                val peak = maxOf(r, g, b)
                luma[i] = r * 0.2126f + g * 0.7152f + b * 0.0722f
                saturation[i] = peak - minOf(r, g, b)
                // Downweight letterboxing, but keep enough dark pixels to suppress isolated highlights.
                val weight = 0.18f + 0.82f * (peak * 6f).coerceAtMost(1f)
                left.add(r, g, b, weight, 1f - u)
                right.add(r, g, b, weight, u)
                top.add(r, g, b, weight, v)
                bottom.add(r, g, b, weight, 1f - v)
            }
        }
        return AmbientLightSample(left.finish(), right.finish(), top.finish(), bottom.finish())
    }

    private class Edge {
        var r = 0f
        var g = 0f
        var b = 0f
        var total = 0f
        var previous = ScreenLight()

        fun add(red: Float, green: Float, blue: Float, weight: Float, proximity: Float) {
            val w = weight * proximity * proximity
            r += red * w
            g += green * w
            b += blue * w
            total += w
        }

        fun finish(): ScreenLight {
            val gray = (r * 0.2126f + g * 0.7152f + b * 0.0722f) / total
            fun smooth(sum: Float, old: Float): Float {
                val target = (gray + (sum / total - gray) * 1.32f).coerceIn(0f, 1f)
                return old + (target - old) * 0.32f
            }
            previous = ScreenLight(smooth(r, previous.r), smooth(g, previous.g), smooth(b, previous.b))
            r = 0f
            g = 0f
            b = 0f
            total = 0f
            return previous
        }
    }
}
