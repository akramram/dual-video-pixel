package com.kurulabs.dualvideopixel

import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.math.abs

data class SourceSpec(
    val type: SourceType,
    val bufferSize: Size,
    val front: Boolean,
)

/** A recorder input surface and what to draw into it: a composite (null) or one full-frame source. */
data class RecordTarget(val surface: Surface, val source: SourceType?)

/**
 * GL compositor reproducing Xiaomi's RenderManager pipeline: every camera streams into its own
 * SurfaceTexture (RenderSource / ExtTexture), the main source's frame drives a render pass, and the
 * pass is drawn once for the preview and once per recorder surface (RenderManager.drawForRecording:
 * one recorder gets the composed item list, two recorders each get their source full-frame).
 *
 * Deviation: Xiaomi gives each recorder its own RenderHandler thread and shared EGL context; this
 * uses one GL thread and one context with several window surfaces.
 */
class GlCompositor(
    private val output: Size,
    /** Makes the person segmenter for the cutout PiP; called on the GL thread the first time a cutout is shown. */
    private val newSegmenter: (onMask: (ByteArray, Int, Int) -> Unit) -> PersonSegmenter,
) {
    private class Source(val spec: SourceSpec) {
        var texId = 0
        lateinit var texture: SurfaceTexture
        lateinit var surface: Surface
        val matrix = FloatArray(16)
        var hasFrame = false
        var timestampNs = 0L
    }

    private class RecordSurface(val egl: EGLSurface, val source: SourceType?)

    private val thread = HandlerThread("dual-gl").apply { start() }
    private val handler = Handler(thread.looper)

    /** The latest scene: what the preview shows. */
    @Volatile var scene: Scene = Scene()
        private set
    private val redrawPending = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Recent scenes with the time (System.nanoTime) each was set, oldest first; see [sceneAt]. */
    private class Timed(val ns: Long, val scene: Scene)
    private val history = ArrayDeque<Timed>()

    /**
     * Sets the scene that holds from [atNs] (System.nanoTime clock: a touch's event time, an animation
     * frame's time). The preview is redrawn at once from the last camera frames, so a dragged mini
     * window moves at display rate; the preview surface never blocks (swap interval 0), so these
     * redraws cannot delay recorded frames. Recorded frames use [sceneAt] their capture time.
     */
    fun setScene(s: Scene, atNs: Long = System.nanoTime()) {
        synchronized(history) {
            while (history.isNotEmpty() && history.last().ns >= atNs) history.removeLast()
            history.addLast(Timed(atNs, s))
            while (history.size > 2 && history[1].ns < atNs - HISTORY_NS) history.removeFirst()
        }
        scene = s
        if (redrawPending.compareAndSet(false, true)) handler.post {
            redrawPending.set(false)
            try {
                drawPreview()
            } catch (e: RuntimeException) {
                Log.w(TAG, "preview redraw failed", e)
            }
        }
    }

    /**
     * The scene at time [ns]: the mini window interpolated between the scenes set around it, so a
     * moving window advances in even steps from one recorded frame to the next and matches what the
     * cameras saw at that moment. Everything else comes from the scene in force at [ns].
     */
    private fun sceneAt(ns: Long): Scene = synchronized(history) {
        val i = history.indexOfLast { it.ns <= ns }
        if (i < 0) return history.firstOrNull()?.scene ?: scene
        val a = history[i]
        val b = history.getOrNull(i + 1) ?: return a.scene
        if (a.scene.mini.shape != b.scene.mini.shape) return a.scene
        val t = (ns - a.ns).toFloat() / (b.ns - a.ns)
        val m = a.scene.mini
        val n = b.scene.mini
        a.scene.copy(mini = m.copy(cx = m.cx + (n.cx - m.cx) * t, cy = m.cy + (n.cy - m.cy) * t, size = m.size + (n.size - m.size) * t))
    }

    /**
     * False while the front camera is off (telephoto mode): the composite shows the back camera
     * full-frame. A separate front recorder (2 files) keeps receiving the front's last frame.
     */
    @Volatile var frontEnabled = true

    /** Recording frame rate and the (>=) rate the cameras actually stream at. */
    @Volatile var recordFps = 30
    @Volatile var sourceFps = 30
    private var nextDueNs = 0L

    @Volatile private var recording = false
    @Volatile private var paused = false

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewEgl: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewW = 0
    private var previewH = 0
    private var current: EGLSurface = EGL14.EGL_NO_SURFACE

    private var program = 0
    private var aPos = 0
    private var aTex = 0
    private var uTexMatrix = 0
    private var uTexture = 0
    private var uHalf = 0
    private var uPad = 0
    private var uRadius = 0
    private var uBorder = 0
    private var uShadow = 0
    private var uMask = 0
    private var uCutout = 0
    private var uFrame = 0
    private var uGuide = 0

    // Cutout PiP. Every frame of the mini window's source is copied, at the window's largest size,
    // into a small ring of textures (frameTex). When the segmenter is free, the frame is also drawn
    // small (MASK_W wide, the window's aspect), read back and segmented; the person mask comes back on
    // another thread into its own ring (maskTex), tagged with the frame's time. The window shows the
    // frame before the newest one, so its own mask is usually ready; a frame the segmenter skipped
    // uses the latest mask before it. So the PiP keeps every frame, one frame late.
    private var segmenter: PersonSegmenter? = null
    private var segFbo = 0
    private var segTex = 0
    private var segW = 0
    private var segH = 0
    private var segPixels: ByteBuffer? = null
    private var segBitmap: android.graphics.Bitmap? = null
    @Volatile private var segSource: SourceType? = null
    @Volatile private var segTs = 0L
    private class Mask(val bytes: ByteArray, val w: Int, val h: Int, val source: SourceType?, val ts: Long)
    private val pendingMask = java.util.concurrent.atomic.AtomicReference<Mask?>(null)
    private val frameTex = IntArray(RING)
    private val frameTs = LongArray(RING)
    private var newestFrame = -1
    private val maskTex = IntArray(RING)
    private val maskTs = LongArray(RING)
    private var copyW = 0
    private var copyH = 0
    /** The source the masks belong to; null when there is no usable mask. */
    private var maskSource: SourceType? = null

    private val sources = HashMap<SourceType, Source>()
    private var recordSurfaces: List<RecordSurface> = emptyList()

    /**
     * Camera frame timestamps are CLOCK_BOOTTIME (SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME) but a
     * MediaRecorder surface input expects CLOCK_MONOTONIC; this offset converts between them.
     */
    @Volatile private var bootToMonotonicNs = 0L

    private val quadPos: FloatBuffer = floatBuffer(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    private val quadTex: FloatBuffer = floatBuffer(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
    private val texMatrix = FloatArray(16)

    /**
     * Creates the EGL context, one SurfaceTexture per source and the preview window surface.
     * Returns the camera-facing Surface of each source.
     */
    fun start(preview: Surface, specs: List<SourceSpec>): Map<SourceType, Surface> = call {
        initEgl()
        program = buildProgram()
        aPos = GLES20.glGetAttribLocation(program, "aPos")
        aTex = GLES20.glGetAttribLocation(program, "aTex")
        uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix")
        uTexture = GLES20.glGetUniformLocation(program, "uTexture")
        uHalf = GLES20.glGetUniformLocation(program, "uHalf")
        uPad = GLES20.glGetUniformLocation(program, "uPad")
        uRadius = GLES20.glGetUniformLocation(program, "uRadius")
        uBorder = GLES20.glGetUniformLocation(program, "uBorder")
        uShadow = GLES20.glGetUniformLocation(program, "uShadow")
        uMask = GLES20.glGetUniformLocation(program, "uMask")
        uCutout = GLES20.glGetUniformLocation(program, "uCutout")
        uGuide = GLES20.glGetUniformLocation(program, "uGuide")
        uFrame = GLES20.glGetUniformLocation(program, "uFrame")
        for (spec in specs) {
            val s = Source(spec)
            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            s.texId = ids[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, s.texId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            s.texture = SurfaceTexture(s.texId).apply {
                setDefaultBufferSize(spec.bufferSize.width, spec.bufferSize.height)
                setOnFrameAvailableListener({ onFrame(s) }, handler)
            }
            s.surface = Surface(s.texture)
            sources[spec.type] = s
        }
        attachPreview(preview)
        sources.mapValues { it.value.surface }
    }

    fun setPreviewSurface(preview: Surface?) = call {
        if (previewEgl != EGL14.EGL_NO_SURFACE) {
            destroySurface(previewEgl)
            previewEgl = EGL14.EGL_NO_SURFACE
        }
        if (preview != null) attachPreview(preview)
    }

    fun startRecording(targets: List<RecordTarget>) = call {
        recordSurfaces = targets.map { RecordSurface(createWindowSurface(it.surface), it.source) }
        bootToMonotonicNs = SystemClock.elapsedRealtimeNanos() - System.nanoTime()
        nextDueNs = 0L
        paused = false
        recording = true
    }

    fun setPaused(value: Boolean) {
        paused = value
    }

    fun stopRecording() = call {
        recording = false
        makeCurrent(pbuffer)
        recordSurfaces.forEach { destroySurface(it.egl) }
        recordSurfaces = emptyList()
    }

    fun release() {
        try {
            call {
                recording = false
                makeCurrent(pbuffer)
                recordSurfaces.forEach { destroySurface(it.egl) }
                recordSurfaces = emptyList()
                if (previewEgl != EGL14.EGL_NO_SURFACE) destroySurface(previewEgl)
                previewEgl = EGL14.EGL_NO_SURFACE
                for (s in sources.values) {
                    s.texture.setOnFrameAvailableListener(null)
                    s.surface.release()
                    s.texture.release()
                    GLES20.glDeleteTextures(1, intArrayOf(s.texId), 0)
                }
                sources.clear()
                segmenter?.close()
                segmenter = null
                if (segFbo != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(segFbo), 0)
                val texs = (intArrayOf(segTex) + frameTex + maskTex).filter { it != 0 }.toIntArray()
                if (texs.isNotEmpty()) GLES20.glDeleteTextures(texs.size, texs, 0)
                if (program != 0) GLES20.glDeleteProgram(program)
                program = 0
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (pbuffer != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, pbuffer)
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                EGL14.eglTerminate(display)
                display = EGL14.EGL_NO_DISPLAY
                context = EGL14.EGL_NO_CONTEXT
            }
        } finally {
            thread.quitSafely()
        }
    }

    private fun onFrame(s: Source) {
        if (display == EGL14.EGL_NO_DISPLAY) return
        try {
            if (current == EGL14.EGL_NO_SURFACE) makeCurrent(pbuffer)
            s.texture.updateTexImage()
            s.texture.getTransformMatrix(s.matrix)
            s.timestampNs = s.texture.timestamp
            s.hasFrame = true
            feedSegmenter(s)
            if (s.spec.type == SourceType.MAIN) render()
        } catch (e: RuntimeException) {
            Log.w(TAG, "frame dropped", e)
        }
    }

    /**
     * True when a frame should be recorded. Cameras may run faster than the chosen recording fps
     * (e.g. 24 from a 30 fps stream): frames are then dropped on a fixed schedule from the camera
     * timestamps, which keeps the average rate exact at the cost of uneven frame spacing.
     */
    private fun recordFrameDue(): Boolean {
        if (recordFps >= sourceFps) return true
        val ts = sources[SourceType.MAIN]?.timestampNs ?: return true
        val gap = 1_000_000_000L / recordFps
        if (nextDueNs == 0L) nextDueNs = ts
        if (ts < nextDueNs - 1_000_000_000L / sourceFps / 2) return false
        nextDueNs += gap
        if (nextDueNs < ts) nextDueNs = ts + gap
        return true
    }

    /** The source of the scene's cutout mini window, or null when there is none. */
    private fun cutoutOf(scene: Scene): SourceType? =
        if (frontEnabled && scene.style.cutout)
            SourceType.entries.firstOrNull { scene.layoutOf(it) == LayoutType.MINI }
        else null

    /** Copies each new frame of the cutout's source and sends it to the segmenter when that is free. */
    private fun feedSegmenter(s: Source) {
        val scene = scene
        val cut = cutoutOf(scene)
        // Without a cutout the old frames and masks are dropped, so turning it on again never shows them.
        if (cut == null && maskSource != null) {
            maskSource = null
            newestFrame = -1
            frameTs.fill(0L)
            maskTs.fill(0L)
        }
        if (cut != s.spec.type) return
        val seg = segmenter ?: try {
            newSegmenter { bytes, w, h -> pendingMask.set(Mask(bytes, w, h, segSource, segTs)) }.also { segmenter = it }
        } catch (e: RuntimeException) {
            Log.w(TAG, "segmenter unavailable", e)
            return
        }
        uploadMask()
        // The window's aspect (from its shape, not its rounded pixel size), so the mask maps straight onto it.
        val aspect = if (scene.mini.shape == PipShape.RECT) output.width.toFloat() / output.height else 1f
        val w = MASK_W
        val h = (MASK_W / aspect).toInt()
        if (w != segW || h != segH) allocSegTarget(w, h, aspect)
        val mirror = scene.style.mirrorFront && s.spec.front
        val slot = (newestFrame + 1) % RING
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, segFbo)
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, frameTex[slot], 0)
        GLES20.glViewport(0, 0, copyW, copyH)
        computeTexMatrix(s, aspect, mirror)
        drawQuad(s, copyW / 2f, copyH / 2f, 0f, 0f, 0f, 0f, cut = null)
        frameTs[slot] = s.timestampNs
        newestFrame = slot
        if (!seg.isBusy) {
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, segTex, 0)
            GLES20.glViewport(0, 0, w, h)
            computeTexMatrix(s, aspect, mirror)
            // Upside down, so the rows read back from the bottom come out top first.
            Matrix.translateM(texMatrix, 0, 0f, 1f, 0f)
            Matrix.scaleM(texMatrix, 0, 1f, -1f, 1f)
            drawQuad(s, w / 2f, h / 2f, 0f, 0f, 0f, 0f, cut = null)
            val px = segPixels!!
            px.position(0)
            GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, px)
            px.position(0)
            segBitmap!!.copyPixelsFromBuffer(px)
            segSource = s.spec.type
            segTs = s.timestampNs
            seg.submit(segBitmap!!)
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    /** (Re)allocates the readback target ([w] x [h]) and the frame copies for a window of [aspect]; old frames and masks are dropped. */
    private fun allocSegTarget(w: Int, h: Int, aspect: Float) {
        if (segFbo == 0) {
            val ids = IntArray(1 + 2 * RING)
            GLES20.glGenTextures(ids.size, ids, 0)
            segFbo = IntArray(1).also { GLES20.glGenFramebuffers(1, it, 0) }[0]
            segTex = ids[0]
            ids.copyInto(frameTex, 0, 1, 1 + RING)
            ids.copyInto(maskTex, 0, 1 + RING, 1 + 2 * RING)
            for (t in ids) {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            }
        }
        // The largest the mini window gets on the recording.
        copyW = (output.width * MiniWindow.MAX_SIZE).toInt()
        copyH = (copyW / aspect).toInt()
        for (t in frameTex) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t)
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, copyW, copyH, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        }
        newestFrame = -1
        frameTs.fill(0L)
        maskTs.fill(0L)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, segTex)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        segW = w
        segH = h
        segPixels = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        segBitmap = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
    }

    /** Uploads the mask that came back since the last call, if any, over the oldest one. */
    private fun uploadMask() {
        val m = pendingMask.getAndSet(null) ?: return
        if (segFbo == 0) return
        val slot = maskTs.indices.minBy { maskTs[it] }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTex[slot])
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, m.w, m.h, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, ByteBuffer.wrap(m.bytes))
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        maskTs[slot] = m.ts
        maskSource = m.source
    }

    /**
     * The frame copy and mask textures a cutout window of [type] shows now, or null before the first
     * mask: the frame before the newest, with its own mask if there is one, else the latest mask
     * made before it (else the oldest one there is).
     */
    private fun cutoutTextures(type: SourceType): IntArray? {
        if (maskSource != type || newestFrame < 0) return null
        val prev = (newestFrame + RING - 1) % RING
        val f = if (frameTs[prev] != 0L) prev else newestFrame
        val ts = frameTs[f]
        val m = maskTs.indices.filter { maskTs[it] != 0L && maskTs[it] <= ts }.maxByOrNull { maskTs[it] }
            ?: maskTs.indices.filter { maskTs[it] != 0L }.minByOrNull { maskTs[it] }
            ?: return null
        return intArrayOf(frameTex[f], maskTex[m])
    }

    private fun render() {
        if (recording && !paused && recordFrameDue()) {
            val ts = (sources[SourceType.MAIN]?.timestampNs ?: 0L) - bootToMonotonicNs
            // The frame's capture time on the System.nanoTime clock (bootToMonotonicNs is set when recording starts).
            val scene = sceneAt(ts)
            val w = output.width
            val h = output.height
            for (rs in recordSurfaces) {
                makeCurrent(rs.egl)
                val entries = if (rs.source == null) composite(scene, w, h)
                else listOfNotNull(sources[rs.source]?.takeIf { it.hasFrame }?.let { Draw(it, Rect(0, 0, w, h)) })
                drawScene(w, h, entries, scene.style.mirrorFront)
                EGLExt.eglPresentationTimeANDROID(display, rs.egl, ts)
                EGL14.eglSwapBuffers(display, rs.egl)
            }
        }
        drawPreview()
    }

    private fun drawPreview() {
        if (display == EGL14.EGL_NO_DISPLAY || previewEgl == EGL14.EGL_NO_SURFACE) return
        makeCurrent(previewEgl)
        val scene = scene
        drawScene(previewW, previewH, composite(scene, previewW, previewH, preview = true), scene.style.mirrorFront)
        EGL14.eglSwapBuffers(display, previewEgl)
    }

    /** How one source is drawn: its content rectangle and, for the mini window, its outline (pixels of that canvas). */
    private class Draw(
        val source: Source, val rect: Rect, val radius: Float = 0f, val border: Float = 0f, val shadow: Float = 0f,
        /** Frame copy and mask textures of a cutout window (see [cutoutTextures]). */
        val cut: IntArray? = null,
        /** Width of the dashed guide along the window's edge (cutout, preview only); 0 = none. */
        val guide: Float = 0f,
    )

    /** [preview]: the on-screen picture, which also shows guides that are never recorded. */
    private fun composite(scene: Scene, w: Int, h: Int, preview: Boolean = false): List<Draw> {
        if (!frontEnabled) {
            val main = sources[SourceType.MAIN]?.takeIf { it.hasFrame } ?: return emptyList()
            return listOf(Draw(main, Rect(0, 0, w, h)))
        }
        return compositeDual(scene, w, h, preview)
    }

    private fun compositeDual(scene: Scene, w: Int, h: Int, preview: Boolean): List<Draw> =
        SceneLayout.drawOrder(scene).mapNotNull { type ->
            val s = sources[type]?.takeIf { it.hasFrame } ?: return@mapNotNull null
            val layout = scene.layoutOf(type)
            val r = SceneLayout.rectFor(layout, w, h, scene.mini)
            if (layout != LayoutType.MINI) return@mapNotNull Draw(s, r)
            // Sizes scale with the canvas width, so the preview shows exactly what is recorded.
            val style = scene.style
            val radius = if (scene.mini.shape == PipShape.CIRCLE) minOf(r.width(), r.height()) / 2f else w * CORNER
            // Until its first mask arrives, a cutout window shows as a plain rounded rectangle.
            val cut = if (scene.style.cutout) cutoutTextures(type) else null
            Draw(
                s, r, radius,
                border = if (style.frame) maxOf(1.5f, w * BORDER) else 0f,
                shadow = if (style.shadow) w * SHADOW else 0f,
                cut = cut,
                // On screen only: a dashed line where the cut-out camera picture ends, so the person can see how far they can move.
                guide = if (preview && cut != null) maxOf(1.5f, w * GUIDE) else 0f,
            )
        }

    private fun drawScene(w: Int, h: Int, entries: List<Draw>, mirrorFront: Boolean) {
        uploadMask()
        GLES20.glViewport(0, 0, w, h)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        // The shader outputs premultiplied colour: the mini window's rounded edge and shadow blend over the frame below.
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        for (d in entries) drawSource(d, h, mirrorFront)
    }

    private fun drawSource(d: Draw, canvasH: Int, mirrorFront: Boolean) {
        val r = d.rect
        val s = d.source
        // The quad covers the rectangle plus room for the shadow; the shader cuts the outline.
        val pad = kotlin.math.ceil(maxOf(d.shadow * 1.3f, d.guide * 3f)).toInt()
        GLES20.glViewport(r.left - pad, canvasH - r.bottom - pad, r.width() + 2 * pad, r.height() + 2 * pad)
        computeTexMatrix(s, r.width().toFloat() / r.height(), mirrorFront && s.spec.front)
        drawQuad(s, r.width() / 2f, r.height() / 2f, pad.toFloat(), d.radius, d.border, d.shadow, d.cut, d.guide)
    }

    /** Draws [s] with the current [texMatrix] over the whole viewport; see the shaders for the rest. */
    private fun drawQuad(s: Source, halfW: Float, halfH: Float, pad: Float, radius: Float, border: Float, shadow: Float, cut: IntArray?, guide: Float = 0f) {
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, cut?.get(1) ?: 0)
        GLES20.glUniform1i(uMask, 1)
        GLES20.glUniform1f(uCutout, if (cut != null) 1f else 0f)
        GLES20.glUniform1f(uGuide, guide)
        // The frame copy is bound only when it is read, never while it is being drawn into.
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, cut?.get(0) ?: 0)
        GLES20.glUniform1i(uFrame, 2)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, s.texId)
        GLES20.glUniform1i(uTexture, 0)
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0)
        GLES20.glUniform2f(uHalf, halfW, halfH)
        GLES20.glUniform1f(uPad, pad)
        GLES20.glUniform1f(uRadius, radius)
        GLES20.glUniform1f(uBorder, border)
        GLES20.glUniform1f(uShadow, shadow)
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quadPos)
        GLES20.glEnableVertexAttribArray(aTex)
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0, quadTex)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glDisableVertexAttribArray(aTex)
    }

    /**
     * texCoord = ST * T(.5) * S(aspect crop) * T(-.5) * uv, where ST is the SurfaceTexture
     * transform. On this device ST already carries the sensor rotation (verified on a Pixel 6 Pro:
     * no extra rotation is needed), so the buffer is treated as upright and centre-cropped to fill
     * the destination rectangle.
     */
    private fun computeTexMatrix(s: Source, destAspect: Float, mirror: Boolean) {
        val buf = s.spec.bufferSize
        val rotated = abs(s.matrix[1]) > abs(s.matrix[0])
        val upW = if (rotated) buf.height else buf.width
        val upH = if (rotated) buf.width else buf.height
        val srcAspect = upW.toFloat() / upH
        var cx = 1f
        var cy = 1f
        if (destAspect > srcAspect) cy = srcAspect / destAspect else cx = destAspect / srcAspect
        if (mirror) cx = -cx
        System.arraycopy(s.matrix, 0, texMatrix, 0, 16)
        Matrix.translateM(texMatrix, 0, 0.5f, 0.5f, 0f)
        Matrix.scaleM(texMatrix, 0, cx, cy, 1f)
        Matrix.translateM(texMatrix, 0, -0.5f, -0.5f, 0f)
    }

    private fun attachPreview(preview: Surface) {
        previewEgl = createWindowSurface(preview)
        val out = IntArray(1)
        EGL14.eglQuerySurface(display, previewEgl, EGL14.EGL_WIDTH, out, 0)
        previewW = out[0]
        EGL14.eglQuerySurface(display, previewEgl, EGL14.EGL_HEIGHT, out, 0)
        previewH = out[0]
        // Never block on the preview: extra redraws (see [setScene]) must not delay the GL thread.
        makeCurrent(previewEgl)
        EGL14.eglSwapInterval(display, 0)
    }

    private fun initEgl() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize failed" }
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGLExt.EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, count, 0) && count[0] > 0) { "no EGL config" }
        config = configs[0]
        context = EGL14.eglCreateContext(
            display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0,
        )
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }
        pbuffer = EGL14.eglCreatePbufferSurface(
            display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0,
        )
        makeCurrent(pbuffer)
    }

    private fun createWindowSurface(surface: Surface): EGLSurface {
        val egl = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
        check(egl != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface failed: 0x${Integer.toHexString(EGL14.eglGetError())}" }
        return egl
    }

    private fun destroySurface(egl: EGLSurface) {
        if (current == egl) makeCurrent(pbuffer)
        EGL14.eglDestroySurface(display, egl)
    }

    private fun makeCurrent(surface: EGLSurface) {
        if (current == surface) return
        check(EGL14.eglMakeCurrent(display, surface, surface, context)) { "eglMakeCurrent failed" }
        current = surface
    }

    private fun buildProgram(): Int {
        val vs = compile(GLES20.GL_VERTEX_SHADER, VERTEX)
        val fs = compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT)
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, vs)
        GLES20.glAttachShader(p, fs)
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        check(ok[0] == GLES20.GL_TRUE) { "link failed: ${GLES20.glGetProgramInfoLog(p)}" }
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        return p
    }

    private fun compile(type: Int, src: String): Int {
        val sh = GLES20.glCreateShader(type)
        GLES20.glShaderSource(sh, src)
        GLES20.glCompileShader(sh)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(sh, GLES20.GL_COMPILE_STATUS, ok, 0)
        check(ok[0] == GLES20.GL_TRUE) { "compile failed: ${GLES20.glGetShaderInfoLog(sh)}" }
        return sh
    }

    private fun <T> call(block: () -> T): T {
        val f = CompletableFuture<T>()
        handler.post {
            try {
                f.complete(block())
            } catch (t: Throwable) {
                f.completeExceptionally(t)
            }
        }
        try {
            return f.get(10, TimeUnit.SECONDS)
        } catch (e: java.util.concurrent.ExecutionException) {
            throw e.cause ?: e
        }
    }

    private fun floatBuffer(vararg v: Float): FloatBuffer =
        ByteBuffer.allocateDirect(v.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(v)
            position(0)
        }

    companion object {
        private const val TAG = "GlCompositor"
        /** How long scenes are kept for [sceneAt]: well over the camera-to-render latency. */
        private const val HISTORY_NS = 500_000_000L

        /** Mini window outline, as fractions of the canvas width. */
        private const val CORNER = 0.03f
        private const val BORDER = 0.005f
        private const val SHADOW = 0.03f
        private const val GUIDE = 0.0025f

        /** Width of the frames sent to the segmenter (its model works at 256 x 256). */
        private const val MASK_W = 144
        /** Frame copies and masks kept for the cutout window. */
        private const val RING = 3

        /** vPx: position in pixels from the centre of the content rectangle (y up); the quad extends uPad past it. */
        private const val VERTEX = """
            attribute vec4 aPos;
            attribute vec2 aTex;
            uniform mat4 uTexMatrix;
            uniform vec2 uHalf;
            uniform float uPad;
            varying vec2 vTex;
            varying vec2 vPx;
            void main() {
                gl_Position = aPos;
                vPx = aTex * (2.0 * (uHalf + uPad)) - uHalf - uPad;
                vec2 uv = (vPx + uHalf) / (2.0 * uHalf);
                vTex = (uTexMatrix * vec4(uv, 0.0, 1.0)).xy;
            }
        """

        /**
         * Rounded box by its signed distance d (negative inside), antialiased over one pixel. The
         * frame is a white band uBorder wide inside the edge; the shadow a soft dark halo below it.
         * Output is premultiplied. With uRadius, uBorder and uShadow at 0 it is a plain full rectangle.
         */
        private const val FRAGMENT = """
            #extension GL_OES_EGL_image_external : require
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            varying vec2 vTex;
            varying vec2 vPx;
            uniform samplerExternalOES uTexture;
            uniform vec2 uHalf;
            uniform float uRadius;
            uniform float uBorder;
            uniform float uShadow;
            uniform sampler2D uMask;
            uniform sampler2D uFrame;
            uniform float uCutout;
            uniform float uGuide;
            float box(vec2 p, vec2 b, float r) {
                vec2 q = abs(p) - b + r;
                return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
            }
            // Bottom fraction of the window over which a cut-off body fades out; the visible body
            // (confidence over one half) then ends at half of it.
            const float FADE = 0.12;
            // Person confidence at p (pixels from the centre), 0 outside the window; it fades out
            // over the bottom of the window so a cut-off body ends softly.
            float person(vec2 p) {
                vec2 uv = (p + uHalf) / (2.0 * uHalf);
                if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) return 0.0;
                return texture2D(uMask, vec2(uv.x, 1.0 - uv.y)).r * smoothstep(0.0, FADE, uv.y);
            }
            // The highest (dilate) and the mean (blur) of the mask on a ring of radius r around p.
            vec2 ring(vec2 p, float r) {
                float hi = 0.0;
                float sum = 0.0;
                for (int i = 0; i < 8; i++) {
                    float a = float(i) * 0.7853982;
                    float m = person(p + r * vec2(cos(a), sin(a)));
                    hi = max(hi, m);
                    sum += m;
                }
                return vec2(hi, sum / 8.0);
            }
            void main() {
                if (uCutout > 0.5) {
                    // Sticker: the person only, with the frame as an outline and the shadow as a halo.
                    vec3 c = texture2D(uFrame, clamp((vPx + uHalf) / (2.0 * uHalf), 0.0, 1.0)).rgb;
                    // Clipped to the window's shape (rounded corners, circle).
                    float inWin = clamp(0.5 - box(vPx, uHalf, uRadius), 0.0, 1.0);
                    float a = smoothstep(0.35, 0.65, person(vPx)) * inWin;
                    float o = a;
                    if (uBorder > 0.0) o = max(a, smoothstep(0.35, 0.65, ring(vPx, uBorder * 1.5).x) * inWin);
                    vec3 col = c * a + vec3(1.0) * (o - a);
                    // The area the person can show in: the window, minus the bottom strip where the body
                    // has faded out. The halo stays inside it: where the body is cut by the window's
                    // edge, a halo outside would only trace the edge.
                    // (The window's shape intersected with the half-plane above the fade's cut-off line.)
                    float dEdge = max(box(vPx, uHalf, uRadius), -(vPx.y + uHalf.y - 2.0 * uHalf.y * FADE * 0.5));
                    float sh = 0.0;
                    if (uShadow > 0.0) {
                        sh = 0.45 * smoothstep(0.05, 0.6, ring(vPx + vec2(0.0, uShadow * 0.25), uShadow * 0.6).y);
                        sh *= clamp(0.5 - dEdge, 0.0, 1.0);
                    }
                    float alpha = o + (1.0 - o) * sh;
                    if (uGuide > 0.0) {
                        // Dashed line just outside that area.
                        float line = 1.0 - smoothstep(uGuide * 0.5, uGuide * 0.5 + 1.0, abs(dEdge - uGuide));
                        float dash = step(0.5, fract((vPx.x + vPx.y) / (uGuide * 8.0)));
                        float g = 0.55 * line * dash;
                        col = vec3(g) + col * (1.0 - g);
                        alpha = g + alpha * (1.0 - g);
                    }
                    gl_FragColor = vec4(col, alpha);
                    return;
                }
                float d = box(vPx, uHalf, uRadius);
                float inside = clamp(0.5 - d, 0.0, 1.0);
                vec3 c = texture2D(uTexture, vTex).rgb;
                if (uBorder > 0.0) c = mix(c, vec3(1.0), clamp(d + uBorder + 0.5, 0.0, 1.0));
                float sh = 0.0;
                if (uShadow > 0.0) {
                    float ds = box(vPx + vec2(0.0, uShadow * 0.25), uHalf, uRadius);
                    sh = 0.45 * (1.0 - smoothstep(-uShadow * 0.3, uShadow, ds));
                }
                gl_FragColor = vec4(c * inside, inside + (1.0 - inside) * sh);
            }
        """
    }
}
