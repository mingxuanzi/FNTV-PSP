package com.qiaokes.fntv.spatial.ui.player.stereo2d3d

import android.opengl.GLES11Ext
import android.opengl.GLES30
import com.qiaokes.fntv.spatial.domain.model.Stereo3DLevel

/**
 * Continuous stereo for photographed material. Given the stabilized DA3 depth,
 * build a pair of order-preserving horizontal maps. Each output pixel looks up
 * one position in the original video, so there are no holes to paint over.
 *
 * The two model-sized scratch targets belong to the renderer. They are shared
 * with the mutually exclusive animation pipeline. D0 history is read-only.
 */
internal class CinemaStereoPass(
    compile: (String, String) -> Int,
    private val drawQuad: (Int) -> Unit,
    private val tempFbo: Int,
    private val tempTex: Int,
    private val refinedFbo: Int,
    private val refinedTex: Int,
    private val fieldWidth: Int = DepthAnythingEstimator.MODEL_SIZE,
    private val fieldHeight: Int = DepthAnythingEstimator.MODEL_SIZE,
) {
    private val bound = compile(Stereo2D3DRenderer.QUAD_VERTEX_SHADER, BOUND_FS)
    private val inverse = compile(Stereo2D3DRenderer.QUAD_VERTEX_SHADER, INVERSE_FS)
    private val video = compile(Stereo2D3DRenderer.QUAD_VERTEX_SHADER, VIDEO_FS)
    private val stepLoc = GLES30.glGetUniformLocation(bound, "uStep")
    private val slopeLoc = GLES30.glGetUniformLocation(bound, "uSlope")
    private val shiftLoc = GLES30.glGetUniformLocation(inverse, "uMaxShift")
    private val convergenceLoc = GLES30.glGetUniformLocation(inverse, "uConvergence")
    private val videoShift = uniform("uMaxShift")
    private val eyeWidth = uniform("uEyeWidth")
    private val useRgb = uniform("uUseTex2D")
    private val stMatrix = uniform("uStMatrix")
    private val toneMap = uniform("uToneMapMode")
    private val brightness = uniform("uBrightness")
    private val reveal = uniform("uRevealProgress")
    private val hdr = uniform("uHdrContent")
    private val hdrBrightness = uniform("uHdrBrightness")
    private val saturation = uniform("uVideoSaturation")
    private val contrast = uniform("uVideoContrast")
    private val clip = uniform("uHighNitsClip")

    private var cachedVersion = -1L
    private var cachedShift = -1f
    private var cachedConvergence = -1f
    private var cachedAspect = -1f

    init {
        // All three programs read their field from texture unit zero.
        GLES30.glUseProgram(video)
        GLES30.glUniform1i(uniform("uVideoTex2D"), 1)
        GLES30.glUniform1i(uniform("uVideoTex"), 2)
        GLES30.glUniform1i(uniform("uApplyLook"), 1)
    }

    private fun uniform(name: String) = GLES30.glGetUniformLocation(video, name)

    private fun field(target: Int, texture: Int) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, target)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
    }

    private fun buildMaps(stable: Int, version: Long, shift: Float, convergence: Float, aspect: Float) {
        if (cachedVersion == version && cachedShift == shift &&
            cachedConvergence == convergence && cachedAspect == aspect
        ) return

        GLES30.glViewport(0, 0, fieldWidth, fieldHeight)
        GLES30.glUseProgram(bound)
        // Express both slope limits in displayed pixels. ZipDepth's rectangular
        // grid and DA3's square grid must give the same on-screen warp bounds.
        field(tempFbo, stable)
        GLES30.glUniform2f(stepLoc, 0f, 1f / fieldHeight)
        GLES30.glUniform1f(slopeLoc, maxOf(1f / 48f, 0.38f / (shift * fieldHeight * aspect)))
        drawQuad(bound)
        field(refinedFbo, tempTex)
        GLES30.glUniform2f(stepLoc, 1f / fieldWidth, 0f)
        GLES30.glUniform1f(slopeLoc, 0.36f / (shift * fieldWidth))
        drawQuad(bound)

        // Reuse the first target for signed left/right offsets. The inverse
        // depends on strength and convergence even if the video is paused.
        field(tempFbo, refinedTex)
        GLES30.glUseProgram(inverse)
        GLES30.glUniform1f(shiftLoc, shift)
        GLES30.glUniform1f(convergenceLoc, convergence)
        drawQuad(inverse)
        cachedVersion = version
        cachedShift = shift
        cachedConvergence = convergence
        cachedAspect = aspect
    }

    fun render(
        stable: Int,
        version: Long,
        level: Stereo3DLevel,
        effectiveShift: Float,
        width: Int,
        height: Int,
        rgbTex: Int,
        oesTex: Int,
        transform: FloatArray,
        tm: ToneMapMode = ToneMapMode.NONE,
        gain: Float = 1f,
        wipe: Float = -1f,
        hdrContent: Boolean = false,
        hdrGain: Float = 0.5f,
        videoSaturation: Float = 0.5f,
        videoContrast: Float = 0.5f,
        highNitsClip: Int = 0,
        outputFbo: Int = 0,
    ) {
        val eyeW = width * 0.5f
        val shift = if (effectiveShift > 0.00025f) effectiveShift else 0f
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        if (shift > 0f) {
            buildMaps(stable, version, shift, level.convergence, eyeW / height.coerceAtLeast(1))
        }
        field(outputFbo, tempTex)
        GLES30.glViewport(0, 0, width, height)
        GLES30.glUseProgram(video)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, if (rgbTex != 0) rgbTex else refinedTex)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES30.glUniform1i(useRgb, if (rgbTex != 0) 1 else 0)
        GLES30.glUniformMatrix4fv(stMatrix, 1, false, transform, 0)
        GLES30.glUniform1f(videoShift, shift)
        GLES30.glUniform1f(eyeWidth, eyeW)
        GLES30.glUniform1i(toneMap, tm.uniformValue)
        GLES30.glUniform1f(brightness, gain)
        GLES30.glUniform1f(reveal, wipe)
        GLES30.glUniform1i(hdr, if (hdrContent) 1 else 0)
        GLES30.glUniform1f(hdrBrightness, hdrGain)
        GLES30.glUniform1f(saturation, videoSaturation)
        GLES30.glUniform1f(contrast, videoContrast)
        GLES30.glUniform1i(clip, highNitsClip)
        drawQuad(video)
    }

    fun release() {
        GLES30.glDeleteProgram(bound)
        GLES30.glDeleteProgram(inverse)
        GLES30.glDeleteProgram(video)
    }

    private companion object {
        const val BOUND_FS = """#version 300 es
precision highp float;
in vec2 vTexCoord;
out vec4 fragColor;
uniform highp sampler2D uField;
uniform vec2 uStep;
uniform float uSlope;

// For depth in [0,1], samples farther than 1/uSlope cannot tighten either
// envelope. Both are uSlope-Lipschitz, as is their weighted average. Thus
// x +/- disparity remains strictly increasing even at a hard depth step.
// Bias towards the near surface to keep its rim attached to the subject.

void main() {
    float z = texture(uField, vTexCoord).r;
    vec2 bounds = vec2(z, -z);
    for (int i = 1; i <= 48; i++) {
        float cost = float(i) * uSlope;
        if (cost >= 1.0) break;
        vec2 delta = float(i) * uStep;
        float lo = texture(uField, vTexCoord - delta).r;
        float hi = texture(uField, vTexCoord + delta).r;
        bounds = max(bounds, vec2(max(lo, hi), -min(lo, hi)) - cost);
    }
    fragColor = vec4(mix(-bounds.y, bounds.x, 0.79), 0.0, 0.0, 1.0);
}
"""

        const val INVERSE_FS = """#version 300 es
precision highp float;
in vec2 vTexCoord;
out vec4 fragColor;
uniform highp sampler2D uField;
uniform float uMaxShift;
uniform float uConvergence;

void main() {
    float x = vTexCoord.x;
    float y = vTexCoord.y;
    vec2 k = vec2(-uMaxShift, uMaxShift);
    vec2 d = vec2(texture(uField, vTexCoord).r - uConvergence);
    // Solve both inverse maps at model resolution. With horizontal slope
    // bounded by 0.36, each iteration contracts the remaining position error.
    for (int i = 0; i < 6; i++) {
        vec2 u = x + k * d;
        d.x = texture(uField, vec2(u.x, y)).r - uConvergence;
        d.y = texture(uField, vec2(u.y, y)).r - uConvergence;
    }
    // The renderer can fall back from RGBA16F to unsigned RGBA8.
    // Split the signs so that far-plane offsets survive either format.
    fragColor = max(vec4(d, -d), vec4(0.0));
}
"""

        const val VIDEO_FS = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
in vec2 vTexCoord;
out vec4 fragColor;
uniform highp sampler2D uField;
uniform highp sampler2D uVideoTex2D;
uniform float uMaxShift;
uniform float uEyeWidth;

uniform highp samplerExternalOES uVideoTex;
uniform mat4 uStMatrix;
uniform int uUseTex2D;
uniform int uToneMapMode;
uniform float uBrightness;
uniform float uRevealProgress;
""" + Stereo2D3DRenderer.GLSL_HDR_FINALIZE + """

mediump vec3 sampleVideo(vec2 uv) {
    if (uUseTex2D != 0) return texture(uVideoTex2D, uv).rgb;
    vec2 tc = (uStMatrix * vec4(uv, 0.0, 1.0)).xy;
    return finalizeColor(texture(uVideoTex, tc).rgb, uToneMapMode);
}

vec2 mapAt(vec2 uv) {
    vec4 offsets = texture(uField, uv);
    return offsets.rg - offsets.ba;
}

// Cubic B-spline reconstruction with four bilinear taps. Smooth the
// displacement field, keeping the source pixels at video resolution.
vec2 smoothMap(vec2 uv) {
    vec2 sz = vec2(textureSize(uField, 0));
    vec2 p = uv * sz - 0.5;
    vec2 f = fract(p);
    vec2 e = 1.0 - f;
    vec2 w0 = (e * e * e) * (1.0 / 6.0);
    vec2 w3 = (f * f * f) * (1.0 / 6.0);
    vec2 w1 = (4.0 + f * f * (3.0 * f - 6.0)) * (1.0 / 6.0);
    vec2 a = w0 + w1;
    vec2 b = 1.0 - a;
    vec2 lo = (floor(p) + 0.5 - w0 / a) / sz;
    vec2 hi = (floor(p) + 1.5 + w3 / b) / sz;
    vec2 bottom = mix(mapAt(lo), mapAt(vec2(hi.x, lo.y)), b.x);
    vec2 top = mix(mapAt(vec2(lo.x, hi.y)), mapAt(hi), b.x);
    return mix(bottom, top, b.y);
}

void main() {
    bool right = vTexCoord.x >= 0.5;
    vec2 uv = vec2(2.0 * vTexCoord.x - (right ? 1.0 : 0.0), vTexCoord.y);
    if (uMaxShift <= 0.0) {
        fragColor = vec4(applyDisplayFinish(sampleVideo(uv), uBrightness), 1.0);
        return;
    }
    vec2 d = smoothMap(uv);
    float shift = (right ? d.y : -d.x) * uMaxShift;
    float border = smoothstep(0.0, 0.05, min(uv.x, 1.0 - uv.x));
    vec2 src = vec2(uv.x + shift * border, uv.y);
    // Integrate the horizontal footprint only where the warp compresses
    // the source. In flat regions both taps coincide at the native sample.
    float footprint = length(vec2(dFdx(src.x), dFdy(src.x))) * uEyeWidth;
    float extra = clamp(footprint - 1.05, 0.0, 0.94);
    vec2 offset = vec2(0.48 * extra / uEyeWidth, 0.0);
    vec3 rgb = (uUseTex2D != 0 && extra > 0.01)
        ? 0.5 * (sampleVideo(src - offset) + sampleVideo(src + offset))
        : sampleVideo(src);
    if (uRevealProgress >= 0.0) {
        rgb = blendWipeEffect(rgb, sampleVideo(uv), uv.x, uRevealProgress);
    }
    fragColor = vec4(applyDisplayFinish(rgb, uBrightness), 1.0);
}
"""
    }
}
