package com.qiaokes.fntv.spatial.ui.player.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.ui.design.Text
import com.qiaokes.fntv.spatial.domain.model.SubtitleSettings
import com.qiaokes.fntv.spatial.ui.player.WindowCaptions

@Composable
internal fun WindowSubtitles(
    captions: State<WindowCaptions>,
    windowWidthDp: Dp,
    windowHeightDp: Dp,
) {
    // Read cue changes here so that they only invalidate the overlay.
    val cue = captions.value
    if (cue.bitmap != null) {
        PgsSubtitleOverlay(
            cue = cue,
            windowWidthDp = windowWidthDp,
            windowHeightDp = windowHeightDp,
        )
    } else if (cue.text.isNotBlank()) {
        WindowSubtitleOverlay(
            text = cue.text,
            settings = cue.settings,
            maxWidthDp = (windowWidthDp * 0.86f).coerceIn(420.dp, 1360.dp),
        )
    }
}

@Composable
private fun WindowSubtitleOverlay(text: String, settings: SubtitleSettings, maxWidthDp: Dp) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 44.dp),
        contentAlignment = BiasAlignment(0f, 1f - 2f * settings.heightFraction),
    ) {
        Text(
            text = text,
            style = TextStyle(
                color = Color.White,
                fontSize = 32.sp * settings.fontScale,
                lineHeight = 42.sp * settings.fontScale,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
                shadow = Shadow(
                    color = Color.Black.copy(alpha = 0.92f),
                    offset = Offset(0f, 2.5f),
                    blurRadius = 7f,
                ),
            ),
            modifier = Modifier.widthIn(max = maxWidthDp),
        )
    }
}

@Composable
private fun PgsSubtitleOverlay(
    cue: WindowCaptions,
    windowWidthDp: Dp,
    windowHeightDp: Dp,
) {
    val bitmap = cue.bitmap ?: return
    val width = cue.size.takeIf { it in 0.01f..1f } ?: 0.70f
    val height = cue.bitmapHeight.takeIf { it in 0.005f..1f }
        ?: (width * bitmap.height / bitmap.width * (windowWidthDp / windowHeightDp))
    val bounds = cue.settings.bitmapBounds(cue.position, width, height)
    val y = windowHeightDp * (1f - bounds.height) * (1f - cue.settings.heightFraction)
    Box(Modifier.fillMaxSize()) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .offset(x = windowWidthDp * bounds.left, y = y)
                .width(windowWidthDp * bounds.width)
                .height(windowHeightDp * bounds.height),
        )
    }
}
