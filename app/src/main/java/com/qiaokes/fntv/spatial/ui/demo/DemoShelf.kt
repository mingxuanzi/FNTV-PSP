package com.qiaokes.fntv.spatial.ui.demo

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.Text
import com.qiaokes.fntv.spatial.R
import com.qiaokes.fntv.spatial.data.repository.DemoLibrary
import com.qiaokes.fntv.spatial.ui.common.BrandMark
import com.qiaokes.fntv.spatial.ui.common.Glyph
import com.qiaokes.fntv.spatial.ui.common.Glyphs
import com.qiaokes.fntv.spatial.ui.common.Pill
import com.qiaokes.fntv.spatial.ui.theme.AppColors
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun OfflineWelcome(modifier: Modifier, onBrowseDemos: () -> Unit) {
    Column(modifier.fillMaxSize().padding(vertical = 14.dp)) {
        BrandMark(compact = true)
        Spacer(Modifier.height(26.dp))
        Box(
            Modifier.fillMaxWidth().weight(1f).clip(RoundedCornerShape(28.dp)).background(AppColors.heroOverlay),
        ) {
            LocalArtwork(DemoLibrary.films[2], backdrop = true)
            Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(
                listOf(AppColors.heroOverlay, AppColors.heroOverlay.copy(alpha = 0.65f), Color.Transparent),
            )))
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(48.dp),
                verticalArrangement = Arrangement.Center,
            ) {
                Pill("离线体验  ·  4 部原创短片", solidDark = true)
                Spacer(Modifier.height(22.dp))
                Text("从银幕到星海", color = Color.White, fontSize = 44.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(18.dp))
                Text(
                    "无需登录，浏览四部原创样片，搜索片名或收藏喜欢的影片。\n支持 2D、左右 3D、VR180 和 VR360，配有中英双语字幕。",
                    color = Color.White, fontSize = 17.sp, lineHeight = 27.sp,
                )
                Spacer(Modifier.height(34.dp))
                Button(
                    onClick = onBrowseDemos,
                    size = ButtonDefaults.Regular,
                    modifier = Modifier.height(58.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = AppColors.textPrimary),
                ) {
                    Glyph(Glyphs.Play, size = 22.dp)
                    Spacer(Modifier.width(10.dp))
                    Text("浏览原创样片", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        Spacer(Modifier.height(22.dp))
        Text(
            stringResource(R.string.client_credit),
            color = AppColors.textSecondary, fontSize = 16.sp,
        )
    }
}

@Composable
private fun LocalArtwork(film: DemoLibrary.Film, backdrop: Boolean = false) {
    val assets = LocalContext.current.assets
    val path = film.asset + if (backdrop) "_backdrop.jpg" else ".jpg"
    val artwork by produceState<ImageBitmap?>(null, assets, path) {
        value = withContext(Dispatchers.IO) {
            try {
                assets.open(path).use { BitmapFactory.decodeStream(it)?.asImageBitmap() }
            } catch (_: IOException) {
                null
            }
        }
    }
    artwork?.let {
        Image(bitmap = it, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    }
}
