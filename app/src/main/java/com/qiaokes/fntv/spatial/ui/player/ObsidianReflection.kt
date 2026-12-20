package com.qiaokes.fntv.spatial.ui.player

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.pico.spatial.core.ecs.BoundingBox
import com.pico.spatial.core.ecs.DynamicShadowComponent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import com.pico.spatial.core.ecs.resource.MeshIndexSizeType
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.MeshVertexAttribute
import com.pico.spatial.core.ecs.resource.MeshVertexAttributeType
import com.pico.spatial.core.ecs.resource.RawMesh
import com.pico.spatial.core.ecs.resource.RawMeshDescriptorBuilder
import com.pico.spatial.core.ecs.resource.RawMeshStreamAttribute
import com.pico.spatial.core.ecs.resource.RawMeshStreamLayout
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.Vector3
import com.qiaokes.fntv.spatial.domain.model.ImmersiveScreenSpec
import com.qiaokes.fntv.spatial.ui.player.stereo2d3d.ScreenRadiance
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt

/**
 * The image of a vertical rectangle at y = h in a horizontal mirror lies at y = -h.
 * Placing this soft lobe at that virtual position keeps both eyes, head motion and all
 * four seats aligned. Only the empty black room uses it. The real PBR floor supplies
 * the stone's grain and specular response. No second video surface or render target.
 */
internal class ObsidianReflection private constructor(
    private val screen: ImmersiveScreenSpec,
    private val entity: Entity,
    private val mesh: MeshResource,
    private val material: UnlitMaterial,
) {
    private val filter = ReflectionFilter()
    private var lastAspect = Float.NaN
    private var lastGain = Float.NaN
    private var roomGain = 1f
    private var visible = false
    private var failed = false

    fun update(source: ScreenRadiance?, aspect: Float, gain: Float) {
        if (failed) return
        if (source == null || gain < .005f) {
            hide()
            return
        }
        val changed = filter.step(source)
        if (!filter.lit) {
            setVisible(false)
            return
        }
        if (aspect != lastAspect) {
            val (w, h) = screen.fitVideoSize(aspect)
            entity.components[TransformComponent::class.java]?.setScaleVector(Vector3(w, h, 1f))
            lastAspect = aspect
        }
        if (gain != lastGain) {
            lastGain = gain
            applyGain()
        }
        if (changed || !visible) {
            val uploaded = runCatching {
                mesh.updateRawMeshVertexBuffer(1) { buffer ->
                    filter.write(buffer)
                    true
                }
            }
            if (!uploaded.getOrDefault(false)) {
                failed = true
                hide()
                Log.w(TAG, "Vertex update failed. Keeping the PBR floor.", uploaded.exceptionOrNull())
                return
            }
        }
        setVisible(true)
    }

    fun setRoomGain(value: Float) {
        if (value == roomGain) return
        roomGain = value
        if (!failed && lastGain.isFinite()) applyGain()
    }

    private fun applyGain() {
        val intensity = .245f * lastGain.coerceIn(0f, 2f) * roomGain
        material.setBaseColor(Color4(intensity * .90f, intensity * .95f, intensity, 1f))
    }

    fun hide() {
        setVisible(false)
        filter.reset()
    }

    private fun setVisible(value: Boolean) {
        if (visible != value) {
            entity.enabled = value
            visible = value
        }
    }

    fun close() {
        runCatching { entity.destroy() }
        runCatching { mesh.close() }
        runCatching { material.close() }
    }

    companion object {
        private const val TAG = "CinemaReflection"

        suspend fun create(parent: Entity, screen: ImmersiveScreenSpec): ObsidianReflection? {
            val entity = Entity()
            var mesh: MeshResource? = null
            var material: UnlitMaterial? = null
            return try {
                entity.enabled = false
                val (surface, sheen) = withContext(Dispatchers.IO) {
                    val surface = createMesh().also { mesh = it }
                    val sheen = UnlitMaterial.create(BlendingMode.ADD).also { material = it }
                    sheen.setCullingMode(MaterialCullingMode.BACK)
                    sheen.setApplyToneMapping(false)
                    // The only opaque surface below the horizon in this room is the floor.
                    sheen.setDepthTest(false)
                    sheen.setDepthWrite(false)
                    surface to sheen
                }
                entity.components.set(TransformComponent().apply {
                    setPosition(Vector3(screen.centerX, -screen.centerY, screen.centerZ))
                })
                entity.components.set(ModelComponent(surface, sheen))
                entity.components.set(DynamicShadowComponent(false, false, false))
                parent.addChild(entity)
                ObsidianReflection(screen, entity, surface, sheen)
            } catch (error: Exception) {
                runCatching { entity.destroy() }
                runCatching { mesh?.close() }
                runCatching { material?.close() }
                if (error is CancellationException) throw error
                Log.w(TAG, "Reflection unavailable. Keeping the PBR floor.", error)
                null
            }
        }

        private fun createMesh(): MeshResource {
            val count = (ReflectionFilter.COLS - 1) * (ReflectionFilter.ROWS - 1) * 6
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
                    .vertexCount(ReflectionFilter.COLS * ReflectionFilter.ROWS)
                    .indexCount(count)
                    .isDynamic(true)
                    .boundingBox(BoundingBox(Vector3(0f, -.19f, 0f), Vector3(.81f, .76f, .01f)))
                    .addSubMesh(0, count, 0, "screen_reflection")
                    .build()
            }
            descriptor.use { RawMesh.create(it) }.use { raw ->
                raw.populateVertexBuffer(0) { positions ->
                    ReflectionFilter.positions(positions)
                    true
                }
                raw.populateVertexBuffer(1) { colors ->
                    repeat(ReflectionFilter.COLS * ReflectionFilter.ROWS) { colors.putInt(0) }
                    true
                }
                raw.populateIndicesBuffer { indices ->
                    CurvedScreenMeshFactory.writeCurvedIndices(indices, ReflectionFilter.COLS - 1, ReflectionFilter.ROWS - 1)
                    true
                }
                return MeshResource.createWithRawMesh(raw, "FntvScreenReflection")
            }
        }
    }
}


/**
 * A separable rough-surface approximation. The blur radius grows down the reflection,
 * while the reflected light falls off. Precompute the filter once per room. The only
 * mutable GPU stream is 29 x 17 RGBA8 colours (1,972 bytes) and still frames settle.
 */
internal class ReflectionFilter {
    private val weightsX = Array(ROWS * COLS) { i ->
        val row = i / COLS
        val x = .5f + horizontal(i % COLS)
        gaussian(ScreenRadiance.WIDTH, x, .67f + 1.38f * v[row].coerceAtLeast(0f))
    }
    private val weightsY = Array(ROWS) { row ->
        gaussian(ScreenRadiance.HEIGHT, v[row], .62f + 1.18f * v[row].coerceAtLeast(0f))
    }
    private val falloff = FloatArray(ROWS) { row ->
        255f * exp(-1.73f * v[row]) * if (row == 0 || row == ROWS - 1) 0f else 1f
    }
    private val line = FloatArray(ScreenRadiance.WIDTH * 3)
    private val target = FloatArray(ROWS * COLS * 3)
    private val current = FloatArray(target.size)
    private val pixels = ByteArray(ROWS * COLS * 4)
    private var last: ScreenRadiance? = null
    private var settled = false
    var lit = false
        private set

    private fun filter(source: FloatArray) {
        for (row in 1 until ROWS - 1) {
            line.fill(0f)
            for (j in 0 until ScreenRadiance.HEIGHT) {
                val weight = weightsY[row][j] * falloff[row]
                val base = j * line.size
                for (k in line.indices) line[k] += source[base + k] * weight
            }
            for (col in 1 until COLS - 1) {
                val index = row * COLS + col
                val weights = weightsX[index]
                var r = 0f
                var g = 0f
                var b = 0f
                for (i in weights.indices) {
                    val weight = weights[i]
                    r += line[i * 3] * weight
                    g += line[i * 3 + 1] * weight
                    b += line[i * 3 + 2] * weight
                }
                target[index * 3] = r
                target[index * 3 + 1] = g
                target[index * 3 + 2] = b
            }
        }
    }

    fun step(source: ScreenRadiance): Boolean {
        if (source !== last) {
            last = source
            filter(source.rgb)
        } else if (settled) {
            return false
        }
        var changed = false
        settled = true
        lit = false
        var offset = 0
        for (i in current.indices) {
            val delta = target[i] - current[i]
            if (abs(delta) <= .49f) {
                current[i] = target[i]
            } else {
                current[i] += delta * .44f
                settled = false
            }
            val value = current[i].roundToInt().coerceIn(0, 255).toByte()
            if (pixels[offset] != value) changed = true
            if (value != 0.toByte()) lit = true
            pixels[offset++] = value
            if (offset % 4 == 3) pixels[offset++] = 0xff.toByte()
        }
        return changed
    }

    fun write(dst: ByteBuffer) {
        dst.put(pixels)
    }

    fun reset() {
        if (last == null) return
        last = null
        lit = false
        settled = false
        current.fill(0f)
        pixels.fill(0)
    }

    companion object {
        const val COLS = 29
        const val ROWS = 17
        // Bottom-to-top mesh order for +Z winding. The last vertex stays below the floor
        // even at the maximum fitted height (3.95 - .547 * 7.20 > 0).
        private val v = floatArrayOf(
            1.42f, 1.29f, 1.15f, 1.03f, .91f, .8f, .69f, .6f, .51f,
            .415f, .33f, .245f, .17f, .10f, .04f, 0f, -.047f,
        )

        private fun horizontal(i: Int): Float = (i / (COLS - 1f) - .5f) * 1.6f

        private fun gaussian(count: Int, center: Float, sigma: Float) = FloatArray(count) { i ->
            val distance = (i + .5f - center * count) / sigma
            // Do not renormalise at the edge. Missing samples are the black surround.
            exp(-.5f * distance * distance) * .39894228f / sigma
        }

        fun positions(dst: ByteBuffer) {
            for (row in v) for (i in 0 until COLS) {
                dst.putFloat(horizontal(i)).putFloat(.5f - row).putFloat(0f)
            }
        }
    }
}
