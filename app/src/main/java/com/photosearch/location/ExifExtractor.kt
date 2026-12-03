package com.photosearch.location

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import com.photosearch.utils.AppLogger
import java.text.SimpleDateFormat
import java.util.*

data class ExifData(
    val latitude: Double?,
    val longitude: Double?,
    val dateTaken: Date?,
    val dateString: String?
)

class ExifExtractor(private val context: Context) {
    
    private val contentResolver: ContentResolver = context.contentResolver
    
    fun extractExif(uri: Uri): ExifData? {
        return try {
            // On Android 10+, need to request original location-preserved URI
            val inputStream = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    val originalUri = MediaStore.setRequireOriginal(uri)
                    contentResolver.openInputStream(originalUri)
                } catch (e: SecurityException) {
                    // ACCESS_MEDIA_LOCATION not granted or user denied
                    AppLogger.w("ExifExtractor", "EXIF_LIMIT: ACCESS_MEDIA_LOCATION denied for $uri, GPS may be redacted")
                    contentResolver.openInputStream(uri)
                }
            } else {
                contentResolver.openInputStream(uri)
            }
            
            inputStream?.use { stream ->
                val exif = ExifInterface(stream)
                
                // Extract GPS coordinates
                val latLong = FloatArray(2)
                val hasLatLong = exif.getLatLong(latLong)
                
                val latitude = if (hasLatLong) latLong[0].toDouble() else null
                val longitude = if (hasLatLong) latLong[1].toDouble() else null
                
                if (!hasLatLong) {
                    AppLogger.d("ExifExtractor", "EXIF_NO_GPS: Photo has no GPS data: $uri")
                }
                
                // Extract date taken
                val dateTimeOriginal = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
                val dateTimeDigitized = exif.getAttribute(ExifInterface.TAG_DATETIME_DIGITIZED)
                val dateTime = exif.getAttribute(ExifInterface.TAG_DATETIME)
                
                val dateString = dateTimeOriginal ?: dateTimeDigitized ?: dateTime
                val dateTaken = dateString?.let { parseDateString(it) }
                
                if (dateString == null) {
                    AppLogger.d("ExifExtractor", "EXIF_NO_DATE: Photo has no EXIF date: $uri")
                }
                
                ExifData(
                    latitude = latitude,
                    longitude = longitude,
                    dateTaken = dateTaken,
                    dateString = dateString
                )
            }
        } catch (e: Exception) {
            AppLogger.e("ExifExtractor", "Failed to extract EXIF from $uri", e)
            null
        }
    }
    
    private fun parseDateString(dateString: String): Date? {
        return try {
            // EXIF date format: "2024:03:15 14:23:45"
            val format = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US)
            format.parse(dateString)
        } catch (e: Exception) {
            try {
                // Try alternative format: "2024-03-15 14:23:45"
                val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                format.parse(dateString)
            } catch (e2: Exception) {
                AppLogger.w("ExifExtractor", "Failed to parse EXIF date: $dateString")
                null
            }
        }
    }
}
