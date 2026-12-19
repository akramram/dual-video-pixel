package com.kurulabs.dualvideopixel

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.ByteBufferExtractor
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.imagesegmenter.ImageSegmenter
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Person mask for the cutout PiP: MediaPipe's selfie segmenter (`assets/selfie_segmenter.tflite`,
 * Apache 2.0) in live-stream mode, on the CPU. One frame at a time: [submit] refuses a frame while
 * the previous one is in flight. [onMask] gets the person confidence as one byte per pixel
 * (0 = background, 255 = person), rows from top to bottom, on MediaPipe's thread.
 */
class PersonSegmenter(context: Context, private val onMask: (ByteArray, Int, Int) -> Unit) {
    private val busy = AtomicBoolean(false)
    private var lastMs = 0L
    private var values = FloatArray(0)

    private val segmenter: ImageSegmenter = ImageSegmenter.createFromOptions(
        context,
        ImageSegmenter.ImageSegmenterOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL).build())
            .setRunningMode(RunningMode.LIVE_STREAM)
            .setOutputConfidenceMasks(true)
            .setOutputCategoryMask(false)
            .setResultListener { result, _ ->
                try {
                    // The selfie model has background and person; the person's mask is the last one.
                    val mask = result.confidenceMasks().orElse(null)?.lastOrNull() ?: return@setResultListener
                    val floats = ByteBufferExtractor.extract(mask).order(ByteOrder.nativeOrder()).asFloatBuffer()
                    // One bulk copy, then plain arrays: reading the buffer value by value took ~12 ms a mask.
                    val n = floats.remaining()
                    if (values.size != n) {
                        values = FloatArray(n)
                    }
                    floats.get(values)
                    val bytes = ByteArray(n)
                    for (i in 0 until n) bytes[i] = (values[i].coerceIn(0f, 1f) * 255f).toInt().toByte()
                    onMask(bytes, mask.width, mask.height)
                } catch (e: RuntimeException) {
                    Log.w(TAG, "mask dropped", e)
                } finally {
                    busy.set(false)
                }
            }
            .setErrorListener { e ->
                Log.w(TAG, "segmentation failed", e)
                busy.set(false)
            }
            .build(),
    )

    /** True while a frame is being segmented; a caller can skip preparing the next one. */
    val isBusy get() = busy.get()

    /** Segments [frame] (upright); the bitmap must stay unchanged until [onMask] has run. */
    fun submit(frame: Bitmap): Boolean {
        if (!busy.compareAndSet(false, true)) return false
        // Live-stream timestamps must increase strictly.
        val ms = maxOf(SystemClock.uptimeMillis(), lastMs + 1)
        lastMs = ms
        try {
            segmenter.segmentAsync(BitmapImageBuilder(frame).build(), ms)
        } catch (e: RuntimeException) {
            Log.w(TAG, "segmentation not started", e)
            busy.set(false)
            return false
        }
        return true
    }

    fun close() = segmenter.close()

    companion object {
        private const val TAG = "PersonSegmenter"
        private const val MODEL = "selfie_segmenter.tflite"
    }
}
