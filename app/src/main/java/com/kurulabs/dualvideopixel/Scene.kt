package com.kurulabs.dualvideopixel

import android.graphics.Rect
import android.media.CamcorderProfile
import android.util.Size

/**
 * Constants and layout math reproduced from the Xiaomi camera 4.5.002570.0
 * `com.android.camera.dualvideo` package (see docs/REA-FINDINGS.md for evidence).
 */
object DualConfig {
    /** Frame rates offered in the settings (DualVideoModuleBase used a fixed 30); only those both cameras report are shown. */
    val FPS_CHOICES = listOf(24, 30, 60)

    /** DualVideoModuleBase.updatePictureAndPreviewSize: back 1920x1080, front 1280x720. */
    val BACK_PREVIEW = Size(1920, 1080)
    val FRONT_PREVIEW = Size(1280, 720)


    /** PosData.MINI_SCALE_X / MINI_SCALE_Y: the default mini window size. */
    const val MINI_SCALE = 0.3333f

    /** RegionHelper.getRenderAreaFor: 5 px gap around the UP / DOWN tile seam. */
    const val SEAM_PX = 5
}

/**
 * Recording canvas. MiRecorder uses a CamcorderProfile (1080P in Xiaomi) with swapped width/height,
 * i.e. portrait; 720P is the extra choice. Camera streams stay at BACK_PREVIEW/FRONT_PREVIEW.
 */
enum class Resolution(val label: String, val output: Size, val quality: Int) {
    HD("720p", Size(720, 1280), CamcorderProfile.QUALITY_720P),
    FHD("1080p", Size(1080, 1920), CamcorderProfile.QUALITY_1080P),
}

/** User-selected recording quality; [fps] is clamped to what both cameras offer before use. */
data class VideoSettings(val resolution: Resolution = Resolution.FHD, val fps: Int = 30, val stabilize: Boolean = true)

/** RenderSourceType: MAIN_SOURCE is the back camera, SUB_SOURCE the front camera. */
enum class SourceType { MAIN, SUB }

/** Subset of render.LayoutType used by a two-camera scene. */
enum class LayoutType { FULL, UP_FULL, DOWN_FULL, UP, DOWN, MINI }

/** RecordType: one composited file, or one file per camera. */
enum class RecordType { MERGED, STANDALONE }

/**
 * Which layout each source gets. `SPLIT` = two full-width halves, `STACK` = two centred
 * half-width tiles, `PIP` = one full frame with a 1/3 mini window.
 */
enum class ScenePreset(val main: LayoutType, val sub: LayoutType) {
    SPLIT(LayoutType.UP_FULL, LayoutType.DOWN_FULL),
    STACK(LayoutType.UP, LayoutType.DOWN),
    PIP(LayoutType.FULL, LayoutType.MINI),
}

/** Immutable scene description handed to the render thread. */
data class Scene(
    val preset: ScenePreset = ScenePreset.PIP,
    /** CameraItemManager.switchTopBottom: exchanges the layouts of the two sources. */
    val swapped: Boolean = false,
    val mini: MiniWindow = MiniWindow(),
    val style: PipStyle = PipStyle(),
) {
    fun layoutOf(source: SourceType): LayoutType {
        val first = if (swapped) preset.sub else preset.main
        val second = if (swapped) preset.main else preset.sub
        return if (source == SourceType.MAIN) first else second
    }
}

/** Outline of the mini window. RECT keeps the canvas aspect; SQUARE and CIRCLE are 1:1. */
enum class PipShape { RECT, SQUARE, CIRCLE }

/**
 * Look and feel of the mini window, saved in the preferences. Drawn into the recording too.
 * [snap] sends the window to the nearest corner on release; [mirrorFront] mirrors the front camera everywhere.
 */
data class PipStyle(
    val frame: Boolean = true,
    val shadow: Boolean = true,
    val snap: Boolean = true,
    val mirrorFront: Boolean = false,
    /** Floating head: the background around the person is removed inside the window (see [PersonSegmenter]). */
    val cutout: Boolean = false,
)

/**
 * The PiP mini window: centre as a fraction of the canvas, and [size] as its width as a fraction of
 * the canvas width. The only stored geometry; its rectangle is derived for each canvas.
 * [aspect] is always the canvas width / height (preview and recording share it).
 */
data class MiniWindow(
    val cx: Float = 1f - DualConfig.MINI_SCALE / 2,
    val cy: Float = DualConfig.MINI_SCALE / 2,
    val size: Float = DualConfig.MINI_SCALE,
    val shape: PipShape = PipShape.RECT,
) {
    /** Height as a fraction of the canvas height. */
    fun heightFraction(aspect: Float) = if (shape == PipShape.RECT) size else size * aspect

    /** Same window with the size limited to [MIN_SIZE]..[MAX_SIZE] and the whole window kept on the canvas. */
    fun clamped(aspect: Float): MiniWindow {
        val s = size.coerceIn(MIN_SIZE, MAX_SIZE)
        val hh = copy(size = s).heightFraction(aspect).coerceAtMost(1f) / 2
        return copy(cx = cx.coerceIn(s / 2, 1 - s / 2), cy = cy.coerceIn(hh, 1 - hh), size = s)
    }

    /**
     * The corner position nearest to this window's centre, [MARGIN] (of the canvas width) away from
     * the edges, within the band [top]..[bottom] (fractions of the canvas height) left free by the controls.
     */
    fun snapped(aspect: Float, top: Float = 0f, bottom: Float = 1f): MiniWindow {
        val m = clamped(aspect)
        val mx = MARGIN + m.size / 2
        val my = MARGIN * aspect + m.heightFraction(aspect) / 2
        val y = if (cy < (top + bottom) / 2) top + my else bottom - my
        return m.copy(cx = if (cx < 0.5f) mx else 1 - mx, cy = y).clamped(aspect)
    }

    fun rect(w: Int, h: Int): Rect {
        val aspect = w.toFloat() / h
        val m = clamped(aspect)
        val mw = (w * m.size).toInt()
        val mh = (h * m.heightFraction(aspect)).toInt().coerceAtMost(h)
        val x = (m.cx * w - mw / 2f).toInt().coerceIn(0, w - mw)
        val y = (m.cy * h - mh / 2f).toInt().coerceIn(0, h - mh)
        return Rect(x, y, x + mw, y + mh)
    }

    companion object {
        const val MIN_SIZE = 0.18f
        const val MAX_SIZE = 0.7f
        /** Gap to the canvas edges after a snap, as a fraction of the canvas width. */
        const val MARGIN = 0.035f
    }
}

object SceneLayout {
    /** RegionHelper.getRenderAreaFor, applied to a canvas of [w] x [h] pixels. */
    fun rectFor(type: LayoutType, w: Int, h: Int, mini: MiniWindow): Rect {
        val seam = DualConfig.SEAM_PX
        return when (type) {
            LayoutType.UP -> Rect(w / 4, 0, w * 3 / 4, h / 2 - seam)
            LayoutType.DOWN -> Rect(w / 4, h / 2 + seam, w * 3 / 4, h)
            LayoutType.UP_FULL -> Rect(0, 0, w, h / 2)
            LayoutType.DOWN_FULL -> Rect(0, h / 2, w, h)
            LayoutType.MINI -> mini.rect(w, h)
            LayoutType.FULL -> Rect(0, 0, w, h)
        }
    }

    /** Draw order: full-frame content first so the mini window always lands on top. */
    fun drawOrder(scene: Scene): List<SourceType> =
        SourceType.entries.sortedBy { if (scene.layoutOf(it) == LayoutType.MINI) 1 else 0 }
}
