package com.qiaokes.fntv.spatial.ui.demo

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.hover.spatialHoverEffect
import com.qiaokes.fntv.spatial.R
import com.qiaokes.fntv.spatial.data.remote.ServiceAuthorization
import com.qiaokes.fntv.spatial.data.repository.DemoLibrary
import com.qiaokes.fntv.spatial.ui.common.BrandMark
import com.qiaokes.fntv.spatial.ui.common.Glyph
import com.qiaokes.fntv.spatial.ui.common.Glyphs
import com.qiaokes.fntv.spatial.ui.common.Pill
import com.qiaokes.fntv.spatial.ui.common.ScreenTitle
import com.qiaokes.fntv.spatial.ui.theme.AppColors
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun OfflineWelcome(onBrowseDemos: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(36.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            BrandMark(compact = true)
            Spacer(Modifier.weight(1f))
            Text(stringResource(R.string.client_credit), color = AppColors.textSecondary, fontSize = 16.sp)
        }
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
                Text("从银幕到星海", color = Color.White, fontSize = 54.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(18.dp))
                Text(
                    "先从暮色中的星环出发，再转身看看身后的银河。\n选择 2D、左右 3D、VR180 或 VR360，体验不同的观影视角。",
                    color = Color.White, fontSize = 19.sp, lineHeight = 32.sp,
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
            ServiceAuthorization.UNAVAILABLE + " 样片已随应用安装，播放无需登录或联网。",
            color = AppColors.textSecondary, fontSize = 16.sp,
        )
    }
}

@Composable
internal fun DemoShelf(onExit: () -> Unit, onPlay: (String) -> Unit) {
    Column(Modifier.fillMaxSize()) {
        ScreenTitle("原创样片", "离线播放  ·  中英双语字幕  ·  原创配乐", onBack = onExit) {
            BrandMark(compact = true)
        }
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(32.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                DemoLibrary.films.forEach { film ->
                    Column(
                        Modifier.weight(1f).clip(RoundedCornerShape(20.dp))
                            .background(AppColors.surface.copy(alpha = 0.67f))
                            .spatialHoverEffect()
                            .clickable(role = Role.Button, onClickLabel = "播放${film.title}") { onPlay(film.id) },
                    ) {
                        Box(Modifier.fillMaxWidth().aspectRatio(2f / 3f).background(AppColors.heroOverlay)) {
                            LocalArtwork(film)
                            Box(Modifier.align(Alignment.TopStart).padding(14.dp)) {
                                Pill(film.format.label, solidDark = true)
                            }
                            Box(
                                Modifier.align(Alignment.BottomEnd).padding(14.dp)
                                    .size(48.dp).background(AppColors.scrim, CircleShape),
                                contentAlignment = Alignment.Center,
                            ) {
                                Glyph(Glyphs.Play, size = 23.dp, color = Color.White)
                            }
                        }
                        Column(Modifier.padding(horizontal = 18.dp, vertical = 16.dp)) {
                            Text(film.title, color = AppColors.textPrimary, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "${film.description}  ·  ${film.seconds} 秒",
                                color = AppColors.textSecondary, fontSize = 15.sp,
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(22.dp))
            Text(
                "选择海报开始播放。VR180 和 VR360 会打开沉浸影院，可从控制条返回片单。",
                color = AppColors.textSecondary, fontSize = 16.sp,
            )
        }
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
