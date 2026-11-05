package com.emilgigov.threegs

import android.Manifest
import android.app.Activity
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
import kotlin.math.roundToInt

class MainActivity : Activity(), CameraController.Listener {

    private lateinit var camera: CameraController
    private lateinit var processor: PhotoProcessor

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
    private lateinit var recTimer: TextView
    private lateinit var flip: View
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
    private var raw = false
    private var hasFlash = false

    private var zoom = 1f
    private var evRange = 0..0
    private var evStep = 1f
    private var ev = 0
    private var evDragStart = 0

    private var deviceDegrees = 0
    private var developing = 0
    private var lastUri: Uri? = null
    private var shotLook: Look = Looks.all.first()
    private var shotRatio = 1.5f

    private var videoMode = false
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

    /** Set when another app asked for a single photo or video (IMAGE_CAPTURE / VIDEO_CAPTURE). */
    private var topInset = 0
    private var fpsOptions = listOf(24, 30)
    private var captureRequest: String? = null
    private var outputUri: Uri? = null

    private lateinit var orientation: OrientationEventListener

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
        recTimer = findViewById(R.id.recTimer)
        flip = findViewById(R.id.flip)

        lookIndex = prefs.getInt("look", 0).coerceIn(0, Looks.all.lastIndex)
        wide = prefs.getBoolean("wide", true)
        flash = CameraController.Flash.entries[prefs.getInt("flash", 0).coerceIn(0, 2)]
        raw = prefs.getBoolean("raw", false)
        lastBackLabel = prefs.getString("lens", "1") ?: "1"
        fps = prefs.getInt("fps", 30)
        videoMode = prefs.getBoolean("video", false)
        when (intent?.action) {
            MediaStore.ACTION_IMAGE_CAPTURE, MediaStore.ACTION_VIDEO_CAPTURE -> {
                captureRequest = intent.action
                videoMode = intent.action == MediaStore.ACTION_VIDEO_CAPTURE
                @Suppress("DEPRECATION")
                outputUri = intent.getParcelableExtra(MediaStore.EXTRA_OUTPUT)
                // Photos for other apps (documents, receipts) start ungraded; a look can still be chosen.
                lookIndex = Looks.all.indexOfFirst { it.name == "Clean" }.coerceAtLeast(0)
            }
            MediaStore.INTENT_ACTION_VIDEO_CAMERA -> videoMode = true
            MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA -> videoMode = false
        }

        camera = CameraController(this, this)
        processor = PhotoProcessor(applicationContext)
        camera.setFlash(flash)
        camera.rawEnabled = raw
        camera.videoFps = fps
        viewfinder.look = Looks.all[lookIndex]
        camera.slowSensor = Looks.all[lookIndex].slowShutter
        viewfinder.onSurfaceTexture = { st ->
            surfaceTexture = st
            startCamera()
        }

        findViewById<View>(R.id.root).setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            topBar.layoutParams.height = bars.top + dp(56f).toInt()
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
        flip.setOnClickListener { if (recorder == null) flip() }
        modePhoto.setOnClickListener { setMode(false) }
        modeVideo.setOnClickListener { setMode(true) }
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
        lookLabel.setOnClickListener { changeLook(1) }
        lookLabel.setOnLongClickListener { showPicker(drag = false); true }
        rawLabel.setOnClickListener {
            raw = !raw
            camera.rawEnabled = raw
        camera.videoFps = fps
            prefs.edit().putBoolean("raw", raw).apply()
            updateLabels()
            showHud(if (raw) "RAW + JPEG" else "JPEG only")
        }

        bottom.addOnLayoutChangeListener { _, _, top, _, bottomPx, _, oldTop, _, oldBottom ->
            if (bottomPx - top != oldBottom - oldTop) layoutFrame()
        }
        setupGestures()
        buildPicker()
        updateLabels()

        orientation = object : OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) {
                if (o == ORIENTATION_UNKNOWN) return
                deviceDegrees = ((o + 45) / 90 * 90) % 360
            }
        }

        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        }
        loadLastPhoto()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        orientation.enable()
        viewfinder.onResume()
        startCamera()
    }

    override fun onPause() {
        if (recorder != null) stopRecording()
        resumed = false
        orientation.disable()
        camera.close()
        viewfinder.onPause()
        surfaceTexture = null
        super.onPause()
    }

    override fun onDestroy() {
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
        selectLens(target, st)
    }

    private fun selectLens(target: CameraController.Lens, st: SurfaceTexture? = surfaceTexture) {
        lens = target
        zoom = 1f
        ev = 0
        if (!target.front) {
            lastBackLabel = target.label
            prefs.edit().putString("lens", target.label).apply()
        }
        updateLensRow()
        updateCrop()
        if (st != null) camera.open(target, st, videoMode)
    }

    private fun flip() {
        val current = lens ?: return
        val next = if (current.front) lenses.firstOrNull { !it.front && it.label == lastBackLabel } ?: lenses.firstOrNull { !it.front }
        else lenses.firstOrNull { it.front }
        next?.let { selectLens(it) }
    }

    // ---- camera callbacks (camera thread) ----

    override fun onCameraReady(lens: CameraController.Lens, evRange: IntRange, evStep: Float, hasFlash: Boolean, stream: Size, fpsOptions: List<Int>) = runOnUiThread {
        this.stream = stream
        this.fpsOptions = fpsOptions
        this.evRange = evRange
        this.evStep = evStep
        this.hasFlash = hasFlash
        if (lenses.none { it == lens }) {
            // The camera fell back to the logical camera; the lens list changed with it.
            lenses = camera.lenses()
            this.lens = lens
            buildLensRow()
        }
        updateLabels()
    }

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
                developing = maxOf(0, developing - 1)
                shutter.isEnabled = developing < 2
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
                if (result.uri != null) {
                    lastUri = result.uri
                    thumb.setImageBitmap(result.thumbnail)
                } else {
                    Toast.makeText(this, "Could not save the photo", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    override fun onRaw(raw: CameraController.RawShot) {
        processor.saveRaw(raw) { uri ->
            if (uri == null) runOnUiThread { Toast.makeText(this, "RAW save failed", Toast.LENGTH_SHORT).show() }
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

    private fun setMode(video: Boolean) {
        if (video == videoMode || recorder != null || captureRequest != null) return
        videoMode = video
        prefs.edit().putBoolean("video", video).apply()
        if (video && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2)
        }
        if (videoMode && flash == CameraController.Flash.AUTO) {
            flash = CameraController.Flash.OFF
            camera.setFlash(flash)
        }
        layoutFrame()
        updateLabels()
        lens?.let { selectLens(it) }
    }

    private fun startRecording() {
        if (lens == null) return
        val audio = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val target = if (captureRequest == MediaStore.ACTION_VIDEO_CAPTURE) outputUri else null
        val r = try {
            // The stream is landscape; frames are drawn upright for a phone held in portrait.
            val look = Looks.all[lookIndex]
            // Low-fi looks record small; sizes stay even for the encoder.
            val short = look.videoShortSide ?: stream.height
            val long = (short * stream.width / stream.height) / 2 * 2
            VideoRecorder(applicationContext, short, long, effectiveFps(), deviceDegrees, audio, target, look.videoBitrate)
        } catch (e: Exception) {
            Toast.makeText(this, "Could not start recording: ${e.message}", Toast.LENGTH_LONG).show()
            return
        }
        recorder = r
        viewfinder.startRecording(r)
        recordStart = System.currentTimeMillis()
        recTimer.text = "00:00"
        recTimer.visibility = View.VISIBLE
        topBar.animate().alpha(0f).setDuration(150).start()
        recTimer.post(tick)
        shutter.isSelected = true
        shutter.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        setRecordingChrome(true)
    }

    private fun stopRecording() {
        val r = recorder ?: return
        recorder = null
        recTimer.removeCallbacks(tick)
        recTimer.visibility = View.GONE
        topBar.animate().alpha(1f).setDuration(150).start()
        shutter.isSelected = false
        shutter.isEnabled = false
        shutter.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        setRecordingChrome(false)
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

    /** Lenses, camera flip, mode and frame rate stay put while recording. */
    private fun setRecordingChrome(recording: Boolean) {
        val a = if (recording) 0f else 1f
        lensRow.animate().alpha(if (recording || lens?.front == true) 0f else 1f).setDuration(150).start()
        for (i in 0 until lensRow.childCount) lensRow.getChildAt(i).isEnabled = !recording
        flip.animate().alpha(a).setDuration(150).start()
        modeRow.animate().alpha(if (captureRequest != null) 0f else a).setDuration(150).start()
        thumb.animate().alpha(if (captureRequest != null) 0f else a).setDuration(150).start()
        aspectLabel.isEnabled = !recording
    }

    private fun shoot() {
        if (!shutter.isEnabled || lens == null) return
        shotLook = Looks.all[lookIndex]
        shotRatio = currentRatio()
        if (shotLook.slowShutter) {
            // Shutter lag, as on the phone being imitated.
            shutter.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            shutter.postDelayed({ camera.capture(deviceDegrees) }, 550)
        } else {
            camera.capture(deviceDegrees)
        }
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
        camera.slowSensor = look.slowShutter
        camera.setEv(ev)
        if (captureRequest == null) prefs.edit().putInt("look", lookIndex).apply()
        if (currentRatio() != ratioBefore) layoutFrame()
        updateLabels()
        lookName.text = look.name.uppercase()
        lookName.animate().cancel()
        lookName.alpha = 1f
        lookName.animate().alpha(0f).setStartDelay(900).setDuration(500).start()
    }

    private fun openLast() {
        val uri = lastUri ?: return
        try {
            val type = contentResolver.getType(uri) ?: "image/jpeg"
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (e: Exception) {
            Toast.makeText(this, "No app to open the photo", Toast.LENGTH_SHORT).show()
        }
    }

    private fun loadLastPhoto() {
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
        val top = topInset + dp(56f).toInt()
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
        // A fade behind the top bar only when the picture runs under it.
        topBar.background = if (y < top) getDrawable(R.drawable.top_scrim) else null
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
        flashLabel.text = if (videoMode) "torch ${if (flash == CameraController.Flash.ON) "on" else "off"}" else "flash ${flash.name.lowercase()}"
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
        modePhoto.setTextColor(getColor(if (videoMode) R.color.paper_dim else R.color.paper))
        modeVideo.setTextColor(getColor(if (videoMode) R.color.paper else R.color.paper_dim))
        shutter.setBackgroundResource(if (videoMode) R.drawable.shutter_video else R.drawable.shutter)
        lookLabel.text = Looks.all[lookIndex].name
        lookLabel.setTextColor(getColor(R.color.paper))
        rawLabel.setTextColor(getColor(if (raw) R.color.amber else R.color.paper_dim))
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
                setOnClickListener { if (lens != l && recorder == null) selectLens(l) }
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
                zoom > 1.01f -> formatZoom(l.ratio * zoom) + "\u00D7"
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
                val l = lens ?: return true
                zoom = (zoom * d.scaleFactor).coerceIn(1f, l.maxZoom)
                camera.setZoom(zoom)
                showHud("${formatZoom(l.ratio * zoom)}x")
                updateLensRow()
                return true
            }
        })
        var mode = 0 // 0 undecided, 1 exposure drag, 2 horizontal
        val gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                mode = 0
                evDragStart = ev
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (lookPicker.visibility == View.VISIBLE) hidePicker() else focusAt(e.x, e.y)
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                if (mode == 0 && !scale.isInProgress) {
                    showPicker(drag = true)
                    pickerTrack(e.x, e.y)
                }
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                ev = 0
                camera.resetFocusAndExposure()
                showHud("auto")
                return true
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                if (e1 == null || scale.isInProgress || e2.pointerCount > 1) return false
                val tx = e2.x - e1.x
                val ty = e2.y - e1.y
                if (mode == 0 && (abs(tx) > dp(16f) || abs(ty) > dp(16f))) mode = if (abs(ty) > abs(tx)) 1 else 2
                if (mode == 1 && evRange.last > evRange.first) {
                    // A full-frame-height drag spans the whole exposure range.
                    val span = evRange.last - evRange.first
                    ev = (evDragStart - ty / frame.height * span).roundToInt().coerceIn(evRange)
                    camera.setEv(ev)
                    val stops = ev * evStep
                    showHud(if (ev == 0) "0 EV" else String.format("%+.1f EV", stops))
                }
                return true
            }

            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (e1 == null || mode != 2) return false
                val tx = e2.x - e1.x
                if (abs(tx) > dp(48f)) changeLook(if (tx < 0) 1 else -1)
                return true
            }
        })
        viewfinder.setOnTouchListener { _, ev ->
            if (pickerDragging) {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_MOVE -> pickerTrack(ev.x, ev.y)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        pickerDragging = false
                        // Released on a look: take it. Released elsewhere: leave the list open for tapping.
                        if (pickerHover >= 0 && ev.actionMasked == MotionEvent.ACTION_UP) pickLook(pickerHover)
                        else highlightPicker(-1)
                    }
                }
                return@setOnTouchListener true
            }
            scale.onTouchEvent(ev)
            gestures.onTouchEvent(ev)
            true
        }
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
        if (drag) viewfinder.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }

    private fun hidePicker() {
        pickerDragging = false
        lookPicker.animate().alpha(0f).setDuration(120).withEndAction { lookPicker.visibility = View.GONE }.start()
    }

    /** Finger position in frame coordinates while holding: highlight the look underneath. */
    private fun pickerTrack(x: Float, y: Float) {
        val slack = dp(40f)
        var hit = -1
        if (x >= lookPicker.left - slack && x <= lookPicker.right + slack) {
            for (i in 0 until lookPicker.childCount) {
                val row = lookPicker.getChildAt(i)
                val top = lookPicker.top + row.top
                if (y >= top && y < top + row.height) hit = i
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

    private fun showHud(text: String) {
        hud.text = text
        hud.animate().cancel()
        hud.alpha = 1f
        hud.animate().alpha(0f).setStartDelay(900).setDuration(400).start()
    }
}
