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
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Generates an equirectangular sphere / front hemisphere with correct UVs for
 * 180° and 360° video. The built-in sphere primitive has no guarantee that its
 * UV seam matches equirectangular video, so the player owns this mesh.
 */
object SphereMeshFactory {
    private const val STRIDE = 32
    private const val OFF_POS = 0
    private const val OFF_NRM = 12
    private const val OFF_UV = 24

    fun createSphere(radius: Float = 12f, longitudeSegments: Int = 160, latitudeSegments: Int = 80): MeshResource {
        return create(
            radius, longitudeSegments, latitudeSegments,
            lonStart = -PI, lonRange = 2.0 * PI,
            latStart = -PI / 2.0, latRange = PI,
            name = "FntvVideoSphere",
        )
    }

    fun createHemisphere(radius: Float = 10f, longitudeSegments: Int = 128, latitudeSegments: Int = 96): MeshResource {
        return create(
            radius, longitudeSegments, latitudeSegments,
            lonStart = -PI / 2.0, lonRange = PI,
            latStart = -PI / 2.0, latRange = PI,
            name = "FntvVideoHemisphere",
        )
    }

    /**
     * VR180 equirectangular screen: defaults to the true 180°×180° hemisphere
     * matching standard VR180 optics and 4XVR, using a high-density 128×128
     * shared-vertex grid (`1.4°` quads) so linear UV interpolation stays exact.
     */
    fun createVr180Screen(
        radius: Float = 10f,
        fovDegrees: Float = 180f,
        longitudeSegments: Int = 128,
        latitudeSegments: Int = 128,
    ): MeshResource {
        val fov = (fovDegrees.coerceIn(60f, 180f) * PI / 180.0)
        return create(
            radius, longitudeSegments, latitudeSegments,
            lonStart = -fov / 2.0, lonRange = fov,
            latStart = -fov / 2.0, latRange = fov,
            name = "FntvVr180Screen",
        )
    }

    /**
     * Equidistant fisheye dome for VR180 / 190° / MKX200 lenses.
     * Generated in polar coordinates around the forward `-Z` optical axis with
     * an 80×144 shared-vertex polar grid for uniform center acuity and zero
     * polar pinch artifacts.
     */
    fun createVr180Fisheye(
        radius: Float = 10f,
        fisheyeFovDegrees: Float = 180f,
        displayFovDegrees: Float = 180f,
        radialSegments: Int = 80,
        angularSegments: Int = 144,
    ): MeshResource {
        val lensFovRad = fisheyeFovDegrees.coerceIn(120f, 220f) * PI / 180.0
        val effectiveDisplayDeg = min(displayFovDegrees.coerceIn(60f, 220f), fisheyeFovDegrees.coerceIn(120f, 220f))
        val thetaMax = (effectiveDisplayDeg * PI / 180.0) * 0.5
        val lensThetaMax = lensFovRad * 0.5
        val cols = angularSegments + 1
        val vertexCount = (radialSegments + 1) * cols
        val indexCount = radialSegments * angularSegments * 6
        require(vertexCount <= 65_535) { "Fisheye mesh vertexCount=$vertexCount exceeds UNSIGNED_SHORT limit" }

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
                    center = Vector3.ZERO,
                    halfExtent = Vector3(radius, radius, radius),
                ),
            )
            .addSubMesh(0, indexCount, 0, "main")

        val descriptor = builder.build()
        builder.close()
        val rawMesh = RawMesh.create(descriptor)
        rawMesh.populateVertexBuffer(0) { buffer ->
            writeFisheyeVertices(
                buffer = buffer,
                radius = radius,
                radialSegments = radialSegments,
                angularSegments = angularSegments,
                thetaMax = thetaMax,
                lensThetaMax = lensThetaMax,
            )
            true
        }
        rawMesh.populateIndicesBuffer { buffer ->
            writeFisheyeIndices(buffer, radialSegments, angularSegments)
            true
        }
        return MeshResource.createWithRawMesh(rawMesh, "FntvVr180Fisheye")
    }

    /** Computes equidistant fisheye UV `(u, v)` in `[0, 1]` for polar angle `theta` and azimuth `phi`. */
    internal fun fisheyeUv(thetaRad: Double, phiRad: Double, lensThetaMaxRad: Double): Pair<Float, Float> {
        val rUv = (0.5 * (thetaRad / lensThetaMaxRad.coerceAtLeast(1e-4))).coerceIn(0.0, 0.5)
        val u = (0.5 + rUv * cos(phiRad)).coerceIn(0.0, 1.0).toFloat()
        val v = (0.5 + rUv * sin(phiRad)).coerceIn(0.0, 1.0).toFloat()
        return u to v
    }

    private fun writeFisheyeVertices(
        buffer: ByteBuffer,
        radius: Float,
        radialSegments: Int,
        angularSegments: Int,
        thetaMax: Double,
        lensThetaMax: Double,
    ) {
        var vertex = 0
        for (rIdx in 0..radialSegments) {
            val theta = thetaMax * rIdx / radialSegments
            val sinT = sin(theta)
            val cosT = cos(theta)
            for (aIdx in 0..angularSegments) {
                val phi = 2.0 * PI * aIdx / angularSegments
                val cosP = cos(phi)
                val sinP = sin(phi)
                val nx = sinT * cosP
                val ny = sinT * sinP
                val nz = -cosT
                val (u, v) = fisheyeUv(theta, phi, lensThetaMax)
                val offset = vertex * STRIDE
                buffer.putFloat(offset + OFF_POS, (radius * nx).toFloat())
                buffer.putFloat(offset + OFF_POS + 4, (radius * ny).toFloat())
                buffer.putFloat(offset + OFF_POS + 8, (radius * nz).toFloat())
                buffer.putFloat(offset + OFF_NRM, nx.toFloat())
                buffer.putFloat(offset + OFF_NRM + 4, ny.toFloat())
                buffer.putFloat(offset + OFF_NRM + 8, nz.toFloat())
                buffer.putFloat(offset + OFF_UV, u)
                buffer.putFloat(offset + OFF_UV + 4, v)
                vertex++
            }
        }
    }

    internal fun writeFisheyeIndices(
        buffer: ByteBuffer,
        radialSegments: Int,
        angularSegments: Int,
    ) {
        val cols = angularSegments + 1
        for (rIdx in 0 until radialSegments) {
            val row0 = rIdx * cols
            val row1 = (rIdx + 1) * cols
            for (aIdx in 0 until angularSegments) {
                val i00 = (row0 + aIdx).toShort()
                val i01 = (row0 + aIdx + 1).toShort()
                val i10 = (row1 + aIdx).toShort()
                val i11 = (row1 + aIdx + 1).toShort()
                // Outward-wound triangles (CCW from outside, CW from inside)
                // matching FRONT culling on VideoMaterial.
                buffer.putShort(i00)
                buffer.putShort(i01)
                buffer.putShort(i10)
                buffer.putShort(i10)
                buffer.putShort(i01)
                buffer.putShort(i11)
            }
        }
    }

    private fun create(
        radius: Float,
        lonSegments: Int,
        latSegments: Int,
        lonStart: Double,
        lonRange: Double,
        latStart: Double,
        latRange: Double,
        name: String,
    ): MeshResource {
        val cols = lonSegments + 1
        // Shared indexed grid: distinct seam vertices at lon=0 and lon=lonSegments
        // keep equirectangular UVs exact with zero wrap artifacts while allowing
        // 4x finer angular tessellation inside UNSIGNED_SHORT vertex limits.
        val vertexCount = (latSegments + 1) * cols
        val indexCount = lonSegments * latSegments * 6
        require(vertexCount <= 65_535) { "Sphere mesh vertexCount=$vertexCount exceeds UNSIGNED_SHORT limit" }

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
                    center = Vector3.ZERO,
                    halfExtent = Vector3(radius, radius, radius),
                ),
            )
            .addSubMesh(0, indexCount, 0, "main")

        val descriptor = builder.build()
        builder.close()
        val rawMesh = RawMesh.create(descriptor)
        rawMesh.populateVertexBuffer(0) { buffer ->
            writeGridVertices(
                buffer, radius, lonSegments, latSegments,
                lonStart, lonRange, latStart, latRange,
            )
            true
        }
        rawMesh.populateIndicesBuffer { buffer ->
            writeGridIndices(buffer, lonSegments, latSegments)
            true
        }
        return MeshResource.createWithRawMesh(rawMesh, name)
    }

    private fun writeGridVertices(
        buffer: ByteBuffer,
        radius: Float,
        lonSegments: Int,
        latSegments: Int,
        lonStart: Double,
        lonRange: Double,
        latStart: Double,
        latRange: Double,
    ) {
        var vertex = 0
        for (latIndex in 0..latSegments) {
            val lat = latStart + latRange * latIndex / latSegments
            val cosLat = cos(lat)
            val sinLat = sin(lat)
            val v = latIndex.toFloat() / latSegments
            for (lonIndex in 0..lonSegments) {
                val lon = lonStart + lonRange * lonIndex / lonSegments
                val nx = cosLat * sin(lon)
                val ny = sinLat
                val nz = -cosLat * cos(lon)
                val offset = vertex * STRIDE
                buffer.putFloat(offset + OFF_POS, (radius * nx).toFloat())
                buffer.putFloat(offset + OFF_POS + 4, (radius * ny).toFloat())
                buffer.putFloat(offset + OFF_POS + 8, (radius * nz).toFloat())
                buffer.putFloat(offset + OFF_NRM, nx.toFloat())
                buffer.putFloat(offset + OFF_NRM + 4, ny.toFloat())
                buffer.putFloat(offset + OFF_NRM + 8, nz.toFloat())
                buffer.putFloat(offset + OFF_UV, lonIndex.toFloat() / lonSegments)
                buffer.putFloat(offset + OFF_UV + 4, v)
                vertex++
            }
        }
    }

    internal fun writeGridIndices(
        buffer: ByteBuffer,
        lonSegments: Int,
        latSegments: Int,
    ) {
        val cols = lonSegments + 1
        for (latIndex in 0 until latSegments) {
            val row0 = latIndex * cols
            val row1 = (latIndex + 1) * cols
            for (lonIndex in 0 until lonSegments) {
                val i00 = (row0 + lonIndex).toShort()
                val i10 = (row1 + lonIndex).toShort()
                val i01 = (row0 + lonIndex + 1).toShort()
                val i11 = (row1 + lonIndex + 1).toShort()
                // Two triangles, counter-clockwise when viewed from outside.
                // FRONT culling removes the outside, leaving the interior.
                buffer.putShort(i00)
                buffer.putShort(i10)
                buffer.putShort(i01)
                buffer.putShort(i01)
                buffer.putShort(i10)
                buffer.putShort(i11)
            }
        }
    }
}
