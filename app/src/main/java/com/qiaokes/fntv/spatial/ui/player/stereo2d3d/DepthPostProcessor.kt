package com.qiaokes.fntv.spatial.ui.player.stereo2d3d

import java.nio.FloatBuffer
import java.util.Arrays
import kotlin.math.abs

/**
 * Per-frame normalization computed from strided samples. A zero zFloor denotes
 * a model that already outputs disparity. For positive depth the floor is
 * strictly positive and bounds the reciprocal in the D0 shader.
 */
internal data class GpuDepthFrameParams(
    val zFloor: Float = 1e-3f,
    val emaLow: Float = 0f,
    val invEffectiveSpan: Float = 1f,
    val isSceneCut: Boolean = true,
    val valid: Boolean = false,
)

/**
 * Pure-Kotlin, zero-allocation numerical processor for monocular depth maps
 * produced by ZipDepth (disparity) or DA3 Small (positive relative depth).
 *
 * Responsibilities:
 * 1. Fast RGBA8888 -> RGB float32 [0, 1] conversion using a precomputed LUT.
 * 2. Physically accurate reciprocal depth-to-disparity conversion (`1 / max(z, zFloor)`)
 *    for Depth Anything 3's positive relative depth output (`larger = farther`), so
 *    foreground separation and stereo parallax follow true binocular optics.
 * 3. Robust p3..p97 percentile range estimation so a single outlier pixel never
 *    collapses the stereo depth dynamic range.
 * 4. Scene-cut detection + exponential moving average (EMA) range stabilization
 *    to eliminate distracting 3D "depth breathing / pumping" between frames.
 * 5. Motion-adaptive per-pixel temporal smoothing (CPU fallback + GPU-parameter
 *    fast path that moves the dense pixel sweep off CPU completely).
 */
internal class DepthPostProcessor(
    val width: Int = MODEL_SIZE,
    val height: Int = MODEL_SIZE,
    private val outputsDisparity: Boolean = false,
) {
    private val pixelCount = width * height
    private val sampleScratch = FloatArray(MAX_SAMPLES)
    private val stridedDisp = FloatArray(MAX_SAMPLES)
    private val stridedValid = BooleanArray(MAX_SAMPLES)
    private val prevStridedNorm = FloatArray(MAX_SAMPLES)
    private val smoothed = FloatArray(pixelCount)
    private var hasPrevious = false
    private var hasPreviousGpu = false
    private var emaLow = 0f
    private var emaHigh = 1f

    fun reset() {
        hasPrevious = false
        hasPreviousGpu = false
        emaLow = 0f
        emaHigh = 1f
        prevStridedNorm.fill(0.5f)
        smoothed.fill(0.5f)
    }

    /**
     * Converts tightly packed RGBA8888 bytes (`width * height * 4`) into
     * tightly packed RGB float32 values in `[0.0, 1.0]` (`width * height * 3`).
     * The GPU downsample FBO already outputs top-down orientation, so this copy
     * is strictly sequential and cache-friendly.
     */
    fun rgbaBytesToRgbFloats(rgba: ByteArray, dstRgb: FloatArray) {
        val lut = U8_TO_F32
        val count = pixelCount
        var src = 0
        var dst = 0
        for (i in 0 until count) {
            dstRgb[dst] = lut[rgba[src].toInt() and 0xFF]
            dstRgb[dst + 1] = lut[rgba[src + 1].toInt() and 0xFF]
            dstRgb[dst + 2] = lut[rgba[src + 2].toInt() and 0xFF]
            src += 4
            dst += 3
        }
    }

    /**
     * Converts tightly packed RGBA8888 bytes (`width * height * 4`) into
     * planar NCHW RGB float32 values in `[0.0, 1.0]` (`3 * width * height`:
     * `R[0..N-1], G[0..N-1], B[0..N-1]`) for ONNX Runtime `[1, 3, H, W]` models.
     */
    fun rgbaBytesToRgbNchwFloats(rgba: ByteArray, dstNchw: FloatArray) {
        val lut = U8_TO_F32
        val count = pixelCount
        val gOffset = count
        val bOffset = count * 2
        var src = 0
        var i = 0
        val limit4 = count and 3.inv()
        while (i < limit4) {
            dstNchw[i] = lut[rgba[src].toInt() and 0xFF]
            dstNchw[gOffset + i] = lut[rgba[src + 1].toInt() and 0xFF]
            dstNchw[bOffset + i] = lut[rgba[src + 2].toInt() and 0xFF]
            dstNchw[i + 1] = lut[rgba[src + 4].toInt() and 0xFF]
            dstNchw[gOffset + i + 1] = lut[rgba[src + 5].toInt() and 0xFF]
            dstNchw[bOffset + i + 1] = lut[rgba[src + 6].toInt() and 0xFF]
            dstNchw[i + 2] = lut[rgba[src + 8].toInt() and 0xFF]
            dstNchw[gOffset + i + 2] = lut[rgba[src + 9].toInt() and 0xFF]
            dstNchw[bOffset + i + 2] = lut[rgba[src + 10].toInt() and 0xFF]
            dstNchw[i + 3] = lut[rgba[src + 12].toInt() and 0xFF]
            dstNchw[gOffset + i + 3] = lut[rgba[src + 13].toInt() and 0xFF]
            dstNchw[bOffset + i + 3] = lut[rgba[src + 14].toInt() and 0xFF]
            src += 16
            i += 4
        }
        while (i < count) {
            dstNchw[i] = lut[rgba[src].toInt() and 0xFF]
            dstNchw[gOffset + i] = lut[rgba[src + 1].toInt() and 0xFF]
            dstNchw[bOffset + i] = lut[rgba[src + 2].toInt() and 0xFF]
            src += 4
            i++
        }
    }

    /** Use the same samples for range estimation and scene-cut detection. */
    fun analyzeRawDepthForGpu(rawDepthBuffer: FloatBuffer): GpuDepthFrameParams {
        val count = pixelCount
        val stride = (count / MAX_SAMPLES).coerceAtLeast(1)
        var validZCount = 0
        var slotCount = 0
        var idx = 0
        while (idx < count && slotCount < MAX_SAMPLES) {
            val z = rawDepthBuffer.get(idx)
            if ((z > 0f || (outputsDisparity && z == 0f)) && z < 1e30f) {
                sampleScratch[validZCount++] = z
                stridedDisp[slotCount] = z
                stridedValid[slotCount] = true
            } else {
                stridedValid[slotCount] = false
            }
            slotCount++
            idx += stride
        }
        if (validZCount < 4) {
            return GpuDepthFrameParams(valid = false)
        }

        // ZipDepth emits relative disparity directly, including zero for far pixels.
        // Taking another reciprocal would swap foreground and background.
        val dispCount = validZCount
        var zFloor = 0f
        if (!outputsDisparity) {
            Arrays.sort(sampleScratch, 0, validZCount)
            val nearIdx = (validZCount * 0.02f).toInt()
            zFloor = (sampleScratch[nearIdx] * 0.5f).coerceAtLeast(MIN_DEPTH_FLOOR)
            var sample = 0
            for (s in 0 until slotCount) {
                if (!stridedValid[s]) continue
                val d = 1f / stridedDisp[s].coerceAtLeast(zFloor)
                stridedDisp[s] = d
                sampleScratch[sample++] = d
            }
        }

        Arrays.sort(sampleScratch, 0, dispCount)
        val lowIndex = (dispCount * 0.03f).toInt().coerceIn(0, dispCount - 1)
        val highIndex = (dispCount * 0.97f).toInt().coerceIn(lowIndex, dispCount - 1)
        val frameLow = sampleScratch[lowIndex]
        val frameHigh = sampleScratch[highIndex]
        val frameSpan = frameHigh - frameLow
        if (frameSpan < MIN_RANGE_EPS) {
            return GpuDepthFrameParams(valid = false)
        }

        var isSceneCut = !hasPreviousGpu
        if (hasPreviousGpu) {
            val invFrameSpan = 1f / frameSpan
            var diffSum = 0f
            var diffCount = 0
            for (s in 0 until slotCount) {
                if (stridedValid[s]) {
                    var x = (stridedDisp[s] - frameLow) * invFrameSpan
                    if (x < 0f) x = 0f else if (x > 1f) x = 1f
                    val norm = x * 0.78f + (x * x * (3f - 2f * x)) * 0.22f
                    diffSum += abs(norm - prevStridedNorm[s])
                    diffCount++
                }
            }
            val mad = if (diffCount > 0) diffSum / diffCount else 0f
            if (mad > SCENE_CUT_MAD_THRESHOLD) {
                isSceneCut = true
            }
        }

        if (isSceneCut) {
            emaLow = frameLow
            emaHigh = frameHigh
        } else {
            val prevSpan = (emaHigh - emaLow).coerceAtLeast(MIN_RANGE_EPS)
            val rangeDeadband = prevSpan * RANGE_DEADBAND_RATIO
            if (abs(frameLow - emaLow) > rangeDeadband) {
                emaLow += RANGE_EMA_ALPHA * (frameLow - emaLow)
            }
            if (abs(frameHigh - emaHigh) > rangeDeadband) {
                emaHigh += RANGE_EMA_ALPHA * (frameHigh - emaHigh)
            }
        }
        val effectiveSpan = (emaHigh - emaLow).coerceAtLeast(MIN_RANGE_EPS)
        val invEffectiveSpan = 1f / effectiveSpan

        val invTemporalSpan = 1f / (TEMPORAL_HI_DELTA - TEMPORAL_LO_DELTA)
        val alphaSpan = MAX_TEMPORAL_ALPHA - MIN_TEMPORAL_ALPHA
        for (s in 0 until slotCount) {
            if (!stridedValid[s]) {
                if (isSceneCut) prevStridedNorm[s] = 0.5f
                continue
            }
            var x = (stridedDisp[s] - emaLow) * invEffectiveSpan
            if (x < 0f) x = 0f else if (x > 1f) x = 1f
            val cur = x * 0.78f + (x * x * (3f - 2f * x)) * 0.22f
            if (isSceneCut) {
                prevStridedNorm[s] = cur
            } else {
                val prev = prevStridedNorm[s]
                val diff = cur - prev
                val delta = if (diff < 0f) -diff else diff
                var t = (delta - TEMPORAL_LO_DELTA) * invTemporalSpan
                if (t < 0f) t = 0f else if (t > 1f) t = 1f
                val alpha = MIN_TEMPORAL_ALPHA + alphaSpan * (t * t * (3f - 2f * t))
                prevStridedNorm[s] = prev + alpha * diff
            }
        }
        hasPreviousGpu = true

        return GpuDepthFrameParams(
            zFloor = zFloor,
            emaLow = emaLow,
            invEffectiveSpan = invEffectiveSpan,
            isSceneCut = isSceneCut,
            valid = true,
        )
    }

    /**
     * Apply model-specific conversion before temporal stabilization.
     */
    fun stabilizeDepth(rawDepth: FloatArray, dstNormalized: FloatArray): Boolean {
        if (!outputsDisparity) depthToDisparityInPlace(rawDepth)
        return stabilize(rawDepth, dstNormalized)
    }

    /**
     * Converts Depth Anything 3 positive relative depth (`larger = farther`) in-place
     * into physically proportional binocular disparity (`1 / z`, `larger = closer`).
     *
     * Uses a robust p2 near-depth floor (`max(zP02 * 0.5, 1e-3)`) so near-zero glitches
     * never explode dynamic range while distant background/sky compresses naturally.
     */
    fun depthToDisparityInPlace(depthInOut: FloatArray) {
        val count = pixelCount
        val stride = (count / MAX_SAMPLES).coerceAtLeast(1)
        var sampleCount = 0
        var i = 0
        while (i < count && sampleCount < MAX_SAMPLES) {
            val z = depthInOut[i]
            if (z > 0f && z < 1e30f) {
                sampleScratch[sampleCount++] = z
            }
            i += stride
        }
        val zFloor = if (sampleCount >= 4) {
            Arrays.sort(sampleScratch, 0, sampleCount)
            val nearIdx = (sampleCount * 0.02f).toInt().coerceIn(0, sampleCount - 1)
            (sampleScratch[nearIdx] * 0.5f).coerceAtLeast(MIN_DEPTH_FLOOR)
        } else {
            MIN_DEPTH_FLOOR
        }
        val maxDisp = 1f / zFloor
        for (p in 0 until count) {
            val z = depthInOut[p]
            depthInOut[p] = if (z > -1e30f && z < 1e30f) {
                if (z <= zFloor) maxDisp else 1f / z
            } else {
                Float.NaN
            }
        }
    }

    /**
     * Normalizes raw relative disparity (`larger = closer to viewer`) into
     * temporally stabilized `[0.0, 1.0]` disparity written to [dstNormalized].
     *
     * Returns true when a hard scene cut was detected (useful for diagnostics).
     */
    fun stabilize(rawDisparity: FloatArray, dstNormalized: FloatArray): Boolean {
        val count = pixelCount
        val stride = (count / MAX_SAMPLES).coerceAtLeast(1)
        var sampleCount = 0
        var i = 0
        while (i < count && sampleCount < MAX_SAMPLES) {
            val v = rawDisparity[i]
            if (v.isFinite()) {
                sampleScratch[sampleCount++] = v
            }
            i += stride
        }

        if (sampleCount < 4) {
            dstNormalized.fill(0.5f)
            return false
        }

        // Exact p3..p97 over <=2048 strided samples (~0.08 ms, zero allocations,
        // 100% immune to extreme outlier spikes and foreground sparkles).
        Arrays.sort(sampleScratch, 0, sampleCount)
        val lowIndex = (sampleCount * 0.03f).toInt().coerceIn(0, sampleCount - 1)
        val highIndex = (sampleCount * 0.97f).toInt().coerceIn(lowIndex, sampleCount - 1)
        val frameLow = sampleScratch[lowIndex]
        val frameHigh = sampleScratch[highIndex]
        if (frameHigh - frameLow < MIN_RANGE_EPS) {
            dstNormalized.fill(0.5f)
            return false
        }
        val frameSpan = frameHigh - frameLow

        // Pass 3: Detect hard scene cut via strided mean absolute disparity shift.
        var isSceneCut = !hasPrevious
        if (hasPrevious) {
            val invFrameSpan = 1f / frameSpan
            var diffSum = 0f
            var diffCount = 0
            var j = 0
            while (j < count) {
                val raw = rawDisparity[j]
                if (raw.isFinite()) {
                    val norm = shapeDisparity(((raw - frameLow) * invFrameSpan).coerceIn(0f, 1f))
                    diffSum += abs(norm - smoothed[j])
                    diffCount++
                }
                j += CUT_CHECK_STRIDE
            }
            val mad = if (diffCount > 0) diffSum / diffCount else 0f
            if (mad > SCENE_CUT_MAD_THRESHOLD) {
                isSceneCut = true
            }
        }

        if (isSceneCut) {
            emaLow = frameLow
            emaHigh = frameHigh
        } else {
            // Range deadband stops background depth breathing when small foreground
            // objects enter or exit frame boundaries.
            val prevSpan = (emaHigh - emaLow).coerceAtLeast(MIN_RANGE_EPS)
            val rangeDeadband = prevSpan * RANGE_DEADBAND_RATIO
            if (abs(frameLow - emaLow) > rangeDeadband) {
                emaLow += RANGE_EMA_ALPHA * (frameLow - emaLow)
            }
            if (abs(frameHigh - emaHigh) > rangeDeadband) {
                emaHigh += RANGE_EMA_ALPHA * (frameHigh - emaHigh)
            }
        }
        val effectiveSpan = (emaHigh - emaLow).coerceAtLeast(MIN_RANGE_EPS)
        val invEffectiveSpan = 1f / effectiveSpan

        // Pass 4: Normalize + gentle shoulder shaping + deadband motion-adaptive temporal filter.
        // Kept strictly branch-light and free of helper calls inside the 268k-pixel loop so even
        // debug builds run in ~1.5 ms instead of ~27 ms under ART non-inlined dispatch.
        val smoothedArr = smoothed
        val low = emaLow
        if (isSceneCut) {
            for (p in 0 until count) {
                val raw = rawDisparity[p]
                val norm = if (raw > -1e30f && raw < 1e30f) {
                    var x = (raw - low) * invEffectiveSpan
                    if (x < 0f) x = 0f else if (x > 1f) x = 1f
                    x * 0.78f + (x * x * (3f - 2f * x)) * 0.22f
                } else {
                    0.5f
                }
                smoothedArr[p] = norm
                dstNormalized[p] = norm
            }
            hasPrevious = true
        } else {
            val invTemporalSpan = 1f / (TEMPORAL_HI_DELTA - TEMPORAL_LO_DELTA)
            val alphaSpan = MAX_TEMPORAL_ALPHA - MIN_TEMPORAL_ALPHA
            for (p in 0 until count) {
                val raw = rawDisparity[p]
                val prev = smoothedArr[p]
                val cur = if (raw > -1e30f && raw < 1e30f) {
                    var x = (raw - low) * invEffectiveSpan
                    if (x < 0f) x = 0f else if (x > 1f) x = 1f
                    x * 0.78f + (x * x * (3f - 2f * x)) * 0.22f
                } else {
                    prev
                }
                val diff = cur - prev
                val delta = if (diff < 0f) -diff else diff
                // C1-smooth continuous temporal alpha: keeps static walls/faces locked
                // (zero micro-shimmer) while eliminating discontinuous moving-edge contour
                // tears that caused row-to-row horizontal tooth jitter on live-action video.
                var t = (delta - TEMPORAL_LO_DELTA) * invTemporalSpan
                if (t < 0f) t = 0f else if (t > 1f) t = 1f
                val alpha = MIN_TEMPORAL_ALPHA + alphaSpan * (t * t * (3f - 2f * t))
                val next = prev + alpha * diff
                smoothedArr[p] = next
                dstNormalized[p] = next
            }
        }

        return isSceneCut
    }

    /**
     * Gentle cinema shoulder curve that keeps mid-depth separation natural while
     * compressing extreme foreground/background depth gradients that cause vertical
     * architectural bending. Strictly monotonic [0, 1] with f(0)=0, f(0.5)=0.5, f(1)=1.
     */
    private fun shapeDisparity(x: Float): Float {
        val smooth = x * x * (3f - 2f * x)
        return x * 0.78f + smooth * 0.22f
    }

    companion object {
        const val MODEL_SIZE = 518
        private const val MAX_SAMPLES = 2048
        private const val CUT_CHECK_STRIDE = 16
        private const val MIN_RANGE_EPS = 1e-4f
        private const val MIN_DEPTH_FLOOR = 1e-3f
        private const val RANGE_EMA_ALPHA = 0.045f
        private const val RANGE_DEADBAND_RATIO = 0.025f
        private const val SCENE_CUT_MAD_THRESHOLD = 0.22f
        private const val TEMPORAL_LO_DELTA = 0.011f
        private const val TEMPORAL_HI_DELTA = 0.048f
        private const val MIN_TEMPORAL_ALPHA = 0.03f
        private const val MAX_TEMPORAL_ALPHA = 1.00f

        private val U8_TO_F32 = FloatArray(256) { it / 255f }
    }
}
