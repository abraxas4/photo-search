package com.photosearch.faces

/**
 * Least-squares similarity transform (rotation + uniform scale + translation) mapping detected face
 * landmarks onto the standard 112x112 ArcFace/MobileFaceNet template. Same math as the box measurement
 * script (measure.py), so the measured similarity numbers apply.
 */
object FaceAligner {
    /** Template points in 112x112: image-left eye, image-right eye, image-left mouth corner, image-right mouth corner. */
    val TEMPLATE = floatArrayOf(
        38.2946f, 51.6963f,
        73.5318f, 51.5014f,
        41.5493f, 92.3655f,
        70.7299f, 92.2041f
    )

    /**
     * src/dst: x0,y0,x1,y1,... (same count). Returns [a, b, tx, ty] with
     * x' = a*x - b*y + tx ; y' = b*x + a*y + ty.
     */
    fun similarity(src: FloatArray, dst: FloatArray): FloatArray {
        val n = src.size / 2
        var msx = 0.0; var msy = 0.0; var mdx = 0.0; var mdy = 0.0
        for (i in 0 until n) { msx += src[2 * i]; msy += src[2 * i + 1]; mdx += dst[2 * i]; mdy += dst[2 * i + 1] }
        msx /= n; msy /= n; mdx /= n; mdy /= n
        var a = 0.0; var b = 0.0; var norm = 0.0
        for (i in 0 until n) {
            val sx = src[2 * i] - msx; val sy = src[2 * i + 1] - msy
            val dx = dst[2 * i] - mdx; val dy = dst[2 * i + 1] - mdy
            a += sx * dx + sy * dy
            b += sx * dy - sy * dx
            norm += sx * sx + sy * sy
        }
        if (norm == 0.0) return floatArrayOf(1f, 0f, 0f, 0f)
        val c = a / norm; val s = b / norm
        val tx = mdx - (c * msx - s * msy)
        val ty = mdy - (s * msx + c * msy)
        return floatArrayOf(c.toFloat(), s.toFloat(), tx.toFloat(), ty.toFloat())
    }

    /** Transform for a detected face; uses the 4 points if available, else the 2 eyes. Null when no eyes. */
    fun transformFor(
        imageLeftEye: FloatArray?, imageRightEye: FloatArray?,
        imageLeftMouth: FloatArray?, imageRightMouth: FloatArray?
    ): FloatArray? {
        if (imageLeftEye == null || imageRightEye == null) return null
        return if (imageLeftMouth != null && imageRightMouth != null) {
            similarity(
                floatArrayOf(imageLeftEye[0], imageLeftEye[1], imageRightEye[0], imageRightEye[1],
                    imageLeftMouth[0], imageLeftMouth[1], imageRightMouth[0], imageRightMouth[1]),
                TEMPLATE
            )
        } else {
            similarity(
                floatArrayOf(imageLeftEye[0], imageLeftEye[1], imageRightEye[0], imageRightEye[1]),
                TEMPLATE.copyOfRange(0, 4)
            )
        }
    }
}
