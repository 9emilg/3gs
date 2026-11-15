package com.emilgigov.threegs

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.opengl.GLUtils
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.random.Random

/**
 * Develops captured JPEGs: upright, crop to the frame, run the look shader at full resolution on an
 * offscreen GL context, then save to DCIM/3GS with the camera's EXIF carried over.
 */
class PhotoProcessor(private val context: Context) {

    /** [rawFailed]: the sensor frame could not be developed on this phone and the camera's JPEG was used. */
    class Result(val uri: Uri?, val thumbnail: Bitmap?, val rawFailed: Boolean = false)

    private val executor = Executors.newSingleThreadExecutor()
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var surface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program: LookProgram? = null
    private var rawDeveloper: RawDeveloper? = null
    private var maxTexture = 4096

    /** [frameRatio] is long side over short side of the wanted frame (1.5 for 3:2, 4/3 for 4:3). */
    fun develop(shot: CameraController.Shot, look: Look, frameRatio: Float, frameNumber: Int, target: Uri?, onDone: (Result) -> Unit) {
        executor.execute {
            val result = try {
                developNow(shot, look, frameRatio, frameNumber, target)
            } catch (t: Throwable) {
                Log.e(TAG, "develop failed", t)
                Result(null, null)
            }
            onDone(result)
        }
    }

    /** Develops a sensor frame with the look into one JPEG. If that fails the frame is kept as a DNG. */
    fun developRaw(raw: CameraController.RawShot, look: Look, frameRatio: Float, frameNumber: Int, onDone: (Result) -> Unit) {
        executor.execute {
            val result = try {
                developRawNow(raw, look, frameRatio, frameNumber)
            } catch (t: Throwable) {
                Log.e(TAG, "raw develop failed", t)
                val reference = raw.reference
                val fallback = if (reference == null) null else try {
                    developNow(CameraController.Shot(reference, raw.front, raw.orientation), look, frameRatio, frameNumber, null)
                } catch (t2: Throwable) {
                    Log.e(TAG, "reference develop failed", t2)
                    null
                }
                if (fallback?.uri != null) Result(fallback.uri, fallback.thumbnail, rawFailed = true) else Result(writeDng(raw), null, rawFailed = true)
            }
            onDone(result)
        }
    }

    /** Saves the untouched sensor frame. */
    fun saveDng(raw: CameraController.RawShot, onDone: (Uri?) -> Unit) {
        executor.execute { onDone(writeDng(raw)) }
    }

    private fun writeDng(raw: CameraController.RawShot): Uri? {
        var uri: Uri? = null
        try {
            uri = insert("3GS_${stamp()}.dng", "image/x-adobe-dng")
            context.contentResolver.openOutputStream(uri)!!.use { out ->
                DngCreator(raw.characteristics, raw.result).use { dng ->
                    dng.setOrientation(exifOrientation(raw.orientation))
                    raw.data.position(0)
                    dng.writeByteBuffer(out, Size(raw.width, raw.height), raw.data, 0)
                }
            }
            publish(uri)
            return uri
        } catch (t: Throwable) {
            Log.e(TAG, "dng save failed", t)
            uri?.let { context.contentResolver.delete(it, null, null) }
            return null
        }
    }

    private fun developRawNow(raw: CameraController.RawShot, look: Look, frameRatio: Float, frameNumber: Int): Result {
        ensureGl()
        // Debug builds keep the last brightness reference so the two can be compared side by side.
        if (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            raw.reference?.let { File(context.cacheDir, "reference.jpg").writeBytes(it) }
        }
        val developer = rawDeveloper ?: RawDeveloper().also { rawDeveloper = it }
        val frame = developer.develop(raw)
        val m = Matrix().apply {
            postRotate(raw.orientation.toFloat())
            if (raw.front) postScale(-1f, 1f)
        }
        val upright = if (m.isIdentity) frame else Bitmap.createBitmap(frame, 0, 0, frame.width, frame.height, m, true).also { frame.recycle() }
        return finish(upright, look, frameRatio, frameNumber, null) { exif -> writeExif(raw, exif) }
    }

    private fun developNow(shot: CameraController.Shot, look: Look, frameRatio: Float, frameNumber: Int, target: Uri?): Result {
        val exif = ExifInterface(ByteArrayInputStream(shot.jpeg))
        val decoded = BitmapFactory.decodeByteArray(shot.jpeg, 0, shot.jpeg.size, BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }) ?: error("jpeg decode failed")

        // Upright: honour whatever orientation the camera left in EXIF, then mirror selfies so the
        // photo matches the viewfinder.
        val m = Matrix()
        when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
        }
        if (shot.front) m.postScale(-1f, 1f)

        val upright = if (m.isIdentity) decoded else Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, m, true).also { decoded.recycle() }
        return finish(upright, look, frameRatio, frameNumber, target) { copyExif(exif, it) }
    }

    /** Crops an upright picture to the frame, applies the look and print frame, and saves it. */
    private fun finish(upright: Bitmap, look: Look, frameRatio: Float, frameNumber: Int, target: Uri?, tagExif: (ExifInterface) -> Unit): Result {
        val landscape = upright.width >= upright.height
        val long = if (landscape) upright.width else upright.height
        val short = if (landscape) upright.height else upright.width
        var cropLong = long
        var cropShort = (long / frameRatio).toInt()
        if (cropShort > short) {
            cropShort = short
            cropLong = (short * frameRatio).toInt()
        }
        val w = if (landscape) cropLong else cropShort
        val h = if (landscape) cropShort else cropLong
        val src = if (w == upright.width && h == upright.height) upright
        else Bitmap.createBitmap(upright, (upright.width - w) / 2, (upright.height - h) / 2, w, h).also { upright.recycle() }

        val developed = render(src, look)
        src.recycle()
        val graded = Frames.apply(developed, look.frame, frameNumber)
        if (graded !== developed) developed.recycle()

        val name = "3GS_${stamp()}.jpg"
        val tmp = File(context.cacheDir, name)
        tmp.outputStream().use { graded.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        tagExif(ExifInterface(tmp))
        val thumbnail = Bitmap.createScaledBitmap(graded, 240, 240 * graded.height / graded.width, true)
        graded.recycle()

        val uri = target ?: insert(name, "image/jpeg")
        context.contentResolver.openOutputStream(uri, if (target != null) "wt" else "w")!!.use { out -> tmp.inputStream().use { it.copyTo(out) } }
        if (target == null) publish(uri)
        tmp.delete()
        return Result(uri, thumbnail)
    }

    private fun render(src: Bitmap, look: Look): Bitmap {
        ensureGl()
        val w = src.width
        val h = src.height
        require(w <= maxTexture && h <= maxTexture) { "frame ${w}x$h exceeds GL limit $maxTexture" }

        val tex = IntArray(2)
        GLES30.glGenTextures(2, tex, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[0])
        setLinear()
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, src, 0)

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[1])
        setLinear()
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        val fbo = IntArray(1)
        GLES30.glGenFramebuffers(1, fbo, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo[0])
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex[1], 0)
        GLES30.glViewport(0, 0, w, h)

        // Bitmap row 0 is the top of the image: flip t so frame-space y=0 samples row 0, and flip the
        // output so glReadPixels' bottom-up rows land top-down in the bitmap.
        val flipT = floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 1f, 0f, 1f)
        // Grain is specified for a 3072-pixel short side; keep its look the same on other sensors.
        val grainScale = minOf(w, h) / 3072f
        program!!.draw(
            tex[0], look,
            LookProgram.Frame(
                texMatrix = flipT,
                cropOffset = floatArrayOf(0f, 0f),
                cropScale = floatArrayOf(1f, 1f),
                widthPx = w.toFloat(),
                heightPx = h.toFloat(),
                grainPx = look.grainSize * grainScale,
                grainGain = 1f,
                seed = Random.nextFloat() * 100f,
                flipY = true,
            ),
        )

        val buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glDeleteFramebuffers(1, fbo, 0)
        GLES30.glDeleteTextures(2, tex, 0)

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        buf.rewind()
        out.copyPixelsFromBuffer(buf)
        return out
    }

    private fun setLinear() {
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
    }

    private fun ensureGl() {
        if (program != null) return
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        EGL14.eglInitialize(display, version, 0, version, 1)
        val attribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, 0x40 /* EGL_OPENGL_ES3_BIT */,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, count, 0)
        eglContext = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        surface = EGL14.eglCreatePbufferSurface(display, configs[0], intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        EGL14.eglMakeCurrent(display, surface, surface, eglContext)
        val max = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, max, 0)
        maxTexture = max[0]
        program = LookProgram(external = false)
    }

    private fun writeExif(raw: CameraController.RawShot, to: ExifInterface) {
        val r = raw.result
        val now = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date())
        to.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, now)
        to.setAttribute(ExifInterface.TAG_DATETIME, now)
        to.setAttribute(ExifInterface.TAG_MAKE, Build.MANUFACTURER)
        to.setAttribute(ExifInterface.TAG_MODEL, Build.MODEL)
        r.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { to.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, (it / 1e9).toString()) }
        r.get(CaptureResult.SENSOR_SENSITIVITY)?.let { to.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, it.toString()) }
        r.get(CaptureResult.LENS_APERTURE)?.let { to.setAttribute(ExifInterface.TAG_F_NUMBER, it.toString()) }
        r.get(CaptureResult.LENS_FOCAL_LENGTH)?.let { to.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "${(it * 1000).toInt()}/1000") }
        to.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
        to.setAttribute(ExifInterface.TAG_SOFTWARE, "3GS")
        to.saveAttributes()
    }

    private fun copyExif(from: ExifInterface, to: ExifInterface) {
        for (tag in EXIF_TAGS) from.getAttribute(tag)?.let { to.setAttribute(tag, it) }
        if (to.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) == null) {
            val now = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date())
            to.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, now)
            to.setAttribute(ExifInterface.TAG_DATETIME, now)
        }
        to.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
        to.setAttribute(ExifInterface.TAG_SOFTWARE, "3GS")
        to.saveAttributes()
    }

    private fun insert(name: String, mime: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/3GS")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        return context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("MediaStore insert failed")
    }

    private fun publish(uri: Uri) {
        context.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
    }

    private var lastStamp = ""
    private var stampCount = 0

    /** Timestamp file name stem; burst shots within one second get a counter. */
    @Synchronized
    private fun stamp(): String {
        val s = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        if (s == lastStamp) {
            stampCount++
            return "${s}_$stampCount"
        }
        lastStamp = s
        stampCount = 0
        return s
    }

    private fun exifOrientation(degrees: Int) = when (degrees) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }

    companion object {
        private const val TAG = "3GS"
        private val EXIF_TAGS = listOf(
            ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED,
            ExifInterface.TAG_OFFSET_TIME, ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
            ExifInterface.TAG_SUBSEC_TIME, ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
            ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL,
            ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
            ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
            ExifInterface.TAG_FLASH, ExifInterface.TAG_WHITE_BALANCE, ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
            ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LATITUDE_REF,
            ExifInterface.TAG_GPS_LONGITUDE, ExifInterface.TAG_GPS_LONGITUDE_REF,
        )
    }
}
