package com.qiaokes.fntv.spatial.ui.common

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.ui.design.Icon
import com.pico.spatial.ui.design.Text
import com.qiaokes.fntv.spatial.R

/**
 * Crisp vector icon wrapper for SpatialUI. When [tint] is [Color.Unspecified],
 * the icon inherits the enclosing control's content color (including disabled
 * state feedback).
 */
@Composable
fun AppIcon(
    @DrawableRes iconRes: Int,
    contentDescription: String? = null,
    modifier: Modifier = Modifier,
    size: Dp = 22.dp,
    tint: Color = Color.Unspecified,
) {
    val painter = painterResource(iconRes)
    if (tint == Color.Unspecified) {
        Icon(
            painter = painter,
            contentDescription = contentDescription,
            modifier = modifier.size(size),
        )
    } else {
        Icon(
            painter = painter,
            contentDescription = contentDescription,
            modifier = modifier.size(size),
            tint = tint,
        )
    }
}

/**
 * Maps standard app symbols to crisp vector drawables, falling back to text
 * glyphs only for custom labels such as "-10" or "+10".
 */
@Composable
fun Glyph(
    symbol: String,
    contentDescription: String? = null,
    modifier: Modifier = Modifier,
    size: Dp = 22.dp,
    color: Color = Color.Unspecified,
) {
    val vectorRes = when (symbol) {
        Glyphs.Play -> R.drawable.ic_fntv_play
        Glyphs.Pause -> R.drawable.ic_fntv_pause
        Glyphs.Back, Glyphs.Left -> R.drawable.ic_fntv_back
        Glyphs.Close -> R.drawable.ic_fntv_close
        Glyphs.Search -> R.drawable.ic_fntv_search
        Glyphs.Settings -> R.drawable.ic_fntv_settings
        Glyphs.Subtitles -> R.drawable.ic_fntv_subtitles
        Glyphs.Episodes -> R.drawable.ic_fntv_episodes
        Glyphs.ThreeD -> R.drawable.ic_fntv_format_3d
        Glyphs.Fullscreen -> R.drawable.ic_fntv_cinema
        Glyphs.Window -> R.drawable.ic_fntv_window
        Glyphs.Check -> R.drawable.ic_fntv_check
        Glyphs.User -> R.drawable.ic_fntv_user
        Glyphs.Eye -> R.drawable.ic_fntv_eye
        Glyphs.EyeOff -> R.drawable.ic_fntv_eye_off
        Glyphs.Refresh -> R.drawable.ic_fntv_refresh
        Glyphs.Rewind -> R.drawable.ic_fntv_rewind
        Glyphs.FastForward -> R.drawable.ic_fntv_forward
        Glyphs.Prev -> R.drawable.ic_fntv_prev
        Glyphs.Next -> R.drawable.ic_fntv_next
        Glyphs.Source -> R.drawable.ic_fntv_source
        Glyphs.SortAsc -> R.drawable.ic_fntv_sort_asc
        Glyphs.SortDesc -> R.drawable.ic_fntv_sort_desc
        Glyphs.Lock -> R.drawable.ic_fntv_lock
        Glyphs.Unlock -> R.drawable.ic_fntv_unlock
        Glyphs.Sparkle -> R.drawable.ic_fntv_sparkle
        Glyphs.Brightness -> R.drawable.ic_fntv_brightness
        Glyphs.Volume -> R.drawable.ic_fntv_volume
        Glyphs.VolumeMuted -> R.drawable.ic_fntv_volume_mute
        else -> null
    }
    if (vectorRes != null) {
        AppIcon(
            iconRes = vectorRes,
            contentDescription = contentDescription,
            modifier = modifier,
            size = size,
            tint = color,
        )
        return
    }
    Box(modifier.size(size), contentAlignment = Alignment.Center) {
        Text(
            text = symbol,
            fontSize = (size.value * 0.72f).sp,
            fontWeight = FontWeight.SemiBold,
            color = color,
            textAlign = TextAlign.Center,
        )
    }
}

object Glyphs {
    const val Play = "▶"
    const val Pause = "❚❚"
    const val Back = "‹"
    const val Forward = "›"
    const val Close = "✕"
    const val Search = "⌕"
    const val Settings = "⚙"
    const val Volume = "◖"
    const val VolumeMuted = "◗"
    const val Subtitles = "CC"
    const val Episodes = "☰"
    const val ThreeD = "3D"
    const val Screen = "▭"
    const val Fullscreen = "⛶"
    const val Window = "❐"
    const val Check = "✓"
    const val Left = "‹"
    const val Right = "›"
    const val Down = "⌄"
    const val Up = "⌃"
    const val Star = "★"
    const val User = "◉"
    const val Server = "▤"
    const val Wifi = "⌁"
    const val Eye = "◉"
    const val EyeOff = "◌"
    const val Refresh = "↻"
    const val Rewind = "«"
    const val FastForward = "»"
    const val Prev = "⏮"
    const val Next = "⏭"
    const val Source = "▤"
    const val SortAsc = "↑"
    const val SortDesc = "↓"
    const val Lock = "🔒"
    const val Unlock = "🔓"
    const val Sparkle = "✦"
    const val Brightness = "☀"
    const val Download = "↓"
}
