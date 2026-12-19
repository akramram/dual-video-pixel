package com.kurulabs.dualvideopixel

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * A rear lens expressed as a zoom ratio of the logical back camera (1.0 = main lens);
 * [physicalId] is the physical camera the HAL reports in LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID
 * when that lens is in use.
 */
/**
 * A rear physical camera. [optical] is false for a crop mode of another lens (same focal length,
 * smaller sensor area: the Pixel 8 lists its main sensor's 2x crop as camera 4), which is no extra lens.
 */
data class Lens(val ratio: Float, val label: String, val physicalId: String, val optical: Boolean = true)

/** A concurrently openable back/front pair and the stream sizes chosen for each. */
data class CameraPlan(
    val backId: String,
    val frontId: String,
    val backSize: Size,
    val frontSize: Size,
    /** Rear lenses sorted by focal length; empty if the back camera is not a multi-lens logical camera. */
    val lenses: List<Lens>,
    /** Fixed back-camera rates (30, 60) as exact AE ranges, ascending; empty unless the front also offers 30. The front streams at most 30. */
    val nativeFps: List<Int>,
    /** CONTROL_ZOOM_RATIO_RANGE of the back (logical) and front cameras. */
    val backZoom: Range<Float>,
    val frontZoom: Range<Float>,
) {
    /** Recording rates offered: every choice some native rate can serve (24 is a 30 fps stream with dropped frames). */
    val fpsOptions: List<Int> = DualConfig.FPS_CHOICES.filter { f -> nativeFps.any { it >= f } }

    /** The stream rate used to record at [fps]: the lowest native rate that is not below it. */
    fun cameraFps(fps: Int): Int = nativeFps.first { it >= fps }

    fun specs(): List<SourceSpec> = listOf(
        SourceSpec(SourceType.MAIN, backSize, front = false),
        SourceSpec(SourceType.SUB, frontSize, front = true),
    )
}

/**
 * Xiaomi's DualVideoModuleBase keeps two independent Camera2 devices: the module's own device
 * (main, back 1X) and a second one from getSubCamera2Device() (front), each with its own capture
 * session whose only output is the compositor's SurfaceTexture.
 *
 * Deviation: Xiaomi picks vendor session operation modes (32784 / 32772 / VIDEO_BEAUTY); a Pixel
 * has no such modes, so plain regular sessions on a concurrent-camera pair are used.
 *
 * Rear zoom/lens is not in the analysed Xiaomi code path; it sets CONTROL_ZOOM_RATIO on the
 * logical back camera. On the Pixel 6 Pro with the front camera open the HAL reaches the
 * ultra-wide (physical 3) and main lens (physical 2) but never the telephoto (physical 4): ratios
 * 3x to 10x stay on the main lens as a digital crop, and binding a stream to a physical camera is
 * rejected ("Concurrent streaming 3p logical rear camera app with physical stream is
 * unsupported"). With only the back camera open the telephoto does engage at high zoom, so
 * [setTele] closes the front camera and reopens the back camera alone.
 */
class DualCamera(context: Context) {
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("dual-camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }

    private var plan: CameraPlan? = null
    private var surfaces: Map<SourceType, Surface> = emptyMap()
    private var onError: (String) -> Unit = {}
    @Volatile private var fps = 30

    /** Stabilization currently requested; cleared if the HAL refuses to start with it. */
    @Volatile private var stabilize = false

    /** Bumped on every (re)open so late callbacks of closed devices are ignored. */
    @Volatile private var generation = 0
    private val reported = java.util.concurrent.ConcurrentHashMap<Boolean, Int>()

    /** Called (camera thread) with (front, mode) when the stabilization mode in the capture results changes. */
    @Volatile var onStabilization: ((Boolean, Int) -> Unit)? = null

    private var back: CameraDevice? = null
    private var front: CameraDevice? = null
    private var backSession: CameraCaptureSession? = null
    private var frontSession: CameraCaptureSession? = null
    private var backBuilder: CaptureRequest.Builder? = null
    /** The zoom each slider asks for; the cameras follow it smoothly (see [Easer]). */
    private val backEase = Easer { repeat(backBuilder, backSession, backCallback, ::applyZoom) }
    private val frontEase = Easer { repeat(frontBuilder, frontSession, frontCallback, ::applyFrontZoom) }

    /**
     * True when the ultra-wide is reached by binding the stream to it (a session restart, see
     * [setLens]) instead of a logical zoom below 1x. Starts true on two-lens phones (Pixel 5 class,
     * see [lensBinding]); set at run time if a logical camera fails while zoomed below 1x, so a phone
     * whose HAL cannot do that keeps working the slow way. The UI reads it before each rebind.
     */
    @Volatile var rebindWide = false
        private set
    private var frontBuilder: CaptureRequest.Builder? = null

    /** Physical camera the back stream is bound to in telephoto mode; null = logical camera (HAL picks the lens). */
    @Volatile private var teleId: String? = null
    private var lastPhysicalId: String? = null

    /** Called (on the camera thread) when the rear camera's active physical lens changes. */
    @Volatile var onActivePhysical: ((String?) -> Unit)? = null

    private val backCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            reportStabilization(false, result)
            val id = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
            if (id != lastPhysicalId) {
                lastPhysicalId = id
                Log.d(TAG, "active rear physical camera: $id")
                onActivePhysical?.invoke(id)
            }
        }
    }

    private val frontCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) =
            reportStabilization(true, result)
    }

    private fun reportStabilization(front: Boolean, result: CaptureResult) {
        val mode = result.get(CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE) ?: CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        if (reported.put(front, mode) != mode) {
            Log.i(TAG, "stabilization front=$front mode=$mode ois=${result.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE)}")
            onStabilization?.invoke(front, mode)
        }
    }

    fun plan(): CameraPlan {
        for (set in manager.concurrentCameraIds) {
            val chars = set.associateWith { manager.getCameraCharacteristics(it) }
            val backId = chars.filter { it.value.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK }
                .keys.minOrNull()
            val frontId = chars.filter { it.value.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT }
                .keys.minOrNull()
            if (backId == null || frontId == null) continue
            val b = chars.getValue(backId)
            val f = chars.getValue(frontId)
            check(
                listOf(b, f).all {
                    it.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
                        CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
                },
            ) { "camera timestamps are not REALTIME; recording clock rebase unsupported" }
            return CameraPlan(
                backId, frontId,
                chooseSize(b, DualConfig.BACK_PREVIEW),
                chooseSize(f, DualConfig.FRONT_PREVIEW),
                lensesOf(b),
                if (hasFixedFps(f, 30)) listOf(30, 60).filter { hasFixedFps(b, it) } else emptyList(),
                b.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) ?: Range(1f, 1f),
                f.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) ?: Range(1f, 1f),
            )
        }
        error("no concurrent back+front camera pair on this device")
    }

    fun open(plan: CameraPlan, surfaces: Map<SourceType, Surface>, fps: Int, stabilize: Boolean, onReady: () -> Unit, onError: (String) -> Unit) {
        this.plan = plan
        this.surfaces = surfaces
        this.fps = fps
        this.stabilize = stabilize
        this.onError = onError
        rebindWide = plan.lenses.size == 2
        teleId = lensBinding(plan)
        openDevices(withFront = true, onReady)
    }

    /** Physical lens currently bound to the back stream (telephoto mode, or the two-lens binding); null = logical camera picks. */
    val boundLens: String? get() = teleId

    /**
     * Pixel 5 class HAL (two back lenses, no tele): with the front camera open, a logical-camera zoom
     * below the main lens fails (-38 "Function not implemented") and kills the device, whereas a stream
     * bound to a physical lens works. These devices bind the stream to the main lens and switch to the
     * ultra-wide by restarting the back session ([setLens]).
     */
    private fun lensBinding(plan: CameraPlan) = if (plan.lenses.size == 2 && !stabilize) plan.lenses.last().physicalId else null

    /**
     * Binding for zoom [ratio] on a two-lens device. With stabilization on, the main lens is reached
     * through the logical camera (never asked to zoom below 1x, see [applyZoom]): request settings
     * such as stabilization are only guaranteed there, not on a stream bound to a physical lens.
     */
    fun bindingFor(ratio: Float): String? {
        val p = plan ?: return null
        return if (ratio < 1f) p.lenses.first().physicalId else lensBinding(p)
    }

    /** Rebinds the back stream to physical lens [physicalId] with the front camera open; the stream pauses while the sessions restart. */
    fun setLens(physicalId: String?, zoom: Float, onDone: () -> Unit) {
        handler.post {
            teleId = physicalId
            backEase.target = zoom
            backEase.snap()
            closeDevices()
            openDevices(withFront = true, onDone)
        }
    }

    /**
     * Switches between the dual setup (back + front) and telephoto mode (back only, at [zoom]).
     * Both cameras are closed and the needed ones reopened onto the same surfaces, so the stream
     * pauses for about a second; [onDone] runs once every opened camera is streaming again.
     */
    fun setTele(tele: Boolean, zoom: Float, onDone: () -> Unit) {
        handler.post {
            // Leaving tele: back to the binding the zoom needs (the ultra-wide below 1x on [rebindWide] phones).
            teleId = if (tele) plan?.lenses?.lastOrNull()?.physicalId else if (rebindWide) bindingFor(zoom) else null
            Log.d(TAG, "tele=$tele teleId=$teleId")
            backEase.target = zoom
            backEase.snap()
            closeDevices()
            openDevices(withFront = !tele, onDone)
        }
    }

    /** Zooms the rear camera toward [ratio], smoothly, with no session restart. Safe to call at touch rate. */
    fun setBackZoom(ratio: Float) = backEase.set(ratio)

    /** Zooms the front camera toward [ratio] (its own CONTROL_ZOOM_RATIO); like [setBackZoom]. */
    fun setFrontZoom(ratio: Float) = frontEase.set(ratio)

    private fun applyFrontZoom(b: CaptureRequest.Builder) {
        val r = plan?.frontZoom ?: return
        b.set(CaptureRequest.CONTROL_ZOOM_RATIO, r.clamp(frontEase.shown))
    }

    private fun repeat(
        b: CaptureRequest.Builder?, s: CameraCaptureSession?, cb: CameraCaptureSession.CaptureCallback,
        apply: (CaptureRequest.Builder) -> Unit,
    ) {
        if (b == null || s == null) return
        runCatching {
            apply(b)
            s.setRepeatingRequest(b.build(), cb, handler)
        }.onFailure { Log.w(TAG, "zoom failed", it) }
    }

    /**
     * Moves a zoom ratio ([shown], what the camera is asked for) toward [target] (what the slider
     * wants) with an exponential ease in log space, one repeating request per display frame, so a
     * dragged slider or a jump between two values zooms smoothly instead of in steps. Runs on the
     * camera thread and stops when the target is reached.
     */
    private inner class Easer(private val apply: () -> Unit) {
        @Volatile var target = 1f
        /** Camera thread only. */
        var shown = 1f
            private set
        private var ticking = false
        private var lastNs = 0L

        fun set(ratio: Float) {
            target = ratio
            handler.post {
                if (ticking) return@post
                ticking = true
                lastNs = System.nanoTime()
                handler.post(tick)
            }
        }

        /** Jumps to the target at once: for a camera that is being reopened. Camera thread only. */
        fun snap() {
            shown = target
        }

        private val tick = object : Runnable {
            override fun run() {
                val now = System.nanoTime()
                val k = 1f - kotlin.math.exp(-(now - lastNs) / 1e9f / ZOOM_EASE_S)
                lastNs = now
                val to = kotlin.math.ln(target)
                val l = kotlin.math.ln(shown) + (to - kotlin.math.ln(shown)) * k
                shown = if (abs(to - l) < 0.002f) target else kotlin.math.exp(l)
                apply()
                if (shown != target) handler.postDelayed(this, 16) else ticking = false
            }
        }
    }

    fun close() {
        // Stale callbacks (a queued failure retry, a late onOpened) must not reopen anything after this.
        synchronized(this) { generation++ }
        closeDevices()
        thread.quitSafely()
    }

    private fun closeDevices() {
        runCatching { backSession?.close() }
        runCatching { frontSession?.close() }
        runCatching { back?.close() }
        runCatching { front?.close() }
        backSession = null; frontSession = null; back = null; front = null; backBuilder = null; frontBuilder = null
        lastPhysicalId = null
        reported.clear()
    }

    @SuppressLint("MissingPermission")
    private fun openDevices(withFront: Boolean, onReady: () -> Unit) {
        val plan = plan ?: return
        val gen = synchronized(this) { ++generation }
        var remaining = if (withFront) 2 else 1
        val oneReady = {
            val left = synchronized(this) { --remaining }
            if (left == 0) onReady()
        }
        val fail = { msg: String ->
            handler.post {
                if (gen == generation) {
                    if (!rebindWide && teleId == null && backEase.target < 1f && plan.lenses.size >= 2) {
                        // The logical camera could not go below 1x with the front open: reach the ultra-wide by binding instead.
                        Log.w(TAG, "failed at logical zoom ${backEase.target}, switching to lens rebinding: $msg")
                        rebindWide = true
                        teleId = bindingFor(backEase.target)
                        closeDevices()
                        openDevices(withFront, onReady)
                    } else if (stabilize && remaining > 0) {
                        // Never came up with stabilization: retry once without it instead of failing.
                        Log.w(TAG, "start failed with stabilization, retrying without: $msg")
                        stabilize = false
                        if (teleId == null) teleId = lensBinding(plan)
                        closeDevices()
                        openDevices(withFront, onReady)
                    } else {
                        onError(msg)
                    }
                }
            }
            Unit
        }
        // Some HALs (Pixel 5) reject a concurrent open if any session is already configured,
        // so sessions start only once every camera of the pair is open.
        val starters = mutableListOf<() -> Unit>()
        val opened = { start: () -> Unit ->
            val all = synchronized(this) { starters.add(start); starters.size == (if (withFront) 2 else 1) }
            if (all) starters.forEach { it() }
        }
        openOne(
            plan.backId, surfaces.getValue(SourceType.MAIN), teleId, { d, s -> back = d; backSession = s },
            { backBuilder = it; applyZoom(it) }, backCallback, oneReady, fail, opened,
        )
        if (withFront) {
            openOne(plan.frontId, surfaces.getValue(SourceType.SUB), null, { d, s -> front = d; frontSession = s }, { frontBuilder = it; applyFrontZoom(it) }, frontCallback, oneReady, fail, opened)
        }
    }

    @SuppressLint("MissingPermission")
    private fun openOne(
        id: String,
        surface: Surface,
        physicalId: String?,
        store: (CameraDevice, CameraCaptureSession?) -> Unit,
        tune: (CaptureRequest.Builder) -> Unit,
        callback: CameraCaptureSession.CaptureCallback?,
        ready: () -> Unit,
        fail: (String) -> Unit,
        opened: (() -> Unit) -> Unit,
    ) {
        // Called from openDevices on the camera thread right after it bumped the generation.
        val gen = generation
        manager.openCamera(id, executor, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (gen != generation) {
                    // Closed or reopened while this open was in flight.
                    camera.close()
                    return
                }
                store(camera, null)
                opened { createSession(camera, id, surface, physicalId, tune, { store(camera, it) }, callback, ready, fail, gen) }
            }

            override fun onDisconnected(camera: CameraDevice) {
                camera.close()
                fail("camera $id disconnected")
            }

            override fun onError(camera: CameraDevice, error: Int) {
                camera.close()
                fail("camera $id error $error")
            }
        })
    }

    /** Creates a session streaming [surface]; [tune] adjusts the repeating request. */
    private fun createSession(
        camera: CameraDevice,
        id: String,
        surface: Surface,
        physicalId: String?,
        tune: (CaptureRequest.Builder) -> Unit,
        store: (CameraCaptureSession) -> Unit,
        callback: CameraCaptureSession.CaptureCallback?,
        ready: () -> Unit,
        fail: (String) -> Unit,
        gen: Int,
    ) {
        /** The request settings shared by the session parameters and the repeating request. */
        fun request() = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
            // The front camera tops out at 30; at 60 the compositor redraws the front's last frame.
            val streamFps = if (id == plan?.frontId) minOf(fps, 30) else fps
            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(streamFps, streamFps))
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            applyStabilization(this, id)
        }
        val cfg = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            listOf(OutputConfiguration(surface).apply { if (physicalId != null) setPhysicalCameraId(physicalId) }),
            executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (gen != generation) {
                        session.close()
                        return
                    }
                    store(session)
                    try {
                        val builder = request().apply {
                            addTarget(surface)
                            tune(this)
                        }
                        session.setRepeatingRequest(builder.build(), callback, handler)
                        ready()
                    } catch (e: Exception) {
                        fail("camera $id request failed: $e")
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) = fail("camera $id session configure failed")
            },
        )
        try {
            // Where the HAL lists stabilization as a session key, switching it after configuration would
            // restart the pipeline. The parameters match the repeating request (fps included) so the first
            // request does not force a reconfigure either.
            val keys = manager.getCameraCharacteristics(id).availableSessionKeys.orEmpty()
            if (stabilize && CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE in keys) {
                cfg.sessionParameters = request().build()
            }
            camera.createCaptureSession(cfg)
        } catch (e: Exception) {
            fail("camera $id createCaptureSession failed: $e")
        }
    }

    /**
     * Picks the best stabilization the camera lists. The only output here is a SurfaceTexture, which
     * the HAL sees as a preview stream, so PREVIEW_STABILIZATION (all streams) is preferred over ON
     * (guaranteed for video streams only). Without either, falls back to the optical stabilizer;
     * with them OIS stays at the template default, since the HAL coordinates both.
     */
    private fun applyStabilization(b: CaptureRequest.Builder, id: String) {
        val c = manager.getCameraCharacteristics(id)
        val modes = c.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: intArrayOf()
        val mode = when {
            !stabilize -> CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            STAB_PREVIEW in modes -> STAB_PREVIEW
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON in modes -> CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
            else -> CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        }
        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, mode)
        if (stabilize && mode == CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF) {
            val ois = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: intArrayOf()
            if (CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON in ois) {
                b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
            }
        }
    }

    /**
     * Zoom for the back stream via the logical camera's CONTROL_ZOOM_RATIO. In dual mode the HAL picks
     * the lens and never reaches the telephoto. In telephoto mode the stream is bound to the tele
     * physical camera so it cannot fall back to the main lens; the HAL applies the logical ratio on top
     * of that lens's native view, so the ratio is divided by the tele lens's own ratio (1.0 = native).
     */
    private fun applyZoom(b: CaptureRequest.Builder) {
        val p = plan ?: return
        val bound = p.lenses.firstOrNull { it.physicalId == teleId }
        val zoom = backEase.shown
        val ratio = when {
            // Stream bound to one lens: the ratio is relative to that lens, which cannot zoom out.
            bound != null -> (zoom / bound.ratio).coerceAtLeast(1f)
            // Pixel 5 class HAL: a logical zoom below 1x with the front open kills the device (see [rebindWide]).
            rebindWide -> zoom.coerceAtLeast(1f)
            // The logical camera switches lenses itself (Pixel 8: ultra-wide below 1x, with the front open).
            else -> zoom
        }
        b.set(CaptureRequest.CONTROL_ZOOM_RATIO, p.backZoom.clamp(ratio))
    }

    /**
     * Lens ratio = 35mm-equivalent focal length (focal length / sensor width) over the middle lens
     * (the main lens on a three-lens camera; the shorter one on two), clamped to the zoom range.
     */
    private fun lensesOf(c: CameraCharacteristics): List<Lens> {
        val range = c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) ?: return emptyList()
        val lenses = c.physicalCameraIds.mapNotNull { id ->
            runCatching {
                val pc = manager.getCameraCharacteristics(id)
                val focal = pc.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
                val width = pc.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.width
                if (focal != null && width != null) Triple(id, focal / width, focal) else null
            }.getOrNull()
        }.sortedBy { it.second }
        if (lenses.size < 2) return emptyList()
        val main = lenses[1]
        return lenses.map { (id, equiv, focal) ->
            val ratio = (equiv / main.second).coerceIn(range.lower, range.upper)
            val crop = id != main.first && abs(focal - main.third) < main.third * 0.05f
            Lens(ratio, lensLabel(ratio), id, optical = !crop)
        }
    }

    private fun lensLabel(r: Float): String {
        val shown = if (r < 1f) Math.round(r * 10) / 10f else if (r < 2f) Math.round(r * 2) / 2f else Math.round(r).toFloat()
        return if (shown == shown.toInt().toFloat()) "${shown.toInt()}×" else "$shown×"
    }

    private fun hasFixedFps(chars: CameraCharacteristics, fps: Int) =
        chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.any { it.lower == fps && it.upper == fps } == true

    /** Largest 16:9 SurfaceTexture size not above [target]; falls back to the closest area. */
    private fun chooseSize(chars: CameraCharacteristics, target: Size): Size {
        val sizes = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
            .getOutputSizes(SurfaceTexture::class.java)
        val fits = sizes.filter { it.width * 9 == it.height * 16 && it.width <= target.width && it.height <= target.height }
        val choice = fits.maxByOrNull { it.width * it.height }
            ?: sizes.minByOrNull { abs(it.width * it.height - target.width * target.height) }!!
        Log.d(TAG, "size for target $target -> $choice")
        return choice
    }

    companion object {
        /** Time constant of the zoom ease: about 2/3 of the way after this long. */
        private const val ZOOM_EASE_S = 0.08f
        private const val TAG = "DualCamera"
        /** CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION (API 33); only used if the camera lists it. */
        const val STAB_PREVIEW = 2
    }
}
