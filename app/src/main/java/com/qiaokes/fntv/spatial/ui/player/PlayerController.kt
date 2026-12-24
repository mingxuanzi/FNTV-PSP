package com.qiaokes.fntv.spatial.ui.player

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.AssetDataSource
import androidx.media3.datasource.DataSource
import com.pico.spatial.core.ecs.video.CypressMediaPlayer
import com.pico.spatial.core.ecs.video.CypressMediaPlayerCallback
import com.pico.spatial.core.ecs.video.CypressMediaPlayerErrorCode
import com.qiaokes.fntv.spatial.data.cache.PlaybackCacheManager
import com.qiaokes.fntv.spatial.data.cache.PlaybackCacheSession
import com.qiaokes.fntv.spatial.data.cache.PlaybackCacheStats
import com.qiaokes.fntv.spatial.data.local.ConfigStore
import com.qiaokes.fntv.spatial.data.remote.FntvOkHttpDataSource
import com.qiaokes.fntv.spatial.data.remote.LocalPlaybackProxy
import com.qiaokes.fntv.spatial.data.remote.PlaybackCacheDataSource
import com.qiaokes.fntv.spatial.data.repository.MediaRepository
import com.qiaokes.fntv.spatial.data.repository.PlaybackPlan
import com.qiaokes.fntv.spatial.domain.model.CloudStorageInfo
import com.qiaokes.fntv.spatial.domain.model.DecoderMode
import com.qiaokes.fntv.spatial.domain.model.ImmersiveEnvironment
import com.qiaokes.fntv.spatial.domain.model.ImmersiveSeat
import com.qiaokes.fntv.spatial.domain.model.PlaybackQualityOption
import com.qiaokes.fntv.spatial.domain.model.SmartSrProfile
import com.qiaokes.fntv.spatial.domain.model.DepthModel
import com.qiaokes.fntv.spatial.domain.model.Stereo3DLevel
import com.qiaokes.fntv.spatial.domain.model.StereoMode
import com.qiaokes.fntv.spatial.domain.model.SubtitleCue
import com.qiaokes.fntv.spatial.domain.model.SubtitleSettings
import com.qiaokes.fntv.spatial.domain.model.SubtitleTrack
import com.qiaokes.fntv.spatial.domain.model.SuperResolutionMode
import com.qiaokes.fntv.spatial.domain.model.VideoFormat
import com.qiaokes.fntv.spatial.domain.model.VrHudPosition
import com.qiaokes.fntv.spatial.domain.model.VrProjectionType
import com.qiaokes.fntv.spatial.domain.usecase.SubtitleParser
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.AmbientLightSample
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.DepthTelemetry
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.PlaybackErrorInfo
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.PlaybackErrorKind
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.SrTelemetry
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.Stereo2D3DPlaybackEngine
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.Stereo2D3DPlaybackListener
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class PlayerPhase {
    IDLE,
    LOADING,
    PREPARED,
    PLAYING,
    PAUSED,
    ENDED,
    ERROR,
}

enum class PlayerPanel {
    CONTROLS,
    ENVIRONMENT,
    SETTINGS,
    AI,
    EPISODES,
    SUBTITLES,
    SOURCES,
    QUALITY,
}

/**
 * High-frequency playback timeline state isolated from [PlayerUiState] so
 * 2.5Hz position polling only recomposes timeline/progress UI and never wakes up
 * window constraints, video surfaces, or action toolbars.
 */
data class PlayerProgressState(
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val canSkipIntro: Boolean = false,
    val canSkipOutro: Boolean = false,
)

data class PlayerUiState(
    val phase: PlayerPhase = PlayerPhase.IDLE,
    val plan: PlaybackPlan? = null,
    val format: VideoFormat = VideoFormat.AUTO,
    val playing: Boolean = false,
    val autoPlayPending: Boolean = false,
    val volume: Float = 0.7f,
    val brightness: Float = 1.0f,
    val hdrBrightness: Float = 0.5f,
    val videoSaturation: Float = 0.5f,
    val videoContrast: Float = 0.5f,
    val highNitsClip: Int = 0,
    val colorVivid: Float = 0.15f,
    val hdrDarkDetail: Boolean = true,
    val highBitDepth: Boolean = true,
    val wideOutput: Boolean = true,
    val spatialAudio: Boolean = false,
    val speed: Float = 1.0f,
    val error: String? = null,
    val subtitleText: String = "",
    val subtitleBitmap: android.graphics.Bitmap? = null,
    val subtitleBitmapPosition: Float = 0f,
    val subtitleBitmapSize: Float = 0f,
    val subtitleBitmapHeight: Float = 0f,
    val subtitle3DDistance: Float = 0.5f,
    val subtitleSettings: SubtitleSettings = SubtitleSettings(),
    val subtitleTracks: List<SubtitleTrack> = emptyList(),
    val selectedSubtitleGuid: String? = null,
    val subtitlesDisabled: Boolean = false,
    val audioTracks: List<com.qiaokes.fntv.spatial.domain.model.AudioTrack> = emptyList(),
    val selectedAudioGuid: String? = null,
    val panel: PlayerPanel = PlayerPanel.CONTROLS,
    val hudVisible: Boolean = true,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val endedWithNext: Boolean = false,
    val screenScale: Float = 1.0f,
    val vrFov: Float = 180f,
    val vrScreenDistance: Float = 20f,
    val vrProjection: VrProjectionType = VrProjectionType.ERP,
    val vrHudPosition: VrHudPosition = VrHudPosition.Home,
    val cinemaMode: Boolean = true,
    val immersiveEnvironment: ImmersiveEnvironment = ImmersiveEnvironment.DEFAULT,
    val immersiveSeatId: String = ImmersiveEnvironment.DEFAULT.defaultSeatId,
    val immersiveEnvBrightness: Float = 1.0f,
    val screenLightIntensity: Float = 1.0f,
    val autoSkip: Boolean = true,
    val forceHevcToH264: Boolean = false,
    val forceSdr: Boolean = true,
    val decoderMode: DecoderMode = DecoderMode.HARDWARE,
    val showVideoDetails: Boolean = false,
    val dolbyVision: Boolean = false,
    val useNasLocal: Boolean = false,
    val playbackCacheEnabled: Boolean = true,
    val playbackCacheCapacityGb: Int = 5,
    val stereo3DLevel: Stereo3DLevel = Stereo3DLevel.OFF,
    val depthModel: DepthModel = DepthModel.DEFAULT,
    val superResolutionMode: SuperResolutionMode = SuperResolutionMode.OFF,
    val smartSrProfile: SmartSrProfile = SmartSrProfile.CINEMA,
    val colorPipelineLabel: String = "",
    val locked: Boolean = false,
    val backendGeneration: Int = 0,
) {
    /** True when real-time AI 2D-to-3D stereo rendering is active. */
    val ai2dTo3dActive: Boolean
        get() = stereo3DLevel.isEnabled && !effectiveFormat().isImmersive

    /** True when playback runs on our Media3 ExoPlayer engine (flat GPU cinema OR zero-copy 8K VR). */
    val usesCinemaEngine: Boolean
        get() = effectiveFormat() != VideoFormat.MV_HEVC_3D

    /** VR always needs a dome, even when flat movies use the system room. */
    val shouldUseStage: Boolean
        get() = cinemaMode || effectiveFormat().isImmersive

    val isImmersiveCinemaActive: Boolean
        get() = cinemaMode && !effectiveFormat().isImmersive

    /** Active viewing seat inside [immersiveEnvironment]. */
    val currentImmersiveSeat: ImmersiveSeat
        get() = immersiveEnvironment.seatById(immersiveSeatId)
}

private data class HlsSubtitleSegment(
    val startMs: Long,
    val durationMs: Long,
    val url: String,
)

/**
 * Shared between the planar window and the immersive Stage.
 * - All flat playback (2D / native SBS / native OU / 4K HDR / 4K GPU SR / AI 2D->3D)
 *   runs on [Stereo2D3DPlaybackEngine] (Media3 + Qualcomm 10-bit HW decode + FFmpeg
 *   audio + HDR-safe GPU shader + instant 1-frame 3D & SR switching).
 * - Immersive VR180 / VR360 / MV-HEVC runs on [CypressMediaPlayer].
 */
class PlayerController(
    context: Context,
    private val repository: MediaRepository,
    private val configStore: ConfigStore,
    private val proxy: LocalPlaybackProxy,
    private val cacheManager: PlaybackCacheManager? = null,
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val playbackCacheStats: StateFlow<PlaybackCacheStats> =
        cacheManager?.stats ?: MutableStateFlow(PlaybackCacheStats()).asStateFlow()

    private fun savedActiveStereoPreset(): Stereo3DLevel {
        val parsed = Stereo3DLevel.fromStored(configStore.getStereo3DLevel())
        return if (parsed.isEnabled) parsed else Stereo3DLevel.STANDARD
    }

    private var preferredSrMode = SuperResolutionMode.fromStored(configStore.getSuperResolutionMode())

    private fun buildPersistedState(
        // Format is a per-playback override; a saved SBS/VR choice from the
        // previous video must not turn every later movie into 3D/VR.
        format: VideoFormat = VideoFormat.AUTO,
    ): PlayerUiState {
        val savedEnv = ImmersiveEnvironment.fromStored(configStore.getImmersiveEnvironmentId())
        val savedSeat = savedEnv.seatById(configStore.getImmersiveSeatId(savedEnv.id))
        return PlayerUiState(
            volume = configStore.getPlayerVolume(),
            brightness = configStore.getPlayerBrightness(),
            hdrBrightness = configStore.getHdrBrightness(),
            videoSaturation = configStore.getVideoSaturation(),
            videoContrast = configStore.getVideoContrast(),
            highNitsClip = configStore.getHighNitsClip(),
            colorVivid = configStore.getColorVivid(),
            hdrDarkDetail = configStore.getHdrDarkDetail(),
            highBitDepth = configStore.getHighBitDepth(),
            wideOutput = configStore.getWideOutput(),
            spatialAudio = configStore.getSpatialAudio(),
            subtitle3DDistance = configStore.getSubtitle3DDistance(),
            subtitleSettings = configStore.getSubtitleSettings(),
            format = format,
            screenScale = configStore.getScreenScale(),
            vrFov = configStore.getVrFov(),
            vrScreenDistance = configStore.getVrScreenDistance(),
            vrHudPosition = configStore.getVrHudPosition(),
            cinemaMode = configStore.getCinemaMode(),
            immersiveEnvironment = savedEnv,
            immersiveSeatId = savedSeat.id,
            immersiveEnvBrightness = configStore.getImmersiveEnvBrightness(savedEnv.id),
            screenLightIntensity = configStore.getScreenLightIntensity(savedEnv.id),
            autoSkip = configStore.getAutoSkip(),
            forceHevcToH264 = configStore.getForceHevcToH264(),
            forceSdr = configStore.getForceSdr(),
            decoderMode = runCatching { DecoderMode.valueOf(configStore.getDecoderMode()) }
                .getOrDefault(DecoderMode.HARDWARE),
            showVideoDetails = configStore.getShowVideoDetails(),
            dolbyVision = configStore.getDolbyVision(),
            useNasLocal = configStore.getUseNasLocal(),
            playbackCacheEnabled = configStore.getPlaybackCacheEnabled(),
            playbackCacheCapacityGb = configStore.getPlaybackCacheCapacityGb(),
            stereo3DLevel = Stereo3DLevel.OFF,
            depthModel = DepthModel.fromStored(configStore.getDepthModel()),
            superResolutionMode = preferredSrMode,
        )
    }

    private val _state = MutableStateFlow(buildPersistedState())
    val state: StateFlow<PlayerUiState> = _state.asStateFlow()

    init {
        // Clear a stale global format left by an older build or a previous
        // VR/SBS override so the next movie auto-detects its own layout.
        if (configStore.getPreferredFormat() != VideoFormat.AUTO.name) {
            configStore.setPreferredFormat(VideoFormat.AUTO.name)
        }
    }

    private val _progress = MutableStateFlow(PlayerProgressState())
    val progress: StateFlow<PlayerProgressState> = _progress.asStateFlow()

    private val _ambientLight = MutableStateFlow(AmbientLightSample())
    val ambientLight: StateFlow<AmbientLightSample> = _ambientLight.asStateFlow()

    // Isolated telemetry flows so periodic NPU/SR metrics never recompose the
    // PlayerToolbar Augment container or trigger WorldSpace window updates.
    private val _depthTelemetry = MutableStateFlow(DepthTelemetry())
    val depthTelemetry: StateFlow<DepthTelemetry> = _depthTelemetry.asStateFlow()

    private val _srTelemetry = MutableStateFlow(SrTelemetry())
    val srTelemetry: StateFlow<SrTelemetry> = _srTelemetry.asStateFlow()

    @Volatile
    var player: CypressMediaPlayer? = null
        private set

    @Volatile
    private var desiredAutoPlay: Boolean = true

    @Volatile
    internal var stereoEngine: Stereo2D3DPlaybackEngine? = null
        private set

    private val attachedSurfaces = mutableSetOf<String>()
    private var prepared = false
    private var startPositionMs = 0L
    private var pollJob: Job? = null
    private var prepareJob: Job? = null
    private var lastReportedSec = 0
    private var lastReportAt = 0L
    private var lastEnabledSubtitleGuid: String? = null
    private var proxyUrl: String? = null
    private var cacheSession: PlaybackCacheSession? = null
    private var directDataSourceFactory: FntvOkHttpDataSource.Factory? = null
    private var generation = 0
    private var pendingSubtitleQuery: String? = null
    private var subtitlePlan: PlaybackPlan? = null
    private var subtitleSegments: List<HlsSubtitleSegment> = emptyList()
    private val subtitleSegmentCues = mutableMapOf<Long, List<SubtitleCue>>()
    private val subtitlePending = mutableSetOf<Long>()
    private val subtitleRetryAfterMs = mutableMapOf<Long, Long>()
    private val subtitleSegmentJobs = mutableMapOf<Long, Job>()
    private var subtitleLoadJob: Job? = null
    private var staticSubtitleCues: List<SubtitleCue> = emptyList()
    private var embeddedSubtitleActive = false
    private var subtitleGeneration = 0
    private var pendingSeekTargetMs: Long = -1L
    private var pendingSeekDeadlineMs: Long = 0L
    private var directPlayFallbackAttempted = false
    private var hlsUpgradeAttempted = false
    private var lastRequestedItemGuid: String? = null
    private var lastRequestedSourceIndex: Int = -1
    private var selectedQuality: PlaybackQualityOption? = null
    private var transcodeRecoveryCount = 0
    private var lastTranscodeRecoveryAtMs = 0L
    private var lastNonZeroVolume = configStore.getPlayerVolume().takeIf { it > 0.02f } ?: 0.7f
    private val releasing = AtomicBoolean(false)
    private var subtitleBitmapJob: Job? = null
    private var lastSubtitleBitmapText: String? = null
    private var lastSubtitleFontScale = 1f
    private var lastSubtitleBitmapGeneration: Int = -1
    private var lastPgsBitmap: android.graphics.Bitmap? = null
    private var lastPgsPosition: Float = 0f
    private var lastPgsSize: Float = 0f
    private var lastPgsHeight: Float = 0f
    @Volatile
    var debugFrameCapturePath: String? = null

    init {
        scope.launch {
            state.collect { current ->
                val pgs = current.subtitleBitmap
                val pgsChanged = pgs !== lastPgsBitmap ||
                    current.subtitleBitmapPosition != lastPgsPosition ||
                    current.subtitleBitmapSize != lastPgsSize ||
                    current.subtitleBitmapHeight != lastPgsHeight ||
                    current.backendGeneration != lastSubtitleBitmapGeneration
                val textChanged = current.subtitleText != lastSubtitleBitmapText ||
                    (pgs == null && current.subtitleSettings.fontScale != lastSubtitleFontScale) ||
                    current.backendGeneration != lastSubtitleBitmapGeneration
                if (!pgsChanged && !textChanged) return@collect

                lastSubtitleBitmapText = current.subtitleText
                lastSubtitleFontScale = current.subtitleSettings.fontScale
                lastSubtitleBitmapGeneration = current.backendGeneration
                if (pgs != null) {
                    lastPgsBitmap = pgs
                    lastPgsPosition = current.subtitleBitmapPosition
                    lastPgsSize = current.subtitleBitmapSize
                    lastPgsHeight = current.subtitleBitmapHeight
                    refreshPgsSubtitle(
                        pgs,
                        current.subtitleBitmapPosition,
                        current.subtitleBitmapSize,
                        current.subtitleBitmapHeight,
                    )
                } else {
                    if (lastPgsBitmap != null) {
                        lastPgsBitmap = null
                        lastPgsPosition = 0f
                        lastPgsSize = 0f
                        lastPgsHeight = 0f
                        stereoEngine?.updatePgsSubtitle(null, 0f, 0f, 0f)
                        stereoEngine?.updateSubtitleBitmap(null)
                    }
                    if (textChanged) {
                        refreshSubtitleBitmap(current.subtitleText, current.subtitleSettings.fontScale)
                    }
                }
            }
        }
    }

    private fun refreshPgsSubtitle(
        bitmap: android.graphics.Bitmap,
        position: Float,
        size: Float,
        bitmapHeight: Float,
    ) {
        subtitleBitmapJob?.cancel()
        subtitleBitmapJob = null
        val engine = stereoEngine ?: return
        engine.updateSubtitleBitmap(null)
        engine.updatePgsSubtitle(bitmap, position, size, bitmapHeight)
    }

    private fun refreshSubtitleBitmap(text: String, fontScale: Float) {
        subtitleBitmapJob?.cancel()
        val engine = stereoEngine
        if (text.isBlank() || engine == null) {
            subtitleBitmapJob = null
            engine?.updateSubtitleBitmap(null)
            return
        }
        subtitleBitmapJob = scope.launch {
            val bitmap = withContext(Dispatchers.Default) {
                runCatching { SubtitleBitmapFactory.create(text, fontScale) }.getOrNull()
            }
            if (bitmap == null) return@launch
            if (stereoEngine === engine) engine.updateSubtitleBitmap(bitmap)
        }
    }

    fun play(
        itemGuid: String,
        sourceIndex: Int = -1,
        startPositionSec: Int? = null,
        preferredFormat: VideoFormat? = null,
        subtitleGuid: String? = null,
        autoSubtitleQuery: String? = null,
        autoSubtitle: Boolean = true,
        audioGuid: String? = null,
        forceCompatibleTranscode: Boolean = false,
        preserveTranscodeRecovery: Boolean = false,
        preferredQuality: PlaybackQualityOption? = null,
    ) {
        resumeAfterTransfer = false
        pendingSubtitleQuery = autoSubtitleQuery
        if (lastRequestedItemGuid != itemGuid) {
            lastEnabledSubtitleGuid = null
        }
        lastRequestedItemGuid = itemGuid
        lastRequestedSourceIndex = sourceIndex
        selectedQuality = preferredQuality?.takeUnless { it.isOriginal }
        prepareJob?.cancel()
        val currentGeneration = ++generation
        if (!forceCompatibleTranscode) {
            directPlayFallbackAttempted = false
            hlsUpgradeAttempted = false
        }
        if (!preserveTranscodeRecovery) {
            transcodeRecoveryCount = 0
            lastTranscodeRecoveryAtMs = 0L
        }
        releasePlayer()
        desiredAutoPlay = true
        // Opening a new item must always re-detect its format. The previous
        // item's VR/SBS override is only reused when the caller passes it
        // explicitly (next episode, source or subtitle switch).
        val requestedFormat = preferredFormat ?: VideoFormat.AUTO
        lastReportedSec = -1
        lastReportAt = 0L
        pendingSeekTargetMs = -1L
        pendingSeekDeadlineMs = 0L
        _progress.value = PlayerProgressState()
        _state.value = _state.value.copy(
            phase = PlayerPhase.LOADING,
            plan = null,
            playing = false,
            autoPlayPending = true,
            error = null,
            subtitleText = "",
            subtitleBitmap = null,
            subtitleBitmapPosition = 0f,
            subtitleBitmapSize = 0f,
            subtitleBitmapHeight = 0f,
            subtitleTracks = emptyList(),
            selectedSubtitleGuid = subtitleGuid,
            subtitlesDisabled = !autoSubtitle && subtitleGuid.isNullOrBlank(),
            audioTracks = emptyList(),
            selectedAudioGuid = audioGuid.orEmpty(),
            panel = PlayerPanel.CONTROLS,
            locked = false,
            endedWithNext = false,
            videoWidth = 0,
            videoHeight = 0,
            colorPipelineLabel = "",
            superResolutionMode = SuperResolutionMode.OFF,
            format = requestedFormat,
        )
        prepareJob = scope.launch {
            try {
                val plan = withContext(Dispatchers.IO) {
                    repository.resolvePlayback(
                        itemGuid = itemGuid,
                        sourceIndex = sourceIndex,
                        preferredFormat = requestedFormat,
                        forceHevcToH264 = _state.value.forceHevcToH264,
                        forceSdr = _state.value.forceSdr,
                        subtitleGuid = subtitleGuid.orEmpty(),
                        audioGuid = audioGuid.orEmpty(),
                        decoderMode = _state.value.decoderMode,
                        dolbyVision = _state.value.dolbyVision,
                        autoSubtitle = autoSubtitle,
                        forceCompatibleTranscode = forceCompatibleTranscode,
                        startTimestampSec = startPositionSec ?: 0,
                        useNasLocal = _state.value.useNasLocal,
                        preferredQuality = preferredQuality,
                    )
                }
                if (currentGeneration != generation) return@launch
                val resolvedFormat = if (requestedFormat == VideoFormat.AUTO ||
                    (plan.isDemo && requestedFormat == VideoFormat.MV_HEVC_3D)
                ) plan.format else requestedFormat
                val effectiveStereoLevel = if (resolvedFormat.isImmersive || resolvedFormat.isStereo) {
                    Stereo3DLevel.OFF
                } else {
                    _state.value.stereo3DLevel
                }
                val useExoEngine = resolvedFormat != VideoFormat.MV_HEVC_3D
                val directVrMode = resolvedFormat.isImmersive
                val isHls = plan.target.isHlsStream
                val directFactory = if (!plan.isDemo) {
                    FntvOkHttpDataSource.Factory(
                        client = proxy.sharedRelayClient(),
                        cloudProbeClient = proxy.cloudProbeClient(),
                        primary = plan.target,
                        fallback = plan.fallbackTarget,
                    )
                } else {
                    null
                }
                val cacheManagerForPlay = cacheManager
                val newCacheSession = if (
                    directFactory != null &&
                    cacheManagerForPlay != null &&
                    cacheManagerForPlay.enabled &&
                    !bypassProgressiveCache(plan)
                ) {
                    cacheManagerForPlay.createSession(
                        identity = playbackCacheIdentity(plan),
                        primary = plan.target,
                        fallback = plan.fallbackTarget,
                        upstreamFactory = directFactory,
                    ).also { createdSession ->
                        if (plan.contentLength > 0L) {
                            createdSession.noteProgressiveTotalLength(plan.contentLength)
                        }
                        if (!isHls && (!plan.target.isCloudDirect || (startPositionSec ?: plan.startPositionSec) <= 0)) {
                            createdSession.warmStartInitialBlock()
                        }
                    }
                } else {
                    null
                }
                directDataSourceFactory = directFactory
                cacheSession = newCacheSession
                // Direct Play on ExoPlayer connects straight to the NAS/cloud via
                // pooled Keep-Alive OkHttp (zero loopback hop). HLS transcode and
                // CypressMediaPlayer (MV-HEVC) use the Keep-Alive loopback proxy.
                val needsLocalProxy = !useExoEngine || isHls
                val registeredUrl = if (needsLocalProxy) {
                    withContext(Dispatchers.IO) {
                        proxy.register(
                            target = plan.target,
                            fallback = plan.fallbackTarget,
                            cacheSession = newCacheSession,
                            isOnDemandTranscode = plan.isTranscoding,
                        )
                    }
                } else {
                    plan.target.url
                }
                if (currentGeneration != generation) {
                    if (needsLocalProxy) runCatching { proxy.unregister(registeredUrl) }
                    if (cacheSession === newCacheSession) {
                        cacheSession = null
                        directDataSourceFactory = null
                    }
                    runCatching { newCacheSession?.close() }
                    return@launch
                }
                proxyUrl = if (needsLocalProxy) registeredUrl else null
                prepared = false
                val requestedStart = startPositionSec ?: plan.startPositionSec
                // Treat the last 5% (at least 30 seconds) as finished and start from 0.
                val finishedThreshold = max(30, plan.durationSec / 20)
                val effectiveStart = if (!preserveTranscodeRecovery && !plan.isDemo && plan.durationSec > 0 &&
                    requestedStart >= plan.durationSec - finishedThreshold
                ) {
                    0
                } else {
                    requestedStart
                }
                startPositionMs = (effectiveStart.coerceAtLeast(0) * 1000L)
                val volume = configStore.getPlayerVolume()
                val initialDurationMs = plan.durationSec * 1000L
                val sourceTrack = plan.videoTracks.getOrNull(plan.sourceIndex)
                val initialWidth = sourceTrack?.width?.takeIf { it > 0 } ?: 0
                val initialHeight = sourceTrack?.height?.takeIf { it > 0 } ?: 0
                // Resolve before either backend can draw its very first frame.
                val initialSr = resolveSuperResolution(CinemaResolution.resolve(sourceTrack, initialWidth, initialHeight))
                _progress.value = PlayerProgressState(
                    positionMs = startPositionMs,
                    durationMs = initialDurationMs,
                )

                if (useExoEngine) {
                    startCinemaEngine(
                        registeredUrl = registeredUrl,
                        plan = plan,
                        startPosMs = startPositionMs,
                        superResolutionMode = initialSr,
                        volume = volume,
                        stereoLevel = effectiveStereoLevel,
                        currentGeneration = currentGeneration,
                        directSurfaceMode = directVrMode,
                        directDataSourceFactory = playbackDataSource(plan, isHls),
                        nativeStereoLayout = resolvedFormat.stereo,
                    )
                } else {
                    startCypressPlayer(
                        registeredUrl = registeredUrl,
                        volume = volume,
                        currentGeneration = currentGeneration,
                    )
                }

                val shouldAutoPlay = desiredAutoPlay
                _state.value = _state.value.copy(
                    phase = if (shouldAutoPlay) PlayerPhase.LOADING else PlayerPhase.PAUSED,
                    plan = plan,
                    playing = false,
                    autoPlayPending = shouldAutoPlay,
                    format = if (effectiveStereoLevel.isEnabled) VideoFormat.MONO_2D else resolvedFormat,
                    vrProjection = plan.vrProjection,
                    stereo3DLevel = effectiveStereoLevel,
                    smartSrProfile = if (plan.isAnimeContentHint) SmartSrProfile.ANIME else SmartSrProfile.CINEMA,
                    subtitleTracks = plan.subtitleTracks,
                    selectedSubtitleGuid = plan.selectedSubtitleGuid.ifBlank { subtitleGuid },
                    subtitlesDisabled = !autoSubtitle && subtitleGuid.isNullOrBlank(),
                    audioTracks = plan.audioTracks,
                    selectedAudioGuid = plan.selectedAudioGuid.ifBlank {
                        plan.audioTracks.firstOrNull { it.isDefault }?.guid
                            ?: plan.audioTracks.firstOrNull()?.guid.orEmpty()
                    },
                    volume = volume,
                    superResolutionMode = initialSr,
                    videoWidth = initialWidth,
                    videoHeight = initialHeight,
                    backendGeneration = currentGeneration,
                )
                startPolling(currentGeneration)
                // Populate full episode/folder list asynchronously after playback starts
                // so a 500-item folder fetch never stalls first-frame load.
                if (!plan.isDemo) scope.launch {
                    val loadedEpisodes = withContext(Dispatchers.IO) {
                        repository.loadEpisodesForPlayback(plan.playInfo)
                    }
                    if (currentGeneration != generation || loadedEpisodes.isEmpty()) return@launch
                    val currentPlan = _state.value.plan ?: return@launch
                    if (currentPlan.itemGuid != plan.itemGuid) return@launch
                    val idx = loadedEpisodes.indexOfFirst { it.guid == currentPlan.playInfo.guid }
                        .let { if (it >= 0) it else 0 }
                    _state.value = _state.value.copy(
                        plan = currentPlan.copy(episodes = loadedEpisodes, currentIndex = idx),
                    )
                }
                val debugQuery = pendingSubtitleQuery
                pendingSubtitleQuery = null
                if (!debugQuery.isNullOrBlank()) {
                    plan.subtitleTracks
                        .firstOrNull { it.title.contains(debugQuery, ignoreCase = true) }
                        ?.let { selectSubtitle(it) }
                } else {
                    startSubtitleLoader(plan, plan.selectedSubtitleGuid)
                }
            } catch (error: Throwable) {
                if (currentGeneration != generation) return@launch
                Log.e(TAG, "prepare playback failed", error)
                _state.value = _state.value.copy(
                    phase = PlayerPhase.ERROR,
                    playing = false,
                    autoPlayPending = false,
                    error = error.message ?: "播放准备失败",
                )
                releasePlayerInternal(keepError = true)
            }
        }
    }

    @Synchronized
    fun attachSurface(surfaceId: String) {
        attachedSurfaces.add(surfaceId)
        maybeStart()
    }

    @Synchronized
    fun detachSurface(surfaceId: String) {
        attachedSurfaces.remove(surfaceId)
    }

    @Synchronized
    private fun hasAttachedSurface(): Boolean = attachedSurfaces.isNotEmpty()

    @Synchronized
    fun hasStageSurface(): Boolean = attachedSurfaces.contains("stage")

    private val _stageAttached = MutableStateFlow(false)
    internal val stageAttached = _stageAttached.asStateFlow()

    fun attachStage() {
        attachSurface("stage")
        _stageAttached.value = true
    }

    fun detachStage() {
        detachSurface("stage")
        _stageAttached.value = false
    }

    fun attachWindow() = attachSurface("window")

    fun detachWindow() = detachSurface("window")

    fun togglePlay() {
        val value = _state.value
        if (player == null && stereoEngine == null) return
        when (value.phase) {
            PlayerPhase.PLAYING -> pause(report = true)
            PlayerPhase.PAUSED, PlayerPhase.PREPARED, PlayerPhase.ENDED -> resume()
            else -> Unit
        }
    }

    fun resume() {
        val value = _state.value
        val cypress = player
        val cinema = stereoEngine
        if (cypress == null && cinema == null) return
        desiredAutoPlay = true
        if (!prepared) {
            if (cinema != null) {
                runCatching { cinema.play() }
            }
            _state.value = value.copy(
                phase = PlayerPhase.LOADING,
                playing = false,
                autoPlayPending = true,
                endedWithNext = false,
            )
            return
        }
        when (value.phase) {
            PlayerPhase.PAUSED, PlayerPhase.PREPARED, PlayerPhase.LOADING, PlayerPhase.ENDED -> {
                if (value.phase == PlayerPhase.ENDED && value.endedWithNext) {
                    nextEpisode()
                    return
                }
                if (value.phase == PlayerPhase.ENDED) {
                    seekTo(0L)
                }
                if (cinema != null) {
                    runCatching { cinema.play() }
                } else {
                    runCatching { cypress?.play() }
                }
                _state.value = value.copy(
                    phase = PlayerPhase.PLAYING,
                    playing = true,
                    autoPlayPending = false,
                    endedWithNext = false,
                )
            }
            else -> Unit
        }
    }

    fun pause(report: Boolean = false) {
        resumeAfterTransfer = false
        val cypress = player
        val cinema = stereoEngine
        if (cypress == null && cinema == null) return
        desiredAutoPlay = false
        if (cinema != null) {
            runCatching { cinema.pause() }
        } else if (prepared) {
            runCatching { cypress?.pause() }
        }
        _state.value = _state.value.copy(
            phase = if (prepared) PlayerPhase.PAUSED else PlayerPhase.LOADING,
            playing = false,
            autoPlayPending = false,
        )
        if (report && prepared) reportProgress(force = true)
    }

    fun seekTo(positionMs: Long) {
        val cypress = player
        val cinema = stereoEngine
        if (cypress == null && cinema == null) return
        val duration = _progress.value.durationMs.takeIf { it > 0L } ?: Long.MAX_VALUE
        val target = positionMs.coerceIn(0L, max(0L, duration - 500L))
        pendingSeekTargetMs = target
        val seekHoldMs = if (_state.value.plan?.isTranscoding == true) SEEK_HOLD_TRANSCODE_MS else SEEK_HOLD_MS
        pendingSeekDeadlineMs = System.currentTimeMillis() + seekHoldMs
        if (cinema != null) {
            runCatching { cinema.seekTo(target) }
        } else {
            runCatching { cypress?.seekTo(target) }
        }
        val prevProgress = _progress.value
        _progress.value = prevProgress.copy(positionMs = target)
        if (_state.value.endedWithNext) {
            _state.value = _state.value.copy(endedWithNext = false)
        }
        // Abort in-flight HLS subtitle segment fetches from the old position so
        // ungenerated pre-seek segments never hang NAS sockets for 12-30s.
        cancelSubtitleSegmentFetches()
        updateSubtitle(target)
    }

    fun seekBy(deltaMs: Long) {
        seekTo(_progress.value.positionMs + deltaMs)
    }

    fun setVolume(volume: Float) {
        val value = volume.coerceIn(0f, 1f)
        if (value > 0.02f) {
            lastNonZeroVolume = value
        }
        runCatching { player?.setVolume(value) }
        runCatching { stereoEngine?.setVolume(value) }
        configStore.setPlayerVolume(value)
        _state.value = _state.value.copy(volume = value)
    }

    fun toggleMute() {
        val current = _state.value.volume
        if (current > 0.01f) {
            lastNonZeroVolume = current
            setVolume(0f)
        } else {
            setVolume(lastNonZeroVolume.coerceIn(0.15f, 1f))
        }
    }

    fun setBrightness(brightness: Float) {
        val value = brightness.coerceIn(0.25f, 1.60f)
        runCatching { stereoEngine?.updateVideoBrightness(value) }
        configStore.setPlayerBrightness(value)
        _state.value = _state.value.copy(brightness = value)
    }

    fun setHdrBrightness(value: Float) {
        val v = value.coerceIn(0f, 1f)
        configStore.setHdrBrightness(v)
        _state.value = _state.value.copy(hdrBrightness = v)
        pushColorAdjustments()
    }

    fun setVideoSaturation(value: Float) {
        val v = value.coerceIn(0f, 1f)
        configStore.setVideoSaturation(v)
        _state.value = _state.value.copy(videoSaturation = v)
        pushColorAdjustments()
    }

    fun setVideoContrast(value: Float) {
        val v = value.coerceIn(0f, 1f)
        configStore.setVideoContrast(v)
        _state.value = _state.value.copy(videoContrast = v)
        pushColorAdjustments()
    }

    fun setHighNitsClip(value: Int) {
        val v = value.coerceIn(0, 3)
        configStore.setHighNitsClip(v)
        _state.value = _state.value.copy(highNitsClip = v)
        pushColorAdjustments()
    }

    fun setColorVivid(value: Float) {
        val v = value.coerceIn(0f, 1f)
        configStore.setColorVivid(v)
        _state.value = _state.value.copy(colorVivid = v)
        pushColorAdjustments()
    }

    fun setHdrDarkDetail(enabled: Boolean) {
        if (_state.value.hdrDarkDetail == enabled) return
        configStore.setHdrDarkDetail(enabled)
        _state.value = _state.value.copy(hdrDarkDetail = enabled)
        pushColorAdjustments()
    }

    fun setWideOutput(enabled: Boolean) {
        if (_state.value.wideOutput == enabled) return
        configStore.setWideOutput(enabled)
        _state.value = _state.value.copy(wideOutput = enabled)
        pushColorAdjustments()
    }

    fun setHighBitDepth(enabled: Boolean) {
        if (_state.value.highBitDepth == enabled) return
        configStore.setHighBitDepth(enabled)
        _state.value = _state.value.copy(highBitDepth = enabled)
        pushColorAdjustments()
    }

    fun setSpatialAudio(enabled: Boolean) {
        if (_state.value.spatialAudio == enabled) return
        configStore.setSpatialAudio(enabled)
        _state.value = _state.value.copy(spatialAudio = enabled)
        val engine = stereoEngine
        val phase = _state.value.phase
        if (engine != null && _state.value.plan != null &&
            phase in setOf(PlayerPhase.LOADING, PlayerPhase.PREPARED, PlayerPhase.PLAYING, PlayerPhase.PAUSED)
        ) {
            // AudioCapabilities / AudioProcessor chain / AudioTrackProvider are
            // fixed when ExoPlayer's AudioSink is built. Reopen at the same
            // position so toggling spatial audio takes effect immediately and
            // never leaves the quiet spatial sink active after switching it off.
            runCatching {
                switchPlaybackBackendInPlace(
                    useCinemaEngine = true,
                    directSurfaceMode = engine.directSurfaceMode,
                    nativeStereoLayout = if (_state.value.ai2dTo3dActive) StereoMode.MONO else _state.value.effectiveFormat().stereo,
                )
            }
        } else {
            runCatching { engine?.updateSpatialAudioEnabled(enabled) }
        }
    }

    @Volatile
    private var spatialAudioEntity: com.pico.spatial.core.ecs.Entity? = null

    fun setSpatialAudioEntity(entity: com.pico.spatial.core.ecs.Entity?) {
        spatialAudioEntity = entity
        runCatching { stereoEngine?.updateSpatialAudioEntity(entity) }
    }

    fun clearSpatialAudioEntity(entity: com.pico.spatial.core.ecs.Entity) {
        if (spatialAudioEntity === entity) {
            spatialAudioEntity = null
            runCatching { stereoEngine?.updateSpatialAudioEntity(null) }
        }
    }

    fun setSubtitleSettings(settings: SubtitleSettings) {
        val next = settings.bounded()
        val previous = _state.value.subtitleSettings
        if (next == previous) return
        _state.value = _state.value.copy(subtitleSettings = next)
        stereoEngine?.updateSubtitleSettings(next)
        if (next.delayMs != previous.delayMs) updateSubtitle(_progress.value.positionMs)
        configStore.setSubtitleSettings(next)
    }

    fun setSubtitle3DDistance(value: Float) {
        val v = value.coerceIn(0f, 1f)
        configStore.setSubtitle3DDistance(v)
        _state.value = _state.value.copy(subtitle3DDistance = v)
        runCatching { stereoEngine?.updateSubtitle3DDistance(v) }
    }

    fun resetColorAdjustments() {
        configStore.setHdrBrightness(0.5f)
        configStore.setVideoSaturation(0.5f)
        configStore.setVideoContrast(0.5f)
        configStore.setHighNitsClip(0)
        configStore.setColorVivid(0.15f)
        configStore.setHdrDarkDetail(true)
        configStore.setHighBitDepth(true)
        configStore.setWideOutput(true)
        _state.value = _state.value.copy(
            hdrBrightness = 0.5f,
            videoSaturation = 0.5f,
            videoContrast = 0.5f,
            highNitsClip = 0,
            colorVivid = 0.15f,
            hdrDarkDetail = true,
            highBitDepth = true,
            wideOutput = true,
        )
        pushColorAdjustments()
    }

    private fun pushColorAdjustments() {
        val s = _state.value
        runCatching {
            stereoEngine?.updateColorAdjustments(
                hdrBrightness = s.hdrBrightness,
                saturation = s.videoSaturation,
                contrast = s.videoContrast,
                highNitsClip = s.highNitsClip,
                colorVivid = s.colorVivid,
                hdrDarkDetail = s.hdrDarkDetail,
                highBitDepth = s.highBitDepth,
                wideOutput = s.wideOutput,
            )
        }
    }

    fun setSpeed(speed: Float) {
        val value = speed.coerceIn(0.5f, 2.0f)
        runCatching { player?.setPlaybackSpeed(value) }
        runCatching { stereoEngine?.setPlaybackSpeed(value) }
        _state.value = _state.value.copy(speed = value)
    }

    fun setFormat(format: VideoFormat) {
        if (format == VideoFormat.MV_HEVC_3D && _state.value.plan?.isDemo == true) return
        // Per-playback override only. Persisting it turned every subsequent
        // movie into the last selected VR/SBS layout.
        val disableAi = _state.value.stereo3DLevel.isEnabled && (format.isStereo || format.isImmersive)
        val nextStereoLevel = if (disableAi) Stereo3DLevel.OFF else _state.value.stereo3DLevel
        val effectiveNext = if (format == VideoFormat.AUTO) {
            _state.value.plan?.format ?: VideoFormat.MONO_2D
        } else {
            format
        }
        val wantExoEngine = effectiveNext != VideoFormat.MV_HEVC_3D
        val wantDirectVr = effectiveNext.isImmersive
        val hasExoEngine = stereoEngine != null
        val hasDirectVr = stereoEngine?.directSurfaceMode == true

        _state.value = _state.value.copy(
            format = format,
            stereo3DLevel = nextStereoLevel,
            panel = PlayerPanel.CONTROLS,
        )
        if (!nextStereoLevel.isEnabled) {
            _depthTelemetry.value = DepthTelemetry()
        }
        if (disableAi && hasExoEngine) {
            stereoEngine?.updateStereoLevel(Stereo3DLevel.OFF)
        }
        if (_state.value.plan != null &&
            (wantExoEngine != hasExoEngine || (wantExoEngine && wantDirectVr != hasDirectVr))
        ) {
            switchPlaybackBackendInPlace(
                useCinemaEngine = wantExoEngine,
                directSurfaceMode = wantDirectVr,
                nativeStereoLayout = effectiveNext.stereo,
            )
        } else if (hasExoEngine) {
            stereoEngine?.updateNativeStereoLayout(effectiveNext.stereo)
        }
    }

    /** One-tap toggle between OFF and the user's remembered 3D preset (default: 标准). */
    fun toggleAi2dTo3d() {
        val next = if (_state.value.stereo3DLevel.isEnabled) {
            Stereo3DLevel.OFF
        } else {
            savedActiveStereoPreset()
        }
        setStereo3DLevel(next)
    }

    /**
     * Switches real-time 2D->3D preset (关闭 / 轻度 / 标准 / 强烈).
     * Instantaneous 1-frame GPU update with ZERO player restart or audio hiccup
     * whenever playback is already running on the unified 4K Cinema Engine.
     */
    fun setStereo3DLevel(level: Stereo3DLevel, animateWipe: Boolean = true) {
        if (level.isEnabled) {
            configStore.setStereo3DLevel(level.name)
        }
        if (_state.value.stereo3DLevel == level) return
        val nextFormat = if (level.isEnabled && (_state.value.format.isStereo || _state.value.format.isImmersive)) {
            VideoFormat.MONO_2D
        } else {
            _state.value.format
        }
        _state.value = _state.value.copy(
            stereo3DLevel = level,
            format = nextFormat,
        )
        if (!level.isEnabled) {
            _depthTelemetry.value = DepthTelemetry()
        }
        val engine = stereoEngine
        if (engine != null && !engine.directSurfaceMode &&
            (!level.isEnabled || engine.depthModel == _state.value.depthModel)
        ) {
            engine.updateStereoLevel(level, animateWipe = animateWipe)
        } else if (level.isEnabled && _state.value.plan != null) {
            switchPlaybackBackendInPlace(
                useCinemaEngine = true,
                directSurfaceMode = false,
                nativeStereoLayout = StereoMode.MONO,
            )
        }
    }

    fun setDepthModel(model: DepthModel) {
        val current = _state.value
        if (model == current.depthModel) return
        configStore.setDepthModel(model.name)
        _state.value = current.copy(depthModel = model)
        _depthTelemetry.value = DepthTelemetry()
        // Different tensor sizes require new GL textures and a fresh frame queue.
        // Defer this work for flat playback until the user actually enables 3D.
        if (current.ai2dTo3dActive && current.plan != null) {
            switchPlaybackBackendInPlace(useCinemaEngine = true, nativeStereoLayout = StereoMode.MONO)
        }
    }

    /**
     * Switches Smart 4K Super Resolution (关闭 / 智能开启) instantaneously on
     * the live video stream with left-to-right wipe feedback.
     */
    fun setSuperResolutionMode(mode: SuperResolutionMode, animateWipe: Boolean = true) {
        val current = _state.value
        // Debug presets may be supplied before play(). Re-check on every live
        // request, including callbacks from a popup opened on the previous track.
        if (mode.isEnabled && current.plan != null && !current.superResolutionAvailable) return
        rememberSuperResolution(mode)
        if (current.superResolutionMode == mode) return
        _state.value = current.copy(superResolutionMode = mode)
        stereoEngine?.updateSuperResolution(mode, animateWipe = animateWipe)
    }

    private fun rememberSuperResolution(mode: SuperResolutionMode) {
        if (preferredSrMode == mode) return
        preferredSrMode = mode
        configStore.setSuperResolutionMode(mode.name)
    }

    private fun resolveSuperResolution(resolution: CinemaResolution): SuperResolutionMode {
        if (resolution == CinemaResolution.ABOVE_2K) {
            // Auto-off is a real setting change. Opening a smaller title later
            // leaves SR off until it is explicitly switched back on.
            rememberSuperResolution(SuperResolutionMode.OFF)
        }
        return resolution.effectiveMode(preferredSrMode)
    }

    /** Publish size and SR together so no intermediate frame binds an upscaled surface. */
    private fun updateDecodedVideoSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val current = _state.value
        if (current.videoWidth == width && current.videoHeight == height) return
        val resized = current.copy(videoWidth = width, videoHeight = height)
        val mode = resolveSuperResolution(resized.cinemaResolution)
        if (current.superResolutionMode != mode) {
            stereoEngine?.updateSuperResolution(mode, animateWipe = false)
            if (!mode.isEnabled) _srTelemetry.value = SrTelemetry()
        }
        _state.value = resized.copy(superResolutionMode = mode)
    }

    /** One-tap toggle for Smart 4K Super Resolution (OFF <-> SMART). */
    fun toggleSuperResolution() {
        val next = if (_state.value.superResolutionMode.isEnabled) {
            SuperResolutionMode.OFF
        } else {
            SuperResolutionMode.SMART
        }
        setSuperResolutionMode(next, animateWipe = true)
    }

    fun setLocked(locked: Boolean) {
        if (_state.value.locked == locked) return
        _state.value = _state.value.copy(
            locked = locked,
            panel = if (locked) PlayerPanel.CONTROLS else _state.value.panel,
        )
    }

    fun toggleLocked() {
        setLocked(!_state.value.locked)
    }

    private var resumeAfterTransfer = false

    private fun moveCinemaHost(next: PlayerUiState) {
        val current = _state.value
        if (current.plan != null && current.shouldUseStage != next.shouldUseStage &&
            (current.playing || current.autoPlayPending)
        ) {
            pause()
            resumeAfterTransfer = true
        }
        _state.value = _state.value.copy(
            cinemaMode = next.cinemaMode,
            immersiveEnvironment = next.immersiveEnvironment,
            immersiveSeatId = next.immersiveSeatId,
            immersiveEnvBrightness = next.immersiveEnvBrightness,
            screenLightIntensity = next.screenLightIntensity,
            panel = if (current.shouldUseStage != next.shouldUseStage) PlayerPanel.CONTROLS else next.panel,
        )
    }

    internal fun finishCinemaTransfer() {
        if (!resumeAfterTransfer) return
        resumeAfterTransfer = false
        resume()
    }

    fun setCinemaMode(enabled: Boolean) {
        val current = _state.value
        if (current.cinemaMode == enabled) return
        configStore.setCinemaMode(enabled)
        moveCinemaHost(current.copy(cinemaMode = enabled, panel = PlayerPanel.CONTROLS))
    }

    fun toggleCinemaMode() {
        setCinemaMode(!_state.value.cinemaMode)
    }

    /** Selects an immersive environment, persists it as last-used, and enters or swaps live in-place. */
    fun selectImmersiveEnvironment(
        environment: ImmersiveEnvironment,
        enterIfInactive: Boolean = true,
    ) {
        configStore.setImmersiveEnvironmentId(environment.id)
        val seat = environment.seatById(configStore.getImmersiveSeatId(environment.id))
        val envBrightness = configStore.getImmersiveEnvBrightness(environment.id)
        val screenLight = configStore.getScreenLightIntensity(environment.id)
        val current = _state.value
        val nextCinema = enterIfInactive || current.cinemaMode
        if (nextCinema != current.cinemaMode) configStore.setCinemaMode(nextCinema)
        if (current.immersiveEnvironment == environment &&
            current.immersiveSeatId == seat.id &&
            current.immersiveEnvBrightness == envBrightness &&
            current.screenLightIntensity == screenLight &&
            current.cinemaMode == nextCinema
        ) {
            return
        }
        moveCinemaHost(current.copy(
            cinemaMode = nextCinema,
            immersiveEnvironment = environment,
            immersiveSeatId = seat.id,
            immersiveEnvBrightness = envBrightness,
            screenLightIntensity = screenLight,
        ))
    }

    /** Switches viewing position within the currently selected immersive environment. */
    fun selectImmersiveSeat(seat: ImmersiveSeat) {
        val env = _state.value.immersiveEnvironment
        val resolved = env.seatById(seat.id)
        configStore.setImmersiveSeatId(env.id, resolved.id)
        if (_state.value.immersiveSeatId == resolved.id) return
        _state.value = _state.value.copy(immersiveSeatId = resolved.id)
    }

    fun setScreenLightIntensity(intensity: Float) {
        val value = intensity.coerceIn(0f, 1.5f)
        val envId = _state.value.immersiveEnvironment.id
        configStore.setScreenLightIntensity(value, envId)
        if (_state.value.screenLightIntensity == value) return
        _state.value = _state.value.copy(screenLightIntensity = value)
    }

    fun setImmersiveEnvBrightness(brightness: Float) {
        val value = brightness.coerceIn(0.15f, 1.35f)
        val envId = _state.value.immersiveEnvironment.id
        configStore.setImmersiveEnvBrightness(value, envId)
        if (_state.value.immersiveEnvBrightness == value) return
        _state.value = _state.value.copy(immersiveEnvBrightness = value)
    }

    fun setScreenScale(value: Float) {
        val scale = value.coerceIn(MIN_SCREEN_SCALE, MAX_SCREEN_SCALE)
        configStore.setScreenScale(scale)
        _state.value = _state.value.copy(screenScale = scale)
    }

    fun setVrFov(value: Float) {
        val fov = value.coerceIn(90f, 180f)
        configStore.setVrFov(fov)
        _state.value = _state.value.copy(vrFov = fov)
    }

    fun setVrScreenDistance(value: Float) {
        val distance = value.coerceIn(5f, 30f)
        configStore.setVrScreenDistance(distance)
        _state.value = _state.value.copy(vrScreenDistance = distance)
    }

    fun setVrProjection(projection: VrProjectionType) {
        if (_state.value.vrProjection == projection) return
        _state.value = _state.value.copy(vrProjection = projection)
    }

    fun setVrHudPosition(position: VrHudPosition) {
        if (!position.isFinite || position == _state.value.vrHudPosition) return
        configStore.setVrHudPosition(position)
        _state.value = _state.value.copy(vrHudPosition = position)
    }

    fun resetVrHudPosition() = setVrHudPosition(VrHudPosition.Home)

    fun setAutoSkip(value: Boolean) {
        configStore.setAutoSkip(value)
        _state.value = _state.value.copy(autoSkip = value)
    }

    fun setForceHevcToH264(value: Boolean) {
        if (_state.value.forceHevcToH264 == value) return
        configStore.setForceHevcToH264(value)
        _state.value = _state.value.copy(forceHevcToH264 = value)
        restartCurrent()
    }

    fun setForceSdr(value: Boolean) {
        if (_state.value.forceSdr == value) return
        configStore.setForceSdr(value)
        _state.value = _state.value.copy(forceSdr = value)
        restartCurrent()
    }

    fun setDecoderMode(mode: DecoderMode) {
        if (_state.value.decoderMode == mode) return
        configStore.setDecoderMode(mode.name)
        _state.value = _state.value.copy(decoderMode = mode)
        restartCurrent()
    }

    fun setShowVideoDetails(value: Boolean) {
        if (_state.value.showVideoDetails == value) return
        configStore.setShowVideoDetails(value)
        _state.value = _state.value.copy(showVideoDetails = value)
    }

    fun setDolbyVision(value: Boolean) {
        if (_state.value.dolbyVision == value) return
        configStore.setDolbyVision(value)
        _state.value = _state.value.copy(dolbyVision = value)
        restartCurrent()
    }

    fun setPlaybackCacheEnabled(enabled: Boolean) {
        if (_state.value.playbackCacheEnabled == enabled) return
        val manager = cacheManager
        if (manager != null) {
            manager.setEnabled(enabled)
        } else {
            configStore.setPlaybackCacheEnabled(enabled)
        }
        _state.value = _state.value.copy(playbackCacheEnabled = enabled)
    }

    fun setPlaybackCacheCapacityGb(gb: Int) {
        val value = gb.coerceIn(
            PlaybackCacheManager.MIN_CAPACITY_GB,
            PlaybackCacheManager.MAX_CAPACITY_GB,
        )
        if (_state.value.playbackCacheCapacityGb == value) return
        val manager = cacheManager
        if (manager != null) {
            manager.setCapacityGb(value)
        } else {
            configStore.setPlaybackCacheCapacityGb(value)
        }
        _state.value = _state.value.copy(playbackCacheCapacityGb = value)
    }

    fun playbackCacheLocation(): String = cacheManager?.rootDir?.absolutePath.orEmpty()

    fun setUseNasLocal(value: Boolean) {
        if (_state.value.useNasLocal == value) return
        configStore.setUseNasLocal(value)
        _state.value = _state.value.copy(useNasLocal = value)
        if (_state.value.plan != null) {
            restartCurrent()
        } else {
            val itemGuid = lastRequestedItemGuid
            if (!itemGuid.isNullOrBlank() &&
                (_state.value.phase == PlayerPhase.ERROR || _state.value.phase == PlayerPhase.LOADING)
            ) {
                play(
                    itemGuid = itemGuid,
                    sourceIndex = lastRequestedSourceIndex,
                    preferredFormat = _state.value.format,
                    audioGuid = _state.value.selectedAudioGuid,
                )
            }
        }
    }

    fun clearPlaybackCache() {
        cacheManager?.clearCache()
    }

    private fun restartCurrent() {
        val plan = _state.value.plan ?: return
        val positionSec = (_progress.value.positionMs / 1000L).toInt()
        play(
            itemGuid = plan.itemGuid,
            sourceIndex = plan.sourceIndex,
            startPositionSec = positionSec,
            preferredFormat = _state.value.format,
            audioGuid = _state.value.selectedAudioGuid,
            preferredQuality = selectedQuality,
        )
    }

    fun selectQuality(option: PlaybackQualityOption) {
        val plan = _state.value.plan ?: return
        if (plan.selectedQualityId == option.id) {
            _state.value = _state.value.copy(panel = PlayerPanel.CONTROLS)
            return
        }
        _state.value = _state.value.copy(panel = PlayerPanel.CONTROLS)
        play(
            itemGuid = plan.playInfo.guid.ifBlank { plan.itemGuid },
            sourceIndex = plan.sourceIndex,
            startPositionSec = (_progress.value.positionMs / 1000L).toInt(),
            preferredFormat = _state.value.format,
            subtitleGuid = _state.value.selectedSubtitleGuid,
            autoSubtitle = !_state.value.subtitlesDisabled,
            audioGuid = _state.value.selectedAudioGuid,
            preferredQuality = option,
        )
    }

    fun setPanel(panel: PlayerPanel) {
        _state.value = _state.value.copy(panel = if (_state.value.panel == panel) PlayerPanel.CONTROLS else panel)
    }

    fun toggleHud() {
        _state.value = _state.value.copy(hudVisible = !_state.value.hudVisible)
    }

    fun selectEpisode(index: Int) {
        val plan = _state.value.plan ?: return
        val episode = plan.episodes.getOrNull(index) ?: return
        // Each local sample has a different projection. Always restore its native format.
        val format = if (plan.isDemo) VideoFormat.AUTO else _state.value.format
        play(
            itemGuid = episode.guid,
            sourceIndex = -1,
            startPositionSec = episode.watchedTs,
            preferredFormat = format,
            preferredQuality = null,
        )
    }

    fun nextEpisode() {
        val plan = _state.value.plan ?: return
        if (plan.currentIndex + 1 < plan.episodes.size) {
            selectEpisode(plan.currentIndex + 1)
        }
    }

    fun previousEpisode() {
        val plan = _state.value.plan ?: return
        if (plan.currentIndex > 0) {
            selectEpisode(plan.currentIndex - 1)
        }
    }

    fun selectSource(index: Int) {
        val plan = _state.value.plan ?: return
        if (index == plan.sourceIndex) return
        play(
            itemGuid = plan.playInfo.guid,
            sourceIndex = index,
            startPositionSec = (_progress.value.positionMs / 1000L).toInt(),
            preferredFormat = _state.value.format,
            preferredQuality = null,
        )
    }

    fun setSubtitlesEnabled(enabled: Boolean) {
        val state = _state.value
        if (!enabled) {
            state.selectedSubtitleGuid?.takeIf { it.isNotBlank() }?.let { lastEnabledSubtitleGuid = it }
            selectSubtitle(null, closePanel = false)
            return
        }
        val tracks = state.subtitleTracks
        if (tracks.isEmpty()) return
        val restored = lastEnabledSubtitleGuid
            ?.let { guid -> tracks.firstOrNull { it.guid == guid } }
            ?: tracks.firstOrNull { !it.isBitmap }
            ?: tracks.first()
        selectSubtitle(restored, closePanel = false)
    }

    fun selectSubtitle(track: SubtitleTrack?, closePanel: Boolean = true) {
        val plan = _state.value.plan ?: return
        val onDirectCinemaEngine = stereoEngine != null && !plan.isTranscoding

        if (track == null) {
            _state.value.selectedSubtitleGuid?.takeIf { it.isNotBlank() }?.let { lastEnabledSubtitleGuid = it }
            _state.value = _state.value.copy(
                selectedSubtitleGuid = null,
                subtitlesDisabled = true,
                subtitleText = "",
                panel = if (closePanel) PlayerPanel.CONTROLS else _state.value.panel,
            )
            if (onDirectCinemaEngine) {
                clearSubtitlesInPlace()
            } else {
                play(
                    itemGuid = plan.itemGuid,
                    sourceIndex = plan.sourceIndex,
                    startPositionSec = (_progress.value.positionMs / 1000L).toInt(),
                    preferredFormat = _state.value.format,
                    autoSubtitle = false,
                    audioGuid = _state.value.selectedAudioGuid,
                    preferredQuality = selectedQuality,
                )
            }
            return
        }

        lastEnabledSubtitleGuid = track.guid
        Log.i(
            TAG,
            "subtitle select ${track.title} guid=${track.guid.take(8)} " +
                "ext=${track.isExternal} bitmap=${track.isBitmap} direct=$onDirectCinemaEngine",
        )

        _state.value = _state.value.copy(
            selectedSubtitleGuid = track.guid,
            subtitlesDisabled = false,
            subtitleText = "",
            subtitleBitmap = null,
            panel = if (closePanel) PlayerPanel.CONTROLS else _state.value.panel,
        )

        // Direct Play: Media3 exposes both text and PGS bitmap tracks. Switch
        // live without restarting the 4K stream; onCues carries PGS bitmaps.
        if (onDirectCinemaEngine) {
            startSubtitleLoader(plan, track.guid)
            return
        }

        // HLS/transcode: the subtitle rendition is fixed by play/play, so
        // re-open with the selected subtitle_guid and resume at the position.
        play(
            itemGuid = plan.itemGuid,
            sourceIndex = plan.sourceIndex,
            startPositionSec = (_progress.value.positionMs / 1000L).toInt(),
            preferredFormat = _state.value.format,
            subtitleGuid = track.guid,
            autoSubtitle = false,
            audioGuid = _state.value.selectedAudioGuid,
            preferredQuality = selectedQuality,
        )
    }

    fun selectAudio(track: com.qiaokes.fntv.spatial.domain.model.AudioTrack) {
        val plan = _state.value.plan ?: return
        if (_state.value.selectedAudioGuid == track.guid) return
        val stateTracks = _state.value.audioTracks.ifEmpty { plan.audioTracks }
        val localFlatIndex = track.guid
            .takeIf { it.startsWith(com.qiaokes.fntv.spatial.ui.player.stereo2d3d.LOCAL_AUDIO_GUID_PREFIX) }
            ?.removePrefix(com.qiaokes.fntv.spatial.ui.player.stereo2d3d.LOCAL_AUDIO_GUID_PREFIX)
            ?.toIntOrNull()
        val index = localFlatIndex ?: stateTracks.indexOfFirst { it.guid == track.guid }
        _state.value = _state.value.copy(
            selectedAudioGuid = track.guid,
            panel = PlayerPanel.CONTROLS,
        )
        Log.i(
            TAG,
            "audio select ${track.title} idx=$index lang=${track.language} codec=${track.codecName}",
        )
        if (stereoEngine != null && !plan.isTranscoding) {
            stereoEngine?.selectAudioTrack(index, track)
            return
        }
        // A NAS transcode muxes exactly one audio stream, so a live Media3
        // track override cannot change it. Re-open the stream with the chosen
        // audio_guid and resume at the current position.
        play(
            itemGuid = plan.itemGuid,
            sourceIndex = plan.sourceIndex,
            startPositionSec = (_progress.value.positionMs / 1000L).toInt(),
            preferredFormat = _state.value.format,
            subtitleGuid = _state.value.selectedSubtitleGuid,
            autoSubtitle = !_state.value.subtitlesDisabled,
            audioGuid = track.guid,
            forceCompatibleTranscode = plan.isTranscoding,
            preferredQuality = selectedQuality,
        )
    }

    private fun findTextSubtitleFallback(
        plan: PlaybackPlan,
        bitmapTrack: SubtitleTrack,
    ): SubtitleTrack? {
        val textTracks = plan.subtitleTracks.filter { !it.isBitmap }
        if (textTracks.isEmpty()) return null
        val title = bitmapTrack.title
        val wantsTraditional = title.contains("繁") ||
            title.contains("Traditional", ignoreCase = true) ||
            title.contains("繁體")
        val wantsSimplified = title.contains("简") ||
            title.contains("Simplified", ignoreCase = true) ||
            title.contains("簡體") ||
            title.contains("简体")
        val wantsEnglish = title.contains("英") ||
            title.contains("English", ignoreCase = true)
        val preferred = when {
            wantsTraditional -> textTracks.firstOrNull {
                it.title.contains("Traditional", ignoreCase = true) ||
                    it.title.contains("繁") || it.title.contains("繁體")
            }
            wantsSimplified -> textTracks.firstOrNull {
                it.title.contains("Simplified", ignoreCase = true) ||
                    it.title.contains("简") || it.title.contains("簡")
            }
            wantsEnglish -> textTracks.firstOrNull {
                it.title.contains("English", ignoreCase = true) || it.title.contains("英")
            }
            else -> null
        }
        return preferred
            ?: textTracks.firstOrNull {
                it.language.isNotBlank() &&
                    it.language.equals(bitmapTrack.language, ignoreCase = true)
            }
            ?: textTracks.firstOrNull()
    }

    fun skipIntro() {
        val plan = _state.value.plan ?: return
        val target = plan.skipStartSec ?: return
        seekTo(target * 1000L)
    }

    fun skipOutro() {
        val plan = _state.value.plan ?: return
        if (plan.currentIndex + 1 < plan.episodes.size) {
            nextEpisode()
            return
        }
        val end = _progress.value.durationMs
        if (end > 0L) seekTo(end - 1000L) else seekTo(plan.durationSec * 1000L)
    }

    fun stop() {
        resumeAfterTransfer = false
        reportProgress(force = true)
        generation++
        prepareJob?.cancel()
        lastRequestedItemGuid = null
        selectedQuality = null
        synchronized(this) { attachedSurfaces.clear() }
        val keepFormat = _state.value.format
        releasePlayerInternal()
        _progress.value = PlayerProgressState()
        _state.value = buildPersistedState(format = keepFormat)
    }

    fun onStageDisposed() {
        detachStage()
    }

    fun onWindowDisposed() {
        detachWindow()
    }

    private fun startCypressPlayer(
        registeredUrl: String,
        volume: Float,
        currentGeneration: Int,
    ) {
        val newPlayer = CypressMediaPlayer()
        player = newPlayer
        registerPlayerCallbacks(newPlayer, currentGeneration)
        newPlayer.setVolume(volume)
        newPlayer.setPlaybackSpeed(_state.value.speed)
        newPlayer.setLoop(false)
        val dataSourceOk = newPlayer.setDataSource(registeredUrl)
        if (!dataSourceOk) {
            throw IllegalStateException("无法设置视频地址")
        }
        newPlayer.prepareAsync()
    }

    @OptIn(UnstableApi::class)
    private fun playbackDataSource(plan: PlaybackPlan, isHls: Boolean): DataSource.Factory? = when {
        plan.isDemo -> DataSource.Factory { AssetDataSource(appContext) }
        isHls -> null
        else -> {
            val base = directDataSourceFactory ?: FntvOkHttpDataSource.Factory(
                client = proxy.sharedRelayClient(),
                cloudProbeClient = proxy.cloudProbeClient(),
                primary = plan.target,
                fallback = plan.fallbackTarget,
            ).also { directDataSourceFactory = it }
            val session = cacheSession
            if (session != null) PlaybackCacheDataSource.Factory(base, session) else base
        }
    }

    private fun playbackCacheIdentity(plan: PlaybackPlan): String {
        val media = plan.playInfo.guid.ifBlank { plan.playInfo.mediaGuid }
            .ifBlank { plan.itemGuid }
        val targetKey = if (plan.isTranscoding) {
            "transcode:${plan.transcodeResolution}:${plan.transcodeBitrate}:${plan.selectedQualityId}"
        } else {
            val raw = plan.target.url.substringBefore('?')
            val canonical = runCatching {
                java.net.URI(raw).let { "${it.host.orEmpty()}${it.path.orEmpty()}" }
            }.getOrDefault(raw)
            "direct:$canonical"
        }
        return listOf(plan.itemGuid, media, plan.sourceIndex, plan.selectedQualityId, targetKey)
            .joinToString("|")
    }

    /**
     * 115 cloud direct playback paces separate Range opens to one request per
     * second, which caps block-based caching near 80 Mbps. Keep very high
     * bitrate remuxes on the original single-stream path; everything else
     * (including ordinary 4K/1080p) still goes through the playback cache.
     */
    private fun bypassProgressiveCache(plan: PlaybackPlan): Boolean {
        if (plan.target.isHlsStream || !plan.target.isCloudDirect) return false
        if (plan.target.cloudType != CloudStorageInfo.TYPE_115) return false
        val bitrate = plan.videoTracks.getOrNull(plan.sourceIndex)?.bitrate ?: 0L
        return bitrate > 60_000_000L
    }

    private fun startCinemaEngine(
        registeredUrl: String,
        plan: PlaybackPlan,
        startPosMs: Long,
        volume: Float,
        stereoLevel: Stereo3DLevel,
        currentGeneration: Int,
        directSurfaceMode: Boolean = false,
        directDataSourceFactory: androidx.media3.datasource.DataSource.Factory? = null,
        nativeStereoLayout: StereoMode = plan.format.stereo,
        superResolutionMode: SuperResolutionMode = _state.value.superResolutionMode,
        audioGuid: String = plan.selectedAudioGuid,
    ) {
        val isHls = plan.target.isHlsStream
        val track = plan.videoTracks.getOrNull(plan.sourceIndex)
        val startPaused = !desiredAutoPlay
        lateinit var engine: Stereo2D3DPlaybackEngine
        engine = Stereo2D3DPlaybackEngine(
            context = appContext,
            depthModel = _state.value.depthModel,
            startPaused = startPaused,
            listener = object : Stereo2D3DPlaybackListener {
                override fun onPrepared(durationMs: Long, videoWidth: Int, videoHeight: Int) {
                    scope.launch {
                        if (currentGeneration != generation) return@launch
                        prepared = true
                        if (durationMs > 0L) {
                            _progress.value = _progress.value.copy(durationMs = durationMs)
                        }
                        updateDecodedVideoSize(videoWidth, videoHeight)
                        val autoPlay = desiredAutoPlay && engine.shouldPlayWhenReady
                        if (autoPlay) {
                            runCatching { engine.play() }
                        }
                        _state.value = _state.value.copy(
                            phase = if (autoPlay) PlayerPhase.PLAYING else PlayerPhase.PAUSED,
                            playing = autoPlay,
                            autoPlayPending = false,
                        )
                        if (plan.isTranscoding && !plan.playLink.isNullOrBlank()) {
                            reportProgress(force = false, keepAlive = true)
                        }
                    }
                }

                override fun onStarted() {
                    scope.launch {
                        if (currentGeneration != generation) return@launch
                        _state.value = _state.value.copy(
                            phase = PlayerPhase.PLAYING,
                            playing = true,
                            autoPlayPending = false,
                        )
                    }
                }

                override fun onPaused() {
                    scope.launch {
                        if (currentGeneration != generation) return@launch
                        if (_state.value.phase == PlayerPhase.PLAYING) {
                            _state.value = _state.value.copy(
                                phase = PlayerPhase.PAUSED,
                                playing = false,
                                autoPlayPending = false,
                            )
                        }
                    }
                }

                override fun onCompleted() {
                    scope.launch {
                        if (currentGeneration != generation) return@launch
                        reportProgress(force = true)
                        val hasNext = (_state.value.plan?.currentIndex ?: 0) + 1 <
                            (_state.value.plan?.episodes?.size ?: 0)
                        _state.value = _state.value.copy(
                            phase = PlayerPhase.ENDED,
                            playing = false,
                            endedWithNext = hasNext,
                            panel = PlayerPanel.CONTROLS,
                            hudVisible = true,
                        )
                    }
                }

                override fun onSeekCompleted() {
                    scope.launch {
                        if (currentGeneration != generation) return@launch
                        pendingSeekTargetMs = -1L
                        pendingSeekDeadlineMs = 0L
                        updateSubtitle(_progress.value.positionMs)
                    }
                }

                override fun onVideoSizeChanged(width: Int, height: Int) {
                    scope.launch {
                        if (currentGeneration != generation) return@launch
                        updateDecodedVideoSize(width, height)
                    }
                }

                override fun onError(message: String) {
                    handleCinemaError(
                        currentGeneration = currentGeneration,
                        error = PlaybackErrorInfo(PlaybackErrorKind.OTHER, message),
                    )
                }

                override fun onError(error: PlaybackErrorInfo) {
                    handleCinemaError(
                        currentGeneration = currentGeneration,
                        error = error,
                    )
                }

                override fun onTelemetry(telemetry: DepthTelemetry) {
                    if (currentGeneration != generation) return
                    if (_depthTelemetry.value != telemetry) {
                        _depthTelemetry.value = telemetry
                    }
                }

                override fun onSrTelemetry(telemetry: SrTelemetry) {
                    if (currentGeneration != generation) return
                    if (_srTelemetry.value != telemetry) {
                        _srTelemetry.value = telemetry
                    }
                }

                override fun onColorPipelineChanged(description: String) {
                    scope.launch {
                        if (currentGeneration != generation) return@launch
                        if (_state.value.colorPipelineLabel != description) {
                            _state.value = _state.value.copy(colorPipelineLabel = description)
                        }
                    }
                }

                override fun onEmbeddedSubtitle(text: String) {
                    scope.launch {
                        if (currentGeneration != generation) return@launch
                        Log.i(
                            TAG,
                            "onEmbeddedSubtitle len=${text.length} active=$embeddedSubtitleActive " +
                                "static=${staticSubtitleCues.size} segs=${subtitleSegments.size}",
                        )
                        if (embeddedSubtitleActive && staticSubtitleCues.isEmpty() && subtitleSegments.isEmpty()) {
                            setSubtitleText(text)
                        }
                    }
                }

                override fun onEmbeddedSubtitleBitmap(
                    bitmap: android.graphics.Bitmap?,
                    position: Float,
                    size: Float,
                    bitmapHeight: Float,
                ) {
                    scope.launch {
                        if (currentGeneration != generation || !embeddedSubtitleActive) return@launch
                        if (bitmap != null) {
                            Log.i(
                                TAG,
                                "onEmbeddedSubtitleBitmap ${bitmap.width}x${bitmap.height} " +
                                    "pos=$position size=$size h=$bitmapHeight",
                            )
                            if (_state.value.subtitleBitmap !== bitmap ||
                                _state.value.subtitleBitmapPosition != position ||
                                _state.value.subtitleBitmapHeight != bitmapHeight ||
                                _state.value.subtitleBitmapSize != size
                            ) {
                                _state.value = _state.value.copy(
                                    subtitleText = "",
                                    subtitleBitmap = bitmap,
                                    subtitleBitmapPosition = position,
                                    subtitleBitmapSize = size,
                                    subtitleBitmapHeight = bitmapHeight,
                                )
                            }
                        } else if (_state.value.subtitleBitmap != null) {
                            _state.value = _state.value.copy(
                                subtitleBitmap = null,
                                subtitleBitmapPosition = 0f,
                                subtitleBitmapSize = 0f,
                                subtitleBitmapHeight = 0f,
                            )
                        }
                    }
                }

                override fun onAmbientLight(sample: AmbientLightSample) {
                    if (currentGeneration != generation) return
                    _ambientLight.value = sample
                }

                override fun onSmartSrProfile(profile: SmartSrProfile) {
                    scope.launch {
                        if (currentGeneration != generation) return@launch
                        if (_state.value.smartSrProfile != profile) {
                            _state.value = _state.value.copy(smartSrProfile = profile)
                        }
                    }
                }

                override fun onAudioTracksDiscovered(
                    tracks: List<com.qiaokes.fntv.spatial.domain.model.AudioTrack>,
                    selectedIndex: Int,
                ) {
                    scope.launch {
                        if (currentGeneration != generation) return@launch
                        val currentPlan = _state.value.plan ?: return@launch
                        if (currentPlan.isTranscoding) return@launch
                        // For unprobed STRM/cloud direct links where fnOS API returned 0 (or fewer)
                        // audio tracks, populate live Media3 tracks so the user can switch dubs in-place.
                        if (_state.value.audioTracks.size < tracks.size) {
                            val activeGuid = tracks.getOrNull(selectedIndex)?.guid
                                ?: tracks.firstOrNull()?.guid.orEmpty()
                            _state.value = _state.value.copy(
                                plan = currentPlan.copy(audioTracks = tracks),
                                audioTracks = tracks,
                                selectedAudioGuid = activeGuid,
                            )
                            Log.i(TAG, "Adopted ${tracks.size} Media3 audio tracks (active=$activeGuid)")
                        }
                    }
                }
            },
        )
        stereoEngine = engine
        engine.updateSpatialAudioEntity(spatialAudioEntity)
        // A direct source contains all tracks. The NAS only applies audio_guid
        // itself when transcoding, so also pass the plan to the local player.
        if (!plan.isTranscoding && plan.audioTracks.size > 1 && audioGuid.isNotBlank()) {
            val index = plan.audioTracks.indexOfFirst { it.guid == audioGuid }
            if (index >= 0) engine.selectAudioTrack(index, plan.audioTracks[index])
        }
        engine.start(
            mediaUrl = registeredUrl,
            isHls = isHls,
            startPositionMs = startPosMs,
            volume = volume,
            brightness = _state.value.brightness,
            speed = _state.value.speed,
            stereoLevel = stereoLevel,
            superResolutionMode = superResolutionMode,
            preferDolbyVisionDecoder = _state.value.dolbyVision,
            sourceColorTransferHint = track?.colorTransfer.orEmpty(),
            sourceBitDepthHint = track?.bitDepth ?: 8,
            isAnimeContentHint = plan.isAnimeContentHint,
            nativeStereoContent = nativeStereoLayout != StereoMode.MONO,
            nativeStereoLayout = nativeStereoLayout,
            hdrBrightness = _state.value.hdrBrightness,
            videoSaturation = _state.value.videoSaturation,
            videoContrast = _state.value.videoContrast,
            highNitsClip = _state.value.highNitsClip,
            colorVivid = _state.value.colorVivid,
            hdrDarkDetail = _state.value.hdrDarkDetail,
            highBitDepth = _state.value.highBitDepth,
            wideOutput = _state.value.wideOutput,
            spatialAudioEnabled = _state.value.spatialAudio,
            subtitle3DDistance = _state.value.subtitle3DDistance,
            subtitleSettings = _state.value.subtitleSettings,
            directSurfaceMode = directSurfaceMode,
            directDataSourceFactory = directDataSourceFactory,
            initialVideoWidth = track?.width ?: 0,
            initialVideoHeight = track?.height ?: 0,
            waitForEntrance = !hasStageSurface(),
        )
        debugFrameCapturePath?.takeIf { it.isNotBlank() }?.let { path ->
            Log.i(TAG, "debug frame capture armed until window bind -> $path")
            engine.setDebugCapturePath(path)
        }
    }

    /**
     * Switches live between CypressMediaPlayer (MV-HEVC), zero-copy 8K VR
     * ExoPlayer, and the unified GPU 4K Cinema Engine while keeping subtitles
     * and playback timestamp.
     */
    private fun switchPlaybackBackendInPlace(
        useCinemaEngine: Boolean,
        directSurfaceMode: Boolean = false,
        nativeStereoLayout: StereoMode = _state.value.effectiveFormat().stereo,
    ) {
        val plan = _state.value.plan ?: return
        val keepAutoPlay = desiredAutoPlay || _state.value.playing
        desiredAutoPlay = keepAutoPlay
        val resumePosMs = _progress.value.positionMs.coerceAtLeast(0L)
        val volume = _state.value.volume
        val nextGen = ++generation
        val isHls = plan.target.isHlsStream

        runCatching { player?.pause() }
        runCatching { player?.unregisterCypressMediaPlayerCallback() }
        runCatching { player?.close() }
        player = null
        runCatching { stereoEngine?.release() }
        stereoEngine = null
        _ambientLight.value = AmbientLightSample()
        prepared = false
        startPositionMs = resumePosMs
        pendingSeekTargetMs = -1L
        pendingSeekDeadlineMs = 0L

        try {
            if (useCinemaEngine) {
                val url = if (isHls) {
                    proxyUrl ?: proxy.register(
                        target = plan.target,
                        fallback = plan.fallbackTarget,
                        cacheSession = cacheSession,
                        isOnDemandTranscode = plan.isTranscoding,
                    ).also { proxyUrl = it }
                } else {
                    plan.target.url
                }
                startCinemaEngine(
                    registeredUrl = url,
                    plan = plan,
                    startPosMs = resumePosMs,
                    volume = volume,
                    stereoLevel = if (directSurfaceMode) Stereo3DLevel.OFF else _state.value.stereo3DLevel,
                    currentGeneration = nextGen,
                    directSurfaceMode = directSurfaceMode,
                    directDataSourceFactory = playbackDataSource(plan, isHls),
                    nativeStereoLayout = nativeStereoLayout,
                    audioGuid = _state.value.selectedAudioGuid ?: plan.selectedAudioGuid,
                )
            } else {
                val url = proxyUrl ?: proxy.register(
                    target = plan.target,
                    fallback = plan.fallbackTarget,
                    cacheSession = cacheSession,
                    isOnDemandTranscode = plan.isTranscoding,
                ).also { proxyUrl = it }
                startCypressPlayer(
                    registeredUrl = url,
                    volume = volume,
                    currentGeneration = nextGen,
                )
            }
            _state.value = _state.value.copy(
                phase = if (keepAutoPlay) PlayerPhase.LOADING else PlayerPhase.PAUSED,
                playing = false,
                autoPlayPending = keepAutoPlay,
                error = null,
                backendGeneration = nextGen,
            )
            startPolling(nextGen)
            // A new engine starts with embedded text tracks disabled. Re-apply the
            // user's selected subtitle after every backend switch (2D <-> 3D,
            // Cypress <-> Cinema) or embedded subtitles silently disappear.
            startSubtitleLoader(plan, _state.value.selectedSubtitleGuid.orEmpty())
        } catch (error: Throwable) {
            Log.e(TAG, "Failed to switch playback backend", error)
            _state.value = _state.value.copy(
                phase = PlayerPhase.ERROR,
                playing = false,
                error = error.message ?: "切换播放引擎失败",
            )
        }
    }

    private fun maybeStart() {
        if (!hasAttachedSurface() || !prepared || !desiredAutoPlay) return
        if (_state.value.phase != PlayerPhase.PREPARED && _state.value.phase != PlayerPhase.LOADING) return
        val current = player ?: return
        val startGen = generation
        scope.launch {
            if (startGen != generation || !desiredAutoPlay) return@launch
            if (startPositionMs > 0L) {
                runCatching { current.seekTo(startPositionMs) }
                delay(120)
            }
            if (startGen != generation || !desiredAutoPlay) return@launch
            runCatching {
                current.play()
                _state.value = _state.value.copy(
                    phase = PlayerPhase.PLAYING,
                    playing = true,
                    autoPlayPending = false,
                )
            }
        }
    }

    private fun registerPlayerCallbacks(current: CypressMediaPlayer, currentGeneration: Int) {
        current.registerCypressMediaPlayerCallback(object : CypressMediaPlayerCallback {
            override fun onPrepared() {
                scope.launch {
                    if (currentGeneration != generation) return@launch
                    prepared = true
                    val duration = runCatching { current.getDuration() }.getOrDefault(0L)
                    val vw = runCatching { current.getVideoWidth() }.getOrDefault(0)
                    val vh = runCatching { current.getVideoHeight() }.getOrDefault(0)
                    Log.i(TAG, "onPrepared duration=$duration size=${vw}x$vh")
                    if (duration > 0L) {
                        _progress.value = _progress.value.copy(durationMs = duration)
                    }
                    updateDecodedVideoSize(vw, vh)
                    val autoPlay = desiredAutoPlay
                    _state.value = _state.value.copy(
                        phase = if (autoPlay) PlayerPhase.PREPARED else PlayerPhase.PAUSED,
                        playing = false,
                        autoPlayPending = autoPlay,
                    )
                    if (_state.value.plan?.let { it.isTranscoding && !it.playLink.isNullOrBlank() } == true) {
                        reportProgress(force = false, keepAlive = true)
                    }
                    if (autoPlay) {
                        maybeStart()
                    }
                    if (!hasAttachedSurface() && startPositionMs > 0L) {
                        runCatching { current.seekTo(startPositionMs) }
                    }
                }
            }

            override fun onStarted() {
                scope.launch {
                    if (currentGeneration != generation) return@launch
                    Log.i(TAG, "onStarted")
                    _state.value = _state.value.copy(
                        phase = PlayerPhase.PLAYING,
                        playing = true,
                        autoPlayPending = false,
                    )
                }
            }

            override fun onCompleted() {
                scope.launch {
                    if (currentGeneration != generation) return@launch
                    reportProgress(force = true)
                    val hasNext = (_state.value.plan?.currentIndex ?: 0) + 1 < (_state.value.plan?.episodes?.size ?: 0)
                    _state.value = _state.value.copy(
                        phase = PlayerPhase.ENDED,
                        playing = false,
                        endedWithNext = hasNext,
                        panel = PlayerPanel.CONTROLS,
                        hudVisible = true,
                    )
                }
            }

            override fun onSeekToCompleted() {
                scope.launch {
                    if (currentGeneration != generation) return@launch
                    pendingSeekTargetMs = -1L
                    pendingSeekDeadlineMs = 0L
                    updateSubtitle(_progress.value.positionMs)
                }
            }

            override fun onPaused() {
                scope.launch {
                    if (currentGeneration != generation) return@launch
                    _state.value = _state.value.copy(phase = PlayerPhase.PAUSED, playing = false)
                }
            }

            override fun onStopped() {
                scope.launch {
                    if (currentGeneration != generation) return@launch
                    _state.value = _state.value.copy(playing = false)
                }
            }

            override fun onVideoSizeChanged(width: Int, height: Int) {
                scope.launch {
                    if (currentGeneration != generation) return@launch
                    if (width <= 0 || height <= 0) return@launch
                    Log.i(TAG, "onVideoSizeChanged ${width}x$height")
                    updateDecodedVideoSize(width, height)
                }
            }

            override fun onError(error: CypressMediaPlayerErrorCode) {
                scope.launch {
                    if (currentGeneration != generation) return@launch
                    Log.e(TAG, "Cypress player error: ${error.code} (${error.name})")
                    val activePlan = _state.value.plan
                    if (activePlan != null && !activePlan.isTranscoding && !directPlayFallbackAttempted) {
                        directPlayFallbackAttempted = true
                        Log.w(TAG, "Cypress direct play failed (${error.code}); retrying with compatible transcode")
                        val resumeSec = (_progress.value.positionMs / 1000L).toInt()
                        play(
                            itemGuid = activePlan.itemGuid,
                            sourceIndex = activePlan.sourceIndex,
                            startPositionSec = resumeSec,
                            preferredFormat = _state.value.format,
                            subtitleGuid = _state.value.selectedSubtitleGuid,
                            autoSubtitle = !_state.value.subtitlesDisabled,
                            audioGuid = _state.value.selectedAudioGuid,
                            forceCompatibleTranscode = true,
                        )
                        return@launch
                    }
                    _state.value = _state.value.copy(
                        phase = PlayerPhase.ERROR,
                        playing = false,
                        error = "播放失败（错误码 ${error.code}）",
                    )
                }
            }
        })
    }

    private fun handleCinemaError(currentGeneration: Int, error: PlaybackErrorInfo) {
        scope.launch {
            if (currentGeneration != generation) return@launch
            Log.e(
                TAG,
                "Cinema4K engine error: ${error.message} (kind=${error.kind}, http=${error.httpStatusCode})",
            )
            val activePlan = _state.value.plan
            if (activePlan != null &&
                error.kind == PlaybackErrorKind.HLS_MISMATCH &&
                error.resolvedHlsTarget != null &&
                !hlsUpgradeAttempted
            ) {
                hlsUpgradeAttempted = true
                Log.i(TAG, "Direct stream resolved to HLS playlist; switching engine to HLS mode in place")
                val updatedPlan = activePlan.copy(target = error.resolvedHlsTarget)
                proxyUrl?.let { runCatching { proxy.unregister(it) } }
                cacheSession?.onCacheDisabled()
                proxyUrl = withContext(Dispatchers.IO) {
                    proxy.register(
                        target = updatedPlan.target,
                        fallback = updatedPlan.fallbackTarget,
                        cacheSession = cacheSession,
                        isOnDemandTranscode = updatedPlan.isTranscoding,
                    )
                }
                if (currentGeneration != generation) return@launch
                _state.value = _state.value.copy(plan = updatedPlan, error = null)
                val effectiveFormat = _state.value.effectiveFormat()
                switchPlaybackBackendInPlace(
                    useCinemaEngine = effectiveFormat != VideoFormat.MV_HEVC_3D,
                    directSurfaceMode = effectiveFormat.isImmersive,
                    nativeStereoLayout = effectiveFormat.stereo,
                )
                return@launch
            }
            val now = System.currentTimeMillis()
            if (activePlan != null &&
                lastTranscodeRecoveryAtMs > 0L &&
                now - lastTranscodeRecoveryAtMs >= TRANSCODE_RECOVERY_RESET_MS
            ) {
                transcodeRecoveryCount = 0
            }
            if (activePlan != null &&
                shouldRecoverTranscodeSession(
                    isTranscoding = activePlan.isTranscoding,
                    isDemo = activePlan.isDemo,
                    errorKind = error.kind,
                    recentRecoveries = transcodeRecoveryCount,
                    maxRecoveries = MAX_TRANSCODE_RECOVERIES,
                )
            ) {
                transcodeRecoveryCount++
                lastTranscodeRecoveryAtMs = now
                val resumeSec = (_progress.value.positionMs / 1000L).toInt()
                Log.w(
                    TAG,
                    "Transcode session expired (HTTP ${error.httpStatusCode}); " +
                        "reopening play_link at ${resumeSec}s (attempt $transcodeRecoveryCount/$MAX_TRANSCODE_RECOVERIES)",
                )
                play(
                    itemGuid = activePlan.itemGuid,
                    sourceIndex = activePlan.sourceIndex,
                    startPositionSec = resumeSec,
                    preferredFormat = _state.value.format,
                    subtitleGuid = _state.value.selectedSubtitleGuid,
                    autoSubtitle = !_state.value.subtitlesDisabled,
                    audioGuid = _state.value.selectedAudioGuid,
                    forceCompatibleTranscode = true,
                    preserveTranscodeRecovery = true,
                    preferredQuality = selectedQuality,
                )
                return@launch
            }
            // Automatic lossless-to-4K-compatible fallback on exotic codecs/containers.
            if (activePlan != null && !activePlan.isDemo && !activePlan.isTranscoding && !directPlayFallbackAttempted) {
                directPlayFallbackAttempted = true
                Log.w(TAG, "Direct play failed (${error.message}); retrying with 4K compatible transcode")
                val resumeSec = (_progress.value.positionMs / 1000L).toInt()
                play(
                    itemGuid = activePlan.itemGuid,
                    sourceIndex = activePlan.sourceIndex,
                    startPositionSec = resumeSec,
                    preferredFormat = _state.value.format,
                    subtitleGuid = _state.value.selectedSubtitleGuid,
                    autoSubtitle = !_state.value.subtitlesDisabled,
                    audioGuid = _state.value.selectedAudioGuid,
                    forceCompatibleTranscode = true,
                )
                return@launch
            }
            _state.value = _state.value.copy(
                phase = PlayerPhase.ERROR,
                playing = false,
                error = error.message,
            )
        }
    }

    private fun cancelSubtitleSegmentFetches() {
        subtitleSegmentJobs.values.forEach { it.cancel() }
        subtitleSegmentJobs.clear()
        subtitlePending.clear()
    }

    private fun cancelAllSubtitleJobs() {
        subtitleLoadJob?.cancel()
        subtitleLoadJob = null
        cancelSubtitleSegmentFetches()
        subtitleRetryAfterMs.clear()
    }

    private fun clearSubtitlesInPlace() {
        subtitleGeneration++
        cancelAllSubtitleJobs()
        subtitleSegments = emptyList()
        subtitleSegmentCues.clear()
        staticSubtitleCues = emptyList()
        embeddedSubtitleActive = false
        _state.value = _state.value.copy(
            subtitleBitmap = null,
            subtitleBitmapPosition = 0f,
            subtitleBitmapSize = 0f,
            subtitleBitmapHeight = 0f,
        )
        stereoEngine?.selectEmbeddedSubtitle(enabled = false)
        setSubtitleText("")
    }

    private fun startSubtitleLoader(plan: PlaybackPlan, guid: String) {
        cancelAllSubtitleJobs()
        subtitlePlan = plan
        subtitleSegments = emptyList()
        subtitleSegmentCues.clear()
        staticSubtitleCues = emptyList()
        embeddedSubtitleActive = false
        _state.value = _state.value.copy(
            subtitleBitmap = null,
            subtitleBitmapPosition = 0f,
            subtitleBitmapSize = 0f,
            subtitleBitmapHeight = 0f,
        )
        val effectiveGuid = guid.ifBlank {
            if (_state.value.subtitlesDisabled) {
                ""
            } else {
                plan.subtitleTracks.firstOrNull { !it.isBitmap }?.guid.orEmpty()
            }
        }
        if (effectiveGuid.isBlank()) {
            subtitleGeneration++
            stereoEngine?.selectEmbeddedSubtitle(enabled = false)
            setSubtitleText("")
            return
        }
        val track = plan.subtitleTracks.firstOrNull { it.guid == effectiveGuid }
        val gen = ++subtitleGeneration
        val isHlsTarget = plan.target.isHlsStream
        Log.i(
            TAG,
            "subtitle load guid=${effectiveGuid.take(8)} tracks=${plan.subtitleTracks.size} " +
                "track=${track?.title.orEmpty()} ext=${track?.isExternal} bitmap=${track?.isBitmap} " +
                "hls=$isHlsTarget",
        )

        // Fast path: Direct Play embedded container subtitles (SRT/ASS/VTT/PGS) are
        // extracted directly by Media3 ExoPlayer. Skip the futile /subtitle/dl HTTP
        // round trip (which only serves external sidecars and wastes 150-300ms+).
        if (!isHlsTarget && track != null && !track.isExternal && stereoEngine != null) {
            val embeddedIndex = plan.subtitleTracks
                .filter { !it.isExternal }
                .indexOfFirst { it.guid == track.guid }
            embeddedSubtitleActive = true
            stereoEngine?.selectEmbeddedSubtitle(
                enabled = true,
                preferredIndex = embeddedIndex,
                preferredLanguage = track.language,
                preferredLabel = track.title,
            )
            Log.i(TAG, "subtitle enabled via ExoPlayer embedded track index=$embeddedIndex (${track.title})")
            return
        }

        subtitleLoadJob = scope.launch {
            // 1. Only inspect the HLS master playlist for embedded tracks. An
            //    external VTT/ASS sidecar is always more reliable than the NAS
            //    transcode session's subtitle.m3u8 (whose segments can expire).
            val subtitlePlaylistUrl = if (isHlsTarget && (track == null || !track.isExternal)) {
                val master = withContext(Dispatchers.IO) {
                    repository.fetchText(plan.target.url, plan.target.headers)
                }
                if (gen != subtitleGeneration) return@launch
                master?.let { findSubtitlePlaylistUrl(it, plan.target.url) }
            } else {
                null
            }

            if (subtitlePlaylistUrl != null) {
                stereoEngine?.selectEmbeddedSubtitle(enabled = false)
                Log.i(TAG, "subtitle hls playlist=$subtitlePlaylistUrl")
                val playlist = withContext(Dispatchers.IO) {
                    repository.fetchText(subtitlePlaylistUrl, plan.target.headers)
                }
                if (gen != subtitleGeneration) return@launch
                subtitleSegments = playlist
                    ?.let { parseSubtitleSegments(it, subtitlePlaylistUrl) }
                    .orEmpty()
                Log.i(TAG, "subtitle hls segments=${subtitleSegments.size} url=$subtitlePlaylistUrl")
                updateSubtitle(_progress.value.positionMs)
                return@launch
            }

            // 2. Try downloading text sidecar from fnOS (/v/api/v1/subtitle/dl/{guid}).
            val sidecar = withContext(Dispatchers.IO) {
                runCatching { repository.downloadSubtitle(effectiveGuid) }.getOrNull()
            }
            if (gen != subtitleGeneration) return@launch
            val parsedSidecar = sidecar
                ?.takeIf { it.isNotBlank() }
                ?.let { SubtitleParser.parse(it) }
                .orEmpty()
            Log.i(
                TAG,
                "subtitle sidecar len=${sidecar?.length ?: 0} cues=${parsedSidecar.size} " +
                    "head=${sidecar?.take(60)?.replace('\n', ' ')?.replace('\r', ' ')}",
            )
            if (parsedSidecar.isNotEmpty()) {
                staticSubtitleCues = parsedSidecar
                embeddedSubtitleActive = false
                stereoEngine?.selectEmbeddedSubtitle(enabled = false)
                Log.i(TAG, "subtitle sidecar cues=${staticSubtitleCues.size}")
                updateSubtitle(_progress.value.positionMs)
                return@launch
            }

            // 3. Direct Play embedded subtitle fallback: select the exact container text track
            //    inside Media3 ExoPlayer (zero transcoding, instant switching!).
            if (track != null && !track.isExternal && stereoEngine != null) {
                val embeddedIndex = plan.subtitleTracks
                    .filter { !it.isExternal }
                    .indexOfFirst { it.guid == track.guid }
                embeddedSubtitleActive = true
                stereoEngine?.selectEmbeddedSubtitle(
                    enabled = true,
                    preferredIndex = embeddedIndex,
                    preferredLanguage = track.language,
                    preferredLabel = track.title,
                )
                Log.i(TAG, "subtitle embedded enabled index=$embeddedIndex title=${track.title}")
                Log.i(TAG, "subtitle enabled via ExoPlayer embedded track index=$embeddedIndex (${track.title})")
            } else {
                stereoEngine?.selectEmbeddedSubtitle(enabled = false)
                setSubtitleText("")
            }
        }
    }

    private fun findSubtitlePlaylistUrl(master: String, masterUrl: String): String? {
        val line = master.lineSequence().firstOrNull {
            it.startsWith("#EXT-X-MEDIA:", ignoreCase = true) &&
                it.contains("TYPE=SUBTITLES", ignoreCase = true)
        } ?: return null
        val uri = Regex("URI=\"([^\"]+)\"").find(line)?.groupValues?.getOrNull(1)
            ?: return null
        return resolveUrl(masterUrl, uri)
    }

    private fun parseSubtitleSegments(playlist: String, playlistUrl: String): List<HlsSubtitleSegment> {
        val segments = mutableListOf<HlsSubtitleSegment>()
        var startMs = 0L
        var durationMs = 0L
        playlist.lineSequence().forEach { raw ->
            val line = raw.trim()
            when {
                line.startsWith("#EXTINF:", ignoreCase = true) -> {
                    durationMs = ((line.substringAfter(':').substringBefore(',').toDoubleOrNull() ?: 0.0) * 1000).toLong()
                }
                line.isNotEmpty() && !line.startsWith("#") -> {
                    segments += HlsSubtitleSegment(
                        startMs = startMs,
                        durationMs = durationMs.coerceAtLeast(1L),
                        url = resolveUrl(playlistUrl, line),
                    )
                    startMs += durationMs
                    durationMs = 0L
                }
            }
        }
        return segments
    }

    private fun resolveUrl(base: String, relative: String): String {
        return runCatching { java.net.URI(base).resolve(relative).toString() }
            .getOrElse { relative }
    }

    private fun ensureSubtitleSegment(plan: PlaybackPlan, index: Int) {
        if (index !in subtitleSegments.indices) return
        val segment = subtitleSegments[index]
        val key = segment.startMs
        if (subtitleSegmentCues.containsKey(key)) return
        val nowElapsed = SystemClock.elapsedRealtime()
        if (nowElapsed < (subtitleRetryAfterMs[key] ?: 0L)) return
        if (!subtitlePending.add(key)) return
        val gen = subtitleGeneration
        val job = scope.launch {
            val text = repository.fetchText(segment.url, plan.target.headers)
            if (gen != subtitleGeneration) return@launch
            subtitlePending.remove(key)
            subtitleSegmentJobs.remove(key)
            if (text != null) {
                subtitleRetryAfterMs.remove(key)
                subtitleSegmentCues[key] = text
                    .takeIf { it.isNotBlank() }
                    ?.let { SubtitleParser.parse(it) }
                    .orEmpty()
                Log.i(
                    TAG,
                    "subtitle segment index=$index len=${text.length} " +
                        "cues=${subtitleSegmentCues[key]?.size}",
                )
                updateSubtitle(_progress.value.positionMs)
            } else {
                subtitleRetryAfterMs[key] = SystemClock.elapsedRealtime() + SUBTITLE_RETRY_COOLDOWN_MS
                Log.w(TAG, "subtitle segment index=$index fetch failed; will retry after cooldown")
            }
        }
        subtitleSegmentJobs[key] = job
    }

    private fun updateSubtitle(mediaTimeMs: Long) {
        val positionMs = _state.value.subtitleSettings.cueTimeMs(mediaTimeMs)
        if (staticSubtitleCues.isNotEmpty()) {
            setSubtitleText(SubtitleParser.cueAt(staticSubtitleCues, positionMs))
            return
        }
        val plan = subtitlePlan ?: return
        val segments = subtitleSegments
        if (segments.isEmpty()) return
        val match = segments.binarySearchBy(positionMs) { it.startMs }
        val index = if (match >= 0) match else (-match - 2).coerceAtLeast(0)
        // Never proactively fetch `index - 1`: after a seek, fnOS transcodes
        // forward from `index`, so `index - 1` does not exist and hangs until
        // timeout. Sequential playback already caches `index - 1` beforehand.
        for (fetchIdx in nextHlsSubtitlePrefetchIndices(index, segments.size)) {
            ensureSubtitleSegment(plan, fetchIdx)
        }
        fun cuesIn(i: Int) = segments.getOrNull(i)?.let { subtitleSegmentCues[it.startMs] }.orEmpty()
        setSubtitleText(SubtitleParser.cueAt(cuesIn(index), positionMs, cuesIn(index - 1), cuesIn(index + 1)))
    }

    private fun setSubtitleText(text: String) {
        if (text != _state.value.subtitleText) {
            Log.i(
                TAG,
                "subtitle cue len=${text.length} pos=${_progress.value.positionMs} " +
                    "text=${text.take(48).replace('\n', ' ')}",
            )
            _state.value = if (text.isNotBlank() && _state.value.subtitleBitmap != null) {
                _state.value.copy(
                    subtitleText = text,
                    subtitleBitmap = null,
                    subtitleBitmapPosition = 0f,
                    subtitleBitmapSize = 0f,
                    subtitleBitmapHeight = 0f,
                )
            } else {
                _state.value.copy(subtitleText = text)
            }
        }
    }

    private fun startPolling(currentGeneration: Int) {
        pollJob?.cancel()
        pollJob = scope.launch {
            var lastProgressMs = 0L
            while (currentGeneration == generation) {
                // Resolve 100 ms subtitle adjustments without driving the toolbar at 20 Hz.
                val pollCues = _state.value.playing &&
                    (staticSubtitleCues.isNotEmpty() || subtitleSegments.isNotEmpty())
                delay(if (pollCues) 50L else 200L)
                val cypress = player
                val cinema = stereoEngine
                if (cypress == null && cinema == null) continue
                val value = _state.value
                if (value.phase == PlayerPhase.IDLE || value.phase == PlayerPhase.ERROR) continue
                val currentProgress = _progress.value
                val activePlan = value.plan
                val needsTranscodeHeartbeat = activePlan != null &&
                    !activePlan.isDemo &&
                    activePlan.isTranscoding &&
                    !activePlan.playLink.isNullOrBlank()
                if (value.phase == PlayerPhase.PAUSED && currentProgress.durationMs > 0L) {
                    if (needsTranscodeHeartbeat &&
                        System.currentTimeMillis() - lastReportAt >= TRANSCODE_HEARTBEAT_INTERVAL_MS
                    ) {
                        reportProgress(force = false, keepAlive = true)
                    }
                    continue
                }
                val rawPosition = if (cinema != null) {
                    runCatching { cinema.getCurrentPosition() }.getOrDefault(currentProgress.positionMs)
                } else {
                    runCatching { cypress?.getCurrentPosition() ?: currentProgress.positionMs }
                        .getOrDefault(currentProgress.positionMs)
                }
                val now = System.currentTimeMillis()
                val position = if (pendingSeekTargetMs >= 0L) {
                    if (now >= pendingSeekDeadlineMs || abs(rawPosition - pendingSeekTargetMs) < 2_000L) {
                        pendingSeekTargetMs = -1L
                        pendingSeekDeadlineMs = 0L
                        rawPosition
                    } else {
                        pendingSeekTargetMs
                    }
                } else {
                    rawPosition
                }
                val elapsedMs = SystemClock.elapsedRealtime()
                if (pollCues && elapsedMs - lastProgressMs < 200L) {
                    updateSubtitle(position)
                    continue
                }
                lastProgressMs = elapsedMs
                val duration = (if (cinema != null) {
                    runCatching { cinema.getDuration() }.getOrDefault(0L)
                } else {
                    runCatching { cypress?.getDuration() ?: 0L }.getOrDefault(0L)
                }).takeIf { it > 0L } ?: currentProgress.durationMs
                val plan = value.plan
                val skipStart = plan?.skipStartSec ?: 0
                val skipEnd = plan?.skipEndSec ?: 0
                val canSkipIntro = skipStart > 0 && position < skipStart * 1000L &&
                    (duration == 0L || skipStart * 1000L < duration * 0.95)
                val canSkipOutro = skipEnd > 0 && skipEnd < (duration / 1000L).toInt() &&
                    position >= skipEnd * 1000L && position < duration - 1000L
                if (value.autoSkip && canSkipIntro && position < 2000L) {
                    seekTo(skipStart * 1000L)
                    continue
                }
                val nextProgress = PlayerProgressState(
                    positionMs = position,
                    durationMs = duration,
                    canSkipIntro = canSkipIntro,
                    canSkipOutro = canSkipOutro,
                )
                if (nextProgress != currentProgress) {
                    _progress.value = nextProgress
                }
                updateSubtitle(position)
                if (value.phase == PlayerPhase.PLAYING) {
                    val elapsedSinceReport = now - lastReportAt
                    val positionChanged = (position / 1000L).toInt() != lastReportedSec
                    if (elapsedSinceReport >= TRANSCODE_HEARTBEAT_INTERVAL_MS &&
                        (needsTranscodeHeartbeat || positionChanged)
                    ) {
                        reportProgress(force = false, keepAlive = needsTranscodeHeartbeat)
                    }
                }
            }
        }
    }

    private fun reportProgress(force: Boolean, keepAlive: Boolean = false) {
        val plan = _state.value.plan ?: return
        if (plan.isDemo) return
        val currentProgress = _progress.value
        val positionSec = (currentProgress.positionMs / 1000L).toInt()
        val isTranscodeKeepAlive = keepAlive && plan.isTranscoding && !plan.playLink.isNullOrBlank()
        if (isTranscodeKeepAlive && !prepared && !force) return
        if (positionSec < 2 && !isTranscodeKeepAlive) return
        if (!force && !isTranscodeKeepAlive && positionSec == lastReportedSec) return
        lastReportedSec = positionSec
        lastReportAt = System.currentTimeMillis()
        val durationSec = (currentProgress.durationMs / 1000L).toInt().takeIf { it > 0 }
            ?: plan.durationSec
        val subtitlesDisabled = _state.value.subtitlesDisabled
        val selectedSubtitleGuid = _state.value.selectedSubtitleGuid
        val selectedVideo = plan.videoTracks.getOrNull(plan.sourceIndex)
        val mediaGuid = selectedVideo?.mediaGuid?.ifBlank { null } ?: plan.playInfo.mediaGuid
        val videoGuid = selectedVideo?.guid?.ifBlank { null } ?: plan.playInfo.videoGuid
        val audioGuid = _state.value.selectedAudioGuid?.ifBlank { null }
            ?: plan.selectedAudioGuid.ifBlank { plan.playInfo.audioGuid }
        val resolution = if (plan.isTranscoding) {
            plan.transcodeResolution
        } else {
            selectedVideo?.resolutionType.orEmpty()
        }
        val bitrate = if (plan.isTranscoding) {
            plan.transcodeBitrate
        } else {
            selectedVideo?.bitrate ?: 0L
        }
        val playLink = plan.playLink?.takeIf { plan.isTranscoding && it.isNotBlank() }
        val speed = _state.value.speed
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    repository.recordProgress(
                        itemGuid = plan.playInfo.guid,
                        mediaGuid = mediaGuid,
                        videoGuid = videoGuid,
                        audioGuid = audioGuid,
                        subtitleGuid = if (subtitlesDisabled) {
                            "no_display"
                        } else {
                            selectedSubtitleGuid ?: plan.playInfo.subtitleGuid
                        },
                        positionSec = positionSec,
                        durationSec = durationSec,
                        speed = speed,
                        playLink = playLink,
                        resolution = resolution,
                        bitrate = bitrate,
                    )
                }
            }
        }
    }

    private fun releasePlayerInternal(keepError: Boolean = false) {
        val playLink = _state.value.plan?.playLink
        if (!playLink.isNullOrBlank()) {
            scope.launch(Dispatchers.IO) {
                runCatching { repository.releasePlayback(playLink) }
            }
        }
        pollJob?.cancel()
        pollJob = null
        runCatching { player?.pause() }
        runCatching { player?.unregisterCypressMediaPlayerCallback() }
        runCatching { player?.close() }
        player = null
        runCatching { stereoEngine?.release() }
        stereoEngine = null
        _ambientLight.value = AmbientLightSample()
        prepared = false
        pendingSeekTargetMs = -1L
        pendingSeekDeadlineMs = 0L
        proxyUrl?.let { runCatching { proxy.unregister(it) } }
        proxyUrl = null
        cacheSession?.let { session -> runCatching { session.close() } }
        cacheSession = null
        directDataSourceFactory = null
        subtitleGeneration++
        cancelAllSubtitleJobs()
        subtitlePlan = null
        subtitleSegments = emptyList()
        subtitleSegmentCues.clear()
        staticSubtitleCues = emptyList()
        embeddedSubtitleActive = false
        if (!keepError) {
            _progress.value = PlayerProgressState()
            _depthTelemetry.value = DepthTelemetry()
            _srTelemetry.value = SrTelemetry()
            _state.value = _state.value.copy(
                phase = PlayerPhase.IDLE,
                plan = null,
                playing = false,
                autoPlayPending = false,
                subtitleText = "",
                endedWithNext = false,
                videoWidth = 0,
                videoHeight = 0,
                colorPipelineLabel = "",
                locked = false,
            )
        }
    }

    private fun releasePlayer() {
        if (!releasing.compareAndSet(false, true)) return
        try {
            releasePlayerInternal()
        } finally {
            releasing.set(false)
        }
    }

    companion object {
        private const val TAG = "FntvPlayer"
        private const val SEEK_HOLD_MS = 5000L
        private const val SEEK_HOLD_TRANSCODE_MS = 10_000L
        private const val TRANSCODE_HEARTBEAT_INTERVAL_MS = 15_000L
        private const val MAX_TRANSCODE_RECOVERIES = 2
        private const val TRANSCODE_RECOVERY_RESET_MS = 60_000L
        private const val SUBTITLE_RETRY_COOLDOWN_MS = 5_000L
        const val MIN_SCREEN_SCALE = 0.6f
        const val MAX_SCREEN_SCALE = 2.2f

        internal fun shouldRecoverTranscodeSession(
            isTranscoding: Boolean,
            isDemo: Boolean,
            errorKind: PlaybackErrorKind,
            recentRecoveries: Int,
            maxRecoveries: Int = MAX_TRANSCODE_RECOVERIES,
        ): Boolean = isTranscoding &&
            !isDemo &&
            errorKind == PlaybackErrorKind.SESSION_EXPIRED &&
            recentRecoveries < maxRecoveries

        internal fun nextHlsSubtitlePrefetchIndices(index: Int, segmentCount: Int): List<Int> {
            if (segmentCount <= 0) return emptyList()
            return listOf(index, index + 1).filter { it in 0 until segmentCount }
        }
    }
}
