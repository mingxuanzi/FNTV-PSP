package com.qiaokes.fntv.spatial.ui.player

import com.pico.spatial.core.ecs.BoundingBox
import com.pico.spatial.core.ecs.resource.MeshIndexSizeType
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.MeshVertexAttribute
import com.pico.spatial.core.ecs.resource.MeshVertexAttributeType
import com.pico.spatial.core.ecs.resource.RawMesh
import com.pico.spatial.core.ecs.resource.RawMeshDescriptorBuilder
import com.pico.spatial.core.ecs.resource.RawMeshStreamAttribute
import com.pico.spatial.core.ecs.resource.RawMeshStreamLayout
import com.pico.spatial.core.math.Vector3
import com.qiaokes.fntv.spatial.domain.model.ImmersiveScreenSpec
import java.nio.ByteBuffer
import kotlin.math.cos
import kotlin.math.sin

/**
 * Builds the live cinema projection screen mesh matching [ImmersiveScreenSpec]
 * to the millimeter:
 * - Curved cylindrical silver screen for [ImmersiveEnvironment.IMAX_THEATER]
 *   (concavely wrapping toward +Z around the audience).
 * - Crisp sharp-bezel flat screen for [ImmersiveEnvironment.HIGH_RISE_CINEMA].
 *
 * Uses PICO's official `VideoMaterial` UV convention (`u = 0..1` left->right,
 * `v = 0..1` bottom->top) and CCW front-facing (+Z) winding for BACK culling.
 */
internal object CurvedScreenMeshFactory {
    private const val STRIDE = 32
    private const val OFF_POS = 0
    private const val OFF_NRM = 12
    private const val OFF_UV = 24

    fun createForEnvironment(
        spec: ImmersiveScreenSpec,
        aspect: Float,
    ): MeshResource {
        val (fitW, fitH) = spec.fitVideoSize(aspect)
        return if (spec.curveRadius > 0.5f) {
            createCurvedScreen(
                arcWidth = fitW,
                height = fitH,
                radius = spec.curveRadius,
                horizontalSegments = 48,
                verticalSegments = 4,
            )
        } else {
            // Crisp cinema wall screen with ultra-subtle 4mm corner bevel matching bronze bezel
            MeshResource.createVideoPanel(fitW, fitH, 0.004f)
        }
    }

    fun createCurvedScreen(
        arcWidth: Float,
        height: Float,
        radius: Float,
        horizontalSegments: Int = 48,
        verticalSegments: Int = 4,
    ): MeshResource {
        val cols = horizontalSegments + 1
        val rows = verticalSegments + 1
        val vertexCount = cols * rows
        val indexCount = horizontalSegments * verticalSegments * 6
        val halfTheta = (arcWidth * 0.5f) / radius
        val maxX = radius * sin(halfTheta)
        val sagitta = radius * (1f - cos(halfTheta))

        val builder = RawMeshDescriptorBuilder()
            .streamLayout(RawMeshStreamLayout(bufferSlot = 0, baseOffset = 0, stride = STRIDE))
            .streamAttribute(
                RawMeshStreamAttribute(
                    MeshVertexAttribute.POSITION,
                    MeshVertexAttributeType.FLOAT3,
                    false,
                    OFF_POS,
                    0,
                ),
            )
            .streamAttribute(
                RawMeshStreamAttribute(
                    MeshVertexAttribute.NORMAL,
                    MeshVertexAttributeType.FLOAT3,
                    false,
                    OFF_NRM,
                    0,
                ),
            )
            .streamAttribute(
                RawMeshStreamAttribute(
                    MeshVertexAttribute.UV0,
                    MeshVertexAttributeType.FLOAT2,
                    false,
                    OFF_UV,
                    0,
                ),
            )
            .indexType(MeshIndexSizeType.UNSIGNED_SHORT)
            .vertexCount(vertexCount)
            .indexCount(indexCount)
            .isDynamic(false)
            .boundingBox(
                BoundingBox(
                    center = Vector3(0f, 0f, sagitta * 0.5f),
                    halfExtent = Vector3(maxX, height * 0.5f, (sagitta * 0.5f).coerceAtLeast(0.05f)),
                ),
            )
            .addSubMesh(0, indexCount, 0, "curved_screen")

        val descriptor = builder.build()
        builder.close()
        val rawMesh = RawMesh.create(descriptor)
        rawMesh.populateVertexBuffer(0) { buffer ->
            writeCurvedVertices(buffer, arcWidth, height, radius, horizontalSegments, verticalSegments)
            true
        }
        rawMesh.populateIndicesBuffer { buffer ->
            writeCurvedIndices(buffer, horizontalSegments, verticalSegments)
            true
        }
        return MeshResource.createWithRawMesh(rawMesh, "FntvCurvedImaxScreen")
    }

    internal fun writeCurvedVertices(
        buffer: ByteBuffer,
        arcWidth: Float,
        height: Float,
        radius: Float,
        horizontalSegments: Int,
        verticalSegments: Int,
    ) {
        val halfTheta = (arcWidth * 0.5f) / radius
        var vertex = 0
        for (iy in 0..verticalSegments) {
            val v = iy.toFloat() / verticalSegments
            val y = (v - 0.5f) * height
            for (ix in 0..horizontalSegments) {
                val u = ix.toFloat() / horizontalSegments
                val theta = -halfTheta + 2f * halfTheta * u
                val sinT = sin(theta)
                val cosT = cos(theta)
                // Apex at theta=0 sits at local z=0; left/right edges curve forward (+Z) toward viewer.
                val x = radius * sinT
                val z = radius * (1f - cosT)
                // Inward-facing normal pointing toward cylinder center (+Z at center).
                val nx = -sinT
                val nz = cosT
                val offset = vertex * STRIDE
                buffer.putFloat(offset + OFF_POS, x)
                buffer.putFloat(offset + OFF_POS + 4, y)
                buffer.putFloat(offset + OFF_POS + 8, z)
                buffer.putFloat(offset + OFF_NRM, nx)
                buffer.putFloat(offset + OFF_NRM + 4, 0f)
                buffer.putFloat(offset + OFF_NRM + 8, nz)
                buffer.putFloat(offset + OFF_UV, u)
                buffer.putFloat(offset + OFF_UV + 4, v)
                vertex++
            }
        }
    }

    internal fun writeCurvedIndices(
        buffer: ByteBuffer,
        horizontalSegments: Int,
        verticalSegments: Int,
    ) {
        val cols = horizontalSegments + 1
        for (iy in 0 until verticalSegments) {
            val row0 = iy * cols
            val row1 = (iy + 1) * cols
            for (ix in 0 until horizontalSegments) {
                val i00 = (row0 + ix).toShort()
                val i10 = (row0 + ix + 1).toShort()
                val i01 = (row1 + ix).toShort()
                val i11 = (row1 + ix + 1).toShort()
                // Counter-clockwise when viewed from +Z (audience side) for MaterialCullingMode.BACK.
                buffer.putShort(i00)
                buffer.putShort(i10)
                buffer.putShort(i11)
                buffer.putShort(i00)
                buffer.putShort(i11)
                buffer.putShort(i01)
            }
        }
    }
}
