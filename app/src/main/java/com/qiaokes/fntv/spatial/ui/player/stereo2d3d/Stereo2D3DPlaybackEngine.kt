package com.qiaokes.fntv.spatial.ui.player.stereo2d3d

import android.content.Context
import android.media.MediaFormat
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.ForwardingRenderer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import com.qiaokes.fntv.spatial.platform.DeviceCodecCapabilities
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegAudioRenderer
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegLibrary
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegVideoRenderer
import com.qiaokes.fntv.spatial.data.remote.PlaybackCacheDataSource
import com.qiaokes.fntv.spatial.data.remote.StreamTarget
import com.qiaokes.fntv.spatial.data.remote.UnexpectedHlsStreamException
import com.qiaokes.fntv.spatial.domain.model.AudioTrack
import com.qiaokes.fntv.spatial.domain.model.SmartSrProfile
import com.qiaokes.fntv.spatial.domain.model.DepthModel
import com.qiaokes.fntv.spatial.domain.model.Stereo3DLevel
import com.qiaokes.fntv.spatial.domain.model.StereoMode
import com.qiaokes.fntv.spatial.domain.model.SubtitleSettings
import com.qiaokes.fntv.spatial.domain.model.SuperResolutionMode
import com.qiaokes.fntv.spatial.domain.usecase.SubtitleTextDecoder
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.atomic.AtomicBoolean

internal enum class PlaybackErrorKind {
    DECODE,
    SESSION_EXPIRED,
    HLS_MISMATCH,
    NETWORK,
    OTHER,
}

internal data class PlaybackErrorInfo(
    val kind: PlaybackErrorKind,
    val message: String,
    val httpStatusCode: Int? = null,
    val errorCodeName: String = "",
    val resolvedHlsTarget: StreamTarget? = null,
)

@OptIn(UnstableApi::class)
internal fun classifyPlaybackException(error: PlaybackException): PlaybackErrorInfo {
    val hlsMismatch = generateSequence<Throwable>(error) { it.cause }
        .filterIsInstance<UnexpectedHlsStreamException>()
        .firstOrNull()
    if (hlsMismatch != null) {
        return PlaybackErrorInfo(
            kind = PlaybackErrorKind.HLS_MISMATCH,
            message = "检测到 HLS 播放列表，正在切换播放模式…",
            errorCodeName = error.errorCodeName,
            resolvedHlsTarget = hlsMismatch.resolvedTarget,
        )
    }
    val invalidResponse = generateSequence<Throwable>(error) { it.cause }
        .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
        .firstOrNull()
    val hasIoCause = generateSequence<Throwable>(error) { it.cause }.any { it is IOException }
    return classifyPlaybackError(
        errorCode = error.errorCode,
        errorCodeName = error.errorCodeName,
        httpStatusCode = invalidResponse?.responseCode,
        hasIoCause = hasIoCause,
    )
}

internal fun classifyPlaybackError(
    errorCode: Int,
    errorCodeName: String,
    httpStatusCode: Int?,
    hasIoCause: Boolean,
): PlaybackErrorInfo = when {
    httpStatusCode == 410 -> PlaybackErrorInfo(
        kind = PlaybackErrorKind.SESSION_EXPIRED,
        message = "转码播放会话已失效（HTTP 410）",
        httpStatusCode = 410,
        errorCodeName = errorCodeName,
    )
    httpStatusCode != null -> PlaybackErrorInfo(
        kind = PlaybackErrorKind.NETWORK,
        message = "媒体流请求失败（HTTP $httpStatusCode）",
        httpStatusCode = httpStatusCode,
        errorCodeName = errorCodeName,
    )
    errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED -> PlaybackErrorInfo(
        kind = PlaybackErrorKind.DECODE,
        message = "当前封装格式暂不支持直出（$errorCodeName）",
        errorCodeName = errorCodeName,
    )
    errorCode in 3000..3999 -> PlaybackErrorInfo(
        kind = PlaybackErrorKind.DECODE,
        message = "媒体容器解析失败（$errorCodeName）",
        errorCodeName = errorCodeName,
    )
    errorCode in 2000..2999 || hasIoCause -> PlaybackErrorInfo(
        kind = PlaybackErrorKind.NETWORK,
        message = "媒体流读取失败（$errorCodeName）",
        errorCodeName = errorCodeName,
    )
    errorCode in 4000..5999 -> PlaybackErrorInfo(
        kind = PlaybackErrorKind.DECODE,
        message = "解码播放失败：$errorCodeName",
        errorCodeName = errorCodeName,
    )
    else -> PlaybackErrorInfo(
        kind = PlaybackErrorKind.OTHER,
        message = "播放失败：$errorCodeName",
        errorCodeName = errorCodeName,
    )
}

internal interface Stereo2D3DPlaybackListener {
    fun onPrepared(durationMs: Long, videoWidth: Int, videoHeight: Int)
    fun onStarted()
    fun onPaused()
    fun onCompleted()
    fun onSeekCompleted()
    fun onVideoSizeChanged(width: Int, height: Int)
    fun onError(message: String)
    fun onError(error: PlaybackErrorInfo) {
        onError(error.message)
    }
    fun onTelemetry(telemetry: DepthTelemetry)
    fun onSrTelemetry(telemetry: SrTelemetry)
    fun onColorPipelineChanged(description: String)
    fun onEmbeddedSubtitle(text: String)
    fun onEmbeddedSubtitleBitmap(
        bitmap: android.graphics.Bitmap?,
        position: Float,
        size: Float,
        bitmapHeight: Float,
    ) {}
    fun onAmbientLight(sample: AmbientLightSample)
    fun onSmartSrProfile(profile: SmartSrProfile)
    fun onAudioTracksDiscovered(tracks: List<AudioTrack>, selectedIndex: Int) {}
}

@OptIn(UnstableApi::class)
internal data class EmbeddedSubtitleRequest(
    val enabled: Boolean = false,
    val preferredIndex: Int = -1,
    val preferredLanguage: String = "",
    val preferredLabel: String = "",
) {
    // An exact container title survives reordered tracks. For duplicate or
    // missing titles the selected embedded index beats a broad language match.
    fun match(formats: List<Format>): Int? {
        val label = preferredLabel.trim()
        val language = Util.normalizeLanguageCode(preferredLanguage)
        return formats.indices.maxWithOrNull(
            compareBy<Int> { label.isNotEmpty() && label.equals(formats[it].label, true) }
                .thenBy { it == preferredIndex }
                .thenBy { label.isNotEmpty() && formats[it].label?.contains(label, true) == true }
                .thenBy { !language.isNullOrEmpty() && language == formats[it].language },
        )
    }
}

/** Keep unsupported entries as null so NAS track indices do not shift. */
@OptIn(UnstableApi::class)
internal fun matchAudioTrack(formats: List<Format?>, index: Int, track: AudioTrack): Int? {
    val language = Util.normalizeLanguageCode(track.language)
    val supported = formats.indices.filter { formats[it] != null }
    // Several dubs, commentary and a stereo mix may all share one language.
    // Compare file order only after matching the stream metadata.
    val matching = supported.filter { track.channels > 0 && formats[it]?.channelCount == track.channels }
        .ifEmpty { supported }
    return matching.maxWithOrNull(
        compareBy<Int> { track.title.isNotBlank() && track.title.equals(formats[it]?.label, true) }
            .thenBy { !language.isNullOrBlank() && language == formats[it]?.language }
            .thenBy { it == index },
    )
}

internal fun formatAudioCodecLabel(sampleMimeType: String?, codecs: String? = null): String {
    val mime = sampleMimeType.orEmpty().lowercase()
    return when {
        mime.contains("eac3-joc") -> "EAC3 Atmos"
        mime.contains("eac3") -> "EAC3"
        mime.contains("ac3") || mime.contains("ac-3") -> "AC3"
        mime.contains("ac4") -> "AC4"
        mime.contains("true-hd") || mime.contains("truehd") -> "TrueHD"
        mime.contains("dts.hd") || mime.contains("dts-hd") -> "DTS-HD"
        mime.contains("dts") -> "DTS"
        mime.contains("mp4a") || mime.contains("aac") -> "AAC"
        mime.contains("opus") -> "Opus"
        mime.contains("flac") -> "FLAC"
        mime.contains("vorbis") -> "Vorbis"
        mime.contains("mpeg") -> "MP3"
        mime.startsWith("audio/") -> mime.removePrefix("audio/").removePrefix("vnd.").uppercase()
        !codecs.isNullOrBlank() -> codecs.substringBefore('.').uppercase()
        else -> ""
    }
}

internal const val LOCAL_AUDIO_GUID_PREFIX = "local-audio-"

internal data class CinemaLoadControlParams(
    val minBufferMs: Int,
    val maxBufferMs: Int,
    val bufferForPlaybackMs: Int,
    val bufferForPlaybackAfterRebufferMs: Int,
    val targetBufferBytes: Int,
)

internal fun buildCinemaLoadControlParams(
    isHls: Boolean,
    directSurfaceMode: Boolean,
    vrFastPathMode: Boolean,
): CinemaLoadControlParams = CinemaLoadControlParams(
    minBufferMs = if (isHls) 20_000 else 8_000,
    maxBufferMs = if (isHls) 60_000 else 20_000,
    bufferForPlaybackMs = if (isHls) 500 else 200,
    bufferForPlaybackAfterRebufferMs = if (isHls) 2_500 else 1_000,
    targetBufferBytes = when {
        !isHls -> 64 * 1024 * 1024
        directSurfaceMode || vrFastPathMode -> 128 * 1024 * 1024
        else -> 96 * 1024 * 1024
    },
)

/**
 * Unified 4K Cinema playback engine backed by Media3 ExoPlayer (Qualcomm SM8850P
 * hardware 10-bit HEVC/AV1/VP9/AVC decoding + in-process FFmpeg audio decoding for
 * E-AC-3/DDP5.1/AC-3/DTS/TrueHD) and [Stereo2D3DRenderer] (HDR-safe color pipeline,
 * Adreno 840 GPU 4K Super Resolution, and zero-jello real-time AI 2D-to-3D).
 */
@OptIn(UnstableApi::class)
internal class Stereo2D3DPlaybackEngine(
    context: Context,
    private val listener: Stereo2D3DPlaybackListener,
    val depthModel: DepthModel = DepthModel.DEFAULT,
    private val startPaused: Boolean = false,
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val released = AtomicBoolean(false)
    private val rendererStarted = AtomicBoolean(false)

    @Volatile
    var directSurfaceMode: Boolean = false
        private set

    @Volatile
    var vrFastPathMode: Boolean = false
        private set

    private var directOutputSurface: Surface? = null

    @Volatile
    private var boundGlOutputSurface: Surface? = null

    // Only publish the negotiated producer after a successful swap. The decoder
    // input alone does not tell us which surface format the SDK accepted.
    private var signalLabel = ""
    private var outputLabel = ""

    private fun publishColor() {
        if (released.get()) return
        val target = if (directSurfaceMode) "VR 系统直通" else outputLabel
        listener.onColorPipelineChanged(listOf(signalLabel, target).filter { it.isNotEmpty() }.joinToString(" → "))
    }

    private val renderer: Stereo2D3DRenderer by lazy {
        Stereo2D3DRenderer(
            context = appContext,
            depthModel = depthModel,
            onOutputChanged = { output ->
                mainHandler.post {
                    outputLabel = output
                    publishColor()
                }
            },
            onTelemetry = { telemetry ->
                mainHandler.post {
                    if (!released.get()) {
                        listener.onTelemetry(telemetry)
                    }
                }
            },
            onSrTelemetry = { telemetry ->
                mainHandler.post {
                    if (!released.get()) {
                        listener.onSrTelemetry(telemetry)
                    }
                }
            },
            onAmbientLight = { sample ->
                if (!released.get()) {
                    listener.onAmbientLight(sample)
                }
            },
            onSmartSrProfile = { profile ->
                mainHandler.post {
                    if (!released.get()) {
                        listener.onSmartSrProfile(profile)
                    }
                }
            },
        )
    }

    private var exoPlayer: ExoPlayer? = null
    @Volatile
    private var desiredPlayWhenReady: Boolean = !startPaused
    val shouldPlayWhenReady: Boolean
        get() = desiredPlayWhenReady
    private val spatialAudio = PicoSpatialAudioOutput()
    @Volatile private var spatialAudioEnabled: Boolean = false
    private var preparedNotified = false
    // Prepare and render the poster frame while the Stage uploads the first room.
    // Only the transport clock waits. Rebinding a surface or changing seats must
    // never re-arm this, and a user's pause always takes precedence over autoplay.
    private val firstDirectFrame = CompletableDeferred<Unit>()

    /** Confirm that the poster reached the Stage output, not just the decoder input. */
    suspend fun awaitFirstOutput() {
        if (directSurfaceMode) firstDirectFrame.await() else renderer.awaitFirstOutput()
    }

    private var waitingForFirstRoom = false
    val needsFirstRoom: Boolean get() = waitingForFirstRoom
    private val firstRoomTimeout = Runnable { onFirstRoomReady() }
    private var pendingSeekMs: Long = -1L
    private var seekStartedAtMs: Long = 0L
    private var bufferingStartedAtMs: Long = 0L
    private var embeddedSubtitleRequest = EmbeddedSubtitleRequest()
    @Volatile private var subtitleSettings = SubtitleSettings()
    private var pendingAudioTrack: Pair<Int, AudioTrack>? = null
    private var debugCapturePath: String? = null
    private var debugCaptureDone = false

    @Volatile var videoWidth: Int = 0
        private set
    @Volatile var videoHeight: Int = 0
        private set

    fun start(
        mediaUrl: String,
        isHls: Boolean,
        startPositionMs: Long,
        volume: Float,
        brightness: Float = 1.0f,
        speed: Float,
        stereoLevel: Stereo3DLevel,
        superResolutionMode: SuperResolutionMode,
        preferDolbyVisionDecoder: Boolean,
        sourceColorTransferHint: String = "",
        sourceBitDepthHint: Int = 8,
        isAnimeContentHint: Boolean = false,
        nativeStereoContent: Boolean = false,
        nativeStereoLayout: StereoMode = if (nativeStereoContent) StereoMode.SIDE_BY_SIDE else StereoMode.MONO,
        hdrBrightness: Float = 0.5f,
        videoSaturation: Float = 0.5f,
        videoContrast: Float = 0.5f,
        highNitsClip: Int = 0,
        colorVivid: Float = 0.15f,
        hdrDarkDetail: Boolean = true,
        highBitDepth: Boolean = true,
        spatialAudioEnabled: Boolean = false,
        subtitle3DDistance: Float = 0.5f,
        directSurfaceMode: Boolean = false,
        vrFastPath: Boolean = false,
        vrClarityStrength: Float = 0f,
        directDataSourceFactory: DataSource.Factory? = null,
        subtitleSettings: SubtitleSettings = SubtitleSettings(),
        initialVideoWidth: Int = 0,
        initialVideoHeight: Int = 0,
        waitForEntrance: Boolean = false,
        wideOutput: Boolean = true,
    ) {
        this.subtitleSettings = subtitleSettings
        this.directSurfaceMode = directSurfaceMode
        this.vrFastPathMode = !directSurfaceMode && vrFastPath
        this.spatialAudioEnabled = spatialAudioEnabled
        spatialAudio.enabled = spatialAudioEnabled
        // A zero-copy VR decoder can be ready well before the Stage supplies its
        // surface. Keep the transport stopped through the same reveal as flat video.
        waitingForFirstRoom = waitForEntrance ||
            (!directSurfaceMode && !vrFastPath && (initialVideoWidth >= 3840 || initialVideoHeight >= 2160))
        if (directSurfaceMode) {
            // Zero-copy 8K VR180/VR360 mode: MediaCodec decodes directly onto
            // PICO's SurfaceRenderTexture without any intermediate GL copy or
            // 3840x2160 cap.
            val startAction = Runnable {
                if (released.get()) return@Runnable
                startExoPlayerOnMain(
                    inputSurface = directOutputSurface,
                    mediaUrl = mediaUrl,
                    isHls = isHls,
                    startPositionMs = startPositionMs,
                    volume = volume,
                    speed = speed,
                    stereoLevel = Stereo3DLevel.OFF,
                    superResolutionMode = SuperResolutionMode.OFF,
                    preferDolbyVisionDecoder = preferDolbyVisionDecoder,
                    sourceColorTransferHint = sourceColorTransferHint,
                    sourceBitDepthHint = sourceBitDepthHint,
                    directDataSourceFactory = directDataSourceFactory,
                )
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                startAction.run()
            } else {
                mainHandler.post(startAction)
            }
            return
        }

        rendererStarted.set(true)
        if (initialVideoWidth > 0 && initialVideoHeight > 0) {
            videoWidth = initialVideoWidth
            videoHeight = initialVideoHeight
            renderer.updateSourceVideoSize(initialVideoWidth, initialVideoHeight)
        }
        renderer.superResolutionMode = if (vrFastPath) SuperResolutionMode.OFF else superResolutionMode
        renderer.vrClarityStrength = if (vrFastPath) vrClarityStrength.coerceIn(0f, 1.5f) else 0f
        renderer.videoBrightness = brightness.coerceIn(0.25f, 1.60f)
        renderer.nativeStereoContent = nativeStereoContent
        renderer.nativeStereoLayout = nativeStereoLayout
        renderer.updateSubtitle3DDistance(subtitle3DDistance)
        renderer.updateSubtitleSettings(subtitleSettings)
        renderer.updateColorAdjustments(
            hdrBrightness, videoSaturation, videoContrast, highNitsClip,
            colorVivid, hdrDarkDetail, highBitDepth, wideOutput,
        )
        // Only treat explicit HDR transfers (PQ/HLG/Dolby) as HDR. Plain 10-bit
        // SDR (e.g. HEVC Main10 BT.709) must stay on the clean SDR path.
        renderer.hdrContent = sourceColorTransferHint.equals("smpte2084", ignoreCase = true) ||
            sourceColorTransferHint.equals("arib-std-b67", ignoreCase = true) ||
            sourceColorTransferHint.contains("dolby", ignoreCase = true)
        // Enqueue EGL init FIFO-first on GL thread; start ExoPlayer on Main once ready (0ms UI block).
        renderer.startAsync(
            initialStereoLevel = if (vrFastPath) Stereo3DLevel.OFF else stereoLevel,
            animeHint = isAnimeContentHint,
            vrFastPath = vrFastPath,
            onReady = { inputSurface ->
                mainHandler.post {
                    if (released.get()) return@post
                    startExoPlayerOnMain(
                        inputSurface = inputSurface,
                        mediaUrl = mediaUrl,
                        isHls = isHls,
                        startPositionMs = startPositionMs,
                        volume = volume,
                        speed = speed,
                        stereoLevel = stereoLevel,
                        superResolutionMode = superResolutionMode,
                        preferDolbyVisionDecoder = preferDolbyVisionDecoder,
                        sourceColorTransferHint = sourceColorTransferHint,
                        sourceBitDepthHint = sourceBitDepthHint,
                        directDataSourceFactory = directDataSourceFactory,
                    )
                }
            },
            onError = { error ->
                Log.e(TAG, "Cinema GL init failed", error)
                mainHandler.post {
                    if (!released.get()) {
                        listener.onError(
                            PlaybackErrorInfo(
                                kind = PlaybackErrorKind.DECODE,
                                message = "视频渲染引擎初始化失败：${error.message}",
                            ),
                        )
                    }
                }
            },
        )
    }

    private fun startExoPlayerOnMain(
        inputSurface: Surface?,
        mediaUrl: String,
        isHls: Boolean,
        startPositionMs: Long,
        volume: Float,
        speed: Float,
        stereoLevel: Stereo3DLevel,
        superResolutionMode: SuperResolutionMode,
        preferDolbyVisionDecoder: Boolean,
        sourceColorTransferHint: String,
        sourceBitDepthHint: Int,
        directDataSourceFactory: DataSource.Factory?,
    ) {
        if (released.get()) return
        val dataSourceFactory: DataSource.Factory = directDataSourceFactory ?: DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(if (isHls) 50_000 else 30_000)

        val loadParams = buildCinemaLoadControlParams(
            isHls = isHls,
            directSurfaceMode = directSurfaceMode,
            vrFastPathMode = vrFastPathMode,
        )
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ loadParams.minBufferMs,
                /* maxBufferMs = */ loadParams.maxBufferMs,
                /* bufferForPlaybackMs = */ loadParams.bufferForPlaybackMs,
                /* bufferForPlaybackAfterRebufferMs = */ loadParams.bufferForPlaybackAfterRebufferMs,
            )
            .setTargetBufferBytes(loadParams.targetBufferBytes)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()

        val renderersFactory = CinemaRenderersFactory(
            context = appContext,
            subtitleTimeUs = { subtitleSettings.cueTimeUs(it) },
            // Enabling 2D conversion mid-film reuses this decoder. Configure
            // its input surface once for mono playback, including a 2D start.
            preserveStereoFrames = !directSurfaceMode && !vrFastPathMode && !renderer.nativeStereoContent,
            preferDolbyVisionDecoder = preferDolbyVisionDecoder,
            sourceColorTransferHint = sourceColorTransferHint,
            sourceBitDepthHint = sourceBitDepthHint,
            spatialAudioEnabled = spatialAudioEnabled,
            spatialAudioProvider = spatialAudio.audioTrackProvider(),
            onToneMapResolved = { mode, description, bitDepth ->
                if (!directSurfaceMode && rendererStarted.get()) {
                    renderer.updateToneMapMode(mode, bitDepth)
                }
                mainHandler.post {
                    signalLabel = if (bitDepth > 0) "$description ${bitDepth}-bit" else description
                    publishColor()
                }
            },
        )

        val loadErrorPolicy = object : DefaultLoadErrorHandlingPolicy() {
            override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
                val exception = loadErrorInfo.exception
                if (exception is UnexpectedHlsStreamException) return C.TIME_UNSET
                if (exception is HttpDataSource.InvalidResponseCodeException &&
                    exception.responseCode in setOf(401, 403, 404, 410)
                ) {
                    return C.TIME_UNSET
                }
                return super.getRetryDelayMsFor(loadErrorInfo)
            }
        }

        val subtitleParserFactory = CinemaSubtitleParserFactory()
        val player = ExoPlayer.Builder(appContext, renderersFactory)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(
                    dataSourceFactory,
                    CinemaExtractorsFactory(
                        initialSubtitleParserFactory = subtitleParserFactory,
                        cuesDataSourceFactory =
                            (dataSourceFactory as? PlaybackCacheDataSource.Factory)?.withoutPlayheadTracking()
                                ?: dataSourceFactory,
                        deferMkvCuesSeek = !isHls && startPositionMs <= 0L,
                    ),
                )
                    .setLoadErrorHandlingPolicy(loadErrorPolicy)
                    .setSubtitleParserFactory(subtitleParserFactory),
            )
            .build()

        // Establish the session before prepare(). A late session ID replaces
        // AudioTrack and discards PCM already queued behind the Stage reveal.
        val sessionId = Util.generateAudioSessionIdV21(appContext)
        if (sessionId > 0) player.setAudioSessionId(sessionId)

        // Keyframe-aligned seeking avoids decoding 100-300 discarded 4K/8K frames
        // on every progress-bar drag, delivering instant <150ms seeks over LAN.
        player.setSeekParameters(SeekParameters.CLOSEST_SYNC)
        if (inputSurface != null) {
            player.setVideoSurface(inputSurface)
        }
        player.volume = volume.coerceIn(0f, 1f)
        player.playbackParameters = PlaybackParameters(speed.coerceIn(0.5f, 2.0f))
        player.repeatMode = Player.REPEAT_MODE_OFF

        // Start with embedded text track disabled until Controller selects a track
        // (so external/HLS subtitles never double-render alongside embedded cues).
        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !embeddedSubtitleRequest.enabled)
            .build()

        player.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                if (directSurfaceMode) firstDirectFrame.complete(Unit)
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (released.get()) return
                if (videoSize.width > 0 && videoSize.height > 0) {
                    videoWidth = videoSize.width
                    videoHeight = videoSize.height
                    if (!directSurfaceMode && rendererStarted.get()) {
                        renderer.updateSourceVideoSize(videoSize.width, videoSize.height)
                    }
                    listener.onVideoSizeChanged(videoSize.width, videoSize.height)
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
                if (released.get()) return
                applyPendingAudioTrack(player, tracks)
                notifyDiscoveredAudioTracks(tracks)
                applyEmbeddedSubtitleSelection(player, tracks, embeddedSubtitleRequest)
            }

            override fun onCues(cueGroup: CueGroup) {
                if (released.get()) return
                if (!embeddedSubtitleRequest.enabled) return
                val text = cueGroup.cues
                    .mapNotNull { cue ->
                        cue.text?.toString()
                            ?.replace('\u00A0', ' ')
                            ?.let { SubtitleTextDecoder.stripControlChars(it) }
                            ?.trim()
                            ?.takeIf { s -> s.isNotEmpty() }
                    }
                    .distinct()
                    .joinToString("\n")
                val bitmapCue = compositeBitmapCue(cueGroup.cues)
                Log.i(
                    TAG,
                    "onCues cues=${cueGroup.cues.size} textLen=${text.length} " +
                        "bitmap=${bitmapCue?.bitmap?.width}x${bitmapCue?.bitmap?.height} " +
                        "text=${text.take(60)}",
                )
                listener.onEmbeddedSubtitle(text)
                listener.onEmbeddedSubtitleBitmap(
                    bitmap = bitmapCue?.bitmap,
                    position = bitmapCue?.position ?: 0f,
                    size = bitmapCue?.size ?: 0f,
                    bitmapHeight = bitmapCue?.bitmapHeight ?: 0f,
                )
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (released.get()) return
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        if (bufferingStartedAtMs == 0L) {
                            bufferingStartedAtMs = SystemClock.elapsedRealtime()
                        }
                    }
                    Player.STATE_READY -> {
                        val now = SystemClock.elapsedRealtime()
                        val bufferedMs = if (bufferingStartedAtMs > 0L) now - bufferingStartedAtMs else -1L
                        bufferingStartedAtMs = 0L
                        val seekElapsedMs = if (seekStartedAtMs > 0L) now - seekStartedAtMs else -1L
                        if (bufferedMs >= 0L || seekElapsedMs >= 0L) {
                            Log.i(
                                TAG,
                                "Playback ready pos=${player.currentPosition}ms hls=$isHls " +
                                    "bufferWait=${bufferedMs}ms seekLatency=${seekElapsedMs}ms",
                            )
                        }
                        notifyPreparedWhenReady(player)
                        if (pendingSeekMs >= 0L) {
                            pendingSeekMs = -1L
                            seekStartedAtMs = 0L
                            listener.onSeekCompleted()
                        }
                    }
                    Player.STATE_ENDED -> {
                        bufferingStartedAtMs = 0L
                        listener.onCompleted()
                    }
                    else -> Unit
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (released.get()) return
                if (isPlaying) {
                    listener.onStarted()
                } else if (player.playbackState == Player.STATE_READY) {
                    listener.onPaused()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (released.get()) return
                val info = classifyPlaybackException(error)
                Log.e(
                    TAG,
                    "Cinema ExoPlayer error: ${error.errorCodeName} kind=${info.kind} http=${info.httpStatusCode}",
                    error,
                )
                listener.onError(info)
            }
        })

        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onDroppedVideoFrames(
                eventTime: AnalyticsListener.EventTime,
                droppedFrames: Int,
                elapsedMs: Long,
            ) {
                if (!released.get()) {
                    Log.w(
                        TAG,
                        "Dropped video frames count=$droppedFrames elapsed=${elapsedMs}ms pos=${player.currentPosition}ms",
                    )
                }
            }
        })

        val mediaItemBuilder = MediaItem.Builder().setUri(mediaUrl)
        if (isHls) {
            mediaItemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
        }
        player.setMediaItem(mediaItemBuilder.build())
        if (startPositionMs > 0L) {
            player.seekTo(startPositionMs)
        }
        player.prepare()
        val autoPlay = desiredPlayWhenReady && !waitingForFirstRoom
        player.playWhenReady = autoPlay
        exoPlayer = player
        if (autoPlay) {
            player.play()
        }
        Log.i(
            TAG,
            "Cinema Engine started (directSurface=$directSurfaceMode, vrFastPath=$vrFastPathMode, " +
                "directHttp=${directDataSourceFactory != null}, " +
                "hls=$isHls, 3d=${stereoLevel.name}, sr=${superResolutionMode.name}) at ${startPositionMs}ms",
        )
    }

    private fun notifyPreparedWhenReady(player: ExoPlayer) {
        if (waitingForFirstRoom || preparedNotified || player.playbackState != Player.STATE_READY) return
        preparedNotified = true
        val duration = player.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L
        listener.onPrepared(duration, videoWidth, videoHeight)
    }

    /** Called on Main after the room and its screen are attached, or on a load failure. */
    fun onFirstRoomReady() {
        if (!waitingForFirstRoom || released.get()) return
        waitingForFirstRoom = false
        mainHandler.removeCallbacks(firstRoomTimeout)
        val player = exoPlayer ?: return // Still preparing the decoder. It will see the cleared flag.
        notifyPreparedWhenReady(player)
        if (desiredPlayWhenReady) player.play()
    }

    // Start the fallback only with a usable output. A slow system wake or a
    // detached surface must not use up the opening seconds behind the launcher.
    private fun updateFirstRoomTimeout() {
        if (!waitingForFirstRoom || released.get()) return
        val surface = if (directSurfaceMode) directOutputSurface else boundGlOutputSurface
        if (surface?.isValid != true) {
            mainHandler.removeCallbacks(firstRoomTimeout)
        } else if (!mainHandler.hasCallbacks(firstRoomTimeout)) {
            mainHandler.postDelayed(firstRoomTimeout, 3_500L)
        }
    }

    fun bindOutputSurface(surface: Surface?, width: Int, height: Int, allowTenBit: Boolean = false) {
        if (directSurfaceMode) {
            val apply = Runnable {
                directOutputSurface = surface
                updateFirstRoomTimeout()
                val player = exoPlayer ?: return@Runnable
                if (surface != null && surface.isValid) {
                    player.setVideoSurface(surface)
                    Log.i(TAG, "Bound zero-copy direct output surface ${width}x${height}")
                } else {
                    player.clearVideoSurface()
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                apply.run()
            } else {
                val latch = CountDownLatch(1)
                mainHandler.post {
                    try {
                        apply.run()
                    } finally {
                        latch.countDown()
                    }
                }
                latch.await(2, TimeUnit.SECONDS)
            }
            return
        }
        if (!rendererStarted.get()) return
        boundGlOutputSurface = surface
        renderer.setOutputSurface(surface, width, height, allowTenBit)
        mainHandler.post { updateFirstRoomTimeout() }
        val path = debugCapturePath
        if (surface != null && !path.isNullOrBlank() && !debugCaptureDone) {
            debugCaptureDone = true
            mainHandler.postDelayed({
                runCatching { renderer.requestFrameCapture(path) }
            }, 1_500L)
        }
    }

    /**
     * Detaches [expectedSurface] only if it is still the active bound output surface.
     * Prevents a disposing Window composable from clearing a surface already bound by
     * the Stage (or vice versa) during Window <-> Stage handoffs.
     */
    fun unbindOutputSurface(expectedSurface: Surface) {
        if (directSurfaceMode) {
            val apply = Runnable {
                if (directOutputSurface === expectedSurface) {
                    directOutputSurface = null
                    updateFirstRoomTimeout()
                    exoPlayer?.clearVideoSurface(expectedSurface)
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                apply.run()
            } else {
                val latch = CountDownLatch(1)
                mainHandler.post {
                    try {
                        apply.run()
                    } finally {
                        latch.countDown()
                    }
                }
                latch.await(2, TimeUnit.SECONDS)
            }
            return
        }
        if (!rendererStarted.get()) return
        if (boundGlOutputSurface === expectedSurface) {
            boundGlOutputSurface = null
            mainHandler.post { updateFirstRoomTimeout() }
            renderer.setOutputSurface(null, 0, 0)
        }
    }

    /** Debug-only: capture after the window actually binds its output surface. */
    fun setDebugCapturePath(path: String?) {
        debugCapturePath = path
        debugCaptureDone = false
    }

    fun updateStereoLevel(level: Stereo3DLevel, animateWipe: Boolean = true) {
        if (!directSurfaceMode && rendererStarted.get()) {
            renderer.updateStereoLevel(level, animateWipe)
        }
    }

    fun updateSuperResolution(mode: SuperResolutionMode, animateWipe: Boolean = true) {
        if (!directSurfaceMode && rendererStarted.get()) {
            renderer.updateSuperResolution(mode, animateWipe)
        }
    }

    fun updateVideoBrightness(brightness: Float) {
        if (!directSurfaceMode && rendererStarted.get()) {
            renderer.updateVideoBrightness(brightness)
        }
    }

    fun updateNativeStereoLayout(layout: StereoMode) {
        if (!directSurfaceMode && rendererStarted.get()) {
            renderer.nativeStereoLayout = layout
            renderer.nativeStereoContent = layout != StereoMode.MONO
            renderer.requestRedraw()
        }
    }

    fun updateVrClarityStrength(strength: Float) {
        if (!directSurfaceMode && rendererStarted.get()) {
            renderer.updateVrClarityStrength(strength)
        }
    }

    fun updateSubtitleBitmap(bitmap: android.graphics.Bitmap?) {
        if (!directSurfaceMode && rendererStarted.get()) {
            renderer.updateSubtitleBitmap(bitmap)
        }
    }

    fun updatePgsSubtitle(
        bitmap: android.graphics.Bitmap?,
        position: Float,
        size: Float,
        bitmapHeight: Float,
    ) {
        if (!directSurfaceMode && rendererStarted.get()) {
            renderer.updatePgsSubtitle(bitmap, position, size, bitmapHeight)
        }
    }

    fun updateSubtitleSettings(settings: SubtitleSettings) {
        subtitleSettings = settings
        if (!directSurfaceMode && rendererStarted.get()) {
            renderer.updateSubtitleSettings(settings)
        }
    }

    fun updateSubtitle3DDistance(distance: Float) {
        if (!directSurfaceMode && rendererStarted.get()) {
            renderer.updateSubtitle3DDistance(distance)
        }
    }

    fun updateColorAdjustments(
        hdrBrightness: Float,
        saturation: Float,
        contrast: Float,
        highNitsClip: Int,
        colorVivid: Float = 0.15f,
        hdrDarkDetail: Boolean = true,
        highBitDepth: Boolean = true,
        wideOutput: Boolean = true,
    ) {
        if (!directSurfaceMode && rendererStarted.get()) {
            renderer.updateColorAdjustments(
                hdrBrightness, saturation, contrast, highNitsClip,
                colorVivid, hdrDarkDetail, highBitDepth, wideOutput,
            )
        }
    }

    fun captureDebugFrame(path: String) {
        if (!directSurfaceMode && rendererStarted.get()) {
            renderer.requestFrameCapture(path)
        }
    }

    fun selectEmbeddedSubtitle(
        enabled: Boolean,
        preferredIndex: Int = -1,
        preferredLanguage: String = "",
        preferredLabel: String = "",
    ) {
        val request = EmbeddedSubtitleRequest(
            enabled = enabled,
            preferredIndex = preferredIndex,
            preferredLanguage = preferredLanguage,
            preferredLabel = preferredLabel,
        )
        mainHandler.post {
            if (released.get()) return@post
            embeddedSubtitleRequest = request
            val player = exoPlayer ?: return@post
            applyEmbeddedSubtitleSelection(player, player.currentTracks, request)
            if (!enabled) {
                listener.onEmbeddedSubtitle("")
            }
        }
    }

    fun selectAudioTrack(index: Int, track: AudioTrack) {
        mainHandler.post {
            if (released.get()) return@post
            // GL setup and track discovery are asynchronous. Keep early requests
            // until the audio groups arrive, including a switch during prepare.
            pendingAudioTrack = index to track
            exoPlayer?.let { applyPendingAudioTrack(it, it.currentTracks) }
        }
    }

    private fun applyPendingAudioTrack(player: ExoPlayer, tracks: Tracks) {
        val (index, track) = pendingAudioTrack ?: return
        val audio = buildList {
            for (group in tracks.groups) {
                if (group.type != C.TRACK_TYPE_AUDIO) continue
                for (i in 0 until group.length) add(group to i)
            }
        }
        if (audio.isEmpty()) return
        pendingAudioTrack = null
        val formats = audio.map { (group, i) ->
            if (group.isTrackSupported(i)) group.getTrackFormat(i) else null
        }
        val chosen = matchAudioTrack(formats, index, track) ?: return
        val (group, i) = audio[chosen]
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, listOf(i)))
            .build()
        Log.i(TAG, "Selected audio track idx=$chosen channels=${group.getTrackFormat(i).channelCount}")
    }

    private fun notifyDiscoveredAudioTracks(tracks: Tracks) {
        var flatIndex = 0
        var selectedPosition = -1
        val discovered = buildList {
            for (group in tracks.groups) {
                if (group.type != C.TRACK_TYPE_AUDIO) continue
                for (i in 0 until group.length) {
                    val idx = flatIndex++
                    if (!group.isTrackSupported(i)) continue
                    val fmt = group.getTrackFormat(i)
                    val lang = fmt.language?.takeUnless { it.isBlank() || it.equals("und", ignoreCase = true) }.orEmpty()
                    val title = fmt.label?.takeIf { it.isNotBlank() }
                        ?: lang.takeIf { it.isNotBlank() }
                        ?: "音轨 ${size + 1}"
                    val selected = group.isTrackSelected(i)
                    if (selected && selectedPosition < 0) selectedPosition = size
                    add(
                        AudioTrack(
                            guid = "$LOCAL_AUDIO_GUID_PREFIX$idx",
                            title = title,
                            language = lang,
                            codecName = formatAudioCodecLabel(fmt.sampleMimeType, fmt.codecs),
                            channels = fmt.channelCount.takeIf { it > 0 } ?: 0,
                            isDefault = selected,
                        ),
                    )
                }
            }
        }
        if (discovered.isNotEmpty()) {
            listener.onAudioTracksDiscovered(discovered, selectedPosition.coerceAtLeast(0))
        }
    }

    private fun applyEmbeddedSubtitleSelection(
        player: ExoPlayer,
        tracks: Tracks,
        request: EmbeddedSubtitleRequest,
    ) {
        val builder = player.trackSelectionParameters
            .buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !request.enabled)

        if (request.enabled) {
            val textGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
            if (textGroups.isNotEmpty()) {
                val flatTracks = buildList {
                    textGroups.forEach { group ->
                        for (i in 0 until group.length) {
                            add(Triple(group, i, group.getTrackFormat(i)))
                        }
                    }
                }
                Log.i(
                    TAG,
                    "Embedded text tracks: " + flatTracks.joinToString(" | ") {
                        "${it.third.label}/${it.third.language}/${it.third.sampleMimeType}"
                    },
                )
                val index = request.match(flatTracks.map { it.third })
                if (index != null) {
                    val chosen = flatTracks[index]
                    builder.setOverrideForType(
                        TrackSelectionOverride(chosen.first.mediaTrackGroup, listOf(chosen.second)),
                    )
                    Log.i(
                        TAG,
                        "Selected embedded subtitle track idx=$index " +
                            "lang=${chosen.third.language} label=${chosen.third.label} mime=${chosen.third.sampleMimeType}",
                    )
                }
            }
        }
        player.trackSelectionParameters = builder.build()
    }

    fun play() {
        desiredPlayWhenReady = true
        mainHandler.post {
            if (!released.get() && desiredPlayWhenReady && !waitingForFirstRoom) {
                exoPlayer?.playWhenReady = true
                exoPlayer?.play()
            }
        }
    }

    fun pause() {
        desiredPlayWhenReady = false
        mainHandler.post {
            if (!released.get()) {
                exoPlayer?.playWhenReady = false
                exoPlayer?.pause()
            }
        }
    }

    fun seekTo(positionMs: Long) {
        pendingSeekMs = positionMs
        seekStartedAtMs = SystemClock.elapsedRealtime()
        if (!directSurfaceMode && rendererStarted.get()) {
            renderer.onSeekOrCut()
        }
        val target = positionMs.coerceAtLeast(0L)
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (!released.get()) {
                exoPlayer?.seekTo(target)
            }
        } else {
            mainHandler.post {
                if (!released.get()) {
                    exoPlayer?.seekTo(target)
                }
            }
        }
    }

    fun setVolume(volume: Float) {
        mainHandler.post {
            if (!released.get()) {
                exoPlayer?.volume = volume.coerceIn(0f, 1f)
            }
        }
    }

    fun setPlaybackSpeed(speed: Float) {
        mainHandler.post {
            if (!released.get()) {
                exoPlayer?.playbackParameters = PlaybackParameters(speed.coerceIn(0.5f, 2.0f))
            }
        }
    }

    fun getCurrentPosition(): Long {
        val player = exoPlayer ?: return 0L
        return if (Looper.myLooper() == Looper.getMainLooper()) {
            player.currentPosition.coerceAtLeast(0L)
        } else {
            0L
        }
    }

    fun getDuration(): Long {
        val player = exoPlayer ?: return 0L
        return if (Looper.myLooper() == Looper.getMainLooper()) {
            player.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L
        } else {
            0L
        }
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        val releaseExo = Runnable {
            mainHandler.removeCallbacks(firstRoomTimeout)
            runCatching {
                exoPlayer?.stop()
                exoPlayer?.clearVideoSurface()
                exoPlayer?.release()
            }
            exoPlayer = null
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            releaseExo.run()
        } else {
            val latch = CountDownLatch(1)
            mainHandler.post {
                try {
                    releaseExo.run()
                } finally {
                    latch.countDown()
                }
            }
            latch.await(2, TimeUnit.SECONDS)
        }
        directOutputSurface = null
        spatialAudio.release()
        if (rendererStarted.get()) {
            renderer.release()
        }
    }

    fun updateSpatialAudioEnabled(enabled: Boolean) {
        spatialAudioEnabled = enabled
        spatialAudio.enabled = enabled
    }

    fun updateSpatialAudioEntity(entity: com.pico.spatial.core.ecs.Entity?) {
        spatialAudio.setTargetEntity(entity)
    }

    /**
     * Custom RenderersFactory:
     * 1. Enables FFmpeg audio extension (EXTENSION_RENDERER_MODE_ON) so E-AC-3 / DDP 5.1 /
     *    Atmos / AC-3 / DTS / TrueHD play seamlessly without NAS transcoding.
     * 2. Routes Dolby Vision Profile 8.1/8.4 streams through hardware 10-bit HEVC Main10
     *    base layer (unless explicit DV passthrough is enabled) to prevent OES RPU highlight errors.
     * 3. Preserves the decoder's 10-bit PQ/HLG output and applies GPU cinema tone mapping
     *    (P3 working gamut, hue-preserving Mobius highlights) with zero double-mapping and zero black dots.
     */
    private class CinemaRenderersFactory(
        context: Context,
        private val subtitleTimeUs: (Long) -> Long,
        private val preserveStereoFrames: Boolean,
        private val preferDolbyVisionDecoder: Boolean,
        private val sourceColorTransferHint: String,
        private val sourceBitDepthHint: Int,
        private val spatialAudioEnabled: Boolean,
        private val spatialAudioProvider: DefaultAudioSink.AudioTrackProvider,
        private val onToneMapResolved: (ToneMapMode, String, Int) -> Unit,
    ) : DefaultRenderersFactory(context) {
        init {
            setExtensionRendererMode(EXTENSION_RENDERER_MODE_ON)
            setEnableDecoderFallback(true)
            setMediaCodecSelector(
                MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
                    if (mimeType.equals(MimeTypes.VIDEO_DOLBY_VISION, ignoreCase = true) &&
                        !preferDolbyVisionDecoder
                    ) {
                        val hevcDecoders = MediaCodecSelector.DEFAULT.getDecoderInfos(
                            MimeTypes.VIDEO_H265,
                            requiresSecureDecoder,
                            requiresTunnelingDecoder,
                        )
                        if (hevcDecoders.isNotEmpty()) {
                            Log.i(TAG, "Routing Dolby Vision stream to hardware 10-bit HEVC HDR10 base layer")
                            return@MediaCodecSelector hevcDecoders
                        }
                    }
                    MediaCodecSelector.DEFAULT.getDecoderInfos(
                        mimeType,
                        requiresSecureDecoder,
                        requiresTunnelingDecoder,
                    )
                },
            )
        }

        // Shift only Media3's embedded text/PGS clock. Audio and video keep the
        // original media clock, including during seeks and speed changes.
        override fun buildTextRenderers(
            context: Context,
            output: TextOutput,
            outputLooper: Looper,
            extensionRendererMode: Int,
            out: ArrayList<Renderer>,
        ) {
            val first = out.size
            super.buildTextRenderers(context, output, outputLooper, extensionRendererMode, out)
            for (i in first until out.size) {
                out[i] = object : ForwardingRenderer(out[i]) {
                    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
                        super.render(subtitleTimeUs(positionUs), elapsedRealtimeUs)
                    }
                }
            }
        }

        override fun buildAudioRenderers(
            context: Context,
            extensionRendererMode: Int,
            mediaCodecSelector: MediaCodecSelector,
            enableDecoderFallback: Boolean,
            audioSink: AudioSink,
            eventHandler: Handler,
            eventListener: AudioRendererEventListener,
            out: ArrayList<Renderer>,
        ) {
            super.buildAudioRenderers(
                context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback,
                audioSink, eventHandler, eventListener, out,
            )
            // DefaultRenderersFactory only reflectively probes androidx.media3.decoder.ffmpeg;
            // wire Nextlib's FFmpeg audio renderer explicitly and guard DTS core stability.
            if (extensionRendererMode != EXTENSION_RENDERER_MODE_OFF && FfmpegLibrary.isAvailable()) {
                val ffAudio = DtsCoreRenderer(FfmpegAudioRenderer(eventHandler, eventListener, audioSink))
                if (extensionRendererMode == EXTENSION_RENDERER_MODE_PREFER && out.isNotEmpty()) {
                    out.add(out.size - 1, ffAudio)
                } else {
                    out.add(ffAudio)
                }
            }
        }

        override fun buildAudioSink(
            context: Context,
            enableFloatOutput: Boolean,
            enableAudioTrackPlaybackParams: Boolean,
        ): AudioSink {
            val builder = DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                // The headset's ~320 ms PCM queue can run dry during video decode
                // stalls. Keep up to Media3's normal 750 ms maximum ready to play.
                .setAudioTrackBufferSizeProvider(
                    DefaultAudioTrackBufferSizeProvider.Builder().setMinPcmBufferDurationUs(750_000).build(),
                )
                .setAudioProcessors(
                    if (spatialAudioEnabled) {
                        arrayOf(
                            HeadsetDownmixAudioProcessor(downmixSurround = false),
                            SpatialAudioGainProcessor(),
                        )
                    } else {
                        arrayOf(HeadsetDownmixAudioProcessor())
                    },
                )
            if (spatialAudioEnabled) {
                builder.setAudioCapabilities(
                    AudioCapabilities(
                        intArrayOf(C.ENCODING_PCM_16BIT, C.ENCODING_PCM_FLOAT),
                        8,
                    ),
                )
                builder.setAudioTrackProvider(spatialAudioProvider)
            }
            return builder.build()
        }

        override fun buildVideoRenderers(
            context: Context,
            extensionRendererMode: Int,
            mediaCodecSelector: MediaCodecSelector,
            enableDecoderFallback: Boolean,
            eventHandler: Handler,
            eventListener: VideoRendererEventListener,
            allowedVideoJoiningTimeMs: Long,
            out: ArrayList<Renderer>,
        ) {
            out.add(
                HdrSafeMediaCodecVideoRenderer(
                    context = context,
                    preserveStereoFrames = preserveStereoFrames,
                    codecAdapterFactory = codecAdapterFactory,
                    mediaCodecSelector = mediaCodecSelector,
                    allowedJoiningTimeMs = allowedVideoJoiningTimeMs,
                    enableDecoderFallback = enableDecoderFallback,
                    eventHandler = eventHandler,
                    eventListener = eventListener,
                    sourceColorTransferHint = sourceColorTransferHint,
                    sourceBitDepthHint = sourceBitDepthHint,
                    onToneMapResolved = onToneMapResolved,
                ),
            )
            if (extensionRendererMode != EXTENSION_RENDERER_MODE_OFF &&
                FfmpegLibrary.isAvailable() &&
                FfmpegLibrary.supportsFormat(MimeTypes.VIDEO_VP9)
            ) {
                // Hardware stays first. Prefer parallel frame decoding over the
                // packet-at-a-time fallback for unsupported 8-bit VP9 sizes.
                val parallel = ParallelVp9Renderer(
                    allowedVideoJoiningTimeMs,
                    eventHandler,
                    eventListener,
                    DefaultRenderersFactory.MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY,
                )
                out.add(SoftwareVp9VideoRenderer(parallel))
                val swThreads = selectSoftwareVp9ThreadCount(Runtime.getRuntime().availableProcessors())
                val ffVideo = FfmpegVideoRenderer(
                    allowedVideoJoiningTimeMs,
                    eventHandler,
                    eventListener,
                    DefaultRenderersFactory.MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY,
                    swThreads,
                    /* numInputBuffers = */ 12,
                    /* numOutputBuffers = */ 10,
                )
                out.add(SoftwareVp9VideoRenderer(ffVideo))
            }
        }
    }

    private class HdrSafeMediaCodecVideoRenderer(
        context: Context,
        private val preserveStereoFrames: Boolean,
        codecAdapterFactory: MediaCodecAdapter.Factory,
        mediaCodecSelector: MediaCodecSelector,
        allowedJoiningTimeMs: Long,
        enableDecoderFallback: Boolean,
        eventHandler: Handler,
        eventListener: VideoRendererEventListener,
        private val sourceColorTransferHint: String,
        private val sourceBitDepthHint: Int,
        private val onToneMapResolved: (ToneMapMode, String, Int) -> Unit,
    ) : MediaCodecVideoRenderer(
        context,
        codecAdapterFactory,
        mediaCodecSelector,
        allowedJoiningTimeMs,
        enableDecoderFallback,
        eventHandler,
        eventListener,
        DefaultRenderersFactory.MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY,
    ) {
        private var inputWasHdr = false

        override fun supportsFormat(mediaCodecSelector: MediaCodecSelector, format: Format): Int {
            // Skip Qualcomm's 4K-capped VP9 hardware decoder cleanly when >4K 8-bit SDR VP9
            // can run on our multithreaded libvpx-vp9 software renderer without RMS rejection.
            if (format.sampleMimeType == MimeTypes.VIDEO_VP9 &&
                format.width > 0 &&
                format.height > 0 &&
                !DeviceCodecCapabilities.supportsHardwareDecode("vp9", format.width, format.height) &&
                isSoftwareVp9SafeFormat(format) &&
                FfmpegLibrary.supportsFormat(MimeTypes.VIDEO_VP9)
            ) {
                return RendererCapabilities.create(C.FORMAT_EXCEEDS_CAPABILITIES)
            }
            return super.supportsFormat(mediaCodecSelector, format)
        }

        override fun getMediaFormat(
            format: Format,
            codecMimeType: String,
            codecMaxValues: CodecMaxValues,
            codecOperatingRate: Float,
            deviceNeedsNoPostProcessWorkaround: Boolean,
            tunnelingAudioSessionId: Int,
        ): MediaFormat {
            val mediaFormat = super.getMediaFormat(
                format,
                codecMimeType,
                codecMaxValues,
                codecOperatingRate,
                deviceNeedsNoPostProcessWorkaround,
                tunnelingAudioSessionId,
            )
            // Keep Qualcomm VPU at real-time priority for smooth 60fps 8K VR180/4K pacing.
            mediaFormat.setInteger(MediaFormat.KEY_PRIORITY, 0)
            // The stereo renderer owns the timestamp queue. Keep consecutive
            // decoded frames available to its SurfaceTexture even if the GL
            // thread is still presenting the previous frame.
            if (preserveStereoFrames) {
                mediaFormat.setInteger(MediaFormat.KEY_ALLOW_FRAME_DROP, 0)
            }
            val transfer = format.colorInfo?.colorTransfer ?: Format.NO_VALUE
            val isPq = transfer == C.COLOR_TRANSFER_ST2084 ||
                sourceColorTransferHint.equals("smpte2084", ignoreCase = true)
            val isHlg = transfer == C.COLOR_TRANSFER_HLG ||
                sourceColorTransferHint.equals("arib-std-b67", ignoreCase = true)
            inputWasHdr = isPq || isHlg

            if (inputWasHdr) {
                // Keep the decoder's full 10-bit PQ/HLG output and let the GPU shader
                // perform hue-preserving cinema tone mapping in P3. Forcing Qualcomm's
                // hardware HDR->SDR request here made colors look dim and desaturated.
                Log.i(
                    TAG,
                    "HDR stream detected (pq=$isPq hlg=$isHlg bit=$sourceBitDepthHint): " +
                        "preserving HDR for cinema output negotiation",
                )
            }
            return mediaFormat
        }

        override fun onCodecInitialized(
            name: String,
            configuration: MediaCodecAdapter.Configuration,
            initializedTimestampMs: Long,
            initializationDurationMs: Long,
        ) {
            super.onCodecInitialized(name, configuration, initializedTimestampMs, initializationDurationMs)
            Log.i(TAG, "Video decoder initialized name=$name duration=${initializationDurationMs}ms")
        }

        override fun onOutputFormatChanged(format: Format, mediaFormat: MediaFormat?) {
            super.onOutputFormatChanged(format, mediaFormat)
            val outTransfer = if (mediaFormat != null && mediaFormat.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                mediaFormat.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
            } else {
                -1
            }
            val outStandard = if (mediaFormat != null && mediaFormat.containsKey(MediaFormat.KEY_COLOR_STANDARD)) {
                mediaFormat.getInteger(MediaFormat.KEY_COLOR_STANDARD)
            } else {
                -1
            }
            val outRange = if (mediaFormat != null && mediaFormat.containsKey(MediaFormat.KEY_COLOR_RANGE)) {
                mediaFormat.getInteger(MediaFormat.KEY_COLOR_RANGE)
            } else {
                -1
            }
            Log.i(
                TAG,
                "Decoder output format codec=${format.sampleMimeType} mediaFormat=$mediaFormat " +
                    "outTransfer=$outTransfer outStandard=$outStandard outRange=$outRange",
            )

            val formatTransfer = format.colorInfo?.colorTransfer ?: Format.NO_VALUE
            val hintPq = sourceColorTransferHint.equals("smpte2084", ignoreCase = true) ||
                sourceColorTransferHint.contains("dolby", ignoreCase = true)
            val hintHlg = sourceColorTransferHint.equals("arib-std-b67", ignoreCase = true)
            val (mode, desc) = when {
                outTransfer == MediaFormat.COLOR_TRANSFER_ST2084 ->
                    ToneMapMode.PQ_BT2020 to "HDR10 PQ"
                outTransfer == MediaFormat.COLOR_TRANSFER_HLG ->
                    ToneMapMode.HLG_BT2020 to "HLG"
                outTransfer == MediaFormat.COLOR_TRANSFER_SDR_VIDEO ->
                    if (outStandard == MediaFormat.COLOR_STANDARD_BT2020) {
                        ToneMapMode.SDR_BT2020 to "SDR BT.2020"
                    } else {
                        ToneMapMode.NONE to "SDR"
                    }
                // Fallback when MediaFormat omits KEY_COLOR_TRANSFER:
                formatTransfer == C.COLOR_TRANSFER_ST2084 ->
                    ToneMapMode.PQ_BT2020 to "HDR10 PQ"
                formatTransfer == C.COLOR_TRANSFER_HLG ->
                    ToneMapMode.HLG_BT2020 to "HLG"
                hintPq ->
                    ToneMapMode.PQ_BT2020 to "HDR10 PQ"
                hintHlg ->
                    ToneMapMode.HLG_BT2020 to "HLG"
                else ->
                    ToneMapMode.NONE to "SDR"
            }

            Log.i(
                TAG,
                "Resolved color pipeline: outTransfer=$outTransfer outStandard=$outStandard " +
                    "fmtTransfer=$formatTransfer -> mode=$mode ($desc)",
            )
            // The picture menu's high-bit-depth switch only controls dithering.
            // Resolve the actual input depth separately for the video sampler.
            val bitDepth = format.colorInfo?.let {
                if (it.lumaBitdepth == it.chromaBitdepth) it.lumaBitdepth else Format.NO_VALUE
            } ?: Format.NO_VALUE
            onToneMapResolved(mode, desc, bitDepth)
        }
    }

    companion object {
        private const val TAG = "Cinema4KEngine"
    }
}
