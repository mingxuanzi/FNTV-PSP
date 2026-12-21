package com.qiaokes.fntv.spatial.ui.player

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.IconButton
import com.pico.spatial.ui.design.IconButtonDefaults
import com.pico.spatial.ui.design.Switch
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.gesture.SpatialDragValue
import com.pico.spatial.ui.foundation.gesture.detectSpatialDragGesture
import com.pico.spatial.ui.foundation.hover.spatialHoverEffect
import com.qiaokes.fntv.spatial.domain.model.DepthModel
import com.qiaokes.fntv.spatial.domain.model.ImmersiveSeat
import com.qiaokes.fntv.spatial.domain.model.ImmersiveEnvironment
import com.qiaokes.fntv.spatial.domain.model.ProjectionMode
import com.qiaokes.fntv.spatial.domain.model.Stereo3DLevel
import com.qiaokes.fntv.spatial.domain.model.SuperResolutionMode
import com.qiaokes.fntv.spatial.domain.model.VideoFormat
import com.qiaokes.fntv.spatial.domain.model.VrProjectionType
import com.qiaokes.fntv.spatial.ui.common.Glyph
import com.qiaokes.fntv.spatial.ui.common.Glyphs
import com.qiaokes.fntv.spatial.ui.common.formatFileSize
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.DepthAccelerator
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.SrAccelerator
import com.qiaokes.fntv.spatial.ui.theme.AppColors
import kotlin.math.abs
import kotlin.math.roundToInt

internal val HudHorizontalPadding = 24.dp

/**
 * Normalized bounds of an element in the VR HUD relative to the
 * centered `PlayerHud` panel root (`+X` right, `+Y` up in 3D).
 */
data class AnchorBounds(
    val normCenterX: Float,
    val normCenterY: Float,
    val normWidth: Float,
    val normHeight: Float,
)

@Composable
fun PlayerHud(
    state: PlayerUiState,
    controller: PlayerController,
    onExit: () -> Unit = {},
    onInteraction: () -> Unit = {},
    controlsVisible: Boolean = true,
    isAnchorDragging: Boolean = false,
    onAnchorBoundsChanged: (AnchorBounds) -> Unit = {},
    onToggleLock: () -> Unit = {},
    onLockBoundsChanged: (AnchorBounds) -> Unit = {},
    onTimelineBoundsChanged: ((AnchorBounds) -> Unit)? = null,
    onRecenterStage: (() -> Unit)? = null,
) {
    var rootSizePx by remember { mutableStateOf(IntSize.Zero) }
    val latestOnBounds by rememberUpdatedState(onAnchorBoundsChanged)
    val latestOnLockBounds by rememberUpdatedState(onLockBoundsChanged)

    Box(
        Modifier
            .fillMaxSize()
            .onSizeChanged { rootSizePx = it }
            // Keep the Stage attachment and drag coordinates stable. Only the
            // visible AI panel shrinks as controls become unavailable.
            .then(
                if (state.panel == PlayerPanel.AI) {
                    Modifier.wrapContentSize().widthIn(max = 616.dp)
                } else {
                    Modifier
                },
            )
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    var wasPressed = false
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val pressed = event.changes.any { it.pressed }
                        if (pressed != wasPressed) onInteraction()
                        wasPressed = pressed
                    }
                }
            }
            .clip(RoundedCornerShape(28.dp))
            .background(Color(0xF0F4F7FC))
            .border(1.dp, Color.White.copy(alpha = 0.65f), RoundedCornerShape(28.dp))
            .padding(horizontal = HudHorizontalPadding, vertical = 18.dp),
    ) {
        when (state.panel) {
            PlayerPanel.CONTROLS -> Controls(
                state = state,
                controller = controller,
                rootSizePx = rootSizePx,
                visible = controlsVisible,
                isAnchorDragging = isAnchorDragging,
                onExit = onExit,
                onAnchorBoundsChanged = { latestOnBounds(it) },
                onToggleLock = onToggleLock,
                onLockBoundsChanged = { latestOnLockBounds(it) },
                onTimelineBoundsChanged = onTimelineBoundsChanged,
            )
            PlayerPanel.ENVIRONMENT -> EnvironmentPanel(state, controller, onRecenterStage)
            PlayerPanel.SETTINGS -> Settings(state, controller, onRecenterStage)
            PlayerPanel.AI -> AiQualityPanel(state, controller)
            PlayerPanel.EPISODES -> Episodes(state, controller)
            PlayerPanel.SUBTITLES -> Subtitles(state, controller)
            PlayerPanel.SOURCES -> Sources(state, controller)
            PlayerPanel.QUALITY -> QualityPanel(state, controller)
        }
    }
}

@Composable
internal fun HudAnchorInput(
    dragging: Boolean,
    onStart: () -> Unit,
    onDrag: (SpatialDragValue) -> Unit,
    onEnd: () -> Unit,
) {
    val context = LocalContext.current
    val start by rememberUpdatedState(onStart)
    val move by rememberUpdatedState(onDrag)
    val end by rememberUpdatedState(onEnd)
    // Keep the input node in place for the entire pinch. The moving bar draws
    // the active cross so this stationary panel can stop drawing during drag.
    Box(
        Modifier.fillMaxSize()
            .spatialHoverEffect()
            .semantics { contentDescription = "锚点，按住拖动播放栏" }
            .pointerInput(context) {
                detectSpatialDragGesture(
                    context = context,
                    onDragStart = { _, _ -> start() },
                    onDragEnd = { end() },
                    onDragCancel = { end() },
                ) { move(it) }
            },
        contentAlignment = Alignment.Center,
    ) {
        if (!dragging) HudAnchorFace(isDragging = false)
    }
}

@Composable
private fun HudFormatLine(state: PlayerUiState, controller: PlayerController, visible: Boolean) {
    val plan = state.plan
    val episode = plan?.episodes?.getOrNull(plan.currentIndex)
    Text(
        text = listOfNotNull(
            plan?.subtitle?.takeIf { it.isNotBlank() },
            episode?.let {
                if (it.seasonNumber > 0) "第 ${it.seasonNumber} 季 第 ${it.episodeNumber} 集" else it.title
            },
            if (state.ai2dTo3dActive) {
                val tel = if (visible) {
                    controller.depthTelemetry.collectAsStateWithLifecycle().value
                } else {
                    // An invisible panel needs a single snapshot until it reopens.
                    remember(controller) { controller.depthTelemetry.value }
                }
                if (tel.inferenceMs > 0f) {
                    "3D·${state.stereo3DLevel.label} (${tel.accelerator.displayName} ${tel.inferenceMs.roundToInt()}ms)"
                } else {
                    "3D·${state.stereo3DLevel.label} (${tel.accelerator.displayName})"
                }
            } else {
                state.effectiveFormat().label
            },
            if (state.isImmersiveCinemaActive) {
                "${state.immersiveEnvironment.title} · ${state.currentImmersiveSeat.label}"
            } else {
                null
            },
            if (state.superResolutionMode.isEnabled) {
                "智能超分·${state.smartSrProfile.label.removeSuffix(" 4K")}"
            } else {
                null
            },
        ).joinToString("  ·  "),
        color = AppColors.textSecondary,
        fontSize = 13.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun Controls(
    state: PlayerUiState,
    controller: PlayerController,
    rootSizePx: IntSize,
    visible: Boolean,
    isAnchorDragging: Boolean,
    onExit: () -> Unit,
    onAnchorBoundsChanged: (AnchorBounds) -> Unit,
    onToggleLock: () -> Unit,
    onLockBoundsChanged: (AnchorBounds) -> Unit,
    onTimelineBoundsChanged: ((AnchorBounds) -> Unit)?,
) {
    // The transport polls at 5 Hz. The title, buttons and spatial anchor
    // bounds only need an update when their own data changes.
    val progress = if (visible) {
        controller.progress.collectAsStateWithLifecycle()
    } else {
        remember(controller) { mutableStateOf(controller.progress.value) }
    }
    val canSkipIntro by remember(progress) { derivedStateOf { progress.value.canSkipIntro } }
    val canSkipOutro by remember(progress) { derivedStateOf { progress.value.canSkipOutro } }
    val plan = state.plan

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            IconButton(
                onClick = onExit,
                size = IconButtonDefaults.iconButtonSize(48.dp),
                colors = IconButtonDefaults.iconButtonColors(
                    containerColor = AppColors.surfaceElevated,
                    contentColor = AppColors.textPrimary,
                ),
            ) {
                Glyph(Glyphs.Back, contentDescription = "退出", size = 24.dp)
            }
            Column(Modifier.weight(1f)) {
                Text(
                    text = plan?.title ?: "正在准备播放",
                    color = AppColors.textPrimary,
                    fontWeight = FontWeight.Bold,
                    fontSize = 21.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                HudFormatLine(state, controller, visible)
            }
            if (canSkipIntro) {
                HudPrimaryAction("跳过片头") { controller.skipIntro() }
            }
            if (canSkipOutro) {
                HudPrimaryAction("跳过片尾") { controller.skipOutro() }
            }
            Box(
                Modifier.size(48.dp).onGloballyPositioned { coords ->
                    reportAnchorBounds(coords.boundsInRoot(), rootSizePx, onAnchorBoundsChanged)
                },
            ) {
                if (isAnchorDragging) HudAnchorFace(isDragging = true)
            }
            HudLockButton(
                locked = state.locked,
                rootSizePx = rootSizePx,
                onClick = onToggleLock,
                onBoundsChanged = onLockBoundsChanged,
            )
        }

        if (onTimelineBoundsChanged == null) {
            PlaybackTimeline(controller, hasPlan = plan != null, progress = progress)
        } else {
            // The Stage owns a small transparent attachment over this exact row.
            // Measure its centre after text layout, including accessibility scaling.
            Spacer(
                Modifier.fillMaxWidth().height(PlaybackTimelineHeight).onGloballyPositioned { coords ->
                    reportAnchorBounds(coords.boundsInRoot(), rootSizePx, onTimelineBoundsChanged)
                },
            )
        }

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            HudButton(Glyphs.Rewind, "-10s") { controller.seekBy(-10_000L) }
            val showingPause = state.playing ||
                (state.phase == PlayerPhase.LOADING && state.autoPlayPending)
            HudButton(
                symbol = if (showingPause) Glyphs.Pause else Glyphs.Play,
                label = if (showingPause) "暂停" else "播放",
                primary = true,
            ) {
                if (state.phase != PlayerPhase.LOADING) controller.togglePlay()
            }
            HudButton(Glyphs.FastForward, "+10s") { controller.seekBy(10_000L) }
            Spacer(Modifier.weight(1f))
            if (!state.effectiveFormat().isImmersive) {
                HudButton(
                    symbol = Glyphs.Fullscreen,
                    label = state.immersiveEnvironment.tag,
                    primary = true,
                ) { controller.setPanel(PlayerPanel.ENVIRONMENT) }
                val aiActive = state.ai2dTo3dActive || state.superResolutionMode.isEnabled
                HudButton(
                    symbol = Glyphs.ThreeD,
                    label = when {
                        state.ai2dTo3dActive && state.superResolutionMode.isEnabled -> "AI 3D+4K"
                        state.ai2dTo3dActive -> "3D·${state.stereo3DLevel.label}"
                        state.superResolutionMode.isEnabled -> "4K超分"
                        else -> "AI 画质"
                    },
                    primary = aiActive,
                ) { controller.setPanel(PlayerPanel.AI) }
            }
            HudButton(Glyphs.ThreeD, state.effectiveFormat().label) {
                controller.setPanel(PlayerPanel.SETTINGS)
            }
            HudButton(Glyphs.Subtitles, "字幕") { controller.setPanel(PlayerPanel.SUBTITLES) }
            if (plan?.episodes?.isNotEmpty() == true) {
                HudButton(Glyphs.Episodes, "选集") { controller.setPanel(PlayerPanel.EPISODES) }
            }
            if ((plan?.sourceOptions?.size ?: plan?.videoTracks?.size ?: 0) > 1) {
                HudButton(Glyphs.Source, "版本") { controller.setPanel(PlayerPanel.SOURCES) }
            }
            if (plan != null) {
                val qualityLabel = plan.qualityOptions
                    .firstOrNull { it.id == plan.selectedQualityId }
                    ?.label ?: "原画"
                HudTextButton(qualityLabel) { controller.setPanel(PlayerPanel.QUALITY) }
            }
            HudButton(Glyphs.Settings, "设置") { controller.setPanel(PlayerPanel.SETTINGS) }
            if (state.endedWithNext) {
                HudPrimaryAction("下一集") { controller.nextEpisode() }
            }
        }
    }
}

@Composable
private fun EnvironmentPanel(
    state: PlayerUiState,
    controller: PlayerController,
    onRecenterStage: (() -> Unit)? = null,
) {
    val currentEnv = state.immersiveEnvironment
    val currentSeat = state.currentImmersiveSeat

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        CinemaHeader(currentEnv, currentSeat, state.cinemaMode, controller, onRecenterStage)

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            CinemaCards(currentEnv, controller)

            Column(
                modifier = Modifier
                    .weight(0.84f)
                    .fillMaxHeight(),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                CinemaSeats(currentEnv, currentSeat, controller)

                CinemaBrightness(state.immersiveEnvBrightness, controller)

                CinemaLighting(state.screenLightIntensity, controller)
            }
        }
    }
}

@Composable
private fun CinemaHeader(
    currentEnv: ImmersiveEnvironment,
    currentSeat: ImmersiveSeat,
    enabled: Boolean,
    controller: PlayerController,
    onRecenterStage: (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(
                onClick = { controller.setPanel(PlayerPanel.CONTROLS) },
                size = IconButtonDefaults.Regular,
                colors = IconButtonDefaults.iconButtonColors(
                    containerColor = AppColors.surfaceElevated,
                    contentColor = AppColors.textPrimary,
                ),
            ) {
                Glyph(Glyphs.Back, "返回", size = 22.dp)
            }
            Spacer(Modifier.width(10.dp))
            Text(
                text = "沉浸式环境",
                color = AppColors.textPrimary,
                fontWeight = FontWeight.Bold,
                fontSize = 18.sp,
            )
            Spacer(Modifier.width(12.dp))
            Switch(
                checked = enabled,
                onCheckedChange = controller::setCinemaMode,
                modifier = Modifier.semantics { contentDescription = "沉浸式环境" },
            )
            Spacer(Modifier.width(10.dp))
            Text("关闭后回到主控室", color = AppColors.textSecondary, fontSize = 13.sp)
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (onRecenterStage != null) {
                Button(
                    onClick = onRecenterStage,
                    size = ButtonDefaults.Small,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = AppColors.surfaceElevated,
                        contentColor = AppColors.textPrimary,
                    ),
                ) {
                    Text("重新定位", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                }
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(AppColors.brandBlue.copy(alpha = 0.12f))
                    .padding(horizontal = 12.dp, vertical = 5.dp),
            ) {
                Text(
                    text = "当前：${currentEnv.title} · ${currentSeat.label}",
                    color = AppColors.brandBlue,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

@Composable
private fun RowScope.CinemaCards(currentEnv: ImmersiveEnvironment, controller: PlayerController) {
    Row(
        modifier = Modifier
            .weight(1.16f)
            .fillMaxHeight(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ImmersiveEnvironment.entries.forEach { env ->
            val selected = currentEnv == env
            ImmersiveEnvironmentPreviewCard(
                environment = env,
                selected = selected,
                activeInStage = selected,
                imageHeight = 166.dp,
                compact = true,
                modifier = Modifier.weight(1f),
            ) {
                controller.selectImmersiveEnvironment(env, enterIfInactive = true)
            }
        }
    }
}

@Composable
private fun CinemaSeats(currentEnv: ImmersiveEnvironment, currentSeat: ImmersiveSeat, controller: PlayerController) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = "观影位 · ${currentEnv.title}",
            color = AppColors.textPrimary,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = currentSeat.description,
            color = AppColors.textTertiary,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f, fill = false)
                .padding(start = 10.dp),
        )
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        currentEnv.seats.chunked(2).forEach { rowSeats ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                rowSeats.forEach { seat ->
                    val selected = seat.id == currentSeat.id
                    val shape = RoundedCornerShape(10.dp)
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .clip(shape)
                            .background(
                                if (selected) AppColors.brandBlue else AppColors.surfaceElevated,
                            )
                            .border(
                                width = 1.dp,
                                color = if (selected) AppColors.brandBlue else AppColors.divider,
                                shape = shape,
                            )
                            .spatialHoverEffect()
                            .clickable { controller.selectImmersiveSeat(seat) }
                            .clearAndSetSemantics {
                                role = Role.Button
                                this.selected = selected
                                contentDescription = "${seat.label}，${seat.badge}，${seat.description}"
                            }
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = seat.label,
                            color = if (selected) Color.White else AppColors.textPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                        )
                        Text(
                            text = seat.badge.substringAfter(" · "),
                            color = if (selected) Color.White.copy(alpha = 0.85f) else AppColors.textTertiary,
                            fontSize = 10.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CinemaBrightness(brightness: Float, controller: PlayerController) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "环境亮度",
            color = AppColors.textSecondary,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
        )
        PrecisionSlider(
            value = brightness,
            valueRange = 0.15f..1.35f,
            onValueChange = { controller.setImmersiveEnvBrightness(it) },
            modifier = Modifier.weight(1f),
        )
        Text(
            text = "${(brightness * 100f).roundToInt()}%",
            color = AppColors.brandBlue,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.widthIn(min = 38.dp),
            textAlign = TextAlign.End,
        )
    }
}

@Composable
private fun CinemaLighting(intensity: Float, controller: PlayerController) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "银幕光影",
            color = AppColors.textSecondary,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
        )
        SCREEN_LIGHT_PRESETS.forEach { (presetLabel, presetVal) ->
            val selected = abs(intensity - presetVal) < 0.18f
            Button(
                onClick = { controller.setScreenLightIntensity(presetVal) },
                size = ButtonDefaults.Small,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (selected) AppColors.brandBlue else AppColors.surfaceElevated,
                    contentColor = if (selected) Color.White else AppColors.textPrimary,
                ),
                modifier = Modifier.weight(1f),
            ) {
                Text(presetLabel, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Settings(
    state: PlayerUiState,
    controller: PlayerController,
    onRecenterStage: (() -> Unit)? = null,
) {
    var scaleDraft by remember(state.screenScale) { mutableFloatStateOf(state.screenScale) }
    var vrFovDraft by remember(state.vrFov) { mutableFloatStateOf(state.vrFov) }
    var vrDistanceDraft by remember(state.vrScreenDistance) {
        mutableFloatStateOf(state.vrScreenDistance)
    }
    var brightnessDraft by remember(state.brightness) { mutableFloatStateOf(state.brightness) }
    var volumeDraft by remember(state.volume) { mutableFloatStateOf(state.volume) }
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        PanelHeader("画面与播放设置") { controller.setPanel(PlayerPanel.CONTROLS) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(22.dp)) {
            Column(Modifier.weight(1.35f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FormatGroup(
                    title = "2D / 3D 平面",
                    formats = listOf(
                        VideoFormat.AUTO,
                        VideoFormat.MONO_2D,
                        VideoFormat.SBS_3D,
                        VideoFormat.TB_3D,
                        VideoFormat.MV_HEVC_3D,
                    ).filterNot { it == VideoFormat.MV_HEVC_3D && state.plan?.isDemo == true },
                    state = state,
                    controller = controller,
                )
                FormatGroup(
                    title = "VR 180° / 360°",
                    formats = listOf(
                        VideoFormat.VR180_2D,
                        VideoFormat.VR180_3D,
                        VideoFormat.VR180_3D_TB,
                        VideoFormat.VR360_2D,
                        VideoFormat.VR360_3D,
                        VideoFormat.VR360_3D_TB,
                    ),
                    state = state,
                    controller = controller,
                )
                if (state.effectiveFormat().projection == ProjectionMode.VR180) {
                    Text("VR180 投影方式", color = AppColors.textSecondary, fontSize = 13.sp)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        VrProjectionType.entries.forEach { proj ->
                            HudChip(
                                label = proj.label,
                                selected = state.vrProjection == proj,
                            ) { controller.setVrProjection(proj) }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("VR 半球视野", color = AppColors.textSecondary, fontSize = 14.sp)
                    Text(
                        "${vrFovDraft.roundToInt()}°",
                        color = AppColors.brandBlue,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                PrecisionSlider(
                    value = vrFovDraft,
                    onValueChange = { vrFovDraft = it },
                    onValueChangeFinished = { controller.setVrFov(vrFovDraft) },
                    valueRange = 90f..180f,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "180° 最沉浸，数值越小画面越小。",
                    color = AppColors.textTertiary,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("VR 屏幕距离", color = AppColors.textSecondary, fontSize = 14.sp)
                    Text(
                        "${vrDistanceDraft.roundToInt()} m",
                        color = AppColors.brandBlue,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                PrecisionSlider(
                    value = vrDistanceDraft,
                    onValueChange = { vrDistanceDraft = it },
                    onValueChangeFinished = { controller.setVrScreenDistance(vrDistanceDraft) },
                    valueRange = 5f..30f,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!state.isImmersiveCinemaActive) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("巨幕尺寸", color = AppColors.textSecondary, fontSize = 14.sp)
                        Text("${(scaleDraft * 100).roundToInt()}%", color = AppColors.brandBlue, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    }
                    PrecisionSlider(
                        value = scaleDraft,
                        onValueChange = { scaleDraft = it },
                        onValueChangeFinished = { controller.setScreenScale(scaleDraft) },
                        valueRange = PlayerController.MIN_SCREEN_SCALE..PlayerController.MAX_SCREEN_SCALE,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("画面亮度", color = AppColors.textSecondary, fontSize = 14.sp)
                    Text("${(brightnessDraft * 100).roundToInt()}%", color = AppColors.brandBlue, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                }
                PrecisionSlider(
                    value = brightnessDraft,
                    onValueChange = {
                        brightnessDraft = it
                        controller.setBrightness(it)
                    },
                    valueRange = 0.25f..1.60f,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("音量", color = AppColors.textSecondary, fontSize = 14.sp)
                    Text("${(volumeDraft * 100).roundToInt()}%", color = AppColors.brandBlue, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                }
                PrecisionSlider(
                    value = volumeDraft,
                    onValueChange = {
                        volumeDraft = it
                        controller.setVolume(it)
                    },
                    valueRange = 0f..1f,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(
                        checked = state.autoSkip,
                        onCheckedChange = { controller.setAutoSkip(it) },
                    )
                    Spacer(Modifier.width(10.dp))
                    Text("自动跳过片头", color = AppColors.textPrimary, fontSize = 14.sp)
                }
                if (onRecenterStage != null) {
                    HudChip(label = "重新定位视角", selected = false, onClick = onRecenterStage)
                }
            }
            Column(Modifier.weight(1.1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("倍速", color = AppColors.textSecondary, fontSize = 13.sp)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f).forEach { speed ->
                        HudChip(
                            label = if (speed == 1.0f) "1.0x" else "${speed}x",
                            selected = state.speed == speed,
                        ) { controller.setSpeed(speed) }
                    }
                }
                SubtitleAdjustments(state.subtitleSettings, controller)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AiQualityPanel(state: PlayerUiState, controller: PlayerController) {
    val tel by controller.depthTelemetry.collectAsStateWithLifecycle()
    Column(
        Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        PanelHeader("AI 画质") { controller.setPanel(PlayerPanel.CONTROLS) }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("实时 2D→3D", color = AppColors.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    if (state.ai2dTo3dActive) {
                        "${tel.accelerator.displayName} · ${tel.inferenceMs.roundToInt().coerceAtLeast(1)}ms"
                    } else {
                        "将普通 2D 影片实时转换为立体 3D"
                    },
                    color = if (state.ai2dTo3dActive) AppColors.brandBlue else AppColors.textTertiary,
                    fontSize = 12.sp,
                )
            }
            Switch(
                checked = state.ai2dTo3dActive,
                onCheckedChange = {
                    if (it != state.ai2dTo3dActive) controller.toggleAi2dTo3d()
                },
            )
        }
        if (state.ai2dTo3dActive) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Stereo3DLevel.entries.forEach { level ->
                    HudChip(
                        label = level.label,
                        selected = state.stereo3DLevel == level,
                    ) { controller.setStereo3DLevel(level) }
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                DepthModel.entries.forEach { model ->
                    HudChip(label = model.label, selected = state.depthModel == model) {
                        controller.setDepthModel(model)
                    }
                }
            }
        }
        if (state.superResolutionAvailable) {
            val srTel by controller.srTelemetry.collectAsStateWithLifecycle()
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("AI 4K 超分", color = AppColors.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        if (state.superResolutionMode.isEnabled) {
                            "${srTel.accelerator.modelLabel} · GPU"
                        } else {
                            "全分辨率 GPU 神经网络 4K 超分"
                        },
                        color = if (state.superResolutionMode.isEnabled) AppColors.brandBlue else AppColors.textTertiary,
                        fontSize = 12.sp,
                    )
                }
                Switch(
                    checked = state.superResolutionMode.isEnabled,
                    onCheckedChange = { enabled ->
                        controller.setSuperResolutionMode(
                            if (enabled) SuperResolutionMode.SMART else SuperResolutionMode.OFF,
                        )
                    },
                )
            }
        }
    }
}

@Composable
private fun Episodes(state: PlayerUiState, controller: PlayerController) {
    val plan = state.plan
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        PanelHeader("选集 · ${plan?.title.orEmpty()}") { controller.setPanel(PlayerPanel.CONTROLS) }
        if (plan == null || plan.episodes.isEmpty()) {
            Text("当前媒体没有剧集列表", color = AppColors.textTertiary, fontSize = 14.sp)
        } else {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                itemsIndexed(plan.episodes) { index, episode ->
                    HudChip(
                        label = if (episode.episodeNumber > 0) "第 ${episode.episodeNumber} 集" else episode.title,
                        selected = index == plan.currentIndex,
                    ) { controller.selectEpisode(index) }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Subtitles(state: PlayerUiState, controller: PlayerController) {
    val subtitlesEnabled = !state.subtitlesDisabled && !state.selectedSubtitleGuid.isNullOrBlank()
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        PanelHeader("音轨与字幕") { controller.setPanel(PlayerPanel.CONTROLS) }
        Text(
            "音轨",
            color = AppColors.textPrimary,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
        )
        if (state.audioTracks.isEmpty()) {
            Text(
                "当前媒体未检测到可选音轨。",
                color = AppColors.textSecondary,
                fontSize = 14.sp,
                lineHeight = 20.sp,
            )
        } else {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                state.audioTracks.forEach { track ->
                    HudChip(
                        label = formatAudioTrackLabel(track),
                        selected = state.selectedAudioGuid == track.guid || state.audioTracks.size == 1,
                    ) {
                        if (state.audioTracks.size > 1) {
                            controller.selectAudio(track)
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                "字幕",
                color = AppColors.textPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Switch(
                checked = subtitlesEnabled,
                enabled = state.subtitleTracks.isNotEmpty(),
                onCheckedChange = { controller.setSubtitlesEnabled(it) },
                modifier = Modifier.semantics { contentDescription = "字幕开关" },
            )
        }
        if (state.subtitleTracks.isEmpty()) {
            Text(
                "当前媒体未检测到可用字幕轨道。",
                color = AppColors.textSecondary,
                fontSize = 14.sp,
                lineHeight = 20.sp,
            )
        } else {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                state.subtitleTracks.forEach { track ->
                    val label = listOfNotNull(
                        track.title.takeIf { it.isNotBlank() },
                        track.format.uppercase().takeIf { it.isNotBlank() },
                    ).joinToString(" · ")
                    HudChip(
                        label = label.ifBlank { "字幕" },
                        selected = subtitlesEnabled && state.selectedSubtitleGuid == track.guid,
                    ) { controller.selectSubtitle(track) }
                }
            }
        }

        Spacer(Modifier.height(4.dp))
        SubtitleAdjustments(state.subtitleSettings, controller)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QualityPanel(state: PlayerUiState, controller: PlayerController) {
    val plan = state.plan
    val options = plan?.qualityOptions.orEmpty()
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        PanelHeader("视频质量") { controller.setPanel(PlayerPanel.CONTROLS) }
        if (plan == null || options.isEmpty()) {
            Text("暂无可选画质", color = AppColors.textTertiary, fontSize = 14.sp)
        } else {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                options.forEach { option ->
                    val label = if (option.detail.isNotBlank()) "${option.label} · ${option.detail}" else option.label
                    HudChip(
                        label = label,
                        selected = option.id == plan.selectedQualityId,
                    ) { controller.selectQuality(option) }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Sources(state: PlayerUiState, controller: PlayerController) {
    val plan = state.plan
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        PanelHeader("选择版本") { controller.setPanel(PlayerPanel.CONTROLS) }
        if (plan == null || (plan.sourceOptions.isEmpty() && plan.videoTracks.isEmpty())) {
            Text("没有可切换的版本", color = AppColors.textTertiary, fontSize = 14.sp)
        } else if (plan.sourceOptions.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                plan.sourceOptions.forEach { option ->
                    HudChip(
                        label = option.label,
                        selected = option.index == plan.sourceIndex,
                    ) { controller.selectSource(option.index) }
                }
            }
            val current = plan.sourceOptions.firstOrNull { it.index == plan.sourceIndex }
            if (current != null) {
                val info = listOfNotNull(
                    current.filePath.ifBlank { current.fileName }.takeIf { it.isNotBlank() },
                    formatFileSize(current.fileSize).takeIf { it.isNotBlank() },
                ).joinToString(" · ")
                if (info.isNotBlank()) {
                    Text(info, color = AppColors.textSecondary, fontSize = 12.sp, lineHeight = 17.sp)
                }
            }
        } else {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                plan.videoTracks.forEachIndexed { index, track ->
                    val label = listOf(
                        track.resolutionType.ifBlank { "${track.width}x${track.height}" },
                        track.codecName.uppercase(),
                    ).filter { it.isNotBlank() }.joinToString(" · ")
                    HudChip(
                        label = label.ifBlank { "版本 ${index + 1}" },
                        selected = index == plan.sourceIndex,
                    ) { controller.selectSource(index) }
                }
            }
        }
    }
}

@Composable
private fun PanelHeader(title: String, onBack: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconButton(
            onClick = onBack,
            size = IconButtonDefaults.Regular,
            colors = IconButtonDefaults.iconButtonColors(
                containerColor = AppColors.surfaceElevated,
                contentColor = AppColors.textPrimary,
            ),
        ) {
            Glyph(Glyphs.Back, "返回", size = 22.dp)
        }
        Spacer(Modifier.width(10.dp))
        Text(title, color = AppColors.textPrimary, fontWeight = FontWeight.Bold, fontSize = 18.sp)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FormatGroup(
    title: String,
    formats: List<VideoFormat>,
    state: PlayerUiState,
    controller: PlayerController,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, color = AppColors.textSecondary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            formats.forEach { format ->
                HudChip(format.label, state.format == format) {
                    controller.setFormat(format)
                    controller.setPanel(PlayerPanel.CONTROLS)
                }
            }
        }
    }
}

@Composable
private fun HudChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        size = ButtonDefaults.Small,
        colors = ButtonDefaults.buttonColors(
            containerColor = if (selected) AppColors.brandBlue else AppColors.surfaceElevated,
            contentColor = if (selected) Color.White else AppColors.textPrimary,
        ),
    ) {
        Text(label, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

@Composable
private fun HudTextButton(
    label: String,
    primary: Boolean = false,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        size = ButtonDefaults.Regular,
        colors = ButtonDefaults.buttonColors(
            containerColor = if (primary) AppColors.brandBlue else AppColors.surfaceElevated,
            contentColor = if (primary) Color.White else AppColors.textPrimary,
        ),
    ) {
        Text(label, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun HudButton(
    symbol: String,
    label: String,
    primary: Boolean = false,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        size = ButtonDefaults.Regular,
        colors = ButtonDefaults.buttonColors(
            containerColor = if (primary) AppColors.brandBlue else AppColors.surfaceElevated,
            contentColor = if (primary) Color.White else AppColors.textPrimary,
        ),
    ) {
        Glyph(symbol, null, size = 18.dp)
        Spacer(Modifier.width(6.dp))
        Text(label, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun HudAnchorFace(isDragging: Boolean) {
    Box(
        Modifier
            .size(48.dp)
            .clip(CircleShape)
            .background(
                if (isDragging) AppColors.brandBlue
                else AppColors.brandBlue.copy(alpha = 0.16f),
            )
            .border(
                width = if (isDragging) 2.dp else 1.dp,
                color = if (isDragging) Color.White else AppColors.brandBlue.copy(alpha = 0.35f),
                shape = CircleShape,
            ),
        contentAlignment = Alignment.Center,
    ) {
        AnchorCrossLogo(
            size = 22.dp,
            color = if (isDragging) Color.White else AppColors.brandBlue,
        )
    }
}

@Composable
private fun HudLockButton(
    locked: Boolean,
    rootSizePx: IntSize,
    onClick: () -> Unit,
    onBoundsChanged: (AnchorBounds) -> Unit,
) {
    Box(
        Modifier
            .size(48.dp)
            .onGloballyPositioned { coords ->
                reportAnchorBounds(coords.boundsInRoot(), rootSizePx, onBoundsChanged)
            }
            .clip(CircleShape)
            .background(
                if (locked) AppColors.brandBlue
                else AppColors.surfaceElevated,
            )
            .border(
                width = 1.dp,
                color = if (locked) Color.White.copy(alpha = 0.78f) else AppColors.textPrimary.copy(alpha = 0.14f),
                shape = CircleShape,
            )
            .spatialHoverEffect()
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Glyph(
            symbol = if (locked) Glyphs.Lock else Glyphs.Unlock,
            contentDescription = if (locked) "解除锁定" else "锁定控制条",
            size = 21.dp,
            color = if (locked) Color.White else AppColors.textPrimary,
        )
    }
}

@Composable
private fun AnchorCrossLogo(
    size: androidx.compose.ui.unit.Dp,
    color: Color,
) {
    Canvas(Modifier.size(size)) {
        val c = center
        val arm = this.size.minDimension * 0.40f
        val head = this.size.minDimension * 0.16f
        val stroke = 2.1.dp.toPx()
        drawLine(color, Offset(c.x - arm, c.y), Offset(c.x + arm, c.y), stroke, StrokeCap.Round)
        drawLine(color, Offset(c.x, c.y - arm), Offset(c.x, c.y + arm), stroke, StrokeCap.Round)
        drawLine(color, Offset(c.x + arm, c.y), Offset(c.x + arm - head, c.y - head), stroke, StrokeCap.Round)
        drawLine(color, Offset(c.x + arm, c.y), Offset(c.x + arm - head, c.y + head), stroke, StrokeCap.Round)
        drawLine(color, Offset(c.x - arm, c.y), Offset(c.x - arm + head, c.y - head), stroke, StrokeCap.Round)
        drawLine(color, Offset(c.x - arm, c.y), Offset(c.x - arm + head, c.y + head), stroke, StrokeCap.Round)
        drawLine(color, Offset(c.x, c.y - arm), Offset(c.x - head, c.y - arm + head), stroke, StrokeCap.Round)
        drawLine(color, Offset(c.x, c.y - arm), Offset(c.x + head, c.y - arm + head), stroke, StrokeCap.Round)
        drawLine(color, Offset(c.x, c.y + arm), Offset(c.x - head, c.y + arm - head), stroke, StrokeCap.Round)
        drawLine(color, Offset(c.x, c.y + arm), Offset(c.x + head, c.y + arm - head), stroke, StrokeCap.Round)
    }
}

private fun reportAnchorBounds(
    rect: androidx.compose.ui.geometry.Rect,
    rootSizePx: IntSize,
    onBoundsChanged: (AnchorBounds) -> Unit,
) {
    if (rootSizePx.width <= 0 || rootSizePx.height <= 0) return
    if (rect.width <= 0f || rect.height <= 0f) return
    onBoundsChanged(
        AnchorBounds(
            normCenterX = (rect.center.x - rootSizePx.width / 2f) / rootSizePx.width,
            normCenterY = (rootSizePx.height / 2f - rect.center.y) / rootSizePx.height,
            normWidth = rect.width / rootSizePx.width,
            normHeight = rect.height / rootSizePx.height,
        ),
    )
}

@Composable
private fun HudPrimaryAction(label: String, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        size = ButtonDefaults.Regular,
        colors = ButtonDefaults.buttonColors(
            containerColor = AppColors.brandBlue,
            contentColor = Color.White,
        ),
    ) {
        Text(label, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    }
}
