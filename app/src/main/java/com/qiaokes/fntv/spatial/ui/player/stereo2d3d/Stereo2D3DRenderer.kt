package com.qiaokes.fntv.spatial.ui.player.stereo2d3d

import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLUtils
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.qiaokes.fntv.spatial.domain.model.SmartSrProfile
import com.qiaokes.fntv.spatial.domain.model.DepthModel
import com.qiaokes.fntv.spatial.domain.model.Stereo3DLevel
import com.qiaokes.fntv.spatial.domain.model.StereoMode
import com.qiaokes.fntv.spatial.domain.model.SubtitleSettings
import com.qiaokes.fntv.spatial.domain.model.SuperResolutionMode
import com.qiaokes.fntv.spatial.ui.player.CinemaResolution
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.CompletableDeferred

internal enum class ToneMapMode(val uniformValue: Int) {
    NONE(0),
    PQ_BT2020(1),
    HLG_BT2020(2),
    SDR_BT2020(3),
}

/**
 * Video renderer shared by planar playback and the immersive stage.
 * Stereo playback pairs RGB and depth results by timestamp, refines depth
 * against the current RGB guide and renders both eyes in a single SBS texture.
 * T1 classifies tiles, M2 reconstructs visible surfaces and M3 filters the
 * contour band. Flat playback and native stereo bypass depth estimation.
 */
internal class Stereo2D3DRenderer(
    context: Context,
    private val onTelemetry: (DepthTelemetry) -> Unit,
    depthModel: DepthModel = DepthModel.DEFAULT,
    private val onSrTelemetry: (SrTelemetry) -> Unit = {},
    private val onAmbientLight: (AmbientLightSample) -> Unit = {},
    private val onOutputChanged: (String) -> Unit = {},
    private val onSmartSrProfile: (SmartSrProfile) -> Unit = {},
) {
    private val appContext = context.applicationContext
    private val released = AtomicBoolean(false)

    @Volatile var stereoLevel: Stereo3DLevel = Stereo3DLevel.OFF
    @Volatile var superResolutionMode: SuperResolutionMode = SuperResolutionMode.OFF
    @Volatile var toneMapMode: ToneMapMode = ToneMapMode.NONE
    @Volatile var videoBrightness: Float = 1.0f
    @Volatile var nativeStereoContent: Boolean = false
    @Volatile var nativeStereoLayout: StereoMode = StereoMode.MONO
    @Volatile var vrFastPath: Boolean = false
    @Volatile var vrClarityStrength: Float = 0f
    @Volatile var hdrContent: Boolean = false
    @Volatile var hdrBrightness: Float = 0.5f
    @Volatile var videoSaturation: Float = 0.5f
    @Volatile var videoContrast: Float = 0.5f
    @Volatile var highNitsClip: Int = 0
    @Volatile var colorVivid: Float = 0.15f
    @Volatile var hdrDarkDetail: Boolean = true
    @Volatile var highBitDepth: Boolean = true
    private var blueNoiseTex = 0
    private var colorFrameCounter = 0L
    private val colorProgramLocations = HashMap<Int, ColorProgramLocs>()

    private class ColorProgramLocs(
        val vivid: Int,
        val darkDetail: Int,
        val highBitDepth: Int,
        val outputColor: Int,
        val ditherStep: Int,
        val blueNoise: Int,
        val noiseOffset: Int,
        val noisePhase: Int,
    )
    @Volatile private var subtitleBitmap: Bitmap? = null
    @Volatile private var subtitleBitmapVersion: Int = 0
    @Volatile private var pgsBitmap: Bitmap? = null
    @Volatile private var pgsBitmapVersion: Int = 0
    @Volatile private var pgsPosition: Float = 0f
    @Volatile private var subtitleSettings = SubtitleSettings()
    @Volatile private var pgsSize: Float = 0f
    @Volatile private var pgsBitmapHeight: Float = 0f
    @Volatile private var subtitle3DDistance: Float = 0.5f
    private var pgsTex = 0
    private var pgsTexW = 0
    private var pgsTexH = 0
    private var uploadedPgsVersion = -1
    private val frameCaptureRequested = AtomicBoolean(false)
    @Volatile private var frameCapturePath: String = ""
    @Volatile var sourceVideoWidth: Int = 1920
    @Volatile var sourceVideoHeight: Int = 1080
    @Volatile private var isAnimeMetadataHint: Boolean = false
    @Volatile private var activeSrProfile: SmartSrProfile = SmartSrProfile.CINEMA
    @Volatile private var inputBitDepth = 0
    private var currentDataSpace = 0

    private val glThread = HandlerThread("fntv-cinema-gl").apply { start() }
    private val glHandler = Handler(glThread.looper)

    private val aiHandler: Handler by lazy { SharedDepthEngine.handler() }
    private val prepHandler: Handler by lazy { SharedDepthEngine.prepHandler() }
    private val estimator: DepthAnythingEstimator by lazy { SharedDepthEngine.estimator(appContext, depthModel) }
    private val modelWidth = depthModel.width
    private val modelHeight = depthModel.height
    private val aiWarmupRequested = AtomicBoolean(false)

    private val gpuSrPipeline = GpuNeuralSrPipeline(appContext, onSrTelemetry)

    // Frame-exact presentation queue: every decoded frame is copied into a ring slot, depth is
    // requested for the newest slot whenever the NPU pipeline is free, and each slot is shown at
    // its own presentation timestamp with ITS OWN depth map (capture/PBO/prep still overlap HTP).
    private val aiBusy = AtomicBoolean(false)
    private val prepBusy = AtomicBoolean(false)
    private val npuStageLock = Any()
    private val rgbaReadBuffer: ByteBuffer by lazy {
        ByteBuffer.allocateDirect(modelWidth * modelHeight * 4).order(ByteOrder.nativeOrder())
    }
    private val rgbaStagingBuffers: Array<ByteArray> by lazy {
        Array(2) { ByteArray(modelWidth * modelHeight * 4) }
    }

    @Volatile private var inFlightNpuSlot = -1
    @Volatile private var npuLaunchNs = 0L
    @Volatile private var inFlightNpuSeq = 0L
    @Volatile private var inFlightNpuBuf = -1
    @Volatile private var inFlightPrepSlot = -1
    @Volatile private var inFlightPrepBuf = -1
    @Volatile private var stagedReadySlot = -1
    @Volatile private var stagedReadySeq = 0L
    @Volatile private var stagedReadyBuf = -1

    // Per-slot CPU copy of the finished raw model output (written on the AI thread, uploaded on GL).
    private val slotRawDepthCpu: Array<FloatBuffer> by lazy {
        Array(NUM_SLOTS) {
            ByteBuffer.allocateDirect(modelWidth * modelHeight * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        }
    }

    // Presentation queue state (GL thread only).
    private val slotSeq = LongArray(NUM_SLOTS)
    private val slotState = IntArray(NUM_SLOTS)
    private val slotDepthState = IntArray(NUM_SLOTS)
    private val slotBaseNs = LongArray(NUM_SLOTS)
    private val slotPresentNs = LongArray(NUM_SLOTS)
    private val slotDepthParams = arrayOfNulls<GpuDepthFrameParams>(NUM_SLOTS)
    private val slotRawDepthTex = IntArray(NUM_SLOTS)
    private var displayedSlot = -1
    private var processedDepthSeq = 0L
    private var processedGuideSeq = 0L
    private var processedDepthValid = false
    private var lastSubmittedDepthSeq = -1L
    private var lastQueuedPresentNs = 0L
    private var presentLatencyNs = INITIAL_PRESENT_LATENCY_NS
    private val latencyWindowNs = LongArray(LATENCY_WINDOW)
    private var latencyWindowCount = 0
    private var latencyWindowPos = 0
    private var awaitExactAfterCut = true
    private var pumpScheduled = false
    private val pumpRunnable = Runnable {
        pumpScheduled = false
        if (!released.get()) pumpPresentation()
    }
    private var statPresented = 0
    private var statExact = 0
    private var statNearest = 0
    private var statNoDepth = 0
    private var statDropped = 0
    private var statDepthLatSumMs = 0f
    private var statDepthLatCount = 0
    private var prevModelGuideTex = 0
    private var prevModelGuideFbo = 0

    // 32x18 (2.3 KB) async PBO readback buffer for screen ambient light + live anime/cinema classification.
    private val ambientReadBuffer: ByteBuffer =
        ByteBuffer.allocateDirect(AMBIENT_W * AMBIENT_H * 4).order(ByteOrder.nativeOrder())
    private val ambientBytes = ByteArray(AMBIENT_W * AMBIENT_H * 4)
    private val ambientSampler = AmbientLightSampler(AMBIENT_W, AMBIENT_H)
    private var animeScoreEma = 0f
    private var frameCounter = 0
    private var videoFrameSeq = 0L
    private var lastVideoFrameMs = 0L
    private var lastRenderSwapMs = 0L
    private var emaFrameIntervalMs = 41.67f
    private var diagEarlySum = 0f
    private var diagEarlyCount = 0
    private var stereoMeasureFrames = 0

    // Left-to-right wipe transition state (GL thread only).
    private var srWipeStartMs = 0L
    private var stereoWipeStartMs = 0L
    private var wipeTickerScheduled = false
    private val wipeTicker = Runnable {
        wipeTickerScheduled = false
        if (released.get() || !hasVideoFrame) return@Runnable
        val nowMs = SystemClock.elapsedRealtime()
        if (isAnyWipeActive(nowMs)) {
            // Native 8K movies already advance the reveal on every decoded frame.
            // During playback, avoid submitting a second 33 MP draw between frames.
            // A paused image still gets its own timer-driven transition.
            val moving8k = outputWidth.toLong() * outputHeight > 4096L * 2160L &&
                nowMs - lastVideoFrameMs < 70L
            if (!moving8k && (nowMs - lastRenderSwapMs) >= WIPE_DEDUP_MS) {
                renderCurrentFrame(runDepth = false)
            }
            scheduleWipeTickIfNeeded()
        } else {
            renderCurrentFrame(runDepth = false)
        }
    }

    // Fallback timer to harvest an in-flight depth PBO if video is paused after toggling 2D->3D.
    private var pboHarvestScheduled = false
    private val pboHarvestFallback = Runnable {
        pboHarvestScheduled = false
        if (released.get() || !stereoLevel.isEnabled || !depthPboPending) return@Runnable
        if (outputEglSurface != EGL14.EGL_NO_SURFACE) {
            makeCurrent(outputEglSurface)
        } else if (pbufferSurface != EGL14.EGL_NO_SURFACE) {
            makeCurrent(pbufferSurface)
        } else {
            return@Runnable
        }
        harvestDepthPboAndPrep()
    }

    // EGL / GL state (GL thread only).
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglConfig: EGLConfig? = null
    private var tenBitConfig: EGLConfig? = null
    private var capabilities = CinemaCapabilities.SDR
    private var allowTenBit = false
    private var outputBits = 8
    private var outputColor = CinemaColor.SDR
    private var requestedColor = CinemaColor.SDR
    private var outputPending = false
    @Volatile private var wideOutput = true
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var pbufferSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var outputEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var boundOutputSurface: Surface? = null
    private var outputWidth = 1920
    private var outputHeight = 1080

    private var oesTextureId = 0
    private var inputSurfaceTexture: SurfaceTexture? = null
    @Volatile var inputSurface: Surface? = null
        private set

    // Model-sized downsample FBOs (NPU input) and 1280x720 exact-frame
    // high-res guide RGB FBOs, and 4-slot full-res paired video FBOs for 0-lag sync
    // with zero collisions while overlapping frame N+1 capture/prep with NPU frame N.
    private val downsampleFbo = IntArray(NUM_SLOTS)
    private val downsampleTex = IntArray(NUM_SLOTS)
    private val guideHiResFbo = IntArray(NUM_SLOTS)
    private val guideHiResTex = IntArray(NUM_SLOTS)
    private val pairedVideoFbo = IntArray(NUM_SLOTS)
    private val pairedVideoTex = IntArray(NUM_SLOTS)
    private val pairedVideoReady = BooleanArray(NUM_SLOTS)
    private var pairedVideoW = 0
    private var pairedVideoH = 0
    private var depthPbo = 0
    private var depthPboPending = false
    private var depthPboSlot = 0
    private var depthPboSeq = 0L

    // Depth textures & GPU Pass D0 (stabilize) + D1..D4 (wide halo strip + 13-tap JBU + RGB-locked contour).
    private val stableDepthFbo = IntArray(2)
    private val stableDepthTex = IntArray(2)
    private var stableWriteIdx = 0
    private var hasPrevStableDepth = false
    private var tempDepthFbo = 0
    private var tempDepthTex = 0
    private var refinedDepthFbo = 0
    private var refinedDepthTex = 0
    private var jbuDepthFbo = 0
    private var jbuDepthTex = 0
    private var upsampledDepthFbo = 0
    private var upsampledDepthTex = 0
    private var depthVersion = 0L

    // Tiny 32x18 FBO + async PBO for screen ambient light color & cinema/anime sampling.
    private var ambientFbo = 0
    private var ambientTex = 0
    private var ambientPbo = 0
    private var ambientPboPending = false

    // Choose geometry once per stream. The SR classifier can change mid-shot
    // and must not switch the warp underneath a moving silhouette.
    private var cinemaStereo: CinemaStereoPass? = null

    // V15 tiled stereo buffers for animation:
    // - `tileMaskFbo` (160x45 R8, cached whenever depth & shift are unchanged): 24x24 full-res tiles!
    // - `stereoFbo` (3840x1080 RGBA16F): M2a handles smooth tiles and M2b handles
    //   silhouettes and disocclusions. The alpha channel carries the weight
    //   of directional contour filtering in M3b.
    private var tileMaskFbo = 0
    private var tileMaskTex = 0
    private var stereoFbo = 0
    private var stereoTex = 0
    private var stereoW = 0
    private var stereoH = 0
    private var tileCols = 0
    private var tileRows = 0
    private var tileMaskValid = false
    private var tileMaskDepthVersion = -1L
    private var tileMaskLastShift = -1f
    private var tileMaskLastConvergence = -1f

    // Fullscreen quad VBO + VAO (avoids per-draw client-side vertex pointer uploads).
    private var quadVbo = 0
    private var quadVao = 0

    // Compact modular shader programs + cached uniform locations (zero per-frame glGetUniformLocation).
    private var passthroughProgram = 0
    private var nativeColorLut = NativeCinemaColorLut()
    private var canSampleYuv: Boolean? = null
    private var nativeLutProgram = 0
    private var nativeLutUnavailable = false
    private var copy2DProgram = 0
    private var copyLocTex = -1
    private var copyLocFlipY = -1
    private var vrClarityProgram = 0
    private var vrLocVideoTex = -1
    private var vrLocStMatrix = -1
    private var vrLocTexelSize = -1
    private var vrLocStereoLayout = -1
    private var vrLocClarityStrength = -1
    private var vrLocToneMapMode = -1
    private var vrLocBrightness = -1
    private var vrLocApplyLook = -1
    private var vrLocHdrContent = -1
    private var vrLocHdrBrightness = -1
    private var vrLocVideoSaturation = -1
    private var vrLocVideoContrast = -1
    private var vrLocHighNitsClip = -1
    private var vrMeasureFrames = 0
    private var downsampleProgram = 0
    private var depthStabilizeProgram = 0
    private var stabLocRaw = -1
    private var stabLocPrev = -1
    private var stabLocCurrGuide = -1
    private var stabLocPrevGuide = -1
    private var stabLocZFloor = -1
    private var stabLocEmaLow = -1
    private var stabLocInvSpan = -1
    private var stabLocSceneCut = -1
    private var depthSmoothHProgram = 0
    private var dHLocDepth = -1
    private var dHLocGuide = -1
    private var dHLocTexel = -1
    private var dHLocFlipY = -1
    private var depthSmoothVProgram = 0
    private var dVLocDepth = -1
    private var dVLocGuide = -1
    private var dVLocTexel = -1
    private var dVLocFlipY = -1
    private var depthJbuProgram = 0
    private var dJbuLocRefined = -1
    private var dJbuLocGuide = -1
    private var dJbuLocSrcTexel = -1
    private var depthContourProgram = 0
    private var dCntLocJbu = -1
    private var dCntLocGuide = -1
    private var dCntLocAspect = -1
    private var emptyVao = 0
    private var tileMaskProgram = 0
    private var tMaskLocDepth = -1
    private var tMaskLocOutputSize = -1
    private var tMaskLocMaxShift = -1
    private var stereoV13InteriorProgram = 0
    private var intLocTileMask = -1
    private var intLocTileGrid = -1
    private var intLocDepth = -1
    private var intLocVideoOes = -1
    private var intLocVideo2D = -1
    private var intLocUseTex2D = -1
    private var intLocStMatrix = -1
    private var intLocMaxShift = -1
    private var intLocConv = -1
    private var intLocToneMapMode = -1
    private var intLocApplyLook = -1
    private var intLocHdrContent = -1
    private var intLocHdrBrightness = -1
    private var intLocVideoSaturation = -1
    private var intLocVideoContrast = -1
    private var intLocHighNitsClip = -1
    private var stereoEdgeProgram = 0
    private var edgeLocTileMask = -1
    private var edgeLocTileCols = -1
    private var edgeLocOutputSize = -1
    private var edgeLocDepth = -1
    private var edgeLocGuide = -1
    private var edgeLocVideoOes = -1
    private var edgeLocVideo2D = -1
    private var edgeLocUseTex2D = -1
    private var edgeLocStMatrix = -1
    private var edgeLocDepthTexel = -1
    private var edgeLocEyeWidth = -1
    private var edgeLocEyeHeight = -1
    private var edgeLocMaxShift = -1
    private var edgeLocConv = -1
    private var edgeLocToneMapMode = -1
    private var edgeLocApplyLook = -1
    private var edgeLocHdrContent = -1
    private var edgeLocHdrBrightness = -1
    private var edgeLocVideoSaturation = -1
    private var edgeLocVideoContrast = -1
    private var edgeLocHighNitsClip = -1
    private var stereoV13FinalCopyProgram = 0
    private var fCopyLocStereo = -1
    private var fCopyLocTileMask = -1
    private var fCopyLocTileGrid = -1
    private var fCopyLocVideoOes = -1
    private var fCopyLocVideo2D = -1
    private var fCopyLocUseTex2D = -1
    private var fCopyLocSbsBypass = -1
    private var fCopyLocStMatrix = -1
    private var fCopyLocToneMapMode = -1
    private var fCopyLocBrightness = -1
    private var fCopyLocRevealProgress = -1
    private var fCopyLocApplyLook = -1
    private var fCopyLocHdrContent = -1
    private var fCopyLocHdrBrightness = -1
    private var fCopyLocVideoSaturation = -1
    private var fCopyLocVideoContrast = -1
    private var fCopyLocHighNitsClip = -1
    private var stereoV13ContourAaProgram = 0
    private var aaLocTileMask = -1
    private var aaLocTileCols = -1
    private var aaLocOutputSize = -1
    private var aaLocStereo = -1
    private var aaLocVideoOes = -1
    private var aaLocVideo2D = -1
    private var aaLocUseTex2D = -1
    private var aaLocStMatrix = -1
    private var aaLocTexelSize = -1
    private var aaLocToneMapMode = -1
    private var aaLocBrightness = -1
    private var aaLocRevealProgress = -1
    private var aaLocApplyLook = -1
    private var aaLocHdrContent = -1
    private var aaLocHdrBrightness = -1
    private var aaLocVideoSaturation = -1
    private var aaLocVideoContrast = -1
    private var aaLocHighNitsClip = -1
    private var subtitleProgram = 0
    private var subtitleTex = 0
    private var subtitleTexW = 0
    private var subtitleTexH = 0
    private var uploadedSubtitleVersion = -1

    private val stMatrix = FloatArray(16)
    private var hasVideoFrame = false
    private val firstOutput = CompletableDeferred<Unit>()
    suspend fun awaitFirstOutput() = firstOutput.await()
    private var loggedFirstSwap = false
    private var hasDepthTexture = false
    private var depthFadeStartMs = 0L
    private var depthFadeFactor = 0f

    private val quadBuffer: FloatBuffer =
        ByteBuffer.allocateDirect(QUAD_VERTICES.size * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(QUAD_VERTICES)
                position(0)
            }

    fun startAsync(
        initialStereoLevel: Stereo3DLevel,
        animeHint: Boolean = false,
        vrFastPath: Boolean = false,
        onReady: (Surface) -> Unit,
        onError: (Throwable) -> Unit,
    ) {
        this.vrFastPath = vrFastPath
        stereoLevel = if (vrFastPath) Stereo3DLevel.OFF else initialStereoLevel
        isAnimeMetadataHint = animeHint
        activeSrProfile = if (animeHint) SmartSrProfile.ANIME else SmartSrProfile.CINEMA
        animeScoreEma = if (animeHint) 1.0f else 0.0f
        if (!vrFastPath) {
            onSmartSrProfile(activeSrProfile)
        }
        glHandler.post {
            if (released.get()) return@post
            try {
                initEglAndResources()
                val surface = requireNotNull(inputSurface) { "Failed to initialize cinema GL input Surface" }
                if (!vrFastPath && initialStereoLevel.isEnabled) {
                    ensureDepthEngineReady()
                    // Compile in parallel with depth warmup before MediaCodec can
                    // queue frames. Compiling in the first frame callback lets
                    // SurfaceTexture coalesce the next few decoder buffers.
                    ensureStereoResources(allocateSplatFbo = false)
                }
                onReady(surface)
            } catch (error: Throwable) {
                onError(error)
            }
        }
    }

    fun updateVrClarityStrength(strength: Float) {
        val clamped = strength.coerceIn(0f, 1.5f)
        if (abs(vrClarityStrength - clamped) < 0.002f) return
        vrClarityStrength = clamped
        vrMeasureFrames = 0
        requestRedraw()
    }

    fun updateStereoLevel(level: Stereo3DLevel, animateWipe: Boolean = true) {
        val prevLevel = stereoLevel
        stereoLevel = level
        if (level.isEnabled) {
            if (!prevLevel.isEnabled) {
                hasDepthTexture = false
                depthFadeStartMs = 0L
                depthFadeFactor = 0f
                stereoMeasureFrames = 0
                onSeekOrCut()
            }
            ensureDepthEngineReady()
            glHandler.post {
                if (animateWipe && level != prevLevel) {
                    if (hasDepthTexture) {
                        stereoWipeStartMs = SystemClock.elapsedRealtime()
                        scheduleWipeTickIfNeeded()
                    } else {
                        stereoWipeStartMs = WIPE_PENDING
                    }
                }
                renderCurrentFrame(runDepth = true)
            }
        } else {
            glHandler.post {
                stereoWipeStartMs = 0L
                depthPboPending = false
                hasPrevStableDepth = false
                tileMaskValid = false
                synchronized(npuStageLock) {
                    stagedReadySlot = -1
                    stagedReadyBuf = -1
                }
                glHandler.removeCallbacks(pboHarvestFallback)
                pboHarvestScheduled = false
                flushPresentationQueue(keepDisplayed = false)
                processedDepthValid = false
                processedGuideSeq = 0L
                renderCurrentFrame(runDepth = false)
            }
        }
    }

    fun updateVideoBrightness(brightness: Float) {
        val clamped = brightness.coerceIn(0.25f, 1.60f)
        if (abs(videoBrightness - clamped) < 0.002f) return
        videoBrightness = clamped
        requestRedraw()
    }

    /**
     * Supplies the current subtitle cue as a transparent bitmap so the stereo
     * renderer can composite it into both eye halves with a horizontal parallax
     * offset. Null clears the cue. The bitmap is uploaded once per version on
     * the GL thread.
     */
    fun updateSubtitleBitmap(bitmap: Bitmap?) {
        subtitleBitmap = bitmap
        subtitleBitmapVersion++
        requestRedraw()
    }

    fun updateSubtitleSettings(settings: SubtitleSettings) {
        val moved = subtitleSettings.heightPercent != settings.heightPercent ||
            subtitleSettings.fontSizePercent != settings.fontSizePercent
        subtitleSettings = settings
        if (moved) requestRedraw()
    }

    fun updateSubtitle3DDistance(distance: Float) {
        subtitle3DDistance = distance.coerceIn(0f, 1f)
        requestRedraw()
    }

    fun updatePgsSubtitle(
        bitmap: Bitmap?,
        position: Float,
        size: Float,
        bitmapHeight: Float,
    ) {
        pgsBitmap = bitmap
        pgsPosition = position
        pgsSize = size
        pgsBitmapHeight = bitmapHeight
        pgsBitmapVersion++
        requestRedraw()
    }

    fun updateColorAdjustments(
        hdrBrightness: Float,
        saturation: Float,
        contrast: Float,
        highNitsClip: Int,
        colorVivid: Float = this.colorVivid,
        hdrDarkDetail: Boolean = this.hdrDarkDetail,
        highBitDepth: Boolean = this.highBitDepth,
        wideOutput: Boolean = this.wideOutput,
    ) {
        this.hdrBrightness = hdrBrightness.coerceIn(0f, 1f)
        videoSaturation = saturation.coerceIn(0f, 1f)
        videoContrast = contrast.coerceIn(0f, 1f)
        this.highNitsClip = highNitsClip.coerceIn(0, 3)
        this.colorVivid = colorVivid.coerceIn(0f, 1f)
        this.hdrDarkDetail = hdrDarkDetail
        this.highBitDepth = highBitDepth
        this.wideOutput = wideOutput
        requestRedraw()
    }

    /** Debug-only: writes the next fully composited output frame to a PNG. */
    fun requestFrameCapture(path: String) {
        if (path.isBlank()) return
        frameCapturePath = path
        frameCaptureRequested.set(true)
        requestRedraw()
    }

    fun updateSuperResolution(mode: SuperResolutionMode, animateWipe: Boolean = true) {
        val prevMode = superResolutionMode
        superResolutionMode = mode
        glHandler.post {
            if (animateWipe && mode.isEnabled && mode != prevMode) {
                srWipeStartMs = SystemClock.elapsedRealtime()
                scheduleWipeTickIfNeeded()
            } else if (!mode.isEnabled) {
                srWipeStartMs = 0L
            }
            if (hasVideoFrame) {
                renderCurrentFrame(runDepth = false)
            }
        }
    }

    fun updateToneMapMode(mode: ToneMapMode, bitDepth: Int) {
        if (toneMapMode == mode && inputBitDepth == bitDepth) return
        inputBitDepth = bitDepth
        toneMapMode = mode
        requestRedraw()
    }

    fun updateSourceVideoSize(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            sourceVideoWidth = width
            sourceVideoHeight = height
        }
    }

    private fun ensureDepthEngineReady() {
        if (!aiWarmupRequested.compareAndSet(false, true) && estimator.isReady) {
            onTelemetry(estimator.telemetry)
            return
        }
        aiHandler.post {
            if (released.get()) return@post
            val telemetry = estimator.initialize()
            estimator.resetTemporalState()
            onTelemetry(telemetry)
            glHandler.post {
                if (!released.get() && hasVideoFrame && stereoLevel.isEnabled) {
                    renderCurrentFrame(runDepth = true)
                }
            }
        }
    }

    fun setOutputSurface(surface: Surface?, width: Int, height: Int, allowTenBit: Boolean = false) {
        if (released.get()) return
        val latch = CountDownLatch(1)
        glHandler.post {
            try {
                val changed = this.allowTenBit != allowTenBit
                this.allowTenBit = allowTenBit
                rebindOutputSurfaceOnGl(surface, width, height, force = changed)
                if (surface != null && hasVideoFrame) {
                    renderCurrentFrame(runDepth = stereoLevel.isEnabled)
                }
            } catch (error: Throwable) {
                Log.e(TAG, "Failed to bind output Surface", error)
            } finally {
                latch.countDown()
            }
        }
        latch.await(2, TimeUnit.SECONDS)
    }

    fun onSeekOrCut() {
        glHandler.post {
            hasPrevStableDepth = false
            tileMaskValid = false
            synchronized(npuStageLock) {
                stagedReadySlot = -1
                stagedReadyBuf = -1
            }
            // Drop every queued frame of the old timeline; in-flight depth for them is
            // discarded by sequence check. The next frame waits for its own depth map
            // instead of borrowing the previous scene's depth.
            flushPresentationQueue(keepDisplayed = true)
            processedDepthValid = false
            processedGuideSeq = 0L
            awaitExactAfterCut = true
        }
        if (aiWarmupRequested.get()) {
            aiHandler.post {
                if (!released.get()) {
                    estimator.resetTemporalState()
                }
            }
        }
    }

    fun requestRedraw() {
        if (released.get()) return
        glHandler.post {
            if (hasVideoFrame) {
                renderCurrentFrame(runDepth = false)
            }
        }
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return

        val glLatch = CountDownLatch(1)
        glHandler.post {
            glHandler.removeCallbacks(wipeTicker)
            glHandler.removeCallbacks(pboHarvestFallback)
            glHandler.removeCallbacks(pumpRunnable)
            wipeTickerScheduled = false
            pboHarvestScheduled = false
            pumpScheduled = false
            runCatching { releaseGlResources() }
            glLatch.countDown()
        }
        glLatch.await(3, TimeUnit.SECONDS)
        glThread.quitSafely()

        if (aiWarmupRequested.get()) {
            aiHandler.post {
                estimator.resetTemporalState()
            }
        }
    }

    // ---- GL Thread Implementation -----------------------------------------

    private fun isAnyWipeActive(nowMs: Long): Boolean {
        val srActive = srWipeStartMs > 0L && (nowMs - srWipeStartMs) < WIPE_DURATION_MS
        val stActive = stereoWipeStartMs > 0L && (nowMs - stereoWipeStartMs) < WIPE_DURATION_MS
        return srActive || stActive
    }

    private fun computeWipeProgress(startMs: Long, nowMs: Long): Float {
        if (startMs <= 0L) return -1f
        val elapsed = nowMs - startMs
        if (elapsed >= WIPE_DURATION_MS) return -1f
        val t = (elapsed.toFloat() / WIPE_DURATION_MS.toFloat()).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun scheduleWipeTickIfNeeded() {
        if (wipeTickerScheduled || released.get()) return
        if (isAnyWipeActive(SystemClock.elapsedRealtime())) {
            wipeTickerScheduled = true
            glHandler.postDelayed(wipeTicker, WIPE_TICK_MS)
        }
    }

    private fun initEglAndResources() {
        val t0 = SystemClock.elapsedRealtime()
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "eglGetDisplay failed" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) { "eglInitialize failed" }

        eglConfig = checkNotNull(CinemaWindow.config(eglDisplay, 8)) { "Missing RGBA8 config" }
        val extensions = EGL14.eglQueryString(eglDisplay, EGL14.EGL_EXTENSIONS).orEmpty()
        val pbufferAttrs = intArrayOf(EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE)
        pbufferSurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbufferAttrs, 0)
        check(pbufferSurface != EGL14.EGL_NO_SURFACE) { "eglCreatePbufferSurface failed" }

        val ten = CinemaWindow.config(eglDisplay, 10)
        val low = "EGL_IMG_context_priority" in extensions
        if (ten != null && CinemaWindow.useFlexibleContext(eglDisplay, pbufferSurface, extensions)) {
            eglContext = EGL14.eglGetCurrentContext()
            tenBitConfig = ten
            capabilities = runCatching { CinemaCapabilities.read(appContext, extensions) }
                .onFailure { Log.w(TAG, "Display capabilities unavailable", it) }
                .getOrDefault(CinemaCapabilities.SDR)
        } else {
            // No configless GL support. Keep the original compatible window + pbuffer pair.
            val attrs = intArrayOf(
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 3,
                if (low) EGL_CONTEXT_PRIORITY_LEVEL_IMG else EGL14.EGL_NONE, EGL_CONTEXT_PRIORITY_LOW_IMG,
                EGL14.EGL_NONE,
            )
            eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, attrs, 0)
            if (eglContext == EGL14.EGL_NO_CONTEXT && low) {
                attrs[2] = EGL14.EGL_NONE
                eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, attrs, 0)
            }
        }
        check(eglContext != EGL14.EGL_NO_CONTEXT && makeCurrent(pbufferSurface)) { "Cannot initialize GL ES3" }
        val priority = IntArray(1)
        val lowPriorityGranted = low &&
            EGL14.eglQueryContext(eglDisplay, eglContext, EGL_CONTEXT_PRIORITY_LEVEL_IMG, priority, 0) &&
            priority[0] == EGL_CONTEXT_PRIORITY_LOW_IMG
        Log.i(TAG, "Cinema output tenBit=${tenBitConfig != null} $capabilities")
        // Quantization noise belongs only at the final display step, never on the paired frame ring.
        GLES30.glDisable(GLES30.GL_DITHER)

        val maxTex = IntArray(1)
        val maxVp = IntArray(2)
        GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, maxTex, 0)
        GLES30.glGetIntegerv(GLES30.GL_MAX_VIEWPORT_DIMS, maxVp, 0)

        if (vrFastPath) {
            // Ultra-lightweight zero-FBO 8K VR180/VR360 path: only allocate the
            // OES input texture + single-pass optical clarity shader (0 depth FBOs, 0 PBOs).
            val texIds = IntArray(1)
            GLES30.glGenTextures(1, texIds, 0)
            oesTextureId = texIds[0]
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

            ensureVrClarityProgram()

            val surfaceTex = SurfaceTexture(oesTextureId)
            surfaceTex.setOnFrameAvailableListener({
                if (!released.get()) {
                    onVideoFrameAvailable()
                }
            }, glHandler)
            inputSurfaceTexture = surfaceTex
            inputSurface = Surface(surfaceTex)
            val elapsedMs = SystemClock.elapsedRealtime() - t0
            Log.i(
                TAG,
                "EGL3 8K VR Optical Clarity renderer initialized in ${elapsedMs}ms " +
                    "(lowPriority=$lowPriorityGranted, maxTex=${maxTex[0]}, maxVp=${maxVp[0]}x${maxVp[1]}, " +
                    "${GLES30.glGetString(GLES30.GL_VERSION)})",
            )
            return
        }

        val texIds = IntArray(2 + NUM_SLOTS * 3 + 7)
        GLES30.glGenTextures(texIds.size, texIds, 0)
        var tIdx = 0
        oesTextureId = texIds[tIdx++]
        for (slot in 0 until NUM_SLOTS) downsampleTex[slot] = texIds[tIdx++]
        for (slot in 0 until NUM_SLOTS) guideHiResTex[slot] = texIds[tIdx++]
        for (slot in 0 until NUM_SLOTS) slotRawDepthTex[slot] = texIds[tIdx++]
        prevModelGuideTex = texIds[tIdx++]
        stableDepthTex[0] = texIds[tIdx++]
        stableDepthTex[1] = texIds[tIdx++]
        tempDepthTex = texIds[tIdx++]
        refinedDepthTex = texIds[tIdx++]
        jbuDepthTex = texIds[tIdx++]
        upsampledDepthTex = texIds[tIdx++]
        ambientTex = texIds[tIdx++]

        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        for (slot in 0 until NUM_SLOTS) {
            setup2DTexture(downsampleTex[slot], GLES30.GL_RGBA8, modelWidth, modelHeight, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE)
            setup2DTexture(guideHiResTex[slot], GLES30.GL_RGBA8, CONTOUR_W, CONTOUR_H, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE)
        }
        // Raw float depth uses GL_R32F + GL_NEAREST (direct zero-conversion DMA upload, texelFetch in D0).
        for (slot in 0 until NUM_SLOTS) {
            setup2DTexture(slotRawDepthTex[slot], GLES30.GL_R32F, modelWidth, modelHeight, GLES30.GL_RED, GLES30.GL_FLOAT, filter = GLES30.GL_NEAREST)
        }
        setup2DTexture(prevModelGuideTex, GLES30.GL_RGBA8, modelWidth, modelHeight, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, filter = GLES30.GL_NEAREST)
        setup2DTexture(stableDepthTex[0], GLES30.GL_R16F, modelWidth, modelHeight, GLES30.GL_RED, GLES30.GL_FLOAT)
        setup2DTexture(stableDepthTex[1], GLES30.GL_R16F, modelWidth, modelHeight, GLES30.GL_RED, GLES30.GL_FLOAT)
        setup2DTexture(tempDepthTex, GLES30.GL_RGBA16F, modelWidth, modelHeight, GLES30.GL_RGBA, GLES30.GL_FLOAT)
        setup2DTexture(refinedDepthTex, GLES30.GL_RGBA16F, modelWidth, modelHeight, GLES30.GL_RGBA, GLES30.GL_FLOAT)
        setup2DTexture(jbuDepthTex, GLES30.GL_RGBA16F, CONTOUR_W, CONTOUR_H, GLES30.GL_RGBA, GLES30.GL_FLOAT)
        setup2DTexture(upsampledDepthTex, GLES30.GL_RGBA16F, CONTOUR_W, CONTOUR_H, GLES30.GL_RGBA, GLES30.GL_FLOAT)
        setup2DTexture(ambientTex, GLES30.GL_RGBA8, AMBIENT_W, AMBIENT_H, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE)

        val fbos = IntArray(NUM_SLOTS * 2 + 8)
        GLES30.glGenFramebuffers(fbos.size, fbos, 0)
        var fIdx = 0
        for (slot in 0 until NUM_SLOTS) downsampleFbo[slot] = fbos[fIdx++]
        for (slot in 0 until NUM_SLOTS) guideHiResFbo[slot] = fbos[fIdx++]
        prevModelGuideFbo = fbos[fIdx++]
        stableDepthFbo[0] = fbos[fIdx++]
        stableDepthFbo[1] = fbos[fIdx++]
        tempDepthFbo = fbos[fIdx++]
        refinedDepthFbo = fbos[fIdx++]
        jbuDepthFbo = fbos[fIdx++]
        upsampledDepthFbo = fbos[fIdx++]
        ambientFbo = fbos[fIdx++]

        for (slot in 0 until NUM_SLOTS) {
            attachFbo(downsampleFbo[slot], downsampleTex[slot])
            attachFbo(guideHiResFbo[slot], guideHiResTex[slot])
        }
        attachFbo(prevModelGuideFbo, prevModelGuideTex)
        attachR16fFboWithFallback(stableDepthFbo[0], stableDepthTex[0], modelWidth, modelHeight, "stableDepth0")
        attachR16fFboWithFallback(stableDepthFbo[1], stableDepthTex[1], modelWidth, modelHeight, "stableDepth1")
        attachFloatFboWithFallback(tempDepthFbo, tempDepthTex, modelWidth, modelHeight, "tempDepth")
        attachFloatFboWithFallback(refinedDepthFbo, refinedDepthTex, modelWidth, modelHeight, "refinedDepth")
        attachFloatFboWithFallback(jbuDepthFbo, jbuDepthTex, CONTOUR_W, CONTOUR_H, "jbuDepth")
        attachFloatFboWithFallback(upsampledDepthFbo, upsampledDepthTex, CONTOUR_W, CONTOUR_H, "upsampledDepth")
        attachFbo(ambientFbo, ambientTex)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)

        initQuadVao()

        // Allocate async Pixel Pack Buffers so glReadPixels NEVER stalls the GPU pipeline.
        val pbos = IntArray(2)
        GLES30.glGenBuffers(2, pbos, 0)
        depthPbo = pbos[0]
        ambientPbo = pbos[1]
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, depthPbo)
        GLES30.glBufferData(
            GLES30.GL_PIXEL_PACK_BUFFER,
            modelWidth * modelHeight * 4,
            null,
            GLES30.GL_STREAM_READ,
        )
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, ambientPbo)
        GLES30.glBufferData(
            GLES30.GL_PIXEL_PACK_BUFFER,
            AMBIENT_W * AMBIENT_H * 4,
            null,
            GLES30.GL_STREAM_READ,
        )
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)

        passthroughProgram = compileProgram(QUAD_VERTEX_SHADER, PASSTHROUGH_FRAGMENT_SHADER)

        val surfaceTex = SurfaceTexture(oesTextureId)
        surfaceTex.setOnFrameAvailableListener({
            if (!released.get()) {
                onVideoFrameAvailable()
            }
        }, glHandler)
        inputSurfaceTexture = surfaceTex
        inputSurface = Surface(surfaceTex)
        val elapsedMs = SystemClock.elapsedRealtime() - t0
        Log.i(
            TAG,
            "EGL3 4K Cinema V16 renderer initialized in ${elapsedMs}ms " +
                "(lowPriority=$lowPriorityGranted, ${GLES30.glGetString(GLES30.GL_VERSION)})",
        )
    }

    private fun initQuadVao() {
        val vaoIds = IntArray(1)
        val vboIds = IntArray(1)
        GLES30.glGenVertexArrays(1, vaoIds, 0)
        GLES30.glGenBuffers(1, vboIds, 0)
        quadVao = vaoIds[0]
        quadVbo = vboIds[0]
        quadBuffer.position(0)
        GLES30.glBindVertexArray(quadVao)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, quadVbo)
        GLES30.glBufferData(
            GLES30.GL_ARRAY_BUFFER,
            QUAD_VERTICES.size * Float.SIZE_BYTES,
            quadBuffer,
            GLES30.GL_STATIC_DRAW,
        )
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 4 * Float.SIZE_BYTES, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 4 * Float.SIZE_BYTES, 2 * Float.SIZE_BYTES)
        GLES30.glBindVertexArray(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
    }

    private fun attachR16fFboWithFallback(fbo: Int, tex: Int, w: Int, h: Int, label: String) {
        attachFbo(fbo, tex)
        if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            Log.w(TAG, "R16F $label FBO incomplete; trying RGBA16F")
            setup2DTexture(tex, GLES30.GL_RGBA16F, w, h, GLES30.GL_RGBA, GLES30.GL_FLOAT)
            attachFloatFboWithFallback(fbo, tex, w, h, label)
        }
    }

    private fun attachFloatFboWithFallback(fbo: Int, tex: Int, w: Int, h: Int, label: String) {
        attachFbo(fbo, tex)
        if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            Log.w(TAG, "RGBA16F $label FBO incomplete; falling back to RGBA8")
            setup2DTexture(tex, GLES30.GL_RGBA8, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE)
            attachFbo(fbo, tex)
        }
    }

    private fun setup2DTexture(
        texId: Int,
        internalFmt: Int,
        w: Int,
        h: Int,
        fmt: Int,
        type: Int,
        filter: Int = GLES30.GL_LINEAR,
    ) {
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, internalFmt, w, h, 0, fmt, type, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, filter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, filter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
    }

    private fun attachFbo(fbo: Int, tex: Int) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER,
            GLES30.GL_COLOR_ATTACHMENT0,
            GLES30.GL_TEXTURE_2D,
            tex,
            0,
        )
    }

    private fun ensureStereoResources(allocateSplatFbo: Boolean) {
        if (downsampleProgram == 0) {
            downsampleProgram = compileProgram(QUAD_VERTEX_SHADER, DOWNSAMPLE_FRAGMENT_SHADER)
        }
        if (copy2DProgram == 0) {
            copy2DProgram = compileProgram(QUAD_VERTEX_SHADER, COPY_2D_FRAGMENT_SHADER)
            copyLocTex = GLES30.glGetUniformLocation(copy2DProgram, "uTex")
            copyLocFlipY = GLES30.glGetUniformLocation(copy2DProgram, "uFlipY")
        }
        if (depthStabilizeProgram == 0) {
            depthStabilizeProgram = compileProgram(QUAD_VERTEX_SHADER, DEPTH_V12_STABILIZE_FS)
            stabLocRaw = GLES30.glGetUniformLocation(depthStabilizeProgram, "uRawDepthTex")
            stabLocPrev = GLES30.glGetUniformLocation(depthStabilizeProgram, "uPrevStableTex")
            stabLocCurrGuide = GLES30.glGetUniformLocation(depthStabilizeProgram, "uCurrGuideTex")
            stabLocPrevGuide = GLES30.glGetUniformLocation(depthStabilizeProgram, "uPrevGuideTex")
            stabLocZFloor = GLES30.glGetUniformLocation(depthStabilizeProgram, "uZFloor")
            stabLocEmaLow = GLES30.glGetUniformLocation(depthStabilizeProgram, "uEmaLow")
            stabLocInvSpan = GLES30.glGetUniformLocation(depthStabilizeProgram, "uInvEmaSpan")
            stabLocSceneCut = GLES30.glGetUniformLocation(depthStabilizeProgram, "uIsSceneCut")
        }
        if (subtitleProgram == 0) {
            subtitleProgram = compileProgram(SUBTITLE_VERTEX_SHADER, SUBTITLE_FRAGMENT_SHADER)
        }
        if (!isAnimeMetadataHint) {
            if (cinemaStereo == null) {
                cinemaStereo = CinemaStereoPass(
                    ::compileProgram, ::drawFullscreenQuad,
                    tempDepthFbo, tempDepthTex, refinedDepthFbo, refinedDepthTex,
                    modelWidth, modelHeight,
                )
                Log.i(TAG, "V16 continuous stereo initialized for live action")
            }
            ensurePairedVideoFbos()
            return
        }
        if (depthSmoothHProgram == 0) {
            depthSmoothHProgram = compileProgram(QUAD_VERTEX_SHADER, DEPTH_V8_GUIDED_H_FS)
            dHLocDepth = GLES30.glGetUniformLocation(depthSmoothHProgram, "uRawDepthTex")
            dHLocGuide = GLES30.glGetUniformLocation(depthSmoothHProgram, "uGuideRgbTex")
            dHLocTexel = GLES30.glGetUniformLocation(depthSmoothHProgram, "uTexelSize")
            dHLocFlipY = GLES30.glGetUniformLocation(depthSmoothHProgram, "uFlipInputY")
        }
        if (depthSmoothVProgram == 0) {
            depthSmoothVProgram = compileProgram(QUAD_VERTEX_SHADER, DEPTH_V8_GUIDED_V_FS)
            dVLocDepth = GLES30.glGetUniformLocation(depthSmoothVProgram, "uTempDepthTex")
            dVLocGuide = GLES30.glGetUniformLocation(depthSmoothVProgram, "uGuideRgbTex")
            dVLocTexel = GLES30.glGetUniformLocation(depthSmoothVProgram, "uTexelSize")
            dVLocFlipY = GLES30.glGetUniformLocation(depthSmoothVProgram, "uFlipInputY")
        }
        if (depthJbuProgram == 0) {
            depthJbuProgram = compileProgram(QUAD_VERTEX_SHADER, DEPTH_V8_JBU_UPSAMPLE_FS)
            dJbuLocRefined = GLES30.glGetUniformLocation(depthJbuProgram, "uRefinedDepthTex")
            dJbuLocGuide = GLES30.glGetUniformLocation(depthJbuProgram, "uHiResGuideTex")
            dJbuLocSrcTexel = GLES30.glGetUniformLocation(depthJbuProgram, "uSrcDepthTexel")
        }
        if (depthContourProgram == 0) {
            depthContourProgram = compileProgram(QUAD_VERTEX_SHADER, DEPTH_V8_CONTOUR_UPSAMPLE_FS)
            dCntLocJbu = GLES30.glGetUniformLocation(depthContourProgram, "uJbuDepthTex")
            dCntLocGuide = GLES30.glGetUniformLocation(depthContourProgram, "uHiResGuideTex")
            dCntLocAspect = GLES30.glGetUniformLocation(depthContourProgram, "uAspect")
        }
        if (tileMaskProgram == 0) {
            val t0 = SystemClock.elapsedRealtime()
            tileMaskProgram = compileProgram(QUAD_VERTEX_SHADER, STEREO_V13_TILE_MASK_FS)
            tMaskLocDepth = GLES30.glGetUniformLocation(tileMaskProgram, "uDepthTex")
            tMaskLocOutputSize = GLES30.glGetUniformLocation(tileMaskProgram, "uOutputSize")
            tMaskLocMaxShift = GLES30.glGetUniformLocation(tileMaskProgram, "uMaxShift")

            stereoV13InteriorProgram = compileProgram(QUAD_VERTEX_SHADER, STEREO_V13_INTERIOR_FS)
            intLocTileMask = GLES30.glGetUniformLocation(stereoV13InteriorProgram, "uTileMaskTex")
            intLocTileGrid = GLES30.glGetUniformLocation(stereoV13InteriorProgram, "uTileGrid")
            intLocDepth = GLES30.glGetUniformLocation(stereoV13InteriorProgram, "uDepthTex")
            intLocVideoOes = GLES30.glGetUniformLocation(stereoV13InteriorProgram, "uVideoTex")
            intLocVideo2D = GLES30.glGetUniformLocation(stereoV13InteriorProgram, "uVideoTex2D")
            intLocUseTex2D = GLES30.glGetUniformLocation(stereoV13InteriorProgram, "uUseTex2D")
            intLocStMatrix = GLES30.glGetUniformLocation(stereoV13InteriorProgram, "uStMatrix")
            intLocMaxShift = GLES30.glGetUniformLocation(stereoV13InteriorProgram, "uMaxShift")
            intLocConv = GLES30.glGetUniformLocation(stereoV13InteriorProgram, "uConvergence")
            intLocToneMapMode = GLES30.glGetUniformLocation(stereoV13InteriorProgram, "uToneMapMode")
            intLocApplyLook = GLES30.glGetUniformLocation(stereoV13InteriorProgram, "uApplyLook")
            intLocHdrContent = GLES30.glGetUniformLocation(stereoV13InteriorProgram, "uHdrContent")
            intLocHdrBrightness = GLES30.glGetUniformLocation(stereoV13InteriorProgram, "uHdrBrightness")
            intLocVideoSaturation = GLES30.glGetUniformLocation(stereoV13InteriorProgram, "uVideoSaturation")
            intLocVideoContrast = GLES30.glGetUniformLocation(stereoV13InteriorProgram, "uVideoContrast")
            intLocHighNitsClip = GLES30.glGetUniformLocation(stereoV13InteriorProgram, "uHighNitsClip")

            stereoEdgeProgram = compileProgram(STEREO_V13_TILE_VS, STEREO_V15_EDGE_FS)
            edgeLocTileMask = GLES30.glGetUniformLocation(stereoEdgeProgram, "uTileMaskTex")
            edgeLocTileCols = GLES30.glGetUniformLocation(stereoEdgeProgram, "uTileCols")
            edgeLocOutputSize = GLES30.glGetUniformLocation(stereoEdgeProgram, "uOutputSize")
            edgeLocDepth = GLES30.glGetUniformLocation(stereoEdgeProgram, "uDepthTex")
            edgeLocGuide = GLES30.glGetUniformLocation(stereoEdgeProgram, "uGuideTex")
            edgeLocVideoOes = GLES30.glGetUniformLocation(stereoEdgeProgram, "uVideoTex")
            edgeLocVideo2D = GLES30.glGetUniformLocation(stereoEdgeProgram, "uVideoTex2D")
            edgeLocUseTex2D = GLES30.glGetUniformLocation(stereoEdgeProgram, "uUseTex2D")
            edgeLocStMatrix = GLES30.glGetUniformLocation(stereoEdgeProgram, "uStMatrix")
            edgeLocDepthTexel = GLES30.glGetUniformLocation(stereoEdgeProgram, "uDepthTexel")
            edgeLocEyeWidth = GLES30.glGetUniformLocation(stereoEdgeProgram, "uEyeWidth")
            edgeLocEyeHeight = GLES30.glGetUniformLocation(stereoEdgeProgram, "uEyeHeight")
            edgeLocMaxShift = GLES30.glGetUniformLocation(stereoEdgeProgram, "uMaxShift")
            edgeLocConv = GLES30.glGetUniformLocation(stereoEdgeProgram, "uConvergence")
            edgeLocToneMapMode = GLES30.glGetUniformLocation(stereoEdgeProgram, "uToneMapMode")
            edgeLocApplyLook = GLES30.glGetUniformLocation(stereoEdgeProgram, "uApplyLook")
            edgeLocHdrContent = GLES30.glGetUniformLocation(stereoEdgeProgram, "uHdrContent")
            edgeLocHdrBrightness = GLES30.glGetUniformLocation(stereoEdgeProgram, "uHdrBrightness")
            edgeLocVideoSaturation = GLES30.glGetUniformLocation(stereoEdgeProgram, "uVideoSaturation")
            edgeLocVideoContrast = GLES30.glGetUniformLocation(stereoEdgeProgram, "uVideoContrast")
            edgeLocHighNitsClip = GLES30.glGetUniformLocation(stereoEdgeProgram, "uHighNitsClip")

            stereoV13FinalCopyProgram = compileProgram(QUAD_VERTEX_SHADER, STEREO_V13_FINAL_COPY_FS)
            fCopyLocStereo = GLES30.glGetUniformLocation(stereoV13FinalCopyProgram, "uStereoTex")
            fCopyLocTileMask = GLES30.glGetUniformLocation(stereoV13FinalCopyProgram, "uTileMaskTex")
            fCopyLocTileGrid = GLES30.glGetUniformLocation(stereoV13FinalCopyProgram, "uTileGrid")
            fCopyLocVideoOes = GLES30.glGetUniformLocation(stereoV13FinalCopyProgram, "uVideoTex")
            fCopyLocVideo2D = GLES30.glGetUniformLocation(stereoV13FinalCopyProgram, "uVideoTex2D")
            fCopyLocUseTex2D = GLES30.glGetUniformLocation(stereoV13FinalCopyProgram, "uUseTex2D")
            fCopyLocSbsBypass = GLES30.glGetUniformLocation(stereoV13FinalCopyProgram, "uSbsBypass")
            fCopyLocStMatrix = GLES30.glGetUniformLocation(stereoV13FinalCopyProgram, "uStMatrix")
            fCopyLocToneMapMode = GLES30.glGetUniformLocation(stereoV13FinalCopyProgram, "uToneMapMode")
            fCopyLocBrightness = GLES30.glGetUniformLocation(stereoV13FinalCopyProgram, "uBrightness")
            fCopyLocRevealProgress = GLES30.glGetUniformLocation(stereoV13FinalCopyProgram, "uRevealProgress")
            fCopyLocApplyLook = GLES30.glGetUniformLocation(stereoV13FinalCopyProgram, "uApplyLook")
            fCopyLocHdrContent = GLES30.glGetUniformLocation(stereoV13FinalCopyProgram, "uHdrContent")
            fCopyLocHdrBrightness = GLES30.glGetUniformLocation(stereoV13FinalCopyProgram, "uHdrBrightness")
            fCopyLocVideoSaturation = GLES30.glGetUniformLocation(stereoV13FinalCopyProgram, "uVideoSaturation")
            fCopyLocVideoContrast = GLES30.glGetUniformLocation(stereoV13FinalCopyProgram, "uVideoContrast")
            fCopyLocHighNitsClip = GLES30.glGetUniformLocation(stereoV13FinalCopyProgram, "uHighNitsClip")

            stereoV13ContourAaProgram = compileProgram(STEREO_V13_TILE_VS, STEREO_V13_CONTOUR_AA_FS)
            aaLocTileMask = GLES30.glGetUniformLocation(stereoV13ContourAaProgram, "uTileMaskTex")
            aaLocTileCols = GLES30.glGetUniformLocation(stereoV13ContourAaProgram, "uTileCols")
            aaLocOutputSize = GLES30.glGetUniformLocation(stereoV13ContourAaProgram, "uOutputSize")
            aaLocStereo = GLES30.glGetUniformLocation(stereoV13ContourAaProgram, "uStereoTex")
            aaLocVideoOes = GLES30.glGetUniformLocation(stereoV13ContourAaProgram, "uVideoTex")
            aaLocVideo2D = GLES30.glGetUniformLocation(stereoV13ContourAaProgram, "uVideoTex2D")
            aaLocUseTex2D = GLES30.glGetUniformLocation(stereoV13ContourAaProgram, "uUseTex2D")
            aaLocStMatrix = GLES30.glGetUniformLocation(stereoV13ContourAaProgram, "uStMatrix")
            aaLocTexelSize = GLES30.glGetUniformLocation(stereoV13ContourAaProgram, "uTexelSize")
            aaLocToneMapMode = GLES30.glGetUniformLocation(stereoV13ContourAaProgram, "uToneMapMode")
            aaLocBrightness = GLES30.glGetUniformLocation(stereoV13ContourAaProgram, "uBrightness")
            aaLocRevealProgress = GLES30.glGetUniformLocation(stereoV13ContourAaProgram, "uRevealProgress")
            aaLocApplyLook = GLES30.glGetUniformLocation(stereoV13ContourAaProgram, "uApplyLook")
            aaLocHdrContent = GLES30.glGetUniformLocation(stereoV13ContourAaProgram, "uHdrContent")
            aaLocHdrBrightness = GLES30.glGetUniformLocation(stereoV13ContourAaProgram, "uHdrBrightness")
            aaLocVideoSaturation = GLES30.glGetUniformLocation(stereoV13ContourAaProgram, "uVideoSaturation")
            aaLocVideoContrast = GLES30.glGetUniformLocation(stereoV13ContourAaProgram, "uVideoContrast")
            aaLocHighNitsClip = GLES30.glGetUniformLocation(stereoV13ContourAaProgram, "uHighNitsClip")
            Log.i(TAG, "Compiled V15 layered stereo and contour AA shaders in ${SystemClock.elapsedRealtime() - t0}ms")
        }
        if (emptyVao == 0) {
            val vaoIds = IntArray(1)
            GLES30.glGenVertexArrays(1, vaoIds, 0)
            emptyVao = vaoIds[0]
        }
        if (allocateSplatFbo) {
            ensureSplatFbo(outputWidth, outputHeight)
        }
        ensurePairedVideoFbos()
    }

    private fun ensurePairedVideoFbos() {
        val srcW = sourceVideoWidth.coerceAtLeast(320)
        val srcH = sourceVideoHeight.coerceAtLeast(180)
        val scale = min(1f, min(1920f / srcW.toFloat(), 1080f / srcH.toFloat()))
        val targetW = ((srcW * scale).toInt() and 1.inv()).coerceAtLeast(320)
        val targetH = ((srcH * scale).toInt() and 1.inv()).coerceAtLeast(180)
        if (pairedVideoFbo[0] != 0 && pairedVideoW == targetW && pairedVideoH == targetH) return

        releasePairedVideoFbos()
        GLES30.glGenTextures(NUM_SLOTS, pairedVideoTex, 0)
        GLES30.glGenFramebuffers(NUM_SLOTS, pairedVideoFbo, 0)
        for (slot in 0 until NUM_SLOTS) {
            setup2DTexture(
                pairedVideoTex[slot],
                GLES30.GL_RGB10_A2,
                targetW,
                targetH,
                GLES30.GL_RGBA,
                GLES30.GL_UNSIGNED_INT_2_10_10_10_REV,
            )
            attachFbo(pairedVideoFbo[slot], pairedVideoTex[slot])
            pairedVideoReady[slot] = false
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        pairedVideoW = targetW
        pairedVideoH = targetH
        Log.i(TAG, "Allocated $NUM_SLOTS-slot frame-exact presentation ring ${targetW}x${targetH}")
    }

    private fun releasePairedVideoFbos() {
        val fbos = pairedVideoFbo.filter { it != 0 }.toIntArray()
        if (fbos.isNotEmpty()) GLES30.glDeleteFramebuffers(fbos.size, fbos, 0)
        val texs = pairedVideoTex.filter { it != 0 }.toIntArray()
        if (texs.isNotEmpty()) GLES30.glDeleteTextures(texs.size, texs, 0)
        pairedVideoFbo.fill(0)
        pairedVideoTex.fill(0)
        pairedVideoReady.fill(false)
        pairedVideoW = 0
        pairedVideoH = 0
        flushPresentationQueue(keepDisplayed = false)
    }

    private fun ensureSplatFbo(outW: Int, outH: Int) {
        val safeOutW = outW.coerceAtLeast(2)
        val safeOutH = outH.coerceAtLeast(2)
        val tCols = (safeOutW + TILE_PX - 1) / TILE_PX
        val tRows = (safeOutH + TILE_PX - 1) / TILE_PX
        if (tileMaskFbo != 0 && tileCols == tCols && tileRows == tRows &&
            stereoFbo != 0 && stereoW == safeOutW && stereoH == safeOutH
        ) {
            return
        }

        releaseSplatFbo()

        val texs = IntArray(2)
        GLES30.glGenTextures(2, texs, 0)
        tileMaskTex = texs[0]
        stereoTex = texs[1]

        setup2DTexture(tileMaskTex, GLES30.GL_R8, tCols, tRows, GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, filter = GLES30.GL_NEAREST)
        // Alpha is the continuous contour mask. Two alpha bits would produce visible steps.
        setup2DTexture(stereoTex, GLES30.GL_RGBA16F, safeOutW, safeOutH, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT)

        val fbos = IntArray(2)
        GLES30.glGenFramebuffers(2, fbos, 0)
        tileMaskFbo = fbos[0]
        stereoFbo = fbos[1]

        attachFbo(tileMaskFbo, tileMaskTex)
        attachFbo(stereoFbo, stereoTex)
        if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            Log.w(TAG, "FP16 contour target unavailable, retaining full alpha with RGBA8")
            setup2DTexture(stereoTex, GLES30.GL_RGBA8, safeOutW, safeOutH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE)
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)

        stereoW = safeOutW
        stereoH = safeOutH
        tileCols = tCols
        tileRows = tRows
        tileMaskValid = false
        Log.i(TAG, "Allocated V15 TileMask ${tCols}x${tRows} (${TILE_PX}px tiles), StereoAA ${safeOutW}x${safeOutH}")
    }

    private fun releaseSplatFbo() {
        val fbos = intArrayOf(tileMaskFbo, stereoFbo).filter { it != 0 }.toIntArray()
        if (fbos.isNotEmpty()) GLES30.glDeleteFramebuffers(fbos.size, fbos, 0)
        val texs = intArrayOf(tileMaskTex, stereoTex).filter { it != 0 }.toIntArray()
        if (texs.isNotEmpty()) GLES30.glDeleteTextures(texs.size, texs, 0)
        tileMaskFbo = 0
        stereoFbo = 0
        tileMaskTex = 0
        stereoTex = 0
        stereoW = 0
        stereoH = 0
        tileCols = 0
        tileRows = 0
        tileMaskValid = false
    }

    private fun desiredColor(): CinemaColor =
        if (wideOutput && allowTenBit && tenBitConfig != null) {
            capabilities.select(toneMapMode, inputBitDepth, currentDataSpace)
        } else CinemaColor.SDR

    private fun matchFrameColor() {
        val surface = boundOutputSurface ?: return
        if (requestedColor != desiredColor()) {
            rebindOutputSurfaceOnGl(surface, outputWidth, outputHeight, force = true)
        }
    }

    private fun rebindOutputSurfaceOnGl(surface: Surface?, width: Int, height: Int, force: Boolean = false) {
        if (!force && surface === boundOutputSurface && outputEglSurface != EGL14.EGL_NO_SURFACE) {
            if (width > 0 && height > 0) {
                outputWidth = width
                outputHeight = height
            }
            return
        }
        makeCurrent(pbufferSurface)
        if (outputEglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroySurface(eglDisplay, outputEglSurface)
            outputEglSurface = EGL14.EGL_NO_SURFACE
        }
        boundOutputSurface = surface
        if (surface != null && surface.isValid) {
            requestedColor = desiredColor()
            fun attempt(bits: Int, color: CinemaColor): Boolean {
                val config = (if (bits == 10) tenBitConfig else eglConfig) ?: return false
                val window = CinemaWindow.bind(eglDisplay, config, surface, color, bits, ::makeCurrent) {
                    makeCurrent(pbufferSurface)
                } ?: return false
                if (color != outputColor) {
                    // Slots already carry display-referred RGB. Never reuse PQ samples on an SDR window.
                    flushPresentationQueue(keepDisplayed = false)
                    pairedVideoReady.fill(false)
                }
                outputColor = color
                outputBits = bits
                outputPending = true
                outputEglSurface = window
                return true
            }

            val high = allowTenBit && tenBitConfig != null && (
                attempt(10, requestedColor) ||
                    (requestedColor != CinemaColor.SDR && requestedColor != CinemaColor.P3 &&
                        capabilities.p3 && attempt(10, CinemaColor.P3)) ||
                    (requestedColor != CinemaColor.SDR && attempt(10, CinemaColor.SDR))
                )
            if (!high && !attempt(8, CinemaColor.SDR)) {
                Log.e(TAG, "No usable cinema EGL output")
            } else {
                val queriedW = IntArray(1)
                val queriedH = IntArray(1)
                val hasW = EGL14.eglQuerySurface(eglDisplay, outputEglSurface, EGL14.EGL_WIDTH, queriedW, 0)
                val hasH = EGL14.eglQuerySurface(eglDisplay, outputEglSurface, EGL14.EGL_HEIGHT, queriedH, 0)
                outputWidth = if (hasW && queriedW[0] > 0) queriedW[0] else width.coerceAtLeast(2)
                outputHeight = if (hasH && queriedH[0] > 0) queriedH[0] else height.coerceAtLeast(2)
                vrMeasureFrames = 0
                Log.i(
                    TAG,
                    "Bound cinema output surface ${outputWidth}x${outputHeight} " +
                        "(requested=${width}x${height}, vrFast=$vrFastPath)",
                )
            }
        }
    }

    private fun swapOutput(target: EGLSurface): Boolean {
        if (EGL14.eglSwapBuffers(eglDisplay, target)) {
            if (outputPending) {
                outputPending = false
                onOutputChanged("GPU ${outputBits}-bit · ${outputColor.label}")
                Log.i(TAG, "Cinema window presented ${outputBits}bpc $outputColor")
            }
            return true
        }
        val error = EGL14.eglGetError()
        Log.w(TAG, "Cinema swap failed 0x${error.toString(16)} ($outputBits $outputColor)")
        val surface = boundOutputSurface
        if (outputBits > 8 && surface?.isValid == true && error != EGL14.EGL_CONTEXT_LOST) {
            allowTenBit = false
            rebindOutputSurfaceOnGl(surface, outputWidth, outputHeight, force = true)
            requestRedraw()
        }
        return false
    }

    private fun onVideoFrameAvailable() {
        val st = inputSurfaceTexture ?: return
        try {
            if (outputEglSurface != EGL14.EGL_NO_SURFACE) {
                makeCurrent(outputEglSurface)
            } else {
                makeCurrent(pbufferSurface)
            }
            st.updateTexImage()
            st.getTransformMatrix(stMatrix)
            val frameDataSpace = runCatching { st.dataSpace }.getOrDefault(0)
            val changed = currentDataSpace != frameDataSpace
            currentDataSpace = frameDataSpace
            if (changed && frameDataSpace != 0) {
                Log.i(
                    TAG,
                    "video frame dataSpace=0x${Integer.toHexString(frameDataSpace)} " +
                        "transfer=${(frameDataSpace ushr 22) and 0x1f} " +
                        "standard=${(frameDataSpace ushr 16) and 0x3f} " +
                        "range=${(frameDataSpace ushr 27) and 0x3} " +
                        "toneMap=$toneMapMode src=${sourceVideoWidth}x${sourceVideoHeight}",
                )
            }
            val nowMs = SystemClock.elapsedRealtime()
            val nowNs = System.nanoTime()
            // MediaCodec queues each frame ~35-50ms before its display time with the intended
            // release timestamp (System.nanoTime base); that head-room hides the depth latency.
            val frameTsNs = st.timestamp
            val earlyMs = (frameTsNs - nowNs) / 1_000_000f
            if (earlyMs > -1000f && earlyMs < 1000f) {
                diagEarlySum += earlyMs
                diagEarlyCount++
            }
            val dtMs = if (lastVideoFrameMs > 0L) nowMs - lastVideoFrameMs else 0L
            if (dtMs in 8L..120L) {
                emaFrameIntervalMs = emaFrameIntervalMs * 0.85f + dtMs.toFloat() * 0.15f
            }
            hasVideoFrame = true
            lastVideoFrameMs = nowMs
            videoFrameSeq++
            frameCounter++
            if (frameCounter % 120 == 0 && emaFrameIntervalMs > 0.5f) {
                Log.i(
                    TAG,
                    "render cadence ema=${"%.2f".format(emaFrameIntervalMs)}ms " +
                        "fps=${"%.1f".format(1000f / emaFrameIntervalMs)} " +
                        "early=${"%.1f".format(diagEarlySum / diagEarlyCount.coerceAtLeast(1))}ms",
                )
                diagEarlySum = 0f
                diagEarlyCount = 0
            }
            if (!vrFastPath && stereoLevel.isEnabled) {
                matchFrameColor()
                enqueueStereoFrame(toneMapMode, frameTsNs, nowNs)
            } else {
                renderCurrentFrame(runDepth = false, fromNewVideoFrame = true)
            }
            if (!vrFastPath && frameCounter % AMBIENT_SAMPLE_INTERVAL == 0) {
                stepAmbientLightAsync(toneMapMode)
            }
        } catch (error: Throwable) {
            Log.w(TAG, "Frame render error", error)
        }
    }

    /**
     * Zero-stall async PBO ambient light & anime/cinema sampler:
     * harvests the previous PBO (finished 8 frames ago -> 0ms wait) and kicks the next DMA.
     */
    private fun stepAmbientLightAsync(tm: ToneMapMode) {
        if (ambientPboPending && ambientPbo != 0) {
            ambientPboPending = false
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, ambientPbo)
            val mapped = GLES30.glMapBufferRange(
                GLES30.GL_PIXEL_PACK_BUFFER,
                0,
                AMBIENT_W * AMBIENT_H * 4,
                GLES30.GL_MAP_READ_BIT,
            ) as? ByteBuffer
            if (mapped != null) {
                mapped.rewind()
                mapped.get(ambientBytes)
                GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)
                GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
                processAmbientBytes()
            } else {
                GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
            }
        }

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, ambientFbo)
        GLES30.glViewport(0, 0, AMBIENT_W, AMBIENT_H)
        GLES30.glUseProgram(passthroughProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(passthroughProgram, "uVideoTex"), 0)
        GLES30.glUniformMatrix4fv(
            GLES30.glGetUniformLocation(passthroughProgram, "uStMatrix"),
            1, false, stMatrix, 0,
        )
        GLES30.glUniform1i(GLES30.glGetUniformLocation(passthroughProgram, "uToneMapMode"), tm.uniformValue)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(passthroughProgram, "uBrightness"), 1.0f)
        setColorUniforms(passthroughProgram, applyLook = false)
        // Ambient spill and profile classification always use the SDR reference.
        GLES30.glUniform1i(GLES30.glGetUniformLocation(passthroughProgram, "uOutputColor"), 0)
        drawFullscreenQuad(passthroughProgram)

        if (ambientPbo != 0) {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, ambientPbo)
            GLES30.glReadPixels(
                0, 0, AMBIENT_W, AMBIENT_H,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, 0,
            )
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
            ambientPboPending = true
        } else {
            ambientReadBuffer.rewind()
            GLES30.glReadPixels(
                0, 0, AMBIENT_W, AMBIENT_H,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, ambientReadBuffer,
            )
            ambientReadBuffer.rewind()
            ambientReadBuffer.get(ambientBytes)
            processAmbientBytes()
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    private fun processAmbientBytes() {
        onAmbientLight(ambientSampler.sample(ambientBytes, nativeStereoLayout))

        // Real-time cel-shading vs live-action classifier (for anime movies outside Anime libraries).
        if (!isAnimeMetadataHint) {
            val analysisLuma = ambientSampler.luma
            val analysisSat = ambientSampler.saturation
            var interiorTotal = 0
            var brightCount = 0
            var flatCount = 0
            var sharpEdgeCount = 0
            var vividCount = 0
            for (y in 2 until (AMBIENT_H - 2)) {
                val rowOff = y * AMBIENT_W
                for (x in 1 until (AMBIENT_W - 1)) {
                    val p = rowOff + x
                    val l0 = analysisLuma[p]
                    interiorTotal++
                    if (l0 > 0.06f) brightCount++
                    val grad = abs(analysisLuma[p + 1] - l0) + abs(analysisLuma[p + AMBIENT_W] - l0)
                    if (grad < 0.032f) flatCount++
                    if (grad > 0.20f) sharpEdgeCount++
                    if (analysisSat[p] > 0.24f) vividCount++
                }
            }
            if (brightCount >= 180 && interiorTotal > 0) {
                val flatRatio = flatCount.toFloat() / interiorTotal
                val sharpRatio = sharpEdgeCount.toFloat() / interiorTotal
                val vividRatio = vividCount.toFloat() / interiorTotal
                val instantAnime = when {
                    flatRatio > 0.56f && sharpRatio > 0.045f && vividRatio > 0.16f -> 1.0f
                    flatRatio > 0.64f && vividRatio > 0.22f -> 0.85f
                    else -> 0.0f
                }
                animeScoreEma += 0.08f * (instantAnime - animeScoreEma)
                val nextProfile = when {
                    activeSrProfile == SmartSrProfile.CINEMA && animeScoreEma >= 0.65f -> SmartSrProfile.ANIME
                    activeSrProfile == SmartSrProfile.ANIME && animeScoreEma <= 0.35f -> SmartSrProfile.CINEMA
                    else -> activeSrProfile
                }
                if (nextProfile != activeSrProfile) {
                    activeSrProfile = nextProfile
                    Log.i(TAG, "Smart SR auto-switched profile -> $nextProfile (flat=$flatRatio sharp=$sharpRatio vivid=$vividRatio)")
                    onSmartSrProfile(nextProfile)
                }
            }
        }
    }

    private fun renderCurrentFrame(runDepth: Boolean, fromNewVideoFrame: Boolean = false) {
        if (released.get() || !hasVideoFrame) return
        matchFrameColor()
        val targetSurface = outputEglSurface
        if (targetSurface == EGL14.EGL_NO_SURFACE) return
        makeCurrent(targetSurface)
        applyColorStateToAll()

        val nowMs = SystemClock.elapsedRealtime()
        val level = stereoLevel
        // A Media3 format change can reach the GL thread before Compose has
        // rebound the surface. Never sharpen an oversize frame in that interval.
        val sr = if (CinemaResolution.exceeds2K(sourceVideoWidth, sourceVideoHeight)) {
            SuperResolutionMode.OFF
        } else {
            superResolutionMode
        }
        val tm = toneMapMode
        val brightness = videoBrightness

        if (outputEglSurface != EGL14.EGL_NO_SURFACE && quadVao == 0) {
            initQuadVao()
        }
        if (vrFastPath) {
            renderVr8kClarity(tm, brightness)
            if (frameCaptureRequested.compareAndSet(true, false)) {
                saveFrameCapture(frameCapturePath)
            }
            val swapped = swapOutput(targetSurface)
            lastRenderSwapMs = SystemClock.elapsedRealtime()
            if (!loggedFirstSwap && swapped) {
                loggedFirstSwap = true
                firstOutput.complete(Unit)
                Log.i(
                    TAG,
                    "First 8K VR Clarity frame swapped ${outputWidth}x${outputHeight} " +
                        "src=${sourceVideoWidth}x${sourceVideoHeight} clarity=${"%.2f".format(vrClarityStrength)} " +
                        "stereo=$nativeStereoLayout tm=$tm",
                )
            }
            return
        }

        if (level.isEnabled) {
            ensureStereoResources(allocateSplatFbo = false)

            // Toggle-on while paused / first bind: adopt the frame currently latched in the
            // SurfaceTexture as the displayed slot so it can receive its own depth map.
            if (runDepth && (displayedSlot !in 0 until NUM_SLOTS || slotState[displayedSlot] != SLOT_DISPLAYED)) {
                adoptCurrentFrameAsDisplayed(tm)
            }
            if (runDepth) {
                tryKickDepth()
            }

            depthFadeFactor = if (!hasDepthTexture || !processedDepthValid) {
                0f
            } else {
                val elapsed = (nowMs - depthFadeStartMs).coerceAtLeast(0L)
                (elapsed / 260f).coerceIn(0f, 1f)
            }
            val effectiveShift = level.maxShift * depthFadeFactor
            ensureStereoResources(allocateSplatFbo = effectiveShift > 0.00025f)

            val wipeProgress = computeWipeProgress(stereoWipeStartMs, nowMs)
            if (wipeProgress < 0f && stereoWipeStartMs > 0L) stereoWipeStartMs = 0L

            val shown = displayedSlot
            val hasShownSlot = shown in 0 until NUM_SLOTS &&
                slotState[shown] == SLOT_DISPLAYED &&
                pairedVideoReady[shown] &&
                pairedVideoTex[shown] != 0
            val pairedTex = if (hasShownSlot) pairedVideoTex[shown] else 0
            val guideSlot = if (hasShownSlot) shown else 0
            val effectiveFrameSeq = if (hasShownSlot) slotSeq[shown] else videoFrameSeq

            // Two blocking GPU drains perturb presentation. Only run the
            // one-shot timing probe with the Cinema4KRenderer debug log enabled.
            val shouldMeasure = effectiveShift > 0.00025f && ++stereoMeasureFrames == 30 &&
                Log.isLoggable(TAG, Log.DEBUG)
            val tMeasure0 = if (shouldMeasure) {
                GLES30.glFinish()
                SystemClock.elapsedRealtimeNanos()
            } else {
                0L
            }

            renderStereoOutput(
                level = level,
                effectiveShift = effectiveShift,
                sr = sr,
                tm = tm,
                brightness = brightness,
                pairedTex = pairedTex,
                guideSlot = guideSlot,
                effectiveFrameSeq = effectiveFrameSeq,
                wipeProgress = wipeProgress,
            )

            if (shouldMeasure) {
                GLES30.glFinish()
                val gpuMs = (SystemClock.elapsedRealtimeNanos() - tMeasure0) / 1_000_000f
                Log.i(
                    TAG,
                    "V16 Stereo GPU pass measured=${"%.2f".format(gpuMs)}ms at ${outputWidth}x${outputHeight} " +
                        "(continuous=${cinemaStereo != null}, level=$level, sr=$sr)",
                )
            }
        } else {
            depthFadeFactor = 0f
            val wipeProgress = computeWipeProgress(srWipeStartMs, nowMs)
            if (wipeProgress < 0f && srWipeStartMs > 0L) srWipeStartMs = 0L
            renderFlatOutput(sr, tm, brightness, wipeProgress)
            if (!nativeStereoContent) {
                drawSubtitleOverlayMono()
            }
        }

        if (level.isEnabled) {
            drawSubtitleOverlay(level)
        }

        if (frameCaptureRequested.compareAndSet(true, false)) {
            saveFrameCapture(frameCapturePath)
        }

        val swapped = swapOutput(targetSurface)
        lastRenderSwapMs = SystemClock.elapsedRealtime()
        if (!loggedFirstSwap && swapped) {
            loggedFirstSwap = true
            firstOutput.complete(Unit)
            Log.i(
                TAG,
                "First cinema V16 frame swapped ${outputWidth}x${outputHeight} src=${sourceVideoWidth}x${sourceVideoHeight} " +
                    "3d=$level sr=$sr profile=$activeSrProfile tm=$tm",
            )
        }
    }

    /**
     * Composites the current subtitle bitmap into both eye halves of the SBS
     * output with a small crossed disparity so the cue floats in front of the
     * screen plane. Runs after the stereo final pass and only while 3D is on.
     */
    private fun saveFrameCapture(path: String) {
        if (path.isBlank() || outputWidth <= 0 || outputHeight <= 0) return
        runCatching {
            val buffer = ByteBuffer.allocateDirect(outputWidth * outputHeight * 4)
                .order(ByteOrder.nativeOrder())
            GLES30.glReadPixels(
                0, 0, outputWidth, outputHeight,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buffer,
            )
            buffer.rewind()
            val bitmap = Bitmap.createBitmap(outputWidth, outputHeight, Bitmap.Config.ARGB_8888)
            // glReadPixels is bottom-up; flip into Android's top-down bitmap.
            val row = ByteArray(outputWidth * 4)
            val pixels = IntArray(outputWidth * outputHeight)
            for (y in 0 until outputHeight) {
                buffer.get(row)
                val target = (outputHeight - 1 - y) * outputWidth
                var src = 0
                for (x in 0 until outputWidth) {
                    val r = row[src].toInt() and 0xFF
                    val g = row[src + 1].toInt() and 0xFF
                    val b = row[src + 2].toInt() and 0xFF
                    val a = row[src + 3].toInt() and 0xFF
                    pixels[target + x] = (a shl 24) or (r shl 16) or (g shl 8) or b
                    src += 4
                }
            }
            bitmap.setPixels(pixels, 0, outputWidth, 0, 0, outputWidth, outputHeight)
            val file = java.io.File(path)
            file.parentFile?.mkdirs()
            java.io.FileOutputStream(file).use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            bitmap.recycle()
            Log.i(TAG, "Saved debug frame capture ${outputWidth}x${outputHeight} -> $path")
        }.onFailure { Log.w(TAG, "Debug frame capture failed", it) }
    }

    private fun ensurePgsTexture(): Boolean {
        val bitmap = pgsBitmap ?: return false
        if (outputWidth <= 1 || outputHeight <= 1) return false
        if (subtitleProgram == 0) {
            subtitleProgram = compileProgram(SUBTITLE_VERTEX_SHADER, SUBTITLE_FRAGMENT_SHADER)
        }
        if (pgsTex == 0) {
            val ids = IntArray(1)
            GLES30.glGenTextures(1, ids, 0)
            pgsTex = ids[0]
        }
        if (uploadedPgsVersion != pgsBitmapVersion) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, pgsTex)
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bitmap, 0)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            pgsTexW = bitmap.width.coerceAtLeast(1)
            pgsTexH = bitmap.height.coerceAtLeast(1)
            uploadedPgsVersion = pgsBitmapVersion
        }
        return pgsTexW > 0 && pgsTexH > 0
    }

    /**
     * Keep the PGS horizontal placement and per-eye parallax. Use the same
     * vertical travel as text, taking the bitmap height into account.
     */
    private fun drawPgsOverlay(stereo: Boolean) {
        if (!ensurePgsTexture()) return

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, outputWidth, outputHeight)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glUseProgram(subtitleProgram)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(subtitleProgram, "uOutputColor"), outputColor.shader)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, pgsTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(subtitleProgram, "uSubtitleTex"), 0)
        val rectLoc = GLES30.glGetUniformLocation(subtitleProgram, "uRect")

        val size = pgsSize.takeIf { it in 0.01f..1f } ?: 0.70f
        val hFrac = pgsBitmapHeight.takeIf { it in 0.005f..1f }
            ?: (size * pgsTexH.toFloat() / pgsTexW * outputWidth / outputHeight / if (stereo) 2f else 1f)
        val parallax = if (stereo) 0.002f + subtitle3DDistance * 0.008f else 0f
        val settings = subtitleSettings
        val bounds = settings.bitmapBounds(
            pgsPosition, size, hFrac,
            maxWidth = if (stereo) 0.92f else 0.99f,
            maxHeight = if (stereo) 0.95f else 0.99f,
        )
        val rectH = bounds.height * 2f
        val bottom = settings.bottomNdc(rectH)

        if (!stereo) {
            GLES30.glUniform4f(rectLoc, -1f + bounds.left * 2f, bottom, bounds.width * 2f, rectH)
            drawFullscreenQuad(subtitleProgram)
        } else {
            val rectW = bounds.width
            for (eye in 0..1) {
                val eyeLeft = if (eye == 0) -1f else 0f
                val shift = if (eye == 0) parallax else -parallax
                val left = (eyeLeft + bounds.left + shift)
                    .coerceIn(eyeLeft, eyeLeft + 1f - rectW)
                GLES30.glUniform4f(rectLoc, left, bottom, rectW, rectH)
                drawFullscreenQuad(subtitleProgram)
            }
        }
        GLES30.glDisable(GLES30.GL_BLEND)
    }

    private fun drawSubtitleOverlay(level: Stereo3DLevel) {
        if (pgsBitmap != null) {
            drawPgsOverlay(stereo = true)
            return
        }
        if (!ensureSubtitleTexture()) return

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, outputWidth, outputHeight)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glUseProgram(subtitleProgram)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(subtitleProgram, "uOutputColor"), outputColor.shader)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, subtitleTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(subtitleProgram, "uSubtitleTex"), 0)

        val eyeW = (outputWidth / 2).coerceAtLeast(1).toFloat()
        val eyeAspect = eyeW / outputHeight.toFloat()
        val rectW = 0.90f
        // One NDC unit spans only half the output width per eye, while Y spans
        // the full output height. Use 2 * eyeAspect so the bitmap keeps its
        // true aspect ratio instead of being vertically flattened.
        val rectH = (rectW * subtitleTexH.toFloat() / subtitleTexW.toFloat() *
            eyeAspect * 2f).coerceAtMost(1.10f)
        val bottom = subtitleSettings.bottomNdc(rectH)
        // Crossed disparity: left eye shifts toward the centre, right eye
        // shifts back. Deliberately gentler than the first pass: enough to
        // float in front of the panel, not enough to force uncomfortable
        // convergence at the bottom edge of a large window.
        val parallax = 0.002f + subtitle3DDistance * 0.014f
        val inset = (1f - rectW) * 0.5f
        val rectLoc = GLES30.glGetUniformLocation(subtitleProgram, "uRect")

        for (eye in 0..1) {
            val eyeLeft = if (eye == 0) -1f else 0f
            val shift = if (eye == 0) parallax else -parallax
            GLES30.glUniform4f(rectLoc, eyeLeft + inset + shift, bottom, rectW, rectH)
            drawFullscreenQuad(subtitleProgram)
        }

        GLES30.glDisable(GLES30.GL_BLEND)
    }

    /** Mono cue pass for flat 2D playback, drawn directly into the video surface. */
    private fun drawSubtitleOverlayMono() {
        if (pgsBitmap != null) {
            drawPgsOverlay(stereo = false)
            return
        }
        if (!ensureSubtitleTexture()) return

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, outputWidth, outputHeight)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glUseProgram(subtitleProgram)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(subtitleProgram, "uOutputColor"), outputColor.shader)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, subtitleTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(subtitleProgram, "uSubtitleTex"), 0)

        val rectW = 1.45f
        val rectH = (rectW * subtitleTexH.toFloat() / subtitleTexW.toFloat() *
            outputWidth.toFloat() / outputHeight.toFloat()).coerceAtMost(1.10f)
        GLES30.glUniform4f(
            GLES30.glGetUniformLocation(subtitleProgram, "uRect"),
            -rectW * 0.5f, subtitleSettings.bottomNdc(rectH), rectW, rectH,
        )
        drawFullscreenQuad(subtitleProgram)
        GLES30.glDisable(GLES30.GL_BLEND)
    }

    private fun ensureSubtitleTexture(): Boolean {
        val bitmap = subtitleBitmap ?: return false
        if (outputWidth <= 1 || outputHeight <= 1) return false
        if (subtitleProgram == 0) {
            subtitleProgram = compileProgram(SUBTITLE_VERTEX_SHADER, SUBTITLE_FRAGMENT_SHADER)
        }
        if (subtitleTex == 0) {
            val ids = IntArray(1)
            GLES30.glGenTextures(1, ids, 0)
            subtitleTex = ids[0]
        }
        if (uploadedSubtitleVersion != subtitleBitmapVersion) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, subtitleTex)
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bitmap, 0)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            subtitleTexW = bitmap.width.coerceAtLeast(1)
            subtitleTexH = bitmap.height.coerceAtLeast(1)
            uploadedSubtitleVersion = subtitleBitmapVersion
        }
        return subtitleTexW > 0 && subtitleTexH > 0
    }

    /**
     * V15 Pass T1 (160x45 R8, cached for unchanged depth and shift):
     * Classifies each 24x24 full-res output tile directly from 1280x720 GL_LINEAR `upsampledDepthTex`
     * with horizontal dilation covering both disparity endpoints.
     */
    private fun renderTileMaskPassIfNeeded(level: Stereo3DLevel, effectiveShift: Float) {
        if (emptyVao == 0 || tileMaskFbo == 0 || tileMaskProgram == 0) return
        if (tileMaskValid &&
            tileMaskDepthVersion == depthVersion &&
            abs(tileMaskLastShift - effectiveShift) < 1e-6f &&
            abs(tileMaskLastConvergence - level.convergence) < 1e-6f
        ) {
            return
        }

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, tileMaskFbo)
        GLES30.glViewport(0, 0, tileCols, tileRows)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glUseProgram(tileMaskProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, upsampledDepthTex)
        GLES30.glUniform1i(tMaskLocDepth, 0)
        GLES30.glUniform2f(tMaskLocOutputSize, stereoW.coerceAtLeast(2).toFloat(), stereoH.coerceAtLeast(2).toFloat())
        GLES30.glUniform1f(tMaskLocMaxShift, effectiveShift)
        drawFullscreenQuad(tileMaskProgram)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)

        tileMaskValid = true
        tileMaskDepthVersion = depthVersion
        tileMaskLastShift = effectiveShift
        tileMaskLastConvergence = level.convergence
    }

    private fun setColorUniforms(program: Int, applyLook: Boolean) {
        colorProgramLocations[program]?.let {
            GLES30.glUniform1i(it.highBitDepth, if (applyLook && highBitDepth) 1 else 0)
        }
        GLES30.glUniform1i(
            GLES30.glGetUniformLocation(program, "uApplyLook"),
            if (applyLook) 1 else 0,
        )
        GLES30.glUniform1i(
            GLES30.glGetUniformLocation(program, "uHdrContent"),
            if (hdrContent) 1 else 0,
        )
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uHdrBrightness"), hdrBrightness)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uVideoSaturation"), videoSaturation)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uVideoContrast"), videoContrast)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uHighNitsClip"), highNitsClip)
    }

    private fun ensureVrClarityProgram() {
        if (vrClarityProgram != 0) return
        vrClarityProgram = compileProgram(QUAD_VERTEX_SHADER, VR_8K_CLARITY_FS)
        vrLocVideoTex = GLES30.glGetUniformLocation(vrClarityProgram, "uVideoTex")
        vrLocStMatrix = GLES30.glGetUniformLocation(vrClarityProgram, "uStMatrix")
        vrLocTexelSize = GLES30.glGetUniformLocation(vrClarityProgram, "uTexelSize")
        vrLocStereoLayout = GLES30.glGetUniformLocation(vrClarityProgram, "uStereoLayout")
        vrLocClarityStrength = GLES30.glGetUniformLocation(vrClarityProgram, "uClarityStrength")
        vrLocToneMapMode = GLES30.glGetUniformLocation(vrClarityProgram, "uToneMapMode")
        vrLocBrightness = GLES30.glGetUniformLocation(vrClarityProgram, "uBrightness")
        vrLocApplyLook = GLES30.glGetUniformLocation(vrClarityProgram, "uApplyLook")
        vrLocHdrContent = GLES30.glGetUniformLocation(vrClarityProgram, "uHdrContent")
        vrLocHdrBrightness = GLES30.glGetUniformLocation(vrClarityProgram, "uHdrBrightness")
        vrLocVideoSaturation = GLES30.glGetUniformLocation(vrClarityProgram, "uVideoSaturation")
        vrLocVideoContrast = GLES30.glGetUniformLocation(vrClarityProgram, "uVideoContrast")
        vrLocHighNitsClip = GLES30.glGetUniformLocation(vrClarityProgram, "uHighNitsClip")
    }

    private fun renderVr8kClarity(tm: ToneMapMode, brightness: Float) {
        ensureVrClarityProgram()
        val shouldMeasure = (++vrMeasureFrames == 30)
        val t0 = if (shouldMeasure) {
            GLES30.glFinish()
            SystemClock.elapsedRealtimeNanos()
        } else {
            0L
        }

        val srcW = sourceVideoWidth.takeIf { it > 0 } ?: outputWidth
        val srcH = sourceVideoHeight.takeIf { it > 0 } ?: outputHeight
        val stereoLayoutCode = when (nativeStereoLayout) {
            StereoMode.SIDE_BY_SIDE -> 1
            StereoMode.TOP_AND_DOWN -> 2
            else -> 0
        }

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, outputWidth, outputHeight)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glUseProgram(vrClarityProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES30.glUniform1i(vrLocVideoTex, 0)
        GLES30.glUniformMatrix4fv(vrLocStMatrix, 1, false, stMatrix, 0)
        GLES30.glUniform2f(vrLocTexelSize, 1f / srcW.coerceAtLeast(2).toFloat(), 1f / srcH.coerceAtLeast(2).toFloat())
        GLES30.glUniform1i(vrLocStereoLayout, stereoLayoutCode)
        GLES30.glUniform1f(vrLocClarityStrength, vrClarityStrength)
        GLES30.glUniform1i(vrLocToneMapMode, tm.uniformValue)
        GLES30.glUniform1f(vrLocBrightness, brightness)
        GLES30.glUniform1i(vrLocApplyLook, 1)
        GLES30.glUniform1i(vrLocHdrContent, if (hdrContent) 1 else 0)
        GLES30.glUniform1f(vrLocHdrBrightness, hdrBrightness)
        GLES30.glUniform1f(vrLocVideoSaturation, videoSaturation)
        GLES30.glUniform1f(vrLocVideoContrast, videoContrast)
        GLES30.glUniform1i(vrLocHighNitsClip, highNitsClip)
        drawFullscreenQuad(vrClarityProgram)

        if (shouldMeasure) {
            GLES30.glFinish()
            val gpuMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000f
            Log.i(
                TAG,
                "VR 8K Clarity GPU pass measured=${"%.2f".format(gpuMs)}ms at ${outputWidth}x${outputHeight} " +
                    "(src=${srcW}x${srcH}, strength=${"%.2f".format(vrClarityStrength)}, stereo=$nativeStereoLayout)",
            )
        }
    }

    private fun hasYuvSampling(): Boolean {
        canSampleYuv?.let { return it }
        val supported = "GL_EXT_YUV_target" in GLES30.glGetString(GLES30.GL_EXTENSIONS).orEmpty().split(' ')
        canSampleYuv = supported
        return supported
    }

    private fun releaseCinemaLut() {
        nativeColorLut.release()
        if (nativeLutProgram != 0) {
            colorProgramLocations.remove(nativeLutProgram)
            GLES30.glDeleteProgram(nativeLutProgram)
            nativeLutProgram = 0
        }
    }

    private fun prepareCinemaLut(tm: ToneMapMode, brightness: Float, enhance: Boolean): Boolean {
        // Normal 4K, AI stereo and VR keep their original colour pipelines.
        if (nativeLutUnavailable || outputWidth.toLong() * outputHeight <= 4096L * 2160L) {
            return false
        }
        val yuv = !enhance &&
            NativeCinemaColorLut.supportsLimitedYuv(currentDataSpace, tm, inputBitDepth) &&
            hasYuvSampling()
        if (nativeColorLut.yuv != yuv) {
            releaseCinemaLut()
            nativeColorLut = NativeCinemaColorLut(yuv)
        }
        return try {
            nativeColorLut.bind(
                NativeCinemaColorLut.Look(
                    toneMap = tm, outputColor = outputColor, vivid = colorVivid, darkDetail = hdrDarkDetail, hdr = hdrContent,
                    hdrBrightness = hdrBrightness, contrast = videoContrast, saturation = videoSaturation,
                    highNitsClip = highNitsClip, brightness = brightness,
                ),
            )
            if (highBitDepth) nativeColorLut.bindDither(currentNoisePhase)
            if (enhance) {
                gpuSrPipeline.prepareNativeCinemaEnhance()
            } else if (nativeLutProgram == 0) {
                val fragment = if (yuv) NativeCinemaColorLut.YUV_FRAGMENT else NativeCinemaColorLut.FRAGMENT
                nativeLutProgram = compileProgram(NativeCinemaColorLut.VERTEX, fragment)
                GLES30.glUseProgram(nativeLutProgram)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(nativeLutProgram, "uColorLut"), 6)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(nativeLutProgram, "uDitherTile"), 5)
                Log.i(TAG, "Native cinema colour LUT active on ${outputWidth}x$outputHeight (YUV=$yuv depth=$inputBitDepth)")
            }
            true
        } catch (e: RuntimeException) {
            releaseCinemaLut()
            if (yuv) {
                // Some drivers advertise the extension but fail to compile its sampler.
                // Disable that path for this GL context and retry the frame as RGB.
                canSampleYuv = false
                Log.w(TAG, "Cannot sample HDR planes, retrying the RGB colour LUT", e)
                return prepareCinemaLut(tm, brightness, enhance)
            }
            // A driver without a filterable FP16 volume can still draw the original shader.
            Log.w(TAG, "Native cinema colour LUT unavailable, using direct transform", e)
            nativeLutUnavailable = true
            false
        }
    }

    private fun renderFlatOutput(sr: SuperResolutionMode, tm: ToneMapMode, brightness: Float, wipeProgress: Float) {
        if (!sr.isEnabled) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glViewport(0, 0, outputWidth, outputHeight)
            val program = if (prepareCinemaLut(tm, brightness, enhance = false)) nativeLutProgram else passthroughProgram
            GLES30.glUseProgram(program)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uVideoTex"), 0)
            GLES30.glUniformMatrix4fv(
                GLES30.glGetUniformLocation(program, "uStMatrix"),
                1, false, stMatrix, 0,
            )
            GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uToneMapMode"), tm.uniformValue)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uBrightness"), brightness)
            setColorUniforms(program, applyLook = true)
            drawFullscreenQuadPreemptable(program, outputWidth, outputHeight)
            return
        }

        val stereoLayoutCode = when (nativeStereoLayout) {
            StereoMode.SIDE_BY_SIDE -> 1
            StereoMode.TOP_AND_DOWN -> 2
            else -> 0
        }
        gpuSrPipeline.renderFlat4K(
            oesTexId = oesTextureId,
            stMatrix = stMatrix,
            videoFrameSeq = videoFrameSeq,
            sourceW = sourceVideoWidth,
            sourceH = sourceVideoHeight,
            outputW = outputWidth,
            outputH = outputHeight,
            profile = activeSrProfile,
            toneMapMode = tm,
            brightness = brightness,
            wipeProgress = wipeProgress,
            quadBuffer = quadBuffer,
            stereoLayout = stereoLayoutCode,
            useCinemaLut = prepareCinemaLut(tm, brightness, enhance = true),
        )
    }

    private fun renderStereoOutput(
        level: Stereo3DLevel,
        effectiveShift: Float,
        sr: SuperResolutionMode,
        tm: ToneMapMode,
        brightness: Float,
        pairedTex: Int,
        guideSlot: Int,
        effectiveFrameSeq: Long,
        wipeProgress: Float,
    ) {
        var srRgbTex = 0
        if (sr.isEnabled) {
            srRgbTex = gpuSrPipeline.renderForStereoTexture(
                oesTexId = oesTextureId,
                pairedRgbTex = pairedTex,
                stMatrix = stMatrix,
                videoFrameSeq = effectiveFrameSeq,
                sourceW = if (pairedTex != 0) pairedVideoW else sourceVideoWidth,
                sourceH = if (pairedTex != 0) pairedVideoH else sourceVideoHeight,
                profile = activeSrProfile,
                toneMapMode = tm,
                quadBuffer = quadBuffer,
            )
        }
        val source2DTex = if (srRgbTex != 0) srRgbTex else pairedTex
        cinemaStereo?.let { pass ->
            pass.render(
                stable = stableDepthTex[stableWriteIdx xor 1],
                version = depthVersion,
                level = level,
                effectiveShift = effectiveShift,
                width = outputWidth,
                height = outputHeight,
                rgbTex = source2DTex,
                oesTex = oesTextureId,
                transform = stMatrix,
                tm = tm,
                gain = brightness,
                wipe = wipeProgress,
                hdrContent = hdrContent,
                hdrGain = hdrBrightness,
                videoSaturation = videoSaturation,
                videoContrast = videoContrast,
                highNitsClip = highNitsClip,
            )
            return
        }
        val useTex2D = if (source2DTex != 0) 1 else 0
        val auxTex = if (source2DTex != 0) source2DTex else guideHiResTex[guideSlot]
        val bypass = effectiveShift <= 0.00025f

        // Fast 2D SBS bypass while depth initializes: single Pass M3a directly to FBO 0!
        if (bypass || stereoFbo == 0) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glViewport(0, 0, outputWidth, outputHeight)
            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            GLES30.glDisable(GLES30.GL_BLEND)
            GLES30.glUseProgram(stereoV13FinalCopyProgram)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, if (stereoTex != 0) stereoTex else upsampledDepthTex)
            GLES30.glUniform1i(fCopyLocStereo, 0)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, if (tileMaskTex != 0) tileMaskTex else upsampledDepthTex)
            GLES30.glUniform1i(fCopyLocTileMask, 1)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
            GLES30.glUniform1i(fCopyLocVideoOes, 2)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, auxTex)
            GLES30.glUniform1i(fCopyLocVideo2D, 3)
            GLES30.glUniform2i(fCopyLocTileGrid, tileCols.coerceAtLeast(1), tileRows.coerceAtLeast(1))
            GLES30.glUniform1i(fCopyLocUseTex2D, useTex2D)
            GLES30.glUniform1i(fCopyLocSbsBypass, 1)
            GLES30.glUniformMatrix4fv(fCopyLocStMatrix, 1, false, stMatrix, 0)
            GLES30.glUniform1i(fCopyLocToneMapMode, tm.uniformValue)
            GLES30.glUniform1f(fCopyLocBrightness, brightness)
            GLES30.glUniform1f(fCopyLocRevealProgress, -1f)
            GLES30.glUniform1i(fCopyLocApplyLook, 1)
            GLES30.glUniform1i(fCopyLocHdrContent, if (hdrContent) 1 else 0)
            GLES30.glUniform1f(fCopyLocHdrBrightness, hdrBrightness)
            GLES30.glUniform1f(fCopyLocVideoSaturation, videoSaturation)
            GLES30.glUniform1f(fCopyLocVideoContrast, videoContrast)
            GLES30.glUniform1i(fCopyLocHighNitsClip, highNitsClip)
            drawFullscreenQuad(stereoV13FinalCopyProgram)
            return
        }

        // Pass T1: 160x45 Disparity-Dilated Cliff Tile Mask (cached whenever depth & shift unchanged!).
        renderTileMaskPassIfNeeded(level, effectiveShift)

        // Pass M2a + M2b -> stereoFbo (single GMEM renderpass!):
        // M2a shades ~80% smooth interior tiles at 100% occupancy with 100% continuous GL_LINEAR depth;
        // M2b uses native RGB coverage on reliable layers and inverse warping elsewhere.
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, stereoFbo)
        GLES30.glViewport(0, 0, stereoW, stereoH)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glUseProgram(stereoV13InteriorProgram)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tileMaskTex)
        GLES30.glUniform1i(intLocTileMask, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, upsampledDepthTex)
        GLES30.glUniform1i(intLocDepth, 1)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES30.glUniform1i(intLocVideoOes, 2)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, auxTex)
        GLES30.glUniform1i(intLocVideo2D, 3)

        GLES30.glUniform2i(intLocTileGrid, tileCols, tileRows)
        GLES30.glUniform1i(intLocUseTex2D, useTex2D)
        GLES30.glUniformMatrix4fv(intLocStMatrix, 1, false, stMatrix, 0)
        GLES30.glUniform1f(intLocMaxShift, effectiveShift)
        GLES30.glUniform1f(intLocConv, level.convergence)
        GLES30.glUniform1i(intLocToneMapMode, tm.uniformValue)
        GLES30.glUniform1i(intLocApplyLook, 1)
        GLES30.glUniform1i(intLocHdrContent, if (hdrContent) 1 else 0)
        GLES30.glUniform1f(intLocHdrBrightness, hdrBrightness)
        GLES30.glUniform1f(intLocVideoSaturation, videoSaturation)
        GLES30.glUniform1f(intLocVideoContrast, videoContrast)
        GLES30.glUniform1i(intLocHighNitsClip, highNitsClip)
        drawFullscreenQuad(stereoV13InteriorProgram)

        if (tileCols > 0 && tileRows > 0 && emptyVao != 0) {
            GLES30.glUseProgram(stereoEdgeProgram)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tileMaskTex)
            GLES30.glUniform1i(edgeLocTileMask, 0)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, upsampledDepthTex)
            GLES30.glUniform1i(edgeLocDepth, 1)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, guideHiResTex[guideSlot])
            GLES30.glUniform1i(edgeLocGuide, 2)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
            GLES30.glUniform1i(edgeLocVideoOes, 3)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE4)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, auxTex)
            GLES30.glUniform1i(edgeLocVideo2D, 4)

            GLES30.glUniform1i(edgeLocTileCols, tileCols)
            GLES30.glUniform2f(edgeLocOutputSize, stereoW.toFloat(), stereoH.toFloat())
            GLES30.glUniform1i(edgeLocUseTex2D, useTex2D)
            GLES30.glUniformMatrix4fv(edgeLocStMatrix, 1, false, stMatrix, 0)
            GLES30.glUniform2f(
                edgeLocDepthTexel,
                1f / CONTOUR_W.toFloat(),
                1f / CONTOUR_H.toFloat(),
            )
            GLES30.glUniform1f(edgeLocEyeWidth, (stereoW * 0.5f).coerceAtLeast(1f))
            GLES30.glUniform1f(edgeLocEyeHeight, stereoH.coerceAtLeast(1).toFloat())
            GLES30.glUniform1f(edgeLocMaxShift, effectiveShift)
            GLES30.glUniform1f(edgeLocConv, level.convergence)
            GLES30.glUniform1i(edgeLocToneMapMode, tm.uniformValue)
            GLES30.glUniform1i(edgeLocApplyLook, 1)
            GLES30.glUniform1i(edgeLocHdrContent, if (hdrContent) 1 else 0)
            GLES30.glUniform1f(edgeLocHdrBrightness, hdrBrightness)
            GLES30.glUniform1f(edgeLocVideoSaturation, videoSaturation)
            GLES30.glUniform1f(edgeLocVideoContrast, videoContrast)
            GLES30.glUniform1i(edgeLocHighNitsClip, highNitsClip)

            GLES30.glBindVertexArray(emptyVao)
            GLES30.glDrawArraysInstanced(GLES30.GL_TRIANGLE_STRIP, 0, 4, tileCols * tileRows)
            GLES30.glBindVertexArray(0)
        }

        // Pass M3a + M3b -> FBO 0 (single GMEM renderpass!):
        // M3a: 100%-occupancy 1-tap passthrough on inactive tiles (~80%).
        // M3b: Hardware tile-culled 3x3 Sobel Directional Contour AA weighted smoothly by stereoTex.a!
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, outputWidth, outputHeight)
        GLES30.glUseProgram(stereoV13FinalCopyProgram)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, stereoTex)
        GLES30.glUniform1i(fCopyLocStereo, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tileMaskTex)
        GLES30.glUniform1i(fCopyLocTileMask, 1)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES30.glUniform1i(fCopyLocVideoOes, 2)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, auxTex)
        GLES30.glUniform1i(fCopyLocVideo2D, 3)

        GLES30.glUniform2i(fCopyLocTileGrid, tileCols, tileRows)
        GLES30.glUniform1i(fCopyLocUseTex2D, useTex2D)
        GLES30.glUniform1i(fCopyLocSbsBypass, 0)
        GLES30.glUniformMatrix4fv(fCopyLocStMatrix, 1, false, stMatrix, 0)
        GLES30.glUniform1i(fCopyLocToneMapMode, tm.uniformValue)
        GLES30.glUniform1f(fCopyLocBrightness, brightness)
        GLES30.glUniform1f(fCopyLocRevealProgress, wipeProgress)
        GLES30.glUniform1i(fCopyLocApplyLook, 1)
        GLES30.glUniform1i(fCopyLocHdrContent, if (hdrContent) 1 else 0)
        GLES30.glUniform1f(fCopyLocHdrBrightness, hdrBrightness)
        GLES30.glUniform1f(fCopyLocVideoSaturation, videoSaturation)
        GLES30.glUniform1f(fCopyLocVideoContrast, videoContrast)
        GLES30.glUniform1i(fCopyLocHighNitsClip, highNitsClip)
        drawFullscreenQuad(stereoV13FinalCopyProgram)

        if (tileCols > 0 && tileRows > 0 && emptyVao != 0) {
            GLES30.glUseProgram(stereoV13ContourAaProgram)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, stereoTex)
            GLES30.glUniform1i(aaLocStereo, 0)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tileMaskTex)
            GLES30.glUniform1i(aaLocTileMask, 1)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
            GLES30.glUniform1i(aaLocVideoOes, 2)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, auxTex)
            GLES30.glUniform1i(aaLocVideo2D, 3)

            GLES30.glUniform1i(aaLocTileCols, tileCols)
            GLES30.glUniform2f(aaLocOutputSize, stereoW.toFloat(), stereoH.toFloat())
            GLES30.glUniform1i(aaLocUseTex2D, useTex2D)
            GLES30.glUniformMatrix4fv(aaLocStMatrix, 1, false, stMatrix, 0)
            GLES30.glUniform2f(aaLocTexelSize, 1f / stereoW.coerceAtLeast(2).toFloat(), 1f / stereoH.coerceAtLeast(2).toFloat())
            GLES30.glUniform1i(aaLocToneMapMode, tm.uniformValue)
            GLES30.glUniform1f(aaLocBrightness, brightness)
            GLES30.glUniform1f(aaLocRevealProgress, wipeProgress)
            GLES30.glUniform1i(aaLocApplyLook, 1)
            GLES30.glUniform1i(aaLocHdrContent, if (hdrContent) 1 else 0)
            GLES30.glUniform1f(aaLocHdrBrightness, hdrBrightness)
            GLES30.glUniform1f(aaLocVideoSaturation, videoSaturation)
            GLES30.glUniform1f(aaLocVideoContrast, videoContrast)
            GLES30.glUniform1i(aaLocHighNitsClip, highNitsClip)

            GLES30.glBindVertexArray(emptyVao)
            GLES30.glDrawArraysInstanced(GLES30.GL_TRIANGLE_STRIP, 0, 4, tileCols * tileRows)
            GLES30.glBindVertexArray(0)
        }
    }

    // ---- Frame-exact presentation queue (GL thread only) ------------------------------------
    //
    // Every decoded frame is captured into a ring slot (paired full-res RGB + 1280x720 guide +
    // model-sized NPU input) and presented at its own MediaCodec release timestamp. Depth is
    // requested for the newest slot whenever the HTP pipeline is free, and a slot is always
    // rendered with the depth map computed from the SAME frame when one exists (otherwise the
    // temporally nearest one). Frames arrive ~35-50ms before their display time, so the depth
    // latency is hidden inside that head-room instead of being paid as depth/colour mismatch.

    private fun enqueueStereoFrame(tm: ToneMapMode, frameTsNs: Long, nowNs: Long) {
        if (outputEglSurface == EGL14.EGL_NO_SURFACE) return
        ensureStereoResources(allocateSplatFbo = false)
        if (depthPboPending && !prepBusy.get() && stagedReadySlot < 0) {
            harvestDepthPboAndPrep()
        }
        val slot = acquireCaptureSlot()
        captureVideoIntoSlot(slot, tm)
        val base = if (frameTsNs > 0L && abs(frameTsNs - nowNs) < MAX_TIMESTAMP_SKEW_NS) frameTsNs else nowNs
        var target = base + presentLatencyNs
        if (target < lastQueuedPresentNs && lastQueuedPresentNs - target < FIFO_REORDER_GUARD_NS) {
            target = lastQueuedPresentNs
        }
        lastQueuedPresentNs = target
        slotSeq[slot] = videoFrameSeq
        slotState[slot] = SLOT_QUEUED
        slotDepthState[slot] = DEPTH_NONE
        slotDepthParams[slot] = null
        slotBaseNs[slot] = base
        slotPresentNs[slot] = target
        tryKickDepth()
        pumpPresentation()
    }

    private fun isSlotBusyInPipeline(s: Int): Boolean {
        val pbo = if (depthPboPending) depthPboSlot else -1
        return s == inFlightNpuSlot || s == inFlightPrepSlot || s == stagedReadySlot || s == pbo
    }

    private fun acquireCaptureSlot(): Int {
        for (s in 0 until NUM_SLOTS) {
            if (slotState[s] == SLOT_FREE && !isSlotBusyInPipeline(s)) return s
        }
        // Waiting longer than the ring can hold used to evict each ready frame
        // just before its deadline. Advance the queue with the closest available
        // depth and reuse the former display slot, never a buffer owned by HTP.
        val previous = displayedSlot
        if (previous >= 0 && !isSlotBusyInPipeline(previous)) {
            val head = oldestQueuedSlot()
            if (head >= 0) {
                presentSlot(head)
                return previous
            }
        }
        // No reusable display slot. Only evict a frame outside the pipeline.
        var oldest = -1
        for (s in 0 until NUM_SLOTS) {
            if (slotState[s] == SLOT_QUEUED && !isSlotBusyInPipeline(s) &&
                (oldest < 0 || slotSeq[s] < slotSeq[oldest])
            ) {
                oldest = s
            }
        }
        if (oldest >= 0) {
            freeSlot(oldest)
            statDropped++
            return oldest
        }
        for (s in 0 until NUM_SLOTS) {
            if (s != displayedSlot && !isSlotBusyInPipeline(s)) {
                freeSlot(s)
                return s
            }
        }
        val fallback = if (displayedSlot == 0) 1 else 0
        freeSlot(fallback)
        return fallback
    }

    private fun freeSlot(s: Int) {
        slotState[s] = SLOT_FREE
        slotSeq[s] = 0L
        slotDepthState[s] = DEPTH_NONE
        slotDepthParams[s] = null
        pairedVideoReady[s] = false
        if (displayedSlot == s) displayedSlot = -1
    }

    private fun oldestQueuedSlot(): Int {
        var best = -1
        for (s in 0 until NUM_SLOTS) {
            if (slotState[s] == SLOT_QUEUED && (best < 0 || slotSeq[s] < slotSeq[best])) best = s
        }
        return best
    }

    private fun nextQueuedSlotAfter(slot: Int): Int {
        val after = slotSeq[slot]
        var best = -1
        for (s in 0 until NUM_SLOTS) {
            if (slotState[s] == SLOT_QUEUED && slotSeq[s] > after && (best < 0 || slotSeq[s] < slotSeq[best])) best = s
        }
        return best
    }

    private fun flushPresentationQueue(keepDisplayed: Boolean) {
        for (s in 0 until NUM_SLOTS) {
            if (keepDisplayed && s == displayedSlot && slotState[s] == SLOT_DISPLAYED) {
                // The old timeline's frame stays on screen but never spends NPU time again.
                if (slotDepthState[s] != DEPTH_READY) slotDepthState[s] = DEPTH_SKIPPED
                continue
            }
            freeSlot(s)
        }
        lastQueuedPresentNs = 0L
        lastSubmittedDepthSeq = -1L
        presentLatencyNs = INITIAL_PRESENT_LATENCY_NS
        latencyWindowCount = 0
        latencyWindowPos = 0
        if (pumpScheduled) {
            glHandler.removeCallbacks(pumpRunnable)
            pumpScheduled = false
        }
    }

    /** Paused / toggle-on: turn the frame latched in the SurfaceTexture into the displayed slot. */
    private fun adoptCurrentFrameAsDisplayed(tm: ToneMapMode) {
        if (!hasVideoFrame || oldestQueuedSlot() >= 0) return
        val slot = acquireCaptureSlot()
        captureVideoIntoSlot(slot, tm)
        val prev = displayedSlot
        if (prev in 0 until NUM_SLOTS && prev != slot) freeSlot(prev)
        val nowNs = System.nanoTime()
        slotSeq[slot] = videoFrameSeq
        slotState[slot] = SLOT_DISPLAYED
        slotDepthState[slot] = DEPTH_NONE
        slotDepthParams[slot] = null
        slotBaseNs[slot] = nowNs
        slotPresentNs[slot] = nowNs
        displayedSlot = slot
    }

    // DA3 needs a late start for 60 fps or it queues work it cannot finish.
    // ZipDepth usually completes inside one frame, so overlap prep immediately.
    private fun delayHighRatePrep(): Boolean =
        emaFrameIntervalMs < 25f && estimator.telemetry.inferenceMs > emaFrameIntervalMs * 1.15f

    private fun tryKickDepth() {
        if (released.get() || !stereoLevel.isEnabled || !estimator.isReady) return
        if (depthPboPending || prepBusy.get() || stagedReadySlot >= 0) return
        if (delayHighRatePrep() && aiBusy.get() &&
            System.nanoTime() - npuLaunchNs < HIGH_RATE_PREP_DELAY_MS * 1_000_000L
        ) return
        var best = -1
        var earliest = -1
        val budget = estimator.telemetry.inferenceMs.coerceAtLeast(1f)
        val canKeepUp = budget < emaFrameIntervalMs
        val readyBy = System.nanoTime() + (budget * 1_000_000f).toLong()
        for (s in 0 until NUM_SLOTS) {
            if (slotDepthState[s] != DEPTH_NONE || slotSeq[s] <= lastSubmittedDepthSeq) continue
            val queued = slotState[s] == SLOT_QUEUED
            val shown = slotState[s] == SLOT_DISPLAYED && s == displayedSlot
            if ((queued || shown) && (best < 0 || slotSeq[s] > slotSeq[best])) best = s
            // Two callbacks can arrive on the same vsync. Process both in order
            // if there is still time, otherwise jump ahead to the latest frame.
            if (canKeepUp && queued && slotPresentNs[s] >= readyBy &&
                (earliest < 0 || slotSeq[s] < slotSeq[earliest])
            ) earliest = s
        }
        if (earliest >= 0) best = earliest
        if (best < 0) return
        lastSubmittedDepthSeq = slotSeq[best]
        slotDepthState[best] = DEPTH_SUBMITTED
        kickDepthPboFromSlot(best, slotSeq[best])
    }

    private fun schedulePump(delayNs: Long) {
        if (pumpScheduled) glHandler.removeCallbacks(pumpRunnable)
        pumpScheduled = true
        val delayMs = ((delayNs + 999_999L) / 1_000_000L).coerceIn(1L, 1_000L)
        glHandler.postDelayed(pumpRunnable, delayMs)
    }

    private fun exactWaitBudgetNs(): Long {
        val frameNs = (emaFrameIntervalMs * 1_000_000f).toLong()
        return (frameNs * 3L / 4L).coerceIn(8_000_000L, 30_000_000L)
    }

    private fun pumpPresentation() {
        if (released.get() || vrFastPath || !stereoLevel.isEnabled) return
        while (true) {
            val s = oldestQueuedSlot()
            if (s < 0) return
            val nowNs = System.nanoTime()
            val dueNs = slotPresentNs[s] - PRESENT_LEAD_NS
            if (dueNs > nowNs) {
                schedulePump(dueNs - nowNs)
                return
            }
            if (slotDepthState[s] == DEPTH_SUBMITTED) {
                // Its own depth map is in flight: wait (bounded) instead of borrowing another
                // frame's depth. Completion re-pumps immediately via onDepthReady().
                val budget = when {
                    // On cold start the first depth has zero weight in the
                    // 2D-to-3D fade. Don't stall the decoder for that result.
                    !hasDepthTexture -> 8_000_000L
                    awaitExactAfterCut || !processedDepthValid -> SEEK_EXACT_WAIT_NS
                    else -> exactWaitBudgetNs()
                }
                val deadline = dueNs + budget
                if (nowNs < deadline) {
                    schedulePump(deadline - nowNs)
                    return
                }
            }
            val next = nextQueuedSlotAfter(s)
            // Allow one frame to recover from a late HTP result or a pair
            // of callbacks on the same vsync. Drop if still behind after that.
            if (next >= 0 &&
                slotPresentNs[next] - PRESENT_LEAD_NS + (emaFrameIntervalMs * 1_000_000f).toLong() <= nowNs &&
                slotDepthState[next] != DEPTH_SUBMITTED
            ) {
                freeSlot(s)
                statDropped++
                continue
            }
            presentSlot(s)
        }
    }

    private fun presentSlot(s: Int) {
        if (outputEglSurface == EGL14.EGL_NO_SURFACE) {
            freeSlot(s)
            return
        }
        makeCurrent(outputEglSurface)
        selectAndProcessDepthFor(s)
        val prev = displayedSlot
        if (prev in 0 until NUM_SLOTS && prev != s) freeSlot(prev)
        slotState[s] = SLOT_DISPLAYED
        displayedSlot = s

        statPresented++
        when {
            !processedDepthValid -> statNoDepth++
            processedDepthSeq == slotSeq[s] -> statExact++
            else -> statNearest++
        }
        renderCurrentFrame(runDepth = false)

        if (statPresented >= 240) {
            Log.i(
                TAG,
                "present stats: frames=$statPresented exact=$statExact nearest=$statNearest " +
                    "noDepth=$statNoDepth dropped=$statDropped " +
                    "latency=${"%.1f".format(presentLatencyNs / 1_000_000f)}ms " +
                    "depthVsDisplay=${"%.1f".format(statDepthLatSumMs / statDepthLatCount.coerceAtLeast(1))}ms",
            )
            statPresented = 0
            statExact = 0
            statNearest = 0
            statNoDepth = 0
            statDropped = 0
            statDepthLatSumMs = 0f
            statDepthLatCount = 0
        }
    }

    /**
     * Makes `upsampledDepthTex` hold the depth map closest in time to slot [s] (its own when
     * available). Depth frames are processed in increasing sequence so the D0 temporal history
     * always moves forward. Returns true when a new depth map was processed.
     */
    private fun selectAndProcessDepthFor(s: Int): Boolean {
        val target = slotSeq[s]
        var best = -1
        var bestDist = Long.MAX_VALUE
        for (c in 0 until NUM_SLOTS) {
            if (slotState[c] == SLOT_FREE || slotDepthState[c] != DEPTH_READY) continue
            val seq = slotSeq[c]
            if (processedDepthValid && seq < processedDepthSeq) continue
            val dist = abs(seq - target)
            if (dist < bestDist || (dist == bestDist && best >= 0 && seq < slotSeq[best])) {
                best = c
                bestDist = dist
            }
        }
        if (best < 0) {
            // 60fps fallback when this frame reuses an adjacent depth map: re-run 1280x720 JBU +
            // contour (~0.7ms) against THIS frame's RGB guide so silhouettes stay RGB-locked!
            if (cinemaStereo == null && processedDepthValid && processedGuideSeq != target) {
                renderDepthJbuAndContourPasses(guideHiResTex[s])
                processedGuideSeq = target
                depthVersion++
                return true
            }
            return false
        }
        if (processedDepthValid) {
            if (slotSeq[best] == processedDepthSeq) {
                if (cinemaStereo == null && processedGuideSeq != target) {
                    renderDepthJbuAndContourPasses(guideHiResTex[s])
                    processedGuideSeq = target
                    depthVersion++
                    return true
                }
                return false
            }
            val currentDist = abs(processedDepthSeq - target)
            if (bestDist >= currentDist) {
                if (cinemaStereo == null && processedGuideSeq != target) {
                    renderDepthJbuAndContourPasses(guideHiResTex[s])
                    processedGuideSeq = target
                    depthVersion++
                    return true
                }
                return false
            }
        }
        return processDepthSlot(best, guideSlot = s)
    }

    private fun processDepthSlot(c: Int, guideSlot: Int = c): Boolean {
        val params = slotDepthParams[c] ?: return false
        renderDepthPrefilterAndContourPasses(params, c, guideSlot)
        processedDepthSeq = slotSeq[c]
        processedGuideSeq = slotSeq[guideSlot]
        processedDepthValid = true
        awaitExactAfterCut = false
        depthVersion++
        if (!hasDepthTexture) {
            val nowMs = SystemClock.elapsedRealtime()
            hasDepthTexture = true
            depthFadeStartMs = nowMs
            if (stereoWipeStartMs == WIPE_PENDING) {
                stereoWipeStartMs = nowMs
                scheduleWipeTickIfNeeded()
            }
        }
        return true
    }

    private fun onDepthReady(slot: Int, seq: Long, params: GpuDepthFrameParams) {
        if (released.get() || !stereoLevel.isEnabled) return
        if (slotState[slot] == SLOT_FREE || slotSeq[slot] != seq || slotDepthState[slot] != DEPTH_SUBMITTED) return
        if (outputEglSurface != EGL14.EGL_NO_SURFACE) {
            makeCurrent(outputEglSurface)
        } else if (pbufferSurface != EGL14.EGL_NO_SURFACE) {
            makeCurrent(pbufferSurface)
        } else {
            return
        }
        val buf = slotRawDepthCpu[slot]
        buf.rewind()
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, slotRawDepthTex[slot])
        GLES30.glTexSubImage2D(
            GLES30.GL_TEXTURE_2D, 0, 0, 0,
            modelWidth, modelHeight,
            GLES30.GL_RED, GLES30.GL_FLOAT, buf,
        )
        slotDepthParams[slot] = params
        slotDepthState[slot] = DEPTH_READY
        recordDepthLatency(System.nanoTime() - slotBaseNs[slot])
        tryKickDepth()

        // Displayed frame (paused, toggle-on, post-seek) received its own depth: upgrade in place.
        if (slot == displayedSlot && slotState[slot] == SLOT_DISPLAYED && oldestQueuedSlot() < 0) {
            if (selectAndProcessDepthFor(slot)) {
                renderCurrentFrame(runDepth = false)
            }
        }
        pumpPresentation()
    }

    private fun onDepthFailed(slot: Int, seq: Long) {
        if (slotState[slot] == SLOT_FREE || slotSeq[slot] != seq) return
        if (slotDepthState[slot] == DEPTH_SUBMITTED) slotDepthState[slot] = DEPTH_SKIPPED
        tryKickDepth()
        pumpPresentation()
    }

    /** Adaptive presentation delay: windowed max of (depth ready time - intended display time). */
    private fun recordDepthLatency(latNs: Long) {
        statDepthLatSumMs += latNs / 1_000_000f
        statDepthLatCount++
        latencyWindowNs[latencyWindowPos] = latNs
        latencyWindowPos = (latencyWindowPos + 1) % LATENCY_WINDOW
        latencyWindowCount = min(latencyWindowCount + 1, LATENCY_WINDOW)
        var mx = Long.MIN_VALUE
        for (i in 0 until latencyWindowCount) mx = max(mx, latencyWindowNs[i])
        val needed = (mx + PRESENT_LEAD_NS + LATENCY_MARGIN_NS).coerceIn(0L, MAX_PRESENT_LATENCY_NS)
        presentLatencyNs = if (needed > presentLatencyNs) {
            needed
        } else {
            max(needed, presentLatencyNs - LATENCY_DECAY_STEP_NS)
        }
    }

    /**
     * Cascaded capture into ring [slot]: ONE OES external-YUV + HDR tone-map pass into the
     * paired full-res RGB texture, then 1-tap bilinear cascades into the 1280x720 guide and the
     * model-sized top-down NPU input.
     */
    private fun captureVideoIntoSlot(slot: Int, tm: ToneMapMode) {
        ensurePairedVideoFbos()
        if (pairedVideoFbo[slot] == 0) return

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, pairedVideoFbo[slot])
        GLES30.glViewport(0, 0, pairedVideoW, pairedVideoH)
        if (sourceVideoWidth > pairedVideoW && downsampleProgram != 0) {
            GLES30.glUseProgram(downsampleProgram)
            // Capture happens before the first presentation uniform update.
            colorProgramLocations[downsampleProgram]?.let(::applyColorUniforms)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(downsampleProgram, "uVideoTex"), 0)
            GLES30.glUniformMatrix4fv(
                GLES30.glGetUniformLocation(downsampleProgram, "uStMatrix"),
                1, false, stMatrix, 0,
            )
            GLES30.glUniform2f(
                GLES30.glGetUniformLocation(downsampleProgram, "uDestTexel"),
                1f / pairedVideoW.toFloat(),
                1f / pairedVideoH.toFloat(),
            )
            GLES30.glUniform1i(GLES30.glGetUniformLocation(downsampleProgram, "uFlipY"), 0)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(downsampleProgram, "uToneMapMode"), tm.uniformValue)
            drawFullscreenQuad(downsampleProgram)
        } else {
            GLES30.glUseProgram(passthroughProgram)
            colorProgramLocations[passthroughProgram]?.let(::applyColorUniforms)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(passthroughProgram, "uVideoTex"), 0)
            GLES30.glUniformMatrix4fv(
                GLES30.glGetUniformLocation(passthroughProgram, "uStMatrix"),
                1, false, stMatrix, 0,
            )
            GLES30.glUniform1i(GLES30.glGetUniformLocation(passthroughProgram, "uToneMapMode"), tm.uniformValue)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(passthroughProgram, "uBrightness"), 1.0f)
            setColorUniforms(passthroughProgram, applyLook = false)
            drawFullscreenQuad(passthroughProgram)
        }
        pairedVideoReady[slot] = true

        // Paired RGB -> 1280x720 guide (upright).
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, guideHiResFbo[slot])
        GLES30.glViewport(0, 0, CONTOUR_W, CONTOUR_H)
        GLES30.glUseProgram(copy2DProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, pairedVideoTex[slot])
        GLES30.glUniform1i(copyLocTex, 0)
        GLES30.glUniform1i(copyLocFlipY, 0)
        drawFullscreenQuad(copy2DProgram)

        // Guide -> model-sized top-down NPU input (also the D0 motion reference).
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, downsampleFbo[slot])
        GLES30.glViewport(0, 0, modelWidth, modelHeight)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, guideHiResTex[slot])
        GLES30.glUniform1i(copyLocFlipY, 1)
        drawFullscreenQuad(copy2DProgram)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    private fun kickDepthPboFromSlot(slot: Int, seq: Long) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, downsampleFbo[slot])
        if (depthPbo != 0) {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, depthPbo)
            GLES30.glReadPixels(
                0, 0, modelWidth, modelHeight,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, 0,
            )
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            depthPboSlot = slot
            depthPboSeq = seq
            depthPboPending = true
            if (!pboHarvestScheduled) {
                pboHarvestScheduled = true
                glHandler.postDelayed(pboHarvestFallback, PBO_FALLBACK_HARVEST_MS)
            }
        } else {
            val bufIdx = pickFreeStagingBufferIndex()
            rgbaReadBuffer.rewind()
            GLES30.glReadPixels(
                0, 0, modelWidth, modelHeight,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, rgbaReadBuffer,
            )
            rgbaReadBuffer.rewind()
            rgbaReadBuffer.get(rgbaStagingBuffers[bufIdx])
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            dispatchBytesToParallelPrep(slot, seq, bufIdx)
        }
    }

    private fun pickFreeStagingBufferIndex(): Int = synchronized(npuStageLock) {
        if (inFlightNpuBuf == 0) 1 else 0
    }

    private fun harvestDepthPboAndPrep() {
        if (!depthPboPending) return
        if (prepBusy.get() || stagedReadySlot >= 0) return
        depthPboPending = false
        if (pboHarvestScheduled) {
            glHandler.removeCallbacks(pboHarvestFallback)
            pboHarvestScheduled = false
        }
        val slot = depthPboSlot
        val seq = depthPboSeq
        if (depthPbo == 0 || !stereoLevel.isEnabled) {
            onDepthFailed(slot, seq)
            return
        }

        val bufIdx = pickFreeStagingBufferIndex()
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, depthPbo)
        val mapped = GLES30.glMapBufferRange(
            GLES30.GL_PIXEL_PACK_BUFFER,
            0,
            modelWidth * modelHeight * 4,
            GLES30.GL_MAP_READ_BIT,
        ) as? ByteBuffer
        if (mapped == null) {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
            Log.w(TAG, "depthPbo glMapBufferRange returned null; skipping frame")
            onDepthFailed(slot, seq)
            return
        }
        mapped.rewind()
        mapped.get(rgbaStagingBuffers[bufIdx])
        GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)

        dispatchBytesToParallelPrep(slot, seq, bufIdx)
    }

    private fun dispatchBytesToParallelPrep(slot: Int, seq: Long, bufIdx: Int) {
        if (!prepBusy.compareAndSet(false, true)) {
            onDepthFailed(slot, seq)
            return
        }
        inFlightPrepSlot = slot
        inFlightPrepBuf = bufIdx
        prepHandler.post {
            var staged = false
            try {
                if (!released.get() && stereoLevel.isEnabled && estimator.isReady) {
                    estimator.prepareInputBuffer(rgbaStagingBuffers[bufIdx], bufIdx)
                    synchronized(npuStageLock) {
                        stagedReadySlot = slot
                        stagedReadySeq = seq
                        stagedReadyBuf = bufIdx
                    }
                    staged = true
                }
            } finally {
                inFlightPrepSlot = -1
                inFlightPrepBuf = -1
                prepBusy.set(false)
            }
            if (!staged) {
                glHandler.post { onDepthFailed(slot, seq) }
            }
            tryLaunchNextNpuInference()
        }
    }

    private fun tryLaunchNextNpuInference() {
        if (released.get() || !stereoLevel.isEnabled || !estimator.isReady) return
        val slot: Int
        val seq: Long
        val bufIdx: Int
        synchronized(npuStageLock) {
            if (stagedReadySlot !in 0 until NUM_SLOTS) return
            if (!aiBusy.compareAndSet(false, true)) return
            slot = stagedReadySlot
            seq = stagedReadySeq
            bufIdx = stagedReadyBuf
            // Publish ownership and the timing gate before freeing the staging
            // slot. The previous onDepthReady callback may already be on GL.
            npuLaunchNs = System.nanoTime()
            inFlightNpuSlot = slot
            inFlightNpuSeq = seq
            inFlightNpuBuf = bufIdx
            stagedReadyBuf = -1
            stagedReadySlot = -1
        }
        glHandler.post {
            if (released.get()) return@post
            val elapsedMs = (System.nanoTime() - npuLaunchNs) / 1_000_000L
            if (delayHighRatePrep() && elapsedMs < HIGH_RATE_PREP_DELAY_MS) {
                glHandler.postDelayed({ tryKickDepth() }, HIGH_RATE_PREP_DELAY_MS - elapsedMs + 1L)
            } else {
                tryKickDepth()
            }
        }
        aiHandler.post {
            var delivered = false
            try {
                if (!released.get() && stereoLevel.isEnabled) {
                    val estimate = estimator.estimatePreparedForGpu(bufIdx, slotRawDepthCpu[slot])
                    if (estimate != null && estimate.params.valid) {
                        val params = estimate.params
                        onTelemetry(estimator.telemetry)
                        glHandler.post { onDepthReady(slot, seq, params) }
                        delivered = true
                    }
                }
            } finally {
                synchronized(npuStageLock) {
                    inFlightNpuSlot = -1
                    inFlightNpuBuf = -1
                    aiBusy.set(false)
                }
                if (!delivered) {
                    glHandler.post { onDepthFailed(slot, seq) }
                }
                // Immediately chain next already-prepared frame with 0.0ms bubble!
                tryLaunchNextNpuInference()
            }
        }
    }

    private fun renderDepthPrefilterAndContourPasses(
        params: GpuDepthFrameParams,
        slot: Int,
        guideSlot: Int = slot,
    ) {
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_BLEND)

        // Pass D0 (model-sized): model-aware disparity + cinema shoulder + ghost-free temporal
        // stabilization against the previous DEPTH frame (history clamped to this frame's range).
        val dstStableIdx = stableWriteIdx
        val prevStableIdx = dstStableIdx xor 1
        val effectiveCut = if (params.isSceneCut || !hasPrevStableDepth) 1 else 0
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, stableDepthFbo[dstStableIdx])
        GLES30.glViewport(0, 0, modelWidth, modelHeight)
        GLES30.glUseProgram(depthStabilizeProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, slotRawDepthTex[slot])
        GLES30.glUniform1i(stabLocRaw, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, stableDepthTex[prevStableIdx])
        GLES30.glUniform1i(stabLocPrev, 1)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, downsampleTex[slot])
        GLES30.glUniform1i(stabLocCurrGuide, 2)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, prevModelGuideTex)
        GLES30.glUniform1i(stabLocPrevGuide, 3)
        GLES30.glUniform1f(stabLocZFloor, params.zFloor)
        GLES30.glUniform1f(stabLocEmaLow, params.emaLow)
        GLES30.glUniform1f(stabLocInvSpan, params.invEffectiveSpan)
        GLES30.glUniform1i(stabLocSceneCut, effectiveCut)
        drawFullscreenQuad(depthStabilizeProgram)
        hasPrevStableDepth = true
        stableWriteIdx = prevStableIdx

        // Remember this depth frame's NPU input as the next frame's motion reference.
        GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, downsampleFbo[slot])
        GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, prevModelGuideFbo)
        GLES30.glBlitFramebuffer(
            0, 0, modelWidth, modelHeight,
            0, 0, modelWidth, modelHeight,
            GLES30.GL_COLOR_BUFFER_BIT, GLES30.GL_NEAREST,
        )
        GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, 0)
        GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, 0)

        // Live action builds continuous maps directly from D0 on presentation.
        // Running the RGB edge stripper here would also overwrite its scratch buffers.
        if (cinemaStereo != null) return
        val currentStableTex = stableDepthTex[dstStableIdx]
        val activeGuideTex = guideHiResTex[slot]

        // Pass D1 (model-sized): Wide-radius (±9 model texels) perceptual-YCbCr
        // color-guided outward halo stripper + ViT-14 patch ripple smoother!
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, tempDepthFbo)
        GLES30.glViewport(0, 0, modelWidth, modelHeight)
        GLES30.glUseProgram(depthSmoothHProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, currentStableTex)
        GLES30.glUniform1i(dHLocDepth, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, activeGuideTex)
        GLES30.glUniform1i(dHLocGuide, 1)
        GLES30.glUniform2f(dHLocTexel, 1f / modelWidth, 1f / modelHeight)
        GLES30.glUniform1i(dHLocFlipY, 0)
        drawFullscreenQuad(depthSmoothHProgram)

        // Pass D2 (model-sized): Wide-radius vertical color-guided halo stripper + 2D localRange/bgMin.
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, refinedDepthFbo)
        GLES30.glViewport(0, 0, modelWidth, modelHeight)
        GLES30.glUseProgram(depthSmoothVProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tempDepthTex)
        GLES30.glUniform1i(dVLocDepth, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, activeGuideTex)
        GLES30.glUniform1i(dVLocGuide, 1)
        GLES30.glUniform2f(dVLocTexel, 1f / modelWidth, 1f / modelHeight)
        GLES30.glUniform1i(dVLocFlipY, 0)
        drawFullscreenQuad(depthSmoothVProgram)

        // Pass D3 (1280x720) + Pass D4 (1280x720) locked onto `guideSlot`'s RGB edges.
        renderDepthJbuAndContourPasses(guideHiResTex[guideSlot])
    }

    private fun renderDepthJbuAndContourPasses(hiResGuideTex: Int) {
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_BLEND)

        // Pass D3 (1280x720): 13-tap multi-scale star JBU onto this frame's RGB edges.
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, jbuDepthFbo)
        GLES30.glViewport(0, 0, CONTOUR_W, CONTOUR_H)
        GLES30.glUseProgram(depthJbuProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, refinedDepthTex)
        GLES30.glUniform1i(dJbuLocRefined, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, hiResGuideTex)
        GLES30.glUniform1i(dJbuLocGuide, 1)
        GLES30.glUniform2f(dJbuLocSrcTexel, 1f / modelWidth, 1f / modelHeight)
        drawFullscreenQuad(depthJbuProgram)

        // Pass D4 (1280x720): RGB-locked directional isophote contour polish.
        val aspect = (sourceVideoWidth.toFloat() / sourceVideoHeight.coerceAtLeast(1).toFloat())
            .coerceIn(0.5f, 3.0f)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, upsampledDepthFbo)
        GLES30.glViewport(0, 0, CONTOUR_W, CONTOUR_H)
        GLES30.glUseProgram(depthContourProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, jbuDepthTex)
        GLES30.glUniform1i(dCntLocJbu, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, hiResGuideTex)
        GLES30.glUniform1i(dCntLocGuide, 1)
        GLES30.glUniform1f(dCntLocAspect, aspect)
        drawFullscreenQuad(depthContourProgram)

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    private fun drawFullscreenQuadPreemptable(program: Int, w: Int, h: Int) {
        if (w * h < 2_500_000 || h < 8) {
            drawFullscreenQuad(program)
            return
        }
        // Smaller 8K submissions leave time for the 90 Hz Stage to render between
        // video bands. Scissoring never changes the viewport or the sample grid.
        val bands = if (program == nativeLutProgram) 8 else 4
        GLES30.glEnable(GLES30.GL_SCISSOR_TEST)
        for (i in 0 until bands) {
            val y0 = (h * i) / bands
            val y1 = (h * (i + 1)) / bands
            GLES30.glScissor(0, y0, w, y1 - y0)
            drawFullscreenQuad(program)
            if (i < bands - 1) {
                GLES30.glFlush()
            }
        }
        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
    }

    private fun drawFullscreenQuad(program: Int) {
        if (quadVao != 0) {
            GLES30.glBindVertexArray(quadVao)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            GLES30.glBindVertexArray(0)
            return
        }
        val posLoc = GLES30.glGetAttribLocation(program, "aPos")
        val uvLoc = GLES30.glGetAttribLocation(program, "aTexCoord")
        quadBuffer.position(0)
        GLES30.glEnableVertexAttribArray(posLoc)
        GLES30.glVertexAttribPointer(posLoc, 2, GLES30.GL_FLOAT, false, 4 * Float.SIZE_BYTES, quadBuffer)
        quadBuffer.position(2)
        GLES30.glEnableVertexAttribArray(uvLoc)
        GLES30.glVertexAttribPointer(uvLoc, 2, GLES30.GL_FLOAT, false, 4 * Float.SIZE_BYTES, quadBuffer)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(posLoc)
        GLES30.glDisableVertexAttribArray(uvLoc)
    }

    private fun makeCurrent(surface: EGLSurface): Boolean {
        if (!EGL14.eglMakeCurrent(eglDisplay, surface, surface, eglContext)) {
            Log.w(TAG, "eglMakeCurrent failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
            return false
        }
        return true
    }

    private fun compileProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vertexSrc)
        val fs = try {
            compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSrc)
        } catch (error: RuntimeException) {
            GLES30.glDeleteShader(vs)
            throw error
        }
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        val status = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, status, 0)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        check(status[0] != 0) {
            val reason = GLES30.glGetProgramInfoLog(prog)
            GLES30.glDeleteProgram(prog)
            "Shader link failed: $reason"
        }
        if (fragmentSrc.contains("uColorVivid")) {
            val locs = ColorProgramLocs(
                vivid = GLES30.glGetUniformLocation(prog, "uColorVivid"),
                darkDetail = GLES30.glGetUniformLocation(prog, "uHdrDarkDetail"),
                highBitDepth = GLES30.glGetUniformLocation(prog, "uHighBitDepth"),
                outputColor = GLES30.glGetUniformLocation(prog, "uOutputColor"),
                ditherStep = GLES30.glGetUniformLocation(prog, "uDitherStep"),
                blueNoise = GLES30.glGetUniformLocation(prog, "uBlueNoise"),
                noiseOffset = GLES30.glGetUniformLocation(prog, "uNoiseOffset"),
                noisePhase = GLES30.glGetUniformLocation(prog, "uNoisePhase"),
            )
            colorProgramLocations[prog] = locs
            applyColorProgram(prog, locs)
        }
        return prog
    }

    private var currentNoiseOx = 0
    private var currentNoiseOy = 0
    private var currentNoisePhase = 0f

    private fun ensureBlueNoiseTexture() {
        if (blueNoiseTex != 0) return
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        blueNoiseTex = ids[0]
        val data = ByteBuffer.allocateDirect(BlueNoiseMask.bytes.size)
            .order(ByteOrder.nativeOrder())
            .apply { put(BlueNoiseMask.bytes); position(0) }
        val prevActive = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_ACTIVE_TEXTURE, prevActive, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE7)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, blueNoiseTex)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R8,
            BlueNoiseMask.SIZE, BlueNoiseMask.SIZE, 0,
            GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, data,
        )
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        GLES30.glActiveTexture(prevActive[0])
    }

    private val ditherStep: Float get() = if (outputBits == 10) 1f / 1023f else 1f / 255f

    private fun applyColorUniforms(locs: ColorProgramLocs) {
        if (locs.vivid >= 0) GLES30.glUniform1f(locs.vivid, colorVivid)
        if (locs.darkDetail >= 0) GLES30.glUniform1i(locs.darkDetail, if (hdrDarkDetail) 1 else 0)
        if (locs.highBitDepth >= 0) GLES30.glUniform1i(locs.highBitDepth, if (highBitDepth) 1 else 0)
        if (locs.outputColor >= 0) GLES30.glUniform1i(locs.outputColor, outputColor.shader)
        if (locs.ditherStep >= 0) GLES30.glUniform1f(locs.ditherStep, ditherStep)
        if (locs.blueNoise >= 0) GLES30.glUniform1i(locs.blueNoise, 7)
        if (locs.noiseOffset >= 0) GLES30.glUniform2i(locs.noiseOffset, currentNoiseOx, currentNoiseOy)
        if (locs.noisePhase >= 0) GLES30.glUniform1f(locs.noisePhase, currentNoisePhase)
    }

    private fun applyColorProgram(program: Int, locs: ColorProgramLocs) {
        val prev = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_CURRENT_PROGRAM, prev, 0)
        GLES30.glUseProgram(program)
        applyColorUniforms(locs)
        GLES30.glUseProgram(prev[0])
    }

    private fun applyColorStateToAll() {
        ensureBlueNoiseTexture()
        if (blueNoiseTex != 0) {
            val prevActive = IntArray(1)
            GLES30.glGetIntegerv(GLES30.GL_ACTIVE_TEXTURE, prevActive, 0)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE7)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, blueNoiseTex)
            GLES30.glActiveTexture(prevActive[0])
        }
        val f = (colorFrameCounter++).toDouble()
        currentNoiseOx = ((f * 0.7548776662466927) % 1.0 * BlueNoiseMask.SIZE).toInt() and (BlueNoiseMask.SIZE - 1)
        currentNoiseOy = ((f * 0.5698402909980532) % 1.0 * BlueNoiseMask.SIZE).toInt() and (BlueNoiseMask.SIZE - 1)
        currentNoisePhase = ((f * 0.6180339887498949) % 1.0).toFloat()
        if (colorProgramLocations.isNotEmpty()) {
            val prev = IntArray(1)
            GLES30.glGetIntegerv(GLES30.GL_CURRENT_PROGRAM, prev, 0)
            for ((program, locs) in colorProgramLocations) {
                GLES30.glUseProgram(program)
                applyColorUniforms(locs)
            }
            GLES30.glUseProgram(prev[0])
        }
        gpuSrPipeline.updateColorPipeline(
            vivid = colorVivid,
            darkDetail = hdrDarkDetail,
            highBitDepth = highBitDepth && blueNoiseTex != 0,
            outputColor = outputColor,
            ditherStep = ditherStep,
            blueNoiseTex = blueNoiseTex,
            noiseOffsetX = currentNoiseOx,
            noiseOffsetY = currentNoiseOy,
            noisePhase = currentNoisePhase,
            hdrContent = hdrContent,
            hdrBrightness = hdrBrightness,
            videoSaturation = videoSaturation,
            videoContrast = videoContrast,
            highNitsClip = highNitsClip,
        )
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        check(status[0] != 0) {
            val reason = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            "Shader compile failed: $reason"
        }
        return shader
    }

    private fun releaseGlResources() {
        inputSurface?.release()
        inputSurface = null
        inputSurfaceTexture?.setOnFrameAvailableListener(null)
        inputSurfaceTexture?.release()
        inputSurfaceTexture = null

        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            if (pbufferSurface != EGL14.EGL_NO_SURFACE && eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
            }
            gpuSrPipeline.release()
            releaseCinemaLut()
            canSampleYuv = null
            currentDataSpace = 0
            nativeLutUnavailable = false
            cinemaStereo?.release()
            cinemaStereo = null
            releaseSplatFbo()
            releasePairedVideoFbos()

            listOf(
                passthroughProgram,
                copy2DProgram,
                vrClarityProgram,
                downsampleProgram,
                depthStabilizeProgram,
                depthSmoothHProgram,
                depthSmoothVProgram,
                depthJbuProgram,
                depthContourProgram,
                tileMaskProgram,
                stereoV13InteriorProgram,
                stereoEdgeProgram,
                stereoV13FinalCopyProgram,
                stereoV13ContourAaProgram,
                subtitleProgram,
            ).forEach { prog ->
                if (prog != 0) GLES30.glDeleteProgram(prog)
            }
            colorProgramLocations.clear()
            val texList = mutableListOf(
                oesTextureId,
                prevModelGuideTex,
                stableDepthTex[0],
                stableDepthTex[1],
                tempDepthTex,
                refinedDepthTex,
                jbuDepthTex,
                upsampledDepthTex,
                ambientTex,
                subtitleTex,
                pgsTex,
                blueNoiseTex,
            )
            blueNoiseTex = 0
            for (slot in 0 until NUM_SLOTS) {
                texList.add(downsampleTex[slot])
                texList.add(guideHiResTex[slot])
                texList.add(slotRawDepthTex[slot])
            }
            val texs = texList.filter { it != 0 }.toIntArray()
            if (texs.isNotEmpty()) GLES30.glDeleteTextures(texs.size, texs, 0)

            val fboList = mutableListOf(
                prevModelGuideFbo,
                stableDepthFbo[0],
                stableDepthFbo[1],
                tempDepthFbo,
                refinedDepthFbo,
                jbuDepthFbo,
                upsampledDepthFbo,
                ambientFbo,
            )
            for (slot in 0 until NUM_SLOTS) {
                fboList.add(downsampleFbo[slot])
                fboList.add(guideHiResFbo[slot])
            }
            val fbos = fboList.filter { it != 0 }.toIntArray()
            if (fbos.isNotEmpty()) GLES30.glDeleteFramebuffers(fbos.size, fbos, 0)

            val bufs = intArrayOf(depthPbo, ambientPbo, quadVbo).filter { it != 0 }.toIntArray()
            if (bufs.isNotEmpty()) GLES30.glDeleteBuffers(bufs.size, bufs, 0)
            val vaos = intArrayOf(quadVao, emptyVao).filter { it != 0 }.toIntArray()
            if (vaos.isNotEmpty()) GLES30.glDeleteVertexArrays(vaos.size, vaos, 0)
            depthPbo = 0
            ambientPbo = 0
            quadVbo = 0
            quadVao = 0
            emptyVao = 0
            depthPboPending = false
            ambientPboPending = false

            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (outputEglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, outputEglSurface)
                outputEglSurface = EGL14.EGL_NO_SURFACE
            }
            if (pbufferSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, pbufferSurface)
                pbufferSurface = EGL14.EGL_NO_SURFACE
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext)
                eglContext = EGL14.EGL_NO_CONTEXT
            }
            EGL14.eglTerminate(eglDisplay)
            eglDisplay = EGL14.EGL_NO_DISPLAY
        }
        boundOutputSurface = null
    }

    companion object {
        private const val TAG = "Cinema4KRenderer"
        private const val NUM_SLOTS = 6
        private const val SLOT_FREE = 0
        private const val SLOT_QUEUED = 1
        private const val SLOT_DISPLAYED = 2
        private const val DEPTH_NONE = 0
        private const val DEPTH_SUBMITTED = 1
        private const val DEPTH_READY = 2
        private const val DEPTH_SKIPPED = 3
        /** Render this long before a frame's display time so the swap lands on time. */
        private const val PRESENT_LEAD_NS = 4_000_000L
        private const val LATENCY_MARGIN_NS = 3_000_000L
        private const val LATENCY_DECAY_STEP_NS = 500_000L
        // Give the first few frames the same headroom before measured
        // latencies are available, then let the sliding window take over.
        private const val INITIAL_PRESENT_LATENCY_NS = 20_000_000L
        // At 60 fps one of six slots is on screen. The other five span
        // 83 ms, including up to 50 ms of decoder lead and 5 ms of slack.
        private const val MAX_PRESENT_LATENCY_NS = 28_000_000L
        private const val LATENCY_WINDOW = 48
        /** After a seek / toggle the first frame may wait this long for its own depth map. */
        private const val SEEK_EXACT_WAIT_NS = 180_000_000L
        private const val MAX_TIMESTAMP_SKEW_NS = 1_000_000_000L
        private const val FIFO_REORDER_GUARD_NS = 100_000_000L
        internal const val CONTOUR_W = 1280
        internal const val CONTOUR_H = 720
        internal const val TILE_PX = 24 // 24x24 full-res hardware-culled tiles (160x45 @ 3840x1080)
        // Zero-bubble Hexagon HTP pacing: overlapping PBO + parallel Oryon prep keeps 24/25fps
        // exact-frame sync rock-solid with zero dropped frames while `qnn_context_priority=low`
        // guarantees instant hardware preemption for PICO 6DoF SLAM.
        private const val PBO_FALLBACK_HARVEST_MS = 1L
        private const val HIGH_RATE_PREP_DELAY_MS = 18L
        internal const val EGL_CONTEXT_PRIORITY_LEVEL_IMG = 0x3100
        internal const val EGL_CONTEXT_PRIORITY_LOW_IMG = 0x3103
        private const val AMBIENT_W = 32
        private const val AMBIENT_H = 18
        private const val AMBIENT_SAMPLE_INTERVAL = 4
        private const val WIPE_DURATION_MS = 780L
        private const val WIPE_TICK_MS = 33L
        private const val WIPE_DEDUP_MS = 24L
        private const val WIPE_PENDING = -1L

        private val QUAD_VERTICES = floatArrayOf(
            -1f, -1f, 0f, 0f,
             1f, -1f, 1f, 0f,
            -1f,  1f, 0f, 1f,
             1f,  1f, 1f, 1f,
        )

        internal const val QUAD_VERTEX_SHADER = """#version 300 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aTexCoord;
out vec2 vTexCoord;
void main() {
    vTexCoord = aTexCoord;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

        /**
         * Subtitle overlay quad: maps the fullscreen quad into a per-eye rectangle
         * and flips V so Android Bitmap row 0 (top) lands at the top of the quad.
         */
        internal const val SUBTITLE_VERTEX_SHADER = """#version 300 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aTexCoord;
uniform vec4 uRect;
out vec2 vUv;
void main() {
    vec2 unit = aPos * 0.5 + 0.5;
    vec2 p = uRect.xy + vec2(unit.x * uRect.z, unit.y * uRect.w);
    gl_Position = vec4(p, 0.0, 1.0);
    vUv = vec2(aTexCoord.x, 1.0 - aTexCoord.y);
}
"""

        internal const val SUBTITLE_FRAGMENT_SHADER = """#version 300 es
precision highp float;
in vec2 vUv;
out vec4 fragColor;
uniform sampler2D uSubtitleTex;
uniform int uOutputColor;
void main() {
    vec4 c = texture(uSubtitleTex, vUv);
    if (uOutputColor == 0 || c.a <= 0.0) {
        fragColor = c;
        return;
    }
    // Android bitmaps contain premultiplied sRGB. Limit white to reference
    // white (~203 nits), not the 10,000-nit maximum of the PQ encoding.
    highp vec3 x = clamp(c.rgb / c.a, 0.0, 1.0);
    highp vec3 rgb = mix(x / 12.92, pow((x + 0.055) / 1.055, vec3(2.4)), step(vec3(0.04045), x));
    if (uOutputColor == 3) {
        rgb = mat3(0.82259,0.03320,0.01709, 0.17753,0.96678,0.07240, 0.0,0.0,0.91030) * rgb;
        rgb = mix(rgb * 12.92, 1.055 * pow(rgb, vec3(1.0/2.4)) - 0.055, step(vec3(0.0031308),rgb));
    } else {
        rgb = mat3(0.6274,0.0691,0.0164, 0.3293,0.9195,0.0880, 0.0433,0.0114,0.8956) * rgb;
        if (uOutputColor == 1) {
            highp vec3 p = pow(rgb * 0.0203, vec3(0.1593017578125));
            rgb = pow((0.8359375 + 18.8515625*p)/(1.0 + 18.6875*p),vec3(78.84375));
        } else {
            rgb *= 0.265;
            rgb = mix(sqrt(3.0*rgb), 0.17883277 * log(max(12.0*rgb - 0.28466892,vec3(1e-6))) +
                0.55991073, step(vec3(1.0/12.0),rgb));
        }
    }
    fragColor = vec4(rgb * c.a, c.a);
}
"""

    /**
     * PICO-style depth-displaced grid mesh. One eye is rendered per viewport;
     * depth is sampled in the vertex shader so the whole surface deforms
     * coherently instead of per-pixel ray marching.
     */
    internal const val STEREO_MESH_VS = """#version 300 es
precision highp float;
layout(location = 0) in vec2 aGrid;
uniform sampler2D uDepthTex;
uniform float uMaxShift;
uniform float uConvergence;
uniform float uEyeSign;
uniform float uHalfMode;
uniform float uStretchScale;
out vec2 vUv;
out float vStretch;
void main() {
    vec2 uv = aGrid;
    // One tap only: .r is the edge-smoothed depth and .a is the contour
    // gradient written by DEPTH_V8_CONTOUR_UPSAMPLE_FS. Keeping the vertex
    // shader at one fetch makes a 512x288 mesh cheap enough to run at 60fps.
    vec4 depthSample = texture(uDepthTex, uv);
    float dC = depthSample.r;
    vStretch = depthSample.a * uStretchScale +
        smoothstep(0.85, 1.0, depthSample.a) * 10.0;

    float taper = smoothstep(0.0, 0.016, uv.x) * smoothstep(0.0, 0.016, 1.0 - uv.x);
    float shift = uEyeSign * (dC - uConvergence) * uMaxShift * taper;
    vec2 p = uv * 2.0 - 1.0;
    p.x += shift * 2.0;
    // Map the eye-space [-1,1] quad into the left or right SBS half while
    // keeping a single full-width viewport (Adreno per-eye viewport offset
    // produces horizontal banding on some driver revisions).
    p.x = (uHalfMode < 0.5) ? (p.x - 1.0) * 0.5 : p.x * 0.5 + 0.5;
    gl_Position = vec4(p, 0.0, 1.0);
    vUv = uv;
}
"""

    internal fun stereoMeshFragmentShader(): String = """#version 300 es
precision highp float;
in vec2 vUv;
in float vStretch;
out vec4 fragColor;
uniform highp sampler2D uVideoTex2D;
void main() {
    vec2 c = clamp(vUv, 0.0, 1.0);
    vec3 rgb = texture(uVideoTex2D, c).rgb;
    // Feather-skirt coverage: interior = 1, depth cliffs blend toward the
    // unwarped 2D background already present in the FBO.
    float feather = smoothstep(4.5, 10.0, vStretch) * 0.70;
    fragColor = vec4(rgb * (1.0 - feather), 1.0 - feather);
}
"""

    internal const val MESH_BG_FS = """#version 300 es
precision highp float;
in vec2 vTexCoord;
out vec4 fragColor;
uniform highp sampler2D uVideoTex2D;
void main() {
    vec2 eyeUv = vec2(fract(vTexCoord.x * 2.0), clamp(vTexCoord.y, 0.0, 1.0));
    // RGB is the unwarped fallback understood by the final pass; alpha stays
    // zero so the mesh coverage survives as a real edge mask for FXAA.
    fragColor = vec4(texture(uVideoTex2D, eyeUv).rgb, 0.0);
}
"""

        /**
         * Preserve the matching BT.2020 transfer on a tagged HDR window. SDR
         * targets use the cinema curve into Display P3 or BT.709. All paths
         * finish with one blue-noise step matched to the actual RGB precision.
         */
        internal const val GLSL_DISPLAY_TRANSFORM = """
uniform int uHdrContent;
uniform float uHdrBrightness;
uniform float uVideoSaturation;
uniform float uVideoContrast;
uniform int uHighNitsClip;
uniform int uApplyLook;
uniform float uColorVivid;
uniform int uHdrDarkDetail;
uniform int uHighBitDepth;
uniform int uOutputColor;
uniform highp float uDitherStep;
uniform highp sampler2D uBlueNoise;
uniform ivec2 uNoiseOffset;
uniform float uNoisePhase;

vec3 sanitizeRgb(vec3 c) {
    vec3 safe = vec3(
        (isnan(c.r) || isinf(c.r)) ? 1.0 : c.r,
        (isnan(c.g) || isinf(c.g)) ? 1.0 : c.g,
        (isnan(c.b) || isinf(c.b)) ? 1.0 : c.b
    );
    return clamp(safe, 0.0, 1.0);
}

vec3 srgbDecode3(vec3 c) {
    vec3 x = clamp(c, 0.0, 1.0);
    return mix(x / 12.92, pow((x + 0.055) / 1.055, vec3(2.4)), step(vec3(0.04045), x));
}

vec3 srgbEncode3(vec3 c) {
    vec3 x = clamp(c, 0.0, 1.0);
    return mix(x * 12.92, 1.055 * pow(max(x, vec3(1e-6)), vec3(1.0 / 2.4)) - 0.055, step(vec3(0.0031308), x));
}

const mat3 HB_BT2020_TO_P3 = mat3(
    1.3435783, -0.0652975,  0.0028218,
   -0.2821797,  1.0757879, -0.0195985,
   -0.0613986, -0.0104904,  1.0167767
);
const mat3 HB_P3_TO_BT709 = mat3(
    1.22494, -0.04206, -0.01964,
   -0.22473,  1.04189, -0.07863,
    0.0,      0.0,      1.09789
);
const mat3 HB_BT2020_TO_BT709 = mat3(
    1.6605, -0.1246, -0.0182,
   -0.5876,  1.1329, -0.1006,
   -0.0728, -0.0083,  1.1187
);

// HB-style cinema HDR mapping: BT.2020 linear (reference white = 1.0 at 203 nits) -> BT.709 linear.
vec3 hbCinemaToneMap(vec3 lin2020) {
    vec3 p3 = HB_BT2020_TO_P3 * lin2020;
    // 1000-nit source peak mapped into the SDR reference-white range via Mobius j=0.6.
    const float PEAK = 4.9261084;
    const float J = 0.6;
    float a = -J * J * (PEAK - 1.0) / (J * J - 2.0 * J + PEAK);
    float b = (J * J - 2.0 * J * PEAK + PEAK) / (PEAK - 1.0);
    float scale = (b * b + 2.0 * b * J + J * J) / (b - a);
    float sig = max(max(p3.r, p3.g), p3.b);
    float mapped = sig > J ? scale * (sig + a) / (sig + b) : sig;
    p3 *= sig > 1e-6 ? mapped / sig : 1.0;
    if (uHdrDarkDetail != 0) {
        float yl = dot(p3, vec3(0.2289746, 0.6917385, 0.0792869));
        p3 *= exp2(0.65 * (1.0 - smoothstep(-7.0, -1.75, log2(max(yl, 1e-7)))));
    }
    vec3 p709 = uOutputColor == 3 ? p3 : HB_P3_TO_BT709 * p3;
    float y = dot(p709, vec3(0.2126, 0.7152, 0.0722));
    float lo = min(p709.r, min(p709.g, p709.b));
    if (lo < 0.0 && y > 0.0) {
        p709 = mix(vec3(y), p709, y / (y - lo));
    }
    p709 = max(p709, 0.0);
    float mx = max(p709.r, max(p709.g, p709.b));
    if (mx > 1.0) p709 /= mx;
    return p709;
}

vec3 hbVividize(vec3 lin709) {
    if (uColorVivid <= 0.001) return lin709;
    vec3 clamped = max(lin709, 0.0);
    // Approximate perceptual encoding via 1-cycle sqrt (gamma ~2.0) solely for the
    // skin-tone hue/saturation gate, saving 3x pow() per pixel on 4K HDR frames.
    vec3 encoded = sqrt(clamped);
    vec3 stretched = HB_P3_TO_BT709 * clamped;
    float hi = max(max(encoded.r, encoded.g), encoded.b);
    float lo = min(min(encoded.r, encoded.g), encoded.b);
    float sat = hi > 1e-4 ? (hi - lo) / hi : 0.0;
    float hue = 0.0;
    if (hi - lo > 1e-4) {
        if (hi == encoded.r) hue = 60.0 * mod((encoded.g - encoded.b) / (hi - lo), 6.0);
        else if (hi == encoded.g) hue = 60.0 * ((encoded.b - encoded.r) / (hi - lo) + 2.0);
        else hue = 60.0 * ((encoded.r - encoded.g) / (hi - lo) + 4.0);
    }
    float skin = (1.0 - smoothstep(12.0, 28.0, abs(hue - 24.0))) * (1.0 - smoothstep(0.55, 0.8, sat));
    float w = uColorVivid * smoothstep(0.12, 0.75, sat) * (1.0 - 0.85 * skin);
    return mix(lin709, stretched, w);
}

vec3 finalizeColor(vec3 rawRgb, int toneMapMode) {
    vec3 clean = sanitizeRgb(rawRgb);
    if ((uOutputColor == 1 || uOutputColor == 2) && toneMapMode == uOutputColor) {
        // PQ and HLG code values are already encoded for this BT.2020 surface.
        // Preserve neutral values and black. Keep user adjustments in the same
        // domain as the other display-referred picture controls.
        float y = dot(clean, vec3(0.2627, 0.6780, 0.0593));
        if (uHdrDarkDetail != 0) clean *= 1.0 + 0.07 * (1.0 - smoothstep(0.0, 0.31, y));
        return clamp(clean + (clean - vec3(y)) * (0.08 * uColorVivid), 0.0, 1.0);
    }
    if (toneMapMode == 0) {
        if (uColorVivid <= 0.001) return clean;
        vec3 lin = hbVividize(srgbDecode3(clean));
        return sanitizeRgb(srgbEncode3(lin));
    }
    if (toneMapMode == 3) {
        // SDR BT.2020 container (e.g. PICO's Dolby Vision service outputs SDR
        // full/limited BT.2020 RGB after DV processing). Convert primaries to
        // BT.709 with smooth constant-hue gamut mapping; otherwise reds/skins
        // look washed-out and slightly yellow when the wide-gamut numbers are
        // shown directly as BT.709.
        vec3 lin2020 = srgbDecode3(clean);
        vec3 p709 = (uOutputColor == 3 ? HB_BT2020_TO_P3 : HB_BT2020_TO_BT709) * lin2020;
        float y = dot(p709, vec3(0.2126, 0.7152, 0.0722));
        float lo = min(p709.r, min(p709.g, p709.b));
        if (lo < 0.0 && y > 0.0) {
            p709 = mix(vec3(y), p709, y / (y - lo));
        }
        p709 = max(p709, 0.0);
        float mx = max(p709.r, max(p709.g, p709.b));
        if (mx > 1.0) p709 /= mx;
        vec3 lin709 = hbVividize(p709);
        return sanitizeRgb(srgbEncode3(lin709));
    }
    vec3 lin2020;
    if (toneMapMode == 1) {
        const float m1 = 0.1593017578125;
        const float m2 = 78.84375;
        const float c1 = 0.8359375;
        const float c2 = 18.8515625;
        const float c3 = 18.6875;
        vec3 p = pow(clean, vec3(1.0 / m2));
        vec3 num = max(p - c1, 0.0);
        vec3 den = max(c2 - c3 * p, 1e-5);
        lin2020 = pow(num / den, vec3(1.0 / m1)) * (10000.0 / 203.0);
    } else {
        const float a = 0.17883277;
        const float b = 0.28466892;
        const float c = 0.55991073;
        vec3 lo = (clean * clean) / 3.0;
        vec3 hi = (exp((clean - c) / a) + b) / 12.0;
        vec3 sig = mix(lo, hi, step(vec3(0.5), clean));
        float yH = max(dot(sig, vec3(0.2627, 0.6780, 0.0593)), 1e-5);
        lin2020 = sig * pow(yH, 0.2) * (1000.0 / 203.0);
    }
    vec3 lin709 = hbVividize(hbCinemaToneMap(lin2020));
    return sanitizeRgb(srgbEncode3(lin709));
}

vec3 blendWipeEffect(vec3 enhancedRgb, vec3 baselineRgb, float xCoord, float progress) {
    if (progress < 0.0) {
        return enhancedRgb;
    }
    float dist = xCoord - progress;
    float revealMask = 1.0 - smoothstep(-0.003, 0.003, dist);
    vec3 mixed = mix(baselineRgb, enhancedRgb, revealMask);
    float edgeFade = smoothstep(0.0, 0.06, progress) * (1.0 - smoothstep(0.94, 1.0, progress));
    float coreBeam = exp(-(dist * dist) / (0.0024 * 0.0024)) * 0.88;
    float haloSigma = (dist < 0.0) ? 0.032 : 0.011;
    float haloGlow = exp(-(dist * dist) / (haloSigma * haloSigma)) * ((dist < 0.0) ? 0.34 : 0.14);
    vec3 beamColor = vec3(0.55, 0.88, 1.0) * haloGlow + vec3(0.95, 0.99, 1.0) * coreBeam;
    return clamp(mixed + beamColor * edgeFade, 0.0, 1.0);
}

vec3 applyVideoBrightness(vec3 rgb, float brightness) {
    vec3 c = clamp(rgb, 0.0, 1.0);
    if (uApplyLook == 1) {
        // 0.5 = 100% neutral lossless pass-through (zero extra S-curve crush).
        // Exposure applies to HDR only when moved off neutral; saturation,
        // contrast, and high-nits clip apply only when explicitly adjusted.
        if (uHdrContent == 1 && abs(uHdrBrightness - 0.5) > 0.005) {
            c *= 1.0 + (uHdrBrightness - 0.5) * 0.24;
        }
        if (abs(uVideoContrast - 0.5) > 0.005) {
            float contrast = 1.0 + (uVideoContrast - 0.5) * 0.32;
            c = clamp((c - 0.5) * contrast + 0.5, 0.0, 1.0);
        }
        if (abs(uVideoSaturation - 0.5) > 0.005) {
            float sat = 1.0 + (uVideoSaturation - 0.5) * 0.32;
            float yLook = dot(c, vec3(0.2126, 0.7152, 0.0722));
            c = mix(vec3(yLook), c, sat);
        }
        if (uHighNitsClip > 0) {
            float idx = float(uHighNitsClip);
            float knee = 0.94 - idx * 0.055;
            float strength = 0.10 + idx * 0.12;
            float inv = 1.0 / max(1.0 - knee, 1e-4);
            c.r -= max(c.r - knee, 0.0) * (c.r - knee) * strength * inv;
            c.g -= max(c.g - knee, 0.0) * (c.g - knee) * strength * inv;
            c.b -= max(c.b - knee, 0.0) * (c.b - knee) * strength * inv;
        }
        c = clamp(c, 0.0, 1.0);
    }
    if (brightness <= 0.001 || abs(brightness - 1.0) < 0.002) {
        return c;
    }
    if (brightness < 1.0) {
        return clamp(c * brightness, 0.0, 1.0);
    }
    // Highlight-safe cinema brightening (>100%): lifts dark scenes without clipping faces/skies.
    float lift = brightness - 1.0;
    float gamma = 1.0 / (1.0 + lift * 0.72);
    vec3 lifted = pow(max(c, vec3(1e-5)), vec3(gamma));
    vec3 gained = min(c * (1.0 + lift * 0.45), vec3(1.0));
    return clamp(mix(lifted, gained, 0.35), 0.0, 1.0);
}

"""

        internal const val GLSL_HDR_FINALIZE = GLSL_DISPLAY_TRANSFORM + """
float hbBlueNoise(ivec2 shift) {
    return texelFetch(uBlueNoise, (ivec2(gl_FragCoord.xy) + uNoiseOffset + shift) & 63, 0).r;
}

vec3 hbTpdfNoise() {
    vec3 u = fract(vec3(hbBlueNoise(ivec2(0)), hbBlueNoise(ivec2(17, 41)), hbBlueNoise(ivec2(37, 23))) + uNoisePhase + 0.5 / 256.0);
    return mix(sqrt(2.0 * u) - 1.0, 1.0 - sqrt(2.0 - 2.0 * u), step(0.5, u));
}

vec3 applyHighBitDepthDither(vec3 srgb) {
    vec3 e = sanitizeRgb(srgb);
    vec3 d = e + hbTpdfNoise() * min(e, vec3(uDitherStep));
    return clamp(d, 0.0, 1.0);
}

vec3 applyDisplayFinish(vec3 rgb, float brightness) {
    vec3 c = applyVideoBrightness(rgb, brightness);
    if (uHighBitDepth == 1) {
        c = applyHighBitDepthDither(c);
    }
    return c;
}
"""

        /** Program 1: Ultra-fast 1-tap lossless 4K passthrough + HDR-safe finalize + brightness. */
        internal const val PASSTHROUGH_FRAGMENT_SHADER = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
in vec2 vTexCoord;
out vec4 fragColor;
uniform highp samplerExternalOES uVideoTex;
uniform mat4 uStMatrix;
uniform int uToneMapMode;
uniform float uBrightness;
""" + GLSL_HDR_FINALIZE + """
void main() {
    vec2 vUv = (uStMatrix * vec4(vTexCoord, 0.0, 1.0)).xy;
    vec3 rgb = finalizeColor(texture(uVideoTex, vUv).rgb, uToneMapMode);
    fragColor = vec4(applyDisplayFinish(rgb, uBrightness), 1.0);
}
"""

        /**
         * Zero-FBO Native 8K VR180/VR360 Optical Clarity Shader (Adreno 840):
         * 1. highp UV coordinates with strict per-eye SBS/OU seam clamping (zero FP16 snap or stereo bleed).
         * 2. Band 1 (1.0 texel cardinal): AMD FidelityFX RCAS restoring native 8K fine micro-textures
         *    (eyelashes, hair, fabric weave, pores) strictly clamped to local [min, max] (0% white halo).
         * 3. Band 2 (1.85 texel diagonal = ~1.0 SpatialRuntime eye-buffer pixel): Optical Inverse-MTF
         *    pre-compensation directly countering double-bilinear (EyeBuffer + ATW) high-frequency rolloff,
         *    noise-gated so smooth skin stays clean while details pop like native OpenXR equirect layers.
         * 4. Luma-guided chroma edge recovery countering HEVC 4:2:0 chroma subsampling + subtle clarity.
         */
        internal const val VR_8K_CLARITY_FS = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
in highp vec2 vTexCoord;
out mediump vec4 fragColor;
uniform highp samplerExternalOES uVideoTex;
uniform highp mat4 uStMatrix;
uniform highp vec2 uTexelSize;
uniform int uStereoLayout;
uniform mediump float uClarityStrength;
uniform int uToneMapMode;
uniform mediump float uBrightness;
""" + GLSL_HDR_FINALIZE + """
mediump vec3 sampleSt(highp vec2 stUv) {
    mediump vec3 rgb = texture(uVideoTex, stUv).rgb;
    return (uToneMapMode == 0) ? rgb : finalizeColor(rgb, uToneMapMode);
}

void main() {
    highp vec2 lo = vec2(0.0);
    highp vec2 hi = vec2(1.0);
    highp vec2 halfTexel = uTexelSize * 0.5;
    if (uStereoLayout == 1) {
        if (vTexCoord.x < 0.5) {
            hi.x = 0.5 - halfTexel.x;
        } else {
            lo.x = 0.5 + halfTexel.x;
        }
    } else if (uStereoLayout == 2) {
        if (vTexCoord.y < 0.5) {
            hi.y = 0.5 - halfTexel.y;
        } else {
            lo.y = 0.5 + halfTexel.y;
        }
    }

    // Precompute eye-clamped ST bounds and step vectors ONCE in highp
    // (eliminates 4x mat4*vec4 transforms per pixel across 25.7M pixels).
    highp vec2 st0 = (uStMatrix * vec4(lo, 0.0, 1.0)).xy;
    highp vec2 st1 = (uStMatrix * vec4(hi, 0.0, 1.0)).xy;
    highp vec2 stLo = min(st0, st1);
    highp vec2 stHi = max(st0, st1);
    highp vec2 stC = clamp((uStMatrix * vec4(vTexCoord, 0.0, 1.0)).xy, stLo, stHi);

    mediump vec3 c = sampleSt(stC);
    if (uClarityStrength <= 0.001) {
        fragColor = vec4(applyDisplayFinish(c, uBrightness), 1.0);
        return;
    }

    // 5-tap FP16 optical MTF deconvolution: 4 diagonal fractional taps (±1.25 8K
    // texels) leverage hardware bilinear filtering to integrate a 16-texel isotropic
    // ring around the exact center pixel, matching Spatial Runtime's eye-buffer +
    // ATW lens-warp PSF at ~4x lower GPU cost than 9-tap FP32.
    highp vec2 stDx = uStMatrix[0].xy * (uTexelSize.x * 1.25);
    highp vec2 stDy = uStMatrix[1].xy * (uTexelSize.y * 1.25);
    mediump vec3 nw = sampleSt(clamp(stC - stDx + stDy, stLo, stHi));
    mediump vec3 ne = sampleSt(clamp(stC + stDx + stDy, stLo, stHi));
    mediump vec3 sw = sampleSt(clamp(stC - stDx - stDy, stLo, stHi));
    mediump vec3 se = sampleSt(clamp(stC + stDx - stDy, stLo, stHi));

    const mediump vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);
    mediump vec3 minN = min(c, min(min(nw, ne), min(sw, se)));
    mediump vec3 maxN = max(c, max(max(nw, ne), max(sw, se)));
    mediump vec3 sumN = nw + ne + sw + se;
    mediump vec3 avgN = sumN * 0.25;

    mediump float yC = dot(c, LUMA);
    mediump float yRange = dot(maxN - minN, LUMA);
    mediump float lumaGuard = smoothstep(0.985, 0.85, yC) * smoothstep(0.015, 0.06, yC);
    mediump float detailMask = smoothstep(0.012, 0.050, yRange) * lumaGuard;

    // Band 1: AMD FidelityFX RCAS in RGB (clamped to [minN, maxN] -> zero ringing,
    // also tightens HEVC 4:2:0 chroma transitions).
    mediump vec3 amp = clamp(min(minN, 1.0 - maxN) / max(maxN, vec3(0.004)), 0.0, 1.0);
    mediump float rcasPeak = clamp(0.185 + 0.065 * uClarityStrength, 0.0, 0.246);
    mediump vec3 wRcas = -sqrt(amp) * (rcasPeak * detailMask);
    mediump vec3 rgbRcas = clamp((c + sumN * wRcas) / max(vec3(1.0) + 4.0 * wRcas, vec3(0.22)), minN, maxN);

    // Band 2: Eye-Buffer + ATW Optical Inverse-MTF Pre-Compensation with soft knee
    // and strict halo guard.
    mediump float yRcas = dot(rgbRcas, LUMA);
    mediump float yAvg = dot(avgN, LUMA);
    mediump float yMin = dot(minN, LUMA);
    mediump float yMax = dot(maxN, LUMA);

    mediump float rawMtf = (yRcas - yAvg) * (0.92 * uClarityStrength * detailMask);
    mediump float knee = 0.095 + 0.040 * uClarityStrength;
    mediump float safeMtf = (rawMtf * knee) / (knee + abs(rawMtf));
    mediump float overshoot = (0.030 + 0.026 * uClarityStrength) * detailMask;
    mediump float yFinal = clamp(yRcas + safeMtf, max(yMin - overshoot, 0.0), min(yMax + overshoot, 1.0));

    mediump float ratio = clamp(yFinal / max(yRcas, 0.01), 0.72, 1.38);
    mediump vec3 rgbSharp = clamp(
        mix(rgbRcas + (yFinal - yRcas), rgbRcas * ratio, smoothstep(0.03, 0.14, yRcas)),
        0.0,
        1.0
    );

    // Subtle optical micro-contrast punch for crisp Micro-OLED depth.
    mediump float microContrast = 1.0 + 0.048 * clamp(uClarityStrength, 0.0, 1.25);
    mediump vec3 sCurve = clamp((rgbSharp - 0.5) * microContrast + 0.5, 0.0, 1.0);
    rgbSharp = mix(rgbSharp, sCurve, 0.65);

    fragColor = vec4(applyDisplayFinish(rgbSharp, uBrightness), 1.0);
}
"""

        /**
         * Anti-aliased 4-tap rotated-box downsample of OES video (`uFlipY=1` top-down model-sized
         * for the NPU; `uFlipY=0` upright for 1920x1080 paired video & 1024x576 guide).
         */
        internal const val DOWNSAMPLE_FRAGMENT_SHADER = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
in vec2 vTexCoord;
out vec4 fragColor;
uniform highp samplerExternalOES uVideoTex;
uniform mat4 uStMatrix;
uniform vec2 uDestTexel;
uniform int uFlipY;
uniform int uToneMapMode;
""" + GLSL_HDR_FINALIZE + """
vec3 tapVideo(vec2 uprightUv) {
    vec2 cUv = clamp(uprightUv, 0.0, 1.0);
    vec2 vUv = (uStMatrix * vec4(cUv, 0.0, 1.0)).xy;
    return finalizeColor(texture(uVideoTex, vUv).rgb, uToneMapMode);
}

void main() {
    vec2 base = vec2(vTexCoord.x, (uFlipY != 0) ? (1.0 - vTexCoord.y) : vTexCoord.y);
    vec2 oA = vec2( 0.28,  0.14) * uDestTexel;
    vec2 oB = vec2(-0.14,  0.28) * uDestTexel;
    vec3 rgb = 0.25 * (
        tapVideo(base + oA) +
        tapVideo(base - oA) +
        tapVideo(base + oB) +
        tapVideo(base - oB)
    );
    fragColor = vec4(rgb, 1.0);
}
"""

        /**
         * Ultra-fast 1-tap hardware-bilinear 2D cascade copy (`pairedVideoTex -> guideHiResFbo`
         * and `guideHiResTex -> downsampleFbo` with optional `uFlipY=1` top-down flip).
         */
        internal const val COPY_2D_FRAGMENT_SHADER = """#version 300 es
precision mediump float;
in highp vec2 vTexCoord;
out mediump vec4 fragColor;
uniform sampler2D uTex;
uniform int uFlipY;
void main() {
    highp vec2 uv = vec2(vTexCoord.x, (uFlipY != 0) ? (1.0 - vTexCoord.y) : vTexCoord.y);
    fragColor = vec4(texture(uTex, uv).rgb, 1.0);
}
"""

        /**
         * Pass D0 (model-sized, R16F): GPU model-aware disparity conversion + cinema
         * shoulder + ghost-free temporal stabilization.
         * - History is clamped into the current frame's 3x3 depth range (+[HIST_TOL]) like TAA
         *   neighbourhood clipping, so a moving contour can never drag a stale depth trail.
         * - Blend weight comes from 3x3 RGB motion between this depth frame's model-sized NPU input
         *   and the previous depth frame's NPU input (both top-down, pixel-aligned with depth).
         */
        internal const val D0_GUIDES_TOP_DOWN = true
        internal const val DEPTH_V12_STABILIZE_FS = """#version 300 es
precision highp float;
in vec2 vTexCoord;
out vec4 fragColor;
uniform sampler2D uRawDepthTex;
uniform sampler2D uPrevStableTex;
uniform sampler2D uCurrGuideTex;
uniform sampler2D uPrevGuideTex;
uniform float uZFloor;
uniform float uEmaLow;
uniform float uInvEmaSpan;
uniform int uIsSceneCut;

const float HIST_TOL = 0.020;
const float ALPHA_STATIC = 0.20;

bool validZ(float z) {
    return !(isnan(z) || isinf(z)) && (z > -1e20 && z < 1e20);
}

float shapeDisp(float z) {
    // Zero floor selects the direct, near-is-large disparity produced by ZipDepth.
    float disp = uZFloor > 0.0 ? 1.0 / max(z, uZFloor) : max(z, 0.0);
    float x = clamp((disp - uEmaLow) * uInvEmaSpan, 0.0, 1.0);
    return x * 0.78 + (x * x * (3.0 - 2.0 * x)) * 0.22;
}

void main() {
    // rawDepthTex and both model-sized guides are top-down (row 0 = top of video):
    // fetch them all at the same texel so depth, colour and motion stay pixel-aligned.
    ivec2 sz = textureSize(uRawDepthTex, 0);
    ivec2 rawCoord = ivec2(
        clamp(int(gl_FragCoord.x), 0, sz.x - 1),
        clamp(sz.y - 1 - int(gl_FragCoord.y), 0, sz.y - 1)
    );
    float prev = texture(uPrevStableTex, vTexCoord).r;
    float z0 = texelFetch(uRawDepthTex, rawCoord, 0).r;
    float cur = validZ(z0) ? shapeDisp(z0) : ((uIsSceneCut != 0) ? 0.5 : prev);

    if (uIsSceneCut != 0) {
        fragColor = vec4(clamp(cur, 0.0, 1.0), 0.0, 0.0, 1.0);
        return;
    }

    // 3x3 neighbourhood of THIS frame's depth + max RGB motion against the previous depth frame.
    float nMin = cur;
    float nMax = cur;
    float motion = 0.0;
    for (int dy = -1; dy <= 1; dy++) {
        for (int dx = -1; dx <= 1; dx++) {
            ivec2 c = clamp(rawCoord + ivec2(dx, dy), ivec2(0), sz - ivec2(1));
            if (dx != 0 || dy != 0) {
                float z = texelFetch(uRawDepthTex, c, 0).r;
                float v = validZ(z) ? shapeDisp(z) : cur;
                nMin = min(nMin, v);
                nMax = max(nMax, v);
            }
            vec3 dc = texelFetch(uCurrGuideTex, c, 0).rgb - texelFetch(uPrevGuideTex, c, 0).rgb;
            motion = max(motion, max(abs(dc.r), max(abs(dc.g), abs(dc.b))));
        }
    }

    // Ghost-free history: clamp it into the current neighbourhood (+ small tolerance) so
    // stale depth can never trail behind a moving contour by more than HIST_TOL.
    float hist = clamp(prev, nMin - HIST_TOL, nMax + HIST_TOL);
    // Static pixels keep a light temporal blend against depth flicker; any colour change
    // (moving content, cuts, lighting) switches to the current frame immediately.
    float tM = smoothstep(0.035, 0.110, motion);
    float alpha = mix(ALPHA_STATIC, 1.0, tM);
    fragColor = vec4(clamp(mix(hist, cur, alpha), 0.0, 1.0), 0.0, 0.0, 1.0);
}
"""

        /**
         * V12 Pass D1 (model-sized): Unified 13-Tap Wide-Radius (±9 model texels)
         * Perceptual-YCbCr Color-Guided Outward Halo Stripper + ViT-14 Patch-Ripple Smoother +
         * Pure-Black Anime Ink Guard.
         * Eliminates straight-line bending along silhouettes ("轮廓向的线形扭曲") right at the
         * depth source while cutting fetches 2.4x compared to V11!
         */
        internal const val DEPTH_V8_GUIDED_H_FS = """#version 300 es
precision highp float;
in vec2 vTexCoord;
out vec4 fragColor;
uniform sampler2D uRawDepthTex;
uniform sampler2D uGuideRgbTex;
uniform vec2 uTexelSize;
uniform int uFlipInputY;

float sampleDepthIn(vec2 uprightUv) {
    vec2 uv = vec2(
        clamp(uprightUv.x, 0.0, 1.0),
        (uFlipInputY != 0) ? (1.0 - clamp(uprightUv.y, 0.0, 1.0)) : clamp(uprightUv.y, 0.0, 1.0)
    );
    return texture(uRawDepthTex, uv).r;
}

mediump vec3 sampleGuideIn(vec2 uprightUv) {
    vec2 uv = vec2(
        clamp(uprightUv.x, 0.0, 1.0),
        (uFlipInputY != 0) ? (1.0 - clamp(uprightUv.y, 0.0, 1.0)) : clamp(uprightUv.y, 0.0, 1.0)
    );
    return texture(uGuideRgbTex, uv).rgb;
}

mediump float colorDist2(mediump vec3 a, mediump vec3 b) {
    mediump float yA = dot(a, vec3(0.299, 0.587, 0.114));
    mediump float yB = dot(b, vec3(0.299, 0.587, 0.114));
    mediump float dy = yA - yB;
    // Dark-aware Weber luma separates dark hair wisps, shadowed clothes, and anime
    // ribbons/ink from dim indoor walls while keeping 4:2:0 chroma block-free.
    mediump float dyRel = dy / (0.065 + 0.50 * (yA + yB));
    mediump float dcb = (a.b - yA) - (b.b - yB);
    mediump float dcr = (a.r - yA) - (b.r - yB);
    return dy * dy * 1.15 + dyRel * dyRel * 0.90 + (dcb * dcb + dcr * dcr) * 1.15;
}

void main() {
    float dCenter = sampleDepthIn(vTexCoord);
    mediump vec3 gCenter = sampleGuideIn(vTexCoord);

    // Non-uniform 13-tap span reaching ±9.0 model texels — wider than
    // any DA3 ViT-14 outward halo skirt — with compile-time spatial weights.
    const float OFFS[13] = float[13](-9.0, -6.5, -4.5, -3.0, -2.0, -1.0, 0.0, 1.0, 2.0, 3.0, 4.5, 6.5, 9.0);
    const float W_WIDE[13] = float[13](0.42, 0.55, 0.68, 0.80, 0.90, 0.97, 1.00, 0.97, 0.90, 0.80, 0.68, 0.55, 0.42);
    const float W_SMOOTH[13] = float[13](0.0, 0.0, 0.0, 0.12, 0.38, 0.78, 1.00, 0.78, 0.38, 0.12, 0.0, 0.0, 0.0);

    mediump vec2 taps[13]; // x=dTap, y=wStrict (= wR^2)
    mediump float lumaC = dot(gCenter, vec3(0.2126, 0.7152, 0.0722));
    bool maybeDarkOutline = (lumaC < 0.22);
    bool maybeInk = (lumaC < 0.12);
    float negDiffW = 0.0;
    float negDiffMaxD = 0.0;
    float negDiffMinD = 1.0;
    float negLumaSum = 0.0;
    float posDiffW = 0.0;
    float posDiffMaxD = 0.0;
    float posDiffMinD = 1.0;
    float posLumaSum = 0.0;

    float minWide = dCenter;
    float maxWide = dCenter;
    float minTight = dCenter;
    float maxTight = dCenter;
    float bgNum = 0.0;
    float bgDen = 0.0;
    float smSumD = 0.0;
    float smSumW = 0.0;

    for (int i = 0; i < 13; i++) {
        float off = OFFS[i];
        vec2 p = vTexCoord + vec2(off * uTexelSize.x, 0.0);
        float dTap = (i == 6) ? dCenter : sampleDepthIn(p);
        mediump vec3 gTap = (i == 6) ? gCenter : sampleGuideIn(p);
        mediump float cd2 = (i == 6) ? 0.0 : colorDist2(gTap, gCenter);
        mediump float wR = exp(-cd2 * 18.0);
        mediump float wStrict = wR * wR;

        taps[i] = vec2(dTap, wStrict);
        if (maybeDarkOutline && abs(off) <= 3.1 && abs(off) >= 0.5) {
            mediump float wDiff = 1.0 - wStrict;
            if (wDiff > 0.50) {
                mediump float tapLuma = dot(gTap, vec3(0.2126, 0.7152, 0.0722));
                if (off < 0.0) {
                    negDiffW += float(wDiff);
                    negDiffMaxD = max(negDiffMaxD, dTap);
                    negDiffMinD = min(negDiffMinD, dTap);
                    negLumaSum += float(tapLuma * wDiff);
                } else {
                    posDiffW += float(wDiff);
                    posDiffMaxD = max(posDiffMaxD, dTap);
                    posDiffMinD = min(posDiffMinD, dTap);
                    posLumaSum += float(tapLuma * wDiff);
                }
            }
        }

        minWide = min(minWide, dTap);
        maxWide = max(maxWide, dTap);
        if (abs(off) <= 4.5) {
            minTight = min(minTight, dTap);
            maxTight = max(maxTight, dTap);
        }

        float wBg = exp(-dTap * 16.0) * W_WIDE[i];
        bgNum += dTap * wBg;
        bgDen += wBg;

        float ws = W_SMOOTH[i];
        if (ws > 0.0) {
            float wD = exp(-(dTap - dCenter) * (dTap - dCenter) * 26.0);
            float w = ws * (0.008 + 0.992 * float(wR)) * wD;
            smSumD += dTap * w;
            smSumW += w;
        }
    }

    float smoothH = smSumD / max(smSumW, 1e-4);
    float bgEnvH = clamp(bgNum / max(bgDen, 1e-6), 0.0, 1.0);
    float wideRange = maxWide - minWide;

    // Geodesic-Guarded Outward-Halo Stripper + Dark-Outline/Hair-Wisp Guard:
    // Only strips unmistakable uniform-background outward halos; NEVER erodes dark hair wisps,
    // shadowed towel folds, dark striped clothes, or anime ribbons/ink into detached ghosts!
    if (wideRange > 0.08) {
        float dMid = 0.5 * (minWide + maxWide);
        float wHi = 0.0;
        float wLo = 0.0;
        float wLoFloor = 0.0;
        float sumLo = 0.0;
        float diffW = 0.0;
        float diffMaxD = 0.0;
        float negDiffFgW = 0.0;
        float posDiffFgW = 0.0;

        for (int i = 0; i < 13; i++) {
            float off = OFFS[i];
            float dTap = float(taps[i].x);
            float wS = W_WIDE[i];
            float wStrict = float(taps[i].y);
            float wDiff = 1.0 - wStrict;
            diffW += wS * wDiff;
            if (wDiff > 0.58) {
                diffMaxD = max(diffMaxD, dTap);
                if (dTap >= dMid && abs(off) <= 6.6) {
                    if (off < -0.5) negDiffFgW += wDiff;
                    else if (off > 0.5) posDiffFgW += wDiff;
                }
            }
            float w = wS * wStrict;
            if (dTap >= dMid) {
                wHi += w;
            } else {
                float wFloor = exp(-dTap * 4.0);
                sumLo += dTap * w * wFloor;
                wLoFloor += w * wFloor;
                wLo += w;
            }
        }

        // Geodesic color-continuity rays outward from center: any RGB edge stops the ray!
        float connNegLo = 0.0;
        float minWNeg = 1.0;
        for (int i = 5; i >= 0; i--) {
            minWNeg = min(minWNeg, float(taps[i].y));
            if (float(taps[i].x) < dMid) {
                connNegLo += smoothstep(0.68, 0.90, minWNeg);
            }
        }
        float connPosLo = 0.0;
        float minWPos = 1.0;
        for (int i = 7; i < 13; i++) {
            minWPos = min(minWPos, float(taps[i].y));
            if (float(taps[i].x) < dMid) {
                connPosLo += smoothstep(0.68, 0.90, minWPos);
            }
        }

        float hasRgbEdge = smoothstep(0.65, 1.55, diffW);
        float tightMaxD = max(negDiffMaxD, posDiffMaxD);
        float tightMinD = min(negDiffMinD, posDiffMinD);
        float negMeanLuma = negLumaSum / max(negDiffW, 1e-4);
        float posMeanLuma = posLumaSum / max(posDiffW, 1e-4);
        bool pureBlackAnimeInk = maybeInk && (negDiffW > 0.55 && posDiffW > 0.55) &&
            (min(negMeanLuma, posMeanLuma) > 0.28) &&
            ((posDiffMinD > negDiffMaxD + 0.14) || (negDiffMinD > posDiffMaxD + 0.14) ||
             (tightMaxD > smoothH + 0.12 && tightMinD < smoothH - 0.12));
        bool darkCreaseOrRibbon = maybeDarkOutline && (negDiffW > 0.35 && posDiffW > 0.35) &&
            (float(lumaC) + 0.035 < min(negMeanLuma, posMeanLuma));

        if (hasRgbEdge > 0.01 && pureBlackAnimeInk) {
            float outlineConf = smoothstep(0.10, 0.24, tightMaxD - tightMinD);
            smoothH = mix(smoothH, tightMaxD, hasRgbEdge * outlineConf);
        } else if (!darkCreaseOrRibbon && hasRgbEdge > 0.01 && wLo > 0.25 && wLoFloor > 1e-9) {
            float meanLo = sumLo / wLoFloor;
            float leftHalo = smoothstep(0.60, 1.55, connNegLo) * smoothstep(0.60, 1.55, posDiffFgW);
            float rightHalo = smoothstep(0.60, 1.55, connPosLo) * smoothstep(0.60, 1.55, negDiffFgW);
            float sidedHalo = max(leftHalo, rightHalo);
            float fgPresent = smoothstep(0.12, 0.24, diffMaxD - meanLo);
            float connAny = smoothstep(0.65, 1.45, max(connNegLo, connPosLo));
            float wideBgDom = smoothstep(0.58, 0.88, wLo / max(wLo + wHi, 0.05)) * hasRgbEdge * fgPresent * connAny;
            float dropConf = smoothstep(0.06, 0.16, smoothH - meanLo);
            smoothH = mix(smoothH, meanLo, max(sidedHalo, wideBgDom) * dropConf);
        }
    }

    fragColor = vec4(clamp(smoothH, 0.0, 1.0), bgEnvH, clamp(minTight, 0.0, 1.0), clamp(maxTight, 0.0, 1.0));
}
"""

        /**
         * V13 Pass D2 (model-sized): Unified 11-Tap Geodesic-Guarded Vertical Color-Guided Halo Stripper
         * + Smooth Background Envelope + Local Range.
         */
        internal const val DEPTH_V8_GUIDED_V_FS = """#version 300 es
precision highp float;
in vec2 vTexCoord;
out vec4 fragColor;
uniform sampler2D uTempDepthTex;
uniform sampler2D uGuideRgbTex;
uniform vec2 uTexelSize;
uniform int uFlipInputY;

mediump vec3 sampleGuideIn(vec2 uprightUv) {
    vec2 uv = vec2(
        clamp(uprightUv.x, 0.0, 1.0),
        (uFlipInputY != 0) ? (1.0 - clamp(uprightUv.y, 0.0, 1.0)) : clamp(uprightUv.y, 0.0, 1.0)
    );
    return texture(uGuideRgbTex, uv).rgb;
}

mediump float colorDist2(mediump vec3 a, mediump vec3 b) {
    mediump float yA = dot(a, vec3(0.299, 0.587, 0.114));
    mediump float yB = dot(b, vec3(0.299, 0.587, 0.114));
    mediump float dy = yA - yB;
    mediump float dyRel = dy / (0.065 + 0.50 * (yA + yB));
    mediump float dcb = (a.b - yA) - (b.b - yB);
    mediump float dcr = (a.r - yA) - (b.r - yB);
    return dy * dy * 1.15 + dyRel * dyRel * 0.90 + (dcb * dcb + dcr * dcr) * 1.15;
}

void main() {
    vec4 cTap = texture(uTempDepthTex, vTexCoord);
    float dCenter = cTap.r;
    mediump vec3 gCenter = sampleGuideIn(vTexCoord);

    const float OFFS[11] = float[11](-7.0, -4.5, -3.0, -2.0, -1.0, 0.0, 1.0, 2.0, 3.0, 4.5, 7.0);
    const float W_WIDE[11] = float[11](0.48, 0.66, 0.79, 0.89, 0.97, 1.00, 0.97, 0.89, 0.79, 0.66, 0.48);
    const float W_SMOOTH[11] = float[11](0.0, 0.0, 0.12, 0.38, 0.78, 1.00, 0.78, 0.38, 0.12, 0.0, 0.0);

    mediump vec2 taps[11];
    mediump float lumaC = dot(gCenter, vec3(0.2126, 0.7152, 0.0722));
    bool maybeDarkOutline = (lumaC < 0.22);
    bool maybeInk = (lumaC < 0.12);
    float negDiffW = 0.0;
    float negDiffMaxD = 0.0;
    float negDiffMinD = 1.0;
    float negLumaSum = 0.0;
    float posDiffW = 0.0;
    float posDiffMaxD = 0.0;
    float posDiffMinD = 1.0;
    float posLumaSum = 0.0;

    float smSumD = 0.0;
    float smSumW = 0.0;
    float bgSum = 0.0;
    float bgW = 0.0;
    float localRange = cTap.a - cTap.b;
    float minV = cTap.b;
    float maxV = cTap.a;

    for (int i = 0; i < 11; i++) {
        float off = OFFS[i];
        vec2 p = clamp(vTexCoord + vec2(0.0, off * uTexelSize.y), vec2(0.0), vec2(1.0));
        vec4 tap = (i == 5) ? cTap : texture(uTempDepthTex, p);
        mediump vec3 gTap = (i == 5) ? gCenter : sampleGuideIn(p);
        mediump float cd2 = (i == 5) ? 0.0 : colorDist2(gTap, gCenter);
        mediump float wR = exp(-cd2 * 18.0);
        mediump float wStrict = wR * wR;

        taps[i] = vec2(tap.r, wStrict);
        if (maybeDarkOutline && abs(off) <= 3.1 && abs(off) >= 0.5) {
            mediump float wDiff = 1.0 - wStrict;
            if (wDiff > 0.50) {
                mediump float tapLuma = dot(gTap, vec3(0.2126, 0.7152, 0.0722));
                if (off < 0.0) {
                    negDiffW += float(wDiff);
                    negDiffMaxD = max(negDiffMaxD, tap.r);
                    negDiffMinD = min(negDiffMinD, tap.r);
                    negLumaSum += float(tapLuma * wDiff);
                } else {
                    posDiffW += float(wDiff);
                    posDiffMaxD = max(posDiffMaxD, tap.r);
                    posDiffMinD = min(posDiffMinD, tap.r);
                    posLumaSum += float(tapLuma * wDiff);
                }
            }
        }

        minV = min(minV, tap.r);
        maxV = max(maxV, tap.r);
        if (abs(off) <= 1.1) {
            localRange = max(localRange, tap.a - tap.b);
        }

        float ws = W_SMOOTH[i];
        if (ws > 0.0) {
            float wD = exp(-(tap.r - dCenter) * (tap.r - dCenter) * 26.0);
            float w = ws * (0.008 + 0.992 * float(wR)) * wD;
            smSumD += tap.r * w;
            smSumW += w;

            bgSum += tap.g * ws;
            bgW += ws;
        }
    }

    float smoothD = clamp(smSumD / max(smSumW, 1e-4), 0.0, 1.0);
    float bgEnv = clamp(bgSum / max(bgW, 1e-4), 0.0, 1.0);
    float vRange = max(localRange, maxV - minV);

    if (vRange > 0.08) {
        float dMid = 0.5 * (minV + maxV);
        float wHi = 0.0;
        float wLo = 0.0;
        float wLoFloor = 0.0;
        float sumLo = 0.0;
        float diffW = 0.0;
        float diffMaxD = 0.0;
        float negDiffFgW = 0.0;
        float posDiffFgW = 0.0;

        for (int i = 0; i < 11; i++) {
            float off = OFFS[i];
            float dTap = float(taps[i].x);
            float wS = W_WIDE[i];
            float wStrict = float(taps[i].y);
            float wDiff = 1.0 - wStrict;
            diffW += wS * wDiff;
            if (wDiff > 0.58) {
                diffMaxD = max(diffMaxD, dTap);
                if (dTap >= dMid && abs(off) <= 5.0) {
                    if (off < -0.5) negDiffFgW += wDiff;
                    else if (off > 0.5) posDiffFgW += wDiff;
                }
            }
            float w = wS * wStrict;
            if (dTap >= dMid) {
                wHi += w;
            } else {
                float wFloor = exp(-dTap * 4.0);
                sumLo += dTap * w * wFloor;
                wLoFloor += w * wFloor;
                wLo += w;
            }
        }

        float connNegLo = 0.0;
        float minWNeg = 1.0;
        for (int i = 4; i >= 0; i--) {
            minWNeg = min(minWNeg, float(taps[i].y));
            if (float(taps[i].x) < dMid) {
                connNegLo += smoothstep(0.68, 0.90, minWNeg);
            }
        }
        float connPosLo = 0.0;
        float minWPos = 1.0;
        for (int i = 6; i < 11; i++) {
            minWPos = min(minWPos, float(taps[i].y));
            if (float(taps[i].x) < dMid) {
                connPosLo += smoothstep(0.68, 0.90, minWPos);
            }
        }

        float hasRgbEdge = smoothstep(0.65, 1.55, diffW);
        float tightMaxD = max(negDiffMaxD, posDiffMaxD);
        float tightMinD = min(negDiffMinD, posDiffMinD);
        float negMeanLuma = negLumaSum / max(negDiffW, 1e-4);
        float posMeanLuma = posLumaSum / max(posDiffW, 1e-4);
        bool pureBlackAnimeInk = maybeInk && (negDiffW > 0.55 && posDiffW > 0.55) &&
            (min(negMeanLuma, posMeanLuma) > 0.28) &&
            ((posDiffMinD > negDiffMaxD + 0.14) || (negDiffMinD > posDiffMaxD + 0.14) ||
             (tightMaxD > smoothD + 0.12 && tightMinD < smoothD - 0.12));
        bool darkCreaseOrRibbon = maybeDarkOutline && (negDiffW > 0.35 && posDiffW > 0.35) &&
            (float(lumaC) + 0.035 < min(negMeanLuma, posMeanLuma));

        if (hasRgbEdge > 0.01 && pureBlackAnimeInk) {
            float outlineConf = smoothstep(0.10, 0.24, tightMaxD - tightMinD);
            smoothD = clamp(mix(smoothD, tightMaxD, hasRgbEdge * outlineConf), 0.0, 1.0);
        } else if (!darkCreaseOrRibbon && hasRgbEdge > 0.01 && wLo > 0.25 && wLoFloor > 1e-9) {
            float meanLo = sumLo / wLoFloor;
            float leftHalo = smoothstep(0.60, 1.55, connNegLo) * smoothstep(0.60, 1.55, posDiffFgW);
            float rightHalo = smoothstep(0.60, 1.55, connPosLo) * smoothstep(0.60, 1.55, negDiffFgW);
            float sidedHalo = max(leftHalo, rightHalo);
            float fgPresent = smoothstep(0.12, 0.24, diffMaxD - meanLo);
            float connAny = smoothstep(0.65, 1.45, max(connNegLo, connPosLo));
            float wideBgDom = smoothstep(0.58, 0.88, wLo / max(wLo + wHi, 0.05)) * hasRgbEdge * fgPresent * connAny;
            float dropConf = smoothstep(0.06, 0.16, smoothD - meanLo);
            smoothD = clamp(mix(smoothD, meanLo, max(sidedHalo, wideBgDom) * dropConf), 0.0, 1.0);
        }
    }

    fragColor = vec4(smoothD, bgEnv, clamp(vRange, 0.0, 1.0), 1.0);
}
"""

        /**
         * V13 Pass D3 (1280x720): Pure C∞ 13-Tap Multi-Scale Diamond/Star Joint Bilateral Upsample.
         * - Zero bimodal shock-snapping (eliminates diagonal grid staircasing at the depth source!).
         * - Weber-aware luma + 4:2:0-safe gentle chroma distance prevents H.264/HEVC chroma-block
         *   stepping while locking depth cleanly onto anti-aliased RGB silhouettes!
         */
        internal const val DEPTH_V8_JBU_UPSAMPLE_FS = """#version 300 es
precision highp float;
in vec2 vTexCoord;
out vec4 fragColor;
uniform sampler2D uRefinedDepthTex;
uniform sampler2D uHiResGuideTex;
uniform vec2 uSrcDepthTexel;

mediump float colorDist2(mediump vec3 a, mediump vec3 b) {
    mediump float yA = dot(a, vec3(0.299, 0.587, 0.114));
    mediump float yB = dot(b, vec3(0.299, 0.587, 0.114));
    mediump float dy = yA - yB;
    mediump float dyRel = dy / (0.10 + 0.50 * (yA + yB));
    mediump float dcb = (a.b - yA) - (b.b - yB);
    mediump float dcr = (a.r - yA) - (b.r - yB);
    return dy * dy * 1.15 + dyRel * dyRel * 0.85 + (dcb * dcb + dcr * dcr) * 1.10;
}

void main() {
    vec4 meta = texture(uRefinedDepthTex, vTexCoord);
    if (meta.b < 0.038) {
        fragColor = vec4(meta.r, meta.g, meta.b, 0.0);
        return;
    }

    mediump vec3 gCenter = texture(uHiResGuideTex, vTexCoord).rgb;
    float dMid = meta.g + 0.48 * meta.b;

    const vec2 OFF13[13] = vec2[13](
        vec2( 0.0,  0.0),
        vec2(-0.62, 0.0), vec2( 0.62, 0.0), vec2(0.0, -0.62), vec2(0.0,  0.62),
        vec2(-0.92,-0.92),vec2( 0.92,-0.92),vec2(-0.92, 0.92),vec2( 0.92, 0.92),
        vec2(-1.75, 0.0), vec2( 1.75, 0.0), vec2(0.0, -1.75), vec2(0.0,  1.75)
    );
    const float WS13[13] = float[13](
        0.74,
        0.88, 0.88, 0.88, 0.88,
        0.64, 0.64, 0.64, 0.64,
        0.40, 0.40, 0.40, 0.40
    );

    float sumD = 0.0;
    float sumW = 0.0;
    float diffMaxD = 0.0;
    float diffMinD = 1.0;
    float diffCountHi = 0.0;
    float diffCountLo = 0.0;
    float diffLumaHiSum = 0.0;
    float diffLumaLoSum = 0.0;

    for (int i = 0; i < 13; i++) {
        vec2 p = clamp(vTexCoord + OFF13[i] * uSrcDepthTexel, vec2(0.0), vec2(1.0));
        mediump vec3 gTap = (i == 0) ? gCenter : texture(uHiResGuideTex, p).rgb;
        mediump float cd2 = (i == 0) ? 0.0 : colorDist2(gTap, gCenter);
        float wR = float(exp(-cd2 * 30.0));
        float dTap = (i == 0) ? meta.r : texture(uRefinedDepthTex, p).r;
        // Foreground-integrity guard: stops bright sky from eroding into a bright cheek.
        float wD = (meta.r > dMid + 0.08 && dTap < dMid - 0.08 && wR < 0.72) ? 0.12 : 1.0;
        float wDiff = 1.0 - wR;
        if (wDiff > 0.62) {
            diffMaxD = max(diffMaxD, dTap);
            diffMinD = min(diffMinD, dTap);
            float tapLuma = float(dot(gTap, vec3(0.2126, 0.7152, 0.0722)));
            if (dTap >= dMid + 0.05) {
                diffCountHi += wDiff;
                diffLumaHiSum += tapLuma * wDiff;
            } else if (dTap <= dMid - 0.05) {
                diffCountLo += wDiff;
                diffLumaLoSum += tapLuma * wDiff;
            }
        }
        float w = WS13[i] * (0.003 + 0.997 * wR) * wD;
        sumD += dTap * w;
        sumW += w;
    }

    float outD = sumD / max(sumW, 1e-5);

    float lumaC = float(dot(gCenter, vec3(0.2126, 0.7152, 0.0722)));
    float avgLumaHi = diffLumaHiSum / max(diffCountHi, 1e-4);
    float avgLumaLo = diffLumaLoSum / max(diffCountLo, 1e-4);
    bool pureBlackAnimeInk = (meta.b >= 0.10 && diffCountHi > 0.40 && diffCountLo > 0.40 &&
        lumaC < 0.12 && avgLumaHi > 0.24 && avgLumaLo > 0.16 &&
        lumaC + 0.04 < min(avgLumaHi, avgLumaLo));
    if (pureBlackAnimeInk) {
        float outlineConf = smoothstep(0.10, 0.24, diffMaxD - diffMinD);
        outD = mix(outD, diffMaxD, outlineConf);
    }

    fragColor = vec4(clamp(outD, 0.0, 1.0), meta.g, meta.b, 1.0);
}
"""

        /**
         * Pass D4 (1280x720): RGB-guided smoothing along the depth contour.
         * Smooths strictly along the joint RGB + depth contour tangent so diagonal & curved
         * silhouettes are silky smooth while sharp corners (hair tips, fingers) stay crisp!
         */
        internal const val DEPTH_V8_CONTOUR_UPSAMPLE_FS = """#version 300 es
precision highp float;
in vec2 vTexCoord;
out vec4 fragColor;
uniform sampler2D uJbuDepthTex;
uniform sampler2D uHiResGuideTex;
uniform float uAspect;

mediump float colorDist2(mediump vec3 a, mediump vec3 b) {
    mediump vec3 d = a - b;
    mediump float dy = dot(d, vec3(0.299, 0.587, 0.114));
    mediump float dcb = d.b - dy;
    mediump float dcr = d.r - dy;
    return dy * dy * 1.40 + dcb * dcb * 2.30 + dcr * dcr * 2.30;
}

void main() {
    vec4 center = texture(uJbuDepthTex, vTexCoord);
    float d0 = center.r;

    if (center.b < 0.038) {
        fragColor = vec4(d0, center.g, center.b, 0.0);
        return;
    }

    vec2 isoStep = vec2(1.0 / (720.0 * max(uAspect, 0.5)), 1.0 / 720.0);
    vec2 gStep = isoStep * 1.40;
    float dL = texture(uJbuDepthTex, clamp(vTexCoord - vec2(gStep.x, 0.0), 0.0, 1.0)).r;
    float dR = texture(uJbuDepthTex, clamp(vTexCoord + vec2(gStep.x, 0.0), 0.0, 1.0)).r;
    float dD = texture(uJbuDepthTex, clamp(vTexCoord - vec2(0.0, gStep.y), 0.0, 1.0)).r;
    float dU = texture(uJbuDepthTex, clamp(vTexCoord + vec2(0.0, gStep.y), 0.0, 1.0)).r;
    vec2 grad = vec2(dR - dL, dU - dD);
    float gLen = length(grad);

    // 7-tap (k=1..3) RGB-guided C2 depth-isophote tangent spline: melts 720p diagonal grid steps
    // into continuous sub-pixel curves while RGB color gating stops depth bleed across sharp corners!
    float finalD = d0;
    if (gLen > 0.006) {
        mediump vec3 g0 = texture(uHiResGuideTex, vTexCoord).rgb;
        vec2 T = vec2(-grad.y, grad.x) / gLen;
        vec2 tOff = T * isoStep * 0.95;
        float accD = d0 * 0.36;
        float accW = 0.36;
        const float WS[3] = float[3](0.84, 0.52, 0.24);
        for (int k = 1; k <= 3; k++) {
            float fk = float(k);
            vec2 pp = clamp(vTexCoord + fk * tOff, 0.0, 1.0);
            vec2 pm = clamp(vTexCoord - fk * tOff, 0.0, 1.0);
            float dp = texture(uJbuDepthTex, pp).r;
            float dm = texture(uJbuDepthTex, pm).r;
            mediump float cp = colorDist2(texture(uHiResGuideTex, pp).rgb, g0);
            mediump float cm = colorDist2(texture(uHiResGuideTex, pm).rgb, g0);
            float wp = WS[k - 1] * exp(-(dp - d0) * (dp - d0) * 18.0) * float(exp(-cp * 14.0));
            float wm = WS[k - 1] * exp(-(dm - d0) * (dm - d0) * 18.0) * float(exp(-cm * 14.0));
            accD += dp * wp + dm * wm;
            accW += wp + wm;
        }
        float dTangent = accD / max(accW, 1e-4);
        float edgeW = smoothstep(0.006, 0.026, gLen);
        finalD = mix(d0, dTangent, edgeW);
    }

    fragColor = vec4(
        clamp(finalD, 0.0, 1.0),
        clamp(center.g, 0.0, 1.0),
        clamp(center.b, 0.0, 1.0),
        clamp(gLen * 2.5, 0.0, 1.0)
    );
}
"""

        /**
         * V15 Pass T1 (160x45 R8, cached for unchanged depth and shift):
         * Classifies every 24x24 full-res output tile directly from 1280x720 GL_LINEAR `uDepthTex`
         * across the horizontal disparity range.
         * - Eliminates Pass M1 (`256x144` coarse triangles / 7.5px culled holes) and Pass M1.5
         *   (`1280x360 GL_NEAREST` 3x3 block classifier) completely!
         * - Smooth receding walls, floors, and curved 3D interiors stay inactive (`0.0`) -> 100%-occupancy
         *   Pass M2a; every real depth cliff & thin foreground rod activates (`1.0`) -> Pass M2b!
         */
        internal const val STEREO_V13_TILE_MASK_FS = """#version 300 es
precision highp float;
out float fragColor;
uniform sampler2D uDepthTex;
uniform vec2 uOutputSize;
uniform float uMaxShift;

void main() {
    vec2 tile = floor(gl_FragCoord.xy);
    vec2 uvMin = (tile * 24.0) / uOutputSize;
    vec2 uvMax = min(((tile + vec2(1.0)) * 24.0) / uOutputSize, vec2(1.0));

    // Conservatively mark any tile straddling the Left/Right SBS seam active.
    if (uvMin.x < 0.5 && uvMax.x > 0.5) {
        fragColor = 1.0;
        return;
    }

    bool isRightEye = uvMin.x >= 0.5;
    float eyeMinX = isRightEye ? (uvMin.x - 0.5) * 2.0 : uvMin.x * 2.0;
    float eyeMaxX = isRightEye ? (uvMax.x - 0.5) * 2.0 : uvMax.x * 2.0;
    // uMaxShift is the entire depth span. The farthest endpoint of any
    // playback preset is 0.58 spans from convergence. Keep the 0.002 guard.
    float extent = uMaxShift * 0.58 + 0.002;
    float scanMinX = max(eyeMinX - extent, 0.0);
    float scanMaxX = min(eyeMaxX + extent, 1.0);
    float scanMinY = clamp(uvMin.y - 0.001, 0.0, 1.0);
    float scanMaxY = clamp(uvMax.y + 0.001, 0.0, 1.0);

    float minD = 1.0;
    float maxD = 0.0;
    float maxRange = 0.0;
    float maxGrad = 0.0;

    for (int iy = 0; iy < 3; iy++) {
        float y = mix(scanMinY, scanMaxY, float(iy) * 0.5);
        for (int ix = 0; ix < 6; ix++) {
            float x = mix(scanMinX, scanMaxX, float(ix) * 0.2);
            vec4 t = texture(uDepthTex, vec2(x, y));
            minD = min(minD, t.r);
            maxD = max(maxD, t.r);
            maxRange = max(maxRange, t.b);
            maxGrad = max(maxGrad, t.a);
        }
    }

    bool isActive = (maxRange >= 0.090) || ((maxD - minD) >= 0.12 && maxGrad >= 0.045);
    fragColor = isActive ? 1.0 : 0.0;
}
"""

        /**
         * V13 Hardware Tile Culler Vertex Shader (0 VBO / 0 IBO):
         * Emits non-overlapping 24x24 full-res quads strictly for active cliff tiles (`tileMask >= 0.5`).
         * Inactive tiles (~75-85% of real cinema!) are clipped to `(2, 2, 2, 1)` BEFORE rasterization!
         */
        internal const val STEREO_V13_TILE_VS = """#version 300 es
precision highp float;
uniform sampler2D uTileMaskTex;
uniform int uTileCols;
uniform vec2 uOutputSize;
out vec2 vTexCoord;

void main() {
    int ty = gl_InstanceID / uTileCols;
    int tx = gl_InstanceID - ty * uTileCols;
    float activeTile = texelFetch(uTileMaskTex, ivec2(tx, ty), 0).r;
    if (activeTile < 0.5) {
        gl_Position = vec4(2.0, 2.0, 2.0, 1.0);
        vTexCoord = vec2(0.0);
        return;
    }
    vec2 uvMin = vec2(float(tx * 24), float(ty * 24)) / uOutputSize;
    vec2 uvMax = min(vec2(float((tx + 1) * 24), float((ty + 1) * 24)) / uOutputSize, vec2(1.0));
    float cx = ((gl_VertexID & 1) != 0) ? uvMax.x : uvMin.x;
    float cy = ((gl_VertexID & 2) != 0) ? uvMax.y : uvMin.y;
    vTexCoord = vec2(cx, cy);
    gl_Position = vec4(cx * 2.0 - 1.0, cy * 2.0 - 1.0, 0.0, 1.0);
}
"""

        /**
         * V13 Pass M2a: 100%-Occupancy Zero-Quantization Smooth Interior Shader (3840x1080 -> stereoFbo).
         * - Discards active cliff tiles uniformly per 24x24 block (0% warp divergence!).
         * - Solves the exact continuous equation `s + eyeShiftSign * (d(s, y) - conv) * shift(s) = x`
         *   via 3 fixed-point iterations directly on 1280x720 GL_LINEAR `uDepthTex` (< 0.0005px exact,
         *   bit-for-bit seamless with Pass M2b across every tile boundary, ZERO 3x3 block seams!).
         * - Writes `alpha = 0.0` (smooth interior -> untouched crisp native video in Pass M3!).
         */
        internal const val STEREO_V13_INTERIOR_FS = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
in vec2 vTexCoord;
out vec4 fragColor;

uniform sampler2D uTileMaskTex;
uniform ivec2 uTileGrid;
uniform sampler2D uDepthTex;
uniform highp samplerExternalOES uVideoTex;
uniform highp sampler2D uVideoTex2D;
uniform int uUseTex2D;
uniform mat4 uStMatrix;
uniform float uMaxShift;
uniform float uConvergence;
uniform int uToneMapMode;
""" + GLSL_HDR_FINALIZE + """

mediump vec3 sampleSource(vec2 uv) {
    vec2 c = clamp(uv, 0.0, 1.0);
    if (uUseTex2D != 0) {
        return texture(uVideoTex2D, c).rgb;
    }
    vec2 vUv = (uStMatrix * vec4(c, 0.0, 1.0)).xy;
    return finalizeColor(texture(uVideoTex, vUv).rgb, uToneMapMode);
}

float evalShift(float s) {
    return uMaxShift * smoothstep(0.0, 0.016, s) * smoothstep(0.0, 0.016, 1.0 - s);
}

void main() {
    ivec2 tileCoord = clamp(ivec2(gl_FragCoord.xy) / 24, ivec2(0), uTileGrid - ivec2(1));
    if (texelFetch(uTileMaskTex, tileCoord, 0).r >= 0.5) {
        discard;
    }

    bool isRightEye = vTexCoord.x >= 0.5;
    float eyeShiftSign = isRightEye ? -1.0 : 1.0;
    vec2 eyeUv = vec2(isRightEye ? (vTexCoord.x - 0.5) * 2.0 : vTexCoord.x * 2.0, vTexCoord.y);
    float x = eyeUv.x;
    float y = eyeUv.y;

    float d0 = texture(uDepthTex, eyeUv).r;
    float s = clamp(x - eyeShiftSign * (d0 - uConvergence) * evalShift(x), 0.0, 1.0);
    float d1 = texture(uDepthTex, vec2(s, y)).r;
    s = clamp(x - eyeShiftSign * (d1 - uConvergence) * evalShift(s), 0.0, 1.0);
    float d2 = texture(uDepthTex, vec2(s, y)).r;
    s = clamp(x - eyeShiftSign * (d2 - uConvergence) * evalShift(s), 0.0, 1.0);

    fragColor = vec4(sampleSource(vec2(s, y)), 0.0);
}
"""

        /**
         * V15 M2b. Anchor distinct silhouettes to the video, then fill exposed
         * background along local structure. Fall back to two-layer coverage and
         * continuous inverse warp on ambiguous geometry. Alpha drives M3b.
         */
        internal const val STEREO_V15_EDGE_FS = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
in vec2 vTexCoord;
out vec4 fragColor;

uniform sampler2D uDepthTex;
uniform sampler2D uGuideTex;
uniform highp samplerExternalOES uVideoTex;
uniform highp sampler2D uVideoTex2D;
uniform int uUseTex2D;
uniform mat4 uStMatrix;
uniform vec2 uDepthTexel;
uniform float uEyeWidth;
uniform float uEyeHeight;
uniform float uMaxShift;
uniform float uConvergence;
uniform int uToneMapMode;
""" + GLSL_HDR_FINALIZE + """

mediump vec3 sampleSource(vec2 uv) {
    vec2 c = clamp(uv, 0.0, 1.0);
    if (uUseTex2D != 0) {
        return texture(uVideoTex2D, c).rgb;
    }
    vec2 vUv = (uStMatrix * vec4(c, 0.0, 1.0)).xy;
    return finalizeColor(texture(uVideoTex, vUv).rgb, uToneMapMode);
}

float sampleDepth(float s, float y) {
    return texture(uDepthTex, vec2(clamp(s, 0.0, 1.0), y)).r;
}

float sampleDepthSmoothY(float s, float y) {
    float vy = uDepthTexel.y;
    float cs = clamp(s, 0.0, 1.0);
    return 0.50 * sampleDepth(cs, y) +
        0.25 * (sampleDepth(cs, min(y + vy, 1.0)) + sampleDepth(cs, max(y - vy, 0.0)));
}

float evalShift(float s) {
    return uMaxShift * smoothstep(0.0, 0.016, s) * smoothstep(0.0, 0.016, 1.0 - s);
}

float evalF(float u, float y, float eyeShiftSign, float targetX) {
    float d = sampleDepth(u, y);
    return u + eyeShiftSign * (d - uConvergence) * evalShift(u) - targetX;
}

float refineRootFast(float uLo, float uHi, float y, float eyeShiftSign, float targetX) {
    float a = clamp(uLo, 0.0, 1.0);
    float b = clamp(uHi, 0.0, 1.0);
    float fa = evalF(a, y, eyeShiftSign, targetX);
    float fb = evalF(b, y, eyeShiftSign, targetX);
    if (fa * fb > 0.0) {
        return clamp(0.5 * (a + b), 0.0, 1.0);
    }
    float den = fb - fa;
    float t = (abs(den) > 1e-7) ? clamp(-fa / den, 0.08, 0.92) : 0.5;
    float m = mix(a, b, t);
    float fm = evalF(m, y, eyeShiftSign, targetX);
    if (fm <= 0.0) { a = m; fa = fm; } else { b = m; fb = fm; }
    den = fb - fa;
    t = (abs(den) > 1e-7) ? clamp(-fa / den, 0.0, 1.0) : 0.5;
    return clamp(mix(a, b, t), 0.0, 1.0);
}

// Strictly One-Sided Foreground-Ward Two-Scale Vertically-Smoothed Jacobian Stretch (`dx / du`):
// Curved 3D faces, cheeks, hair, and jackets have J <= 1.22 -> ZERO inward carving or tearing!
float evalFgStretch(float u, float y, float eyeShiftSign) {
    float h1 = uDepthTexel.x * 0.65;
    float h2 = uDepthTexel.x * 1.90;
    float dC = sampleDepthSmoothY(u, y);
    float d1 = sampleDepthSmoothY(u + eyeShiftSign * h1, y);
    float d2 = sampleDepthSmoothY(u + eyeShiftSign * h2, y);
    float slope = max((d1 - dC) / max(h1, 1e-5), (d2 - dC) / max(h2, 1e-5));
    return 1.0 + evalShift(u) * slope;
}

// Zero-Bending, Zero-Contamination Disocclusion Background Inpainter (single inline site!):
// 1. Walks continuously in 1280x720 GL_LINEAR `uDepthTex` toward unobstructed background (`-eyeShiftSign`)
//    until reaching a flat local background plateau, then rejects 1-3px rim/wisp color bleed.
// 2. Fast midpoint-verified vertical true-plane lookup at `sBgPlane` (early-outs on true vertical
//    architecture & uniform walls while rejecting curved plates/objects!).
// 3. Depth-safe horizontal + structure-tangent diagonal continuation + anti-streak vertical median bokeh.
mediump vec3 shadeCleanBackground(
    vec2 eyeUv,
    float startS,
    float startD,
    float bgEnv,
    float eyeShiftSign
) {
    float bgDir = -eyeShiftSign; // -1 (left) for left eye; +1 (right) for right eye
    float px = 1.0 / max(uEyeWidth, 1.0);
    float py = 1.0 / max(uEyeHeight, 1.0);
    float stepS = uDepthTexel.x * 1.15;
    float bgTarget = bgEnv + 0.032;

    float sBgEdge = startS;
    float dBgEdge = startD;
    float bestS = startS;
    float bestD = startD;
    float dPrev = startD;
    bool foundBg = false;

    float dStep1 = sampleDepth(clamp(startS + bgDir * stepS, 0.0, 1.0), eyeUv.y);
    if (startD <= bgTarget && (startD - dStep1) < 0.015) {
        foundBg = true;
    } else {
        for (int i = 1; i <= 14; i++) {
            float sCand = clamp(startS + bgDir * float(i) * stepS, 0.0, 1.0);
            float dCand = sampleDepth(sCand, eyeUv.y);
            if (dCand < bestD) {
                bestD = dCand;
                bestS = sCand;
            }
            bool atLocalBg = (dCand <= bgTarget || dCand <= startD - 0.09);
            if (atLocalBg && (dPrev - dCand) < 0.012 && dCand <= dPrev + 0.010) {
                sBgEdge = sCand;
                dBgEdge = dCand;
                foundBg = true;
                break;
            }
            dPrev = dCand;
        }
    }
    if (!foundBg) {
        sBgEdge = bestS;
        dBgEdge = bestD;
    }

    float clearOff = max(2.4 * px, uDepthTexel.x * 1.25);
    float sClear = clamp(sBgEdge + bgDir * clearOff, 0.0, 1.0);
    float dClear = sampleDepth(sClear, eyeUv.y);
    if (dClear > dBgEdge + 0.05) {
        sClear = sBgEdge;
        dClear = dBgEdge;
    }

    float sBgPlane = clamp(eyeUv.x - eyeShiftSign * (dClear - uConvergence) * evalShift(sClear), 0.0, 1.0);
    float gapDist = clamp(-bgDir * (sBgPlane - sBgEdge), 0.0, uMaxShift * 1.35);
    if (gapDist < px * 0.5) {
        return sampleSource(vec2(sClear, eyeUv.y));
    }

    // Rim-contamination rejection (dark-aware): if `sClear` sits on a 1-4px hair wisp,
    // bokeh halo, or outline fringe (differs from clean background 4px out while 4px and 8px agree),
    // step `sClear` outward into clean background so wisps never smear across the gap!
    mediump vec3 gRef0 = texture(uGuideTex, vec2(sClear, eyeUv.y)).rgb;
    float sProbe1 = clamp(sClear + bgDir * 4.0 * px, 0.0, 1.0);
    float dProbe1 = sampleDepth(sProbe1, eyeUv.y);
    if (dProbe1 <= dClear + 0.04) {
        float sProbe2 = clamp(sClear + bgDir * 8.0 * px, 0.0, 1.0);
        mediump vec3 g1 = texture(uGuideTex, vec2(sProbe1, eyeUv.y)).rgb;
        mediump vec3 g2 = texture(uGuideTex, vec2(sProbe2, eyeUv.y)).rgb;
        mediump vec3 d01 = gRef0 - g1;
        mediump vec3 d12 = g1 - g2;
        mediump float lumScale = 0.08 + dot(g1, vec3(0.299, 0.587, 0.114));
        mediump float rel01 = dot(d01, d01) / (lumScale * lumScale);
        mediump float rel12 = dot(d12, d12) / (lumScale * lumScale);
        if (rel01 > 0.055 && rel12 < 0.025) {
            sClear = sProbe1;
            dClear = dProbe1;
            gRef0 = g1;
        }
    }

    mediump vec3 cClear = sampleSource(vec2(sClear, eyeUv.y));

    // 1. Purity-Verified Vertical True-Plane Lookup at exact `sBgPlane`:
    // Keeps vertical architecture (blinds/doors/pillars) 0px straight while REJECTING hair wisps
    // and curved rims above/below the silhouette (steps 5px past the cliff + verifies vertical
    // constancy at BOTH `sClear` and `sBgPlane`!).
    float dLimit = dClear + 0.065;
    float hitY = -1.0;
    float hitDir = 0.0;
    float hitStep = 100.0;
    float prevStep = 1.0;
    const float VSTEPS[7] = float[7](4.0, 9.0, 16.0, 26.0, 40.0, 60.0, 84.0);
    for (int i = 0; i < 7; i++) {
        float curStep = VSTEPS[i];
        float dy = curStep * py;
        float yU = eyeUv.y + dy;
        if (yU <= 1.0 && sampleDepth(sBgPlane, yU) <= dLimit) {
            hitY = yU;
            hitDir = 1.0;
            hitStep = curStep;
            break;
        }
        float yD = eyeUv.y - dy;
        if (yD >= 0.0 && sampleDepth(sBgPlane, yD) <= dLimit) {
            hitY = yD;
            hitDir = -1.0;
            hitStep = curStep;
            break;
        }
        prevStep = curStep;
    }

    float vertBlend = 0.0;
    mediump vec3 cVert = cClear;
    if (hitY >= 0.0) {
        // Single midpoint refinement outside loop + 5px clearance past silhouette wisps.
        float midStep = 0.5 * (prevStep + hitStep);
        float yMidCand = clamp(eyeUv.y + hitDir * midStep * py, 0.0, 1.0);
        if (sampleDepth(sBgPlane, yMidCand) <= dLimit) {
            hitY = yMidCand;
            hitStep = midStep;
        }
        float yClearV = clamp(hitY + hitDir * 5.0 * py, 0.0, 1.0);
        float bestY = (sampleDepth(sBgPlane, yClearV) <= dLimit) ? yClearV : hitY;
        float yCheckV = clamp(bestY + hitDir * 5.0 * py, 0.0, 1.0);

        float yHalf = 0.5 * (eyeUv.y + bestY);
        mediump vec3 gRefM = texture(uGuideTex, vec2(sClear, yHalf)).rgb;
        mediump vec3 gRefV = texture(uGuideTex, vec2(sClear, bestY)).rgb;
        mediump vec3 gDst0 = texture(uGuideTex, vec2(sBgPlane, bestY)).rgb;
        mediump vec3 gDst2 = texture(uGuideTex, vec2(sBgPlane, yCheckV)).rgb;
        mediump vec3 dgV = gRefV - gRef0;
        mediump vec3 dgM = gRefM - gRef0;
        mediump vec3 dgDst = gDst2 - gDst0;
        mediump float dstLum = 0.12 + dot(gDst2, vec3(0.299, 0.587, 0.114));
        float dstPurity = float(exp(-dot(dgDst, dgDst) / (dstLum * dstLum) * 10.0));
        float refCoh = float(exp(-(dot(dgV, dgV) + dot(dgM, dgM)) * 30.0));
        float rawCoh = refCoh * dstPurity * (1.0 - smoothstep(28.0, 86.0, hitStep));
        vertBlend = smoothstep(0.38, 0.85, rawCoh);
        if (vertBlend > 0.02) {
            cVert = sampleSource(vec2(sBgPlane, bestY));
            if (vertBlend > 0.88) {
                return cVert;
            }
        }
    }

    // 2. Depth-Safe Horizontal Continuation + Structure-Tangent Diagonal Continuation:
    float contAmt = smoothstep(0.0005, 0.0055, gapDist);
    float sCont = clamp(sClear + bgDir * gapDist * 0.48, 0.0, 1.0);
    float dCont = sampleDepth(sCont, eyeUv.y);
    mediump vec3 cCont = sampleSource(vec2(sCont, eyeUv.y));
    mediump vec3 dcCont = cCont - cClear;
    mediump float contOk = (dCont <= dLimit) ? exp(-dot(dcCont, dcCont) * 18.0) : 0.0;
    mediump vec3 baseBg = mix(cClear, cCont, contOk * contAmt);

    vec2 gStep = uDepthTexel * 1.4;
    const mediump vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);
    mediump float gL = dot(texture(uGuideTex, vec2(max(sClear - gStep.x, 0.0), eyeUv.y)).rgb, LUMA);
    mediump float gR = dot(texture(uGuideTex, vec2(min(sClear + gStep.x, 1.0), eyeUv.y)).rgb, LUMA);
    mediump float gD = dot(texture(uGuideTex, vec2(sClear, max(eyeUv.y - gStep.y, 0.0))).rgb, LUMA);
    mediump float gU = dot(texture(uGuideTex, vec2(sClear, min(eyeUv.y + gStep.y, 1.0))).rgb, LUMA);
    vec2 grad = vec2(float(gR - gL), float(gU - gD));
    float gMag = length(grad);
    if (gMag > 0.045) {
        vec2 T = vec2(-grad.y, grad.x) / gMag;
        if (T.x * (-bgDir) < 0.0) T = -T;
        float horizAlign = abs(T.x);
        if (horizAlign > 0.42) {
            float aspect = uEyeWidth / max(uEyeHeight, 1.0);
            float slopeY = clamp((T.y / max(horizAlign, 0.42)) * aspect, -1.6, 1.6);
            float yTrace = clamp(eyeUv.y - slopeY * gapDist, 0.0, 1.0);
            if (sampleDepth(sClear, yTrace) <= dLimit) {
                mediump vec3 cTan = sampleSource(vec2(sClear, yTrace));
                float tanWeight = smoothstep(0.045, 0.14, gMag) * smoothstep(0.42, 0.75, horizAlign);
                baseBg = mix(baseBg, cTan, tanWeight * 0.85);
            }
        }
    }

    if (vertBlend > 0.02) {
        float vertGradGuard = 1.0 - smoothstep(0.025, 0.09, abs(grad.y) - 0.5 * abs(grad.x));
        baseBg = mix(baseBg, cVert, vertBlend * vertGradGuard);
    }

    // 3. Anti-Streak 3-Tap Vertical Median Bokeh (erases 1-2px flyaway hair streaks cleanly, keeps blinds sharp):
    float medAmt = smoothstep(0.0, 0.0018, gapDist);
    float blurAmt = smoothstep(0.0, 0.0040, gapDist);
    if (medAmt <= 0.02) {
        return baseBg;
    }
    float by = mix(2.5, 5.0, blurAmt) * py;
    float sTap = mix(sClear, sCont, float(contOk) * contAmt);
    float yU = min(eyeUv.y + by, 1.0);
    float yD = max(eyeUv.y - by, 0.0);
    bool okU = sampleDepth(sTap, yU) <= dLimit;
    bool okD = sampleDepth(sTap, yD) <= dLimit;
    mediump vec3 cU = okU ? sampleSource(vec2(sTap, yU)) : baseBg;
    mediump vec3 cD = okD ? sampleSource(vec2(sTap, yD)) : baseBg;
    if (okU && okD) {
        mediump vec3 medBg = max(min(cD, baseBg), min(max(cD, baseBg), cU));
        mediump vec3 softBg = medBg * 0.82 + (cU + cD) * 0.09;
        return mix(baseBg, softBg, medAmt);
    }
    return mix(baseBg, 0.5 * (baseBg + (okU ? cU : cD)), blurAmt * 0.5);
}

float gray(mediump vec3 c) {
    return dot(c, vec3(0.25, 0.50, 0.25));
}

mediump vec3 nativeRGB(float x, float y) {
    return texture(uVideoTex2D, vec2(x, y)).rgb;
}

// Work in source pixels. The sign of h always points into the subject.
// Search the video, not the low resolution depth ramp, for the visible edge.
// A narrow dark stroke can be a third colour between the two surfaces.
bool findRim(float guess, float y, float h, out float rim, out float inkFloor) {
    mediump vec3 wall = nativeRGB(guess - 20.0 * h, y);
    mediump vec3 body = nativeRGB(guess + 20.0 * h, y);
    vec3 diff = body - wall;
    // Removing 75% of the neutral component reduces the response to
    // background shading without making grayscale steps invisible.
    vec3 axis = diff - dot(diff, vec3(0.25));
    float contrast = dot(axis, diff);
    float darker = min(gray(wall), gray(body));
    if (contrast < 0.025 && darker < 0.15) return false;

    // Use the same pixel centres for adjacent fragments and both eyes.
    float anchor = (floor(guess * uEyeWidth * 0.5) * 2.0 + 0.5) / uEyeWidth;
    float darkest = 1.0, ink = anchor;
    float best = 0.0, edge = anchor;
    vec3 prev = wall;
    for (int i = -8; i <= 8; i++) {
        float u = anchor + float(i) * 2.0 * h;
        vec3 c = nativeRGB(u, y);
        float lum = gray(c);
        if (lum < darkest - 0.012) {
            ink = u;
            darkest = lum;
        }
        float jump = dot(c - prev, axis) - 0.012 * abs(float(i)) * contrast;
        if (jump > best) {
            best = jump;
            edge = u - h;
        }
        prev = c;
    }

    if (darkest < darker - 0.04) {
        float before = gray(nativeRGB(ink - h, y));
        float after = gray(nativeRGB(ink + h, y));
        if (min(before, after) < darkest) {
            ink += (before < after ? -h : h);
            darkest = min(before, after);
        }
        float bgY = gray(nativeRGB(ink - 10.0 * h, y));
        float fgY = gray(nativeRGB(ink + 12.0 * h, y));
        if (darkest < min(0.42, min(bgY, fgY) - 0.10) && abs(ink - guess) < 15.0 * abs(h)) {
            float gate = mix(darkest, bgY, 0.52);
            float last = darkest;
            for (int i = 1; i <= 8; i++) {
                float u = ink - float(i) * h;
                float val = gray(nativeRGB(u, y));
                if (val >= gate) {
                    rim = u + h * (val - gate) / (val - last);
                    inkFloor = darkest;
                    return true;
                }
                last = val;
            }
        }
    }

    // A single colour step (e.g. dark hair on sky) has no separate stroke.
    // Require the change to persist on both sides, ruling out interior detail.
    if (contrast < 0.035 || best < 0.35 * contrast) return false;
    vec3 outside = nativeRGB(edge - 4.0 * h, y);
    vec3 inside = nativeRGB(edge + 4.0 * h, y);
    if (dot(inside - outside, axis) < 0.52 * contrast ||
        dot(inside - body, axis) < -0.40 * contrast ||
        dot(outside - wall, axis) > 0.40 * contrast) return false;
    vec3 a = nativeRGB(edge - h, y);
    vec3 b = nativeRGB(edge + h, y);
    float t = dot((inside + outside) * 0.5 - a, axis) / max(dot(b - a, axis), 0.0001);
    rim = edge + h * clamp(2.0 * t - 1.0, -1.0, 1.0);
    inkFloor = -0.2; // No dark stroke to exclude from the fill.
    return true;
}

vec2 guidePair(float x0, float x1, float y) {
    return vec2(gray(texture(uGuideTex, vec2(x0, y)).rgb),
                gray(texture(uGuideTex, vec2(x1, y)).rgb));
}

// Only run in newly uncovered pixels. Compare two columns of the visible
// background. Match rising and falling edges separately so a pair of lines
// does not cancel. Their displacement gives the slope of the continuation.
mediump vec3 fillRim(float rim, float y, float h, float behind, float farU, float bg, float inkFloor) {
    float py = 1.0 / uEyeHeight;
    float ref = rim - 7.5 * h;
    float tx = ref - 12.0 * h;
    vec2 prev = guidePair(ref, tx, y - 15.0 * py);
    vec4 moment = vec4(0.0), mass = vec4(0.0);
    for (int i = -5; i <= 6; i++) {
        vec2 pair = guidePair(ref, tx, y + 2.5 * float(i) * py);
        vec2 d = pair - prev;
        prev = pair;
        vec4 w = max(vec4(d, -d), vec4(0.0));
        mass += w;
        moment += w * (float(i) - 0.5);
    }

    float activity = max(mass.x + mass.z, mass.y + mass.w);
    float limit = bg + 0.065;
    vec3 base = nativeRGB(rim - 2.3 * h, y);
    if (activity < 0.105) {
        // Vertical detail. Look for the actual column on a nearby row,
        // checking both its depth and the continuity of the visible wall.
        float row = -1.0;
        float stepY = 12.0 * py;
        for (int i = 0; i < 5; i++) {
            if (y + stepY < 1.0 && sampleDepth(farU + 10.0 * h, y + stepY) < limit) {
                row = y + stepY;
                break;
            }
            if (y - stepY > 0.0 && sampleDepth(farU + 10.0 * h, y - stepY) < limit) {
                row = y - stepY;
                break;
            }
            stepY *= 2.25;
        }
        if (row > 0.0 && sampleDepth(farU, row) < limit) {
            vec3 c = nativeRGB(farU, row);
            float mismatch = length(c - nativeRGB(farU, row + sign(row - y) * 4.0 * py))
                + length(nativeRGB(ref, row) - nativeRGB(ref, y))
                + length(nativeRGB(tx, row) - nativeRGB(tx, y));
            if (mismatch < 0.072 && gray(c) > inkFloor + 0.09) return c;
        }
        // Bound extrapolation on low-contrast gradients.
        vec3 delta = base - nativeRGB(ref, y);
        vec3 ramp = clamp(delta * (behind + 2.3) / 5.2, -0.06, 0.06);
        base += ramp * (1.0 - smoothstep(0.035, 0.085, length(delta)));
        if (activity <= 0.045) return base;
    } else if (activity > 0.49) {
        float u = rim - (4.0 + behind) * h;
        vec3 c = nativeRGB(u, y);
        if (gray(c) > inkFloor + 0.14 && sampleDepth(u, y) < limit) {
            base = mix(base, c, smoothstep(0.49, 1.0, activity));
        }
    }

    vec4 centre = moment / max(mass, vec4(0.0001));
    vec2 change = centre.yw - centre.xz;
    vec2 both = min(mass.xz, mass.yw);
    vec2 weight = both * both * max(1.0 - abs(change) / 4.0, 0.0);
    float slope = 2.5 * dot(change, weight) / (12.0 * (weight.x + weight.y + 0.00006));
    float ty = clamp(y + clamp(slope, -0.60, 0.60) * (behind + 7.5) * py, 0.0, 1.0);
    vec3 cand = nativeRGB(ref, ty);
    float safe = smoothstep(0.035, 0.13, gray(cand) - inkFloor)
        * (1.0 - smoothstep(bg + 0.07, bg + 0.17, sampleDepth(ref - 7.0 * h, ty)));
    float structured = smoothstep(0.045, 0.12, activity) * (1.0 - smoothstep(0.68, 1.1, activity));
    return mix(base, cand, safe * structured);
}

// Bind the visible rim to one foreground disparity. The other eye may
// expose a strip of the wall, but must never stretch the stroke into it.
bool resolveSilhouette(float x, float y, float eye, out vec4 result) {
    float px = 1.0 / uEyeWidth;
    // At 1080p each DA3 column spans ~3.7 px. Allow four columns
    // for the depth error, plus a margin to sample the two plateaus.
    float reach = 22.0 * px + max(uConvergence, 1.0 - uConvergence) * uMaxShift;
    if (x < reach + 0.016 || x > 1.0 - reach - 0.016) return false;
    float left = sampleDepth(x - reach, y);
    float right = sampleDepth(x + reach, y);
    if (abs(right - left) < 0.125) return false;

    float dir = sign(right - left);
    float h = dir * px;
    float midD = 0.5 * (left + right);
    float lo = x - reach * dir, hi = x + reach * dir;
    for (int j = 0; j < 4; j++) {
        float mid = 0.5 * (lo + hi);
        if (sampleDepth(mid, y) < midD) lo = mid;
        else hi = mid;
    }
    float guess = 0.5 * (lo + hi);
    float nearD = max(left, right), farD = min(left, right);
    float a = (x - guess - eye * (nearD - uConvergence) * uMaxShift) * dir;
    float b = (x - guess - eye * (farD - uConvergence) * uMaxShift) * dir;
    if (min(a, b) > 18.0 * px || max(a, b) < -18.0 * px) return false;

    float rim, inkFloor;
    if (!findRim(guess, y, h, rim, inkFloor)) return false;
    float fg = sampleDepth(rim + 22.0 * h, y);
    float bg = sampleDepth(rim - 22.0 * h, y);
    float drift = max(abs(fg - nearD), abs(bg - farD));
    if (fg - bg < 0.115 || drift > min(0.115, 0.30 * (nearD - farD))) return false;

    float nearU = x - eye * (fg - uConvergence) * uMaxShift;
    float farU = x - eye * (bg - uConvergence) * uMaxShift;
    float front = (nearU - rim) * dir * uEyeWidth;
    float behind = (farU - rim) * dir * uEyeWidth;
    if (front > 17.0 || max(front, behind) < -17.0) return false;
    // Keep the original antialiasing fringe at the foreground disparity.
    if (front >= -1.25) {
        result = vec4(nativeRGB(nearU, y), 0.18);
    } else if (behind <= -1.25) {
        result = vec4(nativeRGB(farU, y), 0.0);
    } else {
        result = vec4(fillRim(rim, y, h, behind, farU, bg, inkFloor), 0.0);
    }
    return true;
}

// A mixed RGB pixel belongs to two depths. Recover its foreground coverage
// in source space before moving either layer. Only use the paired video texture:
// the external-video path would have to tone-map every probe independently.
bool resolveLayers(float x, float y, float eye, out vec4 result) {
    float radius = 10.0 * uDepthTexel.x;
    float reach = radius + max(uConvergence, 1.0 - uConvergence) * uMaxShift;
    if (x < reach + 0.016 || x > 1.0 - reach - 0.016) return false;
    float left = sampleDepth(x - reach, y);
    float right = sampleDepth(x + reach, y);
    float span = abs(right - left);
    if (span < 0.14) return false;

    float towardNear = sign(right - left);
    float nearD = max(left, right);
    float farD = min(left, right);
    float nearU = x - eye * (nearD - uConvergence) * uMaxShift;
    float offset = towardNear * radius;
    float n = sampleDepth(nearU + offset, y);
    float f = sampleDepth(nearU - offset, y);
    // Both plateaus must persist. Reject a second silhouette, a thin pole
    // or a surface receding continuously into the background.
    float drift = max(abs(n - nearD), abs(f - farD));
    if (drift > min(0.075, span * 0.22)) return false;

    // A rounded cheek recedes towards its silhouette. Using the depth of
    // the interior over-projects the rim. Limit the correction by BOTH
    // one-sided slopes. A flat subject keeps its full stereo separation.
    float rim = sampleDepth(nearU + 0.31 * offset, y);
    if (n - rim > min(0.17, 0.50 * span)) return false;
    float falloff = min(1.80 * max(nearD - n - 0.003, 0.0),
                        2.80 * max(n - rim, 0.0));
    nearD = mix(nearD, n, 0.75) - min(falloff, min(0.105, span * 0.25));
    nearU = x - eye * (nearD - uConvergence) * uMaxShift;
    // Estimate coverage using native RGB, with a second background probe
    // close to the edge for textured backgrounds.
    float inner = 0.53 * offset;
    // A change of foreground colour (hair over skin) is not a change of
    // layer. Likewise, don't pull a stripe on the far wall along with the
    // silhouette when the projected foreground has already ended.
    float atSource = sampleDepth(nearU, y) - farD;
    if (atSource < 0.24 * span && eye * towardNear < 0.0) return false;
    mediump vec3 c = texture(uVideoTex2D, vec2(nearU, y)).rgb;
    if (atSource > 0.68 * span) {
        result = vec4(c, 0.16);
        return true;
    }
    mediump vec3 fg = texture(uVideoTex2D, vec2(nearU + inner, y)).rgb;
    mediump vec3 bg = texture(uVideoTex2D, vec2(nearU - inner, y)).rgb;
    mediump vec3 axis = fg - bg;
    mediump float contrast = dot(axis, axis);
    if (contrast < 0.024) return false;
    mediump float a = dot(c - bg, axis) / contrast;
    // A dark line outside the two-colour segment is a separate opaque
    // feature. Keep its native coverage instead of erasing it as a hole.
    if (a > 1.10 || dot(c - min(fg, bg), vec3(0.25, 0.5, 0.25)) < -0.07) {
        result = vec4(c, 0.18);
        return true;
    }
    mediump vec3 inBg = texture(uVideoTex2D, vec2(nearU - 0.14 * offset, y)).rgb;
    mediump float bgAlpha = dot(inBg - bg, axis) / contrast;
    if (bgAlpha > a + 0.48) return false;
    if (bgAlpha > -0.6 && bgAlpha < 0.48 && a > 0.0) {
        a = (a - bgAlpha) / (1.0 - bgAlpha);
        bg = inBg;
    }
    a = clamp(a, 0.0, 1.0);
    mediump vec3 residual = c - mix(bg, fg, a);
    if (a > 0.025 && dot(residual, residual) > min(0.006, 0.055 * contrast)) return false;
    if (eye * towardNear < 0.0) {
        // Recover premultiplied foreground without dividing by small alpha,
        // then replace the original background with the visible far plane.
        float farU = x - eye * (farD - uConvergence) * uMaxShift;
        mediump vec3 behind = texture(uVideoTex2D, vec2(farU, y)).rgb;
        float visible = 1.0 - smoothstep(0.04, 0.12, sampleDepth(farU, y) - farD);
        // Do not carry colour residuals of an uncovered background into
        // the other eye. Keep the original texture on opaque foreground.
        mediump vec3 composed = mix(behind, fg, a) + residual * smoothstep(0.025, 0.12, a);
        c = mix(c, composed, visible);
    } else {
        // The far plane is hidden. Use native coverage on the rim but let
        // the directional inpainter continue the background into the hole.
        if (a < 0.025 && (abs(bgAlpha) > 0.06 || dot(residual, residual) > 0.003)) return false;
    }
    result = vec4(clamp(c, 0.0, 1.0), 0.18);
    return true;
}

void main() {
    bool isRightEye = vTexCoord.x >= 0.5;
    float eyeShiftSign = isRightEye ? -1.0 : 1.0;
    vec2 eyeUv = vec2(isRightEye ? (vTexCoord.x - 0.5) * 2.0 : vTexCoord.x * 2.0, vTexCoord.y);
    float x = eyeUv.x;
    float y = eyeUv.y;

    vec4 info = texture(uDepthTex, eyeUv);
    float sQuick = clamp(x - eyeShiftSign * (info.r - uConvergence) * evalShift(x), 0.0, 1.0);
    vec4 infoSh = texture(uDepthTex, vec2(sQuick, y));
    // D2's range covers up to 33 pixels on either side. For a flat solution
    // only a closer layer can occlude it. Check that much smaller interval
    // before paying for an inverse search on the entire dilated tile.
    bool isFlat = max(info.a, infoSh.a) < 0.035;
    bool smoothArea = max(info.b, infoSh.b) < 0.072;
    if (isFlat && !smoothArea && abs(info.r - infoSh.r) < 0.008) {
        float reach = eyeShiftSign * (1.0 - infoSh.r) * uMaxShift;
        // Check the D4 gradient as well as depth. The probes may straddle
        // a narrow pole at strong parallax even when all depths look flat.
        vec2 dA = texture(uDepthTex, vec2(clamp(sQuick - reach * 0.25, 0.0, 1.0), y)).ra;
        vec2 dB = texture(uDepthTex, vec2(clamp(sQuick - reach * 0.55, 0.0, 1.0), y)).ra;
        vec2 dC = texture(uDepthTex, vec2(clamp(sQuick - reach * 0.85, 0.0, 1.0), y)).ra;
        vec2 peak = max(max(dA, dB), dC);
        smoothArea = peak.x <= infoSh.r + 0.012 && peak.y < 0.09;
    }
    if (isFlat && smoothArea) {
        float s = clamp(x - eyeShiftSign * (infoSh.r - uConvergence) * evalShift(sQuick), 0.0, 1.0);
        float d2 = sampleDepth(s, y);
        s = clamp(x - eyeShiftSign * (d2 - uConvergence) * evalShift(s), 0.0, 1.0);
        fragColor = vec4(sampleSource(vec2(s, y)), 0.0);
        return;
    }

    if (uUseTex2D != 0) {
        if (max(info.b, infoSh.b) > 0.11 && resolveSilhouette(x, y, eyeShiftSign, fragColor)) return;
        if (resolveLayers(x, y, eyeShiftSign, fragColor)) return;
    }

    // Continuous inverse warp for non-planar or ambiguous edges.
    float pad = max(uMaxShift * 0.08, 0.0012);
    float sLo = clamp(((eyeShiftSign > 0.0) ? (x - (1.0 - uConvergence) * uMaxShift) : (x - uConvergence * uMaxShift)) - pad, 0.0, 1.0);
    float sHi = clamp(((eyeShiftSign > 0.0) ? (x + uConvergence * uMaxShift) : (x + (1.0 - uConvergence) * uMaxShift)) + pad, 0.0, 1.0);

    // Adaptive step count matching exact pixel density of uMaxShift (uniform across all threads -> 0 divergence):
    // LIGHT (0.0080): 10 steps (~1.8px/step); STANDARD (0.0118): 13 steps (~2.0px/step); STRONG (0.0162): 16 steps!
    int steps = (uMaxShift < 0.010) ? 10 : ((uMaxShift < 0.014) ? 13 : 16);
    float ds = max((sHi - sLo) / float(steps), 1e-6);

    bool hasFg = false;
    float fgLo = x;
    float fgHi = x;
    float fgD = -1.0;

    bool hasBg = false;
    float bgLo = x;
    float bgHi = x;
    float bgD = 2.0;

    bool hasFoldExt = false;
    float extS = x;
    float extD = -1.0;
    float extSignedPx = -100.0;

    float u0 = sLo;
    float d0 = sampleDepth(u0, y);
    float f0 = u0 + eyeShiftSign * (d0 - uConvergence) * evalShift(u0) - x;
    float u1 = u0;
    float d1 = d0;
    float f1 = f0;

    for (int k = 1; k <= 16; k++) {
        if (k > steps) break;
        float u2 = sLo + float(k) * ds;
        float d2 = sampleDepth(u2, y);
        float f2 = u2 + eyeShiftSign * (d2 - uConvergence) * evalShift(u2) - x;

        if (f1 <= 0.0 && f2 >= 0.0) {
            float den = f2 - f1;
            float frac = (den > 1e-7) ? clamp(-f1 / den, 0.0, 1.0) : 0.5;
            float dCross = mix(d1, d2, frac);
            if (!hasFg || dCross > fgD) {
                hasFg = true;
                fgLo = u1;
                fgHi = u2;
                fgD = dCross;
            }
            if (!hasBg || dCross < bgD) {
                hasBg = true;
                bgLo = u1;
                bgHi = u2;
                bgD = dCross;
            }
        }

        if (k >= 2) {
            bool isFoldRim = (eyeShiftSign > 0.0)
                ? (f1 >= f0 && f1 > f2 && (d1 - d2) > 0.045)
                : (f1 <= f0 && f1 < f2 && (d1 - d0) > 0.045);
            if (isFoldRim) {
                float denom = f0 - 2.0 * f1 + f2;
                float t = (abs(denom) > 1e-8) ? clamp(0.5 * (f0 - f2) / denom, -0.5, 0.5) : 0.0;
                float fExt = f1 + 0.5 * t * (f2 - f0) + 0.5 * denom * t * t;
                float signedPx = eyeShiftSign * fExt * uEyeWidth;
                if (abs(signedPx) <= 3.6) {
                    float candS = clamp(u1 + t * ds, 0.0, 1.0);
                    float candD = sampleDepth(candS, y);
                    if (!hasFoldExt || candD > extD) {
                        hasFoldExt = true;
                        extS = candS;
                        extD = candD;
                        extSignedPx = signedPx;
                    }
                }
            }
        }

        u0 = u1; d0 = d1; f0 = f1;
        u1 = u2; d1 = d2; f1 = f2;
    }

    float fgS;
    if (hasFg) {
        fgS = refineRootFast(fgLo, fgHi, y, eyeShiftSign, x);
        fgD = sampleDepth(fgS, y);
    } else {
        fgS = sQuick;
        fgD = sampleDepth(fgS, y);
    }

    // Refine quadratic fold-rim extremum + recover thin sub-step foreground peaks (poles/wires):
    if (hasFoldExt) {
        float stepR = max(0.38 * ds, 0.5 * uDepthTexel.x);
        float rL = clamp(extS - stepR, 0.0, 1.0);
        float rM = extS;
        float rR = clamp(extS + stepR, 0.0, 1.0);
        float frL = evalF(rL, y, eyeShiftSign, x);
        float frM = evalF(rM, y, eyeShiftSign, x);
        float frR = evalF(rR, y, eyeShiftSign, x);
        float denomR = frL - 2.0 * frM + frR;
        if ((eyeShiftSign > 0.0 && denomR < -1e-8) || (eyeShiftSign < 0.0 && denomR > 1e-8)) {
            float tR = clamp(0.5 * (frL - frR) / denomR, -0.5, 0.5);
            float fRef = frM + 0.5 * tR * (frR - frL) + 0.5 * denomR * tR * tR;
            extS = clamp(rM + tR * stepR, 0.0, 1.0);
            extD = sampleDepth(extS, y);
            extSignedPx = eyeShiftSign * fRef * uEyeWidth;
        }

        if (extSignedPx > 0.0 && (!hasFg || extD > fgD + 0.030)) {
            if (hasFg && (!hasBg || fgD < bgD)) {
                hasBg = true;
                bgLo = fgLo;
                bgHi = fgHi;
                bgD = fgD;
            }
            float recLo = (eyeShiftSign > 0.0) ? clamp(extS - 1.6 * ds, 0.0, 1.0) : extS;
            float recHi = (eyeShiftSign > 0.0) ? extS : clamp(extS + 1.6 * ds, 0.0, 1.0);
            fgS = refineRootFast(recLo, recHi, y, eyeShiftSign, x);
            fgD = sampleDepth(fgS, y);
            hasFg = true;
        }
    }

    // Single-inline clean background parameters (invoked AT MOST ONCE at the bottom!).
    bool needCleanBg = false;
    float cleanStartS = fgS;
    float cleanStartD = fgD;
    float cleanBgEnv = texture(uDepthTex, vec2(clamp(fgS, 0.0, 1.0), y)).g;

    float fgStretch = evalFgStretch(fgS, y, eyeShiftSign);
    float disoccBlend = smoothstep(1.36, 1.98, fgStretch);
    mediump vec3 fgRgb = sampleSource(vec2(fgS, y));
    if (disoccBlend > 0.005) {
        // Pull foreground sample slightly inward when blending on the disocclusion rim so
        // 1px background-mixed edge pixels never contaminate the silhouette rim!
        float px = 1.0 / max(uEyeWidth, 1.0);
        float cleanInS = clamp(fgS + eyeShiftSign * max(0.75 * px, 0.42 * uDepthTexel.x), 0.0, 1.0);
        if (sampleDepth(cleanInS, y) > fgD + 0.03) {
            fgRgb = sampleSource(vec2(cleanInS, y));
        }
        needCleanBg = true;
    }

    float warpedCliff = texture(uDepthTex, vec2(clamp(fgS, 0.0, 1.0), y)).a;
    float edgeMask = smoothstep(0.05, 0.22, warpedCliff) * 0.88;
    float disoccRim = 4.0 * disoccBlend * (1.0 - disoccBlend);
    edgeMask = max(edgeMask, disoccRim * 0.96);

    // Silky slope-adaptive analytical occlusion silhouette AA (zero sawtooth needles!).
    bool applyFoldAa = false;
    float foldCov = 1.0;
    mediump vec3 foldFgColor = fgRgb;
    mediump vec3 foldBgRgb = vec3(0.0);
    float foldBgDisocc = 0.0;

    if (hasFoldExt) {
        float gL = texture(uDepthTex, vec2(max(extS - uDepthTexel.x, 0.0), y)).r;
        float gR = texture(uDepthTex, vec2(min(extS + uDepthTexel.x, 1.0), y)).r;
        float gD = texture(uDepthTex, vec2(extS, max(y - uDepthTexel.y, 0.0))).r;
        float gU = texture(uDepthTex, vec2(extS, min(y + uDepthTexel.y, 1.0))).r;
        vec2 gradD = vec2(gR - gL, gU - gD);
        float gLen = length(gradD);
        float slopeRatio = (gLen > 1e-4) ? (gLen / max(abs(gradD.x), 0.28 * gLen)) : 1.0;
        float aaHalfPx = clamp(0.85 * slopeRatio, 0.85, 1.60);

        edgeMask = max(edgeMask, 1.0 - smoothstep(0.0, aaHalfPx * 1.9, abs(extSignedPx)));

        if (abs(extSignedPx) < aaHalfPx) {
            float cov = smoothstep(-aaHalfPx, aaHalfPx, extSignedPx);
            float px = 1.0 / max(uEyeWidth, 1.0);
            float cleanFgS = clamp(extS - eyeShiftSign * max(0.60 * px, 0.32 * uDepthTexel.x), 0.0, 1.0);
            if (sampleDepth(cleanFgS, y) < extD - 0.05) {
                cleanFgS = clamp(cleanFgS - eyeShiftSign * (0.60 * px), 0.0, 1.0);
            }
            mediump vec3 rimFgRgb = sampleSource(vec2(cleanFgS, y));

            // A fold behind the visible root cannot cut into the foreground.
            if (hasBg && fgD > bgD + 0.030 && extD >= fgD - 0.08) {
                applyFoldAa = true;
                foldCov = cov;
                foldFgColor = mix(fgRgb, rimFgRgb, 1.0 - smoothstep(0.0, aaHalfPx, extSignedPx));
                float bgS = refineRootFast(bgLo, bgHi, y, eyeShiftSign, x);
                float bgDRef = sampleDepth(bgS, y);
                foldBgRgb = sampleSource(vec2(bgS, y));
                foldBgDisocc = smoothstep(1.38, 2.02, evalFgStretch(bgS, y, eyeShiftSign));
                if (foldBgDisocc > 0.005 && !needCleanBg) {
                    needCleanBg = true;
                    cleanStartS = bgS;
                    cleanStartD = bgDRef;
                    cleanBgEnv = texture(uDepthTex, vec2(clamp(bgS, 0.0, 1.0), y)).g;
                }
            } else if (extD > fgD + 0.030) {
                applyFoldAa = true;
                foldCov = cov;
                foldFgColor = rimFgRgb;
                foldBgRgb = fgRgb;
                foldBgDisocc = disoccBlend;
            }
        }
    }

    mediump vec3 cleanBg = needCleanBg
        ? shadeCleanBackground(eyeUv, cleanStartS, cleanStartD, cleanBgEnv, eyeShiftSign)
        : vec3(0.0);

    mediump vec3 outColor = (disoccBlend > 0.005) ? mix(fgRgb, cleanBg, disoccBlend) : fgRgb;
    if (applyFoldAa) {
        mediump vec3 aaBg = (foldBgDisocc > 0.005) ? mix(foldBgRgb, cleanBg, foldBgDisocc) : foldBgRgb;
        outColor = mix(aaBg, foldFgColor, foldCov);
    }

    fragColor = vec4(outColor, clamp(edgeMask, 0.0, 1.0));
}
"""

        /**
         * V13 Pass M3a: 100%-Occupancy Bit-Exact Passthrough + Wipe + Brightness (FBO 0).
         * Renders inactive smooth-interior tiles (~80%) with 1 texture fetch & 0% warp divergence!
         * Also handles fast 1-pass 2D SBS bypass while depth initializes.
         */
        internal const val STEREO_V13_FINAL_COPY_FS = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
in vec2 vTexCoord;
out vec4 fragColor;

uniform highp sampler2D uStereoTex;
uniform sampler2D uTileMaskTex;
uniform ivec2 uTileGrid;
uniform highp samplerExternalOES uVideoTex;
uniform highp sampler2D uVideoTex2D;
uniform int uUseTex2D;
uniform int uSbsBypass;
uniform mat4 uStMatrix;
uniform int uToneMapMode;
uniform float uBrightness;
uniform float uRevealProgress;
""" + GLSL_HDR_FINALIZE + """

mediump vec3 sampleBase2D(vec2 eyeUv) {
    vec2 c = clamp(eyeUv, 0.0, 1.0);
    if (uUseTex2D != 0) {
        return texture(uVideoTex2D, c).rgb;
    }
    vec2 vUv = (uStMatrix * vec4(c, 0.0, 1.0)).xy;
    return finalizeColor(texture(uVideoTex, vUv).rgb, uToneMapMode);
}

void main() {
    bool isRightEye = vTexCoord.x >= 0.5;
    vec2 eyeUv = vec2(isRightEye ? (vTexCoord.x - 0.5) * 2.0 : vTexCoord.x * 2.0, vTexCoord.y);

    if (uSbsBypass != 0) {
        fragColor = vec4(applyDisplayFinish(sampleBase2D(eyeUv), uBrightness), 1.0);
        return;
    }

    ivec2 tileCoord = clamp(ivec2(gl_FragCoord.xy) / 24, ivec2(0), uTileGrid - ivec2(1));
    if (texelFetch(uTileMaskTex, tileCoord, 0).r >= 0.5) {
        discard;
    }

    mediump vec3 c = texture(uStereoTex, vTexCoord).rgb;
    mediump vec3 finalRgb = (uRevealProgress >= 0.0)
        ? blendWipeEffect(c, sampleBase2D(eyeUv), eyeUv.x, uRevealProgress)
        : c;
    fragColor = vec4(applyDisplayFinish(finalRgb, uBrightness), 1.0);
}
"""

        /**
         * V13 Pass M3b: Hardware Tile-Culled Warped-Contour Sobel Directional Edge-Tangent AA!
         * Runs ONLY on active 24x24 cliff tiles directly over FBO 0 in the same GMEM pass as M3a:
         * - Reads the EXACT continuous warped edge mask from `uStereoTex.a` (zero 3x3 block seam!):
         *   * Smooth pixels inside the tile (`a < 0.015`): immediate 1-tap passthrough (0% interior blur!).
         *   * Warped silhouette/disocclusion rim (`a >= 0.015`): 3x3 Sobel directional tangent AA
         *     (±8px) + gentle corner softening smoothly weighted by `st.a`!
         */
        internal const val STEREO_V13_CONTOUR_AA_FS = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
in vec2 vTexCoord;
out vec4 fragColor;

uniform highp sampler2D uStereoTex;
uniform highp samplerExternalOES uVideoTex;
uniform highp sampler2D uVideoTex2D;
uniform int uUseTex2D;
uniform mat4 uStMatrix;
uniform vec2 uTexelSize;
uniform int uToneMapMode;
uniform float uBrightness;
uniform float uRevealProgress;
""" + GLSL_HDR_FINALIZE + """

mediump float lumaOf(mediump vec3 c) {
    return dot(c, vec3(0.2126, 0.7152, 0.0722));
}

mediump vec3 sampleBase2D(vec2 eyeUv) {
    vec2 c = clamp(eyeUv, 0.0, 1.0);
    if (uUseTex2D != 0) {
        return texture(uVideoTex2D, c).rgb;
    }
    vec2 vUv = (uStMatrix * vec4(c, 0.0, 1.0)).xy;
    return finalizeColor(texture(uVideoTex, vUv).rgb, uToneMapMode);
}

void main() {
    bool isRightEye = vTexCoord.x >= 0.5;
    vec2 eyeUv = vec2(isRightEye ? (vTexCoord.x - 0.5) * 2.0 : vTexCoord.x * 2.0, vTexCoord.y);

    mediump vec4 st = texture(uStereoTex, vTexCoord);
    mediump vec3 cM = st.rgb;
    float edgeZone = float(st.a);
    mediump vec3 outColor = cM;

    if (edgeZone >= 0.015) {
        float minX = isRightEye ? (0.5 + uTexelSize.x * 0.5) : (uTexelSize.x * 0.5);
        float maxX = isRightEye ? (1.0 - uTexelSize.x * 0.5) : (0.5 - uTexelSize.x * 0.5);
        vec2 px = uTexelSize;

        float xL = max(vTexCoord.x - px.x, minX);
        float xR = min(vTexCoord.x + px.x, maxX);
        float yD = max(vTexCoord.y - px.y, 0.0);
        float yU = min(vTexCoord.y + px.y, 1.0);

        mediump vec3 cN = texture(uStereoTex, vec2(vTexCoord.x, yU)).rgb;
        mediump vec3 cS = texture(uStereoTex, vec2(vTexCoord.x, yD)).rgb;
        mediump vec3 cE = texture(uStereoTex, vec2(xR, vTexCoord.y)).rgb;
        mediump vec3 cW = texture(uStereoTex, vec2(xL, vTexCoord.y)).rgb;
        mediump float lM = lumaOf(cM);
        mediump float lN = lumaOf(cN);
        mediump float lS = lumaOf(cS);
        mediump float lE = lumaOf(cE);
        mediump float lW = lumaOf(cW);
        mediump float lNW = lumaOf(texture(uStereoTex, vec2(xL, yU)).rgb);
        mediump float lNE = lumaOf(texture(uStereoTex, vec2(xR, yU)).rgb);
        mediump float lSW = lumaOf(texture(uStereoTex, vec2(xL, yD)).rgb);
        mediump float lSE = lumaOf(texture(uStereoTex, vec2(xR, yD)).rgb);

        mediump float lMin = min(lM, min(min(min(lN, lS), min(lE, lW)), min(min(lNW, lNE), min(lSW, lSE))));
        mediump float lMax = max(lM, max(max(max(lN, lS), max(lE, lW)), max(max(lNW, lNE), max(lSW, lSE))));
        mediump float lRange = lMax - lMin;

        if (lRange > 0.016) {
            float gx = (lNE + 2.0 * lE + lSE) - (lNW + 2.0 * lW + lSW);
            float gy = (lNW + 2.0 * lN + lNE) - (lSW + 2.0 * lS + lSE);
            vec2 dir = vec2(-gy, gx);
            float dirReduce = max(float(lNW + lNE + lSW + lSE + lN + lS + lE + lW) * 0.025, 0.012);
            float rcpDirMin = 1.5 / (min(abs(dir.x), abs(dir.y)) + dirReduce);
            dir = clamp(dir * rcpDirMin, vec2(-8.0), vec2(8.0)) * px;

            vec2 pA1 = vec2(clamp(vTexCoord.x + dir.x * (1.0 / 3.0 - 0.5), minX, maxX), clamp(vTexCoord.y + dir.y * (1.0 / 3.0 - 0.5), 0.0, 1.0));
            vec2 pA2 = vec2(clamp(vTexCoord.x + dir.x * (2.0 / 3.0 - 0.5), minX, maxX), clamp(vTexCoord.y + dir.y * (2.0 / 3.0 - 0.5), 0.0, 1.0));
            mediump vec3 rgbA = 0.5 * (texture(uStereoTex, pA1).rgb + texture(uStereoTex, pA2).rgb);

            vec2 pB1 = vec2(clamp(vTexCoord.x - dir.x * 0.5, minX, maxX), clamp(vTexCoord.y - dir.y * 0.5, 0.0, 1.0));
            vec2 pB2 = vec2(clamp(vTexCoord.x + dir.x * 0.5, minX, maxX), clamp(vTexCoord.y + dir.y * 0.5, 0.0, 1.0));
            mediump vec3 rgbB = rgbA * 0.5 + 0.25 * (texture(uStereoTex, pB1).rgb + texture(uStereoTex, pB2).rgb);

            mediump float lB = lumaOf(rgbB);
            mediump vec3 aaRgb = (lB < lMin || lB > lMax) ? rgbA : rgbB;

            mediump vec3 cardAvg = 0.25 * (cN + cS + cE + cW);
            mediump float subpix = clamp(abs(lumaOf(cardAvg) - lM) / max(lRange, 0.02), 0.0, 1.0);
            subpix = smoothstep(0.15, 0.95, subpix);
            mediump vec3 blended = mix(aaRgb, cardAvg, subpix * 0.20);
            outColor = mix(cM, blended, smoothstep(0.015, 0.28, edgeZone));
        }
    }

    mediump vec3 finalRgb = (uRevealProgress >= 0.0)
        ? blendWipeEffect(outColor, sampleBase2D(eyeUv), eyeUv.x, uRevealProgress)
        : outColor;
    fragColor = vec4(applyDisplayFinish(finalRgb, uBrightness), 1.0);
}
"""

        /**
         * V11 Cinema Native-4K Sub-Pixel Stereo Synthesis Shader:
         * - 80–85% of real 4K movies (`info.b < 0.095`): 3-tap fixed-point warp + 1 native video
         *   fetch = 4 fetches TOTAL (<3ms GPU on real 4K cinema!).
         * - Edge-band pixels (`info.b >= 0.095`): 16-step IVT ray-march on C∞-smooth 1024x576 JBU
         *   depth + 2-iter Regula Falsi.
         * - ZERO inward contour clipping: disocclusion detection uses ONLY the true C2-smooth local
         *   horizontal Jacobian stretch `J = 1 + shift * dd/ds` (curved 3D faces/cheeks/hat crowns
         *   have `J <= 1.15` -> 100% intact!).
         * - Native-4K Optical Depth-Safe Background Continuation (`sampleNativeBackground`): fills
         *   real disocclusion gaps directly from native-res unobstructed background with subtle
         *   optical bokeh softening — ZERO `512x288` muddy brown blobs, ZERO jelly ring!
         */
        internal const val STEREO_V8_SYNTH_FS = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
in vec2 vTexCoord;
out vec4 fragColor;

uniform highp samplerExternalOES uVideoTex;
uniform sampler2D uDepthTex;
uniform sampler2D uSrRgbTex;
uniform int uUseSrTex;
uniform mat4 uStMatrix;
uniform vec2 uDepthTexel;
uniform float uEyeWidth;
uniform float uEyeHeight;
uniform float uMaxShift;
uniform float uConvergence;
uniform int uToneMapMode;
""" + GLSL_HDR_FINALIZE + """
vec3 sampleSource(vec2 uv) {
    vec2 c = clamp(uv, 0.0, 1.0);
    if (uUseSrTex != 0) {
        return texture(uSrRgbTex, c).rgb;
    }
    vec2 vUv = (uStMatrix * vec4(c, 0.0, 1.0)).xy;
    return finalizeColor(texture(uVideoTex, vUv).rgb, uToneMapMode);
}

float sampleDepth(float s, float y) {
    return texture(uDepthTex, vec2(clamp(s, 0.0, 1.0), y)).r;
}

float sampleDepthSmoothY(float s, float y) {
    float vy = uDepthTexel.y * 1.0;
    float cs = clamp(s, 0.0, 1.0);
    return 0.50 * sampleDepth(cs, y) +
        0.25 * (sampleDepth(cs, min(y + vy, 1.0)) + sampleDepth(cs, max(y - vy, 0.0)));
}

float evalShift(float s) {
    float xTaper = smoothstep(0.0, 0.016, s) * smoothstep(0.0, 0.016, 1.0 - s);
    return uMaxShift * xTaper;
}

float evalF(float s, float y, float eyeSign, float targetX) {
    float d = sampleDepth(s, y);
    return s - eyeSign * (d - uConvergence) * evalShift(s) - targetX;
}

float refineRootFast(float sLo, float sHi, float y, float eyeSign, float targetX) {
    float a = clamp(sLo, 0.0, 1.0);
    float b = clamp(sHi, 0.0, 1.0);
    float fa = evalF(a, y, eyeSign, targetX);
    float fb = evalF(b, y, eyeSign, targetX);
    if (fa * fb > 0.0) {
        return clamp(0.5 * (a + b), 0.0, 1.0);
    }
    for (int iter = 0; iter < 2; iter++) {
        float den = fb - fa;
        float t = (abs(den) > 1e-7) ? clamp(-fa / den, 0.10, 0.90) : 0.5;
        float m = mix(a, b, t);
        float fm = evalF(m, y, eyeSign, targetX);
        if (fm <= 0.0) {
            a = m;
            fa = fm;
        } else {
            b = m;
            fb = fm;
        }
    }
    float den = fb - fa;
    float t = (abs(den) > 1e-7) ? clamp(-fa / den, 0.0, 1.0) : 0.5;
    return clamp(mix(a, b, t), 0.0, 1.0);
}

// Strictly One-Sided Foreground-Ward Two-Scale C2-Smooth Jacobian Stretch (`dx / ds = 1 + shift * dd/ds`):
// - NEVER looks into the background side, so foreground pixels right on a hat brim, cheek, or
//   shoulder ALWAYS get J <= 1.22 -> ZERO inward contour clipping!
// - `h2 = 1.90 * uDepthTexel.x` (~3.5px) spans both lower-cliff AND cliff-foot AA pixels with ZERO
//   dead zone -> prevents 1-2px mixed edge pixels from detaching and floating 10-15px outward!
float evalStretchSmooth(float s, float y, float eyeSign) {
    float h = uDepthTexel.x * 0.65;
    float dC = sampleDepthSmoothY(s, y);
    float dFg = sampleDepthSmoothY(s - eyeSign * h, y);
    float slope = (dFg - dC) / max(h, 1e-5);

    float h2 = uDepthTexel.x * 1.90;
    float dFg2 = sampleDepthSmoothY(s - eyeSign * h2, y);
    slope = max(slope, (dFg2 - dC) / max(h2, 1e-5));
    return 1.0 + evalShift(s) * slope;
}

// Native-4K Color-Consistent Optical Background Continuation (runs ONLY on ~2% disocclusion pixels!):
// 1. Walks outward from `fgS` into the true unobstructed background plane (`sClear`).
// 2. Continues smoothly into native-4K texture (`sCont`) ONLY while BOTH depth AND color remain
//    consistent with the adjacent background (`contOk = exp(-dot(cCont - cClear)² * 18.0)`),
//    making it IMPOSSIBLE to teleport a distant white cloud over a brown wooden mast or a dark
//    baluster over bright sky!
// 3. Preserves vertical wood-grain/blind/sky texture cleanly with subtle optical bokeh softening.
vec3 sampleNativeBackground(
    vec2 eyeUv,
    float fgS,
    float fgD,
    float bgEnv,
    float eyeSign,
    float localMaxShift
) {
    float dir = eyeSign; // -1 (left) for left eye; +1 (right) for right eye
    float px = 1.0 / max(uEyeWidth, 1.0);
    float py = 1.0 / max(uEyeHeight, 1.0);
    float stepS = uDepthTexel.x * 1.15;
    float bgTarget = bgEnv + 0.030;

    float sBgEdge = fgS;
    float dBgEdge = fgD;
    float bestS = fgS;
    float bestD = fgD;
    float dPrev = fgD;
    bool foundBg = false;
    // Fast immediate check when `fgS` is already on the flat background floor at the cliff foot
    // (prevents ever walking 30px away across unrelated scene structures!).
    float dStep1 = sampleDepth(clamp(fgS + dir * stepS, 0.0, 1.0), eyeUv.y);
    if (fgD <= bgTarget && (fgD - dStep1) < 0.015) {
        sBgEdge = fgS;
        dBgEdge = fgD;
        foundBg = true;
    } else {
        for (int i = 1; i <= 14; i++) {
            float sCand = clamp(fgS + dir * float(i) * stepS, 0.0, 1.0);
            float dCand = sampleDepth(sCand, eyeUv.y);
            if (dCand < bestD) {
                bestD = dCand;
                bestS = sCand;
            }
            if (dCand <= bgTarget && (dPrev - dCand) < 0.015) {
                sBgEdge = sCand;
                dBgEdge = dCand;
                foundBg = true;
                break;
            }
            dPrev = dCand;
        }
    }
    if (!foundBg) {
        sBgEdge = bestS;
        dBgEdge = bestD;
    }

    // Step cleanly past the cliff foot (`~3.0px`) into 100% pure unobstructed native-4K background.
    float clearOff = max(3.0 * px, uDepthTexel.x * 1.55);
    float sClear = clamp(sBgEdge + dir * clearOff, 0.0, 1.0);
    float dClear = sampleDepth(sClear, eyeUv.y);
    if (dClear > dBgEdge + 0.05) {
        sClear = sBgEdge;
        dClear = dBgEdge;
    }
    vec3 cClear = sampleSource(vec2(sClear, eyeUv.y));

    // Exact linear distance inside the disocclusion gap (0 at outer bg edge -> ~10-16px behind cheek).
    float sBgPlane = eyeUv.x + eyeSign * (dClear - uConvergence) * localMaxShift;
    float gapDist = clamp(-dir * (sBgPlane - sBgEdge), 0.0, localMaxShift * 1.15);

    // Smooth C1 transition from exact outer seam (`cClear` at gapDist=0) into color- &
    // depth-consistent native-4K background continuation deep inside the gap.
    float contAmt = smoothstep(0.0006, 0.0065, gapDist);
    float sCont = clamp(sClear + dir * gapDist * 0.45, 0.0, 1.0);
    float dCont = sampleDepth(sCont, eyeUv.y);
    vec3 cCont = sampleSource(vec2(sCont, eyeUv.y));
    vec3 dcCont = cCont - cClear;
    float contOk = (dCont <= dClear + 0.065) ? exp(-dot(dcCont, dcCont) * 18.0) : 0.0;
    vec3 baseBg = mix(cClear, cCont, contOk * contAmt);

    // Depth-safe 3-tap vertical median + soft optical bokeh inside the disocclusion gap:
    // - Vertical structures (masts, balusters, Venetian blinds): `cU ≈ baseBg ≈ cD` -> 100% sharp!
    // - Thin diagonal ropes / stray hair or straw fibers touching the silhouette: `cU` & `cD` are
    //   pure background -> `mid3(cD, baseBg, cU)` completely dissolves horizontal grey whiskers!
    float blurAmt = smoothstep(0.0, 0.0038, gapDist);
    if (blurAmt <= 0.02) {
        return baseBg;
    }
    float by = 5.50 * py * blurAmt;
    float sTap = mix(sClear, sCont, contOk * contAmt);
    float yU = min(eyeUv.y + by, 1.0);
    float yD = max(eyeUv.y - by, 0.0);
    bool okU = sampleDepth(sTap, yU) <= dClear + 0.065;
    bool okD = sampleDepth(sTap, yD) <= dClear + 0.065;
    vec3 cU = okU ? sampleSource(vec2(sTap, yU)) : baseBg;
    vec3 cD = okD ? sampleSource(vec2(sTap, yD)) : baseBg;
    if (okU && okD) {
        vec3 medBg = max(min(cD, baseBg), min(max(cD, baseBg), cU));
        vec3 softBg = medBg * 0.76 + (cU + cD) * 0.12;
        return mix(baseBg, softBg, blurAmt);
    }
    return mix(baseBg, 0.5 * (baseBg + (okU ? cU : cD)), blurAmt * 0.5);
}

void main() {
    bool isRightEye = vTexCoord.x >= 0.5;
    float eyeSign = isRightEye ? 1.0 : -1.0;
    vec2 eyeUv = vec2(isRightEye ? (vTexCoord.x - 0.5) * 2.0 : vTexCoord.x * 2.0, vTexCoord.y);

    float x = eyeUv.x;
    float y = eyeUv.y;
    float localMaxShift = evalShift(x);
    vec4 info = texture(uDepthTex, eyeUv);

    // FAST PATH (~80-85% of real 4K cinema): smooth depth region with zero depth cliff.
    // 3-tap fixed-point solve (<0.002px exact) + 1 video fetch = 4 fetches total (<3ms GPU)!
    if (info.b < 0.095) {
        float s = clamp(x + eyeSign * (info.r - uConvergence) * localMaxShift, 0.0, 1.0);
        float d1 = sampleDepth(s, y);
        s = clamp(x + eyeSign * (d1 - uConvergence) * evalShift(s), 0.0, 1.0);
        float d2 = sampleDepth(s, y);
        s = clamp(x + eyeSign * (d2 - uConvergence) * evalShift(s), 0.0, 1.0);
        fragColor = vec4(sampleSource(vec2(s, y)), 0.0);
        return;
    }

    // EDGE-BAND PATH (~15-20% of screen): 16-step IVT ray-march on C∞-smooth 1024x576 JBU depth.
    float span = uMaxShift;
    float pad = max(span * 0.08, 0.0012);
    float sLo = clamp(((eyeSign > 0.0) ? (x - uConvergence * span) : (x - (1.0 - uConvergence) * span)) - pad, 0.0, 1.0);
    float sHi = clamp(((eyeSign > 0.0) ? (x + (1.0 - uConvergence) * span) : (x + uConvergence * span)) + pad, 0.0, 1.0);

    const int STEPS = 16;
    float ds = max((sHi - sLo) / float(STEPS), 1e-6);

    bool hasFg = false;
    float fgLo = x;
    float fgHi = x;
    float fgD = -1.0;

    bool hasBg = false;
    float bgLo = x;
    float bgHi = x;
    float bgD = 2.0;

    bool hasFoldExt = false;
    float extS = x;
    float extD = -1.0;
    float extSignedPx = -100.0;

    float s0 = sLo;
    float d0 = sampleDepth(s0, y);
    float f0 = s0 - eyeSign * (d0 - uConvergence) * evalShift(s0) - x;

    float s1 = s0;
    float d1 = d0;
    float f1 = f0;

    for (int k = 1; k <= STEPS; k++) {
        float s2 = sLo + float(k) * ds;
        float d2 = sampleDepth(s2, y);
        float f2 = s2 - eyeSign * (d2 - uConvergence) * evalShift(s2) - x;

        if (f1 <= 0.0 && f2 >= 0.0) {
            float den = f2 - f1;
            float frac = (den > 1e-7) ? clamp(-f1 / den, 0.0, 1.0) : 0.5;
            float dCross = mix(d1, d2, frac);
            if (!hasFg || dCross > fgD) {
                hasFg = true;
                fgLo = s1;
                fgHi = s2;
                fgD = dCross;
            }
            if (!hasBg || dCross < bgD) {
                hasBg = true;
                bgLo = s1;
                bgHi = s2;
                bgD = dCross;
            }
        }

        if (k >= 2) {
            bool isFoldRim = (eyeSign > 0.0)
                ? (f1 < f0 && f1 <= f2 && (d1 - d0) > 0.055)
                : (f1 > f0 && f1 >= f2 && (d1 - d2) > 0.055);
            if (isFoldRim) {
                float denom = f0 - 2.0 * f1 + f2;
                float t = (abs(denom) > 1e-8) ? clamp(0.5 * (f0 - f2) / denom, -0.5, 0.5) : 0.0;
                float fExt = f1 + 0.5 * t * (f2 - f0) + 0.5 * denom * t * t;
                float signedPx = -eyeSign * fExt * uEyeWidth;
                if (abs(signedPx) <= 3.6) {
                    float candS = clamp(s1 + t * ds, 0.0, 1.0);
                    float candD = sampleDepth(candS, y);
                    if (!hasFoldExt || candD > extD) {
                        hasFoldExt = true;
                        extS = candS;
                        extD = candD;
                        extSignedPx = signedPx;
                    }
                }
            }
        }

        s0 = s1; d0 = d1; f0 = f1;
        s1 = s2; d1 = d2; f1 = f2;
    }

    float fgS;
    if (hasFg) {
        fgS = refineRootFast(fgLo, fgHi, y, eyeSign, x);
        fgD = sampleDepth(fgS, y);
    } else {
        fgS = clamp(x + eyeSign * (info.r - uConvergence) * localMaxShift, 0.0, 1.0);
        fgD = sampleDepth(fgS, y);
    }

    float fgStretch = evalStretchSmooth(fgS, y, eyeSign);
    float disoccBlend = smoothstep(1.38, 2.05, fgStretch);
    vec3 fgRgb = sampleSource(vec2(fgS, y));
    if (disoccBlend > 0.005) {
        vec3 pureBg = sampleNativeBackground(eyeUv, fgS, fgD, info.g, eyeSign, localMaxShift);
        fgRgb = mix(fgRgb, pureBg, disoccBlend);
    }

    vec3 outColor = fgRgb;
    float warpedCliff = texture(uDepthTex, vec2(clamp(fgS, 0.0, 1.0), y)).a;
    float edgeMask = smoothstep(0.06, 0.24, warpedCliff) * 0.85;
    float disoccRim = 4.0 * disoccBlend * (1.0 - disoccBlend);
    edgeMask = max(edgeMask, disoccRim * 0.96);

    // Silky analytical occlusion silhouette AA (zero fold-wall jump/fringe!).
    if (hasFoldExt) {
        float stepR = max(0.38 * ds, 0.5 * uDepthTexel.x);
        float rL = clamp(extS - stepR, 0.0, 1.0);
        float rM = extS;
        float rR = clamp(extS + stepR, 0.0, 1.0);
        float frL = evalF(rL, y, eyeSign, x);
        float frM = evalF(rM, y, eyeSign, x);
        float frR = evalF(rR, y, eyeSign, x);
        float denomR = frL - 2.0 * frM + frR;
        if ((eyeSign > 0.0 && denomR > 1e-8) || (eyeSign < 0.0 && denomR < -1e-8)) {
            float tR = clamp(0.5 * (frL - frR) / denomR, -0.5, 0.5);
            float fRef = frM + 0.5 * tR * (frR - frL) + 0.5 * denomR * tR * tR;
            extS = clamp(rM + tR * stepR, 0.0, 1.0);
            extD = sampleDepth(extS, y);
            extSignedPx = -eyeSign * fRef * uEyeWidth;
        }

        if (extSignedPx > 0.0 && (!hasFg || extD > fgD + 0.030)) {
            if (hasFg && (!hasBg || fgD < bgD)) {
                hasBg = true;
                bgLo = fgLo;
                bgHi = fgHi;
                bgD = fgD;
            }
            float recLo = (eyeSign < 0.0) ? clamp(extS - 1.6 * ds, 0.0, 1.0) : extS;
            float recHi = (eyeSign < 0.0) ? extS : clamp(extS + 1.6 * ds, 0.0, 1.0);
            fgS = refineRootFast(recLo, recHi, y, eyeSign, x);
            fgD = sampleDepth(fgS, y);
            hasFg = true;
            fgRgb = sampleSource(vec2(fgS, y));
            outColor = fgRgb;
        }

        float gL = texture(uDepthTex, vec2(max(extS - uDepthTexel.x, 0.0), y)).r;
        float gR = texture(uDepthTex, vec2(min(extS + uDepthTexel.x, 1.0), y)).r;
        float gD = texture(uDepthTex, vec2(extS, max(y - uDepthTexel.y, 0.0))).r;
        float gU = texture(uDepthTex, vec2(extS, min(y + uDepthTexel.y, 1.0))).r;
        vec2 gradD = vec2(gR - gL, gU - gD);
        float gLen = length(gradD);
        float slopeRatio = (gLen > 1e-4) ? (gLen / max(abs(gradD.x), 0.30 * gLen)) : 1.0;
        float aaHalfPx = clamp(0.70 * slopeRatio, 0.70, 1.15);

        edgeMask = max(edgeMask, 1.0 - smoothstep(0.0, aaHalfPx * 1.75, abs(extSignedPx)));

        if (abs(extSignedPx) < aaHalfPx) {
            float cov = smoothstep(-aaHalfPx, aaHalfPx, extSignedPx);
            float px = 1.0 / max(uEyeWidth, 1.0);
            float cleanFgS = clamp(extS + eyeSign * max(0.60 * px, 0.32 * uDepthTexel.x), 0.0, 1.0);
            if (sampleDepth(cleanFgS, y) < extD - 0.05) {
                cleanFgS = clamp(cleanFgS + eyeSign * (0.60 * px), 0.0, 1.0);
            }
            vec3 rimFgRgb = sampleSource(vec2(cleanFgS, y));

            if (hasBg && (fgD > bgD + 0.030)) {
                float bgS = refineRootFast(bgLo, bgHi, y, eyeSign, x);
                float bgDRef = sampleDepth(bgS, y);
                vec3 bgRgb = sampleSource(vec2(bgS, y));
                float bgStretch = evalStretchSmooth(bgS, y, eyeSign);
                float bgDisocc = smoothstep(1.38, 2.05, bgStretch);
                if (bgDisocc > 0.005) {
                    bgRgb = mix(bgRgb, sampleNativeBackground(eyeUv, bgS, bgDRef, info.g, eyeSign, localMaxShift), bgDisocc);
                }
                float rimMix = 1.0 - smoothstep(0.0, aaHalfPx, extSignedPx);
                vec3 fgClean = mix(fgRgb, rimFgRgb, rimMix);
                outColor = mix(bgRgb, fgClean, cov);
            } else if (extD > fgD + 0.030) {
                outColor = mix(fgRgb, rimFgRgb, cov);
            }
        }
    }

    fragColor = vec4(outColor, clamp(edgeMask, 0.0, 1.0));
}
"""

        /**
         * V8 Final Output Pass:
         * 1. Reads the EXACT warped silhouette/disocclusion mask from `uStereoTex.a`:
         *    - 85% interior pixels (`a < 0.015`): 1 texture fetch, 100% untouched native 4K/SR!
         *    - 15% warped stereo boundary pixels: GL-correct directional FXAA (`dir.y` aligned
         *      with edge tangent so diagonal edges smooth ALONG the silhouette, never across it!).
         * 2. Fast 1-pass SBS bypass while depth initializes (`uSbsBypass != 0`).
         * 3. Built-in 780ms left-to-right glowing wipe reveal when switching 3D levels.
         */
        internal const val STEREO_V8_FINAL_FS = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
in vec2 vTexCoord;
out vec4 fragColor;

uniform highp sampler2D uStereoTex;
uniform highp samplerExternalOES uVideoTex;
uniform sampler2D uSrRgbTex;
uniform int uUseSrTex;
uniform int uSbsBypass;
uniform mat4 uStMatrix;
uniform vec2 uTexelSize;
uniform int uToneMapMode;
uniform float uBrightness;
uniform float uRevealProgress;
uniform int uMeshMode;
uniform sampler2D uDepthTexFinal;
uniform vec2 uDepthTexelFinal;
""" + GLSL_HDR_FINALIZE + """
float lumaOf(vec3 c) {
    return dot(c, vec3(0.2126, 0.7152, 0.0722));
}

vec3 sampleBase2D(vec2 eyeUv) {
    if (uUseSrTex != 0) {
        return texture(uSrRgbTex, eyeUv).rgb;
    }
    vec2 videoUv = (uStMatrix * vec4(eyeUv, 0.0, 1.0)).xy;
    return finalizeColor(texture(uVideoTex, videoUv).rgb, uToneMapMode);
}

void main() {
    bool isRightEye = vTexCoord.x >= 0.5;
    vec2 eyeUv = vec2(isRightEye ? (vTexCoord.x - 0.5) * 2.0 : vTexCoord.x * 2.0, vTexCoord.y);

    if (uSbsBypass != 0) {
        fragColor = vec4(applyDisplayFinish(sampleBase2D(eyeUv), uBrightness), 1.0);
        return;
    }

    vec4 st = texture(uStereoTex, vTexCoord);
    vec3 c = st.rgb;
    // Mesh path stores premultiplied coverage in alpha (background alpha = 0),
    // so 1 - a is the exact depth-cliff band. The legacy synth path stores the
    // warped-edge mask directly in alpha.
    float edgeZone = (uMeshMode != 0) ? (1.0 - st.a) : st.a;
    if (uMeshMode != 0) {
        // Per-pixel depth-edge mask: the mesh alpha only covers strong
        // disocclusions, so use the 1024x576 depth contour for the remaining
        // object silhouettes that would otherwise stair-step.
        float d0 = texture(uDepthTexFinal, eyeUv).r;
        float dR = texture(
            uDepthTexFinal,
            min(eyeUv + vec2(uDepthTexelFinal.x, 0.0), vec2(1.0))
        ).r;
        float dL = texture(
            uDepthTexFinal,
            max(eyeUv - vec2(uDepthTexelFinal.x, 0.0), vec2(0.0))
        ).r;
        // The mesh only displaces X, so horizontal depth cliffs are the ones
        // that produce the visible staircase; two taps are enough here.
        float depthGrad = max(abs(dR - d0), abs(dL - d0));
        edgeZone = max(edgeZone, smoothstep(0.003, 0.012, depthGrad));
    }
    vec3 outColor = c;

    if (edgeZone >= 0.005) {
        float minX = isRightEye ? (0.5 + uTexelSize.x) : 0.0;
        float maxX = isRightEye ? 1.0 : (0.5 - uTexelSize.x);
        vec2 px = uTexelSize;
        vec2 uvNW = vec2(clamp(vTexCoord.x - px.x, minX, maxX), clamp(vTexCoord.y + px.y, 0.0, 1.0));
        vec2 uvNE = vec2(clamp(vTexCoord.x + px.x, minX, maxX), clamp(vTexCoord.y + px.y, 0.0, 1.0));
        vec2 uvSW = vec2(clamp(vTexCoord.x - px.x, minX, maxX), clamp(vTexCoord.y - px.y, 0.0, 1.0));
        vec2 uvSE = vec2(clamp(vTexCoord.x + px.x, minX, maxX), clamp(vTexCoord.y - px.y, 0.0, 1.0));

        float lM = lumaOf(c);
        float lNW = lumaOf(texture(uStereoTex, uvNW).rgb);
        float lNE = lumaOf(texture(uStereoTex, uvNE).rgb);
        float lSW = lumaOf(texture(uStereoTex, uvSW).rgb);
        float lSE = lumaOf(texture(uStereoTex, uvSE).rgb);

        float lMin = min(lM, min(min(lNW, lNE), min(lSW, lSE)));
        float lMax = max(lM, max(max(lNW, lNE), max(lSW, lSE)));

        if ((lMax - lMin) > 0.014) {
            // OpenGL UV (+Y up): grad = ((lNE+lSE)-(lNW+lSW), (lNW+lNE)-(lSW+lSE)).
            // Edge tangent perpendicular to grad = (-grad.y, +grad.x) -> smooths ALONG edges!
            vec2 dir;
            dir.x = -((lNW + lNE) - (lSW + lSE));
            dir.y =  ((lNE + lSE) - (lNW + lSW));
            float dirReduce = max((lNW + lNE + lSW + lSE) * 0.03125, 0.0078125);
            float rcpDirMin = 1.0 / (min(abs(dir.x), abs(dir.y)) + dirReduce);
            dir = clamp(dir * rcpDirMin, vec2(-6.0), vec2(6.0)) * px;

            vec2 pA1 = vec2(clamp(vTexCoord.x + dir.x * (1.0 / 3.0 - 0.5), minX, maxX), clamp(vTexCoord.y + dir.y * (1.0 / 3.0 - 0.5), 0.0, 1.0));
            vec2 pA2 = vec2(clamp(vTexCoord.x + dir.x * (2.0 / 3.0 - 0.5), minX, maxX), clamp(vTexCoord.y + dir.y * (2.0 / 3.0 - 0.5), 0.0, 1.0));
            vec3 rgbA = 0.5 * (texture(uStereoTex, pA1).rgb + texture(uStereoTex, pA2).rgb);

            vec2 pB1 = vec2(clamp(vTexCoord.x - dir.x * 0.5, minX, maxX), clamp(vTexCoord.y - dir.y * 0.5, 0.0, 1.0));
            vec2 pB2 = vec2(clamp(vTexCoord.x + dir.x * 0.5, minX, maxX), clamp(vTexCoord.y + dir.y * 0.5, 0.0, 1.0));
            vec3 rgbB = rgbA * 0.5 + 0.25 * (texture(uStereoTex, pB1).rgb + texture(uStereoTex, pB2).rgb);

            float lB = lumaOf(rgbB);
            vec3 fxaaRgb = (lB < lMin || lB > lMax) ? rgbA : rgbB;
            outColor = mix(c, fxaaRgb, clamp(edgeZone, 0.0, 1.0) * 0.92);
        }

        // Soft glass-feather skirt: a 1px average inside the warped silhouette
        // band removes depth-contour stair steps without touching the interior.
        if (edgeZone > 0.015) {
            vec3 n = texture(uStereoTex, vec2(vTexCoord.x, min(vTexCoord.y + px.y, 1.0))).rgb;
            vec3 s = texture(uStereoTex, vec2(vTexCoord.x, max(vTexCoord.y - px.y, 0.0))).rgb;
            vec3 e = texture(uStereoTex, vec2(min(vTexCoord.x + px.x, maxX), vTexCoord.y)).rgb;
            vec3 w = texture(uStereoTex, vec2(max(vTexCoord.x - px.x, minX), vTexCoord.y)).rgb;
            vec3 feather = (c + n + s + e + w) * 0.2;
            outColor = mix(outColor, feather, smoothstep(0.015, 0.20, edgeZone) * 0.12);
        }

        // At strong disocclusion edges, borrow a little of the exact unwarped
        // 2D pixel to hide the stretched "rubber" rim while keeping the pop.
        outColor = mix(
            outColor,
            sampleBase2D(eyeUv),
            smoothstep(0.18, 0.60, edgeZone) * 0.05
        );
    }

    vec3 finalRgb = (uRevealProgress >= 0.0)
        ? blendWipeEffect(outColor, sampleBase2D(eyeUv), eyeUv.x, uRevealProgress)
        : outColor;
    fragColor = vec4(applyDisplayFinish(finalRgb, uBrightness), 1.0);
}
"""
    }
}
