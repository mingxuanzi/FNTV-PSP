package com.qiaokes.fntv.spatial.ui.player

import com.pico.spatial.core.ecs.BoundingBox
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.PointLightComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.BoxOption
import com.pico.spatial.core.ecs.resource.Material
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import com.pico.spatial.core.ecs.resource.MeshIndexSizeType
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.MeshVertexAttribute
import com.pico.spatial.core.ecs.resource.MeshVertexAttributeType
import com.pico.spatial.core.ecs.resource.PhysicallyBasedMaterial
import com.pico.spatial.core.ecs.resource.RawMesh
import com.pico.spatial.core.ecs.resource.RawMeshDescriptorBuilder
import com.pico.spatial.core.ecs.resource.RawMeshStreamAttribute
import com.pico.spatial.core.ecs.resource.RawMeshStreamLayout
import com.pico.spatial.core.ecs.resource.SphereOption
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Vector3
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Holds the pure-3D PBR entities and local studio lights for the floating crystal
 * glass Lock Orb shown during VR Stage locked playback.
 *
 * Uses real 3D geometry + [PhysicallyBasedMaterial] + local tight-radius studio
 * [PointLightComponent]s (zero flat 2D planes) so both the translucent glass
 * shell and the sculpted metallic padlock inside exhibit authentic 3D volume,
 * specular glass reflections, bevel shading, and binocular depth.
 */
internal class StageLockOrbRig(
    val rootEntity: Entity,
    private val childEntities: List<Entity>,
    private val outerGlassMaterial: PhysicallyBasedMaterial,
    private val innerGlassMaterial: PhysicallyBasedMaterial,
    private val keyLight: PointLightComponent,
    private val fillLight: PointLightComponent,
    private val rimLight: PointLightComponent,
    private val ownedMeshes: List<MeshResource>,
    private val ownedMaterials: List<Material>,
) {
    private var lastVisible: Boolean? = null
    private var draggingVisual: Boolean = false

    fun setDraggingVisual(dragging: Boolean) {
        if (draggingVisual == dragging) return
        draggingVisual = dragging
        val scale = if (dragging) 1.14f else 1.0f
        rootEntity.components[TransformComponent::class.java]
            ?.setScaleVector(Vector3(scale, scale, scale))
        outerGlassMaterial.setOpacity(if (dragging) 0.25f else 0.16f)
        innerGlassMaterial.setOpacity(if (dragging) 0.16f else 0.10f)
        if (lastVisible == true) {
            keyLight.intensity = if (dragging) 980f else 680f
        }
    }

    fun setVisible(visible: Boolean) {
        if (lastVisible == visible) return
        lastVisible = visible
        rootEntity.enabled = visible
        childEntities.forEach { it.enabled = visible }
        // Zero all three point lights when hidden so the Stage renderer skips
        // evaluating dormant PBR lights during immersive cinema playback.
        keyLight.intensity = if (visible) (if (draggingVisual) 980f else 680f) else 0f
        fillLight.intensity = if (visible) 380f else 0f
        rimLight.intensity = if (visible) 340f else 0f
    }

    fun dispose() {
        childEntities.forEach { runCatching { it.destroy() } }
        runCatching { rootEntity.destroy() }
        ownedMeshes.forEach { runCatching { it.close() } }
        ownedMaterials.forEach { runCatching { it.close() } }
    }
}

internal object StageLockOrbFactory {
    // Sleek jewel-sized 8.8cm diameter 3D glass sphere (~24% smaller than 11.6cm)
    // with a generous invisible 6.2cm radius hit collider for effortless pinch/tap.
    const val VISUAL_RADIUS_M = 0.044f
    const val COLLIDER_RADIUS_M = 0.062f

    private const val STRIDE = 32
    private const val OFF_POS = 0
    private const val OFF_NRM = 12
    private const val OFF_UV = 24

    fun create(rootEntity: Entity): StageLockOrbRig {
        val meshes = mutableListOf<MeshResource>()
        val materials = mutableListOf<Material>()
        val children = mutableListOf<Entity>()

        // Inner pivot rotated to a sculptural 3/4 hero angle (-6° pitch, -18° yaw)
        // so the padlock's 3D thickness, beveled sides, and tubular shackle depth
        // read unmistakably inside the crystal sphere.
        val lockPivotEntity = Entity().apply {
            components.set(
                TransformComponent().apply {
                    setPosition(Vector3(0f, -0.001f, 0f))
                    setQuaternion(EulerAngles(-6f, -18f, 0f).toQuat())
                },
            )
        }
        rootEntity.addChild(lockPivotEntity)
        children += lockPivotEntity

        // 1. Sculpted 3D Metallic Padlock Body (chunky rounded 3D block with PBR shading).
        val bodyMesh = MeshResource.createBox(
            BoxOption(Vector3(0.032f, 0.0255f, 0.015f))
                .setCornerRadius(0.0052f)
                .setName("FntvLockBody3D"),
        ).also { meshes += it }
        val bodyMat = PhysicallyBasedMaterial.create(BlendingMode.OPAQUE).apply {
            setBaseColor(Color4(0.86f, 0.92f, 0.99f, 1.0f))
            setMetallic(0.32f)
            setRoughness(0.24f)
            // Subtle cool ambient lift keeps shadowed bevels rich slate-blue instead of black.
            setEmissiveColor(Color4(0.14f, 0.19f, 0.26f, 1.0f))
        }.also { materials += it }
        val bodyEntity = Entity().apply {
            components.set(
                TransformComponent().apply {
                    setPosition(Vector3(0f, -0.0085f, 0f))
                },
            )
            components.set(ModelComponent(bodyMesh, bodyMat))
        }
        lockPivotEntity.addChild(bodyEntity)
        children += bodyEntity

        // 2. Sculpted 3D Keyhole (beveled metallic collar + deep sapphire keyhole on front & back).
        val collarMat = PhysicallyBasedMaterial.create(BlendingMode.OPAQUE).apply {
            setBaseColor(Color4(0.55f, 0.72f, 0.96f, 1.0f))
            setMetallic(0.45f)
            setRoughness(0.20f)
            setEmissiveColor(Color4(0.07f, 0.13f, 0.24f, 1.0f))
        }.also { materials += it }
        val keyholeMat = PhysicallyBasedMaterial.create(BlendingMode.OPAQUE).apply {
            setBaseColor(Color4(0.06f, 0.20f, 0.52f, 1.0f))
            setMetallic(0.20f)
            setRoughness(0.22f)
            setEmissiveColor(Color4(0.03f, 0.09f, 0.24f, 1.0f))
        }.also { materials += it }
        val collarMesh = MeshResource.createSphere(0.0046f).also { meshes += it }
        val keyholeDotMesh = MeshResource.createSphere(0.0034f).also { meshes += it }
        val keyholeSlotMesh = MeshResource.createBox(
            BoxOption(Vector3(0.0029f, 0.0074f, 0.0020f))
                .setCornerRadius(0.0010f)
                .setName("FntvLockKeyholeSlot3D"),
        ).also { meshes += it }
        for (zSign in floatArrayOf(1f, -1f)) {
            val collarEntity = Entity().apply {
                components.set(
                    TransformComponent().apply {
                        setPosition(Vector3(0f, -0.0062f, zSign * 0.0072f))
                        setScaleVector(Vector3(1f, 1f, 0.30f))
                    },
                )
                components.set(ModelComponent(collarMesh, collarMat))
            }
            val dotEntity = Entity().apply {
                components.set(
                    TransformComponent().apply {
                        setPosition(Vector3(0f, -0.0062f, zSign * 0.0080f))
                        setScaleVector(Vector3(1f, 1f, 0.32f))
                    },
                )
                components.set(ModelComponent(keyholeDotMesh, keyholeMat))
            }
            val slotEntity = Entity().apply {
                components.set(
                    TransformComponent().apply {
                        setPosition(Vector3(0f, -0.0114f, zSign * 0.0076f))
                    },
                )
                components.set(ModelComponent(keyholeSlotMesh, keyholeMat))
            }
            lockPivotEntity.addChild(collarEntity)
            lockPivotEntity.addChild(dotEntity)
            lockPivotEntity.addChild(slotEntity)
            children += collarEntity
            children += dotEntity
            children += slotEntity
        }

        // 3. Sculpted 3D Metallic Tubular U-Shackle + Base Collar Rings.
        val shackleMesh = createShackleMesh().also { meshes += it }
        val shackleMat = PhysicallyBasedMaterial.create(BlendingMode.OPAQUE).apply {
            setBaseColor(Color4(0.78f, 0.88f, 1.0f, 1.0f))
            setMetallic(0.50f)
            setRoughness(0.15f)
            setEmissiveColor(Color4(0.10f, 0.15f, 0.23f, 1.0f))
            setCullingMode(MaterialCullingMode.NONE)
        }.also { materials += it }
        val shackleEntity = Entity().apply {
            components.set(TransformComponent())
            components.set(ModelComponent(shackleMesh, shackleMat))
        }
        lockPivotEntity.addChild(shackleEntity)
        children += shackleEntity

        val shackleCollarMesh = MeshResource.createCylinder(0.0044f, 0.0024f).also { meshes += it }
        for (xSign in floatArrayOf(-1f, 1f)) {
            val shackleCollarEntity = Entity().apply {
                components.set(
                    TransformComponent().apply {
                        setPosition(Vector3(xSign * 0.0102f, 0.0046f, 0f))
                    },
                )
                components.set(ModelComponent(shackleCollarMesh, collarMat))
            }
            lockPivotEntity.addChild(shackleCollarEntity)
            children += shackleCollarEntity
        }

        // 4. Inner Concave Glass Wall (FRONT-culled sphere behind the padlock for hollow crystal depth).
        val innerGlassMesh = MeshResource.createSphere(
            SphereOption(VISUAL_RADIUS_M * 0.96f).setName("FntvLockInnerGlass"),
        ).also { meshes += it }
        val innerGlassMat = PhysicallyBasedMaterial.create(BlendingMode.TRANSPARENT).apply {
            setBaseColor(Color4(0.42f, 0.72f, 1.0f, 1.0f))
            setOpacity(0.10f)
            setMetallic(0.02f)
            setRoughness(0.08f)
            setEmissiveColor(Color4(0.03f, 0.08f, 0.15f, 1.0f))
            setDepthWrite(false)
            setCullingMode(MaterialCullingMode.FRONT)
        }.also { materials += it }
        val innerGlassEntity = Entity().apply {
            components.set(TransformComponent())
            components.set(ModelComponent(innerGlassMesh, innerGlassMat))
        }
        rootEntity.addChild(innerGlassEntity)
        children += innerGlassEntity

        // 5. Outer Convex Crystal Glass Sphere (PBR TRANSPARENT keeps specular highlights at full
        // glass brightness even at low alpha, shifting naturally in real time across both eyes).
        val outerGlassMesh = MeshResource.createSphere(
            SphereOption(VISUAL_RADIUS_M).setName("FntvLockOuterGlass"),
        ).also { meshes += it }
        val outerGlassMat = PhysicallyBasedMaterial.create(BlendingMode.TRANSPARENT).apply {
            setBaseColor(Color4(0.68f, 0.87f, 1.0f, 1.0f))
            setOpacity(0.16f)
            setMetallic(0.04f)
            setRoughness(0.045f)
            setEmissiveColor(Color4(0.04f, 0.09f, 0.17f, 1.0f))
            setSpecularAntiAliasingVariance(0.15f)
            setSpecularAntiAliasingThreshold(0.20f)
            setDepthWrite(false)
            setCullingMode(MaterialCullingMode.BACK)
        }.also { materials += it }
        val outerGlassEntity = Entity().apply {
            components.set(TransformComponent())
            components.set(ModelComponent(outerGlassMesh, outerGlassMat))
        }
        rootEntity.addChild(outerGlassEntity)
        children += outerGlassEntity

        // 6. Local 3-Point Mini Studio Lights (parented to rootEntity, tight 0.6m attenuation so
        // they travel with the orb and illuminate ONLY the orb inside the full-dark VR Stage).
        val keyLight = PointLightComponent(
            color = Color4(1.0f, 0.99f, 0.97f, 1.0f),
            intensity = 680f,
            attenuationRadius = 0.65f,
        )
        val keyLightEntity = Entity().apply {
            components.set(
                TransformComponent().apply {
                    setPosition(Vector3(-0.14f, 0.16f, 0.18f))
                },
            )
            components.set(keyLight)
        }
        val fillLight = PointLightComponent(
            color = Color4(0.32f, 0.72f, 1.0f, 1.0f),
            intensity = 0f,
            attenuationRadius = 0.60f,
        )
        val fillLightEntity = Entity().apply {
            components.set(
                TransformComponent().apply {
                    setPosition(Vector3(0.16f, -0.10f, 0.13f))
                },
            )
            components.set(fillLight)
        }
        val rimLight = PointLightComponent(
            color = Color4(0.55f, 0.86f, 1.0f, 1.0f),
            intensity = 0f,
            attenuationRadius = 0.60f,
        )
        val rimLightEntity = Entity().apply {
            components.set(
                TransformComponent().apply {
                    setPosition(Vector3(0.06f, 0.14f, -0.15f))
                },
            )
            components.set(rimLight)
        }
        rootEntity.addChild(keyLightEntity)
        rootEntity.addChild(fillLightEntity)
        rootEntity.addChild(rimLightEntity)
        children += keyLightEntity
        children += fillLightEntity
        children += rimLightEntity

        return StageLockOrbRig(
            rootEntity = rootEntity,
            childEntities = children,
            outerGlassMaterial = outerGlassMat,
            innerGlassMaterial = innerGlassMat,
            keyLight = keyLight,
            fillLight = fillLight,
            rimLight = rimLight,
            ownedMeshes = meshes,
            ownedMaterials = materials,
        )
    }

    /**
     * Generates a smooth 3D tubular U-shaped padlock shackle centered at X=0, Z=0
     * sized for the compact 8.8cm crystal orb (`y = 0.0025m .. 0.0252m`).
     */
    private fun createShackleMesh(
        pathSamples: Int = 32,
        ringSegments: Int = 18,
        archRadius: Float = 0.0102f,
        archCenterY: Float = 0.0118f,
        legBottomY: Float = 0.0025f,
        tubeRadius: Float = 0.0032f,
    ): MeshResource {
        val spineCount = pathSamples + 1
        val cols = ringSegments + 1
        val vertexCount = spineCount * cols
        val indexCount = pathSamples * ringSegments * 6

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
                    center = Vector3(0f, 0.013f, 0f),
                    halfExtent = Vector3(archRadius + tubeRadius, 0.015f, tubeRadius),
                ),
            )
            .addSubMesh(0, indexCount, 0, "shackle")

        val descriptor = builder.build()
        builder.close()
        val rawMesh = RawMesh.create(descriptor)
        rawMesh.populateVertexBuffer(0) { buffer ->
            writeShackleVertices(
                buffer = buffer,
                pathSamples = pathSamples,
                ringSegments = ringSegments,
                archRadius = archRadius,
                archCenterY = archCenterY,
                legBottomY = legBottomY,
                tubeRadius = tubeRadius,
            )
            true
        }
        rawMesh.populateIndicesBuffer { buffer ->
            writeShackleIndices(buffer, pathSamples, ringSegments)
            true
        }
        return MeshResource.createWithRawMesh(rawMesh, "FntvLockShackle3D")
    }

    internal fun writeShackleVertices(
        buffer: ByteBuffer,
        pathSamples: Int,
        ringSegments: Int,
        archRadius: Float = 0.0102f,
        archCenterY: Float = 0.0118f,
        legBottomY: Float = 0.0025f,
        tubeRadius: Float = 0.0032f,
    ) {
        val legLen = (archCenterY - legBottomY).coerceAtLeast(0.001f)
        val archLen = (PI * archRadius).toFloat()
        val totalLen = 2f * legLen + archLen

        var vertex = 0
        for (i in 0..pathSamples) {
            val s = totalLen * i / pathSamples
            val cx: Float
            val cy: Float
            val tx: Float
            val ty: Float
            when {
                s < legLen -> {
                    cx = -archRadius
                    cy = legBottomY + s
                    tx = 0f
                    ty = 1f
                }
                s <= legLen + archLen -> {
                    val angle = PI * (1.0 - (s - legLen) / archLen)
                    cx = (archRadius * cos(angle)).toFloat()
                    cy = archCenterY + (archRadius * sin(angle)).toFloat()
                    tx = sin(angle).toFloat()
                    ty = (-cos(angle)).toFloat()
                }
                else -> {
                    cx = archRadius
                    cy = archCenterY - (s - legLen - archLen)
                    tx = 0f
                    ty = -1f
                }
            }
            val n1x = -ty
            val n1y = tx
            val v = i.toFloat() / pathSamples

            for (j in 0..ringSegments) {
                val phi = 2.0 * PI * j / ringSegments
                val cosP = cos(phi).toFloat()
                val sinP = sin(phi).toFloat()
                val nx = n1x * cosP
                val ny = n1y * cosP
                val nz = sinP
                val offset = vertex * STRIDE
                buffer.putFloat(offset + OFF_POS, cx + tubeRadius * nx)
                buffer.putFloat(offset + OFF_POS + 4, cy + tubeRadius * ny)
                buffer.putFloat(offset + OFF_POS + 8, tubeRadius * nz)
                buffer.putFloat(offset + OFF_NRM, nx)
                buffer.putFloat(offset + OFF_NRM + 4, ny)
                buffer.putFloat(offset + OFF_NRM + 8, nz)
                buffer.putFloat(offset + OFF_UV, j.toFloat() / ringSegments)
                buffer.putFloat(offset + OFF_UV + 4, v)
                vertex++
            }
        }
    }

    internal fun writeShackleIndices(
        buffer: ByteBuffer,
        pathSamples: Int,
        ringSegments: Int,
    ) {
        val cols = ringSegments + 1
        for (i in 0 until pathSamples) {
            val row0 = i * cols
            val row1 = (i + 1) * cols
            for (j in 0 until ringSegments) {
                val i00 = (row0 + j).toShort()
                val i01 = (row0 + j + 1).toShort()
                val i10 = (row1 + j).toShort()
                val i11 = (row1 + j + 1).toShort()
                // Outward-wound triangles (CCW when viewed from outside the tube).
                buffer.putShort(i00)
                buffer.putShort(i01)
                buffer.putShort(i10)
                buffer.putShort(i01)
                buffer.putShort(i11)
                buffer.putShort(i10)
            }
        }
    }
}
