package com.photosearch.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface FaceDao {
    @Insert
    suspend fun insertFace(face: FaceEntity): Long

    @Insert
    suspend fun insertPerson(person: PersonEntity): Long

    @Query("SELECT * FROM faces WHERE photoUri = :uri")
    suspend fun getFacesForPhoto(uri: String): List<FaceEntity>

    @Query("SELECT * FROM faces WHERE personId = :personId ORDER BY id")
    suspend fun getFacesForPerson(personId: Long): List<FaceEntity>

    @Query("SELECT * FROM faces WHERE personId = :personId ORDER BY id")
    fun observeFacesForPerson(personId: Long): Flow<List<FaceEntity>>

    @Query("SELECT * FROM faces WHERE id = :id")
    suspend fun getFace(id: Long): FaceEntity?

    @Query("SELECT * FROM faces")
    suspend fun getAllFaces(): List<FaceEntity>

    @Query("SELECT f.id AS id, f.personId AS personId, f.embedding AS embedding, f.confirmed AS confirmed, f.aligned AS aligned, f.orphaned AS orphaned, COALESCE(p.indexGen, 0) AS photoGen FROM faces f LEFT JOIN photos p ON p.contentUri = f.photoUri")
    suspend fun getAllFaceEmbeddings(): List<FaceEmbeddingRow>

    @Query("UPDATE faces SET confirmed = :confirmed, orphaned = :orphaned WHERE id = :faceId")
    suspend fun setConfirmedAndOrphaned(faceId: Long, confirmed: Int, orphaned: Int)

    @Query("DELETE FROM face_assignments WHERE id = :id")
    suspend fun deleteAssignment(id: Long)

    @Query("UPDATE faces SET confirmed = 1 WHERE id = :faceId")
    suspend fun setConfirmed(faceId: Long)

    @Query("UPDATE faces SET boxLeft = :left, boxTop = :top, boxRight = :right, boxBottom = :bottom, embedding = :embedding, aligned = :aligned, orphaned = 0 WHERE id = :faceId")
    suspend fun updateFaceGeometry(faceId: Long, left: Float, top: Float, right: Float, bottom: Float, embedding: ByteArray, aligned: Int)

    @Query("UPDATE faces SET orphaned = 0 WHERE id = :faceId")
    suspend fun clearFaceOrphaned(faceId: Long)

    /** v1.0.19: confirmed faces that were excluded from a move in v1.0.16/v1.0.17 (MOVE_EXCLUDED_CONFIRMED) and were
     *  never explicitly confirmed by the user afterwards (MANUAL_CONFIRM / MOVE_PICKED / REMOVE_KEPT_CONFIRMED). */
    @Query("""
        SELECT DISTINCT e.faceId FROM face_assignments e
        INNER JOIN faces f ON f.id = e.faceId
        WHERE e.path = 'MOVE_EXCLUDED_CONFIRMED'
          AND NOT EXISTS (
            SELECT 1 FROM face_assignments l
            WHERE l.faceId = e.faceId AND l.id > e.id
              AND l.path IN ('MANUAL_CONFIRM', 'MOVE_PICKED', 'REMOVE_KEPT_CONFIRMED')
          )
    """)
    suspend fun getMoveExcludedConfirmedFaceIds(): List<Long>

    /**
     * v1.0.20: confirmed faces whose LATEST provenance is still 'legacy_confirmed' (confirmed before v1.0.16,
     * seeded by migration 6->7, never re-confirmed by the user since). They are not reclassify anchors until
     * the user confirms them again ('본인 맞음' writes source 'manual').
     */
    @Query("""
        SELECT f.id FROM faces f
        INNER JOIN face_assignments a ON a.faceId = f.id
        INNER JOIN (SELECT faceId, MAX(id) AS maxId FROM face_assignments GROUP BY faceId) l ON a.id = l.maxId
        WHERE f.confirmed = 1 AND a.source = 'legacy_confirmed'
    """)
    suspend fun getLegacyConfirmedFaceIds(): List<Long>

    @Query("UPDATE faces SET orphaned = 1 WHERE id = :faceId")
    suspend fun markFaceOrphaned(faceId: Long)

    @Query("SELECT COUNT(*) FROM faces WHERE personId = :personId")
    suspend fun countFacesForPerson(personId: Long): Int

    @Query("DELETE FROM faces WHERE id IN (:ids)")
    suspend fun deleteFaces(ids: List<Long>)

    @Query("DELETE FROM faces WHERE photoUri = :uri")
    suspend fun deleteFacesForPhoto(uri: String)

    @Query("UPDATE faces SET personId = :toPerson WHERE personId = :fromPerson")
    suspend fun moveFaces(fromPerson: Long, toPerson: Long)

    @Query("UPDATE faces SET personId = :personId WHERE id = :faceId")
    suspend fun setFacePerson(faceId: Long, personId: Long)

    @Query("SELECT * FROM persons")
    suspend fun getAllPersons(): List<PersonEntity>

    @Query("SELECT DISTINCT name FROM persons WHERE name IS NOT NULL AND name != '' AND unsorted = 0")
    suspend fun getAllNamedPersonNames(): List<String>

    @Query("SELECT * FROM persons WHERE id = :id")
    suspend fun getPerson(id: Long): PersonEntity?

    /** The "자동 분류 안 됨" bucket, if it exists. */
    @Query("SELECT * FROM persons WHERE unsorted = 1 ORDER BY id LIMIT 1")
    suspend fun getUnsortedPerson(): PersonEntity?

    @Query("SELECT * FROM persons WHERE id = :id")
    fun observePerson(id: Long): Flow<PersonEntity?>

    @Query("UPDATE persons SET name = :name WHERE id = :id")
    suspend fun setPersonName(id: Long, name: String?)

    @Query("DELETE FROM persons WHERE id = :id")
    suspend fun deletePerson(id: Long)

    /** Persons that lost all faces (e.g. after a photo was re-indexed). Named ones are kept so the name survives. */
    @Query("DELETE FROM persons WHERE name IS NULL AND id NOT IN (SELECT DISTINCT personId FROM faces)")
    suspend fun deleteEmptyUnnamedPersons(): Int

    /** People screen: named people first, then unnamed, the "자동 분류 안 됨" bucket last; inside each group biggest first (by number of photos). */
    @Query("""
        SELECT p.id AS id, p.name AS name, COUNT(DISTINCT f.photoUri) AS photoCount, COUNT(f.id) AS faceCount, MIN(f.id) AS coverFaceId, p.unsorted AS unsorted
        FROM persons p JOIN faces f ON f.personId = p.id
        GROUP BY p.id
        ORDER BY p.unsorted ASC, (p.name IS NULL OR p.name = '') ASC, photoCount DESC, faceCount DESC, p.id
    """)
    fun observePeople(): Flow<List<PersonSummary>>

    @Query("SELECT COUNT(*) FROM faces")
    fun observeFaceCount(): Flow<Int>

    @Query("SELECT DISTINCT photoUri FROM faces WHERE personId = :personId")
    suspend fun getPhotoUrisForPerson(personId: Long): List<String>

    // ---- v1.0.13: faces the user took out of a person ("not this person") ----

    @Insert
    suspend fun insertReject(reject: FaceRejectEntity): Long

    @Query("SELECT * FROM face_rejects ORDER BY id")
    suspend fun getAllRejects(): List<FaceRejectEntity>

    @Query("SELECT * FROM face_rejects WHERE personId = :personId ORDER BY id")
    suspend fun getRejectsForPerson(personId: Long): List<FaceRejectEntity>

    @Query("SELECT COUNT(*) FROM face_rejects WHERE personId = :personId")
    fun observeRejectCount(personId: Long): Flow<Int>

    /** Merge: what was learned for [fromPerson] now belongs to [toPerson] (same person). */
    @Query("UPDATE face_rejects SET personId = :toPerson WHERE personId = :fromPerson")
    suspend fun moveRejects(fromPerson: Long, toPerson: Long)

    @Query("DELETE FROM face_rejects WHERE id IN (:ids)")
    suspend fun deleteRejects(ids: List<Long>)

    @Query("DELETE FROM face_rejects WHERE id = :id")
    suspend fun deleteRejectById(id: Long): Int

    @Query("DELETE FROM face_rejects WHERE personId = :personId")
    suspend fun deleteRejectsForPerson(personId: Long): Int

    /** Rejects of persons that no longer exist (an unnamed cluster that lost its last face). */
    @Query("DELETE FROM face_rejects WHERE personId NOT IN (SELECT id FROM persons)")
    suspend fun deleteOrphanRejects(): Int

    // ---- v1.0.16: per-face assignment provenance (DB) + baseline stats ----

    @Insert
    suspend fun insertAssignment(assignment: FaceAssignmentEntity): Long

    @Query("SELECT * FROM face_assignments WHERE faceId = :faceId ORDER BY id DESC")
    suspend fun getAssignmentsForFace(faceId: Long): List<FaceAssignmentEntity>

    @Query("SELECT * FROM face_assignments WHERE faceId = :faceId ORDER BY id DESC LIMIT 1")
    suspend fun getLatestAssignmentForFace(faceId: Long): FaceAssignmentEntity?

    @Query("""
        SELECT a.faceId FROM face_assignments a
        INNER JOIN (
            SELECT faceId, MAX(id) AS maxId FROM face_assignments GROUP BY faceId
        ) latest ON a.id = latest.maxId
        WHERE a.path = 'REINDEX_MOVE_DEFERRED'
    """)
    suspend fun getDeferredMoveFaceIds(): List<Long>

    @Query("DELETE FROM face_assignments WHERE faceId IN (:faceIds)")
    suspend fun deleteAssignmentsForFaces(faceIds: List<Long>)

    @Query("SELECT * FROM face_assignments WHERE photoUri = :photoUri ORDER BY id DESC")
    suspend fun getAssignmentsForPhoto(photoUri: String): List<FaceAssignmentEntity>

    @Query("DELETE FROM face_assignments WHERE photoUri = :photoUri")
    suspend fun deleteAssignmentsForPhoto(photoUri: String)

    @Query("""
        SELECT a.source AS source, COUNT(*) AS count
        FROM face_assignments a
        INNER JOIN (
            SELECT faceId, MAX(id) AS maxId FROM face_assignments GROUP BY faceId
        ) latest ON a.id = latest.maxId
        INNER JOIN faces f ON f.id = a.faceId
        GROUP BY a.source
    """)
    suspend fun getLatestAssignmentSourceCounts(): List<AssignmentSourceCount>

    @Query("""
        SELECT COUNT(*) FROM (
            SELECT photoUri, personId FROM faces f
            JOIN persons p ON p.id = f.personId
            WHERE p.unsorted = 0
            GROUP BY photoUri, personId
            HAVING COUNT(*) > 1
        )
    """)
    suspend fun countSamePhotoDuplicatePersons(): Int

    /** Re-computes photos.personNames (FTS-indexed) for one photo from its faces' named persons. */
    @Query("""
        UPDATE photos SET personNames = COALESCE((
            SELECT group_concat(name, ',') FROM (
                SELECT DISTINCT p.name AS name FROM faces f JOIN persons p ON p.id = f.personId
                WHERE f.photoUri = :uri AND p.name IS NOT NULL AND p.name != '' ORDER BY p.name
            )
        ), '')
        WHERE contentUri = :uri
    """)
    suspend fun refreshPersonNamesOnly(uri: String)

    @Query("SELECT ocrText, locationTags, landmarkTags, personNames, dateTags FROM photos WHERE contentUri = :uri")
    suspend fun getSearchSourceRow(uri: String): SearchSourceRow?

    @Query("UPDATE photos SET searchText = :searchText WHERE contentUri = :uri")
    suspend fun updateSearchText(uri: String, searchText: String)

    /**
     * v1.0.20: re-computes photos.personNames and the search-only photos.searchText, so a renamed person
     * "Tom아빠" is indexed both attached and split ("Tom 아빠") and is found by "tom".
     */
    suspend fun refreshPersonNames(uri: String) {
        refreshPersonNamesOnly(uri)
        val r = getSearchSourceRow(uri) ?: return
        updateSearchText(uri, com.photosearch.utils.TextNormalizer.buildSearchText(r.ocrText, r.locationTags, r.landmarkTags, r.personNames, r.dateTags))
    }
}

data class FaceEmbeddingRow(
    val id: Long,
    val personId: Long,
    val embedding: ByteArray,
    val confirmed: Int,
    val aligned: Int,
    val orphaned: Int = 0,
    val photoGen: Int
)

data class SearchSourceRow(val ocrText: String, val locationTags: String, val landmarkTags: String, val personNames: String, val dateTags: String)
