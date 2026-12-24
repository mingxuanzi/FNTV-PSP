package com.qiaokes.fntv.spatial.ui.player

import android.os.SystemClock
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.changedToDown
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.IconButton
import com.pico.spatial.ui.design.IconButtonDefaults
import com.pico.spatial.ui.design.Switch
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.windows.SpatialPopup
import com.pico.spatial.ui.design.windows.popup.HorizontalPlacement
import com.pico.spatial.ui.design.windows.popup.VerticalPlacement
import com.pico.spatial.ui.design.windows.rememberSpatialPopupPositionProvider
import com.pico.spatial.ui.foundation.geometry.DpOffset3D
import com.pico.spatial.ui.foundation.geometry.NormalizedPoint3D
import com.pico.spatial.ui.foundation.hover.spatialHoverEffect
import com.pico.spatial.ui.foundation.window.Augment
import com.pico.spatial.ui.foundation.window.AugmentContentAlignment
import com.qiaokes.fntv.spatial.R
import com.qiaokes.fntv.spatial.data.local.ConfigStore
import com.qiaokes.fntv.spatial.domain.model.CloudStorageInfo
import com.qiaokes.fntv.spatial.domain.model.DecoderMode
import com.qiaokes.fntv.spatial.domain.model.DepthModel
import com.qiaokes.fntv.spatial.domain.model.ImmersiveEnvironment
import com.qiaokes.fntv.spatial.domain.model.Stereo3DLevel
import com.qiaokes.fntv.spatial.domain.model.SubtitleSettings
import com.qiaokes.fntv.spatial.domain.model.SuperResolutionMode
import com.qiaokes.fntv.spatial.domain.model.VideoFormat
import com.qiaokes.fntv.spatial.domain.model.VrHudPosition
import com.qiaokes.fntv.spatial.ui.common.Glyph
import com.qiaokes.fntv.spatial.ui.common.Glyphs
import com.qiaokes.fntv.spatial.ui.common.Pill
import com.qiaokes.fntv.spatial.ui.common.formatFileSize
import com.qiaokes.fntv.spatial.ui.common.formatPosition
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.DepthAccelerator
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.SrAccelerator
import com.qiaokes.fntv.spatial.ui.theme.AppColors
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch

private val DockGap = 24.dp
private val DockPaddingX = 24.dp
private val DockPaddingY = 14.dp
private val LockSize = 42.dp
private val UnlockGap = 12.dp
private const val UNLOCK_HIDE_DELAY_MS = 5_000L
private val MovieTopCenter = NormalizedPoint3D(0.5f, 0f, 0f)

private fun computePlayerDockWidth(windowWidthDp: Dp): Dp =
    (windowWidthDp * 0.88f).coerceIn(860.dp, 1320.dp)

private fun Modifier.watchPlayerControls(
    onHover: (Boolean) -> Unit,
    onInteraction: () -> Unit = {},
) = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            when (event.type) {
                PointerEventType.Enter -> onHover(true)
                PointerEventType.Exit -> onHover(false)
                else -> if (event.changes.any { it.changedToDown() }) onInteraction()
            }
        }
    }
}

/** Keep listening while hidden, but remove the Augment so it cannot intercept a wake tap. */
@Composable
internal fun PlayerUnlockButton(onUnlock: () -> Unit) {
    var visible by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        PlayerInputBus.taps.onStart { emit(Unit) }.collectLatest {
            visible = true
            delay(UNLOCK_HIDE_DELAY_MS)
            visible = false
        }
    }
    if (!visible) return

    Augment(
        anchor = MovieTopCenter,
        alignment = AugmentContentAlignment.BottomCenter,
        offset = DpOffset3D(0.dp, -UnlockGap, 0.dp),
        cornerRadius = LockSize / 2f,
        enableMaterialBackground = true,
    ) {
        PlayerLockButton(locked = true, onToggleLock = onUnlock)
    }
}

/** One glass bar above the movie while playback controls are unlocked. */
@Composable
internal fun PlayerToolbar(
    controller: PlayerController,
    windowWidthDp: Dp,
    canLock: Boolean,
    onExit: () -> Unit,
    onHide: () -> Unit,
) {
    val state by controller.state.collectAsStateWithLifecycle()
    val dockWidth = computePlayerDockWidth(windowWidthDp)

    var interactionTick by remember { mutableIntStateOf(0) }
    var openPopups by remember { mutableIntStateOf(0) }
    var isHovered by remember { mutableStateOf(false) }
    var isScrubbing by remember { mutableStateOf(false) }

    val onPopupOpenChanged: (Boolean) -> Unit = remember {
        { opened ->
            openPopups = (openPopups + if (opened) 1 else -1).coerceAtLeast(0)
            interactionTick++
        }
    }

    LaunchedEffect(state.playing, state.panel, interactionTick, openPopups, isHovered, isScrubbing) {
        if (state.playing &&
            state.panel == PlayerPanel.CONTROLS &&
            openPopups == 0 &&
            !isHovered &&
            !isScrubbing
        ) {
            delay(5500)
            onHide()
        }
    }

    val plan = state.plan
    val episode = plan?.episodes?.getOrNull(plan.currentIndex)
    val playEnabled = plan != null &&
        state.phase != PlayerPhase.LOADING &&
        state.phase != PlayerPhase.ERROR
    val compactDock = dockWidth < 1260.dp
    val hasEpisodes = plan?.episodes?.isNotEmpty() == true
    val hasPrevEpisode = plan != null && plan.currentIndex > 0
    val hasNextEpisode = plan != null && plan.currentIndex + 1 < plan.episodes.size
    val hasMultipleSources = (plan?.sourceOptions?.size ?: plan?.videoTracks?.size ?: 0) > 1
    val activeQualityLabel = plan?.let { activePlan ->
        activePlan.qualityOptions
            .firstOrNull { it.id == activePlan.selectedQualityId }
            ?.label
            ?: if (activePlan.isTranscoding && activePlan.transcodeResolution.isNotBlank()) {
                activePlan.transcodeResolution.uppercase()
            } else {
                "原画"
            }
    } ?: "原画"

    Augment(
        anchor = MovieTopCenter,
        alignment = AugmentContentAlignment.BottomCenter,
        offset = DpOffset3D(0.dp, -DockGap, 0.dp),
        cornerRadius = 32.dp,
        enableMaterialBackground = true,
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier
                .width(dockWidth)
                .clip(RoundedCornerShape(32.dp))
                .border(1.dp, Color.White.copy(alpha = 0.36f), RoundedCornerShape(32.dp))
                .watchPlayerControls({ isHovered = it }, { interactionTick++ })
                .padding(horizontal = DockPaddingX, vertical = DockPaddingY),
        ) {
            ToolbarTitleSection(
                controller = controller,
                title = plan?.title.orEmpty().ifBlank { "正在播放" },
                subtitle = listOfNotNull(
                    episode?.let {
                        if (it.seasonNumber > 0) "S${it.seasonNumber} · E${it.episodeNumber}" else it.title
                    },
                    plan?.videoTracks?.getOrNull(plan.sourceIndex)?.resolutionType?.takeIf { it.isNotBlank() },
                ).joinToString("  ·  "),
                ai2dTo3dActive = state.ai2dTo3dActive,
                stereo3DLevel = state.stereo3DLevel,
                superResolutionEnabled = state.superResolutionMode.isEnabled,
                smartSrProfile = state.smartSrProfile,
                endedWithNext = state.endedWithNext,
                onLock = if (canLock) controller::toggleLocked else null,
            )
            PlaybackTimeline(
                controller = controller,
                hasPlan = plan != null,
                onScrubbingChanged = { isScrubbing = it },
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // Left: Exit + Dedicated Real-time AI 2D->3D & AI 4K Super Resolution popups
                DockIconButton(
                    symbol = Glyphs.Back,
                    label = "返回影库",
                    size = 48.dp,
                    iconSize = 24.dp,
                    onClick = onExit,
                )
                ToolbarPopupAction(
                    symbol = Glyphs.Sparkle,
                    label = when {
                        state.ai2dTo3dActive && state.superResolutionMode.isEnabled -> "AI 3D + 4K"
                        state.ai2dTo3dActive -> "3D·${state.stereo3DLevel.label}"
                        state.superResolutionMode.isEnabled -> "4K超分"
                        else -> "AI 画质"
                    },
                    active = state.ai2dTo3dActive || state.superResolutionMode.isEnabled,
                    enabled = playEnabled,
                    compact = compactDock,
                    alignStart = true,
                    popupWidth = 520.dp,
                    onOpenChanged = onPopupOpenChanged,
                ) {
                    PopupTitle(if (state.superResolutionAvailable) "AI 画质（2D→3D / 4K 超分）" else "AI 画质")
                    Stereo2D3DSection(controller)
                    if (state.superResolutionAvailable) {
                        Spacer(Modifier.height(12.dp))
                        SuperResolutionSection(controller)
                    }
                }
                if (!state.effectiveFormat().isImmersive) {
                    ToolbarPopupAction(
                        symbol = Glyphs.Fullscreen,
                        label = "沉浸环境",
                        active = state.cinemaMode,
                        enabled = playEnabled,
                        compact = compactDock,
                        alignStart = true,
                        popupWidth = 580.dp,
                        onOpenChanged = onPopupOpenChanged,
                    ) { close ->
                        PopupTitle("沉浸式影院环境")
                        ImmersiveEnvironmentSection(controller, close)
                    }
                }

                Spacer(Modifier.weight(1f))

                // Center: Prominent transport hero group
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (hasEpisodes && plan!!.episodes.size > 1) {
                        DockIconButton(
                            symbol = Glyphs.Prev,
                            label = "上一集",
                            size = 48.dp,
                            iconSize = 22.dp,
                            enabled = hasPrevEpisode,
                            onClick = { controller.previousEpisode() },
                        )
                    }
                    DockIconButton(
                        symbol = Glyphs.Rewind,
                        label = "后退 10 秒",
                        size = 48.dp,
                        iconSize = 24.dp,
                        enabled = playEnabled,
                        onClick = { controller.seekBy(-10_000L) },
                    )
                    IconButton(
                        onClick = { controller.togglePlay() },
                        enabled = playEnabled,
                        size = IconButtonDefaults.iconButtonSize(58.dp),
                        colors = IconButtonDefaults.iconButtonColors(
                            containerColor = AppColors.brandBlue,
                            contentColor = Color.White,
                        ),
                    ) {
                        val showingPause = state.playing ||
                            (state.phase == PlayerPhase.LOADING && state.autoPlayPending)
                        Glyph(
                            symbol = if (showingPause) Glyphs.Pause else Glyphs.Play,
                            contentDescription = if (showingPause) "暂停" else "播放",
                            size = 28.dp,
                            color = Color.White,
                        )
                    }
                    DockIconButton(
                        symbol = Glyphs.FastForward,
                        label = "前进 10 秒",
                        size = 48.dp,
                        iconSize = 24.dp,
                        enabled = playEnabled,
                        onClick = { controller.seekBy(10_000L) },
                    )
                    if (hasEpisodes && plan!!.episodes.size > 1) {
                        DockIconButton(
                            symbol = Glyphs.Next,
                            label = "下一集",
                            size = 48.dp,
                            iconSize = 22.dp,
                            enabled = hasNextEpisode,
                            onClick = { controller.nextEpisode() },
                        )
                    }
                }

                Spacer(Modifier.weight(1f))

                // Right: Direct Brightness & Volume controls + uniformly-sized utility popups
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DockPopupIconButton(
                        symbol = Glyphs.Brightness,
                        label = "亮度调节",
                        active = abs(state.brightness - 1.0f) >= 0.02f,
                        popupWidth = 360.dp,
                        onOpenChanged = onPopupOpenChanged,
                    ) {
                        BrightnessPopupSection(controller)
                    }
                    DockPopupIconButton(
                        symbol = if (state.volume <= 0.01f) Glyphs.VolumeMuted else Glyphs.Volume,
                        label = "音量调节",
                        active = state.volume <= 0.01f,
                        popupWidth = 340.dp,
                        onOpenChanged = onPopupOpenChanged,
                    ) {
                        VolumePopupSection(controller)
                    }
                    ToolbarPopupAction(
                        symbol = Glyphs.ThreeD,
                        label = state.effectiveFormat().shortLabel(),
                        compact = compactDock,
                        popupWidth = 540.dp,
                        onOpenChanged = onPopupOpenChanged,
                    ) { close ->
                        PopupTitle("画面格式与投影")
                        FormatSections(controller, close)
                    }
                    ToolbarPopupAction(
                        symbol = Glyphs.Subtitles,
                        label = "字幕/音轨",
                        compact = compactDock,
                        popupWidth = 540.dp,
                        onOpenChanged = onPopupOpenChanged,
                    ) { close ->
                        PopupTitle("音轨与字幕")
                        SubtitleSection(controller, close)
                    }
                    if (hasEpisodes) {
                        ToolbarPopupAction(
                            symbol = Glyphs.Episodes,
                            label = "选集",
                            compact = compactDock,
                            popupWidth = 620.dp,
                            onOpenChanged = onPopupOpenChanged,
                        ) { close ->
                            PopupTitle("选集")
                            EpisodeSection(controller, close)
                        }
                    }
                    if (hasMultipleSources) {
                        ToolbarPopupAction(
                            symbol = Glyphs.Source,
                            label = "版本",
                            compact = compactDock,
                            popupWidth = 540.dp,
                            onOpenChanged = onPopupOpenChanged,
                        ) { close ->
                            PopupTitle("选择版本")
                            SourceSection(controller, close)
                        }
                    }
                    ToolbarPopupAction(
                        label = activeQualityLabel,
                        enabled = playEnabled,
                        popupWidth = 360.dp,
                        onOpenChanged = onPopupOpenChanged,
                    ) { close ->
                        PopupTitle("视频质量")
                        QualitySection(controller, close)
                    }
                    ToolbarPopupAction(
                        symbol = Glyphs.Settings,
                        label = "设置",
                        compact = compactDock,
                        popupWidth = 580.dp,
                        showScrollBar = true,
                        onOpenChanged = onPopupOpenChanged,
                    ) { close ->
                        PopupTitle("播放设置")
                        SettingsSection(controller, close)
                    }
                }
            }
        }
    }
}

@Composable
private fun PlayerLockButton(locked: Boolean, onToggleLock: () -> Unit) {
    var hovered by remember { mutableStateOf(false) }
    val alpha by animateFloatAsState(
        targetValue = if (locked && !hovered) 0.58f else 1f,
        animationSpec = tween(180),
        label = "lock-alpha",
    )
    Box(
        modifier = Modifier
            .alpha(alpha)
            .clip(CircleShape)
            .border(1.dp, if (locked) AppColors.brandBlue else Color.White.copy(alpha = 0.42f), CircleShape)
            .watchPlayerControls(onHover = { hovered = it }),
    ) {
        IconButton(
            onClick = onToggleLock,
            size = IconButtonDefaults.iconButtonSize(LockSize),
            colors = IconButtonDefaults.iconButtonColors(
                containerColor = if (locked) AppColors.brandBlue else AppColors.surfaceControl,
                contentColor = if (locked) Color.White else AppColors.textPrimary,
            ),
        ) {
            Glyph(
                symbol = if (locked) Glyphs.Lock else Glyphs.Unlock,
                contentDescription = if (locked) "解除锁定" else "锁定屏幕",
                size = 20.dp,
                color = if (locked) Color.White else AppColors.textPrimary,
            )
        }
    }
}

@Composable
private fun ToolbarTitleSection(
    controller: PlayerController,
    title: String,
    subtitle: String,
    ai2dTo3dActive: Boolean,
    stereo3DLevel: Stereo3DLevel,
    superResolutionEnabled: Boolean,
    smartSrProfile: com.qiaokes.fntv.spatial.domain.model.SmartSrProfile,
    endedWithNext: Boolean,
    onLock: (() -> Unit)?,
) {
    val skipFlow = remember(controller) {
        controller.progress.map { it.canSkipIntro to it.canSkipOutro }.distinctUntilChanged()
    }
    val skip by skipFlow.collectAsStateWithLifecycle(initialValue = false to false)
    val depthTel by controller.depthTelemetry.collectAsStateWithLifecycle()
    val srTel by controller.srTelemetry.collectAsStateWithLifecycle()
    val aiBadge = buildList {
        if (ai2dTo3dActive) {
            val suffix = when (depthTel.accelerator) {
                DepthAccelerator.LOADING, DepthAccelerator.UNINITIALIZED -> "加载中…"
                DepthAccelerator.FAILED -> "不可用"
                else -> "${depthTel.accelerator.displayName} ${depthTel.inferenceMs.roundToInt().coerceAtLeast(1)}ms"
            }
            add("3D·${stereo3DLevel.label} ($suffix)")
        }
        if (superResolutionEnabled) {
            val srBadge = when (srTel.accelerator) {
                SrAccelerator.GPU_FSRCNNX_8,
                SrAccelerator.GPU_ARTCNN_C4F16,
                SrAccelerator.GPU_ARTCNN_C4F16_DS,
                -> {
                    val msPart = if (srTel.inferenceMs > 0f) " ${srTel.inferenceMs.roundToInt().coerceAtLeast(1)}ms" else ""
                    "${srTel.accelerator.modelLabel}$msPart"
                }
                SrAccelerator.GPU_NATIVE_4K -> "原生 4K 精修"
                SrAccelerator.LOADING -> "GPU 神经网络编译中…"
                else -> "智能超分·${smartSrProfile.label.removeSuffix(" 4K")}"
            }
            add(srBadge)
        }
    }.joinToString("  ·  ")
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Row(
            modifier = Modifier.weight(1f).padding(start = 4.dp).heightIn(min = LockSize),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = title,
                color = AppColors.textPrimary,
                fontWeight = FontWeight.Bold,
                fontSize = 17.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (subtitle.isNotBlank()) {
                Pill(subtitle, AppColors.brandBlue)
            }
            if (aiBadge.isNotBlank()) {
                Pill(aiBadge, AppColors.brandBlue, solidDark = true)
            }
            Spacer(Modifier.weight(1f))
            if (skip.first) {
                ToolbarTextAction("跳过片头") { controller.skipIntro() }
            }
            if (skip.second) {
                ToolbarTextAction("跳过片尾") { controller.skipOutro() }
            }
            if (endedWithNext) {
                ToolbarTextAction("播放下一集") { controller.nextEpisode() }
            }
        }
        if (onLock != null) {
            Spacer(Modifier.width(10.dp))
            PlayerLockButton(locked = false, onToggleLock = onLock)
        }
    }
}

internal val PlaybackTimelineHeight = 82.dp
private val SeekBarInset = 18.dp
private val SeekBarHandleSize = 64.dp

@Composable
internal fun PlaybackTimeline(
    controller: PlayerController,
    hasPlan: Boolean,
    progress: State<PlayerProgressState>? = null,
    visible: Boolean = true,
    onScrubbingChanged: (Boolean) -> Unit = {},
) {
    val activeProgress: State<PlayerProgressState> = progress ?: if (visible) {
        controller.progress.collectAsStateWithLifecycle()
    } else {
        remember { mutableStateOf(PlayerProgressState()) }
    }
    val scrubPreviewMsState = remember { mutableStateOf<Long?>(null) }
    val latestOnScrubbingChanged by rememberUpdatedState(onScrubbingChanged)
    LaunchedEffect(visible) {
        if (!visible) {
            scrubPreviewMsState.value = null
            latestOnScrubbingChanged(false)
        }
    }

    val idleSecondMsState = remember(activeProgress) {
        derivedStateOf { (activeProgress.value.positionMs / 1000L) * 1000L }
    }
    val durationMsState = remember(activeProgress) {
        derivedStateOf { activeProgress.value.durationMs }
    }
    val hasDuration by remember(activeProgress) {
        derivedStateOf { activeProgress.value.durationMs > 0L }
    }

    val density = LocalDensity.current
    val labelTextSizePx = with(density) { 17.sp.toPx() }
    val currentTimePaint = remember(density, labelTextSizePx) {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            textSize = labelTextSizePx
            fontFeatureSettings = "tnum"
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, 600, false)
            textAlign = android.graphics.Paint.Align.RIGHT
        }
    }
    val durationPaint = remember(density, labelTextSizePx) {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            textSize = labelTextSizePx
            fontFeatureSettings = "tnum"
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, 500, false)
            textAlign = android.graphics.Paint.Align.LEFT
        }
    }
    val brandBlueArgb = AppColors.brandBlue.toArgb()
    val textPrimaryArgb = AppColors.textPrimary.toArgb()
    val textSecondaryArgb = AppColors.textSecondary.toArgb()

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Canvas(
            modifier = Modifier.width(84.dp).height(PlaybackTimelineHeight),
        ) {
            val previewMs = scrubPreviewMsState.value
            val label = formatPosition(previewMs ?: idleSecondMsState.value)
            currentTimePaint.color = if (previewMs != null) brandBlueArgb else textPrimaryArgb
            val baselineY = size.height * 0.5f - (currentTimePaint.descent() + currentTimePaint.ascent()) * 0.5f
            drawContext.canvas.nativeCanvas.drawText(label, size.width, baselineY, currentTimePaint)
        }
        PrecisionSeekBar(
            idlePositionMs = { idleSecondMsState.value },
            livePositionMs = { activeProgress.value.positionMs },
            durationMs = { durationMsState.value },
            enabled = visible && hasPlan && hasDuration,
            onScrubPreview = { preview -> scrubPreviewMsState.value = preview },
            onInteractingChanged = onScrubbingChanged,
            onSeekCommit = { targetMs ->
                controller.seekTo(targetMs)
            },
            modifier = Modifier.weight(1f),
        )
        Canvas(
            modifier = Modifier.width(84.dp).height(PlaybackTimelineHeight),
        ) {
            val label = formatPosition(durationMsState.value)
            durationPaint.color = textSecondaryArgb
            val baselineY = size.height * 0.5f - (durationPaint.descent() + durationPaint.ascent()) * 0.5f
            drawContext.canvas.nativeCanvas.drawText(label, 0f, baselineY, durationPaint)
        }
    }
}

/**
 * Tracks a single seek-bar press/drag gesture in pointer pixels:
 * - Holding and dragging always moves relatively from the thumb's original
 *   position (原位), never jumping to where the user looked on down.
 * - Tapping/clicking the track away from the thumb (release before drag slop)
 *   jumps directly to the clicked position.
 * - Tapping the thumb without dragging is a no-op so gaze offset never seeks.
 */
internal class SeekBarGesture(
    private val downX: Float,
    startFraction: Float,
    private val insetPx: Float,
    usableWidthPx: Float,
    private val dragSlopPx: Float,
    thumbHitRadiusPx: Float,
    private val thumbDragSlopPx: Float = dragSlopPx,
) {
    private val clampedStart = startFraction.coerceIn(0f, 1f)
    private val safeUsableWidth = usableWidthPx.coerceAtLeast(1f)
    private val thumbCenterX = insetPx + safeUsableWidth * clampedStart

    val startedOnThumb: Boolean = abs(downX - thumbCenterX) <= thumbHitRadiusPx
    var hasDragged: Boolean = false
        private set
    val isScrubbing: Boolean
        get() = startedOnThumb || hasDragged
    var scrubFraction: Float = clampedStart
        private set
    private var lastDragX: Float = downX

    fun onMove(pointerX: Float, liveFraction: Float = clampedStart): Float? {
        if (!pointerX.isFinite()) return null
        if (!hasDragged) {
            val activeSlop = if (startedOnThumb) thumbDragSlopPx else dragSlopPx
            val totalDx = pointerX - downX
            if (abs(totalDx) < activeSlop) return null
            hasDragged = true
            val originFraction = if (startedOnThumb) clampedStart else liveFraction.coerceIn(0f, 1f)
            val initialDelta = totalDx - sign(totalDx) * activeSlop
            val next = (originFraction + initialDelta / safeUsableWidth).coerceIn(0f, 1f)
            scrubFraction = next
            lastDragX = pointerX
            return next
        }
        val stepDx = pointerX - lastDragX
        lastDragX = pointerX
        if (stepDx == 0f) return null
        val next = (scrubFraction + stepDx / safeUsableWidth).coerceIn(0f, 1f)
        if (next == scrubFraction) return null
        scrubFraction = next
        return next
    }

    fun onRelease(): Float? {
        if (hasDragged) return scrubFraction
        if (startedOnThumb) return null
        return ((downX - insetPx) / safeUsableWidth).coerceIn(0f, 1f)
    }
}

/**
 * Spatial-first precision seek bar:
 * - Single [awaitEachGesture] pipeline with full immunity to VR hand vertical arc.
 * - Dragging always scrubs relatively from the dot's original position (原位);
 *   only clicking/tapping the track when not holding the dot jumps to that point.
 * - Reads live `size.width` and latest `durationMs` without restarting gestures
 *   when HLS duration adjusts.
 * - Commits a single clean seek on pointer release so the decoder and loopback
 *   proxy are never flooded mid-drag.
 */
@Composable
private fun PrecisionSeekBar(
    idlePositionMs: () -> Long,
    livePositionMs: () -> Long,
    durationMs: () -> Long,
    enabled: Boolean,
    onScrubPreview: (Long?) -> Unit,
    onSeekCommit: (Long) -> Unit,
    modifier: Modifier = Modifier,
    onInteractingChanged: (Boolean) -> Unit = {},
) {
    val latestIdlePos by rememberUpdatedState(idlePositionMs)
    val latestLivePos by rememberUpdatedState(livePositionMs)
    val latestDuration by rememberUpdatedState(durationMs)
    val latestOnPreview by rememberUpdatedState(onScrubPreview)
    val latestOnCommit by rememberUpdatedState(onSeekCommit)
    val latestOnInteractingChanged by rememberUpdatedState(onInteractingChanged)

    fun safeDurationMs(): Long = latestDuration().coerceAtLeast(1L)
    fun idleFraction(): Float = (latestIdlePos().toFloat() / safeDurationMs().toFloat()).coerceIn(0f, 1f)
    fun liveFraction(): Float = (latestLivePos().toFloat() / safeDurationMs().toFloat()).coerceIn(0f, 1f)

    var isScrubbing by remember { mutableStateOf(false) }
    var scrubFraction by remember { mutableFloatStateOf(0f) }
    var hoverAnchorFraction by remember { mutableFloatStateOf(idleFraction()) }

    fun displayFraction(): Float = if (isScrubbing) scrubFraction else idleFraction()

    val trackHeightDp by animateDpAsState(
        targetValue = if (isScrubbing) 16.dp else 10.dp,
        animationSpec = tween(140),
        label = "seek-track-height",
    )
    val thumbRadiusDp by animateDpAsState(
        targetValue = if (isScrubbing) 18.dp else 11.dp,
        animationSpec = tween(140),
        label = "seek-thumb-radius",
    )

    BoxWithConstraints(
        modifier = modifier
            .height(PlaybackTimelineHeight)
            .semantics {
                val activeFraction = if (isScrubbing) hoverAnchorFraction else idleFraction()
                val rawDuration = latestDuration()
                val safeDur = rawDuration.coerceAtLeast(1L)
                contentDescription = "播放进度"
                progressBarRangeInfo = ProgressBarRangeInfo(activeFraction, 0f..1f)
                stateDescription = "${formatPosition((activeFraction * safeDur).toLong())} / ${formatPosition(rawDuration)}"
                if (enabled) {
                    setProgress { fraction ->
                        if (!fraction.isFinite() || isScrubbing) return@setProgress false
                        latestOnCommit((fraction.coerceIn(0f, 1f) * safeDur).toLong())
                        true
                    }
                } else {
                    disabled()
                }
            }
            .pointerInput(enabled) {
                if (!enabled) {
                    if (isScrubbing) {
                        isScrubbing = false
                        latestOnPreview(null)
                    }
                    latestOnInteractingChanged(false)
                    return@pointerInput
                }
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    val insetPx = SeekBarInset.toPx()
                    val usableWidth = (size.width - insetPx * 2f).coerceAtLeast(1f)
                    val handleHalfPx = SeekBarHandleSize.toPx() / 2f
                    val dragSlopPx = viewConfiguration.touchSlop.coerceIn(8.dp.toPx(), 14.dp.toPx())

                    val gesture = SeekBarGesture(
                        downX = down.position.x,
                        startFraction = liveFraction(),
                        insetPx = insetPx,
                        usableWidthPx = usableWidth,
                        dragSlopPx = dragSlopPx,
                        thumbHitRadiusPx = handleHalfPx,
                        thumbDragSlopPx = 2.dp.toPx(),
                    )
                    var lastPreviewSec: Long? = null
                    var lastPreviewAtMs = 0L
                    var lastVisualScrubAtMs = 0L
                    var finalSnapFraction: Float? = null
                    fun emitPreview(targetFraction: Float, force: Boolean = false) {
                        val ms = (targetFraction * safeDurationMs()).toLong()
                        val sec = ms / 1000L
                        val nowMs = SystemClock.elapsedRealtime()
                        if (force || (sec != lastPreviewSec && nowMs - lastPreviewAtMs >= 33L)) {
                            lastPreviewSec = sec
                            lastPreviewAtMs = nowMs
                            latestOnPreview(ms)
                        }
                    }

                    latestOnInteractingChanged(true)
                    try {
                        if (gesture.isScrubbing) {
                            hoverAnchorFraction = gesture.scrubFraction
                            isScrubbing = true
                            scrubFraction = gesture.scrubFraction
                            lastVisualScrubAtMs = SystemClock.elapsedRealtime()
                            emitPreview(scrubFraction, force = true)
                        }

                        val pointerId = down.id
                        var completed = false
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == pointerId }
                            if (change == null) {
                                val allReleased = event.type == PointerEventType.Release &&
                                    event.changes.none { it.pressed }
                                if (allReleased) break else continue
                            }
                            if (!change.pressed) {
                                completed = !change.isConsumed
                                if (completed && gesture.hasDragged) {
                                    val finalFraction = gesture.onMove(change.position.x, liveFraction())
                                        ?: gesture.scrubFraction
                                    scrubFraction = finalFraction
                                    emitPreview(finalFraction, force = true)
                                }
                                change.consume()
                                break
                            }
                            val nextFraction = gesture.onMove(change.position.x, liveFraction())
                            if (nextFraction != null) {
                                val wasScrubbing = isScrubbing
                                val nowMs = SystemClock.elapsedRealtime()
                                if (!wasScrubbing) {
                                    hoverAnchorFraction = nextFraction
                                    isScrubbing = true
                                    scrubFraction = nextFraction
                                    lastVisualScrubAtMs = nowMs
                                    emitPreview(nextFraction, force = true)
                                } else if (nowMs - lastVisualScrubAtMs >= 33L) {
                                    scrubFraction = nextFraction
                                    lastVisualScrubAtMs = nowMs
                                    emitPreview(nextFraction, force = false)
                                }
                            }
                            event.changes.forEach { if (it.pressed || it.id == pointerId) it.consume() }
                        }
                        if (completed) {
                            gesture.onRelease()?.let { targetFraction ->
                                finalSnapFraction = targetFraction
                                latestOnCommit((targetFraction * safeDurationMs()).toLong())
                            }
                        }
                    } finally {
                        hoverAnchorFraction = (finalSnapFraction ?: if (isScrubbing) scrubFraction else liveFraction()).coerceIn(0f, 1f)
                        isScrubbing = false
                        latestOnPreview(null)
                        latestOnInteractingChanged(false)
                    }
                }
            },
    ) {
        val density = LocalDensity.current
        val scrubLabelPaint = remember(density) {
            android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.WHITE
                textSize = 15f * density.density
                typeface = android.graphics.Typeface.create(
                    android.graphics.Typeface.DEFAULT,
                    android.graphics.Typeface.BOLD,
                )
                textAlign = android.graphics.Paint.Align.CENTER
            }
        }
        val widthPx = with(density) { maxWidth.toPx() }
        val insetPx = with(density) { SeekBarInset.toPx() }
        val usableWidth = (widthPx - insetPx * 2f).coerceAtLeast(1f)
        val centerY = with(density) { maxHeight.toPx() * 0.5f }
        val handleSize = SeekBarHandleSize
        val handleHalfPx = with(density) { handleSize.toPx() } / 2f

        Canvas(Modifier.fillMaxSize()) {
            val trackHeight = trackHeightDp.toPx()
            val thumbRadius = thumbRadiusDp.toPx()
            val activeFraction = displayFraction()
            val thumbX = insetPx + usableWidth * activeFraction
            // Base track
            drawRoundRect(
                color = if (isScrubbing) Color(0x5C14181F) else Color(0x3614181F),
                topLeft = Offset(insetPx, centerY - trackHeight / 2f),
                size = Size(usableWidth, trackHeight),
                cornerRadius = CornerRadius(trackHeight / 2f),
            )
            // Active progress fill
            val filledWidth = (usableWidth * activeFraction).coerceAtLeast(0f)
            if (filledWidth > 0f) {
                drawRoundRect(
                    color = if (isScrubbing) AppColors.brandBlue else AppColors.brandBlue.copy(alpha = 0.88f),
                    topLeft = Offset(insetPx, centerY - trackHeight / 2f),
                    size = Size(filledWidth, trackHeight),
                    cornerRadius = CornerRadius(trackHeight / 2f),
                )
            }

            // Scrub tooltip only while actively scrubbing; gaze feedback lives
            // exclusively on the handle node below.
            if (isScrubbing) {
                val label = formatPosition((activeFraction * safeDurationMs()).toLong())
                val textPaint = scrubLabelPaint
                val padH = 10.dp.toPx()
                val padV = 5.dp.toPx()
                val textWidth = textPaint.measureText(label)
                val boxW = textWidth + padH * 2f
                val boxH = textPaint.textSize + padV * 2f
                val margin = minOf(insetPx + boxW / 2f, size.width / 2f)
                val boxCenterX = thumbX.coerceIn(margin, size.width - margin)
                val boxBottom = centerY - thumbRadius - 5.dp.toPx()
                drawRoundRect(
                    color = Color(0xE61A1E26),
                    topLeft = Offset(boxCenterX - boxW / 2f, boxBottom - boxH),
                    size = Size(boxW, boxH),
                    cornerRadius = CornerRadius(boxH / 2f),
                )
                drawContext.canvas.nativeCanvas.drawText(
                    label,
                    boxCenterX,
                    boxBottom - boxH / 2f - (textPaint.descent() + textPaint.ascent()) / 2f,
                    textPaint,
                )
            }
        }

        // Gaze target contains only the knob, so SpatialHoverEffect scales the
        // handle and its halo — never the track.
        Box(
            modifier = Modifier
                .offset {
                    val frac = displayFraction()
                    val anchor = if (isScrubbing) hoverAnchorFraction else (frac * 50f).roundToInt() / 50f
                    IntOffset(
                        (insetPx + usableWidth * anchor - handleHalfPx).roundToInt(),
                        (centerY - handleHalfPx).roundToInt(),
                    )
                }
                .graphicsLayer {
                    val frac = displayFraction()
                    val anchor = if (isScrubbing) hoverAnchorFraction else (frac * 50f).roundToInt() / 50f
                    translationX = usableWidth * (frac - anchor)
                }
                .size(handleSize)
                .sliderHandleHover(activeScale = 1.35f),
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val center = Offset(size.width / 2f, size.height / 2f)
                val thumbRadius = thumbRadiusDp.toPx()
                drawCircle(
                    color = AppColors.brandBlue.copy(alpha = 0.20f),
                    radius = thumbRadius + 10.dp.toPx(),
                    center = center,
                )
                drawCircle(color = AppColors.brandBlue, radius = thumbRadius, center = center)
                drawCircle(color = Color.White, radius = thumbRadius * 0.70f, center = center)
            }
        }
    }
}

@Composable
private fun DockIconButton(
    symbol: String,
    label: String,
    size: Dp = 48.dp,
    iconSize: Dp = 24.dp,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        size = IconButtonDefaults.iconButtonSize(size),
        colors = IconButtonDefaults.iconButtonColors(
            containerColor = AppColors.surfaceControl,
            contentColor = AppColors.textPrimary,
        ),
    ) {
        Glyph(symbol, label, size = iconSize)
    }
}

@Composable
private fun ToolbarTextAction(
    label: String,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        size = ButtonDefaults.Small,
        colors = ButtonDefaults.buttonColors(
            containerColor = AppColors.brandBlue,
            contentColor = Color.White,
        ),
    ) {
        Text(label, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun DockPopupIconButton(
    symbol: String,
    label: String,
    active: Boolean = false,
    enabled: Boolean = true,
    popupWidth: Dp,
    onOpenChanged: (Boolean) -> Unit = {},
    content: @Composable ColumnScope.(close: () -> Unit) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val highlighted = open || active
    Box {
        IconButton(
            onClick = {
                val next = !open
                open = next
                onOpenChanged(next)
            },
            enabled = enabled,
            size = IconButtonDefaults.iconButtonSize(48.dp),
            colors = IconButtonDefaults.iconButtonColors(
                containerColor = if (highlighted) AppColors.brandBlue else AppColors.surfaceControl,
                contentColor = if (highlighted) Color.White else AppColors.textPrimary,
            ),
        ) {
            Glyph(
                symbol = symbol,
                contentDescription = label,
                size = 22.dp,
                color = if (highlighted) Color.White else AppColors.textPrimary,
            )
        }
        if (open) {
            SpatialPopup(
                onDismissRequest = {
                    open = false
                    onOpenChanged(false)
                },
                cornerRadius = 24.dp,
                defaultMinHeight = 64.dp,
                defaultMinWidth = 200.dp,
                popupPositionProvider = rememberSpatialPopupPositionProvider(
                    horizontalPlacement = HorizontalPlacement.center(),
                    verticalPlacement = VerticalPlacement.below(offset = 18.dp),
                ),
            ) {
                Column(
                    modifier = Modifier
                        .width(popupWidth)
                        .padding(horizontal = 22.dp, vertical = 18.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    content {
                        open = false
                        onOpenChanged(false)
                    }
                }
            }
        }
    }
}

/**
 * Spatial-first precision slider using the same zero-slop [awaitEachGesture] drag
 * pipeline as [PrecisionSeekBar], so PICO eye-hand pinch and controller ray dragging
 * never drops on vertical hand arc.
 */
@Composable
internal fun PrecisionSlider(
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    onValueChangeFinished: (() -> Unit)? = null,
) {
    val span = (valueRange.endInclusive - valueRange.start).coerceAtLeast(1e-4f)
    val latestOnChange by rememberUpdatedState(onValueChange)
    val latestOnFinished by rememberUpdatedState(onValueChangeFinished)
    var isDragging by remember { mutableStateOf(false) }
    val fraction = ((value - valueRange.start) / span).coerceIn(0f, 1f)

    val trackHeightDp by animateDpAsState(
        targetValue = if (isDragging) 12.dp else 9.dp,
        animationSpec = tween(140),
        label = "slider-track-height",
    )
    val thumbRadiusDp by animateDpAsState(
        targetValue = if (isDragging) 14.dp else 10.dp,
        animationSpec = tween(140),
        label = "slider-thumb-radius",
    )

    BoxWithConstraints(
        modifier = modifier
            .height(44.dp)
            .pointerInput(valueRange) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    val insetPx = 15.dp.toPx()

                    fun valueFor(x: Float): Float {
                        val usableWidth = (size.width - insetPx * 2f).coerceAtLeast(1f)
                        val f = ((x - insetPx) / usableWidth).coerceIn(0f, 1f)
                        return valueRange.start + f * span
                    }

                    isDragging = true
                    latestOnChange(valueFor(down.position.x))
                    val pointerId = down.id
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == pointerId }
                            ?: event.changes.firstOrNull()
                            ?: break
                        if (!change.pressed) {
                            latestOnChange(valueFor(change.position.x))
                            change.consume()
                            break
                        }
                        latestOnChange(valueFor(change.position.x))
                        change.consume()
                    }
                    isDragging = false
                    latestOnFinished?.invoke()
                }
            },
    ) {
        val density = LocalDensity.current
        val scrubLabelPaint = remember(density) {
            android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.WHITE
                textSize = 15f * density.density
                typeface = android.graphics.Typeface.create(
                    android.graphics.Typeface.DEFAULT,
                    android.graphics.Typeface.BOLD,
                )
                textAlign = android.graphics.Paint.Align.CENTER
            }
        }
        val widthPx = with(density) { maxWidth.toPx() }
        val insetPx = with(density) { 15.dp.toPx() }
        val usableWidth = (widthPx - insetPx * 2f).coerceAtLeast(1f)
        val centerY = with(density) { 22.dp.toPx() }
        val thumbX = insetPx + usableWidth * fraction
        val trackHeight = with(density) { trackHeightDp.toPx() }
        val thumbRadius = with(density) { thumbRadiusDp.toPx() }
        val handleSize = 48.dp
        val handleHalfPx = with(density) { handleSize.toPx() } / 2f

        Canvas(Modifier.fillMaxSize()) {
            drawRoundRect(
                color = Color(0x3614181F),
                topLeft = Offset(insetPx, centerY - trackHeight / 2f),
                size = Size(usableWidth, trackHeight),
                cornerRadius = CornerRadius(trackHeight / 2f),
            )
            val filledWidth = (usableWidth * fraction).coerceAtLeast(0f)
            if (filledWidth > 0f) {
                drawRoundRect(
                    color = AppColors.brandBlue,
                    topLeft = Offset(insetPx, centerY - trackHeight / 2f),
                    size = Size(filledWidth, trackHeight),
                    cornerRadius = CornerRadius(trackHeight / 2f),
                )
            }
        }

        Box(
            modifier = Modifier
                .offset {
                    IntOffset(
                        (thumbX - handleHalfPx).roundToInt(),
                        (centerY - handleHalfPx).roundToInt(),
                    )
                }
                .size(handleSize)
                .sliderHandleHover(activeScale = 1.35f),
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val center = Offset(size.width / 2f, size.height / 2f)
                drawCircle(
                    color = AppColors.brandBlue.copy(alpha = 0.18f),
                    radius = thumbRadius + 7.dp.toPx(),
                    center = center,
                )
                drawCircle(color = AppColors.brandBlue, radius = thumbRadius, center = center)
                drawCircle(color = Color.White, radius = thumbRadius * 0.68f, center = center)
            }
        }
    }
}

@Composable
private fun BrightnessPopupSection(controller: PlayerController) {
    val state by controller.state.collectAsStateWithLifecycle()
    val pct = (state.brightness * 100f).roundToInt()

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Glyph(Glyphs.Brightness, "亮度", size = 20.dp, color = AppColors.brandBlue)
            Text("画面亮度", color = AppColors.textPrimary, fontWeight = FontWeight.Bold, fontSize = 16.sp)
        }
        Text(
            text = "$pct%",
            color = AppColors.brandBlue,
            fontWeight = FontWeight.Bold,
            fontSize = 16.sp,
            style = TextStyle(fontFeatureSettings = "tnum"),
        )
    }

    PrecisionSlider(
        value = state.brightness,
        valueRange = 0.25f..1.60f,
        onValueChange = { controller.setBrightness(it) },
        modifier = Modifier.fillMaxWidth(),
    )

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        listOf(
            "夜间 65%" to 0.65f,
            "标准 100%" to 1.00f,
            "增亮 130%" to 1.30f,
        ).forEach { (presetLabel, presetVal) ->
            val selected = abs(state.brightness - presetVal) < 0.03f
            Button(
                onClick = { controller.setBrightness(presetVal) },
                size = ButtonDefaults.Small,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (selected) AppColors.brandBlue else AppColors.surfaceElevated,
                    contentColor = if (selected) Color.White else AppColors.textPrimary,
                ),
                modifier = Modifier.weight(1f),
            ) {
                Text(presetLabel, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            }
        }
    }
}

@Composable
private fun VolumePopupSection(controller: PlayerController) {
    val state by controller.state.collectAsStateWithLifecycle()
    val muted = state.volume <= 0.01f
    val pct = (state.volume * 100f).roundToInt()

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text("音量", color = AppColors.textPrimary, fontWeight = FontWeight.Bold, fontSize = 16.sp)
        Text(
            text = if (muted) "已静音" else "$pct%",
            color = if (muted) AppColors.textTertiary else AppColors.brandBlue,
            fontWeight = FontWeight.Bold,
            fontSize = 16.sp,
            style = TextStyle(fontFeatureSettings = "tnum"),
        )
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        IconButton(
            onClick = { controller.toggleMute() },
            size = IconButtonDefaults.iconButtonSize(42.dp),
            colors = IconButtonDefaults.iconButtonColors(
                containerColor = if (muted) AppColors.brandBlue else AppColors.surfaceControl,
                contentColor = if (muted) Color.White else AppColors.textPrimary,
            ),
        ) {
            Glyph(
                symbol = if (muted) Glyphs.VolumeMuted else Glyphs.Volume,
                contentDescription = if (muted) "取消静音" else "静音",
                size = 20.dp,
                color = if (muted) Color.White else AppColors.textPrimary,
            )
        }
        PrecisionSlider(
            value = state.volume,
            valueRange = 0f..1f,
            onValueChange = { controller.setVolume(it) },
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun ToolbarPopupAction(
    label: String,
    symbol: String? = null,
    active: Boolean = false,
    enabled: Boolean = true,
    compact: Boolean = false,
    alignStart: Boolean = false,
    popupWidth: Dp,
    showScrollBar: Boolean = false,
    onOpenChanged: (Boolean) -> Unit = {},
    content: @Composable ColumnScope.(close: () -> Unit) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val highlighted = open || active
    Box {
        Button(
            onClick = {
                val next = !open
                open = next
                onOpenChanged(next)
            },
            enabled = enabled,
            size = ButtonDefaults.Regular,
            colors = ButtonDefaults.buttonColors(
                containerColor = if (highlighted) AppColors.brandBlue else AppColors.surfaceControl,
                contentColor = if (highlighted) Color.White else AppColors.textPrimary,
            ),
        ) {
            if (symbol != null) {
                Glyph(
                    symbol = symbol,
                    contentDescription = label,
                    size = 19.dp,
                    color = if (highlighted) Color.White else AppColors.textPrimary,
                )
                if (!compact) {
                    Spacer(Modifier.width(6.dp))
                }
            }
            if (!compact || symbol == null) {
                Text(label, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        if (open) {
            SpatialPopup(
                onDismissRequest = {
                    open = false
                    onOpenChanged(false)
                },
                cornerRadius = 24.dp,
                defaultMinHeight = 64.dp,
                defaultMinWidth = 200.dp,
                popupPositionProvider = rememberSpatialPopupPositionProvider(
                    horizontalPlacement = if (alignStart) HorizontalPlacement.alignStart() else HorizontalPlacement.alignEnd(),
                    verticalPlacement = VerticalPlacement.below(offset = 18.dp),
                ),
            ) {
                val scrollState = rememberScrollState()
                Box(Modifier.width(popupWidth)) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 560.dp)
                            .verticalScroll(scrollState)
                            .padding(
                                start = 24.dp,
                                end = if (showScrollBar) 52.dp else 24.dp,
                                top = 20.dp,
                                bottom = 20.dp,
                            ),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        content {
                            open = false
                            onOpenChanged(false)
                        }
                    }
                    if (showScrollBar) {
                        PopupScrollSlider(
                            scrollState = scrollState,
                            modifier = Modifier.matchParentSize(),
                        )
                    }
                }
            }
        }
    }
}

/**
 * Vertical seek-style scroll slider for the settings popup. It sits on the right
 * edge beside the scrolling content: a thin rounded track, blue filled portion
 * and the same white-centered brand knob as the playback seek bar. The knob is
 * its own SpatialHoverEffect target so gaze/pinch hover enlarges only the knob.
 */
@Composable
private fun PopupScrollSlider(
    scrollState: ScrollState,
    modifier: Modifier = Modifier,
) {
    val maxValue = scrollState.maxValue
    if (maxValue <= 0) return
    val value = scrollState.value
    BoxWithConstraints(modifier = modifier) {
        val stripWidth = 56.dp
        val verticalPad = 34.dp
        val stripHeight = maxHeight.coerceAtLeast(1.dp)
        val usableHeight = (stripHeight - verticalPad * 2).coerceAtLeast(1.dp)
        val fraction = (value.toFloat() / maxValue.toFloat()).coerceIn(0f, 1f)
        val knobCenterY = verticalPad + usableHeight * fraction
        val density = LocalDensity.current
        val coroutineScope = rememberCoroutineScope()
        var dragging by remember { mutableStateOf(false) }
        val trackWidthDp by animateDpAsState(
            targetValue = if (dragging) 11.dp else 8.dp,
            animationSpec = tween(140),
            label = "settings-scroll-track",
        )
        val knobRadiusDp by animateDpAsState(
            targetValue = if (dragging) 14.dp else 10.dp,
            animationSpec = tween(140),
            label = "settings-scroll-knob",
        )

        Box(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .fillMaxHeight()
                .width(stripWidth)
                .semantics {
                    contentDescription = "设置页滚动条"
                    progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f)
                }
                .pointerInput(maxValue) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        val padPx = verticalPad.toPx()

                        fun targetFor(y: Float): Int {
                            val usablePx = (size.height - padPx * 2f).coerceAtLeast(1f)
                            val f = ((y - padPx) / usablePx).coerceIn(0f, 1f)
                            return (f * scrollState.maxValue).roundToInt()
                        }

                        dragging = true
                        coroutineScope.launch { scrollState.scrollTo(targetFor(down.position.y)) }
                        val pointerId = down.id
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == pointerId }
                                ?: event.changes.firstOrNull()
                                ?: break
                            if (!change.pressed) {
                                coroutineScope.launch { scrollState.scrollTo(targetFor(change.position.y)) }
                                change.consume()
                                break
                            }
                            coroutineScope.launch { scrollState.scrollTo(targetFor(change.position.y)) }
                            change.consume()
                        }
                        dragging = false
                    }
                },
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val pad = with(density) { verticalPad.toPx() }
                val usablePx = (size.height - pad * 2f).coerceAtLeast(1f)
                val centerX = size.width / 2f
                val trackW = with(density) { trackWidthDp.toPx() }
                val knobY = pad + usablePx * fraction
                drawRoundRect(
                    color = Color(0x3614181F),
                    topLeft = Offset(centerX - trackW / 2f, pad),
                    size = Size(trackW, usablePx),
                    cornerRadius = CornerRadius(trackW / 2f),
                )
                val filledHeight = (knobY - pad).coerceAtLeast(0f)
                if (filledHeight > 0f) {
                    drawRoundRect(
                        color = AppColors.brandBlue.copy(alpha = 0.55f),
                        topLeft = Offset(centerX - trackW / 2f, pad),
                        size = Size(trackW, filledHeight),
                        cornerRadius = CornerRadius(trackW / 2f),
                    )
                }
            }
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .offset {
                        IntOffset(
                            0,
                            with(density) { (knobCenterY - 24.dp).toPx() }.roundToInt(),
                        )
                    }
                    .size(48.dp)
                    .sliderHandleHover(activeScale = 1.35f),
            ) {
                Canvas(Modifier.fillMaxSize()) {
                    val center = Offset(size.width / 2f, size.height / 2f)
                    val radius = with(density) { knobRadiusDp.toPx() }
                    drawCircle(
                        color = AppColors.brandBlue.copy(alpha = 0.20f),
                        radius = radius + with(density) { 10.dp.toPx() },
                        center = center,
                    )
                    drawCircle(color = AppColors.brandBlue, radius = radius, center = center)
                    drawCircle(color = Color.White, radius = radius * 0.70f, center = center)
                }
            }
        }
    }
}

@Composable
private fun PopupTitle(title: String) {
    Text(
        text = title,
        color = AppColors.textPrimary,
        fontWeight = FontWeight.Bold,
        fontSize = 18.sp,
    )
}

internal fun ImmersiveEnvironment.previewDrawableRes(): Int = when (this) {
    ImmersiveEnvironment.IMAX_THEATER -> R.drawable.env_preview_imax
    ImmersiveEnvironment.HIGH_RISE_CINEMA -> R.drawable.env_preview_penthouse
    ImmersiveEnvironment.VOID_CINEMA -> R.drawable.env_preview_void
}

internal val ENV_BRIGHTNESS_PRESETS: List<Pair<String, Float>> = listOf(
    "暗场" to 0.30f,
    "柔和" to 0.62f,
    "标准" to 1.00f,
    "明亮" to 1.30f,
)

internal val SCREEN_LIGHT_PRESETS: List<Pair<String, Float>> = listOf(
    "关闭" to 0f,
    "柔和" to 0.6f,
    "标准" to 1.0f,
    "浓郁" to 1.4f,
)

@Composable
private fun ImmersiveEnvironmentSection(
    controller: PlayerController,
    close: () -> Unit,
) {
    val state by controller.state.collectAsStateWithLifecycle()
    val currentEnv = state.immersiveEnvironment
    val currentSeat = state.currentImmersiveSeat

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(
                if (state.cinemaMode) AppColors.brandBlue.copy(alpha = 0.09f) else AppColors.surfaceControl,
            )
            .border(
                width = if (state.cinemaMode) 1.5.dp else 1.dp,
                color = if (state.cinemaMode) AppColors.brandBlue else AppColors.divider,
                shape = RoundedCornerShape(16.dp),
            )
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        AdvancedSwitchRow(
            title = "开启沉浸式环境",
            description = "开启后默认进入「${currentEnv.title} · ${currentSeat.label}」（自动记住上次选择）",
            checked = state.cinemaMode,
            onCheckedChange = { enabled ->
                controller.setCinemaMode(enabled)
                if (enabled) close()
            },
        )
    }

    Text(
        text = "选择影院环境（点击直接进入）",
        color = AppColors.textSecondary,
        fontSize = 13.sp,
        fontWeight = FontWeight.SemiBold,
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ImmersiveEnvironment.entries.forEach { env ->
            val selected = currentEnv == env
            ImmersiveEnvironmentPreviewCard(
                environment = env,
                selected = selected,
                activeInStage = state.cinemaMode && selected,
                imageHeight = 138.dp,
                modifier = Modifier.weight(1f),
            ) {
                controller.selectImmersiveEnvironment(env, enterIfInactive = true)
                close()
            }
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = "观影位 · ${currentEnv.title}",
            color = AppColors.textSecondary,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = currentSeat.badge,
            color = AppColors.brandBlue,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        currentEnv.seats.chunked(2).forEach { rowSeats ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                rowSeats.forEach { seat ->
                    val selected = seat.id == currentSeat.id
                    val shape = RoundedCornerShape(12.dp)
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clip(shape)
                            .background(
                                if (selected) AppColors.brandBlue.copy(alpha = 0.13f) else AppColors.surfaceElevated,
                            )
                            .border(
                                width = if (selected) 1.5.dp else 1.dp,
                                color = if (selected) AppColors.brandBlue else AppColors.divider,
                                shape = shape,
                            )
                            .spatialHoverEffect()
                            .clickable { controller.selectImmersiveSeat(seat) }
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = seat.label,
                            color = if (selected) AppColors.brandBlue else AppColors.textPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                        )
                        Text(
                            text = seat.badge,
                            color = AppColors.textTertiary,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
    Text(
        text = currentSeat.description,
        color = AppColors.textTertiary,
        fontSize = 12.sp,
        lineHeight = 17.sp,
    )

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = "环境氛围亮度",
            color = AppColors.textSecondary,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = "${(state.immersiveEnvBrightness * 100f).roundToInt()}% · 调暗更突显银幕光影",
            color = AppColors.textTertiary,
            fontSize = 12.sp,
        )
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ENV_BRIGHTNESS_PRESETS.forEach { (presetLabel, presetVal) ->
            val selected = abs(state.immersiveEnvBrightness - presetVal) < 0.14f
            Button(
                onClick = { controller.setImmersiveEnvBrightness(presetVal) },
                size = ButtonDefaults.Small,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (selected) AppColors.brandBlue else AppColors.surfaceElevated,
                    contentColor = if (selected) Color.White else AppColors.textPrimary,
                ),
                modifier = Modifier.weight(1f),
            ) {
                Text(presetLabel, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            }
        }
    }
    PrecisionSlider(
        value = state.immersiveEnvBrightness,
        valueRange = 0.15f..1.35f,
        onValueChange = { controller.setImmersiveEnvBrightness(it) },
        modifier = Modifier.fillMaxWidth(),
    )

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = "实时银幕环境光影",
            color = AppColors.textSecondary,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = "随影片四边画面实时照亮影院空间",
            color = AppColors.textTertiary,
            fontSize = 12.sp,
        )
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SCREEN_LIGHT_PRESETS.forEach { (presetLabel, presetVal) ->
            val selected = abs(state.screenLightIntensity - presetVal) < 0.18f
            Button(
                onClick = { controller.setScreenLightIntensity(presetVal) },
                size = ButtonDefaults.Small,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (selected) AppColors.brandBlue else AppColors.surfaceElevated,
                    contentColor = if (selected) Color.White else AppColors.textPrimary,
                ),
                modifier = Modifier.weight(1f),
            ) {
                Text(presetLabel, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            }
        }
    }
}

@Composable
internal fun ImmersiveEnvironmentPreviewCard(
    environment: ImmersiveEnvironment,
    selected: Boolean,
    activeInStage: Boolean,
    imageHeight: Dp,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(16.dp)
    Box(
        modifier = modifier
            .height(imageHeight)
            .clip(shape)
            .background(Color(0xFF10131A))
            .border(
                width = if (selected) 2.5.dp else 1.dp,
                color = if (selected) AppColors.brandBlue else Color.White.copy(alpha = 0.22f),
                shape = shape,
            )
            .spatialHoverEffect()
            .clickable(onClick = onClick)
            .clearAndSetSemantics {
                role = Role.Button
                this.selected = selected
                contentDescription = buildString {
                    append(environment.title)
                    append("，")
                    append(environment.subtitle)
                    if (activeInStage) append("，当前环境")
                    if (environment == ImmersiveEnvironment.HIGH_RISE_CINEMA) {
                        append("，窗景摄影 Dschwen，CC BY-SA 4.0")
                    }
                }
            },
    ) {
        Image(
            painter = painterResource(environment.previewDrawableRes()),
            contentDescription = environment.title,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0.0f to Color.Black.copy(alpha = 0.12f),
                        0.45f to Color.Transparent,
                        1.0f to Color.Black.copy(alpha = 0.84f),
                    ),
                ),
        )
        Row(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(
                        if (selected) AppColors.brandBlue else Color.Black.copy(alpha = 0.56f),
                    )
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            ) {
                Text(
                    text = when {
                        activeInStage -> "当前环境"
                        selected -> "默认选中"
                        else -> environment.tag
                    },
                    color = Color.White,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = if (compact) 8.dp else 10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = environment.title,
                color = Color.White,
                fontSize = if (compact) 14.sp else 15.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = environment.subtitle,
                color = Color.White.copy(alpha = 0.80f),
                fontSize = if (compact) 10.sp else 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (environment == ImmersiveEnvironment.HIGH_RISE_CINEMA) {
                Text(
                    text = "窗景摄影 Dschwen · CC BY-SA 4.0",
                    color = Color.White.copy(alpha = .82f),
                    fontSize = if (compact) 9.sp else 10.sp,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun Stereo2D3DSection(controller: PlayerController) {
    val state by controller.state.collectAsStateWithLifecycle()
    val tel by controller.depthTelemetry.collectAsStateWithLifecycle()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(
                if (state.ai2dTo3dActive) AppColors.brandBlue.copy(alpha = 0.09f) else AppColors.surfaceControl,
            )
            .border(
                width = if (state.ai2dTo3dActive) 1.5.dp else 1.dp,
                color = if (state.ai2dTo3dActive) AppColors.brandBlue else AppColors.divider,
                shape = RoundedCornerShape(16.dp),
            )
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("3D 深度档位", color = AppColors.textPrimary, fontWeight = FontWeight.Bold, fontSize = 15.sp)
            if (state.ai2dTo3dActive) {
                val statusText = when (tel.accelerator) {
                    DepthAccelerator.LOADING, DepthAccelerator.UNINITIALIZED -> "NPU 初始化中…"
                    DepthAccelerator.FAILED -> tel.error ?: "模型不可用"
                    else -> "${tel.accelerator.displayName} · ${tel.inferenceMs.roundToInt().coerceAtLeast(1)}ms"
                }
                Text(statusText, color = AppColors.brandBlue, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            }
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Stereo3DLevel.entries.forEach { level ->
                val selected = state.stereo3DLevel == level
                Button(
                    onClick = { controller.setStereo3DLevel(level) },
                    size = ButtonDefaults.Regular,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (selected) AppColors.brandBlue else AppColors.surfaceElevated,
                        contentColor = if (selected) Color.White else AppColors.textPrimary,
                    ),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(level.label, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                }
            }
        }
        Text(
            text = when (state.stereo3DLevel) {
                Stereo3DLevel.OFF -> "原画 2D 播放，不占用 NPU 算力"
                Stereo3DLevel.LIGHT -> "轻度让景深主要向窗内延展，适合字幕多或运动快的画面。"
                Stereo3DLevel.STANDARD -> "标准兼顾前后层次和人物轮廓，适合大多数影片。"
                Stereo3DLevel.STRONG -> "强烈增加前后景的距离，遮挡边缘的变形也会更明显。"
            },
            color = AppColors.textTertiary,
            fontSize = 12.sp,
            lineHeight = 17.sp,
        )
    }

    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("深度模型", color = AppColors.textPrimary, fontWeight = FontWeight.Bold, fontSize = 15.sp)
        DepthModel.entries.forEach { model ->
            val selected = state.depthModel == model
            Button(
                onClick = { controller.setDepthModel(model) },
                size = ButtonDefaults.Regular,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (selected) AppColors.brandBlue else AppColors.surfaceElevated,
                    contentColor = if (selected) Color.White else AppColors.textPrimary,
                ),
                modifier = Modifier.weight(1f),
            ) {
                Text(model.label, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            }
        }
    }
    Text(
        when (state.depthModel) {
            DepthModel.EDGEPAD -> "EdgePad 512×288 · 针对宽屏视频微调，优先保持运动中的景深稳定。"
            DepthModel.ZIPDEPTH -> "ZipDepth 896×512 · 更密的深度采样，适合对照远景与细节。"
            DepthModel.DA3_SMALL -> "Depth Anything 3 Small 518×518 · 保留原版深度估计。"
        } + " 切换会保留播放进度，首次加载需要几秒。",
        color = AppColors.textTertiary,
        fontSize = 12.sp,
        lineHeight = 18.sp,
    )
}

@Composable
private fun SuperResolutionSection(controller: PlayerController) {
    val state by controller.state.collectAsStateWithLifecycle()
    val srTel by controller.srTelemetry.collectAsStateWithLifecycle()
    val runtimeStatus = when {
        !state.superResolutionMode.isEnabled ->
            "适用于 2K 及以下片源，使用 GPU 神经网络增强画面细节"
        srTel.accelerator == SrAccelerator.LOADING || srTel.accelerator == SrAccelerator.UNINITIALIZED ->
            "正在编译 FSRCNNX-8 GPU 神经网络着色器（仅首次需要约 0.3 秒，后续秒开）"
        srTel.accelerator == SrAccelerator.GPU_NATIVE_4K ->
            "原生 4K 细节精修运行中 · ${srTel.accelerator.displayName} · 无损保留全部 4K 原生像素"
        srTel.accelerator == SrAccelerator.FAILED ->
            "已自动切换 GPU 4K 细节精修（${state.smartSrProfile.label}）"
        else -> {
            val resPart = if (srTel.inputWidth > 0 && srTel.outputWidth > 0) {
                "${srTel.inputWidth}×${srTel.inputHeight} → ${srTel.outputWidth}×${srTel.outputHeight}"
            } else {
                state.smartSrProfile.label
            }
            val msPart = if (srTel.inferenceMs > 0f) " ${srTel.inferenceMs.roundToInt().coerceAtLeast(1)}ms" else ""
            "${srTel.accelerator.modelLabel} 运行中 · ${srTel.accelerator.displayName}$msPart · $resPart（0% NPU）"
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(
                if (state.superResolutionMode.isEnabled) AppColors.brandBlue.copy(alpha = 0.09f) else AppColors.surfaceControl,
            )
            .border(
                width = if (state.superResolutionMode.isEnabled) 1.5.dp else 1.dp,
                color = if (state.superResolutionMode.isEnabled) AppColors.brandBlue else AppColors.divider,
                shape = RoundedCornerShape(16.dp),
            )
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AdvancedSwitchRow(
            title = "智能 4K 超分（GPU 神经网络）",
            description = runtimeStatus,
            checked = state.superResolutionMode.isEnabled,
            onCheckedChange = { enabled ->
                controller.setSuperResolutionMode(
                    if (enabled) SuperResolutionMode.SMART else SuperResolutionMode.OFF,
                )
            },
        )
    }

    Text(
        "开启后将从左向右扫屏对比生效，同时自适应影院实拍与动漫片源，无需手动选择子模式。",
        color = AppColors.textTertiary,
        fontSize = 12.sp,
        lineHeight = 18.sp,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FormatSections(
    controller: PlayerController,
    close: () -> Unit,
) {
    val state by controller.state.collectAsStateWithLifecycle()

    Text("2D / 原生 3D 平面", color = AppColors.textSecondary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        listOf(
            VideoFormat.AUTO,
            VideoFormat.MONO_2D,
            VideoFormat.SBS_3D,
            VideoFormat.TB_3D,
            VideoFormat.MV_HEVC_3D,
        ).filterNot { it == VideoFormat.MV_HEVC_3D && state.plan?.isDemo == true }.forEach { format ->
            FormatChip(format, state.format == format) {
                controller.setFormat(format)
                close()
            }
        }
    }

    Text("VR 180° / 360°（进入沉浸影院）", color = AppColors.textSecondary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        listOf(
            VideoFormat.VR180_2D,
            VideoFormat.VR180_3D,
            VideoFormat.VR180_3D_TB,
            VideoFormat.VR360_2D,
            VideoFormat.VR360_3D,
            VideoFormat.VR360_3D_TB,
        ).forEach { format ->
            FormatChip(format, state.format == format) {
                controller.setFormat(format)
                close()
            }
        }
    }

    Text(
        "用于指定片源自身的 3D 封装或 VR 全景投影。实时 2D→3D 可在播放栏的「AI 画质」中开启。",
        color = AppColors.textTertiary,
        fontSize = 12.sp,
        lineHeight = 18.sp,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SettingsSection(
    controller: PlayerController,
    close: () -> Unit,
) {
    val state by controller.state.collectAsStateWithLifecycle()

    // 不需要滑动的选项（按钮 / 开关 / 档位）集中放在上方。
    Text("倍速", color = AppColors.textSecondary, fontSize = 14.sp)
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f).forEach { speed ->
            FormatChip(
                label = if (speed == 1.0f) "1.0x" else "${speed}x",
                selected = state.speed == speed,
            ) { controller.setSpeed(speed) }
        }
    }

    AdvancedSwitchRow(
        title = "自动跳过片头",
        checked = state.autoSkip,
        onCheckedChange = { controller.setAutoSkip(it) },
    )

    Text("高级设置", color = AppColors.textPrimary, fontWeight = FontWeight.Bold, fontSize = 16.sp)
    if (state.vrHudPosition != VrHudPosition.Home) {
        FormatChip("复位 VR 播放栏位置", selected = false) { controller.resetVrHudPosition() }
    }
    Text("解码方式", color = AppColors.textSecondary, fontSize = 13.sp)
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        DecoderOption(
            title = "硬解码",
            description = "效率高、功耗低，推荐",
            selected = state.decoderMode == DecoderMode.HARDWARE,
            modifier = Modifier.weight(1f),
        ) { controller.setDecoderMode(DecoderMode.HARDWARE) }
        DecoderOption(
            title = "软解码",
            description = "SDR H.264 兼容；HDR/DV 自动硬件直通",
            selected = state.decoderMode == DecoderMode.SOFTWARE,
            modifier = Modifier.weight(1f),
        ) { controller.setDecoderMode(DecoderMode.SOFTWARE) }
    }
    if (state.decoderMode == DecoderMode.SOFTWARE) {
        Text(
            "HDR / 杜比视界片源会自动改用硬件直通，避免 NAS 转码压暗亮部。",
            color = AppColors.textTertiary,
            fontSize = 12.sp,
            lineHeight = 17.sp,
        )
    }

    Text("HDR / 色彩 / 音频", color = AppColors.textPrimary, fontWeight = FontWeight.Bold, fontSize = 16.sp)
    AdvancedSwitchRow(
        title = "空间音频（PICO 空间声场）",
        description = "默认关闭以保持原版立体声下混音量；开启后 5.1 / 7.1 走 PICO 空间声场并补偿音量，切换会短暂重开音轨",
        checked = state.spatialAudio,
        onCheckedChange = { controller.setSpatialAudio(it) },
    )
    AdvancedSwitchRow(
        title = "HDR 暗场细节",
        description = "提亮 HDR 暗部，保留黑位与高光",
        checked = state.hdrDarkDetail,
        onCheckedChange = { controller.setHdrDarkDetail(it) },
    )
    AdvancedSwitchRow(
        title = "HDR / 广色域输出",
        description = "根据片源和设备自动选择 HDR 或 P3。关闭后映射到 SDR，仍优先使用 10 位输出",
        checked = state.wideOutput,
        onCheckedChange = { controller.setWideOutput(it) },
    )
    AdvancedSwitchRow(
        title = "高色深防色带",
        description = "根据实际输出位深调节蓝噪声，减少暗部和渐变中的色带",
        checked = state.highBitDepth,
        onCheckedChange = { controller.setHighBitDepth(it) },
    )
    Text("高光裁切", color = AppColors.textSecondary, fontSize = 13.sp)
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        listOf("关闭", "弱", "中", "强").forEachIndexed { index, label ->
            FormatChip(
                label = label,
                selected = state.highNitsClip == index,
            ) { controller.setHighNitsClip(index) }
        }
        FormatChip(
            label = "重置色彩",
            selected = false,
        ) { controller.resetColorAdjustments() }
    }
    AdvancedSwitchRow(
        title = "杜比视界直通",
        description = "开启后优先使用系统杜比解码器，按实际解码结果匹配色域。关闭后优先播放兼容的 HDR 基础层",
        checked = state.dolbyVision,
        onCheckedChange = { controller.setDolbyVision(it) },
    )
    AdvancedSwitchRow(
        title = "显示视频详细信息",
        checked = state.showVideoDetails,
        onCheckedChange = { controller.setShowVideoDetails(it) },
    )
    if (state.showVideoDetails) {
        VideoDetails(state, controller)
    }
    AdvancedSwitchRow(
        title = "网盘 / STRM 走 NAS 代理",
        description = "关闭时优先 302 直连；直连转圈或内网 STRM 不可达时开启",
        checked = state.useNasLocal,
        onCheckedChange = { controller.setUseNasLocal(it) },
    )

    PlaybackCacheSection(controller)

    // 需要滑动调整的项目统一放在下方。
    Text("滑动调节", color = AppColors.textPrimary, fontWeight = FontWeight.Bold, fontSize = 16.sp)
    Text("0.5 为中性；HDR 亮度只影响 HDR/杜比视界片源。", color = AppColors.textTertiary, fontSize = 12.sp, lineHeight = 17.sp)

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("画面亮度", color = AppColors.textSecondary, fontSize = 14.sp)
        Text("${(state.brightness * 100).roundToInt()}%", color = AppColors.brandBlue, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    }
    PrecisionSlider(
        value = state.brightness,
        valueRange = 0.25f..1.60f,
        onValueChange = { controller.setBrightness(it) },
        modifier = Modifier.fillMaxWidth(),
    )

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("音量", color = AppColors.textSecondary, fontSize = 14.sp)
        Text("${(state.volume * 100).roundToInt()}%", color = AppColors.brandBlue, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    }
    PrecisionSlider(
        value = state.volume,
        valueRange = 0f..1f,
        onValueChange = { controller.setVolume(it) },
        modifier = Modifier.fillMaxWidth(),
    )

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("HDR 亮度", color = AppColors.textSecondary, fontSize = 13.sp)
        Text("${(state.hdrBrightness * 100).roundToInt()}%", color = AppColors.brandBlue, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    }
    PrecisionSlider(
        value = state.hdrBrightness,
        valueRange = 0f..1f,
        onValueChange = { controller.setHdrBrightness(it) },
        modifier = Modifier.fillMaxWidth(),
    )

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("色彩增强", color = AppColors.textSecondary, fontSize = 13.sp)
        Text("${(state.colorVivid * 100).roundToInt()}%", color = AppColors.brandBlue, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    }
    PrecisionSlider(
        value = state.colorVivid,
        valueRange = 0f..1f,
        onValueChange = { controller.setColorVivid(it) },
        modifier = Modifier.fillMaxWidth(),
    )

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("饱和度", color = AppColors.textSecondary, fontSize = 13.sp)
        Text("${(state.videoSaturation * 100).roundToInt()}%", color = AppColors.brandBlue, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    }
    PrecisionSlider(
        value = state.videoSaturation,
        valueRange = 0f..1f,
        onValueChange = { controller.setVideoSaturation(it) },
        modifier = Modifier.fillMaxWidth(),
    )

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("对比度", color = AppColors.textSecondary, fontSize = 13.sp)
        Text("${(state.videoContrast * 100).roundToInt()}%", color = AppColors.brandBlue, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    }
    PrecisionSlider(
        value = state.videoContrast,
        valueRange = 0f..1f,
        onValueChange = { controller.setVideoContrast(it) },
        modifier = Modifier.fillMaxWidth(),
    )

    SubtitleAdjustments(state.subtitleSettings, controller)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlaybackCacheSection(controller: PlayerController, showTitle: Boolean = true) {
    val state by controller.state.collectAsStateWithLifecycle()
    val cacheStats by controller.playbackCacheStats.collectAsStateWithLifecycle()
    var confirmClear by remember { mutableStateOf(false) }
    var clearedNotice by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (showTitle) {
            Text("播放缓存", color = AppColors.textPrimary, fontWeight = FontWeight.Bold, fontSize = 16.sp)
        }
        AdvancedSwitchRow(
            title = "启用播放缓存",
            description = "播放时提前缓存后续视频内容，减少缓冲等待。",
            checked = state.playbackCacheEnabled,
            onCheckedChange = {
                clearedNotice = false
                controller.setPlaybackCacheEnabled(it)
            },
        )
        Text("缓存容量上限", color = AppColors.textSecondary, fontSize = 13.sp)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ConfigStore.PLAYBACK_CACHE_CAPACITY_OPTIONS_GB.forEach { gb ->
                FormatChip(
                    label = "$gb GB",
                    selected = state.playbackCacheCapacityGb == gb,
                ) {
                    controller.setPlaybackCacheCapacityGb(gb)
                }
            }
        }
        val usedLabel = if (cacheStats.usedBytes > 0L) {
            formatFileSize(cacheStats.usedBytes)
        } else {
            "0 B"
        }
        Text(
            text = "已使用 $usedLabel / ${state.playbackCacheCapacityGb} GB",
            color = AppColors.textSecondary,
            fontSize = 12.sp,
            lineHeight = 17.sp,
            style = TextStyle(fontFeatureSettings = "tnum"),
        )
        Text("播放缓存位置", color = AppColors.textSecondary, fontSize = 13.sp)
        Text(
            text = controller.playbackCacheLocation(),
            color = AppColors.textTertiary,
            fontSize = 12.sp,
            lineHeight = 17.sp,
        )
        if (!confirmClear) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FormatChip(label = "清除播放缓存", selected = false) {
                    confirmClear = true
                    clearedNotice = false
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(AppColors.surfaceControl)
                    .border(1.dp, AppColors.divider, RoundedCornerShape(16.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "清除播放缓存后，再次播放视频时需要重新加载。确定要清除全部播放缓存吗？",
                    color = AppColors.textSecondary,
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FormatChip(label = "取消", selected = false) { confirmClear = false }
                    FormatChip(label = "确定清除", selected = true) {
                        confirmClear = false
                        clearedNotice = true
                        controller.clearPlaybackCache()
                    }
                }
            }
        }
        if (clearedNotice) {
            Text(
                text = "播放缓存已清除",
                color = AppColors.brandBlue,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

@Composable
private fun DecoderOption(
    title: String,
    description: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(14.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(
                if (selected) {
                    AppColors.brandBlue.copy(alpha = 0.12f)
                } else {
                    AppColors.surfaceElevated
                },
            )
            .border(
                width = if (selected) 1.5.dp else 1.dp,
                color = if (selected) {
                    AppColors.brandBlue
                } else {
                    AppColors.textTertiary.copy(alpha = 0.25f)
                },
                shape = shape,
            )
            .spatialHoverEffect()
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = title,
            color = if (selected) AppColors.brandBlue else AppColors.textPrimary,
            fontWeight = FontWeight.Bold,
            fontSize = 15.sp,
        )
        Text(
            text = description,
            color = AppColors.textTertiary,
            fontSize = 12.sp,
            lineHeight = 16.sp,
        )
    }
}

@Composable
private fun VideoDetails(state: PlayerUiState, controller: PlayerController) {
    val plan = state.plan ?: return
    val track = plan.videoTracks.getOrNull(plan.sourceIndex) ?: return
    val tel by controller.depthTelemetry.collectAsStateWithLifecycle()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(AppColors.surfaceControl)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            "当前视频信息",
            color = AppColors.textPrimary,
            fontWeight = FontWeight.SemiBold,
            fontSize = 13.sp,
        )
        DetailLine(
            "分辨率",
            listOf(
                "${track.width}x${track.height}",
                track.resolutionType,
            ).filter { it.isNotBlank() }.joinToString(" · "),
        )
        DetailLine(
            "编码",
            listOf(
                track.codecName.uppercase(),
                track.profile,
                track.bitDepth.takeIf { it > 0 }?.let { "${it}bit" }.orEmpty(),
            ).filter { it.isNotBlank() }.joinToString(" · "),
        )
        DetailLine(
            "色彩源",
            listOf(
                track.colorRangeType,
                track.colorTransfer,
                track.colorPrimaries,
            ).filter { it.isNotBlank() }.joinToString(" · "),
        )
        if (state.colorPipelineLabel.isNotBlank()) {
            DetailLine("色彩管线", state.colorPipelineLabel)
        }
        DetailLine(
            "杜比视界",
            if (track.dvProfile > 0) "Profile ${track.dvProfile}" else "无",
        )
        DetailLine(
            "3D 强度",
            if (state.ai2dTo3dActive) {
                "${state.stereo3DLevel.label} (${tel.accelerator.displayName}" +
                    if (tel.inferenceMs > 0f) " ${tel.inferenceMs.roundToInt()}ms)" else ")"
            } else {
                state.effectiveFormat().label
            },
        )
        if (state.superResolutionAvailable) {
            val srTel by controller.srTelemetry.collectAsStateWithLifecycle()
            DetailLine(
                "画质超分",
                if (state.superResolutionMode.isEnabled) {
                    if (srTel.accelerator != SrAccelerator.UNINITIALIZED && srTel.accelerator != SrAccelerator.LOADING) {
                        val msPart = if (srTel.inferenceMs > 0f) " ${srTel.inferenceMs.roundToInt().coerceAtLeast(1)}ms" else ""
                        "${srTel.accelerator.modelLabel} (${srTel.accelerator.displayName}$msPart)"
                    } else {
                        "智能开启 (${state.smartSrProfile.label})"
                    }
                } else {
                    "关闭"
                },
            )
        }
        DetailLine(
            "传输",
            when {
                plan.isTranscoding -> "兼容转码 (${plan.transcodeResolution.ifBlank { "HLS" }})"
                plan.target.isCloudDirect && plan.target.cloudType == CloudStorageInfo.TYPE_STRM ->
                    if (plan.target.isHlsStream) "STRM 直连 (HLS)" else "STRM 直连"
                plan.target.isCloudDirect ->
                    if (plan.target.isHlsStream) "云盘直连 (HLS)" else "云盘直连"
                plan.target.cloudType == CloudStorageInfo.TYPE_STRM -> "STRM · NAS 代理"
                plan.target.cloudType > 0 -> "云盘 · NAS 代理"
                else -> "原画直出（无损）"
            },
        )
    }
}

@Composable
private fun DetailLine(label: String, value: String) {
    Text(
        text = "$label：${value.ifBlank { "--" }}",
        color = AppColors.textSecondary,
        fontSize = 13.sp,
        lineHeight = 18.sp,
    )
}

@Composable
private fun AdvancedSwitchRow(
    title: String,
    description: String? = null,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                color = AppColors.textPrimary,
                fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp,
            )
            if (!description.isNullOrBlank()) {
                Text(
                    text = description,
                    color = AppColors.textTertiary,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.semantics { contentDescription = title },
        )
    }
}

@Composable
internal fun SubtitleAdjustments(settings: SubtitleSettings, controller: PlayerController) {
    val delaySteps = settings.delayMs / SubtitleSettings.STEP_MS
    val limit = SubtitleSettings.MAX_DELAY_MS / SubtitleSettings.STEP_MS
    val seconds = "${abs(delaySteps) / 10}.${abs(delaySteps) % 10}"
    val delayLabel = when {
        delaySteps < 0 -> "−$seconds 秒 · 提前"
        delaySteps > 0 -> "+$seconds 秒 · 延后"
        else -> "0.0 秒 · 同步"
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("字幕调节", color = AppColors.textPrimary, fontWeight = FontWeight.Bold, fontSize = 16.sp)
            FormatChip("恢复默认", selected = false) { controller.setSubtitleSettings(SubtitleSettings()) }
        }
        SubtitleAdjustmentRow(
            label = "字幕字号",
            valueLabel = "${settings.fontSizePercent}%",
            value = settings.fontSizePercent,
            range = SubtitleSettings.MIN_FONT_SIZE..SubtitleSettings.MAX_FONT_SIZE,
            step = SubtitleSettings.FONT_SIZE_STEP,
            less = "缩小",
            more = "放大",
        ) { controller.setSubtitleSettings(settings.copy(fontSizePercent = it)) }
        SubtitleAdjustmentRow(
            label = "字幕高度",
            valueLabel = when (settings.heightPercent) {
                0 -> "底部"
                100 -> "顶部"
                else -> "${settings.heightPercent}%"
            },
            value = settings.heightPercent,
            range = 0..100,
            less = "下移",
            more = "上移",
        ) { controller.setSubtitleSettings(settings.copy(heightPercent = it)) }
        SubtitleAdjustmentRow(
            label = "字幕延时",
            valueLabel = delayLabel,
            value = delaySteps,
            range = -limit..limit,
            less = "−0.1 秒",
            more = "+0.1 秒",
        ) { controller.setSubtitleSettings(settings.copy(delayMs = it * SubtitleSettings.STEP_MS)) }
    }
}

@Composable
private fun SubtitleAdjustmentRow(
    label: String,
    valueLabel: String,
    value: Int,
    range: IntRange,
    less: String,
    more: String,
    step: Int = 1,
    onChange: (Int) -> Unit,
) {
    val sliderRange = range.first.toFloat()..range.last.toFloat()
    fun snap(target: Float) = ((target / step).roundToInt() * step).coerceIn(range)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = AppColors.textSecondary, fontSize = 14.sp)
        Text(
            valueLabel,
            color = AppColors.brandBlue,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            style = TextStyle(fontFeatureSettings = "tnum"),
        )
    }
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FormatChip(less, selected = false) { onChange((value - step).coerceIn(range)) }
        PrecisionSlider(
            value = value.toFloat(),
            valueRange = sliderRange,
            onValueChange = { onChange(snap(it)) },
            modifier = Modifier.weight(1f).semantics {
                contentDescription = label
                stateDescription = valueLabel
                progressBarRangeInfo = ProgressBarRangeInfo(
                    value.toFloat(), sliderRange, (range.last - range.first) / step - 1,
                )
                setProgress { target ->
                    val next = snap(target)
                    if (next != value) onChange(next)
                    next != value
                }
            },
        )
        FormatChip(more, selected = false) { onChange((value + step).coerceIn(range)) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SubtitleSection(
    controller: PlayerController,
    close: () -> Unit,
) {
    val state by controller.state.collectAsStateWithLifecycle()
    val subtitlesEnabled = !state.subtitlesDisabled && !state.selectedSubtitleGuid.isNullOrBlank()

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
        Text(
            if (state.audioTracks.size > 1) {
                "切换配音或音轨语言（转码播放会自动重新起播并保留进度）。"
            } else {
                "当前媒体仅有 1 条音轨。"
            },
            color = AppColors.textTertiary,
            fontSize = 13.sp,
            lineHeight = 18.sp,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            state.audioTracks.forEach { track ->
                FormatChip(
                    label = formatAudioTrackLabel(track),
                    selected = state.selectedAudioGuid == track.guid || state.audioTracks.size == 1,
                ) {
                    if (state.audioTracks.size > 1) {
                        controller.selectAudio(track)
                        close()
                    }
                }
            }
        }
    }

    Spacer(Modifier.height(6.dp))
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
        Text(
            "外挂与内嵌文本字幕可即时切换，不会打断当前 4K 原画播放。",
            color = AppColors.textTertiary,
            fontSize = 13.sp,
            lineHeight = 18.sp,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            state.subtitleTracks.forEach { track ->
                val label = listOfNotNull(
                    track.title.takeIf { it.isNotBlank() },
                    track.format.uppercase().takeIf { it.isNotBlank() },
                    if (track.isExternal) "外挂" else "内嵌",
                ).joinToString(" · ")
                FormatChip(
                    label = label.ifBlank { "字幕" },
                    selected = subtitlesEnabled && state.selectedSubtitleGuid == track.guid,
                ) {
                    controller.selectSubtitle(track)
                    close()
                }
            }
        }
    }

    Spacer(Modifier.height(10.dp))
    SubtitleAdjustments(state.subtitleSettings, controller)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("字幕 3D 距离", color = AppColors.textSecondary, fontSize = 13.sp)
        Text(
            "${(state.subtitle3DDistance * 100).roundToInt()}%",
            color = AppColors.brandBlue,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
    PrecisionSlider(
        value = state.subtitle3DDistance,
        valueRange = 0f..1f,
        onValueChange = { controller.setSubtitle3DDistance(it) },
        modifier = Modifier.fillMaxWidth(),
    )
    Text(
        "0% 贴屏幕，50% 舒适前浮，100% 最近。PGS 和文本字幕共用。",
        color = AppColors.textTertiary,
        fontSize = 12.sp,
        lineHeight = 17.sp,
    )
}

internal fun formatAudioTrackLabel(track: com.qiaokes.fntv.spatial.domain.model.AudioTrack): String {
    val label = listOfNotNull(
        track.title.takeIf { it.isNotBlank() },
        track.codecName.uppercase().takeIf { it.isNotBlank() },
        track.channels.takeIf { it > 0 }?.let { "${it}ch" },
        if (track.isDefault) "默认" else null,
    ).joinToString(" · ")
    return label.ifBlank { "音轨" }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EpisodeSection(
    controller: PlayerController,
    close: () -> Unit,
) {
    val state by controller.state.collectAsStateWithLifecycle()
    val plan = state.plan
    if (plan == null || plan.episodes.isEmpty()) {
        Text("当前媒体没有剧集列表", color = AppColors.textTertiary, fontSize = 14.sp)
        return
    }
    Text(
        text = "共 ${plan.episodes.size} 集 · 当前第 ${plan.currentIndex + 1} 集",
        color = AppColors.textSecondary,
        fontSize = 13.sp,
    )
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        plan.episodes.forEachIndexed { index, episode ->
            val label = if (episode.episodeNumber > 0) {
                "第 ${episode.episodeNumber} 集"
            } else {
                episode.title
            }
            FormatChip(
                label = label,
                selected = index == plan.currentIndex,
            ) {
                controller.selectEpisode(index)
                close()
            }
        }
    }
}

@Composable
private fun QualitySection(
    controller: PlayerController,
    close: () -> Unit,
) {
    val state by controller.state.collectAsStateWithLifecycle()
    val plan = state.plan
    val options = plan?.qualityOptions.orEmpty()
    if (plan == null || options.isEmpty()) {
        Text("暂无可选画质", color = AppColors.textTertiary, fontSize = 14.sp)
        return
    }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        options.forEach { option ->
            val selected = option.id == plan.selectedQualityId
            val rowShape = RoundedCornerShape(14.dp)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(rowShape)
                    .background(
                        if (selected) AppColors.brandBlue.copy(alpha = 0.14f) else AppColors.surfaceElevated,
                    )
                    .border(
                        width = if (selected) 1.5.dp else 1.dp,
                        color = if (selected) AppColors.brandBlue else AppColors.divider,
                        shape = rowShape,
                    )
                    .spatialHoverEffect()
                    .clickable {
                        controller.selectQuality(option)
                        close()
                    }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = option.label,
                        color = if (selected) AppColors.brandBlue else AppColors.textPrimary,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
                        fontSize = 15.sp,
                    )
                    if (option.detail.isNotBlank()) {
                        Text(
                            text = option.detail,
                            color = AppColors.textTertiary,
                            fontSize = 12.sp,
                        )
                    }
                }
                if (selected) {
                    Text(
                        text = "当前",
                        color = AppColors.brandBlue,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
    Text(
        text = if (options.size == 1) {
            "当前媒体仅提供原画直出（默认最高画质）。"
        } else {
            "默认采用最高画质原画直出；网络波动时可手动切换至其他清晰度。"
        },
        color = AppColors.textTertiary,
        fontSize = 12.sp,
        lineHeight = 17.sp,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SourceSection(
    controller: PlayerController,
    close: () -> Unit,
) {
    val state by controller.state.collectAsStateWithLifecycle()
    val plan = state.plan
    if (plan == null || (plan.sourceOptions.isEmpty() && plan.videoTracks.isEmpty())) {
        Text("没有可切换的版本", color = AppColors.textTertiary, fontSize = 14.sp)
        return
    }
    val options = plan.sourceOptions
    if (options.isNotEmpty()) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            options.forEach { option ->
                FormatChip(
                    label = option.label,
                    selected = option.index == plan.sourceIndex,
                ) {
                    controller.selectSource(option.index)
                    close()
                }
            }
        }
        val current = options.firstOrNull { it.index == plan.sourceIndex } ?: options.firstOrNull()
        if (current != null) {
            val location = current.filePath.ifBlank { current.fileName }
            val sizeText = formatFileSize(current.fileSize)
            if (location.isNotBlank() || sizeText.isNotBlank()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(AppColors.surfaceControl)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (location.isNotBlank()) {
                        Text(
                            text = "文件：$location",
                            color = AppColors.textSecondary,
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                        )
                    }
                    if (sizeText.isNotBlank()) {
                        Text(
                            text = "大小：$sizeText",
                            color = AppColors.textTertiary,
                            fontSize = 12.sp,
                        )
                    }
                }
            }
        }
        return
    }
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        plan.videoTracks.forEachIndexed { index, track ->
            val label = listOf(
                track.resolutionType.ifBlank { "${track.width}x${track.height}" },
                track.codecName.uppercase(),
            ).filter { it.isNotBlank() }.joinToString(" · ")
            FormatChip(
                label = label.ifBlank { "版本 ${index + 1}" },
                selected = index == plan.sourceIndex,
            ) {
                controller.selectSource(index)
                close()
            }
        }
    }
}

@Composable
private fun FormatChip(format: VideoFormat, selected: Boolean, onClick: () -> Unit) {
    FormatChip(label = format.label, selected = selected, onClick = onClick)
}

@Composable
private fun FormatChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        size = ButtonDefaults.Regular,
        colors = ButtonDefaults.buttonColors(
            containerColor = if (selected) AppColors.brandBlue else AppColors.surfaceElevated,
            contentColor = if (selected) Color.White else AppColors.textPrimary,
        ),
    ) {
        Text(label, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

private fun VideoFormat.shortLabel(): String = when (this) {
    VideoFormat.AUTO -> "自动"
    VideoFormat.MONO_2D -> "2D"
    VideoFormat.SBS_3D -> "左右 3D"
    VideoFormat.TB_3D -> "上下 3D"
    VideoFormat.MV_HEVC_3D -> "MV 3D"
    VideoFormat.VR180_2D -> "180°"
    VideoFormat.VR180_3D -> "180° 3D"
    VideoFormat.VR180_3D_TB -> "180° 3D"
    VideoFormat.VR360_2D -> "360°"
    VideoFormat.VR360_3D -> "360° 3D"
    VideoFormat.VR360_3D_TB -> "360° 3D"
}
