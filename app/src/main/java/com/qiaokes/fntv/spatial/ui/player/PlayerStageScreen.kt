package com.qiaokes.fntv.spatial.ui.player

import android.os.SystemClock
import android.util.Log
import androidx.activity.compose.LocalActivity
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
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import com.qiaokes.fntv.spatial.domain.model.StereoMode
import com.qiaokes.fntv.spatial.domain.model.VrHudPosition
import com.qiaokes.fntv.spatial.ui.player.components.StageLoading
import kotlin.math.hypot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

const val PLAYER_STAGE_ID = "FNTVPlayerStage"

private const val TAG = "FntvVrStage"

// Closing a Stage disposes the Stage composition, so a remembered coroutine
// scope would be cancelled before the main window can be brought forward.
private val stageCloseScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

// The Stage origin is aligned to the user's feet; PICO's SpatialVideo sample
// uses 1.65m as the eye height.
private const val STAGE_EYE_HEIGHT = VrHudPosition.EYE_HEIGHT
private const val ANCHOR_COLLIDER_Z_OFFSET = 0.006f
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

private fun Entity.placeFacingViewer(position: VrHudPosition) = placeAt(computeVrHudPose(position))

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

    val stageAttachElapsedMs = remember { android.os.SystemClock.elapsedRealtime() }
    var resumeStageOnForeground by remember { mutableStateOf(false) }
    DisposableEffect(lifecycleOwner, model) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    // Minimizing FNTVMainWindow on Stage entry can emit a transient
                    // ON_PAUSE on the shared Activity lifecycle; do not pause the
                    // newly opened Stage during that container handoff window.
                    if (android.os.SystemClock.elapsedRealtime() - stageAttachElapsedMs >= 1_200L) {
                        val active = controller.state.value
                        val wasActive = active.playing || active.autoPlayPending
                        resumeStageOnForeground = wasActive
                        if (wasActive) {
                            model.onEvent(PlayerStageEvent.Paused)
                        }
                    }
                }
                Lifecycle.Event.ON_RESUME -> if (resumeStageOnForeground) {
                    resumeStageOnForeground = false
                    controller.resume()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    DisposableEffect(activity) {
        activity?.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            activity?.window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    val closeStage: () -> Unit = {
        model.onEvent(PlayerStageEvent.Close)
        stageCloseScope.launch {
            runCatching { navigator.closeStage() }
            runCatching { navigator.restoreWindowContainer("FNTVMainWindow") }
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
        runCatching {
            navigator.minimizeWindowContainer("FNTVMainWindow")
        }
        onDispose {
            model.onEvent(PlayerStageEvent.Detached)
            // Always restore, even when the window was already minimized before
            // this Stage opened. Tracking "did we minimize it" left the browse
            // window hidden after the second Stage entry, which looked like an
            // empty home screen after exit.
            runCatching { navigator.restoreWindowContainer("FNTVMainWindow") }
        }
    }

    val hasBackend = controller.stereoEngine != null || controller.player != null
    if (state.plan != null && hasBackend) {
        PlayerScene(state, controller, closeStage)
    } else {
        StageLoading(state.error, closeStage)
    }
}

@Composable
private fun PlayerScene(state: PlayerUiState, controller: PlayerController, onClose: () -> Unit) {
    val player = controller.player
    val stereoEngine = controller.stereoEngine
    val plan = state.plan ?: return
    if (stereoEngine == null && player == null) return

    val context = LocalContext.current
    val density = LocalDensity.current
    val converter = LocalPhysicalLengthConverter.current
    val latestController by rememberUpdatedState(controller)

    val videoEntity = remember { Entity() }
    DisposableEffect(controller, videoEntity) {
        controller.setSpatialAudioEntity(videoEntity)
        onDispose { controller.clearSpatialAudioEntity(videoEntity) }
    }
    val hudEntity = remember { Entity() }
    val hudAnchorColliderEntity = remember { Entity() }
    val lockOrbEntity = remember { Entity() }
    val lockOrbRig = remember { StageLockOrbFactory.create(lockOrbEntity) }
    val tapCatcherEntity = remember { Entity() }
    val subtitleEntity = remember { Entity() }
    var hudPanelEntityRef by remember { mutableStateOf<Entity?>(null) }
    var anchorPanelEntityRef by remember { mutableStateOf<Entity?>(null) }
    var hudVisible by remember { mutableStateOf(!state.locked) }
    var hudInteraction by remember { mutableStateOf(0) }
    var anchorDragging by remember { mutableStateOf(false) }
    var lockOrbVisible by remember { mutableStateOf(state.locked) }
    var lockOrbInteraction by remember { mutableStateOf(0) }
    var lockOrbDragging by remember { mutableStateOf(false) }
    var anchorBounds by remember { mutableStateOf(DEFAULT_ANCHOR_BOUNDS) }
    var lockBounds by remember { mutableStateOf(DEFAULT_LOCK_BOUNDS) }
    val hudDrag = remember { VrHudDrag(state.vrHudPosition) }
    val metresPerPixel = converter.dpToLength(with(density) { 1f.toDp() }, LengthUnit.Meters)
    var lockOrbPosition by remember { mutableStateOf(state.vrHudPosition) }
    val lockOrbDragDistancePx = remember { floatArrayOf(0f) }
    val lastOverlayHideAtMs = remember { longArrayOf(0L) }
    val lastLockEnteredAtMs = remember { longArrayOf(0L) }
    val latestLocked by rememberUpdatedState(state.locked)
    val latestHudVisible by rememberUpdatedState(hudVisible)
    val latestLockOrbVisible by rememberUpdatedState(lockOrbVisible)
    val hudSize = panelSize(HUD_WIDTH_DP, HUD_HEIGHT_DP)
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
    val isVr = state.effectiveFormat().isImmersive && !state.ai2dTo3dActive
    val hudShown = hudVisible && !state.locked
    val lockOrbShown = state.locked && lockOrbVisible
    val anchorColliderActive = hudShown && state.panel == PlayerPanel.CONTROLS
    val hudStatus = when (state.panel) {
        PlayerPanel.CONTROLS -> if (state.playing) "正在播放" else "已暂停"
        PlayerPanel.SETTINGS -> "画面与播放设置"
        PlayerPanel.AI -> "AI 画质"
        PlayerPanel.EPISODES -> "选集"
        PlayerPanel.SUBTITLES -> "字幕设置"
        PlayerPanel.SOURCES -> "选择版本"
        PlayerPanel.QUALITY -> "视频质量"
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
        latestController.setVrHudPosition(hudDrag.position)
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
        lockOrbEntity.placeFacingViewer(position)
    }

    fun spawnLockOrb() {
        // Start at the actual lock button, including the bar's new depth.
        setLockOrbPosition(
            computeVrHudPose(hudDrag.position).localPoint(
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

    fun syncInteractionTargets(shown: Boolean, orbShown: Boolean, anchorActive: Boolean) {
        hudEntity.enabled = shown
        hudPanelEntityRef?.enabled = shown
        hudAnchorColliderEntity.enabled = anchorActive
        anchorPanelEntityRef?.enabled = anchorActive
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

        // 360° tap-catcher cube is active whenever BOTH the progress bar and 3D lock orb
        // are hidden: tapping anywhere wakes the HUD if unlocked, or ONLY the 3D lock orb if locked.
        val tapCatcherActive = !shown && !orbShown
        tapCatcherEntity.enabled = tapCatcherActive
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
            hudEntity.placeFacingViewer(hudDrag.position)
        }
    }

    val isDirectVr = stereoEngine?.directSurfaceMode == true
    val surface = remember(
        isDirectVr, state.videoWidth, state.videoHeight, state.ai2dTo3dActive, state.superResolutionMode,
    ) { state.stageSurface(isDirectVr) }
    val (surfaceW, surfaceH) = surface
    val effectiveFormat = state.effectiveFormat()
    val dimensionMode = if (state.ai2dTo3dActive) {
        VideoDimensionMode.SIDE_BY_SIDE
    } else {
        effectiveFormat.toDimensionMode()
    }
    val stereoDisplay = state.ai2dTo3dActive || effectiveFormat.stereo != StereoMode.MONO
    var lastAppliedMeshKey by remember { mutableStateOf("") }
    val currentMeshKey = "${state.backendGeneration}:${effectiveFormat.name}:${state.vrProjection.name}:" +
        "${state.vrFov}:${state.vrScreenDistance}:${state.screenScale}:${state.videoWidth}x${state.videoHeight}:" +
        "${state.ai2dTo3dActive}"

    DisposableEffect(
        state.ai2dTo3dActive,
        state.backendGeneration,
        player,
        stereoEngine,
        plan.itemGuid,
        isVr,
        dimensionMode,
        stereoDisplay,
        surface.surfaceKeyW,
        surface.surfaceKeyH,
    ) {
        val spec = buildVideoSpec(state)
        lastAppliedMeshKey = currentMeshKey
        videoEntity.components.set(
            TransformComponent().apply {
                setPosition(
                    if (isVr) Vector3(0f, STAGE_EYE_HEIGHT, 0f)
                    else Vector3(0f, 0.15f, -3.0f),
                )
            },
        )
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
                stereoEngine.bindOutputSurface(outSurface, surfaceW, surfaceH)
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

    // Hot-swap only the mesh when FOV, distance, projection, aspect, or cinema
    // scale changes so the bound video surface and playback never interrupt.
    LaunchedEffect(currentMeshKey) {
        if (currentMeshKey == lastAppliedMeshKey) return@LaunchedEffect
        val newMesh = buildVideoMesh(state)
        val swapped = videoEntity.components[VideoComponent::class.java]?.let {
            it.setMesh(newMesh)
            true
        } ?: videoEntity.components[VideoPlayerComponent::class.java]?.let {
            it.setMesh(newMesh)
            true
        } ?: false
        if (swapped) {
            lastAppliedMeshKey = currentMeshKey
            Log.i(
                TAG,
                "Stage hot-swapped mesh format=$effectiveFormat proj=${state.vrProjection} " +
                    "fov=${state.vrFov} dist=${state.vrScreenDistance}",
            )
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            videoEntity.destroy()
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

    LaunchedEffect(hasSubtitle) {
        subtitleEntity.enabled = hasSubtitle
    }

    LaunchedEffect(hudVisible, state.locked, anchorDragging, hudInteraction, state.playing, state.panel) {
        if (hudVisible &&
            !state.locked &&
            !anchorDragging &&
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

    LaunchedEffect(hudShown, lockOrbShown, anchorColliderActive) {
        syncInteractionTargets(
            shown = hudShown,
            orbShown = lockOrbShown,
            anchorActive = anchorColliderActive,
        )
    }

    LaunchedEffect(anchorBounds, hudWidthM, hudHeightM, anchorDragging) {
        if (!anchorDragging) applyAnchorCollider(anchorBounds)
    }

    LaunchedEffect(state.vrHudPosition) {
        hudDrag.sync(state.vrHudPosition)
        if (!anchorDragging) {
            hudEntity.placeFacingViewer(hudDrag.position)
            alignAnchorInput()
        }
    }

    LaunchedEffect(subtitleY) {
        subtitleEntity.components[TransformComponent::class.java]?.setPosition(Vector3(0f, subtitleY, -1.40f))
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
                        setLockOrbPosition(computeVrHudPose(lockOrbPosition).localPoint(dx, dy, 0f))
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
                    wakeOverlayOnTap("tap-${tapValue.interactionKind}")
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
                PlayerHud(
                    state = state,
                    controller = controller,
                    onExit = onClose,
                    onInteraction = { hudInteraction++ },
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
            videoEntity.components[TransformComponent::class.java]?.setPosition(
                if (isVr) Vector3(0f, STAGE_EYE_HEIGHT, 0f)
                else Vector3(0f, 0.15f, -3.0f),
            )
            content.addEntity(videoEntity)
            controller.setSpatialAudioEntity(videoEntity)
            hudEntity.placeFacingViewer(hudDrag.position)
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
            val wallSpan = 4.4f
            val wallThick = 0.08f
            val wallDist = 2.0f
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
                subtitleEntity.components.set(
                    TransformComponent().apply {
                        setPosition(Vector3(0f, subtitleY, -1.40f))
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
            if (hudPanel != null) hudPanelEntityRef = hudPanel
            hudPanel?.enabled = hudShown
            val anchorPanel = attachments.entity("player-hud-anchor")
            if (anchorPanel != null) anchorPanelEntityRef = anchorPanel
            val subtitlePanel = attachments.entity("player-subtitle")
            subtitlePanel?.enabled = hasSubtitle
            hudPanel?.updateAccessibilityValue(hudStatus)
            anchorPanel?.updateAccessibilityValue(anchorStatus)
            subtitlePanel?.updateAccessibilityValue(subtitleStatus)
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
