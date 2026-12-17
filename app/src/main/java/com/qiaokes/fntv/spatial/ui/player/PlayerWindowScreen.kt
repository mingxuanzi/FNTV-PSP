package com.qiaokes.fntv.spatial.ui.player

import android.util.Log
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.ui.design.CircularProgressIndicator
import com.pico.spatial.ui.design.Text
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.GroundShadowComponent
import com.pico.spatial.core.ecs.PointLightComponent
import com.pico.spatial.core.ecs.SortAsUIElementComponent
import com.pico.spatial.core.ecs.SpotLightComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.VideoComponent
import com.pico.spatial.core.ecs.VideoPlayerComponent
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.SurfaceRenderTexture
import com.pico.spatial.core.ecs.resource.VideoMaterial
import com.pico.spatial.core.ecs.video.CypressMediaPlayer
import com.pico.spatial.core.ecs.video.DisplayMode
import com.pico.spatial.core.ecs.video.VideoDimensionMode
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.ui.foundation.content.SpatialView
import com.pico.spatial.ui.foundation.geometry.DpOffset3D
import com.pico.spatial.ui.foundation.geometry.NormalizedPoint3D
import com.pico.spatial.ui.foundation.layout.DepthAlignment
import com.pico.spatial.ui.foundation.layout.alignDepth
import com.pico.spatial.ui.foundation.layout.depth
import com.pico.spatial.ui.foundation.window.Augment
import com.pico.spatial.ui.foundation.window.AugmentContentAlignment
import com.pico.spatial.ui.platform.LengthUnit
import com.pico.spatial.ui.platform.LocalPhysicalLengthConverter
import com.qiaokes.fntv.spatial.domain.model.StereoMode
import com.qiaokes.fntv.spatial.domain.model.SuperResolutionMode
import com.qiaokes.fntv.spatial.domain.model.VideoFormat
import com.qiaokes.fntv.spatial.ui.player.components.PlayerWindowLoading
import com.qiaokes.fntv.spatial.ui.player.components.WindowSubtitles
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.ScreenLight
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.Stereo2D3DPlaybackEngine
import kotlin.math.abs
import kotlin.math.min
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

private val MovieCornerRadius = 32.dp

/**
 * Planar 4K Cinema player for 2D / native SBS / native OU / 4K GPU Super Resolution
 * AND real-time AI 2D-to-3D stereo.
 *
 * The system window material stays behind the opaque movie. Light outside its bounds
 * belongs to [WindowLightSpill], independently of subtitle and control visibility.
 */
@Composable
fun PlayerWindowScreen(onExit: () -> Unit) {
    val model: PlayerWindowViewModel = viewModel(factory = PlayerWindowViewModel.Factory)
    val controller = model.controller
    val activity = LocalActivity.current
    val shell by model.shell.collectAsStateWithLifecycle(initialValue = PlayerWindowUiState())
    val captions = model.captions.collectAsStateWithLifecycle(
        initialValue = remember(model) { controller.state.value.windowCaptions() },
    )
    val buffering = model.buffering.collectAsStateWithLifecycle(
        initialValue = remember(model) {
            val s = controller.state.value
            s.plan != null && !s.shouldUseStage && s.phase == PlayerPhase.LOADING && s.error == null
        },
    )
    val isLocked by model.locked.collectAsStateWithLifecycle(initialValue = controller.state.value.locked)
    var controlsVisible by remember(isLocked) { mutableStateOf(true) }
    val videoBrightness by model.brightness.collectAsStateWithLifecycle(initialValue = 1.0f)

    DisposableEffect(activity) {
        activity?.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            activity?.window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    DisposableEffect(model) {
        model.onEvent(PlayerWindowEvent.Attached)
        onDispose { model.onEvent(PlayerWindowEvent.Detached) }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val windowWidthDp = maxWidth
        val windowHeightDp = maxHeight

        if (shell.hasActiveBackend && shell.error == null) {
            WindowLightSpill(
                controller = controller,
                enabled = shell.ambientLightEnabled,
                brightness = videoBrightness,
                width = windowWidthDp,
                height = windowHeightDp,
            )
            WindowMovieLayer(windowWidthDp, windowHeightDp) {
                WindowVideoSurface(
                    controller = controller,
                    lightBrightness = if (shell.ambientLightEnabled) videoBrightness else 0f,
                    player = shell.player,
                    stereoEngine = shell.stereoEngine,
                    ai2dTo3dActive = shell.ai2dTo3dActive,
                    superResolutionMode = shell.superResolutionMode,
                    sourceVideoWidth = shell.videoWidth,
                    sourceVideoHeight = shell.videoHeight,
                    windowWidthDp = windowWidthDp,
                    windowHeightDp = windowHeightDp,
                )
                // Fallback dimming scrim only when playing through CypressMediaPlayer (MV-HEVC)
                // without our GPU Cinema Engine brightness shader.
                if (shell.stereoEngine == null && videoBrightness < 0.995f) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(Color.Black.copy(alpha = (1f - videoBrightness).coerceIn(0f, 0.75f))),
                    )
                }
                // Panel clicks can bypass LaunchActivity. Keep the tap target with the video.
                Box(
                    Modifier
                        .fillMaxSize()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClickLabel = if (isLocked) "显示解锁按钮" else "显示或隐藏播放控制条",
                        ) {
                            if (isLocked) {
                                PlayerInputBus.notifyTap()
                            } else {
                                controlsVisible = !controlsVisible
                            }
                        },
                )
                if (shell.showsCaptionOverlay) {
                    WindowSubtitles(captions, windowWidthDp, windowHeightDp)
                }
                WindowBufferingIndicator(buffering)
            }
        } else {
            PlayerWindowLoading(shell.error, onExit)
        }

        if (isLocked) {
            PlayerUnlockButton(onUnlock = { model.onEvent(PlayerWindowEvent.Unlock) })
        } else if (controlsVisible) {
            PlayerToolbar(
                controller = controller,
                windowWidthDp = windowWidthDp,
                canLock = shell.hasActiveBackend,
                onExit = onExit,
                onHide = { controlsVisible = false },
            )
        }
    }
}

/**
 * The system stops drawing the main window's floor shadow when it hosts a SpatialView.
 * Keep that window solid and planar. The video, subtitles and tap target share a
 * window-sized attachment just in front of it, independent of the playback toolbar.
 */
@Composable
private fun WindowMovieLayer(width: Dp, height: Dp, content: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize().background(Color.Black))
    Augment(
        anchor = NormalizedPoint3D(0.5f, 0.5f, 0f),
        alignment = AugmentContentAlignment.Center,
        // Leave room behind the 2D overlay for the video mesh and the black backing.
        offset = DpOffset3D(0.dp, 0.dp, 4.dp),
        cornerRadius = MovieCornerRadius,
        enableMaterialBackground = false,
    ) {
        Box(Modifier.width(width).height(height)) { content() }
    }
}

@Composable
private fun WindowBufferingIndicator(buffering: State<Boolean>) {
    if (!buffering.value) return
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Row(
            Modifier
                .clip(RoundedCornerShape(20.dp))
                .background(Color(0xCC121722))
                .padding(horizontal = 22.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            CircularProgressIndicator()
            Text("正在加载影片…", color = Color.White, fontSize = 15.sp)
        }
    }
}

@Composable
private fun WindowVideoSurface(
    controller: PlayerController,
    lightBrightness: Float,
    player: CypressMediaPlayer?,
    stereoEngine: Stereo2D3DPlaybackEngine?,
    ai2dTo3dActive: Boolean,
    superResolutionMode: SuperResolutionMode,
    sourceVideoWidth: Int,
    sourceVideoHeight: Int,
    windowWidthDp: Dp,
    windowHeightDp: Dp,
) {
    val converter = LocalPhysicalLengthConverter.current
    val widthMeter = converter.dpToLength(windowWidthDp, LengthUnit.Meters).coerceAtLeast(0.05f)
    val heightMeter = converter.dpToLength(windowHeightDp, LengthUnit.Meters).coerceAtLeast(0.05f)
    val cornerRadiusMeter = converter.dpToLength(MovieCornerRadius, LengthUnit.Meters)
        .coerceAtMost(min(widthMeter, heightMeter) * 0.25f)

    val videoFlow = remember(controller) {
        controller.state
            .map { current -> current.effectiveFormat() }
            .distinctUntilChanged()
    }
    val format by videoFlow.collectAsStateWithLifecycle(initialValue = VideoFormat.AUTO)

    val videoEntity = remember { Entity() }
    val ambientPointLightEntity = remember { Entity() }
    val ambientSpotLightEntity = remember { Entity() }

    DisposableEffect(controller, videoEntity) {
        controller.setSpatialAudioEntity(videoEntity)
        onDispose { controller.clearSpatialAudioEntity(videoEntity) }
    }

    val pointLightComp = remember {
        PointLightComponent(
            color = Color4(0.35f, 0.45f, 0.65f, 1f),
            intensity = 0f,
            attenuationRadius = 7.5f,
        )
    }
    val spotLightComp = remember {
        SpotLightComponent(
            color = Color4(0.35f, 0.45f, 0.65f, 1f),
            intensity = 0f,
            attenuationRadius = 9.0f,
            innerAngle = 42f,
            outerAngle = 78f,
            castsShadowEnabled = false,
        )
    }
    var baseMeshWidth by remember { mutableFloatStateOf(0f) }
    var baseMeshHeight by remember { mutableFloatStateOf(0f) }
    var lastAppliedScaleX by remember { mutableFloatStateOf(1f) }
    var lastAppliedScaleY by remember { mutableFloatStateOf(1f) }

    // These lights can illuminate scene receivers. The shell floor is owned by the OS.
    LaunchedEffect(controller, lightBrightness) {
        if (lightBrightness == 0f) {
            pointLightComp.intensity = 0f
            spotLightComp.intensity = 0f
            return@LaunchedEffect
        }
        controller.ambientLight.collect { sample ->
            val left = sample.left
            val right = sample.right
            val center = ScreenLight(
                (left.r + right.r) * 0.5f,
                (left.g + right.g) * 0.5f,
                (left.b + right.b) * 0.5f,
            )
            pointLightComp.color = Color4(center.r, center.g, center.b, 1f)
            pointLightComp.intensity = 14_000f * center.opacity(lightBrightness)
            val floor = sample.bottom
            spotLightComp.color = Color4(floor.r, floor.g, floor.b, 1f)
            spotLightComp.intensity = 25_000f * floor.opacity(lightBrightness)
        }
    }

    val (surfaceW, surfaceH) = computeCinemaSurfaceSize(
        sourceWidth = sourceVideoWidth,
        sourceHeight = sourceVideoHeight,
        ai2dTo3dActive = ai2dTo3dActive,
        srMode = superResolutionMode,
    )
    val dimensionMode = if (ai2dTo3dActive) {
        VideoDimensionMode.SIDE_BY_SIDE
    } else {
        format.toDimensionMode()
    }
    val displayMode = if (ai2dTo3dActive || format.stereo != StereoMode.MONO) {
        DisplayMode.STEREO
    } else {
        DisplayMode.MONO
    }

    DisposableEffect(stereoEngine, player, surfaceW, surfaceH, dimensionMode, displayMode) {
        val mesh = MeshResource.createVideoPanel(widthMeter, heightMeter, cornerRadiusMeter)
        var ownedSrt: SurfaceRenderTexture? = null
        var ownedSurface: android.view.Surface? = null

        if (stereoEngine != null) {
            Log.i(
                "FNTVWindow",
                "create Cinema4K panel=${widthMeter}x${heightMeter}m surface=${surfaceW}x${surfaceH} " +
                    "dim=$dimensionMode disp=$displayMode ai3d=$ai2dTo3dActive sr=$superResolutionMode",
            )
            val srt = SurfaceRenderTexture(surfaceW, surfaceH, 3)
            srt.toGlobal()
            ownedSrt = srt
            val material = VideoMaterial(
                BlendingMode.OPAQUE,
                dimensionMode,
                MaterialCullingMode.BACK,
                Color4.BLACK,
            )
            material.bindSurfaceRenderTexture(srt)
            val outSurface = if (srt.valid) srt.acquireSurface() else null
            ownedSurface = outSurface
            if (outSurface != null) {
                stereoEngine.bindOutputSurface(outSurface, surfaceW, surfaceH)
            }
            val component = VideoComponent(mesh, material)
            videoEntity.components.remove(VideoPlayerComponent::class.java)
            videoEntity.components.set(component)
            component.setDisplayMode(displayMode)
        } else if (player != null) {
            Log.i(
                "FNTVWindow",
                "create Cypress panel=${widthMeter}x${heightMeter}m corner=${cornerRadiusMeter}m format=$format",
            )
            val material = VideoMaterial(
                BlendingMode.OPAQUE,
                dimensionMode,
                MaterialCullingMode.BACK,
                Color4.BLACK,
            )
            val component = VideoPlayerComponent(player, mesh, material)
            videoEntity.components.remove(VideoComponent::class.java)
            videoEntity.components.set(component)
            component.setDisplayMode(displayMode)
        }

        videoEntity.components.set(SortAsUIElementComponent(-0.1f))
        videoEntity.components.set(
            GroundShadowComponent(
                castsShadowEnabled = true,
                receivesShadowEnabled = false,
            ),
        )
        videoEntity.components.set(
            TransformComponent().apply {
                // Sorting alone can leave subtitles occluded. Place the mesh 1.5 mm
                // behind the overlay, still in front of the main window.
                setPosition(Vector3(0f, 0f, -0.0015f))
                setScaleVector(Vector3(1f, 1f, 1f))
            },
        )

        ambientPointLightEntity.components.set(pointLightComp)
        ambientPointLightEntity.components.set(
            TransformComponent().apply {
                setPosition(Vector3(0f, 0f, 0.24f))
            },
        )
        ambientSpotLightEntity.components.set(spotLightComp)
        ambientSpotLightEntity.components.set(
            TransformComponent().apply {
                setPosition(Vector3(0f, -heightMeter * 0.42f, 0.14f))
                setQuaternion(EulerAngles(-38f, 180f, 0f).toQuat())
            },
        )

        baseMeshWidth = widthMeter
        baseMeshHeight = heightMeter
        lastAppliedScaleX = 1f
        lastAppliedScaleY = 1f

        onDispose {
            if (ownedSurface != null) {
                stereoEngine?.unbindOutputSurface(ownedSurface)
                runCatching { ownedSurface.release() }
            }
            runCatching { ownedSrt?.close() }
        }
    }

    // After a live window resize finishes, rebuild the meshes ONCE so rounded corners stay crisp.
    LaunchedEffect(widthMeter, heightMeter, baseMeshWidth, baseMeshHeight) {
        if (baseMeshWidth <= 0f || baseMeshHeight <= 0f) return@LaunchedEffect
        val widthDelta = abs(widthMeter - baseMeshWidth) / baseMeshWidth
        val heightDelta = abs(heightMeter - baseMeshHeight) / baseMeshHeight
        if (widthDelta < 0.03f && heightDelta < 0.03f) return@LaunchedEffect
        delay(220)
        val settledMesh = MeshResource.createVideoPanel(widthMeter, heightMeter, cornerRadiusMeter)
        val updated = videoEntity.components[VideoComponent::class.java]?.let {
            it.setMesh(settledMesh)
            true
        } ?: videoEntity.components[VideoPlayerComponent::class.java]?.let {
            it.setMesh(settledMesh)
            true
        } ?: false
        if (!updated) return@LaunchedEffect

        videoEntity.components[TransformComponent::class.java]?.setScaleVector(Vector3(1f, 1f, 1f))
        ambientSpotLightEntity.components[TransformComponent::class.java]
            ?.setPosition(Vector3(0f, -heightMeter * 0.42f, 0.14f))
        baseMeshWidth = widthMeter
        baseMeshHeight = heightMeter
        lastAppliedScaleX = 1f
        lastAppliedScaleY = 1f
    }

    DisposableEffect(Unit) {
        onDispose {
            runCatching { videoEntity.destroy() }
            runCatching { ambientPointLightEntity.destroy() }
            runCatching { ambientSpotLightEntity.destroy() }
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .alignDepth(DepthAlignment.DepthBack),
    ) {
        SpatialView(
            modifier = Modifier
                .fillMaxSize()
                .depth(0.dp),
            initial = { content, _ ->
                content.addEntity(videoEntity)
                controller.setSpatialAudioEntity(videoEntity)
                content.addEntity(ambientPointLightEntity)
                content.addEntity(ambientSpotLightEntity)
            },
            update = { _, _ ->
                if (baseMeshWidth > 0f && baseMeshHeight > 0f) {
                    val targetScaleX = (widthMeter / baseMeshWidth).coerceIn(0.1f, 10f)
                    val targetScaleY = (heightMeter / baseMeshHeight).coerceIn(0.1f, 10f)
                    if (abs(targetScaleX - lastAppliedScaleX) > 1e-4f ||
                        abs(targetScaleY - lastAppliedScaleY) > 1e-4f
                    ) {
                        val scale = Vector3(targetScaleX, targetScaleY, 1f)
                        videoEntity.components[TransformComponent::class.java]?.setScaleVector(scale)
                        lastAppliedScaleX = targetScaleX
                        lastAppliedScaleY = targetScaleY
                    }
                }
            },
        )
    }
}
