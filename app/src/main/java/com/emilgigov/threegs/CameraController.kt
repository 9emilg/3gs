package com.emilgigov.threegs

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Camera2 wrapper. Xiaomi only lists the logical back camera and the front camera, but the
 * physical rear lenses behind the logical camera can be opened directly by id. Opening a lens
 * directly gives that sensor's own output with no lens switching logic in between; if that is ever
 * refused, the lens falls back to the logical camera at the matching zoom ratio.
 */
class CameraController(context: Context, private val listener: Listener) {

    interface Listener {
        fun onCameraReady(lens: Lens, evRange: IntRange, evStep: Float, hasFlash: Boolean, stream: Size, fpsOptions: List<Int>)
        fun onShutter()
        fun onJpeg(shot: Shot)
        fun onRaw(raw: RawShot)
        fun onCameraError(message: String)
    }

    data class Lens(
        val label: String,
        val cameraId: String,
        val front: Boolean,
        /** Zoom ratio to request when this lens is reached through the logical camera. */
        val logicalZoom: Float,
        val maxZoom: Float,
        /** Field of view relative to the main lens (0.6, 1, 5...). */
        val ratio: Float,
    )

    class Shot(val jpeg: ByteArray, val front: Boolean, val orientation: Int)

    class RawShot(val image: Image, val result: TotalCaptureResult, val characteristics: CameraCharacteristics, val orientation: Int)

    enum class Flash { OFF, AUTO, ON }

    private val manager = context.getSystemService(CameraManager::class.java)
    private val thread = HandlerThread("3gs-camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var chars: CameraCharacteristics? = null
    private var lens: Lens? = null
    private var direct = true

    /** Zoom on top of the lens's own field of view, 1.0 = the lens as is. */
    private var userZoom = 1f
    private var ev = 0
    private var flash = Flash.OFF
    private var meteringRegion: MeteringRectangle? = null
    private var afTriggerPending = false
    private val resetFocus = Runnable { meteringRegion = null; updatePreview() }

    var rawEnabled = false

    /** Photo-mode frame rate cap for looks that imitate a slow sensor; applied with the next request. */
    @Volatile var slowSensor = false
    private var video = false
    private var stream = Size(1440, 1080)

    /** Frame rate for video mode; applied on the next open. */
    @Volatile var videoFps = 30
    private var pendingRawResult: TotalCaptureResult? = null
    private var pendingRawImage: Image? = null
    private var shotOrientation = 0

    private enum class State { PREVIEW, WAIT_PRECAPTURE, WAIT_NON_PRECAPTURE, CAPTURING }
    private var state = State.PREVIEW
    private var precaptureDeadline = 0L

    /** Rear lenses (widest first) followed by the front camera. */
    fun lenses(): List<Lens> {
        val ids = manager.cameraIdList.toList()
        val out = ArrayList<Lens>()
        val backId = ids.firstOrNull { facing(it) == CameraCharacteristics.LENS_FACING_BACK }
        if (backId != null) {
            val logical = manager.getCameraCharacteristics(backId)
            val mainEq = equivalentFocal(logical)
            val logicalMax = logical.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.upper ?: 1f
            val physical = logical.physicalCameraIds.mapNotNull { id ->
                runCatching { id to manager.getCameraCharacteristics(id) }.getOrNull()
            }.sortedBy { equivalentFocal(it.second) }
            if (physical.isEmpty() || !direct) {
                if (physical.isEmpty()) {
                    out += Lens("1", backId, false, 1f, logicalMax, 1f)
                } else {
                    val minZoom = logical.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.lower ?: 1f
                    for ((_, c) in physical) {
                        val ratio = (equivalentFocal(c) / mainEq).coerceAtLeast(minZoom)
                        out += Lens(label(ratio), backId, false, ratio, logicalMax / ratio, ratio)
                    }
                }
            } else {
                for ((id, c) in physical) {
                    val ratio = equivalentFocal(c) / mainEq
                    val max = c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.upper ?: 1f
                    out += Lens(label(ratio), id, false, 1f, max, ratio)
                }
            }
        }
        ids.firstOrNull { facing(it) == CameraCharacteristics.LENS_FACING_FRONT }?.let { id ->
            val max = manager.getCameraCharacteristics(id).get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.upper ?: 1f
            out += Lens("front", id, true, 1f, max, 1f)
        }
        return out
    }

    private fun facing(id: String) = manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)

    private fun equivalentFocal(c: CameraCharacteristics): Float {
        val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return 1f
        val size = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return focal
        return focal * 43.27f / hypot(size.width, size.height)
    }

    private fun label(ratio: Float): String {
        if (ratio < 0.95f) return String.format("%.1f", ratio).trimStart('0')
        val r = ratio.roundToInt()
        return if (abs(ratio - r) < 0.35f) r.toString() else String.format("%.1f", ratio)
    }

    // ---- lifecycle ----

    @SuppressLint("MissingPermission")
    fun open(target: Lens, surfaceTexture: SurfaceTexture, videoMode: Boolean) = handler.post {
        closeInternal()
        lens = target
        video = videoMode
        userZoom = 1f
        ev = 0
        meteringRegion = null
        val c = manager.getCameraCharacteristics(target.cameraId)
        chars = c
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val preview = if (videoMode) {
            map.getOutputSizes(SurfaceTexture::class.java)
                .filter { it.width * 9 == it.height * 16 && it.width <= 1920 }
                .maxByOrNull { it.width } ?: Size(1920, 1080)
        } else {
            map.getOutputSizes(SurfaceTexture::class.java)
                .filter { isFourThree(it) && it.width <= 1920 }
                .maxByOrNull { it.width } ?: Size(1440, 1080)
        }
        stream = preview
        val jpeg = map.getOutputSizes(ImageFormat.JPEG).filter { isFourThree(it) }.maxByOrNull { it.width * it.height }
            ?: map.getOutputSizes(ImageFormat.JPEG).maxBy { it.width * it.height }
        surfaceTexture.setDefaultBufferSize(preview.width, preview.height)
        previewSurface = Surface(surfaceTexture)
        if (!videoMode) jpegReader = ImageReader.newInstance(jpeg.width, jpeg.height, ImageFormat.JPEG, 3).apply {
            setOnImageAvailableListener({ r -> onJpegAvailable(r) }, handler)
        }
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
        if (!videoMode && CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW in caps) {
            map.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width * it.height }?.let { s ->
                rawReader = ImageReader.newInstance(s.width, s.height, ImageFormat.RAW_SENSOR, 2).apply {
                    setOnImageAvailableListener({ r -> onRawAvailable(r) }, handler)
                }
            }
        }
        try {
            manager.openCamera(target.cameraId, executor, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    device = d
                    createSession(true)
                }

                override fun onDisconnected(d: CameraDevice) {
                    d.close()
                    if (device == d) device = null
                }

                override fun onError(d: CameraDevice, error: Int) {
                    d.close()
                    if (device == d) device = null
                    fallbackOrFail(target, surfaceTexture, videoMode, "camera error $error")
                }
            })
        } catch (e: Exception) {
            fallbackOrFail(target, surfaceTexture, videoMode, e.message ?: e.javaClass.simpleName)
        }
    }

    /** 4:3 within 1%, so sensors like 3280x2464 still count. */
    private fun isFourThree(s: Size) = abs(s.width * 3 - s.height * 4) <= s.width * 3 / 100

    private fun fallbackOrFail(target: Lens, st: SurfaceTexture, videoMode: Boolean, message: String) {
        Log.w(TAG, "open ${target.cameraId} failed: $message")
        if (direct && !target.front) {
            // Direct lens access refused: rebuild the lens list on the logical camera and retry.
            direct = false
            val replacement = lenses().firstOrNull { it.label == target.label } ?: lenses().first()
            open(replacement, st, videoMode)
        } else {
            listener.onCameraError(message)
        }
    }

    private fun createSession(withRaw: Boolean) {
        val d = device ?: return
        val outputs = mutableListOf(OutputConfiguration(previewSurface!!))
        if (!video) outputs += OutputConfiguration(jpegReader!!.surface)
        val raw = rawReader
        if (withRaw && raw != null) outputs += OutputConfiguration(raw.surface)
        val config = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    if (!withRaw) {
                        rawReader?.close()
                        rawReader = null
                    }
                    state = State.PREVIEW
                    updatePreview()
                    val c = chars!!
                    val range = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
                    val step = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 1f
                    listener.onCameraReady(lens!!, (range?.lower ?: 0)..(range?.upper ?: 0), step, hasFlash(), stream, fixedFps())
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (withRaw && rawReader != null) createSession(false) else listener.onCameraError("session failed")
                }
            })
        try {
            d.createCaptureSession(config)
        } catch (e: Exception) {
            listener.onCameraError(e.message ?: "session failed")
        }
    }

    fun close() {
        val latch = CountDownLatch(1)
        handler.post { closeInternal(); latch.countDown() }
        latch.await(2, TimeUnit.SECONDS)
    }

    private fun closeInternal() {
        handler.removeCallbacks(resetFocus)
        session?.close(); session = null
        device?.close(); device = null
        jpegReader?.close(); jpegReader = null
        rawReader?.close(); rawReader = null
        pendingRawImage?.close(); pendingRawImage = null
        pendingRawResult = null
        previewSurface?.release(); previewSurface = null
        state = State.PREVIEW
    }

    fun release() {
        close()
        thread.quitSafely()
    }

    // ---- controls ----

    /** Constant frame rates this lens can hold (24/30/60). */
    private fun fixedFps(): List<Int> {
        val ranges = chars?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: return listOf(30)
        return listOf(24, 30, 60).filter { f -> ranges.any { it.lower == f && it.upper == f } }
    }

    fun hasFlash() = chars?.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true

    fun setZoom(z: Float) = handler.post {
        userZoom = z.coerceIn(1f, lens?.maxZoom ?: 1f)
        updatePreview()
    }

    fun setEv(value: Int) = handler.post { ev = value; updatePreview() }

    fun setFlash(f: Flash) = handler.post { flash = f; updatePreview() }

    /**
     * Focus and meter at a point given in sensor-normalised coordinates (0..1, sensor orientation).
     * The region is in the post-zoom coordinate system, which spans the active array size.
     */
    fun focusAt(sx: Float, sy: Float) = handler.post {
        val c = chars ?: return@post
        val active = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return@post
        val half = (minOf(active.width(), active.height()) * 0.06f).toInt()
        val cx = (sx * active.width()).toInt()
        val cy = (sy * active.height()).toInt()
        val r = Rect(
            (cx - half).coerceIn(0, active.width() - 1), (cy - half).coerceIn(0, active.height() - 1),
            (cx + half).coerceIn(1, active.width()), (cy + half).coerceIn(1, active.height()),
        )
        meteringRegion = MeteringRectangle(r, MeteringRectangle.METERING_WEIGHT_MAX - 1)
        afTriggerPending = canAutoFocus()
        updatePreview()
        handler.removeCallbacks(resetFocus)
        handler.postDelayed(resetFocus, 6000)
    }

    fun resetFocusAndExposure() = handler.post {
        handler.removeCallbacks(resetFocus)
        meteringRegion = null
        ev = 0
        updatePreview()
    }

    private fun canAutoFocus(): Boolean {
        val c = chars ?: return false
        val minFocus = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val modes = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
        return minFocus > 0f && CaptureRequest.CONTROL_AF_MODE_AUTO in modes
    }

    fun capture(deviceDegrees: Int) = handler.post {
        if (video || session == null || state != State.PREVIEW) return@post
        val c = chars ?: return@post
        val sensor = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val front = lens?.front == true
        shotOrientation = (sensor + (if (front) -deviceDegrees else deviceDegrees) + 360) % 360
        if (flash != Flash.OFF && hasFlash()) {
            state = State.WAIT_PRECAPTURE
            precaptureDeadline = System.currentTimeMillis() + 1500
            val b = previewBuilder() ?: return@post
            b.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START)
            session?.capture(b.build(), previewCallback, handler)
        } else {
            takeStill()
        }
    }

    // ---- requests ----

    private fun applyCommon(b: CaptureRequest.Builder) {
        val c = chars ?: return
        val l = lens ?: return
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_ZOOM_RATIO, l.logicalZoom * userZoom)
        b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev)
        if (!video && slowSensor) {
            // Cap at about 15 fps: AE may then expose up to 1/15 s, which smears motion like old phones did.
            val ranges = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray()
            ranges.filter { it.upper <= 15 }.maxWithOrNull(compareBy({ it.upper }, { -it.lower }))?.let {
                b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
            }
        }
        if (video) {
            // Video: flash on means a steady torch; the frame rate is locked for even motion.
            val f = if (videoFps in fixedFps()) videoFps else 30
            b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, android.util.Range(f, f))
            b.set(CaptureRequest.FLASH_MODE, if (hasFlash() && flash == Flash.ON) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
            val stab = c.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: intArrayOf()
            if (CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON in stab) {
                b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)
            }
        }
        b.set(CaptureRequest.CONTROL_AE_MODE, when {
            video || !hasFlash() || flash == Flash.OFF -> CaptureRequest.CONTROL_AE_MODE_ON
            flash == Flash.AUTO -> CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH
            else -> CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH
        })
        val region = meteringRegion
        val afModes = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
        if (region != null && canAutoFocus()) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            if ((c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) > 0) b.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region))
        } else if (video && CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO in afModes) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        } else if (CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE in afModes) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }
        if (region != null && (c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0) > 0) {
            b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(region))
        }
        // Keep the sensor honest: minimal noise reduction, no sharpening halos.
        val nr = c.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: intArrayOf()
        if (CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL in nr) b.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL)
        val edge = c.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: intArrayOf()
        if (CaptureRequest.EDGE_MODE_OFF in edge) b.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
        val ois = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: intArrayOf()
        if (CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON in ois) {
            b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
        }
    }

    private fun previewBuilder(): CaptureRequest.Builder? {
        val d = device ?: return null
        return d.createCaptureRequest(if (video) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(previewSurface!!)
            applyCommon(this)
        }
    }

    private fun updatePreview() {
        val s = session ?: return
        val b = previewBuilder() ?: return
        try {
            s.setRepeatingRequest(b.build(), previewCallback, handler)
            if (afTriggerPending) {
                afTriggerPending = false
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                s.capture(b.build(), null, handler)
            }
        } catch (e: Exception) {
            Log.w(TAG, "preview update failed", e)
        }
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            val ae = result.get(CaptureResult.CONTROL_AE_STATE)
            when (state) {
                State.WAIT_PRECAPTURE -> {
                    if (ae == null || ae == CaptureResult.CONTROL_AE_STATE_PRECAPTURE ||
                        ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED || ae == CaptureResult.CONTROL_AE_STATE_CONVERGED
                    ) state = State.WAIT_NON_PRECAPTURE
                    if (System.currentTimeMillis() > precaptureDeadline) takeStill()
                }
                State.WAIT_NON_PRECAPTURE -> {
                    if (ae == null || ae != CaptureResult.CONTROL_AE_STATE_PRECAPTURE ||
                        System.currentTimeMillis() > precaptureDeadline
                    ) takeStill()
                }
                else -> Unit
            }
        }
    }

    private fun takeStill() {
        val d = device ?: return
        val s = session ?: return
        state = State.CAPTURING
        val b = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
        b.addTarget(jpegReader!!.surface)
        val raw = rawReader
        val wantRaw = rawEnabled && raw != null
        if (wantRaw) b.addTarget(raw!!.surface)
        applyCommon(b)
        b.set(CaptureRequest.JPEG_QUALITY, 100.toByte())
        b.set(CaptureRequest.JPEG_ORIENTATION, shotOrientation)
        try {
            s.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureStarted(session: CameraCaptureSession, request: CaptureRequest, timestamp: Long, frameNumber: Long) {
                    listener.onShutter()
                }

                override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                    if (wantRaw) {
                        pendingRawResult = result
                        emitRawIfReady()
                    }
                    state = State.PREVIEW
                    updatePreview()
                }

                override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: android.hardware.camera2.CaptureFailure) {
                    state = State.PREVIEW
                    updatePreview()
                    listener.onCameraError("capture failed (${failure.reason})")
                }
            }, handler)
        } catch (e: Exception) {
            state = State.PREVIEW
            listener.onCameraError(e.message ?: "capture failed")
        }
    }

    private fun onJpegAvailable(reader: ImageReader) {
        val image = reader.acquireNextImage() ?: return
        val buffer = image.planes[0].buffer
        val bytes = ByteArray(buffer.remaining()).also { buffer.get(it) }
        image.close()
        listener.onJpeg(Shot(bytes, lens?.front == true, shotOrientation))
    }

    private fun onRawAvailable(reader: ImageReader) {
        val image = reader.acquireNextImage() ?: return
        pendingRawImage?.close()
        pendingRawImage = image
        emitRawIfReady()
    }

    private fun emitRawIfReady() {
        val image = pendingRawImage ?: return
        val result = pendingRawResult ?: return
        pendingRawImage = null
        pendingRawResult = null
        listener.onRaw(RawShot(image, result, chars!!, shotOrientation))
    }

    companion object {
        private const val TAG = "3GS"
    }
}
