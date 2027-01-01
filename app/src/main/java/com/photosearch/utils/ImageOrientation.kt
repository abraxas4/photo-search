package com.photosearch.utils

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.exifinterface.media.ExifInterface

/** EXIF orientation handling for OCR, YOLO, landmarks and the face pipeline (BitmapFactory ignores EXIF orientation). */
object ImageOrientation {
    data class TransformInfo(val matrix: Matrix, val degrees: Int, val flipped: Boolean)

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

    /** Applies EXIF rotation/flip to [src] in place of raw bitmap if needed; returns (bitmap, rotated). */
    fun rotateIfNeeded(resolver: ContentResolver, uri: Uri, src: Bitmap): Bitmap {
        val info = transformInfo(resolver, uri) ?: return src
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
        val m = matrixFor(resolver, uri) ?: return bmp
        val r = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        if (r !== bmp) bmp.recycle()
        return r
    }
}
