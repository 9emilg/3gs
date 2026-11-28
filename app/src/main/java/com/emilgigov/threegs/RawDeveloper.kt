package com.emilgigov.threegs

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.opengl.GLES30
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Turns one RAW sensor frame into a picture, on the GPU and without any of the phone's image
 * processing. White balance and colour come from the capture result, so they match what the camera
 * metered. Must be used on a thread with a current GL ES 3 context.
 */
class RawDeveloper {

    private val demosaic = Pass(DEMOSAIC)
    private val finish = Pass(FINISH)
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0)
    }

    init {
        val extensions = GLES30.glGetString(GLES30.GL_EXTENSIONS) ?: ""
        require("GL_EXT_color_buffer_float" in extensions) { "GPU cannot render to float textures" }
    }

    /** Full frame in sensor orientation; the caller rotates and crops it. */
    fun develop(raw: CameraController.RawShot): Bitmap {
        val w = raw.width
        val h = raw.height
        val r = raw.result
        val c = raw.characteristics
        val gains = r.get(CaptureResult.COLOR_CORRECTION_GAINS) ?: error("no white balance in result")
        val ccm = r.get(CaptureResult.COLOR_CORRECTION_TRANSFORM) ?: error("no colour matrix in result")
        val white = (r.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL) ?: c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toFloat()
        val black = r.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL) ?: run {
            val pattern = c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
            FloatArray(4) { i -> (pattern?.getOffsetForIndex(i and 1, i shr 1) ?: 64).toFloat() }
        }
        val (cfaX, cfaY) = when (c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)) {
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> 1 to 0
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> 0 to 1
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> 1 to 1
            else -> 0 to 0
        }

        val rawTex = newTexture(GLES30.GL_NEAREST)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 2)
        raw.data.position(0)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R16UI, w, h, 0, GLES30.GL_RED_INTEGER, GLES30.GL_UNSIGNED_SHORT, raw.data)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)

        // Lens shading: the sensor is much darker and tinted towards the corners without this.
        val shadeTex = newTexture(GLES30.GL_LINEAR)
        val map = r.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)
        val mapW = map?.columnCount ?: 1
        val mapH = map?.rowCount ?: 1
        val gainsMap = FloatArray(4 * mapW * mapH) { 1f }
        map?.copyGainFactors(gainsMap, 0)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, mapW, mapH, 0, GLES30.GL_RGBA, GLES30.GL_FLOAT, FloatBuffer.wrap(gainsMap))

        val linearTex = newTexture(GLES30.GL_LINEAR)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, w, h, 0, GLES30.GL_RGBA, GLES30.GL_FLOAT, null)
        val fbo = IntArray(1)
        GLES30.glGenFramebuffers(1, fbo, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo[0])
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, linearTex, 0)
        GLES30.glViewport(0, 0, w, h)

        demosaic.use()
        bind(0, rawTex, demosaic.u("uRaw"))
        bind(1, shadeTex, demosaic.u("uShade"))
        GLES30.glUniform2i(demosaic.u("uSize"), w, h)
        GLES30.glUniform2i(demosaic.u("uMapSize"), mapW, mapH)
        GLES30.glUniform2i(demosaic.u("uCfa"), cfaX, cfaY)
        GLES30.glUniform1fv(demosaic.u("uBlack"), 4, black, 0)
        GLES30.glUniform1f(demosaic.u("uWhite"), white)
        GLES30.glUniform3f(demosaic.u("uGains"), gains.red, (gains.greenEven + gains.greenOdd) / 2f, gains.blue)
        val m = FloatArray(9) { i -> ccm.getElement(i % 3, i / 3).toFloat() }
        GLES30.glUniformMatrix3fv(demosaic.u("uCcm"), 1, true, m, 0)
        draw(demosaic)

        val outTex = newTexture(GLES30.GL_NEAREST)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, outTex, 0)

        finish.use()
        bind(0, linearTex, finish.u("uLin"))
        // The RAW stream ignores digital zoom, so it is applied here.
        GLES30.glUniform1f(finish.u("uCrop"), 1f / (r.get(CaptureResult.CONTROL_ZOOM_RATIO) ?: 1f).coerceAtLeast(1f))
        val iso = r.get(CaptureResult.SENSOR_SENSITIVITY) ?: 100

        val gain = exposureGain(raw.reference)
        Log.i(TAG, "raw gain %.2f iso %d reference %s".format(gain, iso, raw.reference != null))

        GLES30.glViewport(0, 0, w, h)
        GLES30.glUniform2f(finish.u("uTexel"), 1f / w, 1f / h)
        GLES30.glUniform1f(finish.u("uChroma"), 0.9f * ((iso - 200f) / 1400f).coerceIn(0f, 1f))
        GLES30.glUniform1f(finish.u("uGain"), gain)
        draw(finish)

        val buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glDeleteFramebuffers(1, fbo, 0)
        GLES30.glDeleteTextures(4, intArrayOf(rawTex, shadeTex, linearTex, outTex), 0)

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        buf.rewind()
        out.copyPixelsFromBuffer(buf)
        return out
    }

    /**
     * How much to brighten the linear sensor data. The sensor is exposed to protect highlights and by
     * a different amount per lens and scene, so a fixed factor over- or underexposes. The camera's own
     * JPEG of the same frame is what the viewfinder showed: the gain is chosen so the developed frame
     * is as bright as that on average, and never brighter in the highlights.
     * Expects the finish pass bound with its texture and crop set.
     */
    private fun exposureGain(reference: ByteArray?): Float {
        var targetMean = 0.44f
        var targetHigh = 0.90f
        var lo = 1.5f
        var hi = 4.5f
        val ref = reference?.let { measure(it) }
        if (ref != null) {
            targetMean = ref[0]
            targetHigh = ref[1]
            lo = 0.4f
            hi = 16f
        }
        GLES30.glViewport(0, 0, STAT_W, STAT_H)
        GLES30.glUniform2f(finish.u("uTexel"), 1f / STAT_W, 1f / STAT_H)
        GLES30.glUniform1f(finish.u("uChroma"), 0f)
        val buf = ByteBuffer.allocateDirect(STAT_W * STAT_H * 4).order(ByteOrder.nativeOrder())
        val hist = IntArray(256)
        // Brightness only ever rises with the gain, so halving the range homes in on the answer.
        fun solve(target: Float, high: Boolean): Float {
            var a = lo
            var b = hi
            repeat(9) {
                val g = kotlin.math.sqrt(a * b)
                GLES30.glUniform1f(finish.u("uGain"), g)
                draw(finish)
                buf.rewind()
                GLES30.glReadPixels(0, 0, STAT_W, STAT_H, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
                hist.fill(0)
                for (i in 0 until STAT_W * STAT_H) {
                    val l = (54 * (buf.get(i * 4).toInt() and 0xFF) + 183 * (buf.get(i * 4 + 1).toInt() and 0xFF) + 19 * (buf.get(i * 4 + 2).toInt() and 0xFF)) shr 8
                    hist[l]++
                }
                val got = stats(hist)[if (high) 1 else 0]
                if (got > target) b = g else a = g
            }
            return kotlin.math.sqrt(a * b)
        }
        val byMean = solve(targetMean, false)
        val byHigh = solve(targetHigh, true)
        Log.i(TAG, "raw exposure: target mean %.3f high %.3f, gain by mean %.2f by high %.2f".format(targetMean, targetHigh, byMean, byHigh))
        // The camera's JPEG is tone-mapped locally: it holds a bright sky below white and lifts the
        // rest. One global gain cannot do both, and letting the sky decide sank the whole frame into a
        // dim grey with a muddy sky. Brightness follows the mean; the highlights may pull it down by at
        // most a third of a stop, and the shoulder in the finish pass rolls the sky off to white.
        return maxOf(minOf(byMean, byHigh), byMean * HIGHLIGHT_GIVE)
    }

    /** Mean and 95th percentile brightness (0..1, display space) of a JPEG. */
    private fun measure(jpeg: ByteArray): FloatArray? {
        val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inSampleSize = 16 }) ?: return null
        val px = IntArray(bmp.width * bmp.height)
        bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        bmp.recycle()
        val hist = IntArray(256)
        for (p in px) hist[(54 * ((p shr 16) and 0xFF) + 183 * ((p shr 8) and 0xFF) + 19 * (p and 0xFF)) shr 8]++
        return stats(hist)
    }

    private fun stats(hist: IntArray): FloatArray {
        val total = hist.sum().coerceAtLeast(1)
        var sum = 0L
        for (i in 0..255) sum += i.toLong() * hist[i]
        var seen = 0
        var p95 = 255
        for (i in 0..255) {
            seen += hist[i]
            if (seen >= total * 0.95f) { p95 = i; break }
        }
        return floatArrayOf(sum / 255f / total, p95 / 255f)
    }

    private fun newTexture(filter: Int): Int {
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, ids[0])
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, filter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, filter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        return ids[0]
    }

    private fun bind(unit: Int, tex: Int, location: Int) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        GLES30.glUniform1i(location, unit)
    }

    private fun draw(pass: Pass) {
        GLES30.glEnableVertexAttribArray(pass.aPos)
        GLES30.glVertexAttribPointer(pass.aPos, 2, GLES30.GL_FLOAT, false, 0, quad)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(pass.aPos)
    }

    private class Pass(fragment: String) {
        val program: Int = GLES30.glCreateProgram()
        val aPos: Int
        private val uniforms = HashMap<String, Int>()

        init {
            val vs = compile(GLES30.GL_VERTEX_SHADER, VERTEX)
            val fs = compile(GLES30.GL_FRAGMENT_SHADER, fragment)
            GLES30.glAttachShader(program, vs)
            GLES30.glAttachShader(program, fs)
            GLES30.glLinkProgram(program)
            val ok = IntArray(1)
            GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, ok, 0)
            if (ok[0] == 0) error("raw program link failed: " + GLES30.glGetProgramInfoLog(program))
            GLES30.glDeleteShader(vs)
            GLES30.glDeleteShader(fs)
            aPos = GLES30.glGetAttribLocation(program, "aPos")
        }

        fun use() = GLES30.glUseProgram(program)

        fun u(name: String) = uniforms.getOrPut(name) { GLES30.glGetUniformLocation(program, name) }

        private fun compile(type: Int, src: String): Int {
            val s = GLES30.glCreateShader(type)
            GLES30.glShaderSource(s, src)
            GLES30.glCompileShader(s)
            val ok = IntArray(1)
            GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) error("raw shader compile failed: " + GLES30.glGetShaderInfoLog(s))
            return s
        }
    }

    companion object {
        private const val TAG = "3GS"
        private const val STAT_W = 256
        private const val STAT_H = 192
        /** How far the highlights may pull the mean-matched gain down (0.8 = a third of a stop). */
        private const val HIGHLIGHT_GIVE = 0.8f

        private const val VERTEX = """#version 300 es
in vec2 aPos;
void main() { gl_Position = vec4(aPos, 0.0, 1.0); }
"""

        /** Malvar-He-Cutler 5x5 demosaic, then white balance and the camera's colour matrix. Output is linear sRGB. */
        private const val DEMOSAIC = """#version 300 es
precision highp float;
precision highp int;
precision highp usampler2D;
uniform usampler2D uRaw;
uniform sampler2D uShade;
uniform ivec2 uSize;
uniform ivec2 uMapSize;
uniform ivec2 uCfa;
uniform float uBlack[4];
uniform float uWhite;
uniform vec3 uGains;
uniform mat3 uCcm;
out vec4 outColor;

ivec2 centre;
vec4 shade;

// Mirroring keeps a coordinate on the same colour of the mosaic at the frame edges.
float px(int dx, int dy) {
    ivec2 t = centre + ivec2(dx, dy);
    if (t.x < 0) t.x = -t.x;
    if (t.y < 0) t.y = -t.y;
    if (t.x >= uSize.x) t.x = 2 * uSize.x - 2 - t.x;
    if (t.y >= uSize.y) t.y = 2 * uSize.y - 2 - t.y;
    float black = uBlack[(t.y & 1) * 2 + (t.x & 1)];
    int c = ((t.y + uCfa.y) & 1) * 2 + ((t.x + uCfa.x) & 1);
    // Noise around black is kept signed: cutting it off at zero leaves only the positive half, which
    // the red and blue gains then turn into a magenta veil over the shadows at high ISO.
    return (float(texelFetch(uRaw, t, 0).r) - black) / (uWhite - black) * shade[c];
}

void main() {
    centre = ivec2(gl_FragCoord.xy);
    vec2 uv = (gl_FragCoord.xy / vec2(uSize) * (vec2(uMapSize) - 1.0) + 0.5) / vec2(uMapSize);
    shade = texture(uShade, uv);
    int c = ((centre.y + uCfa.y) & 1) * 2 + ((centre.x + uCfa.x) & 1);

    float p = px(0, 0);
    float h1 = px(-1, 0) + px(1, 0);
    float v1 = px(0, -1) + px(0, 1);
    float h2 = px(-2, 0) + px(2, 0);
    float v2 = px(0, -2) + px(0, 2);
    float d = px(-1, -1) + px(1, -1) + px(-1, 1) + px(1, 1);

    vec3 rgb;
    if (c == 0 || c == 3) {
        float g = (4.0 * p + 2.0 * (h1 + v1) - (h2 + v2)) / 8.0;
        float o = (6.0 * p + 2.0 * d - 1.5 * (h2 + v2)) / 8.0;
        rgb = c == 0 ? vec3(p, g, o) : vec3(o, g, p);
    } else {
        float along = (5.0 * p + 4.0 * h1 - h2 - d + 0.5 * v2) / 8.0;
        float across = (5.0 * p + 4.0 * v1 - v2 - d + 0.5 * h2) / 8.0;
        rgb = c == 1 ? vec3(along, p, across) : vec3(across, p, along);
    }

    // Clamping after the gains keeps clipped highlights white instead of pink.
    rgb = min(rgb * uGains, 1.0);
    // Where one channel has run out the other two still move, which turns bright skies and lamps
    // into coloured bands. Easing towards neutral near the limit keeps that transition clean.
    float top = max(rgb.r, max(rgb.g, rgb.b));
    rgb = mix(rgb, vec3(top), smoothstep(0.8, 1.0, top));
    outColor = vec4(uCcm * rgb, 1.0);
}
"""

        /** Chroma noise smoothing that scales with ISO, highlight shoulder and the display curve. */
        private const val FINISH = """#version 300 es
precision highp float;
uniform sampler2D uLin;
uniform vec2 uTexel;
uniform float uCrop;
uniform float uChroma;
uniform float uGain;
out vec4 outColor;

float luma(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }

vec3 shoulder(vec3 x) {
    const float t = 0.4;
    vec3 rolled = t + (1.0 - t) * (1.0 - exp(-(x - t) / (1.0 - t)));
    return mix(x, rolled, step(t, x));
}

vec3 toDisplay(vec3 c) {
    return mix(c * 12.92, 1.055 * pow(c, vec3(1.0 / 2.4)) - 0.055, step(0.0031308, c));
}

void main() {
    vec2 uv = (gl_FragCoord.xy * uTexel - 0.5) * uCrop + 0.5;
    vec3 c = texture(uLin, uv).rgb;
    if (uChroma > 0.0) {
        vec3 sum = vec3(0.0);
        for (int i = 0; i < 12; i++) {
            float a = float(i) * 0.5236;
            float r = (i % 2 == 0 ? 3.0 : 6.0) * uCrop;
            vec3 n = texture(uLin, uv + vec2(cos(a), sin(a)) * r * uTexel).rgb;
            sum += n - vec3(luma(n));
        }
        c = mix(c, vec3(luma(c)) + sum / 12.0, uChroma);
    }
    // The gain is worked out per shot against the camera's own JPEG, so the picture is as bright
    // as the viewfinder showed. Black point, contrast and saturation are fixed.
    c = max((c - 0.0053) * uGain, 0.0);
    // Scaled so a sensor that has run out lands on pure white whatever the gain was.
    c = toDisplay(clamp(shoulder(c) / shoulder(vec3(uGain)).x, 0.0, 1.0));
    c = mix(c, c * c * (3.0 - 2.0 * c), 0.3);
    c = clamp(vec3(luma(c)) + (c - vec3(luma(c))) * 1.2, 0.0, 1.0);
    outColor = vec4(c, 1.0);
}
"""
    }
}
