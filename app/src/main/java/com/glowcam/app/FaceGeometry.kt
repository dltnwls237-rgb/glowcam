package com.glowcam.app

import kotlin.math.hypot

/** Uniform-ready face geometry in pixel coordinates of an upright image. */
class FaceParams(
    val oval: FloatArray,     // 36 * vec2
    val eyes: FloatArray,     // 2 * vec4 (cx, cy, warpRadius, 0)
    val eyeMask: FloatArray,  // 2 * vec4 (cx, cy, rx, ry)
    val brow: FloatArray,     // 2 * vec4
    val lip: FloatArray,      // vec4
    val slim: FloatArray,     // 6 * vec4 (x, y, dx, dy)
    val slimR: Float,
    val feather: Float,
    val smoothR: Float,
)

object FaceGeometry {
    // MediaPipe face-mesh face-oval contour (clockwise starting at the forehead).
    private val OVAL = intArrayOf(
        10, 338, 297, 332, 284, 251, 389, 356, 454, 323, 361, 288, 397, 365, 379, 378, 400, 377,
        152, 148, 176, 149, 150, 136, 172, 58, 132, 93, 234, 127, 162, 21, 54, 103, 67, 109
    )
    private val BROW_A = intArrayOf(70, 63, 105, 66, 107)
    private val BROW_B = intArrayOf(300, 293, 334, 296, 336)

    // Jaw control points that are pulled towards the nose, with relative strength.
    private val SLIM = intArrayOf(132, 361, 172, 397, 149, 378)
    private val SLIM_GAIN = floatArrayOf(0.040f, 0.040f, 0.065f, 0.065f, 0.050f, 0.050f)

    /** @param lm normalized landmarks as [x0, y0, x1, y1, ...] */
    fun compute(lm: FloatArray, w: Int, h: Int): FaceParams {
        fun x(i: Int) = lm[2 * i] * w
        fun y(i: Int) = lm[2 * i + 1] * h
        fun dist(a: Int, b: Int) = hypot(x(a) - x(b), y(a) - y(b))
        val count = lm.size / 2

        val faceW = dist(234, 454).coerceAtLeast(1f)

        val oval = FloatArray(72)
        OVAL.forEachIndexed { k, i -> oval[2 * k] = x(i); oval[2 * k + 1] = y(i) }

        val eyes = FloatArray(8)
        val eyeMask = FloatArray(8)
        val eyeDefs = arrayOf(intArrayOf(33, 133, 468), intArrayOf(362, 263, 473))
        eyeDefs.forEachIndexed { k, d ->
            val ew = dist(d[0], d[1])
            val mx = (x(d[0]) + x(d[1])) / 2f
            val my = (y(d[0]) + y(d[1])) / 2f
            val (cx, cy) = if (count > d[2]) Pair(x(d[2]), y(d[2])) else Pair(mx, my)
            eyes[4 * k] = cx; eyes[4 * k + 1] = cy; eyes[4 * k + 2] = ew * 1.05f
            eyeMask[4 * k] = mx; eyeMask[4 * k + 1] = my
            eyeMask[4 * k + 2] = ew * 0.75f; eyeMask[4 * k + 3] = ew * 0.48f
        }

        val brow = FloatArray(8)
        arrayOf(BROW_A, BROW_B).forEachIndexed { k, ids ->
            val cx = ids.map { x(it) }.average().toFloat()
            val cy = ids.map { y(it) }.average().toFloat()
            brow[4 * k] = cx; brow[4 * k + 1] = cy
            brow[4 * k + 2] = dist(ids.first(), ids.last()) * 0.62f
            brow[4 * k + 3] = faceW * 0.055f
        }

        val lip = floatArrayOf(
            (x(61) + x(291)) / 2f, (y(0) + y(17)) / 2f,
            dist(61, 291) * 0.62f, dist(0, 17) * 0.72f
        )

        val noseX = x(4); val noseY = y(4)
        val slim = FloatArray(24)
        SLIM.forEachIndexed { k, i ->
            val dx = noseX - x(i); val dy = noseY - y(i)
            val len = hypot(dx, dy).coerceAtLeast(1f)
            val m = faceW * SLIM_GAIN[k]
            slim[4 * k] = x(i); slim[4 * k + 1] = y(i)
            slim[4 * k + 2] = dx / len * m; slim[4 * k + 3] = dy / len * m
        }

        return FaceParams(
            oval, eyes, eyeMask, brow, lip, slim,
            slimR = faceW * 0.30f,
            feather = faceW * 0.07f,
            smoothR = faceW * 0.028f,
        )
    }
}
