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

    /**
     * v1.0.13. Which ML Kit landmark is on which side of the image is decided by the geometry, not trusted from
     * the labels: ML Kit documents LEFT_EYE as the subject's own left eye (image right), but developers have
     * reported the opposite. With the wrong side the 4-point fit cannot mirror, so it shrinks the face to about a
     * quarter of the 112x112 crop (mostly background goes into the model); with 2 points it turns it upside down.
     * Both label readings are fitted; the one that fits the template better wins (with 2 points both fit exactly,
     * then the one that keeps the face within 90 degrees of upright wins).
     *
     * [labelsSwapped] = true when the image-left points were ML Kit's LEFT_* landmarks (against the documentation).
     * [rms] / [otherRms] = fit error in template pixels of the chosen / the other reading.
     */
    class Alignment(val transform: FloatArray, val labelsSwapped: Boolean, val rms: Float, val otherRms: Float)

    /** Arguments are ML Kit's own labels (subject's left/right). Null when an eye is missing. */
    fun alignFromSubjectLandmarks(
        subjectLeftEye: FloatArray?, subjectRightEye: FloatArray?,
        subjectLeftMouth: FloatArray?, subjectRightMouth: FloatArray?
    ): Alignment? {
        if (subjectLeftEye == null || subjectRightEye == null) return null
        val mouth = subjectLeftMouth != null && subjectRightMouth != null
        // As documented: the subject's right eye appears on the image's left.
        val docSrc = if (mouth) floatArrayOf(subjectRightEye[0], subjectRightEye[1], subjectLeftEye[0], subjectLeftEye[1],
            subjectRightMouth!![0], subjectRightMouth[1], subjectLeftMouth!![0], subjectLeftMouth[1])
        else floatArrayOf(subjectRightEye[0], subjectRightEye[1], subjectLeftEye[0], subjectLeftEye[1])
        val swapSrc = if (mouth) floatArrayOf(subjectLeftEye[0], subjectLeftEye[1], subjectRightEye[0], subjectRightEye[1],
            subjectLeftMouth!![0], subjectLeftMouth[1], subjectRightMouth!![0], subjectRightMouth[1])
        else floatArrayOf(subjectLeftEye[0], subjectLeftEye[1], subjectRightEye[0], subjectRightEye[1])
        val dst = if (mouth) TEMPLATE else TEMPLATE.copyOfRange(0, 4)
        val doc = similarity(docSrc, dst); val swap = similarity(swapSrc, dst)
        val eDoc = rms(doc, docSrc, dst); val eSwap = rms(swap, swapSrc, dst)
        val useSwap = if (kotlin.math.abs(eDoc - eSwap) < 0.5f) doc[0] < 0f && swap[0] >= 0f else eSwap < eDoc
        return if (useSwap) Alignment(swap, true, eSwap, eDoc) else Alignment(doc, false, eDoc, eSwap)
    }

    /** Root-mean-square distance (template pixels) between the transformed [src] points and [dst]. */
    fun rms(t: FloatArray, src: FloatArray, dst: FloatArray): Float {
        val n = src.size / 2
        var sum = 0.0
        for (i in 0 until n) {
            val x = src[2 * i]; val y = src[2 * i + 1]
            val dx = t[0] * x - t[1] * y + t[2] - dst[2 * i]
            val dy = t[1] * x + t[0] * y + t[3] - dst[2 * i + 1]
            sum += dx * dx + dy * dy
        }
        return kotlin.math.sqrt(sum / n).toFloat()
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
