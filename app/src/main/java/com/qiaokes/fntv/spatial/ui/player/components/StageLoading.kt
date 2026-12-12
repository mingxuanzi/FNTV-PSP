package com.qiaokes.fntv.spatial.ui.player.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.core.ecs.AccessibilityComponent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.CircularProgressIndicator
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.content.SpatialView
import com.pico.spatial.ui.foundation.content.panelSize
import com.pico.spatial.ui.foundation.content.setAccessibilityActions
import com.qiaokes.fntv.spatial.ui.theme.AppColors

@Composable
internal fun StageLoading(error: String?, onClose: () -> Unit) {
    val entity = remember { Entity() }
    val size = panelSize(640.dp, 300.dp)
    val loadingStatus = if (error == null) "正在准备" else "准备失败"
    DisposableEffect(Unit) {
        onDispose { entity.destroy() }
    }
    SpatialView(
        attachments = {
            AttachmentPanel(id = "stage-loading", size = size) {
                Column(
                    Modifier
                        .fillMaxSize()
                        .clip(RoundedCornerShape(24.dp))
                        .background(Color(0xEE181E2B))
                        .border(1.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(24.dp))
                        .padding(30.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = error ?: "正在准备空间影院…",
                        color = if (error != null) Color(0xFFFF6B72) else Color.White,
                        fontWeight = FontWeight.Bold,
                        fontSize = 20.sp,
                        textAlign = TextAlign.Center,
                    )
                    if (error == null) {
                        Spacer(Modifier.height(18.dp))
                        CircularProgressIndicator()
                        Spacer(Modifier.height(14.dp))
                        Text(
                            text = "正在获取播放信息、解析媒体格式并建立本地安全代理",
                            color = Color.White.copy(alpha = 0.76f),
                            fontSize = 14.sp,
                            textAlign = TextAlign.Center,
                        )
                    } else {
                        Spacer(Modifier.height(10.dp))
                        Text(
                            text = "请返回影库重试，或检查服务器与播放源。",
                            color = Color.White.copy(alpha = 0.76f),
                            fontSize = 14.sp,
                            textAlign = TextAlign.Center,
                        )
                    }
                    Spacer(Modifier.height(22.dp))
                    Button(
                        onClick = onClose,
                        size = ButtonDefaults.Regular,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = AppColors.brandBlue,
                            contentColor = Color.White,
                        ),
                    ) {
                        Text("返回影库", fontSize = 15.sp)
                    }
                }
            }
        },
        initial = { content, attachments ->
            val loadingPanel = attachments.entity("stage-loading")
            if (loadingPanel != null) {
                loadingPanel.components[TransformComponent::class.java]?.setPosition(Vector3(0f, 0f, -1.2f))
                entity.components.set(TransformComponent())
                entity.addChild(loadingPanel)
                content.addEntity(entity)
                loadingPanel.components.set(
                    AccessibilityComponent(label = "空间影院加载状态", value = loadingStatus).apply {
                        isAccessibilityElement = true
                    },
                )
                // The return button remains a native Compose control.
                content.setAccessibilityActions(loadingPanel, "player.stage.loading") {}
            }
        },
        update = { _, attachments ->
            val loadingPanel = attachments.entity("stage-loading")
            loadingPanel?.components?.get(AccessibilityComponent::class.java)?.let {
                if (it.value != loadingStatus) it.value = loadingStatus
            }
        },
    )
}
