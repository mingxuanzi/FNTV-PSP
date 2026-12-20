package com.qiaokes.fntv.spatial.ui.player

import com.qiaokes.fntv.spatial.domain.model.SuperResolutionMode
import com.qiaokes.fntv.spatial.domain.model.VideoTrack

/**
 * fnOS labels 1440p as 2K. Compare the whole encoded frame before any stereo
 * split, rotation, downmix or upscaling. A smaller transcode (including the
 * Dolby Vision compatibility path) cannot make a UHD original eligible again.
 */
internal enum class CinemaResolution {
    UNKNOWN, UP_TO_2K, ABOVE_2K;

    fun effectiveMode(requested: SuperResolutionMode): SuperResolutionMode =
        if (this == UP_TO_2K) requested else SuperResolutionMode.OFF

    companion object {
        // Some fnOS responses use a bare scan-line count ("2160") or UHD HDR.
        private val ultraHd = Regex("""\b(?:uhd(?:-?[12])?|ultra[ -]?hd)\b|(?<!\d)(?:2160|4320)(?!\d)""")
        private val dimensions = Regex("""(\d{3,5})\s*[x×]\s*(\d{3,5})""")
        private val quality = Regex("""(\d+(?:\.\d+)?)\s*([kp])""")

        fun exceeds2K(width: Int, height: Int): Boolean =
            maxOf(width, height) > 2560 || minOf(width, height) > 1440

        fun resolve(source: VideoTrack?, width: Int, height: Int): CinemaResolution {
            if (exceeds2K(width, height)) return ABOVE_2K
            if (source != null) {
                if (exceeds2K(source.width, source.height)) return ABOVE_2K
                if (source.width > 0 && source.height > 0) return UP_TO_2K
                // Some NAS entries only have a quality label until the decoder reports a size.
                if (aboveLimitLabel(source.resolutionType)) return ABOVE_2K
            }
            return if (width > 0 && height > 0) UP_TO_2K else UNKNOWN
        }

        private fun aboveLimitLabel(value: String): Boolean {
            val label = value.trim().lowercase()
            if (label.isEmpty()) return false
            dimensions.find(label)?.destructured?.let { (w, h) -> return exceeds2K(w.toInt(), h.toInt()) }
            if (ultraHd.containsMatchIn(label)) return true
            val (number, unit) = quality.find(label)?.destructured ?: return false
            return number.toFloat() > if (unit == "k") 2f else 1440f
        }
    }
}

internal val PlayerUiState.cinemaResolution: CinemaResolution
    get() = CinemaResolution.resolve(plan?.videoTracks?.getOrNull(plan.sourceIndex), videoWidth, videoHeight)

internal val PlayerUiState.superResolutionAvailable: Boolean
    get() = cinemaResolution == CinemaResolution.UP_TO_2K

