package com.glowcam.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mediapipe.tasks.vision.core.RunningMode
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicReference
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

class Frame(val bitmap: Bitmap, val face: FaceParams?, val mask: MaskData?)

/**
 * Receives camera frames, rotates/mirrors them upright, runs face + person detection
 * synchronously (so landmarks always match the exact pixels being drawn) and hands the
 * result to the renderer.
 */
class FaceAnalyzer(
    private val ctx: Context,
    private val mirror: () -> Boolean,
    private val onFrame: (Frame) -> Unit,
) : ImageAnalysis.Analyzer {
    private var engines: VisionEngines? = null
    private var lastTs = 0L

    override fun analyze(image: ImageProxy) {
        val src: Bitmap
        val rot: Int
        try {
            src = image.toBitmap()
            rot = image.imageInfo.rotationDegrees
        } finally {
            image.close()
        }
        val m = Matrix()
        if (rot != 0) m.postRotate(rot.toFloat())
        if (mirror()) m.postScale(-1f, 1f)
        val bmp = if (m.isIdentity) src else Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)

        var ts = SystemClock.uptimeMillis()
        if (ts <= lastTs) ts = lastTs + 1
        lastTs = ts

        val result = try {
            val e = engines ?: VisionEngines(ctx, RunningMode.VIDEO, preferGpu = true, segLongSide = 256)
                .also { engines = it }
            e.detect(bmp, ts)
        } catch (t: Throwable) {
            Log.e("FaceAnalyzer", "detect failed", t)
            VisionEngines.Result(null, null)
        }
        val face = result.landmarks?.let { FaceGeometry.compute(it, bmp.width, bmp.height) }
        onFrame(Frame(bmp, face, result.mask))
    }

    fun close() {
        engines?.close()
        engines = null
    }
}

class PreviewRenderer(private val ctx: Context, private val view: GLSurfaceView) : GLSurfaceView.Renderer {
    private val pending = AtomicReference<Frame?>(null)
    @Volatile var bypass = false

    private var program: BeautyProgram? = null
    private var imageTex = 0
    private var maskTex = 0
    private var viewW = 1
    private var viewH = 1
    private var imgW = 0
    private var imgH = 0
    private var face: FaceParams? = null
    private var hasMask = false

    fun submit(frame: Frame) {
        pending.set(frame)
        view.requestRender()
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        program = BeautyProgram.fromAssets(ctx)
        imageTex = GlUtil.newTexture(mipmap = true)
        maskTex = GlUtil.newTexture(mipmap = false)
        GlUtil.uploadMask(maskTex, MaskData(1, 1, ByteBuffer.allocateDirect(1).put(0, 255.toByte())))
        imgW = 0
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewW = width; viewH = height
        GLES30.glViewport(0, 0, width, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        pending.getAndSet(null)?.let { f ->
            GlUtil.uploadBitmap(imageTex, f.bitmap)
            imgW = f.bitmap.width; imgH = f.bitmap.height
            face = f.face
            hasMask = f.mask != null
            f.mask?.let { GlUtil.uploadMask(maskTex, it) }
        }
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        if (imgW == 0) return
        // Center-crop the image so it fills the view.
        val viewAspect = viewW.toFloat() / viewH
        val imgAspect = imgW.toFloat() / imgH
        val sx: Float
        val sy: Float
        if (imgAspect > viewAspect) { sx = imgAspect / viewAspect; sy = 1f } else { sx = 1f; sy = viewAspect / imgAspect }
        program?.draw(imageTex, imgW, imgH, maskTex, hasMask, face, BeautySettings.values, sx, sy, bypass)
    }
}
