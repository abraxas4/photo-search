package com.photosearch.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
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
    
    @Query("""
        SELECT p.* FROM photos p
        JOIN photos_fts fts ON p.rowid = fts.rowid
        WHERE photos_fts MATCH :query
        ORDER BY p.indexedAt DESC
    """)
    fun searchPhotos(query: String): Flow<List<PhotoEntity>>
    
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
    
    @Query("DELETE FROM photos WHERE contentUri = :uri")
    suspend fun deletePhoto(uri: String)
}
