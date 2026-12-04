package com.photosearch.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * One detected face. Box is normalised (0..1) to the upright (EXIF-rotated) photo.
 * embedding = 128 float32 (little-endian) from MobileFaceNet, L2-normalised.
 */
@Entity(
    tableName = "faces",
    indices = [Index(value = ["photoUri"]), Index(value = ["personId"])]
)
data class FaceEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val photoUri: String,
    val boxLeft: Float,
    val boxTop: Float,
    val boxRight: Float,
    val boxBottom: Float,
    @ColumnInfo(typeAffinity = ColumnInfo.BLOB) val embedding: ByteArray,
    val personId: Long,
    val createdAt: Long,
    /** 1 = the user put this face on its person by hand (moved it / removed it); auto steps never move it. */
    val confirmed: Int = 0
)

/** A cluster of faces = one person. name is null until the user names it. */
@Entity(tableName = "persons")
data class PersonEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String? = null,
    val createdAt: Long
)

/** People screen row. */
data class PersonSummary(
    val id: Long,
    val name: String?,
    val photoCount: Int,
    val faceCount: Int,
    val coverFaceId: Long
)
