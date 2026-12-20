package com.glowcam.app

import android.content.Context
import android.graphics.Bitmap
import android.opengl.GLES30
import android.opengl.GLUtils
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/** Person-confidence mask, one byte per pixel, upright image space. */
class MaskData(val width: Int, val height: Int, val bytes: ByteBuffer)

object GlUtil {
    fun newTexture(mipmap: Boolean): Int {
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, ids[0])
        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER,
            if (mipmap) GLES30.GL_LINEAR_MIPMAP_LINEAR else GLES30.GL_LINEAR
        )
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        return ids[0]
    }

    fun uploadBitmap(tex: Int, bmp: Bitmap) {
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0)
        GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
    }

    fun uploadMask(tex: Int, mask: MaskData) {
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        mask.bytes.position(0)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R8, mask.width, mask.height, 0,
            GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, mask.bytes
        )
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
    }

    fun deleteTexture(tex: Int) {
        if (tex != 0) GLES30.glDeleteTextures(1, intArrayOf(tex), 0)
    }
}

/** Compiles the beauty shader and draws one frame with it. Must be used on a GL thread. */
class BeautyProgram(vertSrc: String, fragSrc: String) {
    companion object {
        fun fromAssets(ctx: Context): BeautyProgram {
            fun read(p: String) = ctx.assets.open(p).bufferedReader().use { it.readText() }
            return BeautyProgram(read("shaders/beauty.vert"), read("shaders/beauty.frag"))
        }

        private fun compile(type: Int, src: String): Int {
            val s = GLES30.glCreateShader(type)
            GLES30.glShaderSource(s, src)
            GLES30.glCompileShader(s)
            val ok = IntArray(1)
            GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) {
                val log = GLES30.glGetShaderInfoLog(s)
                GLES30.glDeleteShader(s)
                throw RuntimeException("Shader compile failed: $log")
            }
            return s
        }
    }

    private val program: Int
    private val quad: FloatBuffer
    private val loc = HashMap<String, Int>()

    init {
        val vs = compile(GLES30.GL_VERTEX_SHADER, vertSrc)
        val fs = compile(GLES30.GL_FRAGMENT_SHADER, fragSrc)
        program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, vs)
        GLES30.glAttachShader(program, fs)
        GLES30.glBindAttribLocation(program, 0, "aPos")
        GLES30.glBindAttribLocation(program, 1, "aUv")
        GLES30.glLinkProgram(program)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) throw RuntimeException("Link failed: " + GLES30.glGetProgramInfoLog(program))
        // x, y, u, v  (v = 0 is the top row of the image)
        val data = floatArrayOf(
            -1f, -1f, 0f, 1f,
            1f, -1f, 1f, 1f,
            -1f, 1f, 0f, 0f,
            1f, 1f, 1f, 0f,
        )
        quad = ByteBuffer.allocateDirect(data.size * 4).order(ByteOrder.nativeOrder())
            .asFloatBuffer().apply { put(data); position(0) }
    }

    private fun u(name: String) = loc.getOrPut(name) { GLES30.glGetUniformLocation(program, name) }

    fun draw(
        imageTex: Int, imgW: Int, imgH: Int,
        maskTex: Int, hasMask: Boolean,
        face: FaceParams?, v: BeautyValues,
        scaleX: Float, scaleY: Float, bypass: Boolean,
    ) {
        GLES30.glUseProgram(program)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, imageTex)
        GLES30.glUniform1i(u("uTex"), 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, maskTex)
        GLES30.glUniform1i(u("uSeg"), 1)

        GLES30.glUniform2f(u("uScale"), scaleX, scaleY)
        GLES30.glUniform2f(u("uSize"), imgW.toFloat(), imgH.toFloat())
        GLES30.glUniform1i(u("uHasSeg"), if (hasMask) 1 else 0)
        GLES30.glUniform1i(u("uBypass"), if (bypass) 1 else 0)
        GLES30.glUniform1i(u("uHasFace"), if (face != null) 1 else 0)
        GLES30.glUniform1f(u("uSmooth"), v.smooth)
        GLES30.glUniform1f(u("uWhiten"), v.whiten)
        GLES30.glUniform1f(u("uSlimAmt"), v.slim)
        GLES30.glUniform1f(u("uEyeAmt"), v.eye)
        GLES30.glUniform1i(u("uFilter"), v.filter)
        if (face != null) {
            GLES30.glUniform2fv(u("uOval"), 36, face.oval, 0)
            GLES30.glUniform4fv(u("uEyes"), 2, face.eyes, 0)
            GLES30.glUniform4fv(u("uEyeMask"), 2, face.eyeMask, 0)
            GLES30.glUniform4fv(u("uBrow"), 2, face.brow, 0)
            GLES30.glUniform4fv(u("uLip"), 1, face.lip, 0)
            GLES30.glUniform4fv(u("uSlim"), 6, face.slim, 0)
            GLES30.glUniform1f(u("uSlimR"), face.slimR)
            GLES30.glUniform1f(u("uFeather"), face.feather)
            GLES30.glUniform1f(u("uSmoothR"), face.smoothR)
        }

        quad.position(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, quad)
        GLES30.glEnableVertexAttribArray(0)
        quad.position(2)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, quad)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
    }
}
