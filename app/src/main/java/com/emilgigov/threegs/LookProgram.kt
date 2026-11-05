package com.emilgigov.threegs

import android.opengl.GLES11Ext
import android.opengl.GLES30
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * The film-look shader. The same source renders the live viewfinder (external OES camera texture)
 * and the full-resolution photo (plain 2D texture), so what you frame is what you get.
 */
class LookProgram(private val external: Boolean) {

    /** Per-draw frame description. Positions are in frame space: (0,0) top-left, (1,1) bottom-right. */
    class Frame(
        val texMatrix: FloatArray,
        val cropOffset: FloatArray,
        val cropScale: FloatArray,
        val widthPx: Float,
        val heightPx: Float,
        val grainPx: Float,
        val grainGain: Float,
        val seed: Float,
        val flipY: Boolean,
    )

    private val program: Int
    private val aPos: Int
    private val uniforms = HashMap<String, Int>()
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0)
    }

    init {
        val fragment = FRAGMENT
            .replace("#EXT#", if (external) "#extension GL_OES_EGL_image_external_essl3 : require" else "")
            .replace("SAMPLER", if (external) "samplerExternalOES" else "sampler2D")
        program = link(compile(GLES30.GL_VERTEX_SHADER, VERTEX), compile(GLES30.GL_FRAGMENT_SHADER, fragment))
        aPos = GLES30.glGetAttribLocation(program, "aPos")
    }

    private fun u(name: String) = uniforms.getOrPut(name) { GLES30.glGetUniformLocation(program, name) }

    fun draw(texture: Int, look: Look, f: Frame) {
        GLES30.glUseProgram(program)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(if (external) GLES11Ext.GL_TEXTURE_EXTERNAL_OES else GLES30.GL_TEXTURE_2D, texture)
        GLES30.glUniform1i(u("uTex"), 0)
        GLES30.glUniformMatrix4fv(u("uSt"), 1, false, f.texMatrix, 0)
        GLES30.glUniform2fv(u("uCropOff"), 1, f.cropOffset, 0)
        GLES30.glUniform2fv(u("uCropScale"), 1, f.cropScale, 0)
        GLES30.glUniform1f(u("uFlipY"), if (f.flipY) -1f else 1f)
        GLES30.glUniform1f(u("uAspect"), f.widthPx / f.heightPx)
        GLES30.glUniform2f(u("uFramePx"), f.widthPx, f.heightPx)
        GLES30.glUniform1f(u("uGrainPx"), f.grainPx)
        GLES30.glUniform1f(u("uGrainAmt"), look.grain * f.grainGain)
        GLES30.glUniform1f(u("uGrainChroma"), look.grainChroma)
        GLES30.glUniform1f(u("uSeed"), f.seed)
        GLES30.glUniform1f(u("uMono"), if (look.mono) 1f else 0f)
        GLES30.glUniform3fv(u("uMonoMix"), 1, look.monoMix, 0)
        GLES30.glUniform3fv(u("uGain"), 1, look.gain, 0)
        GLES30.glUniform1f(u("uSat"), look.saturation)
        GLES30.glUniform1f(u("uContrast"), look.contrast)
        GLES30.glUniform3fv(u("uShadowTint"), 1, look.shadowTint, 0)
        GLES30.glUniform3fv(u("uHighTint"), 1, look.highlightTint, 0)
        GLES30.glUniform1f(u("uFade"), look.fade)
        GLES30.glUniform1f(u("uHighCap"), look.highlightCap)
        GLES30.glUniform1f(u("uHalation"), look.halation)
        GLES30.glUniform1f(u("uHalRadius"), 0.006f)
        GLES30.glUniform1f(u("uVignette"), look.vignette)
        GLES30.glUniform1f(u("uSoft"), look.softness)
        GLES30.glUniform1f(u("uSharpen"), look.sharpen)
        GLES30.glUniform3fv(u("uVigTint"), 1, look.vignetteTint, 0)

        GLES30.glEnableVertexAttribArray(aPos)
        GLES30.glVertexAttribPointer(aPos, 2, GLES30.GL_FLOAT, false, 0, quad)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(aPos)
    }

    fun release() = GLES30.glDeleteProgram(program)

    private fun compile(type: Int, src: String): Int {
        val s = GLES30.glCreateShader(type)
        GLES30.glShaderSource(s, src)
        GLES30.glCompileShader(s)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) error("shader compile failed: " + GLES30.glGetShaderInfoLog(s))
        return s
    }

    private fun link(vs: Int, fs: Int): Int {
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, vs)
        GLES30.glAttachShader(p, fs)
        GLES30.glLinkProgram(p)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) error("program link failed: " + GLES30.glGetProgramInfoLog(p))
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        return p
    }

    companion object {
        private const val VERTEX = """#version 300 es
in vec2 aPos;
uniform float uFlipY;
out vec2 vPos;
void main() {
    vPos = vec2(aPos.x * 0.5 + 0.5, 0.5 - aPos.y * 0.5);
    gl_Position = vec4(aPos.x, aPos.y * uFlipY, 0.0, 1.0);
}
"""

        private const val FRAGMENT = """#version 300 es
#EXT#
precision highp float;
uniform SAMPLER uTex;
uniform mat4 uSt;
uniform vec2 uCropOff;
uniform vec2 uCropScale;
uniform float uAspect;
uniform vec2 uFramePx;
uniform float uGrainPx;
uniform float uGrainAmt;
uniform float uGrainChroma;
uniform float uSeed;
uniform float uMono;
uniform vec3 uMonoMix;
uniform vec3 uGain;
uniform float uSat;
uniform float uContrast;
uniform vec3 uShadowTint;
uniform vec3 uHighTint;
uniform float uFade;
uniform float uHighCap;
uniform float uHalation;
uniform float uHalRadius;
uniform float uVignette;
uniform float uSoft;
uniform float uSharpen;
uniform vec3 uVigTint;
in vec2 vPos;
out vec4 outColor;

vec3 sampleAt(vec2 p) {
    vec2 q = uCropOff + clamp(p, 0.0, 1.0) * uCropScale;
    vec2 t = (uSt * vec4(q.x, 1.0 - q.y, 0.0, 1.0)).xy;
    return texture(uTex, t).rgb;
}

float luma(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }

float hash(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

float vnoise(vec2 p) {
    vec2 i = floor(p);
    vec2 f = fract(p);
    f = f * f * (3.0 - 2.0 * f);
    float a = hash(i);
    float b = hash(i + vec2(1.0, 0.0));
    float c = hash(i + vec2(0.0, 1.0));
    float d = hash(i + vec2(1.0, 1.0));
    return mix(mix(a, b, f.x), mix(c, d, f.x), f.y);
}

// Two octaves of value noise: fine grain plus softer clumps, centred on zero.
float grainAt(vec2 px, float o) {
    vec2 p = px / uGrainPx + vec2(o + uSeed * 17.0, o * 1.7 + uSeed * 29.0);
    return vnoise(p) * 0.65 + vnoise(p * 2.3 + 11.0) * 0.35 - 0.5;
}

void main() {
    vec3 c = sampleAt(vPos);
    if (uSoft > 0.0) {
        vec2 o = vec2(uSoft / uAspect, uSoft);
        c = c * 0.36 + (sampleAt(vPos + o) + sampleAt(vPos - o) + sampleAt(vPos + vec2(o.x, -o.y)) + sampleAt(vPos + vec2(-o.x, o.y))) * 0.16;
        if (uSharpen > 0.0) {
            // Unsharp mask with a wide radius over already-soft detail: bright and dark halos on edges.
            vec2 w = o * 3.0;
            vec3 b = (sampleAt(vPos + vec2(w.x, 0.0)) + sampleAt(vPos - vec2(w.x, 0.0)) + sampleAt(vPos + vec2(0.0, w.y)) + sampleAt(vPos - vec2(0.0, w.y))) * 0.25;
            c += uSharpen * (c - b);
        }
    }

    // Halation: bright areas bleed a warm red glow into their surroundings.
    if (uHalation > 0.0) {
        float h = 0.0;
        for (int i = 0; i < 8; i++) {
            float a = float(i) * 0.785398;
            vec2 o = vec2(cos(a) / uAspect, sin(a)) * uHalRadius;
            h += smoothstep(0.72, 1.0, luma(sampleAt(vPos + o)));
            h += smoothstep(0.72, 1.0, luma(sampleAt(vPos + o * 2.2)));
        }
        c += uHalation * (h / 16.0) * vec3(1.0, 0.38, 0.14);
    }

    c *= uGain;
    if (uMono > 0.5) c = vec3(dot(c, uMonoMix));
    float l = luma(c);
    c = mix(vec3(l), c, uSat);
    c = clamp(c, 0.0, 1.0);
    c = mix(c, c * c * (3.0 - 2.0 * c), uContrast);
    l = luma(c);
    c += uShadowTint * (1.0 - l) * (1.0 - l) + uHighTint * l * l;
    c = uFade + c * (1.0 - uFade - uHighCap);

    vec2 d = (vPos - 0.5) * vec2(uAspect, 1.0);
    float r2 = dot(d, d) / (0.25 * (uAspect * uAspect + 1.0));
    c *= 1.0 - uVignette * smoothstep(0.12, 1.0, r2) * uVigTint;

    if (uGrainAmt > 0.0) {
        vec2 px = vPos * uFramePx;
        float g = grainAt(px, 0.0);
        vec3 gc = vec3(g);
        if (uGrainChroma > 0.0) gc = mix(gc, vec3(g, grainAt(px, 37.0), grainAt(px, 71.0)), uGrainChroma);
        l = luma(c);
        // Strongest in the shadows and midtones, quieter in deep black and bright highlights.
        float w = clamp(1.0 - pow(abs(l - 0.42) * 1.72, 1.6), 0.25, 1.0);
        c += gc * uGrainAmt * 2.2 * w;
    }

    outColor = vec4(clamp(c, 0.0, 1.0), 1.0);
}
"""
    }
}
