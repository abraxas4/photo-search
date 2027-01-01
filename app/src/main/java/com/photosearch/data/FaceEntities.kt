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
    val confirmed: Int = 0,
    /**
     * v1.0.13: 1 = the crop was aligned by the eyes (reliable embedding); 0 = no eye landmarks, box crop only
     * (unreliable: such faces go to the "자동 분류 안 됨" bucket and never count as evidence for anyone).
     * Faces stored before v1.0.13 start as 1 (unknown); Index Now sets the real value.
     */
    val aligned: Int = 1,
    /**
     * v1.0.18: 1 = user-confirmed face whose box was not re-detected during reindex;
     * preserved as orphaned rather than deleted (logged FACE_CONFIRMED_KEPT_UNMATCHED).
     */
    @ColumnInfo(defaultValue = "0") val orphaned: Int = 0
)

/** A cluster of faces = one person. name is null until the user names it. */
@Entity(tableName = "persons")
data class PersonEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String? = null,
    val createdAt: Long,
    /** v1.0.13: 1 = the "자동 분류 안 됨" bucket (faces without eye landmarks). Never named, merged or matched against. */
    val unsorted: Int = 0
)

/**
 * v1.0.13: "this face is NOT this person", learned from the user's own corrections (빼기, moving a face to
 * someone else, leaving a face out of a move preview). The embedding is a copy, so what was learned survives
 * Index Now (face ids change when a photo is re-indexed) and the photo being deleted.
 */
@Entity(
    tableName = "face_rejects",
    indices = [Index(value = ["personId"])]
)
data class FaceRejectEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** The person the face was taken out of. */
    val personId: Long,
    /** The face as it was when the user took it out (for logs and for "moved back" = forget). */
    val faceId: Long,
    @ColumnInfo(typeAffinity = ColumnInfo.BLOB) val embedding: ByteArray,
    val createdAt: Long
)

/**
 * v1.0.16: Per-face assignment provenance stored in DB (summaries go to the 500KB log file).
 * [source]: "auto", "manual", "move-along", "merge", "reclassify", or "unknown".
 * [path]: concrete decision path (e.g. AUTO_ASSIGN, CLUSTER_JOIN, CLUSTER_NEW, MERGE_CONFIRMED, MOVE_PICKED, MOVE_ALONG).
 */
@Entity(
    tableName = "face_assignments",
    indices = [Index(value = ["faceId"]), Index(value = ["personId"]), Index(value = ["photoUri"])]
)
data class FaceAssignmentEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val faceId: Long,
    val personId: Long,
    val source: String,
    val path: String,
    val bestSim: Float? = null,
    val secondBestSim: Float? = null,
    val secondBestPersonId: Long? = null,
    val createdAt: Long,
    /** v1.0.17: photoUri + bbox so provenance survives faceId changes across reindex. */
    @ColumnInfo(defaultValue = "") val photoUri: String = "",
    val boxLeft: Float? = null,
    val boxTop: Float? = null,
    val boxRight: Float? = null,
    val boxBottom: Float? = null
)

/** People screen row. */
data class PersonSummary(
    val id: Long,
    val name: String?,
    val photoCount: Int,
    val faceCount: Int,
    val coverFaceId: Long,
    val unsorted: Int = 0
) {
    val isUnsorted: Boolean get() = unsorted == 1
}

data class AssignmentSourceCount(
    val source: String,
    val count: Int
)
