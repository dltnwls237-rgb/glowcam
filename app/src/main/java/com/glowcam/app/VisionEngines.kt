package com.glowcam.app

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.ByteBufferExtractor
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import com.google.mediapipe.tasks.vision.imagesegmenter.ImageSegmenter
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.roundToInt

/** Face landmarks + person segmentation via MediaPipe. Not thread-safe; use from one thread. */
class VisionEngines(
    ctx: Context,
    private val mode: RunningMode,
    preferGpu: Boolean,
    private val segLongSide: Int,
) : Closeable {

    class Result(val landmarks: FloatArray?, val mask: MaskData?)

    private val face: FaceLandmarker = buildFace(ctx, preferGpu)
    private val seg: ImageSegmenter? = try {
        ImageSegmenter.createFromOptions(
            ctx,
            ImageSegmenter.ImageSegmenterOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath("selfie_segmenter.tflite").build())
                .setRunningMode(mode)
                .setOutputConfidenceMasks(true)
                .setOutputCategoryMask(false)
                .build()
        )
    } catch (e: Exception) {
        Log.e(TAG, "Segmenter unavailable", e); null
    }

    private fun buildFace(ctx: Context, gpu: Boolean): FaceLandmarker {
        fun make(delegate: Delegate) = FaceLandmarker.createFromOptions(
            ctx,
            FaceLandmarker.FaceLandmarkerOptions.builder()
                .setBaseOptions(
                    BaseOptions.builder().setModelAssetPath("face_landmarker.task")
                        .setDelegate(delegate).build()
                )
                .setRunningMode(mode)
                .setNumFaces(1)
                .setMinFaceDetectionConfidence(0.5f)
                .setMinFacePresenceConfidence(0.5f)
                .setMinTrackingConfidence(0.5f)
                .build()
        )
        if (gpu) {
            try { return make(Delegate.GPU) } catch (e: Throwable) { Log.w(TAG, "GPU delegate failed, using CPU", e) }
        }
        return make(Delegate.CPU)
    }

    fun detect(bmp: Bitmap, timestampMs: Long): Result {
        val img = BitmapImageBuilder(bmp).build()
        val fr = if (mode == RunningMode.VIDEO) face.detectForVideo(img, timestampMs) else face.detect(img)
        val lm = fr.faceLandmarks().firstOrNull()?.let { list ->
            FloatArray(list.size * 2).also { a ->
                list.forEachIndexed { i, p -> a[2 * i] = p.x(); a[2 * i + 1] = p.y() }
            }
        }
        val mask = if (lm != null) segment(bmp, timestampMs) else null
        return Result(lm, mask)
    }

    private fun segment(bmp: Bitmap, ts: Long): MaskData? {
        val s = seg ?: return null
        return try {
            val scale = segLongSide.toFloat() / max(bmp.width, bmp.height)
            val small = if (scale < 1f) Bitmap.createScaledBitmap(
                bmp, (bmp.width * scale).roundToInt(), (bmp.height * scale).roundToInt(), true
            ) else bmp
            val img = BitmapImageBuilder(small).build()
            val r = if (mode == RunningMode.VIDEO) s.segmentForVideo(img, ts) else s.segment(img)
            val masks = r.confidenceMasks().orElse(null) ?: return null
            if (masks.isEmpty()) return null
            val m = if (masks.size > 1) masks[1] else masks[0]
            val fb = ByteBufferExtractor.extract(m).order(ByteOrder.nativeOrder()).asFloatBuffer()
            val n = m.width * m.height
            val out = ByteBuffer.allocateDirect(n)
            for (i in 0 until n) out.put((fb.get(i) * 255f).roundToInt().coerceIn(0, 255).toByte())
            out.position(0)
            MaskData(m.width, m.height, out)
        } catch (e: Exception) {
            Log.w(TAG, "Segmentation failed", e); null
        }
    }

    override fun close() {
        face.close()
        seg?.close()
    }

    companion object { private const val TAG = "VisionEngines" }
}
