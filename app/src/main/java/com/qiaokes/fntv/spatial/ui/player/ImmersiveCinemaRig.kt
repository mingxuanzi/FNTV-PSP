package com.qiaokes.fntv.spatial.ui.player

import android.util.Log
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.runtime.withFrameNanos
import com.pico.spatial.core.ecs.DirectionalLightComponent
import com.pico.spatial.core.ecs.DynamicShadowComponent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ImageBasedLightSource
import com.pico.spatial.core.ecs.LoadType
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.SpotLightComponent
import com.pico.spatial.core.ecs.StageEnvironmentLightingComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.ImageBasedLightingGenerationOption
import com.pico.spatial.core.ecs.resource.ImageBasedLightingSampleQuality
import com.pico.spatial.core.ecs.resource.Material
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import com.pico.spatial.core.ecs.resource.MaterialTextureParameter
import com.pico.spatial.core.ecs.resource.MaterialTextureSampler
import com.pico.spatial.core.ecs.resource.MeshInstancesResource
import com.pico.spatial.core.ecs.resource.PhysicallyBasedMaterial
import com.pico.spatial.core.ecs.resource.SamplerMagFilter
import com.pico.spatial.core.ecs.resource.SamplerMinFilter
import com.pico.spatial.core.ecs.resource.SamplerWrapMode
import com.pico.spatial.core.ecs.resource.TextureColorSpace
import com.pico.spatial.core.ecs.resource.TextureEncoding
import com.pico.spatial.core.ecs.resource.TextureResource
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Transform
import com.pico.spatial.core.math.Vector3
import com.qiaokes.fntv.spatial.domain.model.ImmersiveEnvironment
import com.qiaokes.fntv.spatial.domain.model.ImmersiveRootPose
import com.qiaokes.fntv.spatial.domain.model.ImmersiveSeat
import com.qiaokes.fntv.spatial.domain.model.StageAnchorPose
import com.qiaokes.fntv.spatial.domain.model.computeImmersiveRootPose
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.AmbientLightSample
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.ScreenLight
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Real-time movie-screen SpotLight output driven by `AmbientLightSampler` (32x18 GPU readback).
 */
internal data class MovieScreenLightState(
    val r: Float = 0f,
    val g: Float = 0f,
    val b: Float = 0f,
    /** Luminous flux in lumens (0 = disabled / culled). */
    val lumens: Float = 0f,
    /** Normalized horizontal steering along the screen width in `[-1, +1]`. */
    val steerX: Float = 0f,
)

/**
 * Response of practical light sources and pre-lit diffuse surfaces to the house dimmer.
 */
internal enum class EnvironmentDimRole {
    /** Warm architectural LEDs, sconces, exit signs, projector lenses. */
    ACCENT_LED,
    /** Exterior night panorama, independent of the interior dimmer. */
    SKYLINE,
    /** Matte acoustic bays and ceiling clouds, including their baked wall washes. */
    DIFFUSE,
    /** The distant upholstery has a stronger screen-facing illumination component. */
    UPHOLSTERY,
}

/**
 * One room-local root for the model, seats, video and lighting. UV0 is metric PBR texture
 * space. UV1 carries diffuse light from the practical fixtures and contact occlusion. The
 * screen and furniture keep their live colour and view-dependent highlights without shadow
 * maps or a second render of the room. Only the two seat templates are instanced.
 */
internal class ImmersiveCinemaRig(initialEnvBrightness: Float = 1.0f) {
    val rootEntity: Entity = Entity()
    val stageIblEntity: Entity = Entity()

    private val archKeyLightEntity: Entity = Entity()
    private val archRimLightEntity: Entity = Entity()
    private val screenMovieDirLightEntity: Entity = Entity()
    private val screenMovieSpotLightEntity: Entity = Entity()
    private val voidAmbientSpotEntity: Entity = Entity()

    private data class UnlitAccentSlot(
        val material: UnlitMaterial,
        val baseColor: Color4,
        val role: EnvironmentDimRole,
        var lastR: Float = -1f,
        var lastG: Float = -1f,
        var lastB: Float = -1f,
    )

    private class SeatBatch(
        val model: ModelComponent,
        val layouts: Map<String, MeshInstancesResource>,
        var seatId: String,
    ) {
        fun select(seat: ImmersiveSeat) {
            if (seat.id == seatId) return
            model.meshInstances = layouts.getValue(seat.id)
            seatId = seat.id
        }
    }

    /** One mesh and one draw. Only the bar sees the sofa from behind, across both eyes. */
    private class SofaFinish(
        val model: ModelComponent,
        val index: Int,
        val leather: PhysicallyBasedMaterial,
        val back: UnlitMaterial,
    ) {
        private var usingBack = false

        fun select(seat: ImmersiveSeat) {
            val rear = usesBakedSofa(seat)
            if (usingBack == rear) return
            model.materials[index] = if (rear) back else leather
            usingBack = rear
        }
    }

    private data class GlassSheenSlot(
        val material: UnlitMaterial,
        var lastR: Float = -1f,
        var lastG: Float = -1f,
        var lastB: Float = -1f,
    )

    private data class LoadedSceneRig(
        val modelEntity: Entity,
        val nodes: MutableList<Entity>,
        val environment: ImmersiveEnvironment,
        val iblTexture: TextureResource?,
        val skylineTexture: TextureResource?,
        val reflection: ObsidianReflection?,
        val lightmaps: List<PhysicallyBasedMaterial>,
        val unlitAccents: List<UnlitAccentSlot>,
        val glassSheens: List<GlassSheenSlot>,
        val seatBatches: List<SeatBatch>,
        val sofa: SofaFinish?,
        val ownedMeshInstances: List<MeshInstancesResource>,
        val ownedMaterials: List<Material>,
    )

    private var boundProbe: TextureResource? = null
    private var activeRig: LoadedSceneRig? = null
    private var retiredRig: LoadedSceneRig? = null
    private var loadToken: Int = 0
    private var roomVisible: Boolean = false
    private var disposed: Boolean = false
    private var currentEnvBrightness: Float = initialEnvBrightness.coerceIn(0.15f, 1.35f)
    private var roomVisibility = 1f
    private val roomGain get() = CinemaHandoff.lightGain(roomVisibility)
    private var currentRootQuat: Quat = Quat.identity()
    private var videoEntityAttached: Boolean = false
    private var lastRootPose: ImmersiveRootPose? = null
    private var lastVideoLocalX: Float = Float.NaN
    private var lastVideoLocalY: Float = Float.NaN
    private var lastVideoLocalZ: Float = Float.NaN

    // Smoothed movie-screen SpotLight state (delta-skipped JNI updates)
    private var smoothR: Float = 0f
    private var smoothG: Float = 0f
    private var smoothB: Float = 0f
    private var smoothLumens: Float = 0f
    private var smoothSteerX: Float = 0f
    private var lastSentR: Float = -1f
    private var lastSentG: Float = -1f
    private var lastSentB: Float = -1f
    private var lastSentLumens: Float = -1f
    private var lastSentSteerX: Float = Float.NaN
    private var lastMovieWeight: Float = Float.NaN
    private var darkTicks: Int = DARK_CULL_TICKS

    init {
        // Keep rootEntity enabled across Cinema <-> VR180/360 transitions because it
        // rigidly parents `videoEntity`; roomVisible toggles modelEntity & cinema lights.
        rootEntity.components.set(TransformComponent())
        rootEntity.enabled = true

        stageIblEntity.components.set(TransformComponent())
        stageIblEntity.components.set(
            StageEnvironmentLightingComponent(
                source = ImageBasedLightSource.None,
                intensityExponent = 0f,
                rotation = Quat.identity(),
            ),
        )
        stageIblEntity.enabled = true

        // Light 1: Warm overhead architectural directional key (shadow-free!)
        archKeyLightEntity.components.set(TransformComponent())
        archKeyLightEntity.components.set(
            DirectionalLightComponent(
                color = Color4(1f, 0.84f, 0.64f, 1f),
                intensity = 0f,
                castsShadowEnabled = false,
            ),
        )
        archKeyLightEntity.enabled = false
        rootEntity.addChild(archKeyLightEntity)

        // Light 2: Cool twilight / golden sconce directional rim (shadow-free!)
        archRimLightEntity.components.set(TransformComponent())
        archRimLightEntity.components.set(
            DirectionalLightComponent(
                color = Color4(0.48f, 0.72f, 1f, 1f),
                intensity = 0f,
                castsShadowEnabled = false,
            ),
        )
        archRimLightEntity.enabled = false
        rootEntity.addChild(archRimLightEntity)

        // Light 3A: Zero-cluster real-time movie-screen DirectionalLight (Penthouse & IMAX -> saves ~2ms/frame!)
        screenMovieDirLightEntity.components.set(TransformComponent())
        screenMovieDirLightEntity.components.set(
            DirectionalLightComponent(
                color = Color4(1f, 1f, 1f, 1f),
                intensity = 0f,
                castsShadowEnabled = false,
            ),
        )
        screenMovieDirLightEntity.enabled = false
        rootEntity.addChild(screenMovieDirLightEntity)

        // Light 3B: Bounded forward SpotLight (Void Cinema -> exact radial falloff to #000000!)
        screenMovieSpotLightEntity.components.set(TransformComponent())
        screenMovieSpotLightEntity.components.set(
            SpotLightComponent(
                color = Color4(1f, 1f, 1f, 1f),
                intensity = 0f,
                attenuationRadius = 17.5f,
                innerAngle = 42f,
                outerAngle = 70f,
                castsShadowEnabled = false,
            ),
        )
        screenMovieSpotLightEntity.enabled = false
        rootEntity.addChild(screenMovieSpotLightEntity)

        // Void-only subtle obsidian floor ambient SpotLight (active ONLY when Lights 1 & 2 are off!)
        voidAmbientSpotEntity.components.set(TransformComponent())
        voidAmbientSpotEntity.components.set(
            SpotLightComponent(
                color = Color4(0.68f, 0.76f, 0.92f, 1f),
                intensity = 0f,
                attenuationRadius = 14f,
                innerAngle = 32f,
                outerAngle = 62f,
                castsShadowEnabled = false,
            ),
        )
        voidAmbientSpotEntity.enabled = false
        rootEntity.addChild(voidAmbientSpotEntity)
    }

    /**
     * Rigidly parents the live Stage [videoEntity] under [rootEntity] once so the
     * cinema room, real-time lights, and projection screen share one single atomic ECS
     * hierarchy matrix with zero relative drift or 1-frame positioning jitter.
     */
    fun attachVideoEntity(videoEntity: Entity) {
        if (disposed || videoEntityAttached) return
        rootEntity.addChild(videoEntity)
        videoEntityAttached = true
    }

    /**
     * Enables or hides ONLY the 3D cinema architecture, lights, and Stage HDR IBL
     * without hiding [rootEntity] (which parents `videoEntity`).
     */
    fun setVisible(show: Boolean) {
        if (disposed || roomVisible == show) return
        roomVisible = show
        if (!show) roomVisibility = 1f
        val rig = activeRig
        rig?.modelEntity?.let { model ->
            if (model.selfEnabled != show) {
                model.enabled = show
            }
        }
        if (show && rig != null) {
            applyLightingAndBrightness(rig, currentEnvBrightness)
        } else {
            disableAllCinemaLightsAndIbl()
            zeroMovieScreenLight(immediateCull = true)
        }
    }

    /**
     * Adjusts the room's ambient brightness (`环境氛围亮度`, `0.15..1.35`) instantaneously
     * by scaling Stage HDR IBL EV stops, shadow-free architectural directional lights,
     * and accent LEDs while keeping the exterior and movie lighting independent.
     */
    fun setEnvironmentBrightness(brightness: Float) {
        val clamped = brightness.coerceIn(0.15f, 1.35f)
        if (clamped == currentEnvBrightness) return
        currentEnvBrightness = clamped
        if (disposed || !roomVisible) return
        val rig = activeRig ?: return
        applyLightingAndBrightness(rig, clamped)
    }

    /**
     * Asynchronously loads [environment]'s real-time PBR `.glb` model and custom 360°
     * `.hdr` IBL probe, configures sharp `REPEAT`/`CLAMP_TO_EDGE` PBR samplers, attaches
     * hardware GPU instancing (`MeshInstancesResource`) for all 130 IMAX seats, and swaps
     * atomically onto [rootEntity] & [stageIblEntity].
     */
    suspend fun loadEnvironment(
        environment: ImmersiveEnvironment,
        beforeSwap: suspend () -> Unit = {},
    ): Boolean {
        if (disposed) return false
        // Returning to the active room also supersedes an in-flight switch.
        val token = ++loadToken
        val current = activeRig
        if (current?.environment == environment) return true

        // Coalesce fast taps before handing a texture upload to the native loader.
        // The old room is still live. Initial entry and seat changes never wait here.
        if (current != null) {
            delay(ROOM_SELECTION_DELAY_MS)
            releaseRetiredRoom()
            if (disposed || token != loadToken) return false
        }
        val startMs = android.os.SystemClock.elapsedRealtime()
        Log.i(TAG, "Loading v8 PBR environment=${environment.id} glb=${environment.glbAssetPath} ibl=${environment.lighting.iblAssetPath}")

        var nextModel: Entity? = null
        var nextIbl: TextureResource? = null
        var nextSkyline: TextureResource? = null
        var reflection: ObsidianReflection? = null
        val ownedInstances = mutableListOf<MeshInstancesResource>()
        val ownedMaterials = mutableListOf<Material>()
        try {
            nextModel = Entity.loadSuspend("asset://${environment.glbAssetPath}")
            if (disposed || token != loadToken) {
                runCatching { nextModel.destroy() }
                return false
            }

            val iblPath = environment.lighting.iblAssetPath
            val hasCity = environment == ImmersiveEnvironment.HIGH_RISE_CINEMA
            if (iblPath != null || hasCity) {
                withContext(Dispatchers.IO) {
                    // Record ownership before the cancellable hop back to Main. Otherwise
                    // an interrupted room change can discard a global texture handle.
                    if (iblPath != null) nextIbl = runCatching {
                        val opt = ImageBasedLightingGenerationOption().apply {
                            name = "ibl_${environment.id}"
                            sampleQuality = ImageBasedLightingSampleQuality.NORMAL
                            desiredCubemapFaceSize = 64L
                            colorSpace = TextureColorSpace.SRGB
                            textureEncoding = TextureEncoding.LINEAR
                        }
                        TextureResource.load(iblPath, LoadType.FROM_ASSETS, opt).also { it.toGlobal() }
                    }.onFailure { err ->
                        if (err is CancellationException) throw err
                        Log.w(TAG, "Failed to load IBL $iblPath; continuing with direct lights only", err)
                    }.getOrNull()
                    // Keep the whole harbour in one ASTC texture, with prefiltered mips
                    // for oblique views. The GLB carries a small fallback for other viewers.
                    if (hasCity) nextSkyline = runCatching {
                        TextureResource.load(NIGHT_ASSET, LoadType.FROM_ASSETS).also { it.toGlobal() }
                    }.onFailure { err ->
                        if (err is CancellationException) throw err
                        Log.w(TAG, "Unable to load night panorama, using embedded preview", err)
                    }.getOrNull()
                }
                if (disposed || token != loadToken) {
                    runCatching { nextModel.destroy() }
                    runCatching { nextIbl?.close() }
                    runCatching { nextSkyline?.close() }
                    return false
                }
            }

            val lightmaps = mutableListOf<PhysicallyBasedMaterial>()
            val unlitAccents = mutableListOf<UnlitAccentSlot>()
            val glassSheens = mutableListOf<GlassSheenSlot>()
            val stats = WireStats(sliced = current != null)
            // Resource creation is independent of the Entity hierarchy. Keep the
            // 520 instance transforms and native buffer creation off the UI thread.
            if (environment == ImmersiveEnvironment.IMAX_THEATER) {
                withContext(Dispatchers.IO) {
                    stats.layouts = buildSeatLayouts(environment, ownedInstances)
                }
            }
            if (disposed || token != loadToken) throw CancellationException("Superseded room")

            configureHierarchy(
                entity = nextModel,
                ancestorHint = "",
                environment = environment,
                lightmaps = lightmaps,
                unlitAccents = unlitAccents,
                glassSheens = glassSheens,
                ownedMaterials = ownedMaterials,
                stats = stats,
            )

            stats.yieldIfNeeded()
            nextSkyline?.let { texture ->
                try {
                    val sky = unlitAccents.single { it.role == EnvironmentDimRole.SKYLINE }
                    sky.material.setBaseColorTextureParameter(
                        MaterialTextureParameter(
                            texture = texture,
                            sampler = createSharpSampler(SamplerWrapMode.CLAMP_TO_EDGE, NIGHT_MAX_LOD),
                            uvIndex = 0,
                        ),
                    )
                    Log.i(TAG, "Bound 12K ASTC night skyline")
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    Log.w(TAG, "Using embedded skyline after material binding failure", error)
                    runCatching { texture.close() }
                    nextSkyline = null
                }
            }
            if (environment == ImmersiveEnvironment.VOID_CINEMA) {
                reflection = ObsidianReflection.create(nextModel, environment.screen)
            }
            if (disposed || token != loadToken) throw CancellationException("Superseded room")
            val nextRig = LoadedSceneRig(
                reflection = reflection,
                modelEntity = nextModel,
                nodes = stats.nodes,
                environment = environment,
                iblTexture = nextIbl,
                skylineTexture = nextSkyline,
                lightmaps = lightmaps,
                unlitAccents = unlitAccents,
                glassSheens = glassSheens,
                seatBatches = stats.seatBatches,
                sofa = stats.sofa,
                ownedMeshInstances = ownedInstances,
                ownedMaterials = ownedMaterials,
            )

            // Start the dip only once all uploads have finished. The existing
            // movie, seats and lights remain usable throughout asynchronous I/O.
            if (current != null && roomVisible) {
                beforeSwap()
                if (disposed || token != loadToken) throw CancellationException("Superseded room")
            }

            // Atomic swap on Main thread
            val previousRig = activeRig
            nextModel.enabled = roomVisible
            rootEntity.addChild(nextModel)
            activeRig = nextRig
            try {
                configureRoomLightsForEnvironment(environment)
                if (roomVisible) {
                    applyLightingAndBrightness(nextRig, currentEnvBrightness)
                } else {
                    disableAllCinemaLightsAndIbl()
                }
                zeroMovieScreenLight(immediateCull = true)
                if (previousRig != null && previousRig.modelEntity !== nextModel) {
                    previousRig.modelEntity.enabled = false
                }
            } catch (error: Throwable) {
                // Keep the previous model and screen valid if the SDK rejects new lighting.
                activeRig = previousRig
                runCatching {
                    if (roomVisible && previousRig != null) {
                        previousRig.modelEntity.enabled = true
                        configureRoomLightsForEnvironment(previousRig.environment)
                        applyLightingAndBrightness(previousRig, currentEnvBrightness)
                    } else {
                        disableAllCinemaLightsAndIbl()
                    }
                }.onFailure { error.addSuppressed(it) }
                throw error
            }

            // Destroying the old GLB during this frame can miss two compositor
            // deadlines. The disabled model can wait until the new lights are up.
            retiredRig = previousRig?.takeUnless { it.modelEntity === nextModel }

            val elapsed = android.os.SystemClock.elapsedRealtime() - startMs
            Log.i(
                TAG,
                "Loaded v8 real-time PBR environment=${environment.id} in ${elapsed}ms " +
                    "(pbrMats=${stats.pbrMats} repeatTiles=${stats.repeatTiles} glass=${stats.glassMats} " +
                    "lightmaps=${lightmaps.size} unlitAccents=${unlitAccents.size} ibl=${nextIbl != null} " +
                    "heroSeats=${stats.heroSeatInstances} farSeats=${stats.farSeatInstances})",
            )
            return true
        } catch (t: Throwable) {
            runCatching { reflection?.close() }
            runCatching { nextModel?.destroy() }
            runCatching { nextIbl?.close() }
            runCatching { nextSkyline?.close() }
            ownedInstances.forEach { runCatching { it.close() } }
            ownedMaterials.forEach { runCatching { it.close() } }
            if (t is CancellationException) throw t
            Log.e(TAG, "Failed to load v8 PBR environment=${environment.id}", t)
            return false
        }
    }

    /**
     * Places the 3D environment, room-locked real-time lights, rotated 360° IBL, and
     * rigidly parented [videoEntity] so the user's eye at [anchor] lands
     * cleanly on [seat] with zero jitter.
     */
    fun applyPose(
        environment: ImmersiveEnvironment,
        seat: ImmersiveSeat,
        videoEntity: Entity,
        anchor: StageAnchorPose = StageAnchorPose.Default,
    ) {
        if (disposed) return
        // No material writes or instance uploads on head movement.
        activeRig?.takeIf { it.environment == environment }?.let { rig ->
            rig.seatBatches.forEach { it.select(seat) }
            rig.sofa?.select(seat)
        }
        val pose = computeImmersiveRootPose(seat, anchor)
        if (pose != lastRootPose) {
            lastRootPose = pose
            val rootQuat = Quat(pose.qx, pose.qy, pose.qz, pose.qw)
            currentRootQuat = rootQuat
            val rootTransform = rootEntity.components[TransformComponent::class.java]
                ?: TransformComponent().also { rootEntity.components.set(it) }
            rootTransform.setPosition(Vector3(pose.posX, pose.posY, pose.posZ))
            rootTransform.setQuaternion(rootQuat)
            // Keep 360° HDR IBL cubemap reflections locked rigidly to the rotated room!
            stageIblEntity.components[StageEnvironmentLightingComponent::class.java]?.rotation = rootQuat
        }

        val screen = environment.screen
        if (videoEntityAttached) {
            if (lastVideoLocalX != screen.centerX ||
                lastVideoLocalY != screen.centerY ||
                lastVideoLocalZ != screen.centerZ
            ) {
                lastVideoLocalX = screen.centerX
                lastVideoLocalY = screen.centerY
                lastVideoLocalZ = screen.centerZ
                val videoTransform = videoEntity.components[TransformComponent::class.java]
                    ?: TransformComponent().also { videoEntity.components.set(it) }
                videoTransform.setPosition(Vector3(screen.centerX, screen.centerY, screen.centerZ))
                videoTransform.setQuaternion(Quat.identity())
            }
        } else {
            val rootQuat = Quat(pose.qx, pose.qy, pose.qz, pose.qw)
            val (sx, sy, sz) = pose.roomToStage(screen.centerX, screen.centerY, screen.centerZ)
            val videoTransform = videoEntity.components[TransformComponent::class.java]
                ?: TransformComponent().also { videoEntity.components.set(it) }
            videoTransform.setPosition(Vector3(sx, sy, sz))
            videoTransform.setQuaternion(rootQuat)
        }
    }

    /**
     * Anchors [rootEntity] to the viewer's captured horizontal position & facing yaw,
     * disables Stage IBL rotation offset, and centers [videoEntity] at the viewer's
     * measured eye height for VR180 / VR360 spherical playback.
     */
    fun resetPoseForVr(
        videoEntity: Entity,
        anchor: StageAnchorPose = StageAnchorPose.Default,
    ) {
        if (disposed) return
        val half = anchor.yawRad * 0.5f
        val qy = sin(half)
        val qw = cos(half)
        val vrPose = ImmersiveRootPose(anchor.anchorX, 0f, anchor.anchorZ, 0f, qy, 0f, qw)
        if (lastRootPose != vrPose) {
            lastRootPose = vrPose
            val rootQuat = Quat(0f, qy, 0f, qw)
            currentRootQuat = rootQuat
            val rootTransform = rootEntity.components[TransformComponent::class.java]
                ?: TransformComponent().also { rootEntity.components.set(it) }
            rootTransform.setPosition(Vector3(anchor.anchorX, 0f, anchor.anchorZ))
            rootTransform.setQuaternion(rootQuat)
            stageIblEntity.components[StageEnvironmentLightingComponent::class.java]?.rotation = rootQuat
        }
        if (lastVideoLocalX != 0f || lastVideoLocalY != anchor.eyeY || lastVideoLocalZ != 0f) {
            lastVideoLocalX = 0f
            lastVideoLocalY = anchor.eyeY
            lastVideoLocalZ = 0f
            val videoTransform = videoEntity.components[TransformComponent::class.java]
                ?: TransformComponent().also { videoEntity.components.set(it) }
            videoTransform.setPosition(Vector3(0f, anchor.eyeY, 0f))
            videoTransform.setQuaternion(Quat.identity())
        }
    }

    /**
     * Smoothly modulates the real-time forward-pointing movie-screen SpotLight color,
     * lumens, and horizontal X steering from `AmbientLightSampler`'s live 32x18 frame
     * readback (~20 Hz, delta-skipped JNI updates, black-culled when dark or off).
     */
    fun updateScreenBounce(
        sample: AmbientLightSample,
        environment: ImmersiveEnvironment,
        brightness: Float,
        intensityScale: Float,
        fallbackNeutral: Boolean,
        aspect: Float,
    ) {
        if (disposed || !roomVisible) return
        val rig = activeRig ?: return
        val env = rig.environment
        if (environment != env) return
        val lighting = env.lighting

        val clampedScale = intensityScale.coerceIn(0f, 1.5f)
        if (clampedScale <= 0.005f) {
            zeroMovieScreenLight(immediateCull = true)
            return
        }

        rig.reflection?.update(
            source = if (fallbackNeutral) null else sample.reflection,
            aspect = aspect,
            gain = clampedScale * brightness.coerceIn(.5f, 1.4f),
        )

        val target = if (fallbackNeutral) {
            computeMovieScreenLight(
                sample = AmbientLightSample(
                    left = ScreenLight(0.38f, 0.42f, 0.48f),
                    right = ScreenLight(0.38f, 0.42f, 0.48f),
                    top = ScreenLight(0.36f, 0.40f, 0.46f),
                    bottom = ScreenLight(0.40f, 0.44f, 0.50f),
                ),
                peakLumens = lighting.screenPeakIntensity,
                videoBrightness = brightness,
                intensityScale = clampedScale,
            )
        } else {
            computeMovieScreenLight(
                sample = sample,
                peakLumens = lighting.screenPeakIntensity,
                videoBrightness = brightness,
                intensityScale = clampedScale,
            )
        }

        smoothR += (target.r - smoothR) * SMOOTHING_ALPHA
        smoothG += (target.g - smoothG) * SMOOTHING_ALPHA
        smoothB += (target.b - smoothB) * SMOOTHING_ALPHA
        smoothLumens += (target.lumens - smoothLumens) * SMOOTHING_ALPHA
        smoothSteerX += (target.steerX - smoothSteerX) * STEER_SMOOTHING_ALPHA

        applyMovieScreenLight(env, immediateCull = false)
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        loadToken++
        disableAllCinemaLightsAndIbl()
        activeRig?.let { destroyRig(it) }
        activeRig = null
        retiredRig?.let { destroyRig(it) }
        retiredRig = null
        runCatching { archKeyLightEntity.destroy() }
        runCatching { archRimLightEntity.destroy() }
        runCatching { screenMovieDirLightEntity.destroy() }
        runCatching { screenMovieSpotLightEntity.destroy() }
        runCatching { voidAmbientSpotEntity.destroy() }
        runCatching { stageIblEntity.destroy() }
        runCatching { rootEntity.destroy() }
    }

    /** Main-thread only. A superseding selection can resume this at the next node. */
    suspend fun releaseRetiredRoom() {
        val rig = retiredRig ?: return
        // Traverse the saved preorder backwards so parents never destroy
        // an unbounded subtree. Leave the root to the normal disposal path.
        while (retiredRig === rig && rig.nodes.size > 1) {
            withFrameNanos { }
            if (disposed || retiredRig !== rig) return
            val start = System.nanoTime()
            do {
                val leaf = rig.nodes.removeAt(rig.nodes.lastIndex)
                runCatching { leaf.destroy() }
            } while (rig.nodes.size > 1 && System.nanoTime() - start < 1_500_000L)
        }
        withFrameNanos { }
        if (!disposed && retiredRig === rig) {
            retiredRig = null
            destroyRig(rig)
        }
    }

    private fun destroyRig(rig: LoadedSceneRig) {
        runCatching { rig.reflection?.close() }
        runCatching { rig.modelEntity.destroy() }
        runCatching { rig.iblTexture?.close() }
        runCatching { rig.skylineTexture?.close() }
        rig.ownedMeshInstances.forEach { runCatching { it.close() } }
        rig.ownedMaterials.forEach { runCatching { it.close() } }
    }

    private class WireStats(
        val sliced: Boolean,
        val nodes: MutableList<Entity> = mutableListOf(),
        var layouts: Map<Boolean, Map<String, MeshInstancesResource>> = emptyMap(),
        val seatBatches: MutableList<SeatBatch> = mutableListOf(),
        var sofa: SofaFinish? = null,
        var pbrMats: Int = 0,
        var repeatTiles: Int = 0,
        var glassMats: Int = 0,
        var heroSeatInstances: Int = 0,
        var farSeatInstances: Int = 0,
    ) {
        private var startedAt = 0L

        // All Entity and Component work must stay on Main. While a movie is
        // playing, yield a frame between small groups of detached model nodes.
        suspend fun yieldIfNeeded() {
            if (!sliced) return
            val now = System.nanoTime()
            if (startedAt == 0L) {
                startedAt = now
            } else if (now - startedAt >= 2_000_000L) {
                withFrameNanos { }
                startedAt = System.nanoTime()
            }
        }
    }

    private fun buildSeatLayouts(
        environment: ImmersiveEnvironment,
        owned: MutableList<MeshInstancesResource>,
    ): Map<Boolean, Map<String, MeshInstancesResource>> =
        listOf(true, false).associateWith { hero ->
            val tier = if (hero) "hero" else "far"
            environment.seats.associate { seat ->
                val instances = buildImaxSeatInstances(hero, seat)
                val resource = MeshInstancesResource.create("${seat.id}_$tier", instances)
                owned += resource
                resource.toGlobal()
                seat.id to resource
            }
        }

    private suspend fun configureHierarchy(
        entity: Entity,
        ancestorHint: String,
        environment: ImmersiveEnvironment,
        lightmaps: MutableList<PhysicallyBasedMaterial>,
        unlitAccents: MutableList<UnlitAccentSlot>,
        glassSheens: MutableList<GlassSheenSlot>,
        ownedMaterials: MutableList<Material>,
        stats: WireStats,
    ) {
        stats.yieldIfNeeded()
        stats.nodes += entity
        val ownName = runCatching { entity.getName() }.getOrDefault("")
        val fullName = if (ancestorHint.isEmpty()) ownName else "$ancestorHint/$ownName"
        val modelComp = entity.components[ModelComponent::class.java]
        if (modelComp != null) {
            // Contact shadows were traced with the final furniture and seat layout.
            entity.components.set(
                DynamicShadowComponent(
                    castsShadowEnabled = false,
                    receivesShadowEnabled = false,
                    shadowOnlyEnabled = false,
                ),
            )

            val mats = modelComp.materials
            val firstMatName = if (mats.size > 0) extractMaterialName(mats[0]) else ""

            // Hardware GPU-Instanced 2-Tier IMAX Seating (`MeshInstancesResource` — 2 draw calls for 130 seats!)
            if (environment == ImmersiveEnvironment.IMAX_THEATER) {
                val hintLower = "$fullName $firstMatName".lowercase()
                val heroTier = when {
                    "seathero" in hintLower || "seat_hero" in hintLower -> true
                    "seatfar" in hintLower || "seat_far" in hintLower -> false
                    else -> null
                }
                if (heroTier != null) {
                    val layouts = stats.layouts.getValue(heroTier)
                    if (heroTier) {
                        stats.heroSeatInstances = HERO_SEATS
                    } else {
                        stats.farSeatInstances = seatOrder.getValue(environment.defaultSeatId).size - HERO_SEATS
                    }
                    modelComp.meshInstances = layouts.getValue(environment.defaultSeatId)
                    stats.seatBatches += SeatBatch(modelComp, layouts, environment.defaultSeatId)
                }
            }

            for (i in 0 until mats.size) {
                val mat = mats[i]
                val matName = extractMaterialName(mat)
                val maxLod = preferredMaxLod(fullName, matName)
                when (mat) {
                    is PhysicallyBasedMaterial -> {
                        mat.setCullingMode(MaterialCullingMode.BACK)
                        if (isArchitecturalGlass(fullName, matName)) {
                            // One additive draw. Vertex colours separate the faint cool glass
                            // tint from the parallax-correct reflections of the warm fixtures.
                            val glassMat = UnlitMaterial.create(BlendingMode.ADD).apply {
                                setBaseColor(Color4(.105f, .084f, .066f, 1f))
                                setApplyToneMapping(false)
                                setCullingMode(MaterialCullingMode.BACK)
                                setDepthTest(true)
                                setDepthWrite(false)
                            }
                            mats[i] = glassMat
                            ownedMaterials += glassMat
                            glassSheens += GlassSheenSlot(glassMat)
                            stats.glassMats++
                        } else {
                            val wrapMode = if (isTilingMaterial(fullName, matName)) {
                                stats.repeatTiles++
                                SamplerWrapMode.REPEAT
                            } else {
                                SamplerWrapMode.CLAMP_TO_EDGE
                            }
                            val hasNormal = runCatching { mat.getNormalTextureParameter()?.texture ?: mat.getNormalTexture() }.getOrNull() != null
                            if (hasNormal) {
                                mat.setSpecularAntiAliasingVariance(0.18f)
                                mat.setSpecularAntiAliasingThreshold(0.16f)
                            }
                            applyPbrSamplers(mat, wrapMode, maxLod)
                            val roomLight = mat.getEmissiveTextureParameter()
                            if (roomLight?.uvIndex == 1) {
                                lightmaps += mat
                                if (environment == ImmersiveEnvironment.HIGH_RISE_CINEMA &&
                                    (fullName.contains("PH_TripoSofa", true) || matName.contains("P2_ph_sofa", true))
                                ) {
                                    // The UV1 bake includes the actual colour and light hitting the
                                    // leather. Keep both materials alive when the SDK detaches either.
                                    mat.toGlobal()
                                    ownedMaterials += mat
                                    val back = UnlitMaterial.create(BlendingMode.OPAQUE)
                                    back.toGlobal()
                                    ownedMaterials += back
                                    back.setApplyToneMapping(false)
                                    back.setCullingMode(MaterialCullingMode.BACK)
                                    back.setBaseColorTextureParameter(roomLight)
                                    unlitAccents += UnlitAccentSlot(
                                        back, Color4(1f, 1f, 1f, 1f), EnvironmentDimRole.DIFFUSE,
                                    )
                                    stats.sofa = SofaFinish(modelComp, i, mat, back)
                                }
                            }
                            stats.pbrMats++
                        }
                    }
                    is UnlitMaterial -> {
                        mat.setApplyToneMapping(false)
                        mat.setCullingMode(MaterialCullingMode.BACK)
                        applyUnlitSampler(mat, SamplerWrapMode.CLAMP_TO_EDGE, maxLod)
                        val authoredBase = runCatching { mat.getBaseColor() }.getOrElse { Color4(1f, 1f, 1f, 1f) }
                        unlitAccents += UnlitAccentSlot(
                            material = mat,
                            baseColor = authoredBase,
                            role = classifyUnlitRole(fullName, matName),
                        )
                    }
                }
            }
        }
        entity.getChildren().forEach { child ->
            configureHierarchy(
                entity = child,
                ancestorHint = fullName,
                environment = environment,
                lightmaps = lightmaps,
                unlitAccents = unlitAccents,
                glassSheens = glassSheens,
                ownedMaterials = ownedMaterials,
                stats = stats,
            )
        }
    }

    private fun configureRoomLightsForEnvironment(environment: ImmersiveEnvironment) {
        val lighting = environment.lighting
        val screen = environment.screen

        // Re-emit the merged light after each model swap, even with identical movie colours.
        lastSentLumens = -1f
        lastSentSteerX = Float.NaN
        lastMovieWeight = Float.NaN

        // Light 1: Architectural directional key
        archKeyLightEntity.components[TransformComponent::class.java]?.setQuaternion(
            quatForForwardDirection(lighting.keyDirX, lighting.keyDirY, lighting.keyDirZ),
        )
        archKeyLightEntity.components[DirectionalLightComponent::class.java]?.apply {
            color = Color4(lighting.keyColorR, lighting.keyColorG, lighting.keyColorB, 1f)
            castsShadowEnabled = false
        }

        // Light 2: Twilight / sconce directional rim
        archRimLightEntity.components[TransformComponent::class.java]?.setQuaternion(
            quatForForwardDirection(lighting.rimDirX, lighting.rimDirY, lighting.rimDirZ),
        )
        archRimLightEntity.components[DirectionalLightComponent::class.java]?.apply {
            color = Color4(lighting.rimColorR, lighting.rimColorG, lighting.rimColorB, 1f)
            castsShadowEnabled = false
        }

        // Light 3: Forward-pointing live movie-screen light (Directional in rooms, bounded Spot in Void)
        val pitchRad = (lighting.screenPitchDownDeg.toDouble() * PI / 180.0).toFloat()
        screenMovieDirLightEntity.enabled = false
        screenMovieSpotLightEntity.enabled = false
        if (lighting.screenUsesDirectionalLight) {
            screenMovieDirLightEntity.components[TransformComponent::class.java]?.setQuaternion(
                quatForForwardDirection(0f, -sin(pitchRad), cos(pitchRad)),
            )
        } else {
            screenMovieSpotLightEntity.components[TransformComponent::class.java]?.apply {
                setPosition(Vector3(screen.centerX, screen.centerY + 0.12f, screen.centerZ + 0.25f))
                setQuaternion(quatForForwardDirection(0f, -sin(pitchRad), cos(pitchRad)))
            }
            screenMovieSpotLightEntity.components[SpotLightComponent::class.java]?.apply {
                attenuationRadius = lighting.screenLightRadius
                innerAngle = lighting.screenInnerAngleDeg
                outerAngle = lighting.screenOuterAngleDeg
                castsShadowEnabled = false
            }
        }

        // Void-only subtle obsidian ambient floor SpotLight
        if (lighting.voidAmbientSpotLumens > 0f) {
            val voidPitch = (24.0 * PI / 180.0).toFloat()
            voidAmbientSpotEntity.components[TransformComponent::class.java]?.apply {
                setPosition(Vector3(0f, 2.35f, screen.centerZ + 0.35f))
                setQuaternion(quatForForwardDirection(0f, -sin(voidPitch), cos(voidPitch)))
            }
            voidAmbientSpotEntity.components[SpotLightComponent::class.java]?.apply {
                color = Color4(0.68f, 0.78f, 0.96f, 1f)
                attenuationRadius = lighting.voidAmbientSpotRadius
                innerAngle = 32f
                outerAngle = 62f
                castsShadowEnabled = false
            }
        }
    }

    /**
     * Switching rooms fades only the architecture. The movie, its captions,
     * the HUD and the playback clock do not participate in the light fade.
     * A new selection can reverse it at the current brightness.
     */
    suspend fun fadeRoom(reveal: Boolean, curtain: CinemaCurtain?) {
        val rig = activeRig ?: return
        val target = if (reveal) 1f else 0f
        if (roomVisibility == target || !roomVisible || disposed) return
        val duration = if (reveal) CinemaHandoff.SWITCH_IN_MS else CinemaHandoff.SWITCH_OUT_MS
        animate(roomVisibility, target, animationSpec = tween(duration)) { value, _ ->
            if (activeRig === rig && roomVisible && !disposed) {
                roomVisibility = value
                curtain?.unfold(value, roomOnly = true)
                applyLightingAndBrightness(rig, currentEnvBrightness, fadeOnly = true)
            }
        }
    }

    private fun applyLightingAndBrightness(
        rig: LoadedSceneRig,
        brightness: Float,
        fadeOnly: Boolean = false,
    ) {
        val env = rig.environment
        val lighting = env.lighting

        // Keep the same probe bound throughout the fade. Only its exposure changes.
        val gain = roomGain
        if (rig.iblTexture != null) {
            stageIblEntity.components[StageEnvironmentLightingComponent::class.java]?.apply {
                if (boundProbe !== rig.iblTexture) {
                    source = ImageBasedLightSource.Single(rig.iblTexture)
                    boundProbe = rig.iblTexture
                    rotation = currentRootQuat
                }
                intensityExponent = computeIblExponent(lighting.iblBaseExponent, brightness, gain)
            }
        } else if (boundProbe != null) {
            stageIblEntity.components[StageEnvironmentLightingComponent::class.java]?.apply {
                source = ImageBasedLightSource.None
                boundProbe = null
                intensityExponent = 0f
            }
        }

        // 2. Shadow-free architectural directional key:
        //    - In Directional-movie rooms (Penthouse & IMAX), we merge ambient key + live movie light
        //      into ONE single fast-path DirectionalLight (`screenMovieDirLightEntity`) to avoid
        //      Filament's multi-light PBR loop (~1.5ms saved/frame!), so `archKeyLightEntity` stays off.
        //    - In non-directional rooms, `archKeyLightEntity` drives optional directional fill.
        val keyGain = gain * computeDirectLightGain(brightness, isTwilightRim = false)
        val keyActive = !lighting.screenUsesDirectionalLight && lighting.keyLightLux > 0.5f && keyGain > 0.005f
        archKeyLightEntity.enabled = keyActive
        if (keyActive) {
            archKeyLightEntity.components[DirectionalLightComponent::class.java]?.intensity =
                lighting.keyLightLux * keyGain
        }

        val isPenthouseTwilight = env == ImmersiveEnvironment.HIGH_RISE_CINEMA
        val rimGain = gain * computeDirectLightGain(brightness, isTwilightRim = isPenthouseTwilight)
        val rimActive = lighting.rimLightLux > 0.5f && rimGain > 0.005f
        archRimLightEntity.enabled = rimActive
        if (rimActive) {
            archRimLightEntity.components[DirectionalLightComponent::class.java]?.intensity =
                lighting.rimLightLux * rimGain
        }

        // The cached light is always in unattenuated units. A paused movie
        // must fade too, even when its samples stop changing.
        rig.reflection?.setRoomGain(gain)
        if (fadeOnly) {
            if (lastSentLumens > 0f) {
                if (lighting.screenUsesDirectionalLight) {
                    screenMovieDirLightEntity.components[DirectionalLightComponent::class.java]?.intensity =
                        lastSentLumens * gain
                } else {
                    screenMovieSpotLightEntity.components[SpotLightComponent::class.java]?.intensity =
                        lastSentLumens * gain
                }
            }
            applyDiffuseBounce(rig, force = true)
        } else if (lighting.screenUsesDirectionalLight) {
            applyMovieScreenLight(env, immediateCull = false)
        }

        // 3. Void-only subtle ambient obsidian floor SpotLight
        val voidActive = lighting.voidAmbientSpotLumens > 0.5f && keyGain > 0.005f
        voidAmbientSpotEntity.enabled = voidActive
        if (voidActive) {
            voidAmbientSpotEntity.components[SpotLightComponent::class.java]?.intensity =
                lighting.voidAmbientSpotLumens * keyGain
        }

        // The irradiance bakes contain colour, not emission from the movie. Change only their
        // multiplier on dimmer updates. The same maps and samplers remain bound throughout.
        if (rig.lightmaps.isNotEmpty()) {
            val multiplier = Color4(keyGain, keyGain, keyGain, 1f)
            for (material in rig.lightmaps) material.setEmissiveColor(multiplier)
        }

        // The skyline and the bulbs remain visible after dimming the house lights.
        for (slot in rig.unlitAccents) {
            if (slot.role == EnvironmentDimRole.DIFFUSE || slot.role == EnvironmentDimRole.UPHOLSTERY) continue
            val level = gain * computeUnlitAccentGain(brightness, slot.role)
            slot.material.setBaseColor(
                Color4(
                    (slot.baseColor.red * level).coerceAtLeast(0f),
                    (slot.baseColor.green * level).coerceAtLeast(0f),
                    (slot.baseColor.blue * level).coerceAtLeast(0f),
                    slot.baseColor.alpha,
                ),
            )
        }
        applyGlassSheen(rig, brightness, force = fadeOnly)
    }

    private fun applyDiffuseBounce(rig: LoadedSceneRig, force: Boolean = false) {
        if (rig.environment == ImmersiveEnvironment.VOID_CINEMA) return
        val energy = smoothLumens / rig.environment.lighting.screenPeakIntensity
        val wallBounce = if (rig.environment == ImmersiveEnvironment.IMAX_THEATER) .24f else .42f
        for (slot in rig.unlitAccents) {
            val film = when (slot.role) {
                EnvironmentDimRole.DIFFUSE -> energy * wallBounce
                EnvironmentDimRole.UPHOLSTERY -> energy * 1.10f
                else -> continue
            }
            val house = computeUnlitAccentGain(currentEnvBrightness, slot.role)
            val r = slot.baseColor.red * (house + film * smoothR)
            val g = slot.baseColor.green * (house + film * smoothG)
            val b = slot.baseColor.blue * (house + film * smoothB)
            if (!force && abs(r - slot.lastR) + abs(g - slot.lastG) + abs(b - slot.lastB) < COLOR_SEND_EPSILON) continue
            val gain = roomGain
            slot.material.setBaseColor(Color4(r * gain, g * gain, b * gain, slot.baseColor.alpha))
            slot.lastR = r
            slot.lastG = g
            slot.lastB = b
        }
    }

    private fun applyGlassSheen(rig: LoadedSceneRig, brightness: Float, force: Boolean = false) {
        if (rig.glassSheens.isEmpty()) return
        val ambient = (0.35f + 0.65f * brightness.coerceIn(0.15f, 1.35f)).coerceIn(0.35f, 1.15f)
        val movieNorm = if (rig.environment.lighting.screenPeakIntensity > 0f) {
            (smoothLumens / rig.environment.lighting.screenPeakIntensity).coerceIn(0f, 1f)
        } else {
            0f
        }
        val r = .105f * ambient + smoothR * movieNorm * .025f
        val g = .084f * ambient + smoothG * movieNorm * .025f
        val b = .066f * ambient + smoothB * movieNorm * .025f
        for (slot in rig.glassSheens) {
            if (force || abs(r - slot.lastR) + abs(g - slot.lastG) + abs(b - slot.lastB) >= 0.004f || slot.lastR < 0f) {
                slot.lastR = r
                slot.lastG = g
                slot.lastB = b
                // PH_WindowGlass stores a much lower tint for the panes than
                // for the reflected ceiling lamps. Preserve that ratio through
                // the room fade without washing out the unlit night sky.
                val gain = roomGain * GLASS_REFLECTION_GAIN
                slot.material.setBaseColor(Color4(r * gain, g * gain, b * gain, 1f))
            }
        }
    }

    private fun disableAllCinemaLightsAndIbl() {
        archKeyLightEntity.enabled = false
        archRimLightEntity.enabled = false
        screenMovieDirLightEntity.enabled = false
        screenMovieSpotLightEntity.enabled = false
        voidAmbientSpotEntity.enabled = false
        stageIblEntity.components[StageEnvironmentLightingComponent::class.java]?.apply {
            source = ImageBasedLightSource.None
            boundProbe = null
            intensityExponent = 0f
        }
    }

    private fun zeroMovieScreenLight(immediateCull: Boolean) {
        activeRig?.reflection?.hide()
        smoothR = 0f
        smoothG = 0f
        smoothB = 0f
        smoothLumens = 0f
        smoothSteerX = 0f
        val rig = activeRig?.takeIf { roomVisible } ?: run {
            screenMovieDirLightEntity.enabled = false
            screenMovieSpotLightEntity.enabled = false
            return
        }
        applyMovieScreenLight(rig.environment, immediateCull = immediateCull)
    }

    private fun applyMovieScreenLight(environment: ImmersiveEnvironment, immediateCull: Boolean) {
        val lighting = environment.lighting
        val isDir = lighting.screenUsesDirectionalLight
        val activeEntity = if (isDir) screenMovieDirLightEntity else screenMovieSpotLightEntity
        val inactiveEntity = if (isDir) screenMovieSpotLightEntity else screenMovieDirLightEntity
        if (inactiveEntity.selfEnabled) inactiveEntity.enabled = false

        if (isDir) {
            // Single-Directional-Light Fast Path (ZERO multi-light loop in Filament!):
            // Blends warm architectural key (when movie is dark/off) smoothly into vivid
            // live-steered movie-screen light (when movie is active) using ONE single light!
            val keyGain = computeDirectLightGain(currentEnvBrightness, isTwilightRim = false)
            val baseKeyLux = lighting.keyLightLux * keyGain
            val movieLux = if (smoothLumens > MIN_ACTIVE_LUX) smoothLumens else 0f
            val totalLux = (baseKeyLux * 0.65f + movieLux).coerceAtLeast(0f)

            if (totalLux > MIN_ACTIVE_LUX) {
                darkTicks = 0
                if (!activeEntity.selfEnabled) activeEntity.enabled = true
                val movieWeight = (movieLux / (baseKeyLux * 0.65f + movieLux + 1e-3f)).coerceIn(0f, 1f)
                val mixR = lighting.keyColorR * (1f - movieWeight) + smoothR * movieWeight
                val mixG = lighting.keyColorG * (1f - movieWeight) + smoothG * movieWeight
                val mixB = lighting.keyColorB * (1f - movieWeight) + smoothB * movieWeight

                val colorDelta = abs(mixR - lastSentR) + abs(mixG - lastSentG) + abs(mixB - lastSentB)
                val intensityDelta = abs(totalLux - lastSentLumens)
                if (colorDelta >= COLOR_SEND_EPSILON || intensityDelta >= LUX_SEND_EPSILON || lastSentLumens < 0f) {
                    lastSentR = mixR
                    lastSentG = mixG
                    lastSentB = mixB
                    lastSentLumens = totalLux
                    activeEntity.components[DirectionalLightComponent::class.java]?.apply {
                        color = Color4(mixR, mixG, mixB, 1f)
                        intensity = totalLux * roomGain
                    }
                }
                val blendSteer = smoothSteerX * movieWeight
                // Fades on a centred shot change pitch even when horizontal steering is zero.
                if (lastSentSteerX.isNaN() || abs(blendSteer - lastSentSteerX) >= STEER_SEND_EPSILON ||
                    lastMovieWeight.isNaN() || abs(movieWeight - lastMovieWeight) >= STEER_SEND_EPSILON
                ) {
                    lastMovieWeight = movieWeight
                    lastSentSteerX = blendSteer
                    val pitchRad = (lighting.screenPitchDownDeg.toDouble() * PI / 180.0).toFloat()
                    val yawRad = (blendSteer * -20.0 * PI / 180.0).toFloat()
                    val cosP = cos(pitchRad)
                    val mDx = sin(yawRad) * cosP
                    val mDy = -sin(pitchRad)
                    val mDz = cos(yawRad) * cosP
                    val dx = lighting.keyDirX * (1f - movieWeight) + mDx * movieWeight
                    val dy = lighting.keyDirY * (1f - movieWeight) + mDy * movieWeight
                    val dz = lighting.keyDirZ * (1f - movieWeight) + mDz * movieWeight
                    activeEntity.components[TransformComponent::class.java]?.setQuaternion(
                        quatForForwardDirection(dx, dy, dz),
                    )
                }
            } else {
                if (lastSentLumens != 0f) {
                    lastSentLumens = 0f
                    activeEntity.components[DirectionalLightComponent::class.java]?.intensity = 0f
                }
                if (activeEntity.selfEnabled) activeEntity.enabled = false
            }
            activeRig?.let {
                applyGlassSheen(it, currentEnvBrightness)
                applyDiffuseBounce(it)
            }
            return
        }

        val minActive = MIN_ACTIVE_LUMENS
        val sendEps = LUMEN_SEND_EPSILON
        val active = smoothLumens > minActive
        if (active) {
            darkTicks = 0
            if (!activeEntity.selfEnabled) {
                activeEntity.enabled = true
            }
            val colorDelta = abs(smoothR - lastSentR) + abs(smoothG - lastSentG) + abs(smoothB - lastSentB)
            val intensityDelta = abs(smoothLumens - lastSentLumens)
            if (colorDelta >= COLOR_SEND_EPSILON || intensityDelta >= sendEps || lastSentLumens < 0f) {
                lastSentR = smoothR
                lastSentG = smoothG
                lastSentB = smoothB
                lastSentLumens = smoothLumens
                activeEntity.components[SpotLightComponent::class.java]?.apply {
                    color = Color4(smoothR, smoothG, smoothB, 1f)
                    intensity = smoothLumens * roomGain
                }
            }
            if (lastSentSteerX.isNaN() || abs(smoothSteerX - lastSentSteerX) >= STEER_SEND_EPSILON) {
                lastSentSteerX = smoothSteerX
                val screen = environment.screen
                val offsetX = screen.centerX + smoothSteerX * (screen.maxWidth * 0.26f)
                activeEntity.components[TransformComponent::class.java]?.setPosition(
                    Vector3(offsetX, screen.centerY + 0.12f, screen.centerZ + 0.25f),
                )
            }
        } else {
            if (lastSentLumens != 0f) {
                lastSentLumens = 0f
                activeEntity.components[SpotLightComponent::class.java]?.intensity = 0f
            }
            if (immediateCull) {
                darkTicks = DARK_CULL_TICKS
            } else if (darkTicks < DARK_CULL_TICKS) {
                darkTicks++
            }
            if (darkTicks >= DARK_CULL_TICKS && activeEntity.selfEnabled) {
                activeEntity.enabled = false
            }
        }
        activeRig?.let { applyGlassSheen(it, currentEnvBrightness) }
    }

    private fun extractMaterialName(mat: Material): String = when (mat) {
        is UnlitMaterial -> runCatching { mat.getName() }.getOrDefault("")
        is PhysicallyBasedMaterial -> runCatching { mat.getName() }.getOrDefault("")
        else -> ""
    }

    private fun applyPbrSamplers(mat: PhysicallyBasedMaterial, wrapMode: SamplerWrapMode, baseColorMaxLod: Int) {
        val baseColorSampler = createSharpSampler(wrapMode, baseColorMaxLod)
        // Normal & ORM maps MUST use full trilinear mipmaps (lodMax=12) for physical specular AA
        // and high Adreno L1/L2 texture cache hit rates (zero cache thrashing on dual-4K eyes!).
        val dataMapSampler = createSharpSampler(wrapMode, maxLod = 12)
        // Unique room-layout UV1 contact shadow AO (`TEXCOORD_1`) MUST clamp to edge even on REPEAT tiling materials!
        val uv1ClampSampler = createSharpSampler(SamplerWrapMode.CLAMP_TO_EDGE, maxLod = 12)
        fun updateParam(
            getter: () -> MaterialTextureParameter?,
            fallbackTex: () -> TextureResource?,
            setter: (MaterialTextureParameter) -> Unit,
            defaultSampler: MaterialTextureSampler,
        ) {
            val existing = runCatching { getter() }.getOrNull()
            val tex = existing?.texture ?: runCatching { fallbackTex() }.getOrNull() ?: return
            val uvIdx = existing?.uvIndex ?: 0
            val chosenSampler = if (uvIdx != 0) uv1ClampSampler else defaultSampler
            runCatching {
                setter(
                    MaterialTextureParameter(
                        texture = tex,
                        sampler = chosenSampler,
                        uvIndex = uvIdx,
                    ),
                )
            }
        }
        updateParam(mat::getBaseColorTextureParameter, mat::getBaseColorTexture, mat::setBaseColorTextureParameter, baseColorSampler)
        updateParam(mat::getNormalTextureParameter, mat::getNormalTexture, mat::setNormalTextureParameter, dataMapSampler)
        updateParam(mat::getRoughnessTextureParameter, mat::getRoughnessTexture, mat::setRoughnessTextureParameter, dataMapSampler)
        updateParam(mat::getMetallicTextureParameter, mat::getMetallicTexture, mat::setMetallicTextureParameter, dataMapSampler)
        updateParam(mat::getEmissiveTextureParameter, mat::getEmissiveTexture, mat::setEmissiveTextureParameter, uv1ClampSampler)
        updateParam(mat::getAmbientOcclusionTextureParameter, mat::getAmbientOcclusionTexture, mat::setAmbientOcclusionTextureParameter, dataMapSampler)
    }

    private fun applyUnlitSampler(mat: UnlitMaterial, wrapMode: SamplerWrapMode, maxLod: Int) {
        val existing = runCatching { mat.getBaseColorTextureParameter() }.getOrNull()
        val tex = existing?.texture ?: runCatching { mat.getBaseColorTexture() }.getOrNull() ?: return
        runCatching {
            mat.setBaseColorTextureParameter(
                MaterialTextureParameter(
                    texture = tex,
                    sampler = createSharpSampler(wrapMode, maxLod),
                    uvIndex = existing?.uvIndex ?: 0,
                ),
            )
        }
    }

    private fun createSharpSampler(wrapMode: SamplerWrapMode, maxLod: Int): MaterialTextureSampler =
        MaterialTextureSampler().apply {
            minFilter = SamplerMinFilter.LINEAR_MIPMAP_LINEAR
            magFilter = SamplerMagFilter.LINEAR
            sWrapMode = wrapMode
            tWrapMode = wrapMode
            lodMin = 0
            lodMax = maxLod
        }

    private fun isTilingMaterial(entityName: String, matName: String): Boolean {
        val combined = "$entityName $matName".lowercase()
        return "_tile_" in combined || "tile_" in combined
    }

    private fun isArchitecturalGlass(entityName: String, matName: String): Boolean {
        val combined = "$entityName $matName".lowercase()
        return "windowglass" in combined
    }

    private fun classifyUnlitRole(entityName: String, matName: String): EnvironmentDimRole {
        val combined = "$entityName $matName".lowercase()
        return when {
            "skyline" in combined -> EnvironmentDimRole.SKYLINE
            "seatfar" in combined || "seat_far" in combined -> EnvironmentDimRole.UPHOLSTERY
            "diffuse_" in combined || "imax_clouds" in combined || "imax_baffles" in combined ->
                EnvironmentDimRole.DIFFUSE
            else -> EnvironmentDimRole.ACCENT_LED
        }
    }

    private fun preferredMaxLod(entityName: String, matName: String): Int {
        val combined = "$entityName $matName".lowercase()
        return when {
            "exitsign" in combined -> 2
            "skyline" in combined -> NIGHT_MAX_LOD
            else -> 12
        }
    }

    companion object {
        private const val TAG = "ImmersiveCinemaRig"
        private const val NIGHT_ASSET = "environments/victoria_peak.ktx"
        private const val NIGHT_MAX_LOD = 13
        private const val GLASS_REFLECTION_GAIN = 2.8f

        internal fun usesBakedSofa(seat: ImmersiveSeat): Boolean = seat.id == "ph_rear_bar"
        private const val SMOOTHING_ALPHA = 0.28f
        private const val STEER_SMOOTHING_ALPHA = 0.16f
        private const val MIN_ACTIVE_LUMENS = 25f
        private const val MIN_ACTIVE_LUX = 6f
        private const val COLOR_SEND_EPSILON = 0.012f
        private const val LUMEN_SEND_EPSILON = 45f
        private const val LUX_SEND_EPSILON = 12f
        private const val STEER_SEND_EPSILON = 0.03f
        private const val DARK_CULL_TICKS = 6

        // Exact IMAX auditorium seating layout (matches build_imax_theater.py 1:1!)
        internal const val IMAX_NUM_ROWS = 10
        internal const val IMAX_SEATS_PER_ROW = 13
        internal const val IMAX_SEAT_PITCH_X = 0.94f
        internal const val IMAX_ROW_START_Z = -3.60f
        internal const val IMAX_ROW_PITCH_Z = 1.48f

        internal fun imaxRiserY(row: Int): Float = 0.30f + row * 0.45f + 0.025f * (row * row)

        internal fun imaxRowZ(row: Int): Float = IMAX_ROW_START_Z + row * IMAX_ROW_PITCH_Z

        private const val ROOM_SELECTION_DELAY_MS = 150L
        private const val HERO_SEATS = 16

        // Four fixed layouts, ordered by actual distance from the selected eye to the headrest.
        // Avoid per-frame LOD changes while the viewer moves their head or watches subtitles.
        private val seatOrder by lazy {
            val room = ImmersiveEnvironment.IMAX_THEATER
            room.seats.associate { seat ->
                val indices = 0 until IMAX_NUM_ROWS * IMAX_SEATS_PER_ROW
                seat.id to indices.sortedBy { index ->
                    val row = index / IMAX_SEATS_PER_ROW
                    val col = index % IMAX_SEATS_PER_ROW - IMAX_SEATS_PER_ROW / 2
                    val dx = col * IMAX_SEAT_PITCH_X - seat.eyeX
                    val dy = imaxRiserY(row) + 1.0f - seat.eyeY
                    val dz = imaxRowZ(row) - seat.eyeZ
                    dx * dx + dy * dy + dz * dz
                }.toIntArray()
            }
        }

        internal fun isImaxHeroSeatSlot(
            row: Int,
            col: Int,
            seatId: String = ImmersiveEnvironment.IMAX_THEATER.defaultSeatId,
        ): Boolean {
            val index = row * IMAX_SEATS_PER_ROW + col + IMAX_SEATS_PER_ROW / 2
            return seatOrder.getValue(seatId).indexOf(index) in 0 until HERO_SEATS
        }

        // The headset can rotate into its own headrest. Lower just that back on its
        // existing floor pivot, leaving both instance batches and all 130 seats intact.
        internal fun imaxSeatScaleY(row: Int, col: Int, seat: ImmersiveSeat): Float =
            if (abs(col * IMAX_SEAT_PITCH_X - seat.eyeX) < IMAX_SEAT_PITCH_X * .5f &&
                abs(imaxRowZ(row) - seat.eyeZ) < IMAX_ROW_PITCH_Z * .5f
            ) {
                // P2 mesh height is 1.11 m. Rake and eye height differ at each seat.
                (seat.eyeY - imaxRiserY(row) - .365f) / 1.11f
            } else 1f

        private fun buildImaxSeatInstances(
            heroTier: Boolean,
            seat: ImmersiveSeat,
        ): List<MeshInstancesResource.Instance> {
            val halfN = IMAX_SEATS_PER_ROW / 2
            // Submit near chairs first. A headrest can reject most of the upholstery
            // behind it before shading, especially when looking down from the back.
            val order = seatOrder.getValue(seat.id)
            val first = if (heroTier) 0 else HERO_SEATS
            val end = if (heroTier) HERO_SEATS else order.size
            return List(end - first) { i ->
                val index = order[first + i]
                val row = index / IMAX_SEATS_PER_ROW
                val col = index % IMAX_SEATS_PER_ROW - halfN
                MeshInstancesResource.Instance(
                    "imax_${if (heroTier) "hero" else "far"}_${row}_${col}",
                    Transform(
                        Vector3(col * IMAX_SEAT_PITCH_X, imaxRiserY(row), imaxRowZ(row)),
                        Quat.identity(),
                        Vector3(1f, imaxSeatScaleY(row, col, seat), 1f),
                    ),
                )
            }
        }

        /**
         * Maps user `环境氛围亮度` (`0.15..1.35`, default `1.0`) to Stage HDR IBL EV stops.
         * Dims steeply below `1.0` for deep movie-theater darkness while staying highlight-safe above `1.0`.
         */
        internal fun computeIblExponent(baseExponent: Float, brightness: Float, roomGain: Float = 1f): Float {
            val b = brightness.coerceIn(0.15f, 1.35f)
            val gain = if (b <= 1.0f) {
                b.pow(1.65f).coerceAtLeast(0.035f)
            } else {
                1.0f + (b - 1.0f) * 1.15f
            }
            if (roomGain <= 0f) return -12f
            val evDelta = (ln((gain * roomGain).toDouble()) / ln(2.0)).toFloat()
            return (baseExponent + evDelta).coerceIn(-12f, 12f)
        }

        /**
         * Linear intensity multiplier for shadow-free architectural directional lights.
         * Exterior blue-hour city twilight retains a soft ambient floor when indoor lights dim.
         */
        internal fun computeDirectLightGain(brightness: Float, isTwilightRim: Boolean): Float {
            val b = brightness.coerceIn(0.15f, 1.35f)
            return if (isTwilightRim) {
                (0.28f + 0.72f * b).coerceIn(0.35f, 1.25f)
            } else if (b <= 1.0f) {
                b.pow(1.70f)
            } else {
                1.0f + (b - 1.0f) * 1.15f
            }
        }

        /**
         * Linear gain for the baked surfaces, exterior and practical lights.
         */
        internal fun computeUnlitAccentGain(brightness: Float, role: EnvironmentDimRole): Float {
            val b = brightness.coerceIn(0.15f, 1.35f)
            return when (role) {
                EnvironmentDimRole.DIFFUSE -> computeDirectLightGain(b, isTwilightRim = false)
                EnvironmentDimRole.UPHOLSTERY -> .58f * computeDirectLightGain(b, isTwilightRim = false)
                EnvironmentDimRole.SKYLINE -> 1f
                EnvironmentDimRole.ACCENT_LED -> if (b <= 1.0f) {
                    (0.18f + 0.82f * b.pow(1.25f)).coerceIn(0.18f, 1.0f)
                } else {
                    (1.0f + (b - 1.0f) * 0.48f).coerceAtMost(1.18f)
                }
            }
        }

        /**
         * Computes live color, luminous flux (lumens), and horizontal steering `[-1, +1]`
         * for the forward-pointing real-time movie-screen SpotLight from 4-edge GPU readback.
         */
        internal fun computeMovieScreenLight(
            sample: AmbientLightSample,
            peakLumens: Float,
            videoBrightness: Float,
            intensityScale: Float,
        ): MovieScreenLightState {
            val scale = intensityScale.coerceIn(0f, 1.5f)
            if (scale <= 0.005f || peakLumens <= 0f) return MovieScreenLightState()

            // Blend 4 screen edges (weighting Left, Right, and Bottom slightly higher for floor/table reflections)
            val rawR = (sample.left.r * 0.30f + sample.right.r * 0.30f + sample.bottom.r * 0.25f + sample.top.r * 0.15f).coerceIn(0f, 1f)
            val rawG = (sample.left.g * 0.30f + sample.right.g * 0.30f + sample.bottom.g * 0.25f + sample.top.g * 0.15f).coerceIn(0f, 1f)
            val rawB = (sample.left.b * 0.30f + sample.right.b * 0.30f + sample.bottom.b * 0.25f + sample.top.b * 0.15f).coerceIn(0f, 1f)

            val luma = 0.2126f * rawR + 0.7152f * rawG + 0.0722f * rawB
            if (luma <= 0.025f) return MovieScreenLightState()

            val activeLuma = ((luma - 0.025f) / 0.975f).coerceIn(0f, 1f)
            val response = activeLuma.pow(0.78f)
            val vidGain = videoBrightness.coerceIn(0.5f, 1.4f)
            val lumens = (peakLumens * response * scale * vidGain).coerceIn(0f, peakLumens * 1.45f)

            // Normalize chromaticity with gentle saturation preservation (never clips to flat white!)
            val maxC = maxOf(rawR, rawG, rawB, 1e-4f)
            val nr = rawR / maxC
            val ng = rawG / maxC
            val nb = rawB / maxC
            val normLuma = 0.2126f * nr + 0.7152f * ng + 0.0722f * nb
            val satBoost = 1.24f
            val cr = (normLuma + (nr - normLuma) * satBoost).coerceIn(0.04f, 1f)
            val cg = (normLuma + (ng - normLuma) * satBoost).coerceIn(0.04f, 1f)
            val cb = (normLuma + (nb - normLuma) * satBoost).coerceIn(0.04f, 1f)

            val leftLuma = 0.2126f * sample.left.r + 0.7152f * sample.left.g + 0.0722f * sample.left.b
            val rightLuma = 0.2126f * sample.right.r + 0.7152f * sample.right.g + 0.0722f * sample.right.b
            val steerX = ((rightLuma - leftLuma) / (leftLuma + rightLuma + 0.12f)).coerceIn(-1f, 1f)

            return MovieScreenLightState(r = cr, g = cg, b = cb, lumens = lumens, steerX = steerX)
        }

        /**
         * Builds a unit quaternion whose local `-Z` axis aligns with `(dx, dy, dz)` —
         * the emission direction convention of PICO `DirectionalLightComponent` & `SpotLightComponent`.
         */
        internal fun quatForForwardDirection(dx: Float, dy: Float, dz: Float): Quat {
            val len = sqrt(dx * dx + dy * dy + dz * dz)
            if (!len.isFinite() || len < 1e-5f) return Quat.identity()
            // Local +Z points opposite to light emit direction (-Z)!
            val zx = -dx / len
            val zy = -dy / len
            val zz = -dz / len

            val upX: Float
            val upY: Float
            val upZ: Float
            if (abs(zy) > 0.99f) {
                upX = 0f
                upY = 0f
                upZ = if (zy > 0f) -1f else 1f
            } else {
                upX = 0f
                upY = 1f
                upZ = 0f
            }

            // xAxis = normalize(cross(up, zAxis))
            var xx = upY * zz - upZ * zy
            var xy = upZ * zx - upX * zz
            var xz = upX * zy - upY * zx
            val xLen = sqrt(xx * xx + xy * xy + xz * xz).coerceAtLeast(1e-6f)
            xx /= xLen; xy /= xLen; xz /= xLen

            // yAxis = cross(zAxis, xAxis)
            val yx = zy * xz - zz * xy
            val yy = zz * xx - zx * xz
            val yz = zx * xy - zy * xx

            // Convert right-handed column basis [xAxis, yAxis, zAxis] to unit Quat
            val m00 = xx; val m01 = yx; val m02 = zx
            val m10 = xy; val m11 = yy; val m12 = zy
            val m20 = xz; val m21 = yz; val m22 = zz
            val trace = m00 + m11 + m22
            val qx: Float
            val qy: Float
            val qz: Float
            val qw: Float
            if (trace > 0f) {
                val s = sqrt(trace + 1f) * 2f
                qw = 0.25f * s
                qx = (m21 - m12) / s
                qy = (m02 - m20) / s
                qz = (m10 - m01) / s
            } else if (m00 > m11 && m00 > m22) {
                val s = sqrt(1f + m00 - m11 - m22) * 2f
                qw = (m21 - m12) / s
                qx = 0.25f * s
                qy = (m01 + m10) / s
                qz = (m02 + m20) / s
            } else if (m11 > m22) {
                val s = sqrt(1f + m11 - m00 - m22) * 2f
                qw = (m02 - m20) / s
                qx = (m01 + m10) / s
                qy = 0.25f * s
                qz = (m12 + m21) / s
            } else {
                val s = sqrt(1f + m22 - m00 - m11) * 2f
                qw = (m10 - m01) / s
                qx = (m02 + m20) / s
                qy = (m12 + m21) / s
                qz = 0.25f * s
            }
            val qLen = sqrt(qx * qx + qy * qy + qz * qz + qw * qw).coerceAtLeast(1e-6f)
            return Quat(qx / qLen, qy / qLen, qz / qLen, qw / qLen)
        }
    }
}
