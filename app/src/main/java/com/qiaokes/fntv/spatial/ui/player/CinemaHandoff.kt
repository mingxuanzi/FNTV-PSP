package com.qiaokes.fntv.spatial.ui.player

import android.util.Log
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.pico.spatial.core.ecs.AnchorComponent
import com.pico.spatial.core.ecs.DynamicShadowComponent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.anchor.AnchorTarget
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.BoundingBox
import com.pico.spatial.core.ecs.resource.MeshIndexSizeType
import com.pico.spatial.core.ecs.resource.MeshVertexAttribute
import com.pico.spatial.core.ecs.resource.MeshVertexAttributeType
import com.pico.spatial.core.ecs.resource.RawMesh
import com.pico.spatial.core.ecs.resource.RawMeshDescriptorBuilder
import com.pico.spatial.core.ecs.resource.RawMeshStreamAttribute
import com.pico.spatial.core.ecs.resource.RawMeshStreamLayout
import java.nio.ByteBuffer
import kotlin.math.sin
import kotlin.math.cos
import kotlin.math.PI
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.Vector3
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** One passage through full space. Replacing a source inside it must not repeat the entrance. */
internal class CinemaHandoff {
    var curtain: CinemaCurtain? = null
    var revealed = false
    var showingCinema = false

    // A source change clears the playback plan while the NAS resolves the next
    // item. Keep only an already visible flat cinema, never a stale VR dome.
    fun keepRoomWhileLoading(state: PlayerUiState): Boolean =
        revealed && showingCinema && state.phase == PlayerPhase.LOADING &&
            state.plan == null && state.error == null

    var exiting by mutableStateOf(false)
        private set

    fun requestExit() {
        exiting = true
    }

    companion object {
        const val WINDOW_OUT_MS = 260
        const val ROOM_IN_MS = 620
        const val ROOM_OUT_MS = 340
        const val WINDOW_IN_MS = 420
        const val SWITCH_OUT_MS = 260
        const val SWITCH_IN_MS = 560

        fun canDismissControls(
            state: PlayerUiState, dragging: Boolean, scrubbing: Boolean, sinceWakeMs: Long,
        ): Boolean = !state.locked && state.panel == PlayerPanel.CONTROLS &&
            !dragging && !scrubbing && sinceWakeMs >= 300L

        // The SDK blends in linear light.
        fun opacity(visibility: Float): Float = 1f - lightGain(visibility)

        fun lightGain(visibility: Float): Float {
            val light = visibility.coerceIn(0f, 1f)
            return light * light
        }
    }
}

/**
 * Retries minimizing the host planar window until PICO OS finishes entering Full Space
 * (`SpaceContext.checkSelfFullSpace() == 1`) and `minimizeWindowContainer` returns `true`.
 */
internal suspend fun ensureMainWindowMinimized(
    maxAttempts: Int = 50,
    retryDelayMs: Long = 80L,
    isExiting: () -> Boolean = { false },
    wait: suspend (Long) -> Unit = { delay(it) },
    minimize: () -> Boolean,
): Boolean {
    val attempts = maxAttempts.coerceAtLeast(1)
    for (attempt in 0 until attempts) {
        if (isExiting()) return false
        val minimized = try {
            minimize()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            false
        }
        if (minimized) return true
        if (attempt + 1 < attempts && !isExiting()) {
            wait(retryDelayMs)
        }
    }
    return false
}

/**
 * A camera-relative spherical iris opens from the centre for both eyes at all
 * poses. No camera translation, second movie texture, readback or interaction
 * target. The entire entity is disabled between transitions.
 */
internal class CinemaCurtain private constructor(
    val entity: Entity,
    private val mesh: MeshResource,
    private val material: UnlitMaterial,
    private var visibility: Float,
) {
    private val iris = CinemaIris()
    private var dynamic = true

    // A switch keeps a central aperture for the movie. A full host transition
    // closes all the way. No second camera, scene draw, or film texture.
    fun unfold(value: Float, roomOnly: Boolean) {
        if (value >= 1f) {
            entity.enabled = false
            return
        }
        if (dynamic) {
            dynamic = runCatching {
                mesh.updateRawMeshVertexBuffer(0) { buffer ->
                    iris.positions(buffer, value, roomOnly)
                    true
                }
            }.getOrDefault(false)
        }
        entity.enabled = dynamic || !roomOnly
        val alpha = if (dynamic) {
            val tail = 1f - value * value * value
            if (roomOnly) .89f * tail else tail
        } else CinemaHandoff.opacity(value)
        material.setOpacity(alpha)
    }

    suspend fun fade(reveal: Boolean) {
        try {
            animateCurtain(reveal)
        } catch (cancelled: CancellationException) {
            // A Back press may reverse an in-flight reveal at its current value.
            throw cancelled
        } catch (error: Exception) {
            // A lost anchor or material must never strand the player in black.
            runCatching { entity.enabled = false }
            Log.w("CinemaHandoff", "Interrupted Stage transition", error)
        }
    }

    private suspend fun animateCurtain(reveal: Boolean) {
        val target = if (reveal) 1f else 0f
        if (visibility == target) return
        entity.enabled = true
        val duration = if (reveal) CinemaHandoff.ROOM_IN_MS else CinemaHandoff.ROOM_OUT_MS
        animate(visibility, target, animationSpec = tween(duration, easing = FastOutSlowInEasing)) { value, _ ->
            visibility = value
            unfold(value, roomOnly = false)
        }
        if (reveal) entity.enabled = false
    }

    fun dispose() {
        runCatching { entity.destroy() }
        runCatching { mesh.close() }
        runCatching { material.close() }
    }

    companion object {
        fun create(revealed: Boolean): CinemaCurtain? {
            val entity = Entity()
            var mesh: MeshResource? = null
            var material: UnlitMaterial? = null
            return try {
                entity.enabled = !revealed
                val visibility = if (revealed) 1f else 0f
                mesh = CinemaIris().createMesh()
                material = UnlitMaterial.create(BlendingMode.TRANSPARENT).apply {
                    setCullingMode(MaterialCullingMode.NONE)
                    setApplyToneMapping(false)
                    setDepthTest(false)
                    setDepthWrite(false)
                    setBaseColor(Color4(0f, 0f, 0f, 1f))
                    setOpacity(CinemaHandoff.opacity(visibility))
                }
                entity.components.set(TransformComponent())
                entity.components.set(AnchorComponent(AnchorTarget.createCameraTarget(), AnchorComponent.TrackingMode.CONTINUOUS))
                entity.components.set(ModelComponent(mesh, material))
                entity.components.set(DynamicShadowComponent(false, false, false))
                CinemaCurtain(entity, mesh, material, visibility)
            } catch (error: Exception) {
                runCatching { entity.destroy() }
                runCatching { mesh?.close() }
                runCatching { material?.close() }
                Log.w("CinemaHandoff", "Stage transition unavailable", error)
                null
            }
        }
    }
}

/** A soft rim sweeps outwards in visual angle. Both eyes sit inside the sphere.
 * Only vertex positions change, and only for the duration of the transition. */
internal class CinemaIris {
    private val xs = FloatArray(SIDES) { cos(2.0 * PI * it / SIDES).toFloat() }
    private val ys = FloatArray(SIDES) { sin(2.0 * PI * it / SIDES).toFloat() }

    fun positions(buffer: ByteBuffer, progress: Float, roomOnly: Boolean) {
        val opening = angle(progress, roomOnly)
        val end = (opening + FEATHER).coerceIn(0f, PI.toFloat())
        for (row in 0..ROWS) {
            val polar = if (row <= RIM) {
                (opening + row * FEATHER / RIM).coerceIn(0f, PI.toFloat())
            } else {
                end + (PI.toFloat() - end) * (row - RIM) / (ROWS - RIM)
            }
            val radius = if (row == ROWS) 0f else DISTANCE * sin(polar)
            val depth = -DISTANCE * cos(polar)
            for (side in 0 until SIDES) {
                buffer.putFloat(radius * xs[side]).putFloat(radius * ys[side]).putFloat(depth)
            }
        }
    }

    fun createMesh(): MeshResource {
        val count = ROWS * SIDES * 6
        val descriptor = RawMeshDescriptorBuilder().use { builder ->
            builder.streamLayout(RawMeshStreamLayout(0, 0, 12))
                .streamLayout(RawMeshStreamLayout(1, 0, 4))
                .streamAttribute(RawMeshStreamAttribute(
                    MeshVertexAttribute.POSITION, MeshVertexAttributeType.FLOAT3, false, 0, 0,
                ))
                .streamAttribute(RawMeshStreamAttribute(
                    MeshVertexAttribute.COLOR, MeshVertexAttributeType.UBYTE4, true, 0, 1,
                ))
                .indexType(MeshIndexSizeType.UNSIGNED_SHORT)
                .vertexCount(SIDES * (ROWS + 1)).indexCount(count).isDynamic(true)
                .boundingBox(BoundingBox(Vector3(0f, 0f, 0f), Vector3(DISTANCE, DISTANCE, DISTANCE)))
                .addSubMesh(0, count, 0, "cinema_iris").build()
        }
        descriptor.use { RawMesh.create(it) }.use { raw ->
            raw.populateVertexBuffer(0) { buffer ->
                positions(buffer, 0f, false)
                true
            }
            raw.populateVertexBuffer(1) { colors ->
                for (row in 0..ROWS) {
                    val t = (row.toFloat() / RIM).coerceAtMost(1f)
                    val alpha = (255f * t * t * (3f - 2f * t)).toInt().toByte()
                    repeat(SIDES) { colors.put(0).put(0).put(0).put(alpha) }
                }
                true
            }
            raw.populateIndicesBuffer { indices ->
                for (r in 0 until ROWS) for (k in 0 until SIDES) {
                    val a = r * SIDES + k
                    val b = r * SIDES + (k + 1) % SIDES
                    indices.putShort(a.toShort()).putShort(b.toShort()).putShort((a + SIDES).toShort())
                    indices.putShort(b.toShort()).putShort((b + SIDES).toShort()).putShort((a + SIDES).toShort())
                }
                true
            }
            return MeshResource.createWithRawMesh(raw, "FntvCinemaIris")
        }
    }

    companion object {
        private const val SIDES = 56
        private const val ROWS = 24
        private const val RIM = 8
        private const val FEATHER = .48f
        private const val DISTANCE = 3.5f

        fun angle(progress: Float, roomOnly: Boolean): Float {
            val start = if (roomOnly) .35f else -FEATHER
            return start + (1.77f - start) * progress.coerceIn(0f, 1f)
        }
    }
}

