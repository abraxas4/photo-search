package com.photosearch.utils

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import androidx.exifinterface.media.ExifInterface

/**
 * EXIF orientation handling for OCR, YOLO, landmarks and the face pipeline.
 *
 * v1.0.18: Never assumes whether a decoder auto-rotated HEIC/JPEG/etc. Instead, decides from
 * the facts at decode time by comparing the decoded bitmap's width/height with the raw EXIF
 * dimensions and/or ImageDecoder's EXIF-oriented header dimensions. Applies to all formats.
 * Logs IMAGE_ORIENTATION_FIXED or IMAGE_ORIENTATION_ALREADY_APPLIED on every rotated photo.
 */
object ImageOrientation {
    data class TransformInfo(
        val matrix: Matrix,
        val degrees: Int,
        val flipped: Boolean,
        val rawWidth: Int? = null,
        val rawHeight: Int? = null
    )

    enum class Decision {
        NO_EXIF_ROTATION,
        APPLY_EXIF,
        ALREADY_APPLIED
    }

    private class HeaderProbeAbort(val width: Int, val height: Int) : RuntimeException()

    /**
     * Pure decision function testable with synthetic bitmaps/dimensions.
     * Compares [decodedWidth]x[decodedHeight] against [orientedWidth]x[orientedHeight] (if known)
     * and [rawWidth]x[rawHeight] (if known) for 90/270-degree EXIF rotations.
     */
    fun decideOrientation(
        decodedWidth: Int,
        decodedHeight: Int,
        exifDegrees: Int,
        exifFlipped: Boolean,
        rawWidth: Int? = null,
        rawHeight: Int? = null,
        orientedWidth: Int? = null,
        orientedHeight: Int? = null
    ): Decision {
        val normDeg = ((exifDegrees % 360) + 360) % 360
        if (normDeg == 0 && !exifFlipped) return Decision.NO_EXIF_ROTATION

        if ((normDeg == 90 || normDeg == 270) && decodedWidth > 0 && decodedHeight > 0 && decodedWidth != decodedHeight) {
            val decodedLandscape = decodedWidth > decodedHeight
            if (orientedWidth != null && orientedHeight != null && orientedWidth > 0 && orientedHeight > 0 && orientedWidth != orientedHeight) {
                val orientedLandscape = orientedWidth > orientedHeight
                return if (decodedLandscape == orientedLandscape) Decision.ALREADY_APPLIED else Decision.APPLY_EXIF
            }
            if (rawWidth != null && rawHeight != null && rawWidth > 0 && rawHeight > 0 && rawWidth != rawHeight) {
                val rawLandscape = rawWidth > rawHeight
                val expectedOrientedLandscape = !rawLandscape
                return if (decodedLandscape == expectedOrientedLandscape) Decision.ALREADY_APPLIED else Decision.APPLY_EXIF
            }
        }
        // For 180deg, flips, square images, or when no dimension metadata exists:
        // BitmapFactory does not apply EXIF rotation by default, so apply EXIF.
        return Decision.APPLY_EXIF
    }

    /** Cheap EXIF header check (no bitmap decode): true if photo has non-zero EXIF rotation or flip. */
    fun hasExifRotation(resolver: ContentResolver, uri: Uri): Boolean = transformInfo(resolver, uri) != null

    fun transformInfo(resolver: ContentResolver, uri: Uri): TransformInfo? = try {
        resolver.openInputStream(uri)?.use { s ->
            val exif = ExifInterface(s)
            val deg = exif.rotationDegrees
            val flip = exif.isFlipped
            if (deg == 0 && !flip) null else {
                val w1 = exif.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0)
                val h1 = exif.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0)
                val w2 = exif.getAttributeInt(ExifInterface.TAG_PIXEL_X_DIMENSION, 0)
                val h2 = exif.getAttributeInt(ExifInterface.TAG_PIXEL_Y_DIMENSION, 0)
                val rawW = when {
                    w1 > 0 && h1 > 0 -> w1
                    w2 > 0 && h2 > 0 -> w2
                    else -> null
                }
                val rawH = when {
                    w1 > 0 && h1 > 0 -> h1
                    w2 > 0 && h2 > 0 -> h2
                    else -> null
                }
                TransformInfo(
                    Matrix().apply {
                        if (flip) postScale(-1f, 1f)
                        postRotate(deg.toFloat())
                    },
                    deg,
                    flip,
                    rawW,
                    rawH
                )
            }
        }
    } catch (e: Exception) {
        null
    }

    /**
     * Reads EXIF-oriented dimensions from ImageDecoder header without decoding pixels (API 28+).
     * Returns null if unavailable or unsupported.
     */
    private fun probeOrientedHeaderSize(resolver: ContentResolver, uri: Uri): Pair<Int, Int>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        return try {
            val source = ImageDecoder.createSource(resolver, uri)
            ImageDecoder.decodeBitmap(source) { _, info, _ ->
                throw HeaderProbeAbort(info.size.width, info.size.height)
            }
            null
        } catch (abort: HeaderProbeAbort) {
            if (abort.width > 0 && abort.height > 0) abort.width to abort.height else null
        } catch (_: Throwable) {
            null
        }
    }

    fun matrixFor(resolver: ContentResolver, uri: Uri): Matrix? = transformInfo(resolver, uri)?.matrix

    /** ARGB_8888 upright copy of [src] (src is not recycled). */
    fun upright(src: Bitmap, m: Matrix?): Bitmap {
        val argb = if (src.config == Bitmap.Config.ARGB_8888) src else src.copy(Bitmap.Config.ARGB_8888, false)
        if (m == null) return if (argb === src) src.copy(Bitmap.Config.ARGB_8888, false) else argb
        val r = Bitmap.createBitmap(argb, 0, 0, argb.width, argb.height, m, true)
        if (argb !== src && r !== argb) argb.recycle()
        return r
    }

    /**
     * Applies [info] rotation/flip to [src] only when [decideOrientation] indicates [src] is still in
     * raw orientation. Testable directly with synthetic bitmaps.
     */
    fun rotateBitmapIfNeeded(
        src: Bitmap,
        exifDegrees: Int,
        exifFlipped: Boolean,
        rawWidth: Int? = null,
        rawHeight: Int? = null,
        orientedWidth: Int? = null,
        orientedHeight: Int? = null,
        uriLabel: String = ""
    ): Bitmap {
        val decision = decideOrientation(
            decodedWidth = src.width,
            decodedHeight = src.height,
            exifDegrees = exifDegrees,
            exifFlipped = exifFlipped,
            rawWidth = rawWidth,
            rawHeight = rawHeight,
            orientedWidth = orientedWidth,
            orientedHeight = orientedHeight
        )
        return when (decision) {
            Decision.NO_EXIF_ROTATION -> src
            Decision.ALREADY_APPLIED -> {
                AppLogger.d(
                    "ImageOrientation",
                    "IMAGE_ORIENTATION_ALREADY_APPLIED: $uriLabel exif=${exifDegrees}deg flip=$exifFlipped " +
                        "decoded=${src.width}x${src.height} raw=${rawWidth}x${rawHeight} oriented=${orientedWidth}x${orientedHeight}"
                )
                src
            }
            Decision.APPLY_EXIF -> {
                val matrix = Matrix().apply {
                    if (exifFlipped) postScale(-1f, 1f)
                    postRotate(exifDegrees.toFloat())
                }
                val srcW = src.width
                val srcH = src.height
                val rotated = Bitmap.createBitmap(src, 0, 0, srcW, srcH, matrix, true)
                if (rotated !== src) src.recycle()
                AppLogger.d(
                    "ImageOrientation",
                    "IMAGE_ORIENTATION_FIXED: $uriLabel rotated ${exifDegrees}deg flip=$exifFlipped " +
                        "(${srcW}x${srcH} -> ${rotated.width}x${rotated.height}, raw=${rawWidth}x${rawHeight} oriented=${orientedWidth}x${orientedHeight})"
                )
                rotated
            }
        }
    }

    /** Applies EXIF rotation/flip to [src] if needed, deciding from decoded vs raw/oriented dimensions for all formats. */
    fun rotateIfNeeded(resolver: ContentResolver, uri: Uri, src: Bitmap): Bitmap {
        val info = transformInfo(resolver, uri) ?: return src
        val orientedSize = if (info.degrees == 90 || info.degrees == 270) probeOrientedHeaderSize(resolver, uri) else null
        return rotateBitmapIfNeeded(
            src = src,
            exifDegrees = info.degrees,
            exifFlipped = info.flipped,
            rawWidth = info.rawWidth,
            rawHeight = info.rawHeight,
            orientedWidth = orientedSize?.first,
            orientedHeight = orientedSize?.second,
            uriLabel = uri.toString()
        )
    }

    /** Downsampled upright decode (for face thumbnails on the People screen). */
    fun decodeUpright(resolver: ContentResolver, uri: Uri, maxDim: Int): Bitmap? {
        val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, b) }
        if (b.outWidth <= 0 || b.outHeight <= 0) return null
        var sample = 1
        while (maxOf(b.outWidth, b.outHeight) / (sample * 2) >= maxDim) sample *= 2
        val raw = resolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return null
        return rotateIfNeeded(resolver, uri, raw)
    }
}
