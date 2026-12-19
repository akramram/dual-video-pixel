package com.kurulabs.dualvideopixel

import android.Manifest
import android.animation.ValueAnimator
import android.app.Activity
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import android.util.Size
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.VelocityTracker
import android.view.animation.DecelerateInterpolator
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.IOException
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Camera-style screen: full-bleed 9:16 viewfinder, a bottom panel with the layout chips above a
 * thumbnail / shutter / swap row (as in Google Camera and Xiaomi Camera), and a small top overlay
 * that holds the "1 file / 2 file" switch while idle and the timer while recording.
 */
class MainActivity : Activity(), SurfaceHolder.Callback {
    private val ui = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    private lateinit var surfaceView: SurfaceView
    private lateinit var topBar: FrameLayout
    private lateinit var thermalPill: TextView
    private lateinit var panel: LinearLayout
    private lateinit var typeToggle: SegmentedToggle
    private lateinit var timerPill: LinearLayout
    private lateinit var timerDot: View
    private lateinit var timerText: TextView
    private lateinit var messageBox: LinearLayout
    private lateinit var messageText: TextView
    private lateinit var messageAction: TextView
    private lateinit var chips: List<GlyphChip>
    private lateinit var shutter: ShutterView
    private lateinit var thumbnail: ThumbnailView
    private lateinit var pauseButton: GlyphButton
    private lateinit var swapButton: GlyphButton
    private lateinit var lensHolder: FrameLayout
    private var zoomSlider: ZoomSlider? = null
    private var teleChip: GlyphChip? = null
    private var teleStatus: TextView? = null
    private var teleMode = false
    private var teleSwitching = false
    private var lensSwitching = false
    private var mainMin = 0.7f
    private var mainMax = 4f
    private var teleMin = 4f
    private var mainZoom = 1f
    private var frontZoom = 1f
    private var frontSlider: ZoomSlider? = null
    private var zoomColumn: View? = null
    /** False until the mini window has been put in its first corner (after the controls are laid out). */
    private var miniPlaced = false
    private var teleZoom = 4f
    private var teleLensId: String? = null
    private var activeId: String? = null

    private var compositor: GlCompositor? = null
    private var camera: DualCamera? = null
    private var recorders: MultiRecorderManager? = null
    private var running = false
    private var cameraReady = false
    private var busy = false
    private var surfaceHolder: SurfaceHolder? = null

    private var scene = Scene()
    private var recordType = RecordType.MERGED
    private var lastVideo: Uri? = null

    private lateinit var settingsChip: TextView
    private var settings = VideoSettings()
    private var activeSettings = VideoSettings()
    private var fpsOptions = listOf(30)
    /** Stabilization mode the back camera reports; -1 until its first capture result. */
    private var backStab = -1
    private var frontStab = -1

    private val timer = object : Runnable {
        override fun run() {
            val r = recorders ?: return
            if (!r.isRecording) return
            val s = r.elapsedMs() / 1000
            timerText.text = "%02d:%02d%s".format(s / 60, s % 60, if (r.isPaused) "  ·  " + getString(R.string.paused) else "")
            (timerDot.background as android.graphics.drawable.GradientDrawable).setColor(if (r.isPaused) Palette.WHITE else Palette.RED)
            ui.postDelayed(this, 250)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setDecorFitsSystemWindows(false)
        settings = loadSettings()
        activeSettings = settings
        scene = loadPipStyle(scene)
        buildUi()
        window.insetsController?.setSystemBarsAppearance(
            0,
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
        )
        if (!hasPermissions()) requestPerms()
    }

    override fun onResume() {
        super.onResume()
        refreshThumbnail()
        val pm = getSystemService(PowerManager::class.java)
        onThermalStatus(pm.currentThermalStatus)
        pm.addThermalStatusListener(mainExecutor, thermalListener)
    }

    override fun onPause() {
        super.onPause()
        getSystemService(PowerManager::class.java).removeThermalStatusListener(thermalListener)
    }

    /** Hot phones throttle the CPU and the camera HAL; on a Pixel 5 audio was seen to be cut short once status reached critical. */
    private val thermalListener = PowerManager.OnThermalStatusChangedListener { onThermalStatus(it) }

    private fun onThermalStatus(status: Int) {
        Log.i(TAG, "thermal status $status")
        thermalPill.visibility = if (status >= PowerManager.THERMAL_STATUS_MODERATE) View.VISIBLE else View.GONE
    }

    // ---- UI construction ----------------------------------------------------------------------

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        surfaceView = SurfaceView(this)
        surfaceView.holder.addCallback(this)
        surfaceView.setOnTouchListener(::onPreviewTouch)
        root.addView(surfaceView)
        lensHolder = FrameLayout(this)
        root.addView(lensHolder, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpi(150f), Gravity.TOP))

        // Top overlay: 1 file / 2 file switch when idle, timer while recording.
        typeToggle = SegmentedToggle(
            this, listOf(getString(R.string.record_one_file), getString(R.string.record_two_files)),
            listOf(getString(R.string.record_one_file_desc), getString(R.string.record_two_files_desc)),
        ) { recordType = if (it == 0) RecordType.MERGED else RecordType.STANDALONE }
        timerDot = View(this).apply { background = pill(Palette.RED, 5f, this@MainActivity) }
        timerText = TextView(this).apply { setTextColor(Color.WHITE); textSize = 16f; typeface = android.graphics.Typeface.DEFAULT_BOLD; text = "00:00" }
        timerPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pill(Palette.SCRIM, 22f, this@MainActivity)
            setPadding(dpi(14f), 0, dpi(16f), 0)
            visibility = View.INVISIBLE
            addView(timerDot, LinearLayout.LayoutParams(dpi(10f), dpi(10f)).apply { rightMargin = dpi(8f) })
            addView(timerText)
        }
        settingsChip = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 14f; typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = pill(Palette.SCRIM, 24f, this@MainActivity)
            setPadding(dpi(16f), 0, dpi(16f), 0)
            isClickable = true
            isFocusable = true
            setOnClickListener { showSettingsDialog() }
        }
        topBar = FrameLayout(this).apply {
            // Left, so it never runs into the quality chip on the right (which grows with "· EIS").
            addView(typeToggle, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.START or Gravity.CENTER_VERTICAL).apply { leftMargin = dpi(16f) })
            addView(timerPill, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dpi(44f), Gravity.CENTER_HORIZONTAL))
            addView(settingsChip, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dpi(48f), Gravity.END or Gravity.CENTER_VERTICAL).apply { rightMargin = dpi(16f) })
        }
        root.addView(topBar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        // Centre message: opening camera, errors, missing permission.
        messageText = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 16f; gravity = Gravity.CENTER
            background = pill(Palette.SCRIM, 16f, this@MainActivity)
            setPadding(dpi(20f), dpi(12f), dpi(20f), dpi(12f))
        }
        messageAction = TextView(this).apply {
            setTextColor(Color.BLACK); textSize = 15f; gravity = Gravity.CENTER
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            background = pill(Palette.WHITE, 24f, this@MainActivity)
            minHeight = dpi(48f)
            setPadding(dpi(24f), 0, dpi(24f), 0)
            isClickable = true
            isFocusable = true
        }
        messageBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
            addView(messageText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(messageAction, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(12f) })
        }
        root.addView(messageBox, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER).apply {
            leftMargin = dpi(24f); rightMargin = dpi(24f)
        })

        // Warning while the phone is hot; see thermalListener.
        thermalPill = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 13f; gravity = Gravity.CENTER
            background = pill(Palette.SCRIM, 14f, this@MainActivity)
            setPadding(dpi(12f), dpi(6f), dpi(12f), dpi(6f))
            text = getString(R.string.thermal_warning)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            visibility = View.GONE
        }
        root.addView(thermalPill, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dpi(124f) })

        // Bottom panel: layout chips, then thumbnail / shutter / swap.
        val presets = listOf(
            Triple(ScenePreset.SPLIT, Glyph.SPLIT, getString(R.string.layout_split)),
            Triple(ScenePreset.STACK, Glyph.STACK, getString(R.string.layout_stack)),
            Triple(ScenePreset.PIP, Glyph.PIP, getString(R.string.layout_pip)),
        )
        chips = presets.map { (preset, glyph, label) ->
            GlyphChip(this, glyph, label).also { chip ->
                chip.setOnClickListener { if (preset == ScenePreset.PIP && scene.preset == preset) showPipDialog() else selectPreset(preset) }
            }
        }
        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            chips.forEachIndexed { i, c ->
                addView(c, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { if (i > 0) leftMargin = dpi(8f) })
            }
        }

        shutter = ShutterView(this).apply { isEnabled = false; setOnClickListener { toggleRecord() } }
        thumbnail = ThumbnailView(this).apply { setOnClickListener { openLastVideo() } }
        pauseButton = GlyphButton(this, Glyph.PAUSE, getString(R.string.pause)).apply { visibility = View.GONE; setOnClickListener { togglePause() } }
        swapButton = GlyphButton(this, Glyph.SWAP, getString(R.string.swap_cameras)).apply { setOnClickListener { updateScene(scene.copy(swapped = !scene.swapped)) } }

        fun slot(child: View) = FrameLayout(this).apply {
            addView(child, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        }
        val leftSlot = FrameLayout(this).apply {
            addView(thumbnail, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            addView(pauseButton, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        }
        val shutterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(leftSlot, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(shutter, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(slot(swapButton), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            addView(chipRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(shutterRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(10f) })
        }
        root.addView(panel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        panel.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> positionLens() }

        chips[ScenePreset.entries.indexOf(scene.preset)].isSelected = true

        // The viewfinder has the recording aspect (1080x1920) so preview == recorded composition.
        root.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            val w = r - l
            val h = b - t
            var pw = w
            var ph = pw * settings.resolution.output.height / settings.resolution.output.width
            if (ph > h) {
                ph = h
                pw = ph * settings.resolution.output.width / settings.resolution.output.height
            }
            val lp = surfaceView.layoutParams as FrameLayout.LayoutParams
            if (lp.width != pw || lp.height != ph) {
                lp.width = pw
                lp.height = ph
                lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                positionLens()
                surfaceView.layoutParams = lp
            }
        }
        root.setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars())
            topBar.setPadding(dpi(16f), bars.top + dpi(8f), dpi(16f), 0)
            panel.setPadding(dpi(24f), dpi(12f), dpi(24f), bars.bottom + dpi(12f))
            insets
        }
        setContentView(root)
    }

    // ---- messages & permissions -----------------------------------------------------------------

    /** Keeps the lens bar 12dp above whichever ends first: the viewfinder or the top of the bottom panel. */
    private fun positionLens() {
        val bottom = minOf(surfaceView.layoutParams.height, panel.top.takeIf { it > 0 } ?: Int.MAX_VALUE)
        val lp = lensHolder.layoutParams as FrameLayout.LayoutParams
        val top = bottom - dpi(162f)
        if (lp.topMargin != top) {
            lp.topMargin = top
            lensHolder.layoutParams = lp
        }
    }

    /**
     * Zoom controls over the bottom of the viewfinder: one slider per camera, always visible. The
     * back slider covers the whole range and the lens changes on the way (the logical camera
     * switches by itself; Pixel 5 class phones rebind the stream, see [rebindLens]). Only a real
     * telephoto lens gets the "Tele" button, which turns the front camera off (the HAL does not
     * allow that lens while the front camera is open).
     */
    private fun showLenses(plan: CameraPlan, cam: DualCamera) {
        val lenses = plan.lenses
        lensHolder.removeAllViews()
        teleMode = false
        teleSwitching = false
        compositor?.frontEnabled = true
        cam.onActivePhysical = null
        teleChip = null
        teleStatus = null
        zoomSlider = null
        frontSlider = null
        zoomColumn = null
        val tele = lenses.lastOrNull()?.takeIf { lenses.size >= 3 && it.optical && it.ratio > 1.5f }
        val hasTele = tele != null
        mainMin = lenses.firstOrNull()?.ratio ?: plan.backZoom.lower
        mainMax = tele?.ratio ?: minOf(plan.backZoom.upper, TELE_MAX)
        mainZoom = 1f
        frontZoom = 1f
        if (tele != null) {
            teleMin = tele.ratio
            teleZoom = tele.ratio
            teleLensId = tele.physicalId
        }

        fun caption(text: String) = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 13f; typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = pill(Palette.SCRIM, 24f, this@MainActivity)
            setPadding(dpi(12f), 0, dpi(12f), 0)
            minWidth = dpi(64f)
            this.text = text
        }
        fun row(vararg views: View) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            views.forEachIndexed { i, v ->
                addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dpi(48f)).apply { if (i > 0) leftMargin = dpi(8f) })
            }
        }

        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        if (plan.frontZoom.upper > plan.frontZoom.lower) {
            val fs = ZoomSlider(this) { z -> frontZoom = z; cam.setFrontZoom(z) }
            fs.configure(plan.frontZoom.lower, minOf(plan.frontZoom.upper, TELE_MAX), frontZoom, listOf(1f, 2f), getString(R.string.zoom_front))
            frontSlider = fs
            column.addView(row(caption(getString(R.string.camera_front)), fs))
        }
        if (mainMax > mainMin) {
            val slider = ZoomSlider(this) { z ->
                // In tele mode the stream is the tele lens itself and the ratio is the logical zoom (min = tele native).
                if (teleMode) teleZoom = z else mainZoom = z
                cam.setBackZoom(z)
                if (cam.rebindWide && !teleMode) rebindLens(lenses, cam)
            }
            zoomSlider = slider
            applyZoomUi()
            val views = mutableListOf<View>(caption(getString(R.string.camera_back)), slider)
            if (hasTele) {
                val chip = GlyphChip(this@MainActivity, Glyph.TELE, getString(R.string.tele)).apply {
                    contentDescription = getString(R.string.tele_desc)
                    setOnClickListener { toggleTele(cam) }
                }
                teleChip = chip
                views += chip
            }
            column.addView(row(*views.toTypedArray()), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(8f) })
        }

        val status = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 13f; gravity = Gravity.CENTER
            background = pill(Palette.SCRIM, 14f, this@MainActivity)
            setPadding(dpi(12f), dpi(6f), dpi(12f), dpi(6f))
            visibility = View.GONE
        }
        teleStatus = status
        if (hasTele) {
            cam.onActivePhysical = { id -> ui.post { activeId = id; refreshTeleStatus() } }
        }
        zoomColumn = column
        lensHolder.addView(column, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        lensHolder.addView(status, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        // The first time, put the mini window in a corner clear of the controls (once they are laid out).
        if (!miniPlaced) column.post {
            if (!miniPlaced && scene.style.snap) setMini(snappedClear(scene.mini))
            miniPlaced = true
        }
    }

    /** Phones with [DualCamera.rebindWide]: keeps the back stream bound to the ultra-wide below 1x and the main lens from 1x (see [DualCamera.setLens]). */
    private fun rebindLens(lenses: List<Lens>, cam: DualCamera) {
        if (lensSwitching) return
        val want = cam.bindingFor(mainZoom)
        if (want == cam.boundLens) return
        lensSwitching = true
        cam.setLens(want, mainZoom) {
            ui.post {
                lensSwitching = false
                rebindLens(lenses, cam)
            }
        }
    }

    private fun applyZoomUi() {
        val s = zoomSlider ?: return
        if (teleMode) s.configure(teleMin, TELE_MAX, teleZoom, listOf(6f, 8f), getString(R.string.zoom_tele))
        else s.configure(mainMin, mainMax, mainZoom, listOf(1f, 2f), getString(R.string.zoom_main))
    }

    /** Shows whether the telephoto is really in use; below the HAL's switch point (or in low light) the picture is a crop of the main lens. */
    private fun refreshTeleStatus() {
        val status = teleStatus ?: return
        if (!teleMode || teleSwitching) return
        status.text = if (activeId == teleLensId) getString(R.string.tele_active) else getString(R.string.tele_inactive, activeId)
        status.visibility = View.VISIBLE
    }

    private fun toggleTele(cam: DualCamera) {
        if (teleSwitching) return
        val slider = zoomSlider ?: return
        val chip = teleChip ?: return
        val status = teleStatus ?: return
        val enter = !teleMode
        teleSwitching = true
        chip.isClickable = false
        slider.isEnabled = false
        status.text = getString(if (enter) R.string.front_turning_off else R.string.front_turning_on)
        status.visibility = View.VISIBLE
        if (enter) {
            compositor?.frontEnabled = false
        }
        cam.setTele(enter, if (enter) teleZoom else mainZoom) {
            ui.post {
                teleMode = enter
                teleSwitching = false
                if (!enter) {
                    compositor?.frontEnabled = true
                }
                chip.isSelected = enter
                chip.isClickable = true
                slider.isEnabled = true
                frontSlider?.isEnabled = !enter
                frontSlider?.alpha = if (enter) 0.4f else 1f
                applyZoomUi()
                if (enter) refreshTeleStatus() else status.visibility = View.GONE
            }
        }
    }

    private fun showMessage(text: String, actionLabel: String? = null, action: (() -> Unit)? = null) {
        messageText.text = text
        if (actionLabel != null && action != null) {
            messageAction.text = actionLabel
            messageAction.setOnClickListener { action() }
            messageAction.visibility = View.VISIBLE
        } else {
            messageAction.visibility = View.GONE
        }
        messageBox.visibility = View.VISIBLE
    }

    private fun hideMessage() {
        messageBox.visibility = View.GONE
    }

    private fun hasPermissions() =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun requestPerms() {
        requestPermissions(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO), REQ_PERMS)
    }

    private fun showPermissionNeeded() {
        val canAsk = shouldShowRequestPermissionRationale(Manifest.permission.CAMERA) ||
            shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
        showMessage(
            getString(R.string.permission_needed),
            getString(if (canAsk) R.string.grant_permission else R.string.open_settings),
        ) {
            if (canAsk) requestPerms()
            else startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode != REQ_PERMS) return
        if (hasPermissions()) surfaceHolder?.let { startPipeline(it) } else showPermissionNeeded()
    }

    // ---- surface lifecycle ------------------------------------------------------------------------

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceHolder = holder
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        surfaceHolder = holder
        if (!hasPermissions()) {
            if (!running) showPermissionNeeded()
            return
        }
        val c = compositor
        if (running && c != null) {
            worker.execute { runCatching { c.setPreviewSurface(holder.surface) } }
        } else if (!running) {
            startPipeline(holder)
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceHolder = null
        stopPipeline()
    }

    // ---- pipeline ------------------------------------------------------------------------------------

    private fun startPipeline(holder: SurfaceHolder) {
        if (running) return
        running = true
        cameraReady = false
        shutter.isEnabled = false
        showMessage(getString(R.string.opening_camera))
        val gl = GlCompositor(settings.resolution.output) { onMask -> PersonSegmenter(this, onMask) }.also { it.setScene(scene) }
        val cam = DualCamera(this)
        backStab = -1
        frontStab = -1
        cam.onStabilization = { front, mode ->
            ui.post {
                if (camera === cam) {
                    if (front) frontStab = mode else backStab = mode
                    refreshSettingsChip()
                }
            }
        }
        compositor = gl
        camera = cam
        recorders = null
        val surface = holder.surface
        worker.execute {
            try {
                val plan = cam.plan()
                // The saved fps may not exist on this device pair; fall back to 30, then to what is offered.
                val fps = plan.fpsOptions.firstOrNull { it == settings.fps } ?: plan.fpsOptions.firstOrNull { it == 30 } ?: plan.fpsOptions.first()
                ui.post {
                    if (camera !== cam) return@post
                    fpsOptions = plan.fpsOptions
                    activeSettings = settings.copy(fps = fps)
                    recorders = MultiRecorderManager(applicationContext, activeSettings)
                    refreshSettingsChip()
                    showLenses(plan, cam)
                }
                gl.recordFps = fps
                gl.sourceFps = plan.cameraFps(fps)
                val sources = gl.start(surface, plan.specs())
                cam.open(
                    plan, sources, plan.cameraFps(fps), settings.stabilize,
                    onReady = { ui.post { cameraReady = true; shutter.isEnabled = !busy; hideMessage() } },
                    onError = { msg -> fail(msg) },
                )
            } catch (t: Throwable) {
                Log.e(TAG, "pipeline start failed", t)
                fail(t.message ?: t.javaClass.simpleName)
            }
        }
    }

    private fun fail(reason: String) {
        Log.e(TAG, reason)
        ui.post {
            cameraReady = false
            shutter.isEnabled = false
            showMessage(getString(R.string.camera_failed, reason), getString(R.string.retry)) {
                val h = surfaceHolder
                if (h != null) {
                    stopPipeline()
                    startPipeline(h)
                }
            }
        }
    }

    private fun stopPipeline() {
        if (!running) return
        running = false
        cameraReady = false
        val gl = compositor
        val cam = camera
        val rec = recorders
        compositor = null
        camera = null
        recorders = null
        ui.removeCallbacks(timer)
        busy = false
        showRecordingUi(false)
        worker.execute {
            if (rec != null && rec.isRecording) {
                runCatching { gl?.stopRecording() }
                rec.stop()
            }
            cam?.close()
            gl?.release()
        }
    }

    // ---- controls ---------------------------------------------------------------------------------------

    /** The single way to change the scene; [atNs] is when it holds (System.nanoTime clock), see [GlCompositor.setScene]. */
    private fun updateScene(s: Scene, atNs: Long = System.nanoTime()) {
        scene = s
        compositor?.setScene(s, atNs)
    }

    private fun selectPreset(preset: ScenePreset) {
        chips.forEachIndexed { i, c -> c.isSelected = ScenePreset.entries[i] == preset }
        updateScene(scene.copy(preset = preset))
    }

    private fun toggleRecord() {
        val rec = recorders ?: return
        val gl = compositor ?: return
        if (busy) return
        busy = true
        shutter.isEnabled = false
        shutter.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        if (!rec.isRecording) {
            val type = recordType
            worker.execute {
                try {
                    val targets = rec.start(type, 0)
                    gl.startRecording(targets)
                    ui.post { busy = false; showRecordingUi(true); ui.post(timer) }
                } catch (t: Throwable) {
                    Log.e(TAG, "record start failed", t)
                    ui.post {
                        busy = false
                        shutter.isEnabled = cameraReady
                        Toast.makeText(this, getString(R.string.record_start_failed, t.message), Toast.LENGTH_LONG).show()
                    }
                }
            }
        } else {
            worker.execute {
                val stopped = runCatching { gl.stopRecording() }.isSuccess
                val result = rec.stop()
                ui.post {
                    busy = false
                    showRecordingUi(false)
                    ui.removeCallbacks(timer)
                    if (stopped && result.allOk) {
                        result.uris.firstOrNull()?.let { setThumbnail(it) }
                    } else {
                        Toast.makeText(this, R.string.record_save_failed, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun togglePause() {
        val rec = recorders ?: return
        val gl = compositor ?: return
        worker.execute {
            if (rec.isPaused) {
                rec.resume()
                gl.setPaused(false)
            } else {
                gl.setPaused(true)
                rec.pause()
            }
            ui.post {
                pauseButton.glyph = if (rec.isPaused) Glyph.PLAY else Glyph.PAUSE
                pauseButton.contentDescription = getString(if (rec.isPaused) R.string.resume else R.string.pause)
            }
        }
    }

    private fun showRecordingUi(recording: Boolean) {
        shutter.recording = recording
        shutter.isEnabled = cameraReady && !busy
        typeToggle.visibility = if (recording) View.INVISIBLE else View.VISIBLE
        settingsChip.visibility = if (recording) View.INVISIBLE else View.VISIBLE
        timerPill.visibility = if (recording) View.VISIBLE else View.INVISIBLE
        pauseButton.visibility = if (recording) View.VISIBLE else View.GONE
        thumbnail.visibility = if (recording) View.GONE else View.VISIBLE
        pauseButton.glyph = Glyph.PAUSE
        pauseButton.contentDescription = getString(R.string.pause)
        if (recording) timerText.text = "00:00"
    }

    // ---- last video thumbnail -------------------------------------------------------------------------

    private fun refreshThumbnail() {
        worker.execute {
            val args = Bundle().apply {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.MediaColumns.RELATIVE_PATH}=?")
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf("Movies/DualVideo/"))
                putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, "${MediaStore.MediaColumns.DATE_ADDED} DESC")
                putInt(ContentResolver.QUERY_ARG_LIMIT, 1)
            }
            val base = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            val uri = contentResolver.query(base, arrayOf(MediaStore.Video.Media._ID), args, null)?.use {
                if (it.moveToFirst()) ContentUris.withAppendedId(base, it.getLong(0)) else null
            }
            if (uri != null) setThumbnail(uri)
        }
    }

    // ---- video settings -------------------------------------------------------------------------------

    private fun loadSettings(): VideoSettings {
        val p = getSharedPreferences("video", MODE_PRIVATE)
        val res = Resolution.entries.firstOrNull { it.name == p.getString("resolution", null) } ?: Resolution.FHD
        return VideoSettings(res, p.getInt("fps", 30), p.getBoolean("stabilize", true))
    }

    /** PiP look from the preferences; the mini window starts in the top-right corner. */
    private fun loadPipStyle(s: Scene): Scene {
        val p = getSharedPreferences("video", MODE_PRIVATE)
        val style = PipStyle(
            frame = p.getBoolean("pip_frame", true),
            shadow = p.getBoolean("pip_shadow", true),
            snap = p.getBoolean("pip_snap", true),
            mirrorFront = p.getBoolean("pip_mirror", false),
            // "CUTOUT" was a shape in test builds; it is the rectangle with the cutout on.
            cutout = p.getBoolean("pip_cutout", p.getString("pip_shape", null) == "CUTOUT"),
        )
        val shape = PipShape.entries.firstOrNull { it.name == p.getString("pip_shape", null) } ?: PipShape.RECT
        val mini = s.mini.copy(shape = shape)
        return s.copy(style = style, mini = mini.clamped(VIEWFINDER_ASPECT))
    }

    /** Applies a PiP look at once (no camera restart) and saves it. */
    private fun setPipStyle(style: PipStyle, shape: PipShape) {
        val mini = scene.mini.copy(shape = shape)
        val placed = if (style.snap && (shape != scene.mini.shape || !scene.style.snap)) snappedClear(mini) else mini.clamped(aspect)
        updateScene(scene.copy(style = style, mini = placed))
        getSharedPreferences("video", MODE_PRIVATE).edit()
            .putBoolean("pip_frame", style.frame).putBoolean("pip_shadow", style.shadow)
            .putBoolean("pip_snap", style.snap).putBoolean("pip_mirror", style.mirrorFront).putBoolean("pip_cutout", style.cutout)
            .putString("pip_shape", shape.name).apply()
    }

    private fun refreshSettingsChip() {
        val s = activeSettings
        val eis = if (!s.stabilize) "" else if (backStab == 0) " · EIS ✕" else " · EIS"
        settingsChip.text = "${s.resolution.label} · ${s.fps}$eis"
        settingsChip.contentDescription = getString(R.string.video_quality_desc, s.resolution.label, s.fps)
    }

    /** Resolution and frame-rate picker; a change is saved and restarts the camera when the dialog closes. */
    private fun showSettingsDialog() {
        if (recorders?.isRecording == true || busy) return
        var res = activeSettings.resolution
        var fps = activeSettings.fps
        var stab = activeSettings.stabilize
        fun label(text: String) = TextView(this).apply { setTextColor(Color.WHITE); textSize = 14f; text.also { this.text = it } }
        val resToggle = SegmentedToggle(
            this, Resolution.entries.map { it.label },
            Resolution.entries.map { getString(R.string.resolution_option_desc, it.label) },
        ) { res = Resolution.entries[it] }
        resToggle.select(Resolution.entries.indexOf(res), false)
        val fpsToggle = SegmentedToggle(
            this, fpsOptions.map { "$it" },
            fpsOptions.map { getString(R.string.fps_option_desc, it) },
        ) { fps = fpsOptions[it] }
        fpsToggle.select(fpsOptions.indexOf(fps).coerceAtLeast(0), false)
        val stabLabels = listOf(getString(R.string.off), getString(R.string.on))
        val stabToggle = SegmentedToggle(
            this, stabLabels, stabLabels.map { getString(R.string.stabilization) + ": " + it },
        ) { stab = it == 1 }
        stabToggle.select(if (stab) 1 else 0, false)
        fun modeName(m: Int) = if (m < 0) "–" else getString(when (m) { 0 -> R.string.off; DualCamera.STAB_PREVIEW -> R.string.stab_preview; else -> R.string.stab_video })
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pill(0xFF1E1E1E.toInt(), 20f, this@MainActivity)
            setPadding(dpi(24f), dpi(20f), dpi(24f), dpi(24f))
            addView(label(getString(R.string.resolution)))
            addView(resToggle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(8f) })
            addView(label(getString(R.string.frame_rate)), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(20f) })
            addView(fpsToggle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(8f) })
            addView(label(getString(R.string.stabilization)), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(20f) })
            addView(stabToggle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(8f) })
            addView(label(getString(R.string.stab_status, modeName(backStab), modeName(frontStab))), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(8f) })
        }
        val dialog = android.app.Dialog(this)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.setContentView(box)
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        dialog.setOnDismissListener {
            if (res != activeSettings.resolution || fps != activeSettings.fps || stab != activeSettings.stabilize) {
                settings = VideoSettings(res, fps, stab)
                getSharedPreferences("video", MODE_PRIVATE).edit().putString("resolution", res.name).putInt("fps", fps).putBoolean("stabilize", stab).apply()
                val h = surfaceHolder
                if (h != null) {
                    stopPipeline()
                    startPipeline(h)
                }
            }
        }
        dialog.show()
    }

    /** PiP look (frame, shadow, snap, mirror, shape): applied at once and saved. Opened by tapping the selected PiP chip. */
    private fun showPipDialog() {
        if (recorders?.isRecording == true) return
        fun label(text: String) = TextView(this).apply { setTextColor(Color.WHITE); textSize = 14f; this.text = text }
        fun onOff(name: String, on: Boolean, set: (Boolean) -> Unit): SegmentedToggle {
            val labels = listOf(getString(R.string.off), getString(R.string.on))
            return SegmentedToggle(this, labels, labels.map { "$name: $it" }) { set(it == 1) }.apply { select(if (on) 1 else 0, false) }
        }
        val pipRows = listOf(
            getString(R.string.pip_frame) to onOff(getString(R.string.pip_frame), scene.style.frame) { setPipStyle(scene.style.copy(frame = it), scene.mini.shape) },
            getString(R.string.pip_shadow) to onOff(getString(R.string.pip_shadow), scene.style.shadow) { setPipStyle(scene.style.copy(shadow = it), scene.mini.shape) },
            getString(R.string.pip_snap) to onOff(getString(R.string.pip_snap), scene.style.snap) { setPipStyle(scene.style.copy(snap = it), scene.mini.shape) },
            getString(R.string.pip_mirror) to onOff(getString(R.string.pip_mirror), scene.style.mirrorFront) { setPipStyle(scene.style.copy(mirrorFront = it), scene.mini.shape) },
            getString(R.string.pip_cutout) to onOff(getString(R.string.pip_cutout), scene.style.cutout) { setPipStyle(scene.style.copy(cutout = it), scene.mini.shape) },
            getString(R.string.pip_shape) to run {
                val labels = listOf(getString(R.string.shape_rect), getString(R.string.shape_square), getString(R.string.shape_circle))
                SegmentedToggle(this, labels, labels.map { getString(R.string.pip_shape) + ": " + it }) {
                    setPipStyle(scene.style, PipShape.entries[it])
                }.apply { select(scene.mini.shape.ordinal, false) }
            },
        )
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pill(0xFF1E1E1E.toInt(), 20f, this@MainActivity)
            setPadding(dpi(24f), dpi(20f), dpi(24f), dpi(24f))
            addView(label(getString(R.string.pip_section)).apply { textSize = 16f; typeface = android.graphics.Typeface.DEFAULT_BOLD })
            for ((name, toggle) in pipRows) {
                addView(label(name), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(16f) })
                addView(toggle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(6f) })
            }
        }
        val dialog = android.app.Dialog(this)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.setContentView(android.widget.ScrollView(this).apply { addView(box) })
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        dialog.show()
    }

    private fun setThumbnail(uri: Uri) {
        worker.execute {
            val bmp: Bitmap? = try {
                contentResolver.loadThumbnail(uri, Size(256, 256), null)
            } catch (e: IOException) {
                Log.w(TAG, "no thumbnail for $uri", e)
                null
            }
            ui.post {
                lastVideo = uri
                if (bmp != null) thumbnail.setImageBitmap(bmp)
            }
        }
    }

    private fun openLastVideo() {
        val uri = lastVideo
        if (uri == null) {
            Toast.makeText(this, R.string.no_video_yet, Toast.LENGTH_SHORT).show()
            return
        }
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
            )
        } catch (e: android.content.ActivityNotFoundException) {
            Toast.makeText(this, R.string.no_app_for_video, Toast.LENGTH_SHORT).show()
        }
    }

    // ---- mini window gestures: drag with momentum, pinch to resize, tap to swap, double tap to reset ---

    /** True while the current touch started on (or near) the mini window. */
    private var onMini = false
    private var moved = false
    private var pinched = false
    private var downX = 0f
    private var downY = 0f
    private var lastFx = 0f
    private var lastFy = 0f
    private var velocity: VelocityTracker? = null
    private var miniAnim: ValueAnimator? = null

    /** Canvas width / height; the viewfinder has the recording aspect. */
    private val aspect get() = surfaceView.width.toFloat() / surfaceView.height.coerceAtLeast(1)

    private fun setMini(m: MiniWindow, atNs: Long = System.nanoTime()) = updateScene(scene.copy(mini = m.clamped(aspect)), atNs)

    /** When a touch happened, on the System.nanoTime clock (MotionEvent times are CLOCK_MONOTONIC too). */
    private fun eventNs(e: MotionEvent): Long =
        if (android.os.Build.VERSION.SDK_INT >= 34) e.eventTimeNanos else e.eventTime * 1_000_000L

    /** Resizes the mini window about the fingers' focus, so the part under the fingers stays put. */
    private val pinch by lazy {
        ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val m = scene.mini
                val size = (m.size * d.scaleFactor).coerceIn(MiniWindow.MIN_SIZE, MiniWindow.MAX_SIZE)
                val k = size / m.size
                val fx = d.focusX / surfaceView.width
                val fy = d.focusY / surfaceView.height
                setMini(m.copy(cx = fx + (m.cx - fx) * k, cy = fy + (m.cy - fy) * k, size = size), d.eventTime * 1_000_000L)
                return true
            }
        }).apply { isQuickScaleEnabled = false }
    }

    /** Single tap (confirmed, so it is not half of a double tap) swaps the cameras; double tap restores the default size. Fed before [moved] is updated for a MOVE, so on UP it is final. */
    private val taps by lazy {
        android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                updateScene(scene.copy(swapped = !scene.swapped))
                return true
            }

            // On the second tap's release, and only if it did not turn into a drag (which would fight the animation).
            override fun onDoubleTapEvent(e: MotionEvent): Boolean {
                if (e.actionMasked != MotionEvent.ACTION_UP || moved) return true
                val m = scene.mini.copy(size = DualConfig.MINI_SCALE).clamped(aspect)
                animateMini(if (scene.style.snap) snappedClear(m) else m, 220)
                surfaceView.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                return true
            }
        })
    }

    private fun onPreviewTouch(v: View, e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            val r = scene.mini.rect(v.width, v.height)
            val slop = dp(16f)
            onMini = scene.preset == ScenePreset.PIP && frontOn() &&
                e.x in r.left - slop..r.right + slop && e.y in r.top - slop..r.bottom + slop
            if (!onMini) return false
            miniAnim?.cancel()
            moved = false
            pinched = false
            downX = e.x
            downY = e.y
            lastFx = e.x
            lastFy = e.y
            velocity?.recycle()
            velocity = VelocityTracker.obtain()
        }
        if (!onMini) return false
        velocity?.addMovement(e)
        pinch.onTouchEvent(e)
        taps.onTouchEvent(e)
        val w = v.width.toFloat()
        val h = v.height.toFloat()
        when (e.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> {
                // The focus jumps when a finger lands or lifts: restart the pan from the new focus.
                moved = true
                pinched = true
                focus(e).let { (fx, fy) -> lastFx = fx; lastFy = fy }
            }
            MotionEvent.ACTION_MOVE -> {
                if (!moved && hypot(e.x - downX, e.y - downY) > ViewConfiguration.get(this).scaledTouchSlop) moved = true
                val (fx, fy) = focus(e)
                if (moved) {
                    val m = scene.mini
                    setMini(m.copy(cx = m.cx + (fx - lastFx) / w, cy = m.cy + (fy - lastFy) / h), eventNs(e))
                    lastFx = fx
                    lastFy = fy
                }
            }
            MotionEvent.ACTION_UP -> {
                if (moved) {
                    val vt = velocity!!
                    vt.computeCurrentVelocity(1000)
                    val id = e.getPointerId(0)
                    // After a pinch the release speed is meaningless: no throw, just settle.
                    val vx = if (pinched) 0f else vt.getXVelocity(id)
                    val vy = if (pinched) 0f else vt.getYVelocity(id)
                    release(vx, vy, w, h)
                }
                endTouch()
            }
            MotionEvent.ACTION_CANCEL -> endTouch()
        }
        return true
    }

    /**
     * [MiniWindow.snapped] inside the band of the viewfinder not covered by the controls: below the
     * top bar and above the zoom sliders. Only the snap avoids them; a window put by hand goes anywhere.
     */
    private fun snappedClear(m: MiniWindow): MiniWindow {
        val h = surfaceView.height.takeIf { it > 0 } ?: return m.snapped(aspect)
        val top = (topBar.bottom.toFloat() / h).coerceIn(0f, 0.4f)
        val col = zoomColumn
        val bottom = if (col != null && col.height > 0) ((lensHolder.top + col.top).toFloat() / h).coerceIn(0.6f, 1f) else 1f
        return m.snapped(aspect, top, bottom)
    }

    private fun frontOn() = compositor?.frontEnabled != false

    private fun endTouch() {
        onMini = false
        velocity?.recycle()
        velocity = null
    }

    /** Mean position of the fingers still down (a lifting finger no longer counts). */
    private fun focus(e: MotionEvent): Pair<Float, Float> {
        val lifting = if (e.actionMasked == MotionEvent.ACTION_POINTER_UP) e.actionIndex else -1
        var sx = 0f
        var sy = 0f
        var n = 0
        for (i in 0 until e.pointerCount) if (i != lifting) {
            sx += e.getX(i)
            sy += e.getY(i)
            n++
        }
        return sx / n to sy / n
    }

    /**
     * After a drag, with release velocity ([vx], [vy]) in pixels per second on a [w] x [h] canvas.
     * Released still: it stays where it was put. Moving: it glides on and stops at the edges (a
     * quadratic ease-out over 2 x [FLING_S] starts at exactly the release velocity). Thrown hard
     * with snap on: it goes to the corner nearest to where the throw would carry it.
     */
    private fun release(vx: Float, vy: Float, w: Float, h: Float) {
        val from = scene.mini
        val speed = hypot(vx, vy)
        if (scene.style.snap && speed > dp(SNAP_SPEED_DP)) {
            val aim = from.copy(cx = from.cx + vx / w * SNAP_AIM_S, cy = from.cy + vy / h * SNAP_AIM_S)
            animateMini(snappedClear(aim), 320, android.view.animation.OvershootInterpolator(0.8f))
        } else if (speed > ViewConfiguration.get(this).scaledMinimumFlingVelocity) {
            animateMini(from.copy(cx = from.cx + vx / w * FLING_S, cy = from.cy + vy / h * FLING_S).clamped(aspect), (2000 * FLING_S).toLong())
        }
    }

    /** Moves (and resizes) the mini window to [to]; any touch on it stops the animation. */
    private fun animateMini(to: MiniWindow, ms: Long, curve: android.animation.TimeInterpolator = DecelerateInterpolator()) {
        miniAnim?.cancel()
        val from = scene.mini
        if (abs(to.cx - from.cx) < 0.001f && abs(to.cy - from.cy) < 0.001f && abs(to.size - from.size) < 0.001f) return
        miniAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ms
            interpolator = curve
            addUpdateListener {
                val t = it.animatedValue as Float
                // Shape and anything else come from the current scene; only position and size are animated.
                // Timed at the animation frame (same clock as System.nanoTime), so the steps are even.
                updateScene(
                    scene.copy(
                        mini = scene.mini.copy(
                            cx = from.cx + (to.cx - from.cx) * t,
                            cy = from.cy + (to.cy - from.cy) * t,
                            size = from.size + (to.size - from.size) * t,
                        ),
                    ),
                    android.view.animation.AnimationUtils.currentAnimationTimeMillis() * 1_000_000L,
                )
            }
            start()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        worker.shutdown()
    }

    companion object {
        private const val TAG = "DualVideo"
        private const val REQ_PERMS = 1
        /** Upper end of the telephoto slider (the logical camera allows up to 20x; beyond this the image is mostly digital). */
        private const val TELE_MAX = 10f
        /** Seconds of momentum after throwing the mini window. */
        private const val FLING_S = 0.15f
        /** With snap: how far ahead (seconds of the release velocity) the throw aims when picking a corner. */
        private const val SNAP_AIM_S = 0.25f
        /** Release speed (dp per second) above which a drag counts as a throw and snaps to a corner. */
        private const val SNAP_SPEED_DP = 1000f
        /** Width / height of the viewfinder and of every recording (9:16). */
        private const val VIEWFINDER_ASPECT = 9f / 16f
    }
}
