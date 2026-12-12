package com.qiaokes.fntv.spatial.ui.player.stereo2d3d

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import com.qiaokes.fntv.spatial.domain.model.DepthModel

/**
 * Process-wide holder for the single-thread-confined [DepthAnythingEstimator]
 * and its dedicated Hexagon NPU / Adreno GPU worker thread.
 *
 * Keeping the compiled QNN HTP V81 graph warm across episode switches, movie
 * changes, and 2D <-> 3D toggles eliminates repeated ~9s DSP graph preparation
 * so every toggle after the first enters real-time 3D instantaneously.
 */
internal object SharedDepthEngine {
    private val lock = Any()
    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null
    private var prepThread: HandlerThread? = null
    private var prepHandler: Handler? = null
    private var estimator: DepthAnythingEstimator? = null

    fun handler(): Handler {
        ensureStarted()
        return workerHandler!!
    }

    /**
     * Dedicated parallel CPU prep thread so RGBA8 -> NCHW FP32 input conversion for
     * frame N+1 overlaps completely with Hexagon HTP execution of frame N (zero
     * serialized pre-processing bubble between consecutive NPU frames).
     */
    fun prepHandler(): Handler {
        ensureStarted()
        return prepHandler!!
    }

    fun estimator(context: Context, model: DepthModel): DepthAnythingEstimator = synchronized(lock) {
        val previous = estimator
        if (previous != null && previous.model == model) return previous

        // The player releases the outgoing renderer before switching models.
        // Close its session after any queued inference on the same worker.
        if (previous != null) handler().post { previous.close() }
        DepthAnythingEstimator(context.applicationContext, model).also { estimator = it }
    }

    private fun ensureStarted() {
        synchronized(lock) {
            if (workerHandler == null) {
                // Use MORE_FAVORABLE (-1) instead of BACKGROUND (+10) so Android does not
                // confine ORT's FastRPC submission and FP32<->FP16 cast glue to throttled
                // background cgroups, while staying well below RT / 6DoF SLAM threads.
                val thread = HandlerThread(
                    "fntv-2d3d-ai",
                    Process.THREAD_PRIORITY_MORE_FAVORABLE,
                ).apply { start() }
                workerThread = thread
                workerHandler = Handler(thread.looper)
            }
            if (prepHandler == null) {
                val thread = HandlerThread(
                    "fntv-2d3d-prep",
                    Process.THREAD_PRIORITY_MORE_FAVORABLE,
                ).apply { start() }
                prepThread = thread
                prepHandler = Handler(thread.looper)
            }
        }
    }
}
