package com.glowcam.app

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Log
import com.google.mediapipe.tasks.vision.core.RunningMode
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Processes a full-resolution capture through the same beauty shader in an offscreen
 * GL context, then saves it to Pictures/GlowCam.
 */
class StillProcessor(private val ctx: Context) {
    private val thread = HandlerThread("still").apply { start() }
    private val handler = Handler(thread.looper)

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var surface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program: BeautyProgram? = null
    private var maxSide = 4096
    private var engines: VisionEngines? = null

    class Output(val uri: Uri?, val thumbnail: Bitmap?)

    fun process(src: Bitmap, rotation: Int, mirror: Boolean, values: BeautyValues, done: (Output) -> Unit) {
        handler.post {
            val out = try {
                ensureGl()
                val upright = orient(src, rotation, mirror)
                val result = render(upright, values)
                val uri = save(result)
                val thumbScale = 240f / max(result.width, result.height)
                val thumb = Bitmap.createScaledBitmap(
                    result, (result.width * thumbScale).roundToInt(), (result.height * thumbScale).roundToInt(), true
                )
                Output(uri, thumb)
            } catch (t: Throwable) {
                Log.e(TAG, "Still processing failed", t)
                Output(null, null)
            }
            done(out)
        }
    }

    private fun orient(src: Bitmap, rotation: Int, mirror: Boolean): Bitmap {
        val s = min(1f, maxSide.toFloat() / max(src.width, src.height))
        val m = Matrix()
        if (s < 1f) m.postScale(s, s)
        if (rotation != 0) m.postRotate(rotation.toFloat())
        if (mirror) m.postScale(-1f, 1f)
        return if (m.isIdentity) src else Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
    }

    private fun render(bmp: Bitmap, values: BeautyValues): Bitmap {
        val w = bmp.width
        val h = bmp.height
        // Detect on a smaller copy (landmarks are normalized, so they map back exactly).
        val ds = min(1f, 1280f / max(w, h))
        val det = if (ds < 1f) Bitmap.createScaledBitmap(bmp, (w * ds).roundToInt(), (h * ds).roundToInt(), true) else bmp
        val e = engines ?: VisionEngines(ctx, RunningMode.IMAGE, preferGpu = false, segLongSide = 512).also { engines = it }
        val r = e.detect(det, 0)
        val face = r.landmarks?.let { FaceGeometry.compute(it, w, h) }

        val imageTex = GlUtil.newTexture(mipmap = true)
        GlUtil.uploadBitmap(imageTex, bmp)
        val maskTex = GlUtil.newTexture(mipmap = false)
        GlUtil.uploadMask(maskTex, r.mask ?: MaskData(1, 1, ByteBuffer.allocateDirect(1).put(0, 255.toByte())))

        val outTex = GlUtil.newTexture(mipmap = false)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        val fbo = IntArray(1)
        GLES30.glGenFramebuffers(1, fbo, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo[0])
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, outTex, 0)
        GLES30.glViewport(0, 0, w, h)
        // scaleY = -1 so glReadPixels' bottom-up rows come out top-down.
        program!!.draw(imageTex, w, h, maskTex, r.mask != null, face, values, 1f, -1f, false)

        val buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 1)
        GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glDeleteFramebuffers(1, fbo, 0)
        GlUtil.deleteTexture(imageTex); GlUtil.deleteTexture(maskTex); GlUtil.deleteTexture(outTex)

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        buf.position(0)
        out.copyPixelsFromBuffer(buf)
        return out
    }

    private fun save(bmp: Bitmap): Uri? {
        val name = "GlowCam_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".jpg"
        val resolver = ctx.contentResolver
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/GlowCam")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            resolver.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "GlowCam")
            dir.mkdirs()
            val file = File(dir, name)
            FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                @Suppress("DEPRECATION")
                put(MediaStore.Images.Media.DATA, file.absolutePath)
            }
            resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        }
    }

    private fun ensureGl() {
        if (program != null) return
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        EGL14.eglInitialize(display, ver, 0, ver, 1)
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, 0x40 /* EGL_OPENGL_ES3_BIT_KHR */,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0)
        if (num[0] == 0) throw RuntimeException("No EGL config")
        context = EGL14.eglCreateContext(
            display, configs[0], EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0
        )
        surface = EGL14.eglCreatePbufferSurface(
            display, configs[0], intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0
        )
        EGL14.eglMakeCurrent(display, surface, surface, context)
        program = BeautyProgram.fromAssets(ctx)
        val tmp = IntArray(2)
        GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, tmp, 0)
        val maxTex = tmp[0]
        GLES30.glGetIntegerv(GLES30.GL_MAX_VIEWPORT_DIMS, tmp, 0)
        maxSide = minOf(4096, maxTex, tmp[0], tmp[1])
    }

    fun release() {
        handler.post {
            engines?.close()
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroySurface(display, surface)
                EGL14.eglDestroyContext(display, context)
                EGL14.eglTerminate(display)
            }
            thread.quitSafely()
        }
    }

    companion object { private const val TAG = "StillProcessor" }
}
