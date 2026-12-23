package com.emilgigov.threegs

import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.util.Size
import android.util.TypedValue
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.ScaleGestureDetector
import android.view.ViewConfiguration
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.roundToInt

class MainActivity : Activity(), CameraController.Listener, ProPanel.Listener {

    private enum class Mode { PHOTO, VIDEO, PRO }

    /** What one press of the shutter saves. Always exactly one file. */
    private enum class Format(val label: String, val hint: String) {
        RAW("RAW", "RAW, developed with the look"),
        DNG("DNG", "Untouched DNG, no look"),
        JPEG("JPEG", "Camera JPEG with the look"),
    }

    private lateinit var camera: CameraController
    private lateinit var processor: PhotoProcessor
    private lateinit var qrScanner: QrScanner

    private lateinit var viewfinder: ViewfinderView
    private lateinit var frame: FrameLayout
    private lateinit var topBar: View
    private lateinit var bottom: View
    private lateinit var lensRow: LinearLayout
    private lateinit var shutter: View
    private lateinit var thumb: ImageView
    private lateinit var hud: TextView
    private lateinit var lookName: TextView
    private lateinit var focusRing: View
    private lateinit var blink: View
    private lateinit var flashLabel: TextView
    private lateinit var aspectLabel: TextView
    private lateinit var lookLabel: TextView
    private lateinit var rawLabel: TextView
    private lateinit var lookPicker: LinearLayout
    private lateinit var modeRow: View
    private lateinit var modePhoto: TextView
    private lateinit var modeVideo: TextView
    private lateinit var modePro: TextView
    private lateinit var proRow: LinearLayout
    private lateinit var dial: DialView
    private lateinit var evBar: EvBarView
    private lateinit var pro: ProPanel
    private lateinit var recTimer: TextView
    private lateinit var flip: View
    private lateinit var qrPill: View
    private lateinit var qrText: TextView
    private lateinit var qrArrow: TextView
    private var currentQr: QrScanner.Action? = null
    private var lastHapticQrRaw: String? = null
    private val hideQr = Runnable { dismissQr() }
    private var pickerDragging = false
    private var pickerHover = -1

    private val prefs by lazy { getSharedPreferences("3gs", MODE_PRIVATE) }

    private var lenses: List<CameraController.Lens> = emptyList()
    private var lens: CameraController.Lens? = null
    private var lastBackLabel = "1"
    private var surfaceTexture: SurfaceTexture? = null
    private var resumed = false

    private var lookIndex = 0
    private var wide = true // 3:2 when true, 4:3 otherwise
    private var flash = CameraController.Flash.OFF
    private var format = Format.RAW
    private var shotFormat = Format.RAW
    private var hasFlash = false

    /** Zoom on the current lens, 1 = the lens as is. */
    private var zoom = 1f

    /** Zoom across all rear lenses, 1 = the main lens. */
    private var globalZoom = 1f

    /** True from asking for a lens change until that lens is live. */
    private var switching = false
    private var evRange = 0..0
    private var evStep = 1f
    private var ev = 0
    private var evDragStart = 0
    private var evHold = false
    private var evHoldX = 0f
    private var evHoldY = 0f

    private var deviceDegrees = 0

    /** Rotation that keeps the controls upright; the activity itself stays locked to portrait. */
    private var uiRotation = 0f
    private var developing = 0
    private var lastUri: Uri? = null
    private var shotLook: Look = Looks.all.first()
    private var shotRatio = 1.5f

    private var mode = Mode.PHOTO
    private val videoMode get() = mode == Mode.VIDEO
    private var fps = 30
    private var stream = Size(1920, 1080)
    private var recorder: VideoRecorder? = null
    private var recordStart = 0L
    private val tick = object : Runnable {
        override fun run() {
            val s = (System.currentTimeMillis() - recordStart) / 1000
            recTimer.text = android.text.SpannableString("\u25CF  " + String.format("%02d:%02d", s / 60, s % 60)).apply {
                setSpan(android.text.style.ForegroundColorSpan(getColor(R.color.rec)), 0, 1, 0)
            }
            recTimer.postDelayed(this, 500)
        }
    }

    private var topInset = 0

    /** The open lens gives sensor frames, and this phone has managed to develop them. */
    private var lensHasRaw = true
    private var rawDevelops = true
    private val rawUsable get() = lensHasRaw && rawDevelops

    /** Height of the label strip under the status bar; it shrinks when the picture needs the room. */
    private var topBarContent = 0
    private var fpsOptions = listOf(24, 30)

    /** Set when another app asked for a single photo or video (IMAGE_CAPTURE / VIDEO_CAPTURE). */
    private var captureRequest: String? = null
    private var outputUri: Uri? = null

    /** Opened from the lock screen: usable without unlocking, but shows nothing taken before. */
    private var launchedLocked = false

    private lateinit var orientation: OrientationEventListener

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        launchedLocked = getSystemService(KeyguardManager::class.java).isKeyguardLocked
        if (launchedLocked) setShowWhenLocked(true)
        window.setDecorFitsSystemWindows(false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        viewfinder = findViewById(R.id.viewfinder)
        frame = findViewById(R.id.frame)
        topBar = findViewById(R.id.topBar)
        bottom = findViewById(R.id.bottom)
        lensRow = findViewById(R.id.lensRow)
        shutter = findViewById(R.id.shutter)
        thumb = findViewById(R.id.thumb)
        hud = findViewById(R.id.hud)
        lookName = findViewById(R.id.lookName)
        focusRing = findViewById(R.id.focusRing)
        blink = findViewById(R.id.blink)
        flashLabel = findViewById(R.id.flash)
        aspectLabel = findViewById(R.id.aspect)
        lookLabel = findViewById(R.id.look)
        rawLabel = findViewById(R.id.raw)
        lookPicker = findViewById(R.id.lookPicker)
        modeRow = findViewById(R.id.modeRow)
        modePhoto = findViewById(R.id.modePhoto)
        modeVideo = findViewById(R.id.modeVideo)
        modePro = findViewById(R.id.modePro)
        proRow = findViewById(R.id.proRow)
        dial = findViewById(R.id.dial)
        evBar = findViewById(R.id.evBar)
        pro = ProPanel(this, proRow, dial, this)
        recTimer = findViewById(R.id.recTimer)
        flip = findViewById(R.id.flip)
        qrPill = findViewById(R.id.qrPill)
        qrText = findViewById(R.id.qrText)
        qrArrow = findViewById(R.id.qrArrow)

        // Saved by name, so adding or reordering looks never changes which one is selected.
        val savedLook = prefs.getString("lookName", null) ?: Looks.legacyOrder.getOrNull(prefs.getInt("look", -1))
        lookIndex = Looks.all.indexOfFirst { it.name == savedLook }.let { if (it < 0) Looks.clean else it }
        wide = prefs.getBoolean("wide", true)
        flash = CameraController.Flash.entries[prefs.getInt("flash", 0).coerceIn(0, 2)]
        format = Format.entries[prefs.getInt("format", 0).coerceIn(0, Format.entries.lastIndex)]
        lastBackLabel = prefs.getString("lens", "1") ?: "1"
        fps = prefs.getInt("fps", 30)
        mode = Mode.entries[prefs.getInt("mode", if (prefs.getBoolean("video", false)) 1 else 0).coerceIn(0, 2)]
        when (intent?.action) {
            MediaStore.ACTION_IMAGE_CAPTURE, MediaStore.ACTION_VIDEO_CAPTURE -> {
                captureRequest = intent.action
                mode = if (intent.action == MediaStore.ACTION_VIDEO_CAPTURE) Mode.VIDEO else Mode.PHOTO
                @Suppress("DEPRECATION")
                outputUri = intent.getParcelableExtra(MediaStore.EXTRA_OUTPUT)
                // Photos for other apps (documents, receipts) start ungraded; a look can still be chosen.
                lookIndex = Looks.all.indexOfFirst { it.name == "Clean" }.coerceAtLeast(0)
            }
            MediaStore.INTENT_ACTION_VIDEO_CAMERA -> mode = Mode.VIDEO
            MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA -> if (mode == Mode.VIDEO) mode = Mode.PHOTO
        }

        camera = CameraController(this, this)
        processor = PhotoProcessor(applicationContext)
        qrScanner = QrScanner(applicationContext)
        camera.setFlash(flash)
        applyFormat()
        developSamples()
        camera.videoFps = fps
        viewfinder.look = Looks.all[lookIndex]
        viewfinder.onQrFrame = { bitmap, done ->
            qrScanner.analyze(bitmap, onResult = { action ->
                if (action != null) runOnUiThread { onQrDetected(action) }
            }, onDone = done)
        }
        viewfinder.onSurfaceTexture = { st ->
            surfaceTexture = st
            startCamera()
        }
        qrPill.setOnClickListener { openCurrentQr() }
        qrPill.setOnLongClickListener {
            val action = currentQr ?: return@setOnLongClickListener false
            qrPill.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            QrScanner.copyToClipboard(this, action.rawValue)
            showHud("Copied")
            true
        }

        findViewById<View>(R.id.root).setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            topBar.layoutParams.height = bars.top + (if (topBarContent > 0) topBarContent else dp(TOP_BAR_DP).toInt())
            topBar.setPadding(0, bars.top, 0, 0)
            (bottom.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin = bars.bottom
            (recTimer.layoutParams as ViewGroup.MarginLayoutParams).topMargin = bars.top
            topInset = bars.top
            topBar.requestLayout()
            bottom.requestLayout()
            recTimer.requestLayout()
            layoutFrame()
            insets
        }

        thumb.clipToOutline = true
        shutter.setOnClickListener { shutterAction() }
        findViewById<View>(R.id.shutterPad).setOnClickListener { if (shutter.isEnabled) shutterAction() }
        flip.setOnClickListener { if (recorder == null) flip() }
        modePhoto.setOnClickListener { setMode(Mode.PHOTO) }
        modeVideo.setOnClickListener { setMode(Mode.VIDEO) }
        modePro.setOnClickListener { setMode(Mode.PRO) }
        if (captureRequest != null) {
            modeRow.visibility = View.INVISIBLE
            thumb.visibility = View.INVISIBLE
        }
        thumb.setOnClickListener { openLast() }
        flashLabel.setOnClickListener {
            flash = if (videoMode) {
                if (flash == CameraController.Flash.ON) CameraController.Flash.OFF else CameraController.Flash.ON
            } else {
                CameraController.Flash.entries[(flash.ordinal + 1) % 3]
            }
            camera.setFlash(flash)
            prefs.edit().putInt("flash", flash.ordinal).apply()
            updateLabels()
        }
        aspectLabel.setOnClickListener {
            if (videoMode) {
                if (recorder != null) return@setOnClickListener
                val options = listOf(24, 30, 60)
                fps = options[(options.indexOf(fps) + 1) % options.size]
                prefs.edit().putInt("fps", fps).apply()
                camera.videoFps = fps
                camera.setEv(ev)
                updateLabels()
                return@setOnClickListener
            }
            if (Looks.all[lookIndex].ratio != null) return@setOnClickListener
            wide = !wide
            prefs.edit().putBoolean("wide", wide).apply()
            layoutFrame()
            updateLabels()
        }
        setupLookLabel()
        rawLabel.setOnClickListener {
            if (!lensHasRaw) {
                showHud("This lens only gives JPEG")
                return@setOnClickListener
            }
            format = Format.entries[(format.ordinal + 1) % Format.entries.size]
            prefs.edit().putInt("format", format.ordinal).apply()
            applyFormat()
            updateLabels()
            showHud(format.hint)
        }

        bottom.addOnLayoutChangeListener { _, _, top, _, bottomPx, _, oldTop, _, oldBottom ->
            if (bottomPx - top != oldBottom - oldTop) layoutFrame()
        }
        setupGestures()
        setupZoomSwipe()
        buildPicker()
        updateLabels()
        updateProChrome()

        orientation = object : OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) {
                if (o == ORIENTATION_UNKNOWN) return
                val nearest = ((o + 45) / 90 * 90) % 360
                // Only commit once clearly in the new quadrant, so the controls don't flap at 45 degrees.
                val off = abs(o - nearest).let { if (it > 180) 360 - it else it }
                if (off < 35) setDeviceDegrees(nearest)
            }
        }

        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        }
        loadLastPhoto()
        LockScreenShortcut.apply(applicationContext)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        orientation.enable()
        viewfinder.onResume()
        startCamera()
        updateQrScanning()
    }

    override fun onPause() {
        if (recorder != null) stopRecording()
        resumed = false
        updateQrScanning()
        orientation.disable()
        camera.close()
        viewfinder.onPause()
        surfaceTexture = null
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        // Never left sitting on top of the lock screen once it is out of sight.
        if (launchedLocked) finish()
    }

    override fun onDestroy() {
        qrPill.removeCallbacks(hideQr)
        qrScanner.close()
        camera.release()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode != 1) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startCamera()
        else Toast.makeText(this, "3GS needs the camera permission", Toast.LENGTH_LONG).show()
    }

    private fun startCamera() {
        val st = surfaceTexture ?: return
        if (!resumed || checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        if (lenses.isEmpty()) {
            lenses = camera.lenses()
            buildLensRow()
        }
        val target = lens ?: lenses.firstOrNull { !it.front && it.label == lastBackLabel } ?: lenses.firstOrNull { !it.front } ?: lenses.firstOrNull() ?: return
        selectLens(target, st, zoom)
    }

    private fun selectLens(target: CameraController.Lens, st: SurfaceTexture? = surfaceTexture, lensZoom: Float = 1f) {
        lens = target
        zoom = lensZoom
        globalZoom = target.ratio * lensZoom
        if (!target.front) {
            lastBackLabel = target.label
            prefs.edit().putString("lens", target.label).apply()
        }
        updateLensRow()
        updateCrop()
        updateQrScanning()
        if (st != null) {
            switching = true
            camera.open(target, st, videoMode, lensZoom)
        }
    }

    /** Sets the zoom across lenses, moving to whichever lens covers it. While recording the lens stays put. */
    private fun applyZoom(target: Float) {
        val current = lens ?: return
        if (current.front) {
            zoom = target.coerceIn(1f, current.maxZoom)
            globalZoom = zoom
            camera.setZoom(zoom)
            showHud(formatZoom(zoom) + "\u00D7")
            return
        }
        val back = lenses.filter { !it.front }
        var z = target.coerceIn(back.first().ratio, back.last().ratio * back.last().maxZoom)
        if (recorder != null) z = z.coerceIn(current.ratio, current.ratio * current.maxZoom)
        globalZoom = z
        val wanted = if (recorder != null) current else lensFor(z, current)
        if (!switching) {
            if (wanted != current) {
                lensRow.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                selectLens(wanted, lensZoom = z / wanted.ratio)
            } else {
                zoom = z / current.ratio
                camera.setZoom(zoom)
            }
        }
        updateLensRow()
        showHud(formatZoom(z) + "\u00D7")
    }

    /** The longest lens that still covers [z]; a small margin stops flapping right at a lens boundary. */
    private fun lensFor(z: Float, current: CameraController.Lens): CameraController.Lens {
        if (z < current.ratio && z >= current.ratio * 0.97f) return current
        val back = lenses.filter { !it.front }
        return back.lastOrNull { it.ratio <= z * 1.001f } ?: back.first()
    }

    private fun flip() {
        val current = lens ?: return
        val next = if (current.front) lenses.firstOrNull { !it.front && it.label == lastBackLabel } ?: lenses.firstOrNull { !it.front }
        else lenses.firstOrNull { it.front }
        next?.let { selectLens(it) }
    }

    // ---- camera callbacks (camera thread) ----

    override fun onCameraReady(info: CameraController.Info) = runOnUiThread {
        stream = info.stream
        fpsOptions = info.fpsOptions
        evRange = info.evRange
        evStep = info.evStep
        hasFlash = info.hasFlash
        lensHasRaw = info.hasRaw
        applyFormat()
        if (lenses.none { it == info.lens }) {
            // The camera fell back to the logical camera; the lens list changed with it.
            lenses = camera.lenses()
            lens = info.lens
            buildLensRow()
        }
        pro.configure(info, ev)
        camera.setManual(if (mode == Mode.PRO) pro.manual() else null)
        updateLabels()
        switching = false
        // The finger may have kept moving while the lens was opening.
        if (!info.lens.front && abs(globalZoom - info.lens.ratio * zoom) > 0.01f) applyZoom(globalZoom)
    }

    override fun onMeter(iso: Int, exposureNs: Long) = runOnUiThread { pro.onMeter(iso, exposureNs) }

    override fun onManualChanged(manual: CameraController.Manual) = camera.setManual(manual).let { }

    override fun onEvChanged(ev: Int) {
        this.ev = ev
        camera.setEv(ev)
    }

    override fun onDialOpen(open: Boolean) = updateProChrome()

    override fun onShutter() = runOnUiThread {
        developing++
        shutter.isEnabled = developing < 2
        shutter.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        blink.animate().cancel()
        blink.alpha = 0.85f
        blink.animate().alpha(0f).setDuration(220).start()
    }

    override fun onJpeg(shot: CameraController.Shot) {
        val look = shotLook
        val frameNumber = if (look.frame == FrameStyle.FILM) nextFrameNumber() else 0
        val request = captureRequest
        processor.develop(shot, look, shotRatio, frameNumber, outputUri) { result ->
            runOnUiThread {
                shotDone()
                if (request != null) {
                    if (result.uri == null) {
                        Toast.makeText(this, "Could not save the photo", Toast.LENGTH_SHORT).show()
                    } else {
                        // With EXTRA_OUTPUT the caller reads its own uri; without it, it gets a small bitmap.
                        val data = Intent()
                        if (outputUri == null) data.putExtra("data", result.thumbnail as Bitmap?)
                        else data.data = outputUri
                        setResult(RESULT_OK, data)
                        finish()
                    }
                    return@runOnUiThread
                }
                showResult(result)
            }
        }
    }

    override fun onRaw(raw: CameraController.RawShot) {
        if (shotFormat == Format.DNG) {
            processor.saveDng(raw) { uri ->
                val preview = uri?.let { runCatching { contentResolver.loadThumbnail(it, Size(240, 240), null) }.getOrNull() }
                runOnUiThread {
                    shotDone()
                    if (uri == null) {
                        Toast.makeText(this, "Could not save the DNG", Toast.LENGTH_SHORT).show()
                    } else {
                        lastUri = uri
                        preview?.let { thumb.setImageBitmap(it) }
                    }
                }
            }
            return
        }
        val look = shotLook
        val frameNumber = if (look.frame == FrameStyle.FILM) nextFrameNumber() else 0
        processor.developRaw(raw, look, shotRatio, frameNumber) { result ->
            runOnUiThread {
                shotDone()
                if (result.rawFailed && rawDevelops) {
                    // Not every sensor or GPU can be developed here; from now on the camera's JPEG gets the look.
                    rawDevelops = false
                    applyFormat()
                    updateLabels()
                    Toast.makeText(this, "RAW is not available on this phone, using the camera JPEG", Toast.LENGTH_LONG).show()
                }
                showResult(result)
            }
        }
    }

    /**
     * Debug builds only: `am start ... --es develop <jpeg in the app's files dir>` runs that picture
     * through every look and saves the results, which is how the README samples are made.
     */
    private fun developSamples() {
        val name = intent?.getStringExtra("develop") ?: return
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0) return
        val bytes = runCatching { java.io.File(filesDir, name).readBytes() }.getOrNull() ?: return
        Looks.all.forEach { look ->
            processor.develop(CameraController.Shot(bytes, false, 0), look, look.ratio ?: 1.5f, 24, null) { result ->
                android.util.Log.i("3GS", "sample ${look.name} ${result.uri}")
            }
        }
    }

    private fun shotDone() {
        developing = maxOf(0, developing - 1)
        shutter.isEnabled = developing < 2
    }

    private fun showResult(result: PhotoProcessor.Result) {
        when {
            result.uri == null -> Toast.makeText(this, "Could not save the photo", Toast.LENGTH_SHORT).show()
            result.thumbnail == null -> {
                lastUri = result.uri
                Toast.makeText(this, "Development failed, kept the DNG", Toast.LENGTH_LONG).show()
            }
            else -> {
                lastUri = result.uri
                thumb.setImageBitmap(result.thumbnail)
            }
        }
    }

    override fun onCameraError(message: String) = runOnUiThread {
        developing = 0
        shutter.isEnabled = true
        Toast.makeText(this, "Camera: $message", Toast.LENGTH_SHORT).show()
    }

    // ---- actions ----

    private fun shutterAction() {
        if (videoMode) {
            if (recorder == null) startRecording() else stopRecording()
        } else {
            shoot()
        }
    }

    private fun setMode(next: Mode) {
        if (next == mode || recorder != null || captureRequest != null) return
        val streamsChange = (next == Mode.VIDEO) != videoMode
        mode = next
        prefs.edit().putInt("mode", next.ordinal).apply()
        if (videoMode && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2)
        }
        if (videoMode && flash == CameraController.Flash.AUTO) {
            flash = CameraController.Flash.OFF
            camera.setFlash(flash)
        }
        camera.setManual(if (next == Mode.PRO) pro.manual() else null)
        if (next != Mode.PRO) pro.close()
        layoutFrame()
        updateLabels()
        updateProChrome()
        // Photo and Pro share the same camera streams; only video needs a different session.
        if (streamsChange) lens?.let { selectLens(it, lensZoom = zoom) }
    }

    /** The Pro row and its dial live above the bottom of the frame; the zoom capsule moves up to clear them. */
    private fun updateProChrome() {
        val isPro = mode == Mode.PRO
        proRow.visibility = if (isPro) View.VISIBLE else View.GONE
        val dialOpen = dial.visibility == View.VISIBLE
        (lensRow.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin = dp(if (isPro) 68f else 16f).toInt()
        lensRow.requestLayout()
        lensRow.visibility = if (dialOpen) View.INVISIBLE else View.VISIBLE
        (qrPill.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin = dp(if (isPro) 118f else 66f).toInt()
        qrPill.requestLayout()
        if (dialOpen) dismissQr()
        updateQrScanning()
    }

    private fun applyFormat() {
        val developsRaw = captureRequest == null && format != Format.JPEG && (rawUsable || (format == Format.DNG && lensHasRaw))
        camera.saveRaw = developsRaw
        camera.saveJpeg = !developsRaw
        camera.rawReference = developsRaw && format == Format.RAW
    }

    private fun startRecording() {
        if (lens == null) return
        val audio = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val target = if (captureRequest == MediaStore.ACTION_VIDEO_CAPTURE) outputUri else null
        val r = try {
            // The stream is landscape; frames are drawn upright for a phone held in portrait.
            VideoRecorder(applicationContext, stream.height, stream.width, effectiveFps(), deviceDegrees, audio, target)
        } catch (e: Exception) {
            Toast.makeText(this, "Could not start recording: ${e.message}", Toast.LENGTH_LONG).show()
            return
        }
        recorder = r
        viewfinder.startRecording(r)
        recordStart = System.currentTimeMillis()
        recTimer.text = "00:00"
        recTimer.visibility = View.VISIBLE
        topBar.animate().alpha(0f).setDuration(150).withEndAction { if (recorder != null) topBar.visibility = View.INVISIBLE }.start()
        recTimer.post(tick)
        shutter.isSelected = true
        shutter.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        setRecordingChrome(true)
        updateQrScanning()
    }

    private fun stopRecording() {
        val r = recorder ?: return
        recorder = null
        recTimer.removeCallbacks(tick)
        recTimer.visibility = View.GONE
        topBar.visibility = View.VISIBLE
        topBar.animate().alpha(1f).setDuration(150).start()
        shutter.isSelected = false
        shutter.isEnabled = false
        shutter.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        setRecordingChrome(false)
        updateQrScanning()
        val request = captureRequest
        viewfinder.stopRecording {
            Thread {
                val uri = r.stop()
                val thumbnail = uri?.let { runCatching { contentResolver.loadThumbnail(it, Size(240, 240), null) }.getOrNull() }
                runOnUiThread {
                    shutter.isEnabled = true
                    if (uri == null) {
                        Toast.makeText(this, "Recording failed", Toast.LENGTH_SHORT).show()
                    } else if (request != null) {
                        setResult(RESULT_OK, Intent().setData(uri))
                        finish()
                    } else {
                        lastUri = uri
                        thumbnail?.let { thumb.setImageBitmap(it) }
                    }
                }
            }.start()
        }
    }

    /** Camera flip, mode and frame rate stay put while recording. Zoom still works within the current lens. */
    private fun setRecordingChrome(recording: Boolean) {
        val a = if (recording) 0f else 1f
        flip.animate().alpha(a).setDuration(150).start()
        modeRow.animate().alpha(if (captureRequest != null) 0f else a).setDuration(150).start()
        thumb.animate().alpha(if (captureRequest != null) 0f else a).setDuration(150).start()
        aspectLabel.isEnabled = !recording
    }

    private fun shoot() {
        if (!shutter.isEnabled || lens == null) return
        shotLook = Looks.all[lookIndex]
        shotRatio = currentRatio()
        shotFormat = format
        camera.capture(deviceDegrees)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            if (event.repeatCount == 0) shutterAction()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun changeLook(step: Int) = setLook((lookIndex + step + Looks.all.size) % Looks.all.size)

    private fun setLook(index: Int) {
        val ratioBefore = currentRatio()
        lookIndex = index
        val look = Looks.all[lookIndex]
        viewfinder.look = look
        if (captureRequest == null) prefs.edit().putString("lookName", look.name).apply()
        if (currentRatio() != ratioBefore) layoutFrame()
        updateLabels()
        lookName.text = look.name.uppercase()
        lookName.animate().cancel()
        lookName.alpha = 1f
        lookName.animate().alpha(0f).setStartDelay(900).setDuration(500).start()
    }

    private fun openLast() {
        val uri = lastUri ?: return
        if (launchedLocked) {
            // The gallery cannot appear over the lock screen, so ask for the unlock first.
            getSystemService(KeyguardManager::class.java).requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() {
                    launchedLocked = false
                    setShowWhenLocked(false)
                    openLast()
                }
            })
            return
        }
        try {
            val type = contentResolver.getType(uri) ?: "image/jpeg"
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (e: Exception) {
            Toast.makeText(this, "No app to open the photo", Toast.LENGTH_SHORT).show()
        }
    }

    private fun loadLastPhoto() {
        if (launchedLocked) return
        Thread {
            try {
                val projection = arrayOf(MediaStore.Images.Media._ID)
                contentResolver.query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, projection,
                    "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ? AND ${MediaStore.Images.Media.MIME_TYPE} = ?",
                    arrayOf("DCIM/3GS%", "image/jpeg"), "${MediaStore.Images.Media.DATE_ADDED} DESC",
                )?.use { c ->
                    if (c.moveToFirst()) {
                        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, c.getLong(0))
                        val bmp = contentResolver.loadThumbnail(uri, Size(240, 240), null)
                        runOnUiThread {
                            if (lastUri == null) {
                                lastUri = uri
                                thumb.setImageBitmap(bmp)
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }.start()
    }

    // ---- layout ----

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    /**
     * The frame sits between the top bar and the controls. A format taller than that space (9:16
     * video) keeps the full width and rests on the controls, with the top bar floating over it.
     */
    private fun layoutFrame() {
        val root = findViewById<View>(R.id.root)
        if (root.height == 0 || bottom.height == 0) {
            root.post { layoutFrame() }
            return
        }
        val top = topInset + dp(TOP_BAR_DP).toInt()
        val bottomEdge = root.height - bottom.height - (bottom.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin
        val space = bottomEdge - top
        var w = root.width
        var h = (w * currentRatio()).roundToInt()
        val y: Int
        if (h <= space) {
            y = top + (space - h) / 2
        } else if (h <= bottomEdge) {
            y = bottomEdge - h
        } else {
            h = bottomEdge
            w = (h / currentRatio()).roundToInt()
            y = 0
        }
        val lp = frame.layoutParams as FrameLayout.LayoutParams
        lp.width = w
        lp.height = h
        lp.gravity = android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL
        lp.topMargin = y
        frame.layoutParams = lp
        // The labels live in whatever is left above the picture, so a tall frame never sits under them.
        val content = (y - topInset).coerceIn(dp(TOP_BAR_MIN_DP).toInt(), dp(TOP_BAR_DP).toInt())
        if (content != topBarContent || topBar.layoutParams.height != topInset + content) {
            topBarContent = content
            topBar.layoutParams.height = topInset + content
            topBar.requestLayout()
            fitTopLabels()
        }
        // A fade behind the top bar only when the picture still runs under it.
        topBar.background = if (y < topInset + content) getDrawable(R.drawable.top_scrim) else null
        updateCrop()
    }

    /** Long side over short side of the frame being shot: the look's own format, else the 3:2 / 4:3 setting. */
    private fun currentRatio() = if (videoMode) 16f / 9f else Looks.all[lookIndex].ratio ?: if (wide) 1.5f else 4f / 3f

    /** Portrait camera image is 3:4. Narrower frames trim the sides, wider ones (1:1) trim top and bottom. */
    private fun updateCrop() {
        val frameAspect = 1f / currentRatio()
        val camera = if (videoMode) 9f / 16f else 3f / 4f
        val sx = if (frameAspect <= camera) frameAspect / camera else 1f
        val sy = if (frameAspect <= camera) 1f else camera / frameAspect
        viewfinder.cropScale = floatArrayOf(sx, sy)
        viewfinder.cropOffset = floatArrayOf((1f - sx) / 2f, (1f - sy) / 2f)
    }

    /** Film looks count frames like a 36-exposure roll. */
    private fun nextFrameNumber(): Int {
        val n = prefs.getInt("roll", 0) % 36 + 1
        prefs.edit().putInt("roll", n).apply()
        return n
    }

    private fun effectiveFps() = if (fps in fpsOptions) fps else 30

    private fun updateLabels() {
        // On two lines when the phone is sideways, so the turned label fits the height of the bar.
        val gap = if (uiRotation != 0f) "\n" else " "
        flashLabel.text = if (videoMode) "torch$gap${if (flash == CameraController.Flash.ON) "on" else "off"}" else "flash$gap${flash.name.lowercase()}"
        flashLabel.alpha = if (hasFlash) 1f else 0.35f
        flashLabel.isEnabled = hasFlash
        flashLabel.setTextColor(getColor(if (flash != CameraController.Flash.OFF && hasFlash) R.color.amber else R.color.paper_dim))
        val forced = Looks.all[lookIndex].ratio
        aspectLabel.text = when {
            forced == 1f -> "1:1"
            forced != null -> "3:2"
            wide -> "3:2"
            else -> "4:3"
        }
        aspectLabel.alpha = if (forced != null) 0.35f else 1f
        if (videoMode) {
            // A lens that cannot do the chosen rate records at 30; the label says what you actually get.
            aspectLabel.text = "${effectiveFps()} fps"
            aspectLabel.alpha = 1f
        }
        rawLabel.visibility = if (videoMode || captureRequest != null) View.GONE else View.VISIBLE
        val formatWorks = rawUsable || (format == Format.DNG && lensHasRaw)
        rawLabel.text = if (formatWorks) format.label else Format.JPEG.label
        rawLabel.alpha = if (lensHasRaw) 1f else 0.35f
        modePhoto.setTextColor(getColor(if (mode == Mode.PHOTO) R.color.paper else R.color.paper_dim))
        modeVideo.setTextColor(getColor(if (mode == Mode.VIDEO) R.color.paper else R.color.paper_dim))
        modePro.setTextColor(getColor(if (mode == Mode.PRO) R.color.paper else R.color.paper_dim))
        shutter.setBackgroundResource(if (videoMode) R.drawable.shutter_video else R.drawable.shutter)
        lookLabel.text = Looks.all[lookIndex].name
        lookLabel.setTextColor(getColor(R.color.paper))
        rawLabel.setTextColor(getColor(if (format != Format.JPEG && formatWorks) R.color.amber else R.color.paper_dim))
        fitTopLabels()
    }

    /** Sideways, a label runs along the height of the bar; a long one (a filter name) shrinks to fit it. */
    private fun fitTopLabels() {
        val limit = (if (topBarContent > 0) topBarContent.toFloat() else dp(TOP_BAR_DP)) - dp(12f)
        for (label in listOf(flashLabel, aspectLabel, lookLabel, rawLabel)) {
            label.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
            if (uiRotation == 0f) continue
            val shown = label.text.toString().uppercase()
            val widest = shown.lines().maxOf { label.paint.measureText(it) }
            if (widest > limit) label.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, label.textSize * limit / widest)
        }
    }

    private fun buildLensRow() {
        lensRow.removeAllViews()
        for (l in lenses.filter { !it.front }) {
            val chip = TextView(this).apply {
                text = l.label
                gravity = android.view.Gravity.CENTER
                textSize = 12f
                letterSpacing = 0.06f
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                tag = l
                rotation = uiRotation
            }
            lensRow.addView(chip, LinearLayout.LayoutParams(dp(46f).toInt(), LinearLayout.LayoutParams.MATCH_PARENT))
        }
        updateLensRow()
    }

    private fun updateLensRow() {
        val current = lens
        lensRow.animate().alpha(if (current?.front == true) 0f else 1f).setDuration(150).start()
        for (i in 0 until lensRow.childCount) {
            val chip = lensRow.getChildAt(i) as TextView
            val l = chip.tag as CameraController.Lens
            chip.text = when {
                l != current -> l.label
                zoom > 1.01f -> formatZoom(globalZoom) + "\u00D7"
                else -> l.label + "\u00D7"
            }
            chip.setTextColor(getColor(if (l == current) R.color.amber else R.color.paper_dim))
        }
    }

    private fun formatZoom(z: Float) = if (z < 10f) String.format("%.1f", z).trimEnd('0').trimEnd('.') else z.roundToInt().toString()

    // ---- gestures ----

    private fun setupGestures() {
        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                applyZoom(globalZoom * d.scaleFactor)
                return true
            }
        })
        var gesture = 0 // 0 undecided, 1 exposure drag, 2 look swipe
        val gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                gesture = 0
                evDragStart = ev
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (lookPicker.visibility == View.VISIBLE) hidePicker() else focusAt(e.x, e.y)
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                if (gesture != 0 || scale.isInProgress || lookPicker.visibility == View.VISIBLE) return
                viewfinder.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                if (!canAdjustEv()) {
                    showHud("Exposure is manual")
                    return
                }
                evHold = true
                evHoldX = e.x
                evHoldY = e.y
                evDragStart = ev
                focusAt(e.x, e.y)
                showEvBar(e.x, e.y)
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                ev = 0
                pro.setEv(0)
                camera.resetFocusAndExposure()
                showHud("auto")
                return true
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                if (e1 == null || scale.isInProgress || e2.pointerCount > 1) return false
                val (ux, uy) = userDelta(e2.x - e1.x, e2.y - e1.y)
                if (gesture == 0 && (abs(ux) > dp(16f) || abs(uy) > dp(16f))) {
                    gesture = if (abs(uy) > abs(ux)) 1 else 2
                    if (gesture == 1 && canAdjustEv()) showEvBar(e1.x, e1.y)
                }
                if (gesture == 1 && canAdjustEv()) adjustEv(-uy)
                return true
            }

            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (e1 == null || gesture != 2) return false
                val (ux, _) = userDelta(e2.x - e1.x, e2.y - e1.y)
                if (abs(ux) > dp(48f)) changeLook(if (ux < 0) 1 else -1)
                return true
            }
        })
        viewfinder.setOnTouchListener { _, e ->
            val ended = e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL
            if (evHold && e.actionMasked == MotionEvent.ACTION_MOVE) {
                val (_, uy) = userDelta(e.x - evHoldX, e.y - evHoldY)
                adjustEv(-uy)
                return@setOnTouchListener true
            }
            scale.onTouchEvent(e)
            gestures.onTouchEvent(e)
            if (ended) {
                evHold = false
                evBar.animate().alpha(0f).setDuration(250).start()
            }
            true
        }
    }

    private fun canAdjustEv() = evRange.last > evRange.first && !(mode == Mode.PRO && pro.exposureManual)

    /** [upPx] is how far the finger has moved towards the top of the picture as the phone is held. */
    private fun adjustEv(upPx: Float) {
        val span = evRange.last - evRange.first
        ev = (evDragStart + upPx / dp(180f) * span).roundToInt().coerceIn(evRange)
        camera.setEv(ev)
        pro.setEv(ev)
        evBar.level = (ev - evRange.first).toFloat() / span
        showHud(if (ev == 0) "0 EV" else String.format("%+.1f EV", ev * evStep))
    }

    private fun showEvBar(x: Float, y: Float) {
        evDragStart = ev
        evBar.level = (ev - evRange.first).toFloat() / (evRange.last - evRange.first)
        val gap = dp(40f)
        evBar.x = if (x + gap + evBar.width < frame.width) x + gap else x - gap - evBar.width
        evBar.y = (y - evBar.height / 2f).coerceIn(0f, (frame.height - evBar.height).toFloat())
        evBar.animate().cancel()
        evBar.alpha = 1f
    }

    /** A drag on the portrait-locked view, expressed as the phone is actually being held. */
    private fun userDelta(tx: Float, ty: Float): Pair<Float, Float> = when (uiRotation) {
        -90f -> -ty to tx
        90f -> ty to -tx
        else -> tx to ty
    }

    /** Hold the filter name for the list, slide onto a filter and let go. A plain tap goes back to Clean. */
    private fun setupLookLabel() {
        var held = false
        val hold = Runnable {
            held = true
            lookLabel.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            showPicker(drag = true)
        }
        lookLabel.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    held = false
                    lookLabel.postDelayed(hold, ViewConfiguration.getLongPressTimeout().toLong())
                }
                MotionEvent.ACTION_MOVE -> if (held && pickerDragging) {
                    val origin = IntArray(2).also { frame.getLocationOnScreen(it) }
                    pickerTrack(e.rawX - origin[0], e.rawY - origin[1])
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    lookLabel.removeCallbacks(hold)
                    if (held) {
                        pickerDragging = false
                        // Released on a look: take it. Released elsewhere: leave the list open for tapping.
                        if (pickerHover >= 0 && e.actionMasked == MotionEvent.ACTION_UP) pickLook(pickerHover) else highlightPicker(-1)
                    } else if (e.actionMasked == MotionEvent.ACTION_UP) {
                        when {
                            lookPicker.visibility == View.VISIBLE -> hidePicker()
                            lookIndex != Looks.clean -> setLook(Looks.clean)
                            else -> showHud("Hold for filters")
                        }
                    }
                }
            }
            true
        }
    }

    /** Drag along the zoom capsule to change zoom continuously; tap a number to jump to that lens. */
    private fun setupZoomSwipe() {
        var downX = 0f
        var startZoom = 1f
        var swiping = false
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        val perPixel = ln(6f) / dp(140f)
        lensRow.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.x
                    startZoom = globalZoom
                    swiping = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.x - downX
                    if (!swiping && abs(dx) > slop) swiping = true
                    if (swiping) applyZoom(startZoom * exp(dx * perPixel))
                }
                MotionEvent.ACTION_UP -> if (!swiping && recorder == null) {
                    for (i in 0 until lensRow.childCount) {
                        val chip = lensRow.getChildAt(i)
                        if (e.x >= chip.left && e.x < chip.right) applyZoom((chip.tag as CameraController.Lens).ratio)
                    }
                }
            }
            true
        }
    }

    private fun setDeviceDegrees(degrees: Int) {
        if (degrees == deviceDegrees) return
        deviceDegrees = degrees
        // Upside down keeps the last layout, as most cameras do.
        val next = when (degrees) {
            90 -> -90f
            270 -> 90f
            0 -> 0f
            else -> return
        }
        if (next == uiRotation) return
        uiRotation = next
        updateLabels()
        val animated = mutableListOf(thumb, flip, flashLabel, aspectLabel, lookLabel, rawLabel) + pro.cells
        animated.forEach { it.animate().rotation(next).setDuration(200).start() }
        for (i in 0 until lensRow.childCount) lensRow.getChildAt(i).animate().rotation(next).setDuration(200).start()
        // These also run alpha fades, so they turn immediately rather than sharing an animator.
        listOf(hud, lookName, recTimer, evBar, lookPicker, qrPill).forEach { it.rotation = next }
        dial.labelRotation = next
    }

    private fun focusAt(x: Float, y: Float) {
        val l = lens ?: return
        val crop = viewfinder.cropScale
        val off = viewfinder.cropOffset
        var dx = off[0] + x / frame.width * crop[0]
        val dy = off[1] + y / frame.height * crop[1]
        // Display coordinates back to sensor coordinates: undo the selfie mirror, then the sensor rotation.
        if (l.front) dx = 1f - dx
        val sensor = (getSystemService(CameraManager::class.java)
            .getCameraCharacteristics(l.cameraId).get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90)
        val (sx, sy) = when (sensor) {
            90 -> dy to 1f - dx
            180 -> 1f - dx to 1f - dy
            270 -> 1f - dy to dx
            else -> dx to dy
        }
        camera.focusAt(sx, sy)

        focusRing.animate().cancel()
        focusRing.x = x - focusRing.width / 2f
        focusRing.y = y - focusRing.height / 2f
        focusRing.alpha = 1f
        focusRing.scaleX = 1.4f
        focusRing.scaleY = 1.4f
        focusRing.animate().scaleX(1f).scaleY(1f).setDuration(180).withEndAction {
            focusRing.animate().alpha(0f).setStartDelay(1200).setDuration(400).start()
        }.start()
    }

    // ---- look picker ----

    private fun buildPicker() {
        lookPicker.removeAllViews()
        val rowH = dp(46f).toInt()
        val sw = dp(16f).toInt()
        Looks.all.forEachIndexed { i, look ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(20f).toInt(), 0, dp(20f).toInt(), 0)
                setOnClickListener { pickLook(i) }
            }
            val swatch = View(this).apply { background = swatchDrawable(look) }
            row.addView(swatch, LinearLayout.LayoutParams(sw, sw).apply { marginEnd = dp(16f).toInt() })
            row.addView(TextView(this).apply {
                text = look.name.uppercase()
                textSize = 14f
                letterSpacing = 0.16f
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            })
            lookPicker.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, rowH))
        }
    }

    private fun swatchDrawable(look: Look) = android.graphics.drawable.GradientDrawable().apply {
        shape = android.graphics.drawable.GradientDrawable.OVAL
        when (look.swatch.size) {
            0 -> setStroke(dp(1.5f).toInt(), getColor(R.color.paper))
            1 -> {
                setColor(look.swatch[0])
                setStroke(dp(1f).toInt(), 0x33FFFFFF)
            }
            else -> {
                // Hard diagonal split between the two colours.
                orientation = android.graphics.drawable.GradientDrawable.Orientation.TL_BR
                setColors(intArrayOf(look.swatch[0], look.swatch[0], look.swatch[1], look.swatch[1]), floatArrayOf(0f, 0.5f, 0.5f, 1f))
                setStroke(dp(1f).toInt(), 0x33FFFFFF)
            }
        }
    }

    private fun showPicker(drag: Boolean) {
        pickerDragging = drag
        pickerHover = -1
        highlightPicker(-1)
        lookName.animate().cancel()
        lookName.alpha = 0f
        if (lookPicker.visibility != View.VISIBLE) {
            lookPicker.alpha = 0f
            lookPicker.visibility = View.VISIBLE
            lookPicker.animate().alpha(1f).setDuration(120).start()
        }
        updateQrScanning()
    }

    private fun hidePicker() {
        pickerDragging = false
        lookPicker.animate().alpha(0f).setDuration(120).withEndAction {
            lookPicker.visibility = View.GONE
            updateQrScanning()
        }.start()
    }

    /** Finger position in frame coordinates while holding: highlight the look underneath. */
    private fun pickerTrack(x: Float, y: Float) {
        // The list may be turned with the phone: bring the finger into the list's own coordinates.
        val dx = x - (lookPicker.left + lookPicker.width / 2f)
        val dy = y - (lookPicker.top + lookPicker.height / 2f)
        val angle = Math.toRadians(uiRotation.toDouble())
        val localX = (dx * cos(angle) + dy * sin(angle)).toFloat() + lookPicker.width / 2f
        val localY = (-dx * sin(angle) + dy * cos(angle)).toFloat() + lookPicker.height / 2f
        val slack = dp(40f)
        var hit = -1
        if (localX >= -slack && localX <= lookPicker.width + slack) {
            for (i in 0 until lookPicker.childCount) {
                val row = lookPicker.getChildAt(i)
                if (localY >= row.top && localY < row.bottom) hit = i
            }
        }
        if (hit != pickerHover) {
            pickerHover = hit
            highlightPicker(hit)
            if (hit >= 0) viewfinder.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
    }

    private fun highlightPicker(hover: Int) {
        for (i in 0 until lookPicker.childCount) {
            val row = lookPicker.getChildAt(i) as LinearLayout
            row.setBackgroundColor(if (i == hover) 0x1FEDE6DA else 0)
            (row.getChildAt(1) as TextView).setTextColor(getColor(if (i == lookIndex) R.color.amber else R.color.paper))
        }
    }

    private fun pickLook(index: Int) {
        hidePicker()
        if (index != lookIndex) setLook(index) else highlightPicker(-1)
    }

    // ---- QR scanner ----

    private fun updateQrScanning() {
        val active = resumed &&
            !videoMode &&
            recorder == null &&
            captureRequest == null &&
            lens?.front != true &&
            lookPicker.visibility != View.VISIBLE &&
            dial.visibility != View.VISIBLE
        viewfinder.qrEnabled = active
        if (!active) dismissQr()
    }

    private fun onQrDetected(action: QrScanner.Action) {
        if (!viewfinder.qrEnabled) return
        val changed = currentQr?.rawValue != action.rawValue
        currentQr = action
        qrText.text = action.label
        qrArrow.text = if (action.kind == QrScanner.Kind.TEXT) "\u2398" else "\u2197"
        qrPill.removeCallbacks(hideQr)
        qrPill.postDelayed(hideQr, QR_HOLD_MS)
        if (qrPill.visibility != View.VISIBLE) {
            qrPill.alpha = 0f
            qrPill.scaleX = 0.96f
            qrPill.scaleY = 0.96f
            qrPill.visibility = View.VISIBLE
            qrPill.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(160).start()
        } else {
            qrPill.animate().cancel()
            qrPill.alpha = 1f
            qrPill.scaleX = 1f
            qrPill.scaleY = 1f
        }
        if (changed && lastHapticQrRaw != action.rawValue) {
            lastHapticQrRaw = action.rawValue
            qrPill.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
    }

    private fun dismissQr() {
        qrPill.removeCallbacks(hideQr)
        currentQr = null
        lastHapticQrRaw = null
        if (qrPill.visibility != View.VISIBLE) return
        qrPill.animate().alpha(0f).setDuration(160).withEndAction {
            if (currentQr == null) qrPill.visibility = View.GONE
        }.start()
    }

    private fun openCurrentQr() {
        val action = currentQr ?: return
        qrPill.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        if (launchedLocked && action.kind != QrScanner.Kind.TEXT) {
            getSystemService(KeyguardManager::class.java).requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() {
                    launchedLocked = false
                    setShowWhenLocked(false)
                    QrScanner.execute(this@MainActivity, action)?.let { showHud(it) }
                }
            })
            return
        }
        QrScanner.execute(this, action)?.let { showHud(it) }
    }

    private fun showHud(text: String) {
        hud.text = text
        hud.animate().cancel()
        hud.alpha = 1f
        hud.animate().alpha(0f).setStartDelay(900).setDuration(400).start()
    }

    companion object {
        /** Tall enough for the filter name to stand on end when the phone is sideways. */
        private const val TOP_BAR_DP = 78f
        private const val TOP_BAR_MIN_DP = 40f
        private const val QR_HOLD_MS = 1800L
    }
}
