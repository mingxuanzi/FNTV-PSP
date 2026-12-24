package com.qiaokes.fntv.spatial.ui.player

import android.os.SystemClock
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.pico.spatial.core.ecs.AccessibilityComponent
import com.pico.spatial.core.ecs.AnchorComponent
import com.pico.spatial.core.ecs.AttachmentPanelComponent
import com.pico.spatial.core.ecs.CollisionComponent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.HoverEffectComponent
import com.pico.spatial.core.ecs.InteractableComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.VideoComponent
import com.pico.spatial.core.ecs.VideoPlayerComponent
import com.pico.spatial.core.ecs.anchor.AnchorTarget
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.PhysicsMaterialResource
import com.pico.spatial.core.ecs.resource.ShapeResource
import com.pico.spatial.core.ecs.resource.SurfaceRenderTexture
import com.pico.spatial.core.ecs.simulation.CollisionResponseMode
import com.pico.spatial.core.ecs.video.DisplayMode
import com.pico.spatial.core.ecs.video.VideoDimensionMode
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.content.SpatialView
import com.pico.spatial.ui.foundation.content.panelSize
import com.pico.spatial.ui.foundation.content.setAccessibilityActions
import com.pico.spatial.ui.foundation.gesture.SpatialDragValue
import com.pico.spatial.ui.foundation.gesture.TargetEntity
import com.pico.spatial.ui.foundation.gesture.detectSpatialDragGesture
import com.pico.spatial.ui.foundation.gesture.detectSpatialPointerEvent
import com.pico.spatial.ui.foundation.gesture.detectSpatialTapGesture
import com.pico.spatial.ui.platform.LengthUnit
import com.pico.spatial.ui.platform.LocalPhysicalLengthConverter
import com.pico.spatial.ui.platform.LocalSpatialContainerRecenterManager
import com.pico.spatial.ui.platform.SpatialContainerRecenterListener
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import com.qiaokes.fntv.spatial.domain.model.ImmersiveEnvironment
import com.qiaokes.fntv.spatial.domain.model.StageAnchorPose
import com.qiaokes.fntv.spatial.domain.model.StereoMode
import com.qiaokes.fntv.spatial.domain.model.VrHudPosition
import com.qiaokes.fntv.spatial.ui.player.components.StageLoading
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

const val PLAYER_STAGE_ID = "FNTVPlayerStage"

private const val TAG = "FntvVrStage"

// Closing a Stage disposes the Stage composition, so a remembered coroutine
// scope would be cancelled before the main window can be brought forward.
private val stageCloseScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

// The Stage origin is aligned to the user's feet; PICO's SpatialVideo sample
// uses 1.65m as the eye height.
private const val STAGE_EYE_HEIGHT = VrHudPosition.EYE_HEIGHT
private const val ANCHOR_COLLIDER_Z_OFFSET = 0.006f
// Just in front of the backing panel. Keep the grip collider foremost.
private const val TIMELINE_Z_OFFSET = 0.0018f
private const val ANCHOR_COLLIDER_DEPTH = 0.024f
private val HUD_WIDTH_DP = 960.dp
private val HUD_HEIGHT_DP = 260.dp
private val DEFAULT_ANCHOR_BOUNDS = AnchorBounds(
    normCenterX = 0.388f,
    normCenterY = 0.338f,
    normWidth = 48f / 960f,
    normHeight = 48f / 260f,
)
private val DEFAULT_LOCK_BOUNDS = AnchorBounds(
    normCenterX = 0.45f,
    normCenterY = 0.338f,
    normWidth = 48f / 960f,
    normHeight = 48f / 260f,
)

private data class StageReanchorRequest(
    val id: Int,
    val reason: String,
    val settleMs: Long,
    val maxWaitMs: Long,
    val allowEarlyConverge: Boolean = false,
)

private fun Entity.placeFacingViewer(
    position: VrHudPosition,
    eye: VrHudPosition = VrHudPosition(0f, STAGE_EYE_HEIGHT, 0f),
) = placeAt(computeVrHudPose(position, eye))

private fun Entity.placeAt(pose: VrHudPose, position: VrHudPosition = pose.position) {
    val transform = components[TransformComponent::class.java]
        ?: TransformComponent().also { components.set(it) }
    transform.setPosition(Vector3(position.x, position.y, position.z))
    transform.setQuaternion(Quat(pose.qx, pose.qy, pose.qz, pose.qw))
}

// A full-space host can have a separate composition from the Activity window.
@Composable
private fun stageModelOwner(): ViewModelStoreOwner {
    LocalViewModelStoreOwner.current?.let { return it }
    val owner = remember {
        object : ViewModelStoreOwner {
            override val viewModelStore = ViewModelStore()
        }
    }
    DisposableEffect(owner) { onDispose { owner.viewModelStore.clear() } }
    return owner
}

@Composable
fun PlayerStageScreen() {
    val model: PlayerStageViewModel = viewModel(
        viewModelStoreOwner = stageModelOwner(),
        factory = PlayerStageViewModel.Factory,
    )
    val controller = model.controller
    val state by model.state.collectAsStateWithLifecycle()
    val navigator = LocalSpatialNavigator.current
    val activity = LocalActivity.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val handoff = remember { CinemaHandoff() }
    var mainWindowMinimized by remember { mutableStateOf(false) }
    var minimizeRetrySignal by remember { mutableStateOf(0) }
    val mainWindowRestored = remember { booleanArrayOf(false) }
    if (LocalOnBackPressedDispatcherOwner.current != null) {
        BackHandler { handoff.requestExit() }
    }
    val stageAttachElapsedMs = remember { android.os.SystemClock.elapsedRealtime() }
    var resumeStageOnForeground by remember { mutableStateOf(false) }
    var reanchorOnResumeSignal by remember { mutableStateOf(0) }
    DisposableEffect(lifecycleOwner, model) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    // Minimizing FNTVMainWindow on Stage entry can emit a transient
                    // ON_PAUSE on the shared Activity lifecycle; do not pause the
                    // newly opened Stage during that container handoff window.
                    if (!handoff.exiting && controller.state.value.shouldUseStage &&
                        android.os.SystemClock.elapsedRealtime() - stageAttachElapsedMs >= 1_200L
                    ) {
                        val active = controller.state.value
                        val wasActive = active.playing || active.autoPlayPending
                        resumeStageOnForeground = wasActive
                        if (wasActive) {
                            model.onEvent(PlayerStageEvent.Paused)
                        }
                    }
                }
                Lifecycle.Event.ON_RESUME -> {
                    if (resumeStageOnForeground) {
                        resumeStageOnForeground = false
                        controller.resume()
                    }
                    if (!handoff.exiting && !mainWindowMinimized) {
                        minimizeRetrySignal++
                    }
                    if (!handoff.exiting &&
                        android.os.SystemClock.elapsedRealtime() - stageAttachElapsedMs >= 1_200L
                    ) {
                        reanchorOnResumeSignal++
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(navigator, handoff.exiting, minimizeRetrySignal) {
        if (handoff.exiting || mainWindowMinimized) return@LaunchedEffect
        val ok = ensureMainWindowMinimized(
            maxAttempts = 75,
            retryDelayMs = 40L,
            isExiting = { handoff.exiting },
            minimize = { navigator.minimizeWindowContainer("FNTVMainWindow") },
        )
        if (ok) {
            mainWindowMinimized = true
            Log.i(TAG, "Minimized FNTVMainWindow while Stage is active")
        } else if (!handoff.exiting) {
            Log.w(TAG, "FNTVMainWindow did not minimize within retry window")
        }
    }

    DisposableEffect(activity) {
        activity?.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            activity?.window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    LaunchedEffect(state.shouldUseStage, state.plan != null) {
        if (state.plan != null && !state.shouldUseStage) handoff.requestExit()
    }

    LaunchedEffect(handoff.exiting) {
        if (!handoff.exiting) return@LaunchedEffect
        // Keep the last video surface, subtitles and room alive until both eyes
        // are covered. Repeated Back/Exit events share this one close operation.
        val toWindow = controller.state.value.let { it.plan != null && !it.shouldUseStage }
        if (!toWindow) controller.pause()
        Log.i(TAG, "Cinema exit fade started toWindow=$toWindow")
        withTimeoutOrNull(800L) {
            handoff.curtain?.fade(reveal = false)
            withFrameNanos { }
        }
        Log.i(TAG, "Cinema exit covered")
        stageCloseScope.launch {
            // restoreWindowContainer requires Full Space to still be active;
            // restore while the exit curtain covers both eyes, before closing the Stage.
            mainWindowRestored[0] = runCatching {
                navigator.restoreWindowContainer("FNTVMainWindow")
            }.getOrDefault(false)
            runCatching { navigator.closeStage() }
            if (!toWindow) model.onEvent(PlayerStageEvent.Close)
            delay(150)
            // Closing a Full Space Stage leaves the app's task in the
            // background on PICO OS. restoreWindowContainer only un-minimizes
            // the container; it does not bring the task forward, so the user
            // would land on the home environment with no FeiNiu window.
            val launchIntent = activity
                ?.packageManager
                ?.getLaunchIntentForPackage(activity.packageName)
            if (launchIntent != null) {
                launchIntent.addFlags(
                    android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                        android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP,
                )
                runCatching { activity.startActivity(launchIntent) }
            }
        }
    }

    DisposableEffect(model) {
        model.onEvent(PlayerStageEvent.Attached)
        onDispose {
            model.onEvent(PlayerStageEvent.Detached)
            // Always restore, even when the window was already minimized before
            // this Stage opened. Tracking "did we minimize it" left the browse
            // window hidden after the second Stage entry, which looked like an
            // empty home screen after exit.
            if (!mainWindowRestored[0]) {
                runCatching { navigator.restoreWindowContainer("FNTVMainWindow") }
            }
        }
    }

    val hasBackend = controller.stereoEngine != null || controller.player != null
    if ((state.plan != null && hasBackend) || handoff.keepRoomWhileLoading(state)) {
        PlayerScene(state, controller, handoff, reanchorOnResumeSignal, mainWindowMinimized)
    } else if (!handoff.exiting) {
        StageLoading(state.error, handoff::requestExit)
    }
}

@Composable
private fun PlayerScene(
    state: PlayerUiState,
    controller: PlayerController,
    handoff: CinemaHandoff,
    reanchorOnResumeSignal: Int,
    mainWindowMinimized: Boolean,
) {
    val plan = state.plan
    val player = controller.player.takeIf { plan != null }
    val stereoEngine = controller.stereoEngine.takeIf { plan != null }

    val context = LocalContext.current
    val density = LocalDensity.current
    val converter = LocalPhysicalLengthConverter.current
    val latestController by rememberUpdatedState(controller)

    val curtain = remember { CinemaCurtain.create(handoff.revealed) }
    DisposableEffect(curtain) {
        handoff.curtain = curtain
        onDispose {
            handoff.curtain = null
            curtain?.dispose()
        }
    }
    val stageOriginEntity = remember { Entity().apply { components.set(TransformComponent()) } }
    val videoEntity = remember { Entity() }
    val cinemaRig = remember {
        ImmersiveCinemaRig(initialEnvBrightness = state.immersiveEnvBrightness).also {
            it.attachVideoEntity(videoEntity)
        }
    }
    DisposableEffect(controller, videoEntity) {
        controller.setSpatialAudioEntity(videoEntity)
        onDispose { controller.clearSpatialAudioEntity(videoEntity) }
    }
    var stageAnchor by remember { mutableStateOf(StageAnchorPose.Default) }
    var firstAnchorSettled by remember { mutableStateOf(false) }
    var stageOriginAttached by remember { mutableStateOf(false) }
    var reanchorRequest by remember {
        mutableStateOf(
            StageReanchorRequest(0, "entry", settleMs = 450L, maxWaitMs = 900L, allowEarlyConverge = true),
        )
    }
    val latestStageAnchor by rememberUpdatedState(stageAnchor)
    fun requestReanchor(
        reason: String,
        settleMs: Long,
        maxWaitMs: Long,
        allowEarlyConverge: Boolean = false,
    ) {
        reanchorRequest = StageReanchorRequest(
            id = reanchorRequest.id + 1,
            reason = reason,
            settleMs = settleMs,
            maxWaitMs = maxWaitMs,
            allowEarlyConverge = allowEarlyConverge,
        )
    }
    val recenterManager = LocalSpatialContainerRecenterManager.current
    val latestRecenterCallback by rememberUpdatedState {
        requestReanchor("system-recenter", settleMs = 950L, maxWaitMs = 1_400L)
    }
    DisposableEffect(recenterManager) {
        val listener = object : SpatialContainerRecenterListener {
            override fun onRecenter() {
                latestRecenterCallback()
            }
        }
        recenterManager.register(listener)
        onDispose { recenterManager.unregister(listener) }
    }
    LaunchedEffect(reanchorOnResumeSignal) {
        if (reanchorOnResumeSignal > 0) {
            requestReanchor("warm-resume", settleMs = 950L, maxWaitMs = 1_400L)
        }
    }
    val hudEntity = remember { Entity() }
    val hudAnchorColliderEntity = remember { Entity() }
    val lockOrbEntity = remember { Entity() }
    val lockOrbRig = remember { StageLockOrbFactory.create(lockOrbEntity) }
    val tapCatcherEntity = remember { Entity() }
    val subtitleEntity = remember { Entity() }
    var hudPanelEntityRef by remember { mutableStateOf<Entity?>(null) }
    var environmentPanelEntityRef by remember { mutableStateOf<Entity?>(null) }
    var timelinePanelEntityRef by remember { mutableStateOf<Entity?>(null) }
    var timelineBounds by remember { mutableStateOf<AnchorBounds?>(null) }
    var timelineScrubbing by remember { mutableStateOf(false) }
    var anchorPanelEntityRef by remember { mutableStateOf<Entity?>(null) }
    var hudVisible by remember { mutableStateOf(!state.locked) }
    var hudInteraction by remember { mutableStateOf(0) }
    var anchorDragging by remember { mutableStateOf(false) }
    var lockOrbVisible by remember { mutableStateOf(state.locked) }
    var lockOrbInteraction by remember { mutableStateOf(0) }
    var lockOrbDragging by remember { mutableStateOf(false) }
    var anchorBounds by remember { mutableStateOf(DEFAULT_ANCHOR_BOUNDS) }
    var lockBounds by remember { mutableStateOf(DEFAULT_LOCK_BOUNDS) }
    val hudDrag = remember {
        VrHudDrag(
            initial = stageAnchor.canonicalToStage(state.vrHudPosition),
            initialEye = stageAnchor.eyePosition,
        )
    }
    val metresPerPixel = converter.dpToLength(with(density) { 1f.toDp() }, LengthUnit.Meters)
    var lockOrbPosition by remember { mutableStateOf(stageAnchor.canonicalToStage(state.vrHudPosition)) }
    val lockOrbDragDistancePx = remember { floatArrayOf(0f) }
    val lastOverlayHideAtMs = remember { longArrayOf(0L) }
    val lastOverlayWakeAtMs = remember { longArrayOf(0L) }
    val lastLockEnteredAtMs = remember { longArrayOf(0L) }
    val latestLocked by rememberUpdatedState(state.locked)
    val latestHudVisible by rememberUpdatedState(hudVisible)
    val latestLockOrbVisible by rememberUpdatedState(lockOrbVisible)
    val hudSize = panelSize(HUD_WIDTH_DP, HUD_HEIGHT_DP)
    val timelineSize = panelSize(HUD_WIDTH_DP - HudHorizontalPadding * 2, PlaybackTimelineHeight)
    val anchorSize = panelSize(52.dp, 52.dp)
    val hudWidthM = converter.dpToLength(HUD_WIDTH_DP, LengthUnit.Meters)
    val hudHeightM = converter.dpToLength(HUD_HEIGHT_DP, LengthUnit.Meters)
    val unlockTapSlopPx = with(density) { 14.dp.toPx() }
    // Leave space for two languages wrapping to four lines at the largest size.
    val subtitleSize = panelSize(1080.dp, 340.dp)
    val hasSubtitle = state.subtitleText.isNotBlank() || state.subtitleBitmap != null
    // The dome has no frame edges. Move the panel through the central field of view,
    // keeping it above the default HUD at its lowest setting.
    val subtitleY = STAGE_EYE_HEIGHT + (state.subtitleSettings.heightFraction - 0.5f) * 0.64f
    val isVr = plan != null && state.effectiveFormat().isImmersive && !state.ai2dTo3dActive
    // Don't flash a hidden toolbar on a fast local change. A slow server
    // still exposes the loading title and Exit on the existing HUD.
    LaunchedEffect(plan == null) {
        if (plan == null) {
            delay(350L)
            hudVisible = true
        }
    }
    val hudShown = hudVisible && !state.locked
    val showEnvironment = hudShown && state.panel == PlayerPanel.ENVIRONMENT && environmentPanelEntityRef != null
    val lockOrbShown = state.locked && lockOrbVisible
    val anchorColliderActive = hudShown && state.panel == PlayerPanel.CONTROLS
    val hudStatus = when (state.panel) {
        PlayerPanel.CONTROLS -> if (state.playing) "正在播放" else "已暂停"
        PlayerPanel.ENVIRONMENT -> "沉浸式环境"
        PlayerPanel.SETTINGS -> "画面与播放设置"
        PlayerPanel.AI -> "AI 画质"
        PlayerPanel.EPISODES -> "选集"
        PlayerPanel.SUBTITLES -> "字幕设置"
        PlayerPanel.SOURCES -> "选择版本"
        PlayerPanel.QUALITY -> "视频质量"
    }
    val timelineStatus = when {
        timelineScrubbing -> "正在定位"
        state.plan == null -> "正在准备"
        state.playing -> "正在播放"
        else -> "已暂停"
    }
    val anchorStatus = if (anchorDragging) "正在拖动" else "按住拖动播放栏"
    val subtitleStatus = when {
        state.subtitleBitmap != null -> "图像字幕"
        hasSubtitle -> "文字字幕"
        else -> "无字幕"
    }

    fun alignAnchorInput() {
        if (anchorDragging) return
        val pose = hudDrag.inputPose
        val centre = pose.localPoint(
            anchorBounds.normCenterX * hudWidthM,
            anchorBounds.normCenterY * hudHeightM,
            ANCHOR_COLLIDER_Z_OFFSET,
        )
        hudAnchorColliderEntity.placeAt(pose, centre)
    }

    fun endAnchorDrag(source: AnchorSource? = null) {
        if (!hudDrag.end(source)) return
        anchorDragging = false
        alignAnchorInput()
        latestController.setVrHudPosition(latestStageAnchor.stageToCanonical(hudDrag.position))
        hudInteraction++
    }

    fun hideHud() {
        if (hudVisible) {
            lastOverlayHideAtMs[0] = SystemClock.elapsedRealtime()
        }
        hudVisible = false
        endAnchorDrag()
    }

    fun hideLockOrb() {
        if (lockOrbVisible) {
            lastOverlayHideAtMs[0] = SystemClock.elapsedRealtime()
        }
        lockOrbVisible = false
        lockOrbDragging = false
        lockOrbRig.setDraggingVisual(false)
    }

    fun setLockOrbPosition(position: VrHudPosition) {
        lockOrbPosition = position
        lockOrbEntity.placeFacingViewer(position, latestStageAnchor.eyePosition)
    }

    fun spawnLockOrb() {
        // Start at the actual lock button, including the bar's new depth.
        setLockOrbPosition(
            computeVrHudPose(hudDrag.position, latestStageAnchor.eyePosition).localPoint(
                lockBounds.normCenterX * hudWidthM,
                lockBounds.normCenterY * hudHeightM,
                0.02f,
            ),
        )
    }

    fun enterLockedModeWithOrb() {
        spawnLockOrb()
        lockOrbRig.setDraggingVisual(false)
        lockOrbDragging = false
        lastLockEnteredAtMs[0] = SystemClock.elapsedRealtime()
        lockOrbVisible = true
        lockOrbInteraction++
        hideHud()
        latestController.setLocked(true)
        Log.i(TAG, "stage entered locked mode, lock orb spawned at $lockOrbPosition")
    }

    fun unlockFromLockOrb(source: String) {
        if (!latestLocked) return
        if (SystemClock.elapsedRealtime() - lastLockEnteredAtMs[0] < 250L) return
        Log.i(TAG, "stage unlock from 3D glass orb source=$source")
        lockOrbDragging = false
        lockOrbRig.setDraggingVisual(false)
        lockOrbVisible = false
        latestController.setLocked(false)
        hudVisible = true
        hudInteraction++
    }

    fun wakeOverlayOnTap(source: String) {
        if (SystemClock.elapsedRealtime() - lastOverlayHideAtMs[0] < 180L) return
        if (latestLocked) {
            if (!latestLockOrbVisible) {
                Log.i(TAG, "stage wake 3D lock orb source=$source")
                lockOrbVisible = true
                lockOrbInteraction++
            }
            return
        }
        if (!latestHudVisible) {
            lastOverlayWakeAtMs[0] = SystemClock.elapsedRealtime()
            Log.i(TAG, "stage wake HUD source=$source")
            hudVisible = true
            hudInteraction++
        }
    }

    fun applyAnchorCollider(bounds: AnchorBounds) {
        val boxW = (bounds.normWidth * hudWidthM * 1.45f).coerceAtLeast(0.07f)
        val boxH = (bounds.normHeight * hudHeightM * 1.45f).coerceAtLeast(0.07f)
        alignAnchorInput()
        hudAnchorColliderEntity.components.set(
            CollisionComponent(
                collisionShape = listOf(
                    ShapeResource.createBox(Vector3(boxW, boxH, ANCHOR_COLLIDER_DEPTH)),
                ),
                physicsMaterial = PhysicsMaterialResource(),
                collisionResponseMode = CollisionResponseMode.TRIGGER_LITE,
            ),
        )
    }

    class InteractionTargetCache(
        var initialized: Boolean = false,
        var shown: Boolean = false,
        var orbShown: Boolean = false,
        var anchorActive: Boolean = false,
        var hudPanel: Entity? = null,
        var environmentPanel: Entity? = null,
        var showEnvironment: Boolean = false,
        var anchorPanel: Entity? = null,
        var subtitleShown: Boolean? = null,
        var subtitlePanel: Entity? = null,
        var lastHudStatus: String? = null,
        var lastAnchorStatus: String? = null,
        var lastSubtitleStatus: String? = null,
    )
    val targetCache = remember { InteractionTargetCache() }

    fun syncInteractionTargets(shown: Boolean, orbShown: Boolean, anchorActive: Boolean) {
        val hudPanel = hudPanelEntityRef
        val environmentPanel = environmentPanelEntityRef
        val anchorPanel = anchorPanelEntityRef
        if (targetCache.initialized &&
            targetCache.shown == shown &&
            targetCache.orbShown == orbShown &&
            targetCache.anchorActive == anchorActive &&
            targetCache.environmentPanel === environmentPanel &&
            targetCache.showEnvironment == showEnvironment &&
            targetCache.hudPanel === hudPanel &&
            targetCache.anchorPanel === anchorPanel
        ) {
            return
        }
        targetCache.initialized = true
        targetCache.shown = shown
        targetCache.orbShown = orbShown
        targetCache.anchorActive = anchorActive
        targetCache.environmentPanel = environmentPanel
        targetCache.showEnvironment = showEnvironment
        targetCache.hudPanel = hudPanel
        targetCache.anchorPanel = anchorPanel

        if (hudEntity.selfEnabled != shown) hudEntity.enabled = shown
        val showHud = shown && !showEnvironment
        hudPanel?.let { if (it.selfEnabled != showHud) it.enabled = showHud }
        environmentPanel?.let { if (it.selfEnabled != showEnvironment) it.enabled = showEnvironment }
        if (hudAnchorColliderEntity.selfEnabled != anchorActive) hudAnchorColliderEntity.enabled = anchorActive
        anchorPanel?.let { if (it.selfEnabled != anchorActive) it.enabled = anchorActive }
        if (anchorActive) {
            if (!hudAnchorColliderEntity.components.has(InteractableComponent::class.java)) {
                hudAnchorColliderEntity.components.set(InteractableComponent())
            }
            if (!hudAnchorColliderEntity.components.has(HoverEffectComponent::class.java)) {
                hudAnchorColliderEntity.components.set(HoverEffectComponent())
            }
        } else {
            hudAnchorColliderEntity.components.remove(HoverEffectComponent::class.java)
            hudAnchorColliderEntity.components.remove(InteractableComponent::class.java)
        }

        lockOrbRig.setVisible(orbShown)
        if (orbShown) {
            if (!lockOrbEntity.components.has(InteractableComponent::class.java)) {
                lockOrbEntity.components.set(InteractableComponent())
            }
            if (!lockOrbEntity.components.has(HoverEffectComponent::class.java)) {
                lockOrbEntity.components.set(HoverEffectComponent())
            }
        } else {
            lockOrbEntity.components.remove(HoverEffectComponent::class.java)
            lockOrbEntity.components.remove(InteractableComponent::class.java)
        }

        // The distant shell loses the hit test to the video controls and grip.
        // Keep it out of the way of settings, the room picker and the lock orb.
        val tapCatcherActive = !orbShown && (!shown || anchorActive)
        if (tapCatcherEntity.selfEnabled != tapCatcherActive) tapCatcherEntity.enabled = tapCatcherActive
        if (tapCatcherActive) {
            if (!tapCatcherEntity.components.has(InteractableComponent::class.java)) {
                tapCatcherEntity.components.set(InteractableComponent())
            }
        } else {
            tapCatcherEntity.components.remove(InteractableComponent::class.java)
        }
    }

    fun beginAnchorDrag(source: AnchorSource) {
        if (latestLocked || !latestHudVisible || !hudDrag.begin(source)) return
        anchorDragging = true
        hudInteraction++
    }

    fun moveAnchor(source: AnchorSource, value: SpatialDragValue) {
        if (latestLocked || !anchorDragging) return
        val delta = value.dragAmount
        if (hudDrag.move(source, delta.x, delta.y, delta.z, metresPerPixel)) {
            hudEntity.placeFacingViewer(hudDrag.position, latestStageAnchor.eyePosition)
        }
    }

    val isDirectVr = stereoEngine?.directSurfaceMode == true
    val surface = remember(
        isDirectVr, state.videoWidth, state.videoHeight, state.ai2dTo3dActive, state.superResolutionMode,
    ) { state.stageSurface(isDirectVr) }
    val (surfaceW, surfaceH) = surface
    val effectiveFormat = state.effectiveFormat()
    // Stereo2D3DRenderer already composites mono & AI-3D subtitles directly onto the video surface;
    // keep the separate Stage subtitle AttachmentPanel only for VR180/360, native SBS/OU, and MV-HEVC.
    val showsStageSubtitlePanel = (stereoEngine == null || isDirectVr || effectiveFormat.stereo != StereoMode.MONO) &&
        hasSubtitle
    val dimensionMode = if (state.ai2dTo3dActive) {
        VideoDimensionMode.SIDE_BY_SIDE
    } else {
        effectiveFormat.toDimensionMode()
    }
    val stereoDisplay = state.ai2dTo3dActive || effectiveFormat.stereo != StereoMode.MONO

    // Hold the active environment & seat steady while a newly chosen environment's GLB streams in,
    // then swap room + screen mesh + seat pose together on a single Main-thread frame with zero jump.
    val sceneEntryMs = remember { android.os.SystemClock.elapsedRealtime() }
    var firstRoomSettled by remember { mutableStateOf(false) }
    var activeCinemaEnv by remember { mutableStateOf(state.immersiveEnvironment) }
    var activeCinemaSeat by remember { mutableStateOf(state.currentImmersiveSeat) }
    val latestState by rememberUpdatedState(state)
    val latestTargetSeat by rememberUpdatedState(state.currentImmersiveSeat)
    val latestBrightness by rememberUpdatedState(state.brightness)
    val latestLightIntensity by rememberUpdatedState(state.screenLightIntensity)
    val meshState = remember(state, activeCinemaEnv) {
        if (state.immersiveEnvironment == activeCinemaEnv) state else state.copy(immersiveEnvironment = activeCinemaEnv)
    }

    fun meshKeyFor(targetState: PlayerUiState, env: ImmersiveEnvironment): String {
        val aspectKey = (targetState.eyeAspect() * 1000f).roundToInt()
        return "${targetState.backendGeneration}:${targetState.effectiveFormat().name}:" +
            "${targetState.vrProjection.name}:${targetState.vrFov}:${targetState.vrScreenDistance}:" +
            "${targetState.screenScale}:$aspectKey:${targetState.ai2dTo3dActive}:${env.id}"
    }

    fun syncVideoAndRoomPose(
        env: ImmersiveEnvironment = activeCinemaEnv,
        seat: com.qiaokes.fntv.spatial.domain.model.ImmersiveSeat = activeCinemaSeat,
        anchor: StageAnchorPose = latestStageAnchor,
    ) {
        if (!isVr) {
            cinemaRig.applyPose(
                environment = env,
                seat = seat,
                videoEntity = videoEntity,
                anchor = anchor,
            )
        } else {
            cinemaRig.resetPoseForVr(
                videoEntity = videoEntity,
                anchor = anchor,
            )
        }
    }

    var lastAppliedMeshKey by remember { mutableStateOf("") }
    val currentMeshKey = meshKeyFor(meshState, activeCinemaEnv)

    fun hotSwapVideoMeshIfNeeded(
        targetState: PlayerUiState,
        targetKey: String,
        prepared: MeshResource? = null,
    ): Boolean {
        if (targetKey == lastAppliedMeshKey) return false
        val video = videoEntity.components[VideoComponent::class.java]
        val legacy = if (video == null) videoEntity.components[VideoPlayerComponent::class.java] else null
        if (video == null && legacy == null) return false
        val newMesh = prepared ?: buildVideoMesh(targetState)
        try {
            if (video != null) video.setMesh(newMesh) else checkNotNull(legacy).setMesh(newMesh)
        } catch (error: Throwable) {
            // The caller owns prepared meshes up to the successful bind.
            if (prepared == null) runCatching { newMesh.close() }
            throw error
        }
        lastAppliedMeshKey = targetKey
        return true
    }

    DisposableEffect(
        state.ai2dTo3dActive,
        state.backendGeneration,
        player,
        stereoEngine,
        plan?.itemGuid,
        isVr,
        dimensionMode,
        stereoDisplay,
        surface.surfaceKeyW,
        surface.surfaceKeyH,
    ) {
        if (plan == null) {
            // Release only the old display components. SpatialView still owns the
            // room, light probe, seat layouts and HUD while the next item resolves.
            videoEntity.components.remove(VideoComponent::class.java)
            videoEntity.components.remove(VideoPlayerComponent::class.java)
            lastAppliedMeshKey = ""
            return@DisposableEffect onDispose { }
        }
        handoff.showingCinema = !isVr
        val spec = buildVideoSpec(meshState)
        lastAppliedMeshKey = currentMeshKey
        syncVideoAndRoomPose()
        var ownedSrt: SurfaceRenderTexture? = null
        var ownedSurface: android.view.Surface? = null

        if (stereoEngine != null) {
            Log.i(
                TAG,
                "Stage bind VideoComponent directVr=$isDirectVr surface=${surfaceW}x${surfaceH} " +
                    "format=$effectiveFormat proj=${state.vrProjection} fov=${state.vrFov} dim=$dimensionMode",
            )
            val srt = SurfaceRenderTexture(surfaceW, surfaceH, 3)
            srt.toGlobal()
            ownedSrt = srt
            spec.material.bindSurfaceRenderTexture(srt)
            val outSurface = if (srt.valid) srt.acquireSurface() else null
            ownedSurface = outSurface
            if (outSurface != null) {
                stereoEngine.bindOutputSurface(outSurface, surfaceW, surfaceH, allowTenBit = true)
            }
            val component = VideoComponent(spec.mesh, spec.material)
            videoEntity.components.remove(VideoPlayerComponent::class.java)
            videoEntity.components.set(component)
            // Leave VR spheres on DisplayMode.NONE (default) so VideoDimensionMode
            // provides the stereo split, matching PICO's official SpatialVideo sample.
            if (!isVr) {
                component.setDisplayMode(if (spec.stereo) DisplayMode.STEREO else DisplayMode.MONO)
            }
        } else if (player != null) {
            val component = VideoPlayerComponent(player, spec.mesh, spec.material)
            videoEntity.components.remove(VideoComponent::class.java)
            videoEntity.components.set(component)
            if (!isVr) {
                component.setDisplayMode(if (spec.stereo) DisplayMode.STEREO else DisplayMode.MONO)
            }
        }

        onDispose {
            if (ownedSurface != null) {
                stereoEngine?.unbindOutputSurface(ownedSurface)
                runCatching { ownedSurface.release() }
            }
            runCatching { ownedSrt?.close() }
        }
    }

    // Hot-swap only the mesh when FOV, distance, projection, or eye aspect ratio
    // changes so the bound video surface and playback never interrupt.
    LaunchedEffect(currentMeshKey) {
        if (plan == null) return@LaunchedEffect
        if (hotSwapVideoMeshIfNeeded(meshState, currentMeshKey)) {
            Log.i(
                TAG,
                "Stage hot-swapped mesh format=$effectiveFormat env=${activeCinemaEnv.id} " +
                    "proj=${state.vrProjection} fov=${state.vrFov} dist=${state.vrScreenDistance}",
            )
        }
    }

    // Load / swap the 3D immersive cinema architecture asynchronously, then commit
    // room model + screen mesh + seat pose together on ONE single Main-thread frame.
    LaunchedEffect(isVr, state.immersiveEnvironment, handoff.exiting) {
        if (handoff.exiting) return@LaunchedEffect
        val active = !isVr
        cinemaRig.setVisible(active)
        if (active) {
            // A rapid second selection can cancel the preceding dip mid-frame.
            // Restore the live room while the next assets are being prepared.
            cinemaRig.fadeRoom(reveal = true, curtain = curtain)
            val targetEnv = state.immersiveEnvironment
            if (activeCinemaEnv == targetEnv) {
                activeCinemaSeat = latestTargetSeat
                syncVideoAndRoomPose(targetEnv, latestTargetSeat)
            }
            var pendingMesh: MeshResource? = null
            var pendingKey: String? = null
            try {
                val loaded = cinemaRig.loadEnvironment(targetEnv) {
                    // Allocate the new screen before the light dip. Entity changes
                    // must stay together on Main, after the last possible suspension.
                    val snapshot = latestState.copy(immersiveEnvironment = targetEnv)
                    pendingKey = meshKeyFor(snapshot, targetEnv)
                    if (pendingKey != lastAppliedMeshKey) {
                        withContext(Dispatchers.IO) { pendingMesh = buildVideoMesh(snapshot) }
                    }
                    cinemaRig.setEnvironmentBrightness(latestState.immersiveEnvBrightness)
                    if (handoff.revealed && !handoff.exiting) cinemaRig.fadeRoom(reveal = false, curtain = curtain)
                }
                if (loaded) {
                    val targetSeat = latestTargetSeat
                    val targetState = latestState.copy(immersiveEnvironment = targetEnv)
                    val targetKey = meshKeyFor(targetState, targetEnv)
                    // The aspect may have changed while a new track was being decoded.
                    val compatible = pendingMesh?.takeIf { pendingKey == targetKey }
                    if (hotSwapVideoMeshIfNeeded(targetState, targetKey, compatible) && compatible != null) {
                        pendingMesh = null
                    }
                    cinemaRig.applyPose(targetEnv, targetSeat, videoEntity, latestStageAnchor)
                    activeCinemaEnv = targetEnv
                    activeCinemaSeat = targetSeat
                }
            } finally {
                // Superseded or unbound screen resources have no owning component.
                runCatching { pendingMesh?.close() }
            }
            // Keep a failed GLB from blocking the independent video surface.
            firstRoomSettled = true
            // Also reveal the previous room if a late swap failed.
            cinemaRig.fadeRoom(reveal = true, curtain = curtain)
        } else {
            syncVideoAndRoomPose()
        }
        cinemaRig.releaseRetiredRoom()
    }

    LaunchedEffect(reanchorRequest, stageOriginAttached) {
        if (!stageOriginAttached) return@LaunchedEffect
        val req = reanchorRequest
        Log.i(TAG, "Starting ground anchor calibration id=${req.id} reason=${req.reason}")
        try {
            val result = sampleStageGroundAnchor(
                context = context,
                stageOriginEntity = stageOriginEntity,
                settleWindowMs = req.settleMs,
                maxWaitMs = req.maxWaitMs,
                allowEarlyConverge = req.allowEarlyConverge,
                onPreviewEstimate = { preview ->
                    if (!firstAnchorSettled) {
                        stageAnchor = preview
                    }
                },
            )
            if (result != null) {
                stageAnchor = result.pose
            }
        } finally {
            firstAnchorSettled = true
        }
    }

    LaunchedEffect(
        stereoEngine,
        isVr,
        firstRoomSettled,
        firstAnchorSettled,
        mainWindowMinimized,
        handoff.exiting,
        state.error != null,
    ) {
        if (handoff.exiting) return@LaunchedEffect
        val entering = !handoff.revealed
        if (!entering && stereoEngine?.needsFirstRoom != true) return@LaunchedEffect
        if (!isVr && !firstRoomSettled && state.error == null) {
            // A load finishing normally restarts this effect immediately. Even a
            // stalled GLB must eventually reveal the independent player and Back.
            delay(2_700L)
        }
        if (entering && !firstAnchorSettled && state.error == null) {
            // Wait for the one-shot ground & height anchor (early-converges once stationary).
            return@LaunchedEffect
        }
        if (entering && !mainWindowMinimized && state.error == null) {
            // Hold the entrance curtain briefly until FNTVMainWindow has minimized
            // once Full Space activates, capped from sceneEntryMs so warm entries never stall.
            val remainingMinWaitMs = (sceneEntryMs + 650L - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            if (remainingMinWaitMs > 0L) {
                delay(remainingMinWaitMs)
            }
        }
        if (stereoEngine != null && state.error == null) {
            // A new UHD decoder can attach to an already revealed room. Let the
            // first frame reach its full-size surface before starting the clock.
            if (!entering && !isVr && !state.locked) {
                hudVisible = true
                hudInteraction++
            }
            withTimeoutOrNull(900L) { stereoEngine.awaitFirstOutput() }
        }
        if (entering && state.error == null) {
            // During a cold wake the Stage can tick well before the compositor
            // consumes it. Skip this floor once Full Space is confirmed via minimize.
            if (!isVr && !mainWindowMinimized &&
                sceneEntryMs - android.os.Process.getStartElapsedRealtime() < 4_000L
            ) {
                delay((sceneEntryMs + 1_100L - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
            }
        }
        if (entering) {
            Log.i(TAG, "Cinema entrance fade started")
            stereoEngine?.onFirstRoomReady()
            curtain?.fade(reveal = true)
            handoff.revealed = true
            Log.i(TAG, "Cinema entrance revealed")
        } else {
            stereoEngine?.onFirstRoomReady()
        }
        if (!handoff.exiting && latestState.shouldUseStage) controller.finishCinemaTransfer()
    }

    // Instant zero-latency viewing seat teleport within the active immersive environment
    // (single-matrix rootEntity transform write; screen stays rigidly locked to frame).
    LaunchedEffect(isVr, state.immersiveEnvironment, state.immersiveSeatId, activeCinemaEnv) {
        if (!isVr && state.immersiveEnvironment == activeCinemaEnv) {
            val nextSeat = state.currentImmersiveSeat
            activeCinemaSeat = nextSeat
            cinemaRig.applyPose(activeCinemaEnv, nextSeat, videoEntity, latestStageAnchor)
        }
    }

    // Re-anchor room/IBL or VR dome immediately when one-shot ground/head-height calibration settles.
    LaunchedEffect(stageAnchor, isVr, activeCinemaEnv, activeCinemaSeat) {
        syncVideoAndRoomPose(activeCinemaEnv, activeCinemaSeat, stageAnchor)
    }

    // Instant zero-latency environment ambient brightness dimming (zero GPU overhead).
    LaunchedEffect(state.immersiveEnvBrightness) {
        cinemaRig.setEnvironmentBrightness(state.immersiveEnvBrightness)
    }

    // Real-time screen-light bounce onto the 3D theater surfaces (~20 Hz, delta-skipped JNI).
    LaunchedEffect(isVr, activeCinemaEnv, stereoEngine, plan == null) {
        if (isVr || plan == null) return@LaunchedEffect
        val fallbackNeutral = stereoEngine == null
        while (true) {
            cinemaRig.updateScreenBounce(
                sample = controller.ambientLight.value,
                environment = activeCinemaEnv,
                brightness = latestBrightness,
                intensityScale = latestLightIntensity,
                fallbackNeutral = fallbackNeutral,
                aspect = latestState.eyeAspect(),
            )
            delay(50L)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            handoff.showingCinema = false
            runCatching { videoEntity.destroy() }
            cinemaRig.dispose()
            runCatching { stageOriginEntity.destroy() }
            hudAnchorColliderEntity.destroy()
            lockOrbRig.dispose()
            hudEntity.destroy()
            tapCatcherEntity.destroy()
            subtitleEntity.destroy()
        }
    }

    LaunchedEffect(state.locked) {
        if (state.locked) {
            hideHud()
        } else {
            lockOrbVisible = false
            lockOrbDragging = false
            lockOrbRig.setDraggingVisual(false)
        }
    }

    LaunchedEffect(showsStageSubtitlePanel) {
        subtitleEntity.enabled = showsStageSubtitlePanel
    }

    LaunchedEffect(hudVisible, state.locked, anchorDragging, timelineScrubbing, hudInteraction, state.playing, state.panel) {
        if (hudVisible &&
            !state.locked &&
            !anchorDragging &&
            !timelineScrubbing &&
            state.playing &&
            state.panel == PlayerPanel.CONTROLS
        ) {
            delay(5000)
            hideHud()
        }
    }

    LaunchedEffect(state.locked, lockOrbVisible, lockOrbDragging, lockOrbInteraction) {
        if (state.locked && lockOrbVisible && !lockOrbDragging) {
            delay(5000)
            hideLockOrb()
        }
    }

    LaunchedEffect(Unit) {
        PlayerInputBus.taps.collect {
            wakeOverlayOnTap("inputBus")
        }
    }

    LaunchedEffect(hudShown, lockOrbShown, anchorColliderActive, showEnvironment) {
        syncInteractionTargets(
            shown = hudShown,
            orbShown = lockOrbShown,
            anchorActive = anchorColliderActive,
        )
    }

    // Only a layout change moves the row. The HUD parent supplies the pose
    // during an anchor drag, and transport ticks never re-enter these effects.
    LaunchedEffect(timelinePanelEntityRef, timelineBounds, hudWidthM, hudHeightM, anchorColliderActive) {
        val panel = timelinePanelEntityRef ?: return@LaunchedEffect
        val slot = timelineBounds
        if (!anchorColliderActive || slot == null) {
            panel.enabled = false
            return@LaunchedEffect
        }
        val transform = panel.components[TransformComponent::class.java]
            ?: TransformComponent().also { panel.components.set(it) }
        transform.setPosition(
            Vector3(slot.normCenterX * hudWidthM, slot.normCenterY * hudHeightM, TIMELINE_Z_OFFSET),
        )
        if (!panel.selfEnabled) panel.enabled = true
    }

    LaunchedEffect(timelinePanelEntityRef, timelineStatus) {
        timelinePanelEntityRef?.updateAccessibilityValue(timelineStatus)
    }

    LaunchedEffect(anchorBounds, hudWidthM, hudHeightM, anchorDragging) {
        if (!anchorDragging) applyAnchorCollider(anchorBounds)
    }

    LaunchedEffect(state.vrHudPosition, stageAnchor) {
        val stagePos = stageAnchor.canonicalToStage(state.vrHudPosition)
        hudDrag.sync(stagePos, stageAnchor.eyePosition)
        if (!anchorDragging) {
            hudEntity.placeFacingViewer(hudDrag.position, stageAnchor.eyePosition)
            alignAnchorInput()
            if (latestLocked) spawnLockOrb()
        }
    }

    LaunchedEffect(subtitleY, stageAnchor) {
        val subPos = stageAnchor.canonicalToStage(VrHudPosition(0f, subtitleY, -1.40f))
        val half = stageAnchor.yawRad * 0.5f
        subtitleEntity.components[TransformComponent::class.java]?.apply {
            setPosition(Vector3(subPos.x, subPos.y, subPos.z))
            setQuaternion(Quat(0f, sin(half), 0f, cos(half)))
        }
    }

    SpatialView(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(context, hudAnchorColliderEntity) {
                detectSpatialDragGesture(
                    context = context,
                    targetedToEntity = TargetEntity.hit(hudAnchorColliderEntity),
                    onDragStart = { _, _ -> beginAnchorDrag(AnchorSource.COLLIDER) },
                    onDragEnd = { endAnchorDrag(AnchorSource.COLLIDER) },
                    onDragCancel = { endAnchorDrag(AnchorSource.COLLIDER) },
                ) { moveAnchor(AnchorSource.COLLIDER, it) }
            }
            .pointerInput(context, lockOrbEntity) {
                detectSpatialTapGesture(
                    context = context,
                    targetedToEntity = TargetEntity.hit(lockOrbEntity),
                ) { tapValue ->
                    unlockFromLockOrb("orb-tap-${tapValue.interactionKind}")
                }
            }
            .pointerInput(context, lockOrbEntity) {
                detectSpatialDragGesture(
                    context = context,
                    targetedToEntity = TargetEntity.hit(lockOrbEntity),
                    onDragStart = { _, dragValue ->
                        if (!latestLocked || !latestLockOrbVisible) return@detectSpatialDragGesture
                        lockOrbDragDistancePx[0] = 0f
                        lockOrbDragging = true
                        lockOrbRig.setDraggingVisual(true)
                        lockOrbInteraction++
                        Log.i(TAG, "3D lock orb drag start kind=${dragValue.interactionKind}")
                    },
                    onDragEnd = {
                        if (!lockOrbDragging) return@detectSpatialDragGesture
                        val movedPx = lockOrbDragDistancePx[0]
                        lockOrbDragging = false
                        lockOrbRig.setDraggingVisual(false)
                        lockOrbInteraction++
                        if (movedPx < unlockTapSlopPx) {
                            unlockFromLockOrb("orb-short-pinch")
                        } else {
                            Log.i(TAG, "3D lock orb moved to $lockOrbPosition")
                        }
                    },
                    onDragCancel = {
                        lockOrbDragging = false
                        lockOrbRig.setDraggingVisual(false)
                        lockOrbInteraction++
                    },
                ) { dragValue ->
                    if (!latestLocked || !lockOrbDragging) return@detectSpatialDragGesture
                    val stepPx = hypot(dragValue.dragAmount.x, dragValue.dragAmount.y)
                    if (!stepPx.isFinite()) return@detectSpatialDragGesture
                    lockOrbDragDistancePx[0] += stepPx
                    // Ignore tiny sub-slop hand tremor until user genuinely begins dragging.
                    if (lockOrbDragDistancePx[0] >= unlockTapSlopPx * 0.5f) {
                        val dx = dragValue.dragAmount.x * metresPerPixel
                        val dy = -dragValue.dragAmount.y * metresPerPixel
                        setLockOrbPosition(
                            computeVrHudPose(lockOrbPosition, latestStageAnchor.eyePosition).localPoint(dx, dy, 0f),
                        )
                    }
                }
            }
            .pointerInput(context, tapCatcherEntity) {
                detectSpatialPointerEvent(
                    context = context,
                    targetedToEntity = TargetEntity.hit(tapCatcherEntity),
                ) { pointers ->
                    val overlayVisible = if (latestLocked) latestLockOrbVisible else latestHudVisible
                    if (overlayVisible) {
                        false
                    } else if (pointers.any { it.isUpEvent() }) {
                        wakeOverlayOnTap("pointerUp-cube")
                        true
                    } else {
                        false
                    }
                }
            }
            .pointerInput(context) {
                detectSpatialPointerEvent(
                    context = context,
                    targetedToEntity = TargetEntity.any(),
                ) { pointers ->
                    val overlayVisible = if (latestLocked) latestLockOrbVisible else latestHudVisible
                    if (overlayVisible) {
                        false
                    } else if (pointers.any { it.isUpEvent() }) {
                        wakeOverlayOnTap("pointerUp-any")
                        true
                    } else {
                        false
                    }
                }
            }
            .pointerInput(context, tapCatcherEntity) {
                detectSpatialTapGesture(
                    context = context,
                    targetedToEntity = TargetEntity.hit(tapCatcherEntity),
                ) { tapValue ->
                    if (latestHudVisible && !latestLocked) {
                        // Only a completed tap on the backdrop can dismiss the bar.
                        // The Activity bridge also observes DOWN for a wake pinch.
                        if (CinemaHandoff.canDismissControls(
                                latestController.state.value, anchorDragging, timelineScrubbing,
                                SystemClock.elapsedRealtime() - lastOverlayWakeAtMs[0],
                            )
                        ) hideHud()
                    } else {
                        wakeOverlayOnTap("tap-${tapValue.interactionKind}")
                    }
                }
            }
            .pointerInput(context, tapCatcherEntity) {
                detectSpatialDragGesture(
                    context = context,
                    targetedToEntity = TargetEntity.hit(tapCatcherEntity),
                    onDragEnd = { dragValue ->
                        wakeOverlayOnTap("dragEnd-${dragValue.interactionKind}")
                    },
                    onDragCancel = {
                        wakeOverlayOnTap("dragCancel")
                    },
                ) { _ -> }
            },
        attachments = {
            AttachmentPanel(
                id = "player-hud",
                size = hudSize,
                alignment = AttachmentPanelComponent.Alignment.CENTER,
            ) {
                // The entity and its input targets are disabled together. Retain
                // the controls so auto-hide doesn't discard the entire layout on
                // a single display frame. Their telemetry stops while hidden.
                if (!hudShown && state.panel != PlayerPanel.CONTROLS) return@AttachmentPanel
                val controlsVisible = hudShown && !showEnvironment
                val panelState = if (controlsVisible) state else remember(state.plan) {
                    state.copy(panel = PlayerPanel.CONTROLS, subtitleBitmap = null)
                }
                PlayerHud(
                    state = panelState,
                    controller = controller,
                    onExit = handoff::requestExit,
                    onInteraction = { hudInteraction++ },
                    controlsVisible = controlsVisible,
                    isAnchorDragging = anchorDragging,
                    onAnchorBoundsChanged = { bounds ->
                        anchorBounds = bounds
                    },
                    onToggleLock = {
                        if (!state.locked) {
                            enterLockedModeWithOrb()
                        } else {
                            unlockFromLockOrb("hud-toggle")
                        }
                    },
                    onLockBoundsChanged = { bounds ->
                        lockBounds = bounds
                    },
                    onTimelineBoundsChanged = if (timelinePanelEntityRef == null) null else { bounds ->
                        timelineBounds = bounds
                    },
                    onRecenterStage = {
                        requestReanchor("manual-hud", settleMs = 220L, maxWaitMs = 600L, allowEarlyConverge = true)
                        hudInteraction++
                    },
                )
            }
            // Compose the room picker while the room loads. Switching panels now
            // swaps their visibility without laying out both trees in one frame.
            // If the SDK omits the attachment, PlayerHud still serves it inline.
            AttachmentPanel(
                id = "player-environment",
                size = hudSize,
                alignment = AttachmentPanelComponent.Alignment.CENTER,
            ) {
                if (isVr && !showEnvironment) return@AttachmentPanel
                val pickerState = if (showEnvironment) state else remember {
                    PlayerUiState(
                        panel = PlayerPanel.ENVIRONMENT,
                        immersiveEnvironment = state.immersiveEnvironment,
                        immersiveSeatId = state.immersiveSeatId,
                        immersiveEnvBrightness = state.immersiveEnvBrightness,
                        screenLightIntensity = state.screenLightIntensity,
                    )
                }
                PlayerHud(
                    state = pickerState,
                    controller = controller,
                    onInteraction = { hudInteraction++ },
                    controlsVisible = false,
                    onRecenterStage = {
                        requestReanchor("manual-hud", settleMs = 220L, maxWaitMs = 600L, allowEarlyConverge = true)
                        hudInteraction++
                    },
                )
            }
            // A progress tick should only publish the timeline surface, not the
            // entire HUD with all its text, controls and hover targets.
            AttachmentPanel(
                id = "player-timeline",
                size = timelineSize,
                alignment = AttachmentPanelComponent.Alignment.CENTER,
            ) {
                if (timelinePanelEntityRef == null) return@AttachmentPanel
                DisposableEffect(Unit) {
                    onDispose { timelineScrubbing = false }
                }
                PlaybackTimeline(
                    controller,
                    hasPlan = state.plan != null,
                    visible = anchorColliderActive,
                    onScrubbingChanged = { timelineScrubbing = it },
                )
            }
            AttachmentPanel(
                id = "player-hud-anchor",
                size = anchorSize,
                alignment = AttachmentPanelComponent.Alignment.CENTER,
            ) {
                HudAnchorInput(
                    dragging = anchorDragging,
                    onStart = { beginAnchorDrag(AnchorSource.PANEL) },
                    onDrag = { moveAnchor(AnchorSource.PANEL, it) },
                    onEnd = { endAnchorDrag(AnchorSource.PANEL) },
                )
            }
            AttachmentPanel(
                id = "player-subtitle",
                size = subtitleSize,
                alignment = AttachmentPanelComponent.Alignment.CENTER,
            ) {
                // For normal cinema the GPU composites subtitles into the
                // movie. Do not lay out a duplicate invisible bitmap/text panel.
                if (!showsStageSubtitlePanel) return@AttachmentPanel
                val bitmap = state.subtitleBitmap
                val scale = state.subtitleSettings.fontScale
                if (bitmap != null) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Image(
                            bitmap.asImageBitmap(), contentDescription = null,
                            modifier = Modifier.size(1080.dp * scale, 96.dp * scale),
                        )
                    }
                } else {
                    SubtitleOverlay(state.subtitleText, scale)
                }
            }
        },
        initial = { content, attachments ->
            cinemaRig.attachVideoEntity(videoEntity)
            content.addEntity(stageOriginEntity)
            stageOriginAttached = true
            content.addEntity(cinemaRig.rootEntity)
            content.addEntity(cinemaRig.stageIblEntity)
            curtain?.let { content.addEntity(it.entity) }
            syncVideoAndRoomPose()
            controller.setSpatialAudioEntity(videoEntity)
            hudEntity.placeFacingViewer(hudDrag.position, latestStageAnchor.eyePosition)
            val hudPanel = attachments.entity("player-hud")
            if (hudPanel != null) {
                hudPanelEntityRef = hudPanel
                hudEntity.addChild(hudPanel)
                hudPanel.components.set(
                    AccessibilityComponent(label = "空间播放控制栏", value = hudStatus).apply {
                        isAccessibilityElement = true
                    },
                )
                // Button actions belong to the native PlayerHud controls.
                content.setAccessibilityActions(hudPanel, "player.stage.controls") {}
            }
            attachments.entity("player-environment")?.let { panel ->
                panel.enabled = false
                hudEntity.addChild(panel)
                panel.components.set(
                    AccessibilityComponent(label = "沉浸环境", value = "选择影院与座位，调节灯光").apply {
                        isAccessibilityElement = true
                    },
                )
                content.setAccessibilityActions(panel, "player.stage.environment") {}
                environmentPanelEntityRef = panel
            }
            val timelinePanel = attachments.entity("player-timeline")
            if (timelinePanel != null) {
                timelinePanel.enabled = false
                hudEntity.addChild(timelinePanel)
                timelinePanel.components.set(
                    AccessibilityComponent(label = "播放时间轴", value = timelineStatus).apply {
                        isAccessibilityElement = true
                    },
                )
                // The Compose seek bar owns setProgress and its current time.
                content.setAccessibilityActions(timelinePanel, "player.stage.timeline") {}
                timelinePanelEntityRef = timelinePanel
            }
            content.addEntity(hudEntity)
            // A moving parent feeds its inverse motion back into local drag events.
            // Keep the grip in Stage space, independent of the moving visual HUD.
            applyAnchorCollider(anchorBounds)
            val anchorPanel = attachments.entity("player-hud-anchor")
            if (anchorPanel != null) {
                anchorPanelEntityRef = anchorPanel
                hudAnchorColliderEntity.addChild(anchorPanel)
                anchorPanel.components.set(
                    AccessibilityComponent(label = "播放栏锚点", value = anchorStatus).apply {
                        isAccessibilityElement = true
                    },
                )
                // The grip stays fixed while a pinch moves its separate visual HUD.
                content.setAccessibilityActions(anchorPanel, "player.stage.anchor") {}
            }
            content.addEntity(hudAnchorColliderEntity)

            // Top-level 3D Translucent Glass Lock Orb entity (independent of AttachmentPanel)
            // with generous spherical hit volume for easy tap-to-unlock or drag-to-reposition.
            spawnLockOrb()
            lockOrbEntity.components.set(
                CollisionComponent(
                    collisionShape = listOf(
                        ShapeResource.createSphere(StageLockOrbFactory.COLLIDER_RADIUS_M),
                    ),
                    physicsMaterial = PhysicsMaterialResource(),
                    collisionResponseMode = CollisionResponseMode.TRIGGER_LITE,
                ),
            )
            content.addEntity(lockOrbEntity)

            // 6-face closed 360° camera-centered cube guarantees any ray in any
            // direction (hand pinch, eye+pinch, controller trigger, looking up/sideways/back)
            // wakes the HUD when unlocked or ONLY the 3D lock orb when locked.
            tapCatcherEntity.components.set(TransformComponent())
            tapCatcherEntity.components.set(
                AnchorComponent(
                    AnchorTarget.createCameraTarget(),
                    AnchorComponent.TrackingMode.CONTINUOUS,
                ),
            )
            val wallSpan = 24.4f
            val wallThick = 0.08f
            val wallDist = 12.0f
            tapCatcherEntity.components.set(
                CollisionComponent(
                    collisionShape = listOf(
                        ShapeResource.createBox(Vector3(wallSpan, wallSpan, wallThick))
                            .offsetByTranslation(Vector3(0f, 0f, -wallDist)),
                        ShapeResource.createBox(Vector3(wallSpan, wallSpan, wallThick))
                            .offsetByTranslation(Vector3(0f, 0f, wallDist)),
                        ShapeResource.createBox(Vector3(wallThick, wallSpan, wallSpan))
                            .offsetByTranslation(Vector3(-wallDist, 0f, 0f)),
                        ShapeResource.createBox(Vector3(wallThick, wallSpan, wallSpan))
                            .offsetByTranslation(Vector3(wallDist, 0f, 0f)),
                        ShapeResource.createBox(Vector3(wallSpan, wallThick, wallSpan))
                            .offsetByTranslation(Vector3(0f, wallDist, 0f)),
                        ShapeResource.createBox(Vector3(wallSpan, wallThick, wallSpan))
                            .offsetByTranslation(Vector3(0f, -wallDist, 0f)),
                    ),
                    physicsMaterial = PhysicsMaterialResource(),
                    collisionResponseMode = CollisionResponseMode.TRIGGER_LITE,
                ),
            )
            content.addEntity(tapCatcherEntity)
            val subtitlePanel = attachments.entity("player-subtitle")
            if (subtitlePanel != null) {
                val subPos = latestStageAnchor.canonicalToStage(VrHudPosition(0f, subtitleY, -1.40f))
                val half = latestStageAnchor.yawRad * 0.5f
                subtitleEntity.components.set(
                    TransformComponent().apply {
                        setPosition(Vector3(subPos.x, subPos.y, subPos.z))
                        setQuaternion(Quat(0f, sin(half), 0f, cos(half)))
                    },
                )
                subtitleEntity.addChild(subtitlePanel)
                content.addEntity(subtitleEntity)
                subtitlePanel.components.set(
                    AccessibilityComponent(label = "空间字幕", value = subtitleStatus).apply {
                        isAccessibilityElement = true
                    },
                )
                content.setAccessibilityActions(subtitlePanel, "player.stage.subtitles") {}
            }
            syncInteractionTargets(
                shown = hudShown,
                orbShown = lockOrbShown,
                anchorActive = anchorColliderActive,
            )
        },
        update = { _, attachments ->
            val hudPanel = attachments.entity("player-hud")
            if (hudPanel != null && hudPanelEntityRef !== hudPanel) hudPanelEntityRef = hudPanel
            val anchorPanel = attachments.entity("player-hud-anchor")
            if (anchorPanel != null && anchorPanelEntityRef !== anchorPanel) anchorPanelEntityRef = anchorPanel
            val subtitlePanel = attachments.entity("player-subtitle")
            val subtitleReplaced = targetCache.subtitlePanel !== subtitlePanel
            if (subtitleReplaced || targetCache.subtitleShown != showsStageSubtitlePanel) {
                targetCache.subtitlePanel = subtitlePanel
                targetCache.subtitleShown = showsStageSubtitlePanel
                if (subtitleEntity.selfEnabled != showsStageSubtitlePanel) {
                    subtitleEntity.enabled = showsStageSubtitlePanel
                }
                subtitlePanel?.let {
                    if (it.selfEnabled != showsStageSubtitlePanel) it.enabled = showsStageSubtitlePanel
                }
            }
            // A new subtitle cue can invalidate SpatialView.update. Only query
            // native accessibility components if their displayed value changed.
            if (targetCache.hudPanel !== hudPanel || targetCache.lastHudStatus != hudStatus) {
                hudPanel?.updateAccessibilityValue(hudStatus)
                targetCache.lastHudStatus = hudStatus
            }
            if (targetCache.anchorPanel !== anchorPanel || targetCache.lastAnchorStatus != anchorStatus) {
                anchorPanel?.updateAccessibilityValue(anchorStatus)
                targetCache.lastAnchorStatus = anchorStatus
            }
            if (subtitleReplaced || targetCache.lastSubtitleStatus != subtitleStatus) {
                subtitlePanel?.updateAccessibilityValue(subtitleStatus)
                targetCache.lastSubtitleStatus = subtitleStatus
            }
            syncInteractionTargets(
                shown = hudShown,
                orbShown = lockOrbShown,
                anchorActive = anchorColliderActive,
            )
        },
    )
}

private fun Entity.updateAccessibilityValue(status: String) {
    components[AccessibilityComponent::class.java]?.let {
        if (it.value != status) it.value = status
    }
}

@Composable
internal fun SubtitleOverlay(text: String, fontScale: Float) {
    Box(
        Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        if (text.isNotBlank()) {
            Text(
                text = text,
                style = TextStyle(
                    color = Color.White,
                    fontSize = 30.sp * fontScale,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                    lineHeight = 40.sp * fontScale,
                    shadow = Shadow(
                        color = Color.Black.copy(alpha = 0.92f),
                        offset = Offset(0f, 2.5f),
                        blurRadius = 7f,
                    ),
                ),
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 6.dp),
            )
        }
    }
}
