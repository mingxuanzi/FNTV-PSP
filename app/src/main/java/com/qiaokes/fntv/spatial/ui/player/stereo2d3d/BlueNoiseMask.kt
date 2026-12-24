package com.qiaokes.fntv.spatial.ui.player.stereo2d3d

import android.util.Base64

/**
 * 64x64 8-bit blue-noise mask (high-pass spectrum) for temporal TPDF dithering.
 * The output shader scales this mask to one code step of the negotiated color buffer.
 */
internal object BlueNoiseMask {
    const val SIZE = 64
    private const val ENCODED =
        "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"

    val bytes: ByteArray by lazy {
        Base64.decode(ENCODED, Base64.DEFAULT).also {
            require(it.size == SIZE * SIZE) { "Invalid blue noise mask size: " }
        }
    }
}
