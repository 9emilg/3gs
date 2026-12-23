package com.emilgigov.threegs

import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.os.SystemClock
import android.util.AttributeSet
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLDisplay
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Live viewfinder: camera frames go through the look shader before they reach the screen. While
 * recording, each frame is drawn a second time into the video encoder's input surface.
 */
class ViewfinderView(context: Context, attrs: AttributeSet? = null) : GLSurfaceView(context, attrs) {

    /** Called on the main thread whenever a new camera texture exists (first start and after every resume). */
    var onSurfaceTexture: ((SurfaceTexture) -> Unit)? = null

    @Volatile var look: Look = Looks.all.first()

    /** Visible part of the portrait camera image, in display-oriented 0..1 coordinates. */
    @Volatile var cropOffset = floatArrayOf(0f, 0f)
    @Volatile var cropScale = floatArrayOf(1f, 1f)

    /** Periodic clean (ungraded) frame callback for QR scanning; invoke [done] when analysis finishes. */
    @Volatile var qrEnabled: Boolean = false
    @Volatile var onQrFrame: ((Bitmap, () -> Unit) -> Unit)? = null

    private val renderer = Renderer()

    init {
        setEGLContextClientVersion(3)
        // The encoder surface shares this context, so the config has to be recordable.
        setEGLConfigChooser { egl, display -> chooseConfig(egl, display) }
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    fun startRecording(recorder: VideoRecorder) = queueEvent { renderer.attach(recorder) }

    /** Detaches the encoder surface on the GL thread, then runs [then] there. */
    fun stopRecording(then: () -> Unit) = queueEvent {
        renderer.detach()
        then()
    }

    private fun chooseConfig(egl: EGL10, display: EGLDisplay): EGLConfig {
        val attribs = intArrayOf(
            EGL10.EGL_RED_SIZE, 8, EGL10.EGL_GREEN_SIZE, 8, EGL10.EGL_BLUE_SIZE, 8, EGL10.EGL_ALPHA_SIZE, 8,
            EGL10.EGL_RENDERABLE_TYPE, 0x40 /* EGL_OPENGL_ES3_BIT */,
            EGL_RECORDABLE_ANDROID, 1,
            EGL10.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        egl.eglChooseConfig(display, attribs, configs, 1, count)
        return configs[0] ?: error("no recordable EGL config")
    }

    private inner class Renderer : GLSurfaceView.Renderer {
        private var texture = 0
        private var surfaceTexture: SurfaceTexture? = null
        private var program: LookProgram? = null
        private val matrix = FloatArray(16)
        private var width = 1
        private var height = 1
        private var frame = 0

        private var recorder: VideoRecorder? = null
        private var encoderSurface: EGLSurface = EGL14.EGL_NO_SURFACE

        private var qrFbo = 0
        private var qrTex = 0
        private var qrW = 0
        private var qrH = 0
        private var qrBuffer: ByteBuffer? = null
        private var qrBitmap: Bitmap? = null
        private var lastQrMs = 0L
        private val qrBusy = AtomicBoolean(false)

        fun attach(r: VideoRecorder) {
            val display = EGL14.eglGetCurrentDisplay()
            val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
            val count = IntArray(1)
            EGL14.eglChooseConfig(
                display,
                intArrayOf(
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, 0x40, EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE,
                ),
                0, configs, 0, 1, count, 0,
            )
            encoderSurface = EGL14.eglCreateWindowSurface(display, configs[0], r.inputSurface, intArrayOf(EGL14.EGL_NONE), 0)
            recorder = r
        }

        fun detach() {
            if (encoderSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(EGL14.eglGetCurrentDisplay(), encoderSurface)
            }
            encoderSurface = EGL14.EGL_NO_SURFACE
            recorder = null
        }

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            val ids = IntArray(1)
            GLES30.glGenTextures(1, ids, 0)
            texture = ids[0]
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            surfaceTexture?.release()
            val st = SurfaceTexture(texture).apply { setOnFrameAvailableListener { requestRender() } }
            surfaceTexture = st
            program = LookProgram(external = true)
            qrFbo = 0
            qrTex = 0
            qrW = 0
            qrH = 0
            qrBusy.set(false)
            post { onSurfaceTexture?.invoke(st) }
        }

        override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
            width = w
            height = h
            GLES30.glViewport(0, 0, w, h)
        }

        override fun onDrawFrame(gl: GL10?) {
            val st = surfaceTexture ?: return
            try {
                st.updateTexImage()
            } catch (e: Exception) {
                return
            }
            st.getTransformMatrix(matrix)
            frame = (frame + 1) % 997
            val l = look
            val seed = frame * 0.37f
            GLES30.glViewport(0, 0, width, height)
            GLES30.glClearColor(0f, 0f, 0f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            program?.draw(
                texture, l,
                LookProgram.Frame(
                    texMatrix = matrix,
                    cropOffset = cropOffset,
                    cropScale = cropScale,
                    widthPx = width.toFloat(),
                    heightPx = height.toFloat(),
                    // Screen pixels are larger than photo pixels: one-pixel grain, scaled down so the
                    // viewfinder reads like the photo does on the same screen.
                    grainPx = 1f,
                    grainGain = 0.6f,
                    seed = seed,
                    flipY = false,
                ),
            )

            val r = recorder
            if (r == null) {
                maybeCaptureQrFrame(st)
                return
            }
            if (encoderSurface == EGL14.EGL_NO_SURFACE) return
            val frameNs = toNanoTime(st.timestamp) - r.startNs
            if (frameNs < 0) return
            val display = EGL14.eglGetCurrentDisplay()
            val screen = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
            val context = EGL14.eglGetCurrentContext()
            EGL14.eglMakeCurrent(display, encoderSurface, encoderSurface, context)
            GLES30.glViewport(0, 0, r.width, r.height)
            program?.draw(
                texture, l,
                LookProgram.Frame(
                    texMatrix = matrix,
                    cropOffset = floatArrayOf(0f, 0f),
                    cropScale = floatArrayOf(1f, 1f),
                    widthPx = r.width.toFloat(),
                    heightPx = r.height.toFloat(),
                    grainPx = 1f,
                    grainGain = 0.75f,
                    seed = seed,
                    flipY = false,
                ),
            )
            EGLExt.eglPresentationTimeANDROID(display, encoderSurface, frameNs)
            EGL14.eglSwapBuffers(display, encoderSurface)
            EGL14.eglMakeCurrent(display, screen, screen, context)
            GLES30.glViewport(0, 0, width, height)
        }

        /** Renders a small ungraded Clean copy into a reused FBO for QR decoding without touching Camera2 streams. */
        private fun maybeCaptureQrFrame(st: SurfaceTexture) {
            if (!qrEnabled || width < 64 || height < 64) return
            val callback = onQrFrame ?: return
            val now = SystemClock.uptimeMillis()
            if (now - lastQrMs < QR_INTERVAL_MS) return
            if (!qrBusy.compareAndSet(false, true)) return
            lastQrMs = now
            try {
                val scale = QR_MAX_SIDE.toFloat() / maxOf(width, height).toFloat()
                val tw = ((width * scale).roundToInt() and 1.inv()).coerceAtLeast(160)
                val th = ((height * scale).roundToInt() and 1.inv()).coerceAtLeast(160)
                ensureQrTarget(tw, th)
                val buf = qrBuffer ?: run { qrBusy.set(false); return }
                val bmp = qrBitmap ?: run { qrBusy.set(false); return }

                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, qrFbo)
                GLES30.glViewport(0, 0, qrW, qrH)
                program?.draw(
                    texture, Looks.all[Looks.clean],
                    LookProgram.Frame(
                        texMatrix = matrix,
                        cropOffset = cropOffset,
                        cropScale = cropScale,
                        widthPx = qrW.toFloat(),
                        heightPx = qrH.toFloat(),
                        grainPx = 1f,
                        grainGain = 0f,
                        seed = 0f,
                        flipY = true,
                    ),
                )
                buf.rewind()
                GLES30.glReadPixels(0, 0, qrW, qrH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                GLES30.glViewport(0, 0, width, height)

                buf.rewind()
                bmp.copyPixelsFromBuffer(buf)
                callback(bmp) { qrBusy.set(false) }
            } catch (_: Throwable) {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                GLES30.glViewport(0, 0, width, height)
                qrBusy.set(false)
            }
        }

        private fun ensureQrTarget(w: Int, h: Int) {
            if (qrFbo != 0 && qrW == w && qrH == h) return
            if (qrTex != 0) GLES30.glDeleteTextures(1, intArrayOf(qrTex), 0)
            if (qrFbo != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(qrFbo), 0)
            val texIds = IntArray(1)
            GLES30.glGenTextures(1, texIds, 0)
            qrTex = texIds[0]
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, qrTex)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
            val fboIds = IntArray(1)
            GLES30.glGenFramebuffers(1, fboIds, 0)
            qrFbo = fboIds[0]
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, qrFbo)
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, qrTex, 0)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            qrW = w
            qrH = h
            qrBuffer = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
            qrBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        }

        /** Camera timestamps may be on the boot-time clock; bring them onto System.nanoTime(). */
        private fun toNanoTime(ts: Long): Long {
            val now = System.nanoTime()
            return if (abs(ts - now) > 1_000_000_000L) ts - (SystemClock.elapsedRealtimeNanos() - now) else ts
        }
    }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val QR_INTERVAL_MS = 320L
        private const val QR_MAX_SIDE = 640
    }
}
