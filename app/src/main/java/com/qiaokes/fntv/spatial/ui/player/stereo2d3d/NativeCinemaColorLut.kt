package com.qiaokes.fntv.spatial.ui.player.stereo2d3d

import android.hardware.DataSpace
import android.opengl.GLES30
import android.opengl.GLES31

/**
 * Colour transform for native cinema surfaces larger than 4K. The decoder
 * and Stage keep the source dimensions. Compute the pointwise display transform
 * in FP32 when the look changes and interpolate its FP16 samples in hardware.
 * Time-varying dither is applied afterwards at the actual output pixel coordinates.
 *
 * All operations run on the video GL thread, including creation and disposal.
 */
internal class NativeCinemaColorLut(val yuv: Boolean = false) {
    data class Look(
        val toneMap: ToneMapMode,
        val vivid: Float,
        val darkDetail: Boolean,
        val hdr: Boolean,
        val hdrBrightness: Float,
        val contrast: Float,
        val saturation: Float,
        val highNitsClip: Int,
        val brightness: Float,
        val outputColor: CinemaColor = CinemaColor.SDR,
    )

    private var compute = 0
    private var texture = 0
    private var previous: Look? = null

    private var noiseProgram = 0
    private var noiseTile = 0
    private var phaseLocation = -1

    private fun compile(source: String): Int {
        val shader = GLES30.glCreateShader(GLES31.GL_COMPUTE_SHADER)
        val result = IntArray(1)
        try {
            GLES30.glShaderSource(shader, source)
            GLES30.glCompileShader(shader)
            GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, result, 0)
            check(result[0] != 0) { GLES30.glGetShaderInfoLog(shader) }
            val program = GLES30.glCreateProgram()
            GLES30.glAttachShader(program, shader)
            GLES30.glLinkProgram(program)
            GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, result, 0)
            if (result[0] == 0) {
                val reason = GLES30.glGetProgramInfoLog(program)
                GLES30.glDeleteProgram(program)
                error(reason)
            }
            return program
        } finally {
            GLES30.glDeleteShader(shader)
        }
    }

    private fun create() {
        compute = compile(BUILD_HEADER + (if (yuv) LIMITED_YUV else "") + BUILD)
        val result = IntArray(1)
        GLES30.glGenTextures(1, result, 0)
        texture = result[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, texture)
        GLES30.glTexStorage3D(GLES30.GL_TEXTURE_3D, 1, GLES30.GL_RGBA16F, EDGE, EDGE, EDGE)
        for (filter in intArrayOf(GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_TEXTURE_MAG_FILTER)) {
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, filter, GLES30.GL_LINEAR)
        }
        for (axis in intArrayOf(GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_TEXTURE_WRAP_R)) {
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, axis, GLES30.GL_CLAMP_TO_EDGE)
        }
        check(GLES30.glGetError() == GLES30.GL_NO_ERROR) { "Colour LUT allocation failed" }
    }

    /** Leaves the LUT bound on unit 6. Unit 0 is external video and unit 7 is blue noise. */
    fun bind(look: Look) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE6)
        try {
            if (texture == 0) create() else GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, texture)
            if (look == previous) return
            GLES30.glUseProgram(compute)
            fun loc(name: String) = GLES30.glGetUniformLocation(compute, name)
            GLES30.glUniform1i(loc("uToneMapMode"), look.toneMap.uniformValue)
            GLES30.glUniform1i(loc("uOutputColor"), look.outputColor.shader)
            GLES30.glUniform1f(loc("uColorVivid"), look.vivid)
            GLES30.glUniform1i(loc("uHdrDarkDetail"), if (look.darkDetail) 1 else 0)
            GLES30.glUniform1i(loc("uApplyLook"), 1)
            GLES30.glUniform1i(loc("uHdrContent"), if (look.hdr) 1 else 0)
            GLES30.glUniform1f(loc("uHdrBrightness"), look.hdrBrightness)
            GLES30.glUniform1f(loc("uVideoContrast"), look.contrast)
            GLES30.glUniform1f(loc("uVideoSaturation"), look.saturation)
            GLES30.glUniform1i(loc("uHighNitsClip"), look.highNitsClip)
            GLES30.glUniform1f(loc("uBrightness"), look.brightness)
            if (previous != null) GLES31.glMemoryBarrier(GLES31.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT)
            GLES31.glBindImageTexture(0, texture, 0, true, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
            val groups = (EDGE + 3) / 4
            GLES31.glDispatchCompute((EDGE + 7) / 8, groups, groups)
            GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT)
            GLES31.glBindImageTexture(0, 0, 0, true, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
            check(GLES30.glGetError() == GLES30.GL_NO_ERROR) { "Colour LUT compute failed" }
            previous = look
        } finally {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        }
    }

    /**
     * One TPDF evaluation for each of the 4,096 distinct mask positions, instead
     * of three fetches and six square roots for every one of 33M output pixels.
     * The film frame's phase and the per-channel shifts match the regular pass.
     * Unit 7 is the existing blue-noise mask. Unit 5 holds the signed RGB tile.
     */
    fun bindDither(phase: Float) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE5)
        try {
            if (noiseTile == 0) {
                noiseProgram = compile(NOISE)
                phaseLocation = GLES30.glGetUniformLocation(noiseProgram, "uNoisePhase")
                val id = IntArray(1)
                GLES30.glGenTextures(1, id, 0)
                noiseTile = id[0]
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, noiseTile)
                GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_RGBA16F, 64, 64)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
                check(GLES30.glGetError() == GLES30.GL_NO_ERROR) { "Cinema noise tile allocation failed" }
            } else {
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, noiseTile)
                GLES31.glMemoryBarrier(GLES31.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT)
            }
            GLES30.glUseProgram(noiseProgram)
            GLES30.glUniform1f(phaseLocation, phase)
            GLES31.glBindImageTexture(0, noiseTile, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
            GLES31.glDispatchCompute(8, 8, 1)
            GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT)
            GLES31.glBindImageTexture(0, 0, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
        } finally {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        }
    }

    fun release() {
        if (noiseTile != 0) GLES30.glDeleteTextures(1, intArrayOf(noiseTile), 0)
        if (noiseProgram != 0) GLES30.glDeleteProgram(noiseProgram)
        noiseTile = 0
        noiseProgram = 0
        phaseLocation = -1
        if (texture != 0) GLES30.glDeleteTextures(1, intArrayOf(texture), 0)
        if (compute != 0) GLES30.glDeleteProgram(compute)
        texture = 0
        compute = 0
        previous = null
    }

    companion object {
        // Include both endpoints of all 128 intervals. Sample texel centres, including
        // at exact black/white, so panel blacks don't pick up neighbouring light.
        private const val EDGE = 129
        // Use the matrix of the frame that is actually bound, never the original
        // file's tags. A transcode, SDR compatibility output or full-range buffer
        // may have completely different code values.
        internal fun supportsLimitedYuv(space: Int, mode: ToneMapMode, bitDepth: Int): Boolean {
            if (bitDepth != 10) return false
            val transfer = when (mode) {
                ToneMapMode.PQ_BT2020 -> DataSpace.TRANSFER_ST2084
                ToneMapMode.HLG_BT2020 -> DataSpace.TRANSFER_HLG
                else -> return false
            }
            return space == (DataSpace.STANDARD_BT2020 or DataSpace.RANGE_LIMITED or transfer)
        }

        // Keep all 128 luma intervals. Concentrate the two chroma axes around
        // neutral where most PQ samples are. The border redirects saturated
        // colours and out-of-range codes to the original full-precision math.
        // Both coordinate maps are affine, so sampling needs no per-pixel divide.
        internal const val LIMITED_YUV = """
#define CINEMA_YUV
const float chromaZoom = 4.0;
const vec3 codeScale = vec3(1023.0/876.0, vec2(1023.0/896.0 * chromaZoom));
const vec3 codeBias = vec3(-64.0/876.0, vec2(0.5 - 512.0/896.0 * chromaZoom));
vec3 bt2020Rgb(vec3 sampleYuv) {
    vec3 code = (sampleYuv * 1023.0 - vec3(64.0, 512.0, 512.0)) / vec3(876.0, 896.0, 896.0);
    return clamp(vec3(code.x + 1.4746 * code.z,
                      code.x - 0.1645531268 * code.y - 0.5713531268 * code.z,
                      code.x + 1.8814 * code.y), 0.0, 1.0);
}
"""

        private const val BUILD_HEADER = """#version 310 es
precision highp float;
layout(local_size_x=8, local_size_y=4, local_size_z=4) in;
layout(rgba16f,binding=0) writeonly uniform highp image3D outputImage;
uniform int uToneMapMode;
uniform float uBrightness;
"""
        private const val BUILD = Stereo2D3DRenderer.GLSL_DISPLAY_TRANSFORM + """
// An 8 x 4 x 4 brick with a one-texel border. Second differences
// identify steep transfer-curve and gamut boundaries once per look.
shared vec3 brick[10 * 6 * 6];

float curvature(int i, int stepSize, int p) {
    if (p <= 0 || p >= $EDGE - 1) return 0.0;
    vec3 d = abs(brick[i-stepSize] - 2.0 * brick[i] + brick[i+stepSize]);
    return max(d.r, max(d.g, d.b));
}

void main() {
    ivec3 origin = ivec3(gl_WorkGroupID * gl_WorkGroupSize) - 1;
    for (int i = int(gl_LocalInvocationIndex); i < 360; i += 128) {
        ivec3 offset = ivec3(i % 10, (i / 10) % 6, i / 60);
        vec3 raw = clamp(vec3(origin + offset) / ($EDGE.0 - 1.0), 0.0, 1.0);
#ifdef CINEMA_YUV
        raw = bt2020Rgb((raw - codeBias) / codeScale);
#endif
        brick[i] = applyVideoBrightness(finalizeColor(raw, uToneMapMode), uBrightness);
    }
    barrier();
    ivec3 p = ivec3(gl_GlobalInvocationID);
    if (any(greaterThanEqual(p, ivec3($EDGE)))) return;
    ivec3 q = ivec3(gl_LocalInvocationID) + 1;
    int i = q.x + 10 * q.y + 60 * q.z;
    float bend = curvature(i, 1, p.x) + curvature(i, 10, p.y) + curvature(i, 60, p.z);
#ifdef CINEMA_YUV
    // CLAMP_TO_EDGE guarantees that any coordinate outside the cube
    // returns a flagged sample. Keep an exactly neutral black/white cheap.
    bool chromaEdge = any(equal(p.yz, ivec2(0))) || any(equal(p.yz, ivec2($EDGE - 1)));
    bool lumaEdge = p.x == 0 || p.x == $EDGE - 1;
    if (chromaEdge || (lumaEdge && any(notEqual(p.yz, ivec2($EDGE / 2))))) bend = 32.0;
#endif
    imageStore(outputImage, p, vec4(brick[i], bend));
}
"""

        private const val NOISE = """#version 310 es
precision highp float;
layout(local_size_x=8, local_size_y=8) in;
layout(rgba16f,binding=0) writeonly uniform highp image2D tile;
layout(binding=7) uniform highp sampler2D mask;
uniform float uNoisePhase;
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    vec3 u = vec3(texelFetch(mask, p, 0).r,
                  texelFetch(mask, (p + ivec2(17, 41)) & 63, 0).r,
                  texelFetch(mask, (p + ivec2(37, 23)) & 63, 0).r);
    u = fract(u + uNoisePhase + 0.5 / 256.0);
    vec3 d = mix(sqrt(2.0 * u) - 1.0, 1.0 - sqrt(2.0 - 2.0 * u), step(0.5, u));
    imageStore(tile, p, vec4(d, 1.0));
}
"""

        internal const val SAMPLE = """
uniform highp sampler3D uColorLut;
uniform int uToneMapMode;
uniform float uBrightness;
vec3 lookupDisplayColor(vec3 raw) {
    vec3 point = raw;
#ifdef CINEMA_YUV
    point = raw * codeScale + codeBias;
#endif
    vec4 cell = texture(uColorLut, (point * ($EDGE.0 - 1.0) + 0.5) / $EDGE.0);
    // Evaluate the original FP32 transform near a knee instead of smoothing
    // sharp gamut transitions across adjacent samples of the volume.
    if (cell.a > 4.5 / 255.0) {
#ifdef CINEMA_YUV
        raw = bt2020Rgb(raw);
#endif
        return applyVideoBrightness(finalizeColor(raw, uToneMapMode), uBrightness);
    }
    return cell.rgb;
}
"""

        internal const val VERTEX = """#version 300 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aTexCoord;
uniform mat4 uStMatrix;
out vec2 vTexCoord;
void main() {
    gl_Position = vec4(aPos, 0.0, 1.0);
    vTexCoord = (uStMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
}
"""

        internal const val FINISH = """
uniform highp sampler2D uDitherTile;
vec4 cinemaDither(vec3 c) {
    if (uHighBitDepth == 1) {
        vec3 d = texelFetch(uDitherTile, (ivec2(gl_FragCoord.xy) + uNoiseOffset) & 63, 0).rgb;
        c = clamp(c + d * min(c, vec3(uDitherStep)), 0.0, 1.0);
    }
    return vec4(c, 1.0);
}
vec4 cinemaDisplay(vec3 raw) {
    return cinemaDither(lookupDisplayColor(raw));
}
"""

        private const val DISPLAY = Stereo2D3DRenderer.GLSL_DISPLAY_TRANSFORM + SAMPLE + FINISH + """
void main() {
    fragColor = cinemaDisplay(texture(uVideoTex, vTexCoord).rgb);
}
"""

        internal const val YUV_FRAGMENT = """#version 300 es
#extension GL_EXT_YUV_target : require
precision highp float;
in vec2 vTexCoord;
out vec4 fragColor;
uniform highp __samplerExternal2DY2YEXT uVideoTex;
""" + LIMITED_YUV + DISPLAY

        internal const val FRAGMENT = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
in vec2 vTexCoord;
out vec4 fragColor;
uniform highp samplerExternalOES uVideoTex;
""" + DISPLAY
    }
}
