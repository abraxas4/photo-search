package com.photosearch.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RawQuery
import androidx.sqlite.db.SupportSQLiteQuery
import kotlinx.coroutines.flow.Flow

@Dao
interface PhotoDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertPhoto(photo: PhotoEntity)

    @Query("SELECT * FROM photos WHERE contentUri = :uri AND dateModified = :dateModified AND size = :size LIMIT 1")
    suspend fun getPhotoBySignature(uri: String, dateModified: Long, size: Long): PhotoEntity?

    @Query("SELECT * FROM photos WHERE contentUri = :uri LIMIT 1")
    suspend fun getPhotoByUri(uri: String): PhotoEntity?

    @Query("SELECT COUNT(*) FROM photos")
    fun getIndexedCount(): Flow<Int>

    /** Photos whose EXIF/landmark re-scan is done (shown as "X / Y" on the main screen). */
    @Query("SELECT COUNT(*) FROM photos WHERE rescanned = 1")
    fun getRescannedCount(): Flow<Int>

    /** Only the URIs: loading every full row (with OCR text) just to learn what is indexed is slow and memory-hungry. */
    @Query("SELECT contentUri FROM photos")
    suspend fun getAllUris(): List<String>

    /** Re-scan queue, newest first. Persisted via the rescanned column, so a restart resumes here. */
    @Query("SELECT contentUri FROM photos WHERE rescanned = 0 ORDER BY indexedAt DESC")
    suspend fun getUrisNeedingRescan(): List<String>

    @Query("""
        SELECT p.* FROM photos p
        JOIN photos_fts fts ON p.rowid = fts.rowid
        WHERE photos_fts MATCH :query
        ORDER BY p.indexedAt DESC
    """)
    fun searchPhotos(query: String): Flow<List<PhotoEntity>>

    @Query("""
        SELECT p.* FROM photos p
        JOIN photos_fts fts ON p.rowid = fts.rowid
        WHERE photos_fts MATCH :query
        ORDER BY p.indexedAt DESC
    """)
    suspend fun searchPhotosFtsOnce(query: String): List<PhotoEntity>

    @Query("""
        SELECT p.* FROM photos p
        JOIN photos_fts fts ON p.rowid = fts.rowid
        WHERE p.isBusinessCard = 1 AND photos_fts MATCH :query
        ORDER BY p.indexedAt DESC
    """)
    suspend fun searchBusinessCardsFtsOnce(query: String): List<PhotoEntity>

    @Query("SELECT * FROM photos WHERE isBusinessCard = 1 ORDER BY indexedAt DESC")
    suspend fun getBusinessCardsOnce(): List<PhotoEntity>

    @RawQuery(observedEntities = [PhotoEntity::class])
    fun searchRaw(query: SupportSQLiteQuery): Flow<List<PhotoEntity>>

    @RawQuery
    suspend fun searchRawOnce(query: SupportSQLiteQuery): List<PhotoEntity>

    @Query("""
        SELECT * FROM photos
        WHERE isBusinessCard = 1
        ORDER BY indexedAt DESC
    """)
    fun getBusinessCards(): Flow<List<PhotoEntity>>

    @Query("""
        SELECT * FROM photos
        WHERE tags != '[]' AND tags != ''
        ORDER BY indexedAt DESC
    """)
    fun getPhotosWithTags(): Flow<List<PhotoEntity>>

    @Query("SELECT * FROM photos ORDER BY indexedAt DESC")
    fun getAllPhotos(): Flow<List<PhotoEntity>>

    /** Full re-index queue (photos below the requested generation), newest first; persisted per photo. */
    @Query("SELECT contentUri FROM photos WHERE indexGen < :gen ORDER BY indexedAt DESC")
    suspend fun getUrisBelowGen(gen: Int): List<String>

    @Query("SELECT COUNT(*) FROM photos WHERE indexGen >= :gen")
    fun observeCountAtGen(gen: Int): Flow<Int>

    @Query("SELECT MAX(indexGen) FROM photos")
    suspend fun getMaxIndexGen(): Int?

    @Query("DELETE FROM photos WHERE contentUri = :uri")
    suspend fun deletePhoto(uri: String)

    /** v1.0.11 country alias pass / v1.0.16 place alias pass: photos that have a place. */
    @Query("SELECT contentUri, locationTags, latitude, longitude FROM photos WHERE locationTags != ''")
    suspend fun getLocationRows(): List<LocationRow>

    @Query("UPDATE photos SET locationTags = :tags WHERE contentUri = :uri")
    suspend fun updateLocationTags(uri: String, tags: String)

    /** v1.0.17: one-time NFC + punctuation normalization backfill for existing rows (Room FTS triggers update photos_fts). */
    @Query("SELECT contentUri, ocrText, locationTags, landmarkTags, personNames, dateTags, searchText FROM photos")
    suspend fun getTextNormRows(): List<TextNormRow>

    @Query("UPDATE photos SET ocrText = :ocrText, locationTags = :locationTags, landmarkTags = :landmarkTags, personNames = :personNames, dateTags = :dateTags, searchText = :searchText WHERE contentUri = :uri")
    suspend fun updateNormalizedText(uri: String, ocrText: String, locationTags: String, landmarkTags: String, personNames: String, dateTags: String, searchText: String)

    /** v1.0.20: search-only column (FTS-indexed). */
    @Query("UPDATE photos SET searchText = :searchText WHERE contentUri = :uri")
    suspend fun updateSearchText(uri: String, searchText: String)
}

data class LocationRow(val contentUri: String, val locationTags: String, val latitude: Double?, val longitude: Double?)

data class TextNormRow(val contentUri: String, val ocrText: String, val locationTags: String, val landmarkTags: String, val personNames: String = "", val dateTags: String = "", val searchText: String = "")
