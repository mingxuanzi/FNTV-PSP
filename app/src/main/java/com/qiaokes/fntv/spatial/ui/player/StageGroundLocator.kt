package com.qiaokes.fntv.spatial.ui.player

import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.lifecycle.Cancellable
import com.pico.spatial.sense.base.AnchorUpdate
import com.pico.spatial.sense.base.SemanticLabelType
import com.pico.spatial.sense.base.TrackingState
import com.pico.spatial.sense.plane.PlaneAnchor
import com.pico.spatial.sense.plane.PlaneOrientation
import com.pico.spatial.sense.plane.PlaneTrackingManager
import com.pico.spatial.tracking.DataProvider
import com.pico.spatial.tracking.hmd.HMDPose
import com.pico.spatial.tracking.hmd.HMDTrackingData
import com.pico.spatial.tracking.hmd.HMDTrackingProvider
import com.qiaokes.fntv.spatial.domain.model.FloorPlaneCandidate
import com.qiaokes.fntv.spatial.domain.model.HmdPoseSample
import com.qiaokes.fntv.spatial.domain.model.StageAnchorPose
import com.qiaokes.fntv.spatial.domain.model.hasConvergedStageAnchor
import com.qiaokes.fntv.spatial.domain.model.resolveStageAnchor
import com.qiaokes.fntv.spatial.domain.model.selectFloorY
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

const val SPATIAL_DATA_PERMISSION = "com.picovr.permission.SPATIAL_DATA"

private const val TAG = "FntvGroundAnchor"
private const val POLL_INTERVAL_MS = 30L
private const val MIN_COLLECT_AFTER_FIRST_MS = 180L
private const val PLANE_LOAD_TIMEOUT_MS = 250L
private const val EARLY_PLANE_LOAD_TIMEOUT_MS = 100L

internal data class GroundAnchorResult(
    val pose: StageAnchorPose,
    val sampleCount: Int,
    val floorSource: String,
    val elapsedMs: Long,
)

/**
 * Samples a one-shot settled HMD pose in SpatialView space and optionally refines
 * the ground plane `Y` using `PlaneTrackingManager` when `SPATIAL_DATA` is granted.
 *
 * Strictly tears down both tracking providers on completion, timeout, or cancellation.
 */
internal suspend fun sampleStageGroundAnchor(
    context: Context,
    stageOriginEntity: Entity?,
    settleWindowMs: Long,
    maxWaitMs: Long,
    allowEarlyConverge: Boolean = false,
    onPreviewEstimate: (StageAnchorPose) -> Unit = {},
): GroundAnchorResult? = withContext(Dispatchers.Main.immediate) {
    val startMs = SystemClock.elapsedRealtime()
    val hmdProvider = runCatching { HMDTrackingProvider() }
        .onFailure { Log.w(TAG, "HMDTrackingProvider unavailable", it) }
        .getOrNull() ?: return@withContext null

    coroutineScope {
        val latestPoseChannel = Channel<HMDPose>(capacity = Channel.CONFLATED)
        val hmdListener = DataProvider.DataListener<HMDTrackingData> { data ->
            // Callback runs off the main thread; never touch ECS entities here.
            latestPoseChannel.trySend(data.hmdPose)
        }

        val observedPlanes = ConcurrentHashMap<UUID, PlaneAnchor>()
        var planeSubscription: Cancellable? = null
        var planeStarted = false
        var planeLoadJob: Deferred<Array<PlaneAnchor>>? = null
        val planeLoadTimeoutMs = if (allowEarlyConverge) EARLY_PLANE_LOAD_TIMEOUT_MS else PLANE_LOAD_TIMEOUT_MS

    val samples = mutableListOf<HmdPoseSample>()
    var firstValidAtMs: Long? = null
    var previewEmitted = false
    var lastRawPose: HMDPose? = null
    var skippedZeroPoses = 0

    fun isUninitializedPose(rawPose: HMDPose): Boolean {
        val p = rawPose.position
        return !p.x.isFinite() || !p.y.isFinite() || !p.z.isFinite() ||
            (abs(p.x) < 1e-4f && abs(p.y) < 1e-4f && abs(p.z) < 1e-4f)
    }

    fun convertToSample(rawPose: HMDPose, elapsedMs: Long): HmdPoseSample {
        val pos = if (stageOriginEntity != null) {
            runCatching { stageOriginEntity.convertPositionFrom(rawPose.position, null) }
                .getOrDefault(rawPose.position)
        } else {
            rawPose.position
        }
        val rot = if (stageOriginEntity != null) {
            runCatching { stageOriginEntity.convertRotationFrom(rawPose.rotation, null) }
                .getOrDefault(rawPose.rotation)
        } else {
            rawPose.rotation
        }
        return HmdPoseSample(
            x = pos.x,
            y = pos.y,
            z = pos.z,
            qx = rot.x,
            qy = rot.y,
            qz = rot.z,
            qw = rot.w,
            elapsedMs = elapsedMs,
        )
    }

    fun recordSample(rawPose: HMDPose, nowMs: Long) {
        // Filter the SDK's initial HMDPose(Vector3.ZERO, Quat.identity()) BEFORE
        // convertPositionFrom, because a SpatialView origin offset turns (0,0,0)
        // into a non-zero coordinate and would otherwise bypass sentinel rejection.
        if (isUninitializedPose(rawPose)) {
            skippedZeroPoses++
            return
        }
        lastRawPose = rawPose
        val sample = convertToSample(rawPose, nowMs - startMs)
        samples += sample
        val preview = resolveStageAnchor(samples)
        if (preview != null) {
            if (firstValidAtMs == null) firstValidAtMs = nowMs
            if (!previewEmitted) {
                previewEmitted = true
                onPreviewEstimate(preview)
            }
        }
    }

    try {
        hmdProvider.addListener(hmdListener)
        val startResult = runCatching { hmdProvider.start() }
            .onFailure { Log.w(TAG, "HMDTrackingProvider.start failed", it) }
            .getOrNull()
        Log.d(
            TAG,
            "HMD sampling started result=$startResult support=${runCatching { hmdProvider.supportState }.getOrNull()} " +
                "state=${runCatching { hmdProvider.state }.getOrNull()} window=${settleWindowMs}ms/${maxWaitMs}ms",
        )

        val hasSpatialPermission = ContextCompat.checkSelfPermission(
            context,
            SPATIAL_DATA_PERMISSION,
        ) == PackageManager.PERMISSION_GRANTED
        if (hasSpatialPermission) {
            runCatching {
                planeSubscription = PlaneTrackingManager.subscribeAnchorUpdate { update ->
                    when (update.event) {
                        AnchorUpdate.Event.ADDED,
                        AnchorUpdate.Event.UPDATED,
                        AnchorUpdate.Event.LOADED,
                        -> observedPlanes[update.anchor.anchorUUID] = update.anchor
                        AnchorUpdate.Event.REMOVED -> observedPlanes.remove(update.anchor.anchorUUID)
                        else -> Unit
                    }
                }
                PlaneTrackingManager.start()
                planeStarted = true
            }.onFailure { err ->
                if (err is CancellationException) throw err
                Log.w(TAG, "PlaneTrackingManager unavailable; falling back to Stage Y=0", err)
            }
        }

        // Seed with latestData if already populated before the first listener tick.
        runCatching { hmdProvider.latestData.hmdPose }.getOrNull()?.let { seed ->
            recordSample(seed, SystemClock.elapsedRealtime())
        }

        while (true) {
            val nowMs = SystemClock.elapsedRealtime()
            val drained = latestPoseChannel.tryReceive().getOrNull()
            if (drained != null) {
                recordSample(drained, nowMs)
            } else {
                // Also sample latestData periodically in case the provider pushes only on deltas.
                runCatching { hmdProvider.latestData.hmdPose }.getOrNull()?.let { latest ->
                    recordSample(latest, nowMs)
                }
            }

            if (planeStarted &&
                planeLoadJob == null &&
                runCatching { PlaneTrackingManager.state }.getOrNull() == TrackingState.RUNNING
            ) {
                planeLoadJob = async(Dispatchers.IO) {
                    runCatching { PlaneTrackingManager.loadAllAnchors() }.getOrDefault(emptyArray())
                }
            }

            val elapsed = nowMs - startMs
            val firstValid = firstValidAtMs
            val convergedEarly = allowEarlyConverge && hasConvergedStageAnchor(samples)
            val done = elapsed >= maxWaitMs ||
                convergedEarly ||
                (firstValid != null && elapsed >= settleWindowMs && (nowMs - firstValid) >= MIN_COLLECT_AFTER_FIRST_MS)
            if (done) break

            delay(POLL_INTERVAL_MS)
        }

        val rough = resolveStageAnchor(samples)
        var detectedFloorY: Float? = null
        var floorSource = "stage-y0"

        if (rough != null && planeStarted) {
            val activePlaneJob = planeLoadJob ?: if (
                runCatching { PlaneTrackingManager.state }.getOrNull() == TrackingState.RUNNING
            ) {
                async(Dispatchers.IO) {
                    runCatching { PlaneTrackingManager.loadAllAnchors() }.getOrDefault(emptyArray())
                }.also { planeLoadJob = it }
            } else {
                null
            }
            if (activePlaneJob != null) {
                val snapshot = withTimeoutOrNull(planeLoadTimeoutMs) {
                    activePlaneJob.await()
                }
                if (snapshot == null) {
                    activePlaneJob.cancel()
                }
                for (anchor in snapshot.orEmpty()) {
                    observedPlanes[anchor.anchorUUID] = anchor
                }
                if (observedPlanes.isNotEmpty()) {
                    val candidates = observedPlanes.values.mapNotNull { anchor ->
                        val worldPos = anchor.transform.position
                        val localPos = if (stageOriginEntity != null) {
                            runCatching { stageOriginEntity.convertPositionFrom(worldPos, null) }
                                .getOrDefault(worldPos)
                        } else {
                            worldPos
                        }
                        FloorPlaneCandidate(
                            x = localPos.x,
                            y = localPos.y,
                            z = localPos.z,
                            extentX = anchor.boundingBoxSize.x,
                            extentZ = anchor.boundingBoxSize.y,
                            isFloorSemantic = anchor.semantics == SemanticLabelType.FLOOR,
                            isHorizontalUpward = anchor.planeOrientation == PlaneOrientation.HORIZONTAL_UPWARD,
                        )
                    }
                    detectedFloorY = selectFloorY(rough.anchorX, rough.eyeY, rough.anchorZ, candidates)
                    if (detectedFloorY != null) {
                        floorSource = "plane-floor(${candidates.size})"
                    } else {
                        floorSource = "stage-y0(planes=${candidates.size})"
                    }
                } else {
                    floorSource = "stage-y0(no-planes)"
                }
            } else {
                floorSource = "stage-y0(plane-state=${runCatching { PlaneTrackingManager.state }.getOrNull()})"
            }
        } else if (hasSpatialPermission && planeStarted) {
            floorSource = "stage-y0(plane-state=${runCatching { PlaneTrackingManager.state }.getOrNull()})"
        }

        val settled = resolveStageAnchor(samples, detectedFloorY)
        val elapsedMs = SystemClock.elapsedRealtime() - startMs
        if (settled != null) {
            val raw = lastRawPose?.position
            Log.i(
                TAG,
                String.format(
                    Locale.US,
                    "Stage ground anchor locked: pos=(%.3f, %.3f, %.3f) raw=(%.3f, %.3f, %.3f) yaw=%.1fdeg floorY=%.3f headAboveFloor=%.3f source=%s samples=%d skippedZero=%d elapsed=%dms",
                    settled.anchorX,
                    settled.eyeY,
                    settled.anchorZ,
                    raw?.x ?: 0f,
                    raw?.y ?: 0f,
                    raw?.z ?: 0f,
                    Math.toDegrees(settled.yawRad.toDouble()),
                    settled.floorY,
                    settled.headHeightAboveFloor,
                    floorSource,
                    samples.size,
                    skippedZeroPoses,
                    elapsedMs,
                ),
            )
            GroundAnchorResult(
                pose = settled,
                sampleCount = samples.size,
                floorSource = floorSource,
                elapsedMs = elapsedMs,
            )
        } else {
            Log.w(
                TAG,
                "Stage ground anchor fell back to default: no valid HMD pose (samples=${samples.size}, " +
                    "skippedZero=$skippedZeroPoses, support=${runCatching { hmdProvider.supportState }.getOrNull()}, elapsed=${elapsedMs}ms)",
            )
            null
        }
    } finally {
        planeLoadJob?.cancel()
        runCatching { hmdProvider.removeListener(hmdListener) }
        runCatching { hmdProvider.stop() }
        latestPoseChannel.close()
        runCatching { planeSubscription?.cancel() }
        if (planeStarted) {
            runCatching { PlaneTrackingManager.stop() }
        }
    }
    }
}
