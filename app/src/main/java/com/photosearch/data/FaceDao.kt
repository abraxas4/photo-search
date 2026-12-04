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

    @Query("SELECT f.id AS id, f.personId AS personId, f.embedding AS embedding, f.confirmed AS confirmed, COALESCE(p.indexGen, 0) AS photoGen FROM faces f LEFT JOIN photos p ON p.contentUri = f.photoUri")
    suspend fun getAllFaceEmbeddings(): List<FaceEmbeddingRow>

    @Query("UPDATE faces SET confirmed = 1 WHERE id = :faceId")
    suspend fun setConfirmed(faceId: Long)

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

    @Query("SELECT * FROM persons WHERE id = :id")
    suspend fun getPerson(id: Long): PersonEntity?

    @Query("SELECT * FROM persons WHERE id = :id")
    fun observePerson(id: Long): Flow<PersonEntity?>

    @Query("UPDATE persons SET name = :name WHERE id = :id")
    suspend fun setPersonName(id: Long, name: String?)

    @Query("DELETE FROM persons WHERE id = :id")
    suspend fun deletePerson(id: Long)

    /** Persons that lost all faces (e.g. after a photo was re-indexed). Named ones are kept so the name survives. */
    @Query("DELETE FROM persons WHERE name IS NULL AND id NOT IN (SELECT DISTINCT personId FROM faces)")
    suspend fun deleteEmptyUnnamedPersons(): Int

    /** People screen: named people first, then unnamed; inside each group biggest first (by number of photos). */
    @Query("""
        SELECT p.id AS id, p.name AS name, COUNT(DISTINCT f.photoUri) AS photoCount, COUNT(f.id) AS faceCount, MIN(f.id) AS coverFaceId
        FROM persons p JOIN faces f ON f.personId = p.id
        GROUP BY p.id
        ORDER BY (p.name IS NULL OR p.name = '') ASC, photoCount DESC, faceCount DESC, p.id
    """)
    fun observePeople(): Flow<List<PersonSummary>>

    @Query("SELECT COUNT(*) FROM faces")
    fun observeFaceCount(): Flow<Int>

    @Query("SELECT DISTINCT photoUri FROM faces WHERE personId = :personId")
    suspend fun getPhotoUrisForPerson(personId: Long): List<String>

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
    suspend fun refreshPersonNames(uri: String)
}

data class FaceEmbeddingRow(
    val id: Long,
    val personId: Long,
    val embedding: ByteArray,
    val confirmed: Int,
    val photoGen: Int
)
