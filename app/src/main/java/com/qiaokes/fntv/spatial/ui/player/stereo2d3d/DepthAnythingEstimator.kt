package com.qiaokes.fntv.spatial.ui.player.stereo2d3d

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.os.SystemClock
import android.system.Os
import android.util.Log
import com.qiaokes.fntv.spatial.domain.model.DepthModel
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Collections

enum class DepthAccelerator(val displayName: String) {
    UNINITIALIZED("未启动"),
    LOADING("正在加载模型"),
    NPU_HTP("Hexagon NPU FP16"),
    GPU_QNN("Adreno QNN GPU FP16"),
    CPU_XNNPACK("CPU ORT"),
    FAILED("模型不可用"),
}

data class DepthTelemetry(
    val accelerator: DepthAccelerator = DepthAccelerator.UNINITIALIZED,
    val inferenceMs: Float = 0f,
    val depthFps: Float = 0f,
    val error: String? = null,
    val model: DepthModel? = null,
)

internal data class GpuDepthEstimate(
    val rawDepthBuffer: FloatBuffer,
    val params: GpuDepthFrameParams,
)

/**
 * Runs the selected depth model at its native shape. Only ONNX Runtime and
 * the worker threads are shared across models. Tensor buffers, normalization
 * history and compiled HTP graphs all belong to one specific model.
 *
 * 3-tier automatic accelerator fallback chain with warm-up + finite output
 * verification:
 *   1. Qualcomm QNN Hexagon HTP NPU (FP16 + persistent context cache)
 *   2. Qualcomm QNN Adreno GPU (FP16)
 *   3. Multi-threaded CPU ORT
 */
internal class DepthAnythingEstimator(
    context: Context,
    val model: DepthModel,
) {
    private val width = model.width
    private val height = model.height
    private val pixelCount = width * height
    private val nchwShape = longArrayOf(1, 3, height.toLong(), width.toLong())
    private val nhwcShape = longArrayOf(1, height.toLong(), width.toLong(), 3)
    private val outputShape = longArrayOf(1, 1, height.toLong(), width.toLong())
    private val files = when (model) {
        DepthModel.EDGEPAD -> ModelFiles(
            "models/edgepad", "zipdepth_wide_512x288.onnx", null,
            "ort_edgepad_512x288_009031fc_src", "ort_edgepad_512x288_ctx", "edgepad_009031fc_htp.onnx",
        )
        DepthModel.ZIPDEPTH -> ModelFiles(
            "models/zipdepth", "zipdepth_base_npu.onnx", null,
            "ort_zip_896x512_7fa31d25_src", "ort_zip_896x512_ctx", "zip_7fa31d25_htp.onnx",
        )
        DepthModel.DA3_SMALL -> ModelFiles(
            "models/depth_anything_v3", "depth_anything_v3.onnx", "depth_anything_v3.data",
            "ort_dav3_fp16_src", "ort_dav3_fp16_ctx", "dav3_small_htp_v1.onnx",
        )
    }
    private val appContext = context.applicationContext
    private val postProcessor = DepthPostProcessor(width, height, model.outputsDisparity)

    private val ortEnv: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }
    @Volatile private var session: OrtSession? = null
    private var inputName: String = DEFAULT_INPUT_NAME
    @Volatile
    private var inputIsNchw: Boolean = true
    private var activeInputShape: LongArray = nchwShape
    private var outputName = "depth"
    private var activeOutputShape = outputShape

    // Double-buffered input staging so prep thread prepares frame N+1 in parallel
    // while Hexagon HTP executes frame N.
    private val inputFloats = Array(2) { FloatArray(pixelCount * 3) }
    private val inputBuffers = Array(2) {
        ByteBuffer.allocateDirect(pixelCount * 3 * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder())
    }
    private val inputFloatViews = Array(2) { idx -> inputBuffers[idx].asFloatBuffer() }

    // The renderer supplies its own per-frame buffers. Standalone callers can
    // request the next scratch buffer without allocating one on every inference.
    private val scratchOutputs by lazy {
        Array(2) {
            ByteBuffer.allocateDirect(pixelCount * Float.SIZE_BYTES)
                .order(ByteOrder.nativeOrder()).asFloatBuffer()
        }
    }
    private var nextRawOutIndex = 0

    // Legacy CPU-fallback output array for estimate().
    private val outputFloats = FloatArray(pixelCount)

    @Volatile
    var telemetry: DepthTelemetry = DepthTelemetry()
        private set

    private var emaInferenceMs = 0f
    private var emaPreMs = 0f
    private var emaRunMs = 0f
    private var emaPostMs = 0f
    private var fpsWindowStartNs = 0L
    private var fpsWindowFrames = 0
    private var lastTelemetryPublishedMs = 0L
    private var estimatedFrames = 0L

    val isReady: Boolean
        get() = session != null

    /**
     * Loads the selected ONNX model (or its precompiled QNN HTP FP16
     * context binary cache) and initializes the fastest working accelerator tier.
     * Must be called off the main thread.
     */
    fun initialize(): DepthTelemetry {
        if (session != null) return telemetry
        telemetry = DepthTelemetry(accelerator = DepthAccelerator.LOADING, model = model)

        cleanupLegacyCaches()
        val nativeDir = appContext.applicationInfo.nativeLibraryDir
        configureQualcommEnv(nativeDir)

        val tiers = listOf(
            DepthAccelerator.NPU_HTP,
            DepthAccelerator.GPU_QNN,
            DepthAccelerator.CPU_XNNPACK,
        )

        var lastError: Throwable? = null
        for (tier in tiers) {
            val startMs = SystemClock.elapsedRealtime()
            val result = tryInitTier(tier, nativeDir)
            if (result.isSuccess) {
                val initMs = SystemClock.elapsedRealtime() - startMs
                val warmupMs = result.getOrThrow()
                emaInferenceMs = warmupMs
                Log.i(
                    TAG,
                    "Initialized ${model.label} on ${tier.displayName} " +
                        "(init=${initMs}ms, warmup=${"%.1f".format(warmupMs)}ms)",
                )
                postProcessor.reset()
                val ready = DepthTelemetry(
                    accelerator = tier,
                    model = model,
                    inferenceMs = warmupMs,
                )
                telemetry = ready
                return ready
            } else {
                lastError = result.exceptionOrNull()
                Log.w(TAG, "Tier ${tier.displayName} unavailable; trying next tier", lastError)
            }
        }

        val failed = DepthTelemetry(
            accelerator = DepthAccelerator.FAILED,
            model = model,
            error = "未能初始化推理加速后端：${lastError?.message ?: "未知错误"}",
        )
        telemetry = failed
        return failed
    }

    fun resetTemporalState() {
        fpsWindowStartNs = 0L
        fpsWindowFrames = 0
        postProcessor.reset()
    }

    /**
     * Converts tightly packed model-sized RGBA8888 pixels into staged direct input buffer
     * [bufIndex] (`0` or `1`). Safe to invoke on the parallel prep thread while Hexagon
     * HTP is concurrently executing inference on `bufIndex xor 1`.
     */
    fun prepareInputBuffer(rgba: ByteArray, bufIndex: Int) {
        val idx = bufIndex and 1
        val floats = inputFloats[idx]
        if (inputIsNchw) {
            postProcessor.rgbaBytesToRgbNchwFloats(rgba, floats)
        } else {
            postProcessor.rgbaBytesToRgbFloats(rgba, floats)
        }
        val view = inputFloatViews[idx]
        view.rewind()
        view.put(floats)
        view.rewind()
    }

    /** Pin a direct output buffer so ORT can write straight into a presentation slot. */
    fun estimatePreparedForGpu(bufIndex: Int, destination: FloatBuffer? = null): GpuDepthEstimate? {
        val active = session ?: return null
        val idx = bufIndex and 1
        val rawDst = destination ?: scratchOutputs[nextRawOutIndex].also {
            nextRawOutIndex = nextRawOutIndex xor 1
        }
        val t0 = SystemClock.elapsedRealtimeNanos()

        try {
            val view = inputFloatViews[idx]
            view.rewind()
            OnnxTensor.createTensor(ortEnv, view, activeInputShape).use { inputTensor ->
                runInto(active, Collections.singletonMap(inputName, inputTensor), outputName, activeOutputShape, rawDst)
            }
        } catch (error: Throwable) {
            Log.e(TAG, "Depth inference failed on ${telemetry.accelerator}", error)
            return null
        }
        val tRun = SystemClock.elapsedRealtimeNanos()

        val params = postProcessor.analyzeRawDepthForGpu(rawDst)
        if (!params.valid) {
            return null
        }
        val t1 = SystemClock.elapsedRealtimeNanos()
        recordTelemetry(
            preMs = 0f,
            runMs = (tRun - t0) / 1_000_000f,
            postMs = (t1 - tRun) / 1_000_000f,
            elapsedMs = (t1 - t0) / 1_000_000f,
            finishedNs = t1,
        )
        return GpuDepthEstimate(rawDepthBuffer = rawDst, params = params)
    }

    /**
     * Legacy CPU-post estimation pass on tightly packed model-sized RGBA8888 pixels
     * writing temporally stabilized `[0, 1]` disparity floats into [dstDepth].
     */
    fun estimate(rgba: ByteArray, dstDepth: FloatArray): Boolean {
        val active = session ?: return false
        val t0 = SystemClock.elapsedRealtimeNanos()

        prepareInputBuffer(rgba, 0)
        val tPre = SystemClock.elapsedRealtimeNanos()

        try {
            val view = inputFloatViews[0]
            view.rewind()
            OnnxTensor.createTensor(ortEnv, view, activeInputShape).use { inputTensor ->
                val inputs = Collections.singletonMap(inputName, inputTensor)
                synchronized(HtpInferenceLock) {
                    try {
                        active.run(inputs).use { result ->
                            HtpInferenceLock.markFinished()
                            val outTensor = result.get(0) as OnnxTensor
                            val outBuf = outTensor.floatBuffer
                            outBuf.rewind()
                            outBuf.get(outputFloats, 0, outputFloats.size)
                        }
                    } catch (error: Throwable) {
                        HtpInferenceLock.markFinished()
                        throw error
                    }
                }
            }
        } catch (error: Throwable) {
            Log.e(TAG, "Depth inference failed on ${telemetry.accelerator}", error)
            return false
        }
        val tRun = SystemClock.elapsedRealtimeNanos()

        postProcessor.stabilizeDepth(outputFloats, dstDepth)

        val t1 = SystemClock.elapsedRealtimeNanos()
        recordTelemetry(
            preMs = (tPre - t0) / 1_000_000f,
            runMs = (tRun - tPre) / 1_000_000f,
            postMs = (t1 - tRun) / 1_000_000f,
            elapsedMs = (t1 - t0) / 1_000_000f,
            finishedNs = t1,
        )
        return true
    }

    private fun runInto(
        active: OrtSession,
        inputs: Map<String, OnnxTensor>,
        name: String,
        shape: LongArray,
        destination: FloatBuffer,
    ) {
        destination.clear()
        OnnxTensor.createTensor(ortEnv, destination, shape).use { output ->
            val pinned = Collections.singletonMap(name, output)
            synchronized(HtpInferenceLock) {
                try {
                    active.run(inputs, pinned).close()
                } finally {
                    HtpInferenceLock.markFinished()
                }
            }
        }
        destination.rewind()
    }

    private fun recordTelemetry(
        preMs: Float,
        runMs: Float,
        postMs: Float,
        elapsedMs: Float,
        finishedNs: Long,
    ) {
        emaPreMs = if (emaPreMs <= 0f) preMs else emaPreMs * 0.85f + preMs * 0.15f
        emaRunMs = if (emaRunMs <= 0f) runMs else emaRunMs * 0.85f + runMs * 0.15f
        emaPostMs = if (emaPostMs <= 0f) postMs else emaPostMs * 0.85f + postMs * 0.15f
        emaInferenceMs = if (emaInferenceMs <= 0f) elapsedMs else emaInferenceMs * 0.85f + elapsedMs * 0.15f
        // Count completions over wall time. A 24 fps source can never supply
        // 80 depth frames/s, even when one inference takes only 12 ms.
        if (fpsWindowStartNs == 0L) {
            fpsWindowStartNs = finishedNs
        } else {
            fpsWindowFrames++
        }
        val windowNs = finishedNs - fpsWindowStartNs
        val fps = if (windowNs > 0L) fpsWindowFrames * 1_000_000_000f / windowNs else 0f
        estimatedFrames++
        val nowMs = SystemClock.elapsedRealtime()
        if (estimatedFrames == 1L || (nowMs - lastTelemetryPublishedMs) >= TELEMETRY_PUBLISH_INTERVAL_MS) {
            fpsWindowStartNs = finishedNs
            fpsWindowFrames = 0
            lastTelemetryPublishedMs = nowMs
            val roundedMs = kotlin.math.round(emaInferenceMs).coerceAtLeast(1f)
            val roundedFps = kotlin.math.round(fps)
            telemetry = telemetry.copy(
                inferenceMs = roundedMs,
                depthFps = roundedFps,
            )
        }
        if (estimatedFrames == 1L || estimatedFrames % 60L == 0L) {
            Log.i(
                TAG,
                "Steady depth #$estimatedFrames on ${telemetry.accelerator.displayName}: " +
                    "total=${"%.1f".format(emaInferenceMs)}ms " +
                    "(pre=${"%.1f".format(emaPreMs)}ms, run=${"%.1f".format(emaRunMs)}ms, post=${"%.1f".format(emaPostMs)}ms) " +
                    "(~${"%.1f".format(fps)} fps)",
            )
        }
    }

    fun close() {
        runCatching { session?.close() }
        session = null
        postProcessor.reset()
        telemetry = DepthTelemetry(accelerator = DepthAccelerator.UNINITIALIZED)
    }

    private fun tryInitTier(tier: DepthAccelerator, nativeDir: String): Result<Float> {
        return when (tier) {
            DepthAccelerator.NPU_HTP -> tryInitHtpWithCache(nativeDir)
            DepthAccelerator.GPU_QNN -> tryInitSessionFromSource(tier, nativeDir)
            DepthAccelerator.CPU_XNNPACK -> tryInitSessionFromSource(tier, nativeDir)
            else -> Result.failure(IllegalArgumentException("Unsupported tier $tier"))
        }
    }

    private fun tryInitHtpWithCache(nativeDir: String): Result<Float> {
        val ctxDir = File(appContext.cacheDir, files.contextDir).apply { mkdirs() }
        val ctxFile = File(ctxDir, files.contextName)
        val qnnOptions = buildQnnHtpOptions(nativeDir)

        // Fast path: load already-compiled QNN HTP context binary directly (< 400 ms).
        if (ctxFile.exists() && ctxFile.length() >= MIN_VALID_CTX_BYTES) {
            Log.i(TAG, "Loading cached QNN HTP context binary (${ctxFile.length() / (1024 * 1024)} MB)")
            val cachedResult = openAndValidateSession(
                modelPath = ctxFile.absolutePath,
                tier = DepthAccelerator.NPU_HTP,
                configure = { opts ->
                    opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    opts.setIntraOpNumThreads(3)
                    opts.addConfigEntry("session.intra_op.allow_spinning", "0")
                    opts.addQnn(qnnOptions)
                },
            )
            if (cachedResult.isSuccess) {
                cleanupExtractedSourceDataIfEmbedded(ctxFile)
                return cachedResult
            }
            Log.w(
                TAG,
                "Cached QNN HTP context failed to load; deleting and recompiling",
                cachedResult.exceptionOrNull(),
            )
            runCatching { ctxFile.delete() }
        }

        // Compile path (first run only): extract ONNX + external weights, compile on HTP,
        // and persist the embedded EPContext binary for instant subsequent launches.
        val srcOnnx = runCatching { ensureSourceModelExtracted() }
            .getOrElse { return Result.failure(it) }
        runCatching { ctxFile.delete() }

        Log.i(TAG, "Compiling ${model.label} (FP16) for Hexagon HTP NPU (first-time cache build)...")
        val compiledResult = openAndValidateSession(
            modelPath = srcOnnx.absolutePath,
            tier = DepthAccelerator.NPU_HTP,
            configure = { opts ->
                opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                opts.setIntraOpNumThreads(3)
                opts.addConfigEntry("session.intra_op.allow_spinning", "0")
                opts.addConfigEntry("ep.context_enable", "1")
                opts.addConfigEntry("ep.context_file_path", ctxFile.absolutePath)
                opts.addConfigEntry("ep.context_embed_mode", "1")
                opts.addQnn(qnnOptions)
            },
        )
        if (compiledResult.isSuccess) {
            if (ctxFile.exists()) {
                Log.i(
                    TAG,
                    "Saved persistent QNN HTP context cache: ${ctxFile.name} (${ctxFile.length() / (1024 * 1024)} MB)",
                )
                cleanupExtractedSourceDataIfEmbedded(ctxFile)
            }
        } else {
            runCatching { ctxFile.delete() }
        }
        return compiledResult
    }

    private fun tryInitSessionFromSource(tier: DepthAccelerator, nativeDir: String): Result<Float> {
        val srcOnnx = runCatching { ensureSourceModelExtracted() }
            .getOrElse { return Result.failure(it) }
        return openAndValidateSession(
            modelPath = srcOnnx.absolutePath,
            tier = tier,
            configure = { opts ->
                opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                when (tier) {
                    DepthAccelerator.GPU_QNN -> {
                        opts.setIntraOpNumThreads(2)
                        opts.addQnn(
                            mapOf(
                                "backend_path" to File(nativeDir, "libQnnGpu.so").absolutePath,
                            ),
                        )
                    }
                    DepthAccelerator.CPU_XNNPACK -> {
                        opts.setIntraOpNumThreads(4)
                    }
                    else -> Unit
                }
            },
        )
    }

    private fun openAndValidateSession(
        modelPath: String,
        tier: DepthAccelerator,
        configure: (OrtSession.SessionOptions) -> Unit,
    ): Result<Float> {
        var candidateSession: OrtSession? = null
        return try {
            OrtSession.SessionOptions().use { options ->
                configure(options)
                candidateSession = ortEnv.createSession(modelPath, options)
            }
            val active = checkNotNull(candidateSession)

            val resolvedInputName = active.inputNames.firstOrNull()
                ?: error("Model has no inputs")
            val resolvedOutputName = active.outputNames.firstOrNull()
                ?: error("Model has no outputs")
            val inInfo = active.inputInfo[resolvedInputName]?.info as? TensorInfo
            val outInfo = active.outputInfo[resolvedOutputName]?.info as? TensorInfo
            val inShape = inInfo?.shape ?: nchwShape
            val outShape = outInfo?.shape ?: outputShape
            val isNchw = inShape.size == 4 && inShape[1] == 3L
            val tensorShape = if (isNchw) nchwShape else nhwcShape

            check(inShape.contentEquals(tensorShape)) { "Unexpected ${model.label} input ${inShape.contentToString()}" }
            check(outShape.filter { it != 1L } == outputShape.filter { it != 1L }) {
                "Unexpected ${model.label} output ${outShape.contentToString()}"
            }
            Log.i(
                TAG,
                "Tier ${tier.displayName} tensors in=$resolvedInputName${inShape.contentToString()} " +
                    "(${inInfo?.type}) out=$resolvedOutputName${outShape.contentToString()} " +
                    "(${outInfo?.type}) layout=${if (isNchw) "NCHW" else "NHWC"}",
            )

            // Warm-up with a synthetic gradient pattern and verify finite non-flat output.
            fillWarmupGradient(isNchw)
            val warmupView = inputFloatViews[0]
            warmupView.rewind()
            warmupView.put(inputFloats[0])
            warmupView.rewind()

            var warmupMs = 0f
            OnnxTensor.createTensor(ortEnv, warmupView, tensorShape).use { warmupTensor ->
                val inputs = Collections.singletonMap(resolvedInputName, warmupTensor)
                // First run primes FastRPC/VTCM buffers; measure second run for true steady-state ms.
                synchronized(HtpInferenceLock) {
                    try {
                        active.run(inputs).close()
                    } finally {
                        HtpInferenceLock.markFinished()
                    }
                }
                val warmupOutput = ByteBuffer.allocateDirect(pixelCount * Float.SIZE_BYTES)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer()
                val t0 = SystemClock.elapsedRealtimeNanos()
                runInto(active, inputs, resolvedOutputName, outShape, warmupOutput)
                warmupOutput.get(outputFloats)
                warmupMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000f
            }

            var finiteCount = 0
            var minV = Float.POSITIVE_INFINITY
            var maxV = Float.NEGATIVE_INFINITY
            var idx = 0
            while (idx < outputFloats.size) {
                val v = outputFloats[idx]
                if (v.isFinite()) {
                    finiteCount++
                    if (v < minV) minV = v
                    if (v > maxV) maxV = v
                }
                idx += 64
            }
            check(finiteCount > 100 && maxV > minV) {
                "Invalid depth output on ${tier.displayName} (finite=$finiteCount min=$minV max=$maxV)"
            }
            Log.i(
                TAG,
                "Warmup verified on ${tier.displayName}: finite=$finiteCount " +
                    "range=[${"%.4f".format(minV)}, ${"%.4f".format(maxV)}] " +
                    "steady=${"%.1f".format(warmupMs)}ms",
            )

            inputName = resolvedInputName
            inputIsNchw = isNchw
            activeInputShape = tensorShape
            outputName = resolvedOutputName
            activeOutputShape = outShape
            session = active
            Result.success(warmupMs)
        } catch (error: Throwable) {
            runCatching { candidateSession?.close() }
            Result.failure(error)
        }
    }

    private fun buildQnnHtpOptions(nativeDir: String): Map<String, String> = mapOf(
        "backend_path" to File(nativeDir, "libQnnHtp.so").absolutePath,
        // Burst finishes each FP16 pass cleanly and yields Hexagon HTP back to
        // PICO 6DoF SLAM (`pvrtrackingservice`) during the 48ms breathing window.
        "htp_performance_mode" to "burst",
        "qnn_context_priority" to "low",
        "htp_graph_finalization_optimization_mode" to "3",
        // Enable native Hexagon HTP FP16 execution for float ONNX.
        "enable_htp_fp16_precision" to "1",
        "enable_htp_shared_memory_allocator" to "1",
        "rpc_control_latency" to "10",
    )

    private fun configureQualcommEnv(nativeDir: String) {
        runCatching {
            val current = Os.getenv("ADSP_LIBRARY_PATH")
            val desired = "$nativeDir;/system/lib/rfsa/adsp;/system/vendor/lib/rfsa/adsp;/dsp"
            if (current.isNullOrEmpty() || !current.contains(nativeDir)) {
                Os.setenv("ADSP_LIBRARY_PATH", desired, true)
                Log.i(TAG, "Configured ADSP_LIBRARY_PATH=$desired")
            }
        }.onFailure { err ->
            Log.w(TAG, "Failed to configure ADSP_LIBRARY_PATH", err)
        }
    }

    private fun ensureSourceModelExtracted(): File {
        val dir = File(appContext.cacheDir, files.sourceDir).apply { mkdirs() }
        val onnxFile = File(dir, files.onnxName)
        extractAssetIfNeeded("${files.assetDir}/${files.onnxName}", onnxFile)
        files.externalWeights?.let { name ->
            extractAssetIfNeeded("${files.assetDir}/$name", File(dir, name))
        }
        return onnxFile
    }

    private fun extractAssetIfNeeded(assetPath: String, target: File) {
        val expectedLength = runCatching {
            appContext.assets.openFd(assetPath).use { it.declaredLength }
        }.getOrDefault(-1L)
        if (target.exists() && expectedLength > 0L && target.length() == expectedLength) {
            return
        }
        val tmp = File(target.parentFile, "${target.name}.tmp")
        appContext.assets.open(assetPath).use { input ->
            FileOutputStream(tmp).use { output ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    output.write(buf, 0, read)
                }
                output.fd.sync()
            }
        }
        if (target.exists()) target.delete()
        check(tmp.renameTo(target)) { "Failed to rename ${tmp.name} -> ${target.name}" }
    }

    private fun cleanupExtractedSourceDataIfEmbedded(ctxFile: File) {
        // An embedded DA3 FP16 HTP context binary is typically ~45-80 MB; once safely saved,
        // delete the 149 MB extracted `.data` copy so we don't duplicate disk usage.
        if (ctxFile.length() >= MIN_EMBEDDED_CTX_BYTES) {
            val name = files.externalWeights ?: return
            val dataFile = File(File(appContext.cacheDir, files.sourceDir), name)
            if (dataFile.exists() && dataFile.delete()) {
                Log.i(TAG, "Removed temporary extracted external weights ($name)")
            }
        }
    }

    private fun cleanupLegacyCaches() {
        for (legacy in LEGACY_CACHE_DIRS) {
            val dir = File(appContext.cacheDir, legacy)
            if (dir.exists()) {
                runCatching { dir.deleteRecursively() }
            }
        }
    }

    private fun fillWarmupGradient(isNchw: Boolean) {
        val dst = inputFloats[0]
        if (isNchw) {
            val plane = pixelCount
            var i = 0
            for (y in 0 until height) {
                val fy = y.toFloat() / height
                for (x in 0 until width) {
                    val fx = x.toFloat() / width
                    dst[i] = fx
                    dst[plane + i] = fy
                    dst[plane * 2 + i] = 0.5f * (fx + fy)
                    i++
                }
            }
        } else {
            var idx = 0
            for (y in 0 until height) {
                val fy = y.toFloat() / height
                for (x in 0 until width) {
                    val fx = x.toFloat() / width
                    dst[idx++] = fx
                    dst[idx++] = fy
                    dst[idx++] = 0.5f * (fx + fy)
                }
            }
        }
    }

    private data class ModelFiles(
        val assetDir: String,
        val onnxName: String,
        val externalWeights: String?,
        val sourceDir: String,
        val contextDir: String,
        val contextName: String,
    )

    companion object {
        private const val TAG = "DepthAnythingEstimator"
        private const val TELEMETRY_PUBLISH_INTERVAL_MS = 2_000L
        const val MODEL_SIZE = DepthPostProcessor.MODEL_SIZE
        private const val DEFAULT_INPUT_NAME = "image"
        private const val MIN_VALID_CTX_BYTES = 1_000_000L
        private const val MIN_EMBEDDED_CTX_BYTES = 15_000_000L
        private val LEGACY_CACHE_DIRS = listOf(
            "ort_dav2_w8a16_src",
            "ort_dav2_w8a16_ctx",
            "qnn_dav2_htp_cache",
            "qnn_dav2_gpu_cache",
            "litert_dav2_gpu_cache",
        )
    }
}
