package com.qiaokes.fntv.spatial.domain.model

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * A selectable viewing position inside an [ImmersiveEnvironment].
 *
 * Coordinates are in **Room Local Space** (right-handed Y-up meters, +X right,
 * +Y up, -Z toward the cinema screen), matching the exported glTF `.glb` scenes 1:1.
 *
 * [rootYawDegrees] rotates the environment root around +Y so the viewer's natural
 * forward (-Z) Stage gaze aligns with the seat's intended sightline.
 */
data class ImmersiveSeat(
    val id: String,
    val label: String,
    val badge: String,
    val description: String,
    val eyeX: Float,
    val eyeY: Float,
    val eyeZ: Float,
    val rootYawDegrees: Float = 0f,
)

/**
 * Architectural cinema screen slot inside an [ImmersiveEnvironment] (Room Local Space).
 * When [curveRadius] > 0, the screen curves along a vertical cylinder centered at
 * `(centerX, centerY, curveCenterZ)` whose apex faces +Z at `centerZ = curveCenterZ - curveRadius`.
 */
data class ImmersiveScreenSpec(
    val centerX: Float,
    val centerY: Float,
    val centerZ: Float,
    val maxWidth: Float,
    val maxHeight: Float,
    val curveRadius: Float = 0f,
    val curveCenterZ: Float = 0f,
) {
    /** Fits a video with [aspect] inside [maxWidth] x [maxHeight] with zero distortion. */
    fun fitVideoSize(aspect: Float): Pair<Float, Float> {
        val safeAspect = aspect.takeIf { it.isFinite() && it > 0.1f }?.coerceIn(0.4f, 4.0f) ?: (16f / 9f)
        val frameAspect = maxWidth / maxHeight
        return if (safeAspect >= frameAspect) {
            maxWidth to (maxWidth / safeAspect)
        } else {
            (maxHeight * safeAspect) to maxHeight
        }
    }
}

/**
 * Stage exposure, light colours and falloff for the exported room and its linear HDR probe.
 */
data class ImmersiveLightingProfile(
    /** APK assets-relative 2:1 equirectangular `.hdr` IBL probe, or null for pure black void. */
    val iblAssetPath: String?,
    /** Base `StageEnvironmentLightingComponent.intensityExponent` at `immersiveEnvBrightness = 1.0`. */
    val iblBaseExponent: Float,
    /** Primary shadow-free architectural directional key light (lux) at brightness = 1.0 (0 = off). */
    val keyLightLux: Float,
    val keyColorR: Float,
    val keyColorG: Float,
    val keyColorB: Float,
    val keyDirX: Float,
    val keyDirY: Float,
    val keyDirZ: Float,
    /** Secondary shadow-free twilight/sconce directional rim light (lux) at brightness = 1.0 (0 = off). */
    val rimLightLux: Float,
    val rimColorR: Float,
    val rimColorG: Float,
    val rimColorB: Float,
    val rimDirX: Float,
    val rimDirY: Float,
    val rimDirZ: Float,
    /**
     * When true, the live movie-screen light uses a zero-cluster shadow-free `DirectionalLight`
     * angled from the screen into the room (`+Z`, dynamically yaw-steered by Left/Right film luminance)
     * — saving ~2ms/frame vs punctual cluster lights while keeping full real-time GGX specular & normal response!
     * When false (Void Cinema), uses a bounded `SpotLight` so floor illumination falls off to `#000000`
     * strictly inside the floor perimeter.
     */
    val screenUsesDirectionalLight: Boolean,
    /** Peak lux (when directional) or lumens (when spotlight) of the live movie-screen light. */
    val screenPeakIntensity: Float,
    /** Tightly bounded attenuation radius (meters) when using a SpotLight. */
    val screenLightRadius: Float,
    /** Inner & outer cone half-angles (degrees) when using a SpotLight. */
    val screenInnerAngleDeg: Float,
    val screenOuterAngleDeg: Float,
    /** Downward pitch (degrees) of the forward-pointing movie light toward floor & seating. */
    val screenPitchDownDeg: Float,
    /** Optional subtle bounded ambient floor SpotLight lumens in Void Cinema (0 in rooms with IBL). */
    val voidAmbientSpotLumens: Float = 0f,
    val voidAmbientSpotRadius: Float = 13.5f,
)

/**
 * Computed Stage-space transform (`position` + unit `quaternion`) for the
 * environment root entity so the user's eye at `(0, eyeHeight, 0)` lands
 * cleanly at the chosen [ImmersiveSeat].
 */
data class ImmersiveRootPose(
    val posX: Float,
    val posY: Float,
    val posZ: Float,
    val qx: Float,
    val qy: Float,
    val qz: Float,
    val qw: Float,
) {
    /** Transforms a Room Local Space point into Stage Space (used for verification & audio). */
    fun roomToStage(rx: Float, ry: Float, rz: Float): Triple<Float, Float, Float> {
        val tx = 2f * (qy * rz - qz * ry)
        val ty = 2f * (qz * rx - qx * rz)
        val tz = 2f * (qx * ry - qy * rx)
        val x = rx + qw * tx + qy * tz - qz * ty + posX
        val y = ry + qw * ty + qz * tx - qx * tz + posY
        val z = rz + qw * tz + qx * ty - qy * tx + posZ
        return Triple(x, y, z)
    }
}

/**
 * Computes the exact Stage transform for `environmentRootEntity` so that
 * `seat.(eyeX, eyeY, eyeZ)` maps to `(anchor.anchorX, anchor.eyeY, anchor.anchorZ)`
 * after rotating around `+Y` by `anchor.yawRad + seat.rootYawDegrees`.
 */
fun computeImmersiveRootPose(
    seat: ImmersiveSeat,
    anchor: StageAnchorPose,
): ImmersiveRootPose {
    val rad = anchor.yawRad + (seat.rootYawDegrees.toDouble() * PI / 180.0).toFloat()
    val c = cos(rad)
    val s = sin(rad)
    val rotatedEyeX = seat.eyeX * c + seat.eyeZ * s
    val rotatedEyeZ = -seat.eyeX * s + seat.eyeZ * c
    val half = rad * 0.5f
    return ImmersiveRootPose(
        posX = anchor.anchorX - rotatedEyeX,
        posY = anchor.eyeY - seat.eyeY,
        posZ = anchor.anchorZ - rotatedEyeZ,
        qx = 0f,
        qy = sin(half),
        qz = 0f,
        qw = cos(half),
    )
}

/**
 * Computes the exact Stage transform for `environmentRootEntity` so that
 * `seat.(eyeX, eyeY, eyeZ)` maps to Stage `(0, stageEyeHeight, 0)` after
 * applying `rootYawDegrees` around +Y.
 */
fun computeImmersiveRootPose(
    seat: ImmersiveSeat,
    stageEyeHeight: Float = VrHudPosition.EYE_HEIGHT,
): ImmersiveRootPose = computeImmersiveRootPose(seat, StageAnchorPose(eyeY = stageEyeHeight))

/**
 * Built-in photorealistic real-time PBR immersive cinema environments.
 * Order defines the default fallback: [IMAX_THEATER] is the first environment.
 */
enum class ImmersiveEnvironment(
    val id: String,
    val title: String,
    val subtitle: String,
    val tag: String,
    val glbAssetPath: String,
    val screen: ImmersiveScreenSpec,
    val lighting: ImmersiveLightingProfile,
    val seats: List<ImmersiveSeat>,
    val defaultSeatId: String,
) {
    IMAX_THEATER(
        id = "imax_theater",
        title = "IMAX 巨幕影院",
        subtitle = "15.6 米弧形巨幕 · 红绒帷幕 · 阶梯影厅",
        tag = "巨幕厅",
        glbAssetPath = "environments/imax_theater.glb",
        screen = ImmersiveScreenSpec(
            centerX = 0f,
            centerY = 5.50f,
            centerZ = -10.60f,
            maxWidth = 15.6f,
            maxHeight = 8.78f,
            curveRadius = 24.0f,
            curveCenterZ = 13.40f,
        ),
        lighting = ImmersiveLightingProfile(
            iblAssetPath = "environments/imax_ibl.hdr",
            iblBaseExponent = 10.48f,
            keyLightLux = 580f,
            keyColorR = 1.00f,
            keyColorG = 0.80f,
            keyColorB = 0.54f,
            keyDirX = 0.14f,
            keyDirY = -0.92f,
            keyDirZ = 0.36f,
            rimLightLux = 0f,
            rimColorR = 1.00f,
            rimColorG = 0.64f,
            rimColorB = 0.28f,
            rimDirX = -0.78f,
            rimDirY = -0.52f,
            rimDirZ = -0.35f,
            screenUsesDirectionalLight = true,
            screenPeakIntensity = 1_550f,
            screenLightRadius = 21.0f,
            screenInnerAngleDeg = 46f,
            screenOuterAngleDeg = 76f,
            screenPitchDownDeg = 16f,
        ),
        seats = listOf(
            ImmersiveSeat(
                id = "imax_center",
                label = "皇帝位",
                badge = "第 6 排 · 黄金居中",
                description = "从中排正对弧形银幕，视野两侧能看到红绒帷幕和壁灯",
                eyeX = 0.0f,
                eyeY = 4.395f,
                eyeZ = 3.70f,
                rootYawDegrees = 0f,
            ),
            ImmersiveSeat(
                id = "imax_front",
                label = "前排震撼",
                badge = "第 3 排 · 贴幕仰望",
                description = "靠近银幕下沿，略微抬头就能让画面铺满视野",
                eyeX = 0.0f,
                eyeY = 2.46f,
                eyeZ = -0.74f,
                rootYawDegrees = 0f,
            ),
            ImmersiveSeat(
                id = "imax_back",
                label = "后排全景",
                badge = "第 9 排 · 纵览影厅",
                description = "从高处越过层层椅背，能同时看到整块银幕和两侧的阶梯灯",
                eyeX = 0.0f,
                eyeY = 6.60f,
                eyeZ = 8.14f,
                rootYawDegrees = 0f,
            ),
            ImmersiveSeat(
                id = "imax_vip_side",
                label = "侧翼贵宾",
                badge = "第 7 排 · 右翼高座",
                description = "从右侧斜看弧形银幕，近处的扶手和远处的台阶都清晰可见",
                eyeX = 4.70f,
                eyeY = 5.10f,
                eyeZ = 5.18f,
                rootYawDegrees = -15f,
            ),
        ),
        defaultSeatId = "imax_center",
    ),

    HIGH_RISE_CINEMA(
        id = "high_rise_cinema",
        title = "高空私人影院",
        subtitle = "维港夜景 · 胡桃木格栅 · 208 英寸银幕",
        tag = "云端私宅",
        glbAssetPath = "environments/penthouse_cinema.glb",
        screen = ImmersiveScreenSpec(
            centerX = 0f,
            centerY = 1.82f,
            centerZ = -5.04f,
            maxWidth = 4.60f,
            maxHeight = 2.59f,
            curveRadius = 0f,
            curveCenterZ = 0f,
        ),
        lighting = ImmersiveLightingProfile(
            iblAssetPath = "environments/penthouse_ibl.hdr",
            iblBaseExponent = 9.92f,
            keyLightLux = 720f,
            keyColorR = 1.00f,
            keyColorG = 0.84f,
            keyColorB = 0.66f,
            keyDirX = -0.22f,
            keyDirY = -0.88f,
            keyDirZ = 0.42f,
            rimLightLux = 0f,
            rimColorR = 0.48f,
            rimColorG = 0.72f,
            rimColorB = 1.00f,
            rimDirX = 0.88f,
            rimDirY = -0.36f,
            rimDirZ = 0.30f,
            screenUsesDirectionalLight = true,
            screenPeakIntensity = 1_850f,
            screenLightRadius = 9.5f,
            screenInnerAngleDeg = 46f,
            screenOuterAngleDeg = 76f,
            screenPitchDownDeg = 20f,
        ),
        seats = listOf(
            ImmersiveSeat(
                id = "ph_sofa_center",
                label = "主沙发 C 位",
                badge = "皮质沙发 · 黄金居中",
                description = "坐在皮沙发中央，正对银幕，左手边是落地窗外的城市夜景",
                eyeX = 0.10f,
                eyeY = 1.18f,
                eyeZ = 0.35f,
                rootYawDegrees = 0f,
            ),
            ImmersiveSeat(
                id = "ph_window_lounge",
                label = "靠窗观景位",
                badge = "临窗躺椅 · 俯瞰夜景",
                description = "从窗边躺椅斜看银幕，向左转头就能看到维港船灯和夜色中的楼群",
                eyeX = -2.62f,
                eyeY = 1.16f,
                eyeZ = -0.68f,
                rootYawDegrees = 22f,
            ),
            ImmersiveSeat(
                id = "ph_front_close",
                label = "前排沉浸位",
                badge = "近景包裹 · 贴幕观影",
                description = "靠近 208 英寸银幕，画面占据大部分视野",
                eyeX = 0.05f,
                eyeY = 1.06f,
                eyeZ = -1.95f,
                rootYawDegrees = 0f,
            ),
            ImmersiveSeat(
                id = "ph_rear_bar",
                label = "后排吧台位",
                badge = "高脚吧台 · 全景私宅",
                description = "从吧台越过沙发看向银幕，窗景和两侧音箱都在视野内",
                eyeX = 0.40f,
                eyeY = 1.56f,
                eyeZ = 3.20f,
                rootYawDegrees = 0f,
            ),
        ),
        defaultSeatId = "ph_sofa_center",
    ),

    VOID_CINEMA(
        id = "void_cinema",
        title = "纯黑影院",
        subtitle = "12.8 米悬浮巨幕 · 黑曜石地面 · 实时倒影",
        tag = "纯黑巨幕",
        glbAssetPath = "environments/void_cinema.glb",
        screen = ImmersiveScreenSpec(
            centerX = 0f,
            centerY = 3.95f,
            centerZ = -9.60f,
            maxWidth = 12.80f,
            maxHeight = 7.20f,
            curveRadius = 0f,
            curveCenterZ = 0f,
        ),
        lighting = ImmersiveLightingProfile(
            iblAssetPath = null, // Pure #000000 Micro-OLED void abyss!
            iblBaseExponent = 0f,
            keyLightLux = 0f,
            keyColorR = 1f,
            keyColorG = 1f,
            keyColorB = 1f,
            keyDirX = 0f,
            keyDirY = -1f,
            keyDirZ = 0f,
            rimLightLux = 0f,
            rimColorR = 1f,
            rimColorG = 1f,
            rimColorB = 1f,
            rimDirX = 0f,
            rimDirY = -1f,
            rimDirZ = 0f,
            screenUsesDirectionalLight = false,
            screenPeakIntensity = 4_600f,
            screenLightRadius = 17.5f,
            screenInnerAngleDeg = 42f,
            screenOuterAngleDeg = 70f,
            screenPitchDownDeg = 22f,
            voidAmbientSpotLumens = 82f,
            voidAmbientSpotRadius = 14.0f,
        ),
        seats = listOf(
            ImmersiveSeat(
                id = "void_center",
                label = "黄金居中",
                badge = "标准距离 · 巨幕全览",
                description = "正对悬浮银幕，画面下方留有一片柔和的彩色倒影",
                eyeX = 0.0f,
                eyeY = 1.65f,
                eyeZ = 1.60f,
                rootYawDegrees = 0f,
            ),
            ImmersiveSeat(
                id = "void_close",
                label = "贴幕巨幕",
                badge = "近距环抱 · 满眼震撼",
                description = "近距离看巨幕，减少画面四周的黑色留白",
                eyeX = 0.0f,
                eyeY = 1.55f,
                eyeZ = -2.00f,
                rootYawDegrees = 0f,
            ),
            ImmersiveSeat(
                id = "void_far",
                label = "后排全景",
                badge = "从容远观 · 宽阔地面",
                description = "退到后方，完整看见银幕边缘和逐渐融入黑暗的地面反光",
                eyeX = 0.0f,
                eyeY = 1.85f,
                eyeZ = 5.20f,
                rootYawDegrees = 0f,
            ),
            ImmersiveSeat(
                id = "void_low",
                label = "低姿贴地",
                badge = "贴近地面 · 柔和倒影",
                description = "降低视点，近看黑曜石表面随影片明暗变化的倒影",
                eyeX = 0.0f,
                eyeY = 0.88f,
                eyeZ = -0.20f,
                rootYawDegrees = 0f,
            ),
        ),
        defaultSeatId = "void_center",
    );

    fun seatById(seatId: String?): ImmersiveSeat =
        seats.firstOrNull { it.id == seatId } ?: seats.first { it.id == defaultSeatId }

    companion object {
        val DEFAULT: ImmersiveEnvironment = entries.first()

        fun fromStored(stored: String?): ImmersiveEnvironment {
            if (stored.isNullOrBlank()) return DEFAULT
            return entries.firstOrNull { it.id == stored || it.name == stored } ?: DEFAULT
        }
    }
}
