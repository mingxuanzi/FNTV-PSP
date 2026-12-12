package com.qiaokes.fntv.spatial.ui.player

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pico.spatial.ui.foundation.geometry.DpOffset3D
import com.pico.spatial.ui.foundation.geometry.NormalizedPoint3D
import com.pico.spatial.ui.foundation.window.Augment
import com.pico.spatial.ui.foundation.window.AugmentContentAlignment
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.ScreenLight

/**
 * A WindowContainer clips oversized meshes. Place the soft falloff outside each edge
 * in a transparent attachment, leaving the entire video and its touch surface clear.
 * Reading the sample inside Canvas only invalidates drawing when a new color arrives.
 */
@Composable
internal fun WindowLightSpill(
    controller: PlayerController,
    enabled: Boolean,
    brightness: Float,
    width: Dp,
    height: Dp,
) {
    val sample = controller.ambientLight.collectAsStateWithLifecycle()
    // The system caption bar (app logo) clears the entire Augment, even its transparent
    // pixels. Keep the bottom strip shallow and independent of the movie's size.
    LightStrip(
        anchor = NormalizedPoint3D(0.5f, 1f, 0f),
        alignment = AugmentContentAlignment.TopCenter,
        width = width,
        height = 24.dp,
    ) {
        // Tight contact shadow plus a wider, softer reflection below the screen.
        val origin = Offset(center.x, 0f)
        falloff(origin, center.x, size.height * 0.7f, Color.Black, 0.28f)
        if (enabled) glow(origin, center.x, size.height, sample.value.bottom, brightness)
    }
    if (!enabled) return
    val spread = (minOf(width, height) * 0.19f).coerceIn(64.dp, 192.dp)
    LightStrip(
        anchor = NormalizedPoint3D(0.5f, 0f, 0f),
        alignment = AugmentContentAlignment.BottomCenter,
        width = width,
        height = spread,
    ) {
        glow(Offset(center.x, size.height), center.x, size.height, sample.value.top, brightness)
    }
    LightStrip(
        anchor = NormalizedPoint3D(0f, 0.5f, 0f),
        alignment = AugmentContentAlignment.CenterRight,
        width = spread,
        height = height,
    ) {
        glow(Offset(size.width, center.y), size.width, center.y, sample.value.left, brightness)
    }
    LightStrip(
        anchor = NormalizedPoint3D(1f, 0.5f, 0f),
        alignment = AugmentContentAlignment.CenterLeft,
        width = spread,
        height = height,
    ) {
        glow(Offset(0f, center.y), size.width, center.y, sample.value.right, brightness)
    }
}

@Composable
private fun LightStrip(
    anchor: NormalizedPoint3D,
    alignment: AugmentContentAlignment,
    width: Dp,
    height: Dp,
    draw: DrawScope.() -> Unit,
) {
    Augment(
        anchor = anchor,
        alignment = alignment,
        offset = DpOffset3D(0.dp, 0.dp, (-8).dp),
        cornerRadius = 0.dp,
        enableMaterialBackground = false,
        focusable = false,
    ) {
        Canvas(Modifier.size(width, height), onDraw = draw)
    }
}

private fun DrawScope.glow(origin: Offset, rx: Float, ry: Float, light: ScreenLight, brightness: Float) {
    val opacity = light.opacity(brightness)
    if (opacity < 1f / 255f) return
    // Separate chroma and energy so saturated scenes stay colorful at low brightness.
    val peak = light.peak
    val tint = Color(light.r / peak, light.g / peak, light.b / peak)
    falloff(origin, rx, ry, tint, opacity)
}

private fun DrawScope.falloff(origin: Offset, rx: Float, ry: Float, tint: Color, opacity: Float) {
    if (rx <= 0f || ry <= 0f) return
    scale(scaleX = 1f, scaleY = ry / rx, pivot = origin) {
        drawCircle(
            brush = Brush.radialGradient(
                0f to tint,
                0.4f to tint.copy(alpha = 0.55f),
                0.8f to tint.copy(alpha = 0.07f),
                1f to tint.copy(alpha = 0f),
                center = origin,
                radius = rx,
            ),
            center = origin,
            radius = rx,
            alpha = opacity,
        )
    }
}
