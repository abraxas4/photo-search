package com.photosearch.data

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "photos")
data class PhotoEntity(
    @PrimaryKey val contentUri: String,
    val dateModified: Long,
    val size: Long,
    val ocrText: String,
    val phoneNumbers: String, // JSON array of phone objects
    val tags: String, // JSON array of tags
    val isBusinessCard: Boolean,
    val indexedAt: Long,
    val locationTags: String = "", // Bilingual location tags (e.g. "London/런던, United Kingdom/영국")
    val dateTags: String = "", // Date tags (e.g. "2024, March/3월, 2024-03")
    val latitude: Double? = null,
    val longitude: Double? = null,
    val dateTaken: Long? = null,
    val landmarkTags: String = "", // Bilingual landmark tags (GPS + Vision union)
    // 1 once the photo has had its EXIF place/date + landmark pass (v1.0.7). Lets a re-scan resume after
    // a restart instead of starting over, and stops photos with no EXIF from being re-scanned every run.
    val rescanned: Int = 0
)

@Entity(tableName = "photos_fts")
@androidx.room.Fts4(contentEntity = PhotoEntity::class)
data class PhotoFtsEntity(
    @PrimaryKey val rowid: Long,
    val ocrText: String,
    val phoneNumbers: String,
    val tags: String,
    val locationTags: String,
    val dateTags: String,
    val landmarkTags: String
)

data class PhoneNumber(
    val normalized: String, // digits only, e.g. "01012345678"
    val formatted: String   // with hyphens, e.g. "010-1234-5678"
)

data class DetectedTag(
    val label: String,
    val confidence: Float
)
