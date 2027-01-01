package com.photosearch.utils

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import androidx.exifinterface.media.ExifInterface
import java.util.Locale

/** EXIF orientation handling for OCR, YOLO, landmarks and the face pipeline (BitmapFactory ignores EXIF orientation for JPEG, but auto-rotates HEIC/HEIF on API 29+). */
object ImageOrientation {
    data class TransformInfo(val matrix: Matrix, val degrees: Int, val flipped: Boolean)

    /**
     * On Android 10+ (API 29+), BitmapFactory decodes HEIC/HEIF via ImageDecoder/HEIF decoder
     * which already applies EXIF orientation. Applying EXIF rotation again would double-rotate.
     */
    fun isHeifAlreadyAutoRotated(mimeType: String?, uriString: String? = null): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val m = mimeType?.lowercase(Locale.US)
        if (m == "image/heic" || m == "image/heif" || m == "image/heic-sequence" || m == "image/heif-sequence") {
            return true
        }
        val path = uriString?.lowercase(Locale.US) ?: return false
        return path.endsWith(".heic") || path.endsWith(".heif")
    }

    fun isHeifAlreadyAutoRotated(resolver: ContentResolver, uri: Uri): Boolean {
        val mime = try { resolver.getType(uri) } catch (_: Exception) { null }
        return isHeifAlreadyAutoRotated(mime, uri.toString())
    }

    fun transformInfo(resolver: ContentResolver, uri: Uri): TransformInfo? = try {
        resolver.openInputStream(uri)?.use { s ->
            val exif = ExifInterface(s)
            val deg = exif.rotationDegrees
            val flip = exif.isFlipped
            if (deg == 0 && !flip) null else TransformInfo(
                Matrix().apply {
                    if (flip) postScale(-1f, 1f)
                    postRotate(deg.toFloat())
                },
                deg,
                flip
            )
        }
    } catch (e: Exception) {
        null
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

    /** Applies EXIF rotation/flip to [src] if needed; skips HEIC/HEIF already rotated by BitmapFactory on API 29+. */
    fun rotateIfNeeded(resolver: ContentResolver, uri: Uri, src: Bitmap): Bitmap {
        val info = transformInfo(resolver, uri) ?: return src
        if (isHeifAlreadyAutoRotated(resolver, uri)) {
            AppLogger.d("ImageOrientation", "IMAGE_ORIENTATION_SKIPPED_HEIC: $uri exif=${info.degrees}deg flip=${info.flipped} (already auto-rotated by decoder)")
            return src
        }
        val rotated = Bitmap.createBitmap(src, 0, 0, src.width, src.height, info.matrix, true)
        if (rotated !== src) src.recycle()
        AppLogger.d("ImageOrientation", "IMAGE_ORIENTATION_FIXED: $uri rotated ${info.degrees}deg flip=${info.flipped} (${rotated.width}x${rotated.height})")
        return rotated
    }

    /** Downsampled upright decode (for face thumbnails on the People screen). */
    fun decodeUpright(resolver: ContentResolver, uri: Uri, maxDim: Int): Bitmap? {
        val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, b) }
        if (b.outWidth <= 0 || b.outHeight <= 0) return null
        var sample = 1
        while (b.outWidth / (sample * 2) >= maxDim || b.outHeight / (sample * 2) >= maxDim) sample *= 2
        val bmp = resolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return null
        if (isHeifAlreadyAutoRotated(resolver, uri)) return bmp
        val m = matrixFor(resolver, uri) ?: return bmp
        val r = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        if (r !== bmp) bmp.recycle()
        return r
    }
}
