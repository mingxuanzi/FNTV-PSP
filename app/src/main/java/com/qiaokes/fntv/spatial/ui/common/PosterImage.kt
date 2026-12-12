package com.qiaokes.fntv.spatial.ui.common

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.ui.design.Text
import com.qiaokes.fntv.spatial.data.repository.PosterRequest
import com.qiaokes.fntv.spatial.platform.AppGraph

internal const val POSTER_WIDTH = 400
internal const val BACKDROP_WIDTH = 1536
internal const val STILL_WIDTH = 640

private val covers = listOf(
    Color(0xFF496891), Color(0xFF397379), Color(0xFF716184), Color(0xFF906459),
).map { Brush.linearGradient(listOf(it, Color(0xFF182538))) }

/** The caller owns the card outline, so neither a second clip nor a fade layer is needed. */
@Composable
fun PosterImage(
    path: String,
    title: String,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    showTitleFallback: Boolean = true,
    targetWidthPx: Int = POSTER_WIDTH,
) {
    val loader = AppGraph.posters
    val request = remember(path, targetWidthPx) { PosterRequest(path, targetWidthPx) }
    var bitmap by remember(loader, request) { mutableStateOf(loader?.cached(request)) }
    val image = bitmap
    if (image != null) {
        Image(
            bitmap = remember(image) { image.asImageBitmap() },
            contentDescription = title,
            modifier = modifier,
            contentScale = contentScale,
        )
        return
    }
    if (loader != null && path.isNotBlank()) {
        LaunchedEffect(loader, request) { bitmap = loader.load(request) }
    }
    Box(
        modifier.background(covers[Math.floorMod(title.hashCode(), covers.size)]),
        contentAlignment = Alignment.Center,
    ) {
        if (showTitleFallback) {
            Text(
                text = title,
                modifier = Modifier.padding(horizontal = 14.dp),
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
