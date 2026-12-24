package com.qiaokes.fntv.spatial.platform

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.util.Log
import java.util.concurrent.ConcurrentHashMap

/**
 * Queries Android's hardware [MediaCodecList] once per MIME type so playback
 * policy bases Direct Play vs NAS transcode on actual device silicon (e.g.,
 * Qualcomm SM8850P 8192x4320 HEVC/AVC/AV1 10-bit hardware decoding) rather
 * than conservative hardcoded resolution caps.
 */
object DeviceCodecCapabilities {
    private const val TAG = "DeviceCodecs"

    internal data class HardwareDecoderLimits(
        val mimeType: String,
        val codecName: String,
        val maxWidth: Int,
        val maxHeight: Int,
        val capabilities: MediaCodecInfo.VideoCapabilities?,
    )

    private val cache = ConcurrentHashMap<String, HardwareDecoderLimits?>()

    @Volatile
    private var initialized = false

    internal const val MAX_SOFTWARE_VP9_PIXELS = 6144L * 3072L

    @Volatile
    internal var testOverride: ((codecName: String, width: Int, height: Int) -> Boolean)? = null

    @Volatile
    internal var softwareVp9AvailableOverride: (() -> Boolean)? = null

    fun supportsSoftwareDirectDecode(
        codecName: String,
        width: Int,
        height: Int,
        bitDepth: Int,
        hdrSource: Boolean,
        profile: String = "",
    ): Boolean {
        val mime = normalizeMimeType(codecName) ?: return false
        if (mime != "video/x-vnd.on2.vp9" && mime != "video/x-vnd.on2.vp8") return false
        if (hdrSource) return false
        if (bitDepth > 8) return false
        val p = profile.trim().lowercase()
        if (p.contains("profile 2") || p.contains("profile 3") ||
            p == "2" || p == "3" || p.contains("10") || p.contains("12")
        ) {
            return false
        }
        if (width <= 0 || height <= 0 || width.toLong() * height.toLong() > MAX_SOFTWARE_VP9_PIXELS) {
            return false
        }
        return softwareVp9AvailableOverride?.invoke()
            ?: runCatching {
                io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegLibrary.supportsFormat(mime)
            }.getOrDefault(false)
    }

    fun normalizeMimeType(codecName: String): String? {
        val c = codecName.trim().lowercase()
        return when {
            c.isEmpty() -> null
            c.contains("hevc") || c.contains("h265") || c.contains("h.265") ||
                c.contains("hev1") || c.contains("hvc1") -> "video/hevc"
            c.contains("h264") || c.contains("h.264") || c.contains("avc") -> "video/avc"
            c.contains("av1") || c.contains("av01") -> "video/av01"
            c.contains("vp9") || c.contains("vp09") -> "video/x-vnd.on2.vp9"
            c.contains("vp8") -> "video/x-vnd.on2.vp8"
            c.contains("dolby") || c.contains("dvhe") || c.contains("dvh1") -> "video/dolby-vision"
            c.contains("mpeg4") || c.contains("mp4v") -> "video/mp4v-es"
            c.contains("mpeg2") -> "video/mpeg2"
            else -> null
        }
    }

    /**
     * Returns true when a hardware-accelerated decoder on this device supports
     * decoding [codecName] at [width]x[height]. Unknown codecs or missing
     * dimensions return true so Direct Play is attempted before transcoding.
     */
    fun supportsHardwareDecode(codecName: String, width: Int, height: Int): Boolean {
        testOverride?.let { return it(codecName, width, height) }
        if (width <= 0 || height <= 0) return true
        val mime = normalizeMimeType(codecName) ?: return true
        ensureInitialized()
        val limits = cache[mime] ?: return width <= 4096 && height <= 2176
        val caps = limits.capabilities
        if (caps != null) {
            return runCatching { caps.isSizeSupported(width, height) }
                .getOrElse { width <= limits.maxWidth && height <= limits.maxHeight }
        }
        return width <= limits.maxWidth && height <= limits.maxHeight
    }

    fun supportsHardwareDolbyVision(): Boolean {
        ensureInitialized()
        return cache["video/dolby-vision"] != null
    }

    fun maxHardwareResolution(codecName: String): Pair<Int, Int>? {
        val mime = normalizeMimeType(codecName) ?: return null
        ensureInitialized()
        val limits = cache[mime] ?: return null
        return limits.maxWidth to limits.maxHeight
    }

    private fun ensureInitialized() {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            runCatching {
                val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                for (info in infos) {
                    if (info.isEncoder) continue
                    if (!info.isHardwareAccelerated) continue
                    // Skip secure-only DRM decoders when probing general playback limits.
                    if (info.name.endsWith(".secure", ignoreCase = true)) continue
                    for (type in info.supportedTypes) {
                        val mime = type.lowercase()
                        if (!mime.startsWith("video/")) continue
                        val caps = runCatching { info.getCapabilitiesForType(type)?.videoCapabilities }
                            .getOrNull() ?: continue
                        val maxW = caps.supportedWidths?.upper ?: 0
                        val maxH = caps.supportedHeights?.upper ?: 0
                        val existing = cache[mime]
                        val better = existing == null ||
                            (maxW.toLong() * maxH.toLong() > existing.maxWidth.toLong() * existing.maxHeight.toLong())
                        if (better) {
                            cache[mime] = HardwareDecoderLimits(
                                mimeType = mime,
                                codecName = info.name,
                                maxWidth = maxW,
                                maxHeight = maxH,
                                capabilities = caps,
                            )
                        }
                    }
                }
                cache.forEach { (mime, lim) ->
                    if (lim != null) {
                        Log.i(TAG, "HW decoder $mime -> ${lim.codecName} max=${lim.maxWidth}x${lim.maxHeight}")
                    }
                }
            }.onFailure { error ->
                // Expected in pure JVM unit tests where MediaCodecList is unmocked.
                Log.d(TAG, "MediaCodecList unavailable (${error.javaClass.simpleName}); using fallback limits")
            }
            initialized = true
        }
    }
}
