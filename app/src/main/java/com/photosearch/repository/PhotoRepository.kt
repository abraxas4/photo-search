package com.photosearch.repository

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import com.photosearch.data.DetectedTag
import com.photosearch.data.PhoneNumber
import com.photosearch.data.PhotoDao
import com.photosearch.data.PhotoEntity
import com.photosearch.location.ExifExtractor
import com.photosearch.location.LandmarkFinder
import com.photosearch.location.OfflineGeocoder
import com.photosearch.ml.ObjectDetector
import com.photosearch.ml.TextRecognizer
import com.photosearch.ml.VisionLandmarkClassifier
import com.photosearch.utils.PhoneNumberExtractor
import kotlinx.coroutines.Dispatchers
import androidx.sqlite.db.SimpleSQLiteQuery
import com.photosearch.location.PlaceAliases
import com.photosearch.utils.AppLogger
import com.photosearch.utils.ImageOrientation
import com.photosearch.utils.SearchQueryBuilder
import com.photosearch.utils.TextNormalizer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.*

class PhotoRepository(
    private val photoDao: PhotoDao,
    private val contentResolver: ContentResolver,
    private val textRecognizer: TextRecognizer,
    private val objectDetector: ObjectDetector,
    private val context: Context
) {
    
    private val exifExtractor by lazy { ExifExtractor(context) }
    private val offlineGeocoder by lazy { OfflineGeocoder.shared(context) }
    private val landmarkFinder by lazy { LandmarkFinder.shared(context) }
    private val faceIndex by lazy { com.photosearch.faces.FaceIndex.get(context) }
    private val visionLandmarkClassifier by lazy { VisionLandmarkClassifier(context).also { it.initialize() } }

    /** Vision landmark tags (photo content only). Never throws. */
    private fun classifyVisionLandmarks(bitmap: Bitmap, lat: Double?, lon: Double?, uri: Uri): List<String> = try {
        visionLandmarkClassifier.classifyLandmarks(bitmap, lat, lon)
    } catch (e: Throwable) {
        com.photosearch.utils.AppLogger.e("PhotoRepository", "Vision landmark failed for $uri", e)
        emptyList()
    }

    /** OR-merge GPS landmark tags and vision landmark tags into one comma-separated string. */
    private fun mergeLandmarkTags(gpsTags: String, visionTags: List<String>): String =
        (gpsTags.split(", ").map { it.trim() } + visionTags)
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(", ")
    
    fun getIndexedCount(): Flow<Int> = photoDao.getIndexedCount()

    fun getRescannedCount(): Flow<Int> = photoDao.getRescannedCount()

    fun observeCountAtGen(gen: Int): Flow<Int> = photoDao.observeCountAtGen(gen)

    suspend fun maxIndexGen(): Int = withContext(Dispatchers.IO) { photoDao.getMaxIndexGen() ?: 0 }
    
    fun searchPhotos(query: String): Flow<List<PhotoEntity>> {
        if (query.isBlank()) return photoDao.getAllPhotos()
        val plan = SearchQueryBuilder.build(query)
        if (plan.ftsQuery == null && !plan.isBusinessCardQuery) {
            AppLogger.i("PhotoRepository", "SEARCH_NO_RESULT: raw='$query' (no searchable tokens)")
            return flowOf(emptyList())
        }
        if (plan.wasExpanded) {
            AppLogger.i(
                "PhotoRepository",
                "SEARCH_QUERY_EXPANDED: raw='$query' -> fts='${plan.ftsQuery}' (businessCard=${plan.isBusinessCardQuery})"
            )
        }
        val baseFlow: Flow<List<PhotoEntity>> = when {
            plan.ftsQuery != null -> photoDao.searchPhotos(plan.ftsQuery)
            else -> photoDao.getBusinessCards()
        }
        return baseFlow.map { ftsRows ->
            val merged = LinkedHashMap<String, PhotoEntity>()
            ftsRows.forEach { merged[it.contentUri] = it }

            if (plan.isBusinessCardQuery) {
                val bcRows = when {
                    plan.businessCardRemainingFts == null -> photoDao.getBusinessCardsOnce()
                    else -> {
                        val ftsBc = try {
                            photoDao.searchBusinessCardsFtsOnce(plan.businessCardRemainingFts)
                        } catch (e: Exception) {
                            AppLogger.w("PhotoRepository", "SEARCH_FTS_FALLBACK: ${e.message}")
                            emptyList()
                        }
                        if (ftsBc.isNotEmpty()) ftsBc
                        else runLikeSearch(plan.businessCardRemainingLikeGroups, businessCardOnly = true)
                    }
                }
                bcRows.forEach { merged.putIfAbsent(it.contentUri, it) }
            }

            if (merged.isEmpty() && plan.likeGroups.isNotEmpty()) {
                val likeRows = runLikeSearch(plan.likeGroups, businessCardOnly = false)
                likeRows.forEach { merged.putIfAbsent(it.contentUri, it) }
            }

            val result = merged.values.sortedByDescending { it.indexedAt }
            if (result.isEmpty()) {
                AppLogger.i("PhotoRepository", "SEARCH_NO_RESULT: raw='$query', fts='${plan.ftsQuery}'")
            }
            result
        }.flowOn(Dispatchers.IO)
    }

    private suspend fun runLikeSearch(groups: List<List<String>>, businessCardOnly: Boolean): List<PhotoEntity> {
        if (groups.isEmpty()) return emptyList()
        val cols = listOf("ocrText", "tags", "locationTags", "dateTags", "landmarkTags", "personNames", "phoneNumbers")
        val whereClauses = ArrayList<String>()
        val args = ArrayList<Any>()
        if (businessCardOnly) whereClauses.add("isBusinessCard = 1")
        for (variants in groups) {
            val orClauses = ArrayList<String>()
            for (v in variants) {
                val escaped = v.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
                val pattern = "%$escaped%"
                for (col in cols) {
                    orClauses.add("$col LIKE ? ESCAPE '\\'")
                    args.add(pattern)
                }
            }
            if (orClauses.isNotEmpty()) {
                whereClauses.add("(" + orClauses.joinToString(" OR ") + ")")
            }
        }
        val sql = "SELECT * FROM photos WHERE " + whereClauses.joinToString(" AND ") + " ORDER BY indexedAt DESC"
        return photoDao.searchRawOnce(SimpleSQLiteQuery(sql, args.toTypedArray()))
    }
    
    fun getBusinessCards(): Flow<List<PhotoEntity>> = photoDao.getBusinessCards()
    
    fun getPhotosWithTags(): Flow<List<PhotoEntity>> = photoDao.getPhotosWithTags()
    
    fun getAllPhotos(): Flow<List<PhotoEntity>> = photoDao.getAllPhotos()
    
    suspend fun isAlreadyIndexed(uri: String, dateModified: Long, size: Long): Boolean {
        return photoDao.getPhotoBySignature(uri, dateModified, size) != null
    }
    
    /**
     * Full re-index of an already indexed photo (Index Now): the whole pipeline again, then indexGen = [gen].
     * Returns false when the photo cannot be decoded any more (it stays in the queue and is retried next run).
     */
    suspend fun reindexFull(uri: String, gen: Int): Boolean {
        val existing = photoDao.getPhotoByUri(uri) ?: return false
        return indexPhoto(MediaImage(Uri.parse(uri), existing.dateModified, existing.size), gen)
    }

    /** Faces of one photo -> names of the recognised (named) people. [bitmap] is already EXIF-upright. */
    private suspend fun indexFaces(uri: Uri, bitmap: Bitmap): String? = try {
        val up = ImageOrientation.upright(bitmap, null)
        try { faceIndex.indexFaces(uri.toString(), up) } finally { if (up !== bitmap) up.recycle() }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Throwable) {
        com.photosearch.utils.AppLogger.e("PhotoRepository", "FACE_ERROR: face indexing failed for $uri (${e.javaClass.simpleName}: ${e.message}); photo keeps its other tags", e)
        null
    }

    suspend fun indexPhoto(mediaImage: MediaImage, gen: Int = com.photosearch.utils.IndexPrefs.targetGen(context)): Boolean = withContext(Dispatchers.IO) {
        var bitmap: Bitmap? = null
        try {
            // Load bitmap with proper downsampling
            bitmap = loadBitmap(mediaImage.uri)
            if (bitmap == null) {
                com.photosearch.utils.AppLogger.w("PhotoRepository", "SKIP: Failed to decode bitmap for ${mediaImage.uri}")
                return@withContext false
            }
            
            // v1.0.16: Correct EXIF orientation BEFORE OCR, YOLO, landmarks, and faces (logs IMAGE_ORIENTATION_FIXED)
            bitmap = ImageOrientation.rotateIfNeeded(contentResolver, mediaImage.uri, bitmap)
            com.photosearch.utils.AppLogger.d("PhotoRepository", "Loaded upright bitmap ${bitmap.width}x${bitmap.height} for ${mediaImage.uri}")
            
            // Run OCR + NFC/punctuation normalization
            val ocrText = try {
                TextNormalizer.normalize(textRecognizer.recognizeText(bitmap))
            } catch (e: Exception) {
                com.photosearch.utils.AppLogger.e("PhotoRepository", "OCR failed for ${mediaImage.uri}, using empty text", e)
                ""
            }
            
            // Extract phone numbers
            val phoneNumbers = try {
                PhoneNumberExtractor.extractPhoneNumbers(ocrText)
            } catch (e: Exception) {
                com.photosearch.utils.AppLogger.e("PhotoRepository", "Phone extraction failed for ${mediaImage.uri}", e)
                emptyList()
            }
            
            val hasEmail = try {
                PhoneNumberExtractor.containsEmail(ocrText)
            } catch (e: Exception) {
                com.photosearch.utils.AppLogger.e("PhotoRepository", "Email check failed for ${mediaImage.uri}", e)
                false
            }
            
            val isBusinessCard = phoneNumbers.isNotEmpty() || hasEmail
            
            // Detect objects
            val tags = try {
                objectDetector.detectObjects(bitmap)
            } catch (e: Exception) {
                com.photosearch.utils.AppLogger.e("PhotoRepository", "Object detection failed for ${mediaImage.uri}", e)
                emptyList()
            }
            
            // Extract EXIF data
            val exifData = try {
                exifExtractor.extractExif(mediaImage.uri)
            } catch (e: Exception) {
                com.photosearch.utils.AppLogger.e("PhotoRepository", "EXIF extraction failed for ${mediaImage.uri}", e)
                null
            }
            
            // Reverse geocode location
            val location = if (exifData?.latitude != null && exifData.longitude != null) {
                try {
                    offlineGeocoder.reverseGeocode(exifData.latitude, exifData.longitude)
                } catch (e: Exception) {
                    com.photosearch.utils.AppLogger.e("PhotoRepository", "Geocoding failed for ${mediaImage.uri}", e)
                    null
                }
            } else {
                null
            }
            
            // Build location tags (bilingual + country aliases + v1.0.16 modern city/district aliases)
            val locationTags = if (location != null) {
                val withCountry = com.photosearch.location.CountryAliases.withAliases(context,
                    "${location.cityEn}/${location.cityKo}, ${location.countryEn}/${location.countryKo}",
                    location.countryCode, exifData?.latitude, exifData?.longitude)
                TextNormalizer.normalize(PlaceAliases.normalizeLocationTags(withCountry, exifData?.latitude, exifData?.longitude, mediaImage.uri.toString()))
            } else {
                ""
            }
            
            // Build date tags
            val dateTags = if (exifData?.dateTaken != null) {
                buildDateTags(exifData.dateTaken)
            } else {
                ""
            }
            
            // Find nearby landmarks (GPS-based)
            val landmarkTags = if (exifData?.latitude != null && exifData.longitude != null) {
                try {
                    val landmarks = landmarkFinder.findNearestLandmarks(exifData.latitude, exifData.longitude)
                    if (landmarks.isNotEmpty()) {
                        landmarks.joinToString(", ") { "${it.name}/${it.nameKo}" }
                    } else {
                        ""
                    }
                } catch (e: Exception) {
                    com.photosearch.utils.AppLogger.e("PhotoRepository", "Landmark search failed for ${mediaImage.uri}", e)
                    ""
                }
            } else {
                ""
            }
            
            // Vision landmark recognition (photo content), OR-merged with GPS landmarks
            val visionTags = classifyVisionLandmarks(bitmap, exifData?.latitude, exifData?.longitude, mediaImage.uri)
            val mergedLandmarkTags = TextNormalizer.normalize(mergeLandmarkTags(landmarkTags, visionTags))

            // Faces (people search). On failure keep the names the photo had before.
            val personNames = indexFaces(mediaImage.uri, bitmap)
                ?: (photoDao.getPhotoByUri(mediaImage.uri.toString())?.personNames ?: "")

            // Create entity
            val entity = PhotoEntity(
                contentUri = mediaImage.uri.toString(),
                dateModified = mediaImage.dateModified,
                size = mediaImage.size,
                ocrText = ocrText,
                phoneNumbers = phoneNumbersToJson(phoneNumbers),
                tags = tagsToJson(tags),
                isBusinessCard = isBusinessCard,
                indexedAt = System.currentTimeMillis(),
                locationTags = locationTags,
                dateTags = dateTags,
                latitude = exifData?.latitude,
                longitude = exifData?.longitude,
                dateTaken = exifData?.dateTaken?.time,
                landmarkTags = mergedLandmarkTags,
                rescanned = 1, // freshly indexed: EXIF + landmarks were just done, nothing to re-scan
                personNames = personNames,
                indexGen = gen
            )
            
            photoDao.insertPhoto(entity)
            
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            com.photosearch.utils.AppLogger.e("PhotoRepository", "SKIP: Exception indexing ${mediaImage.uri}", e)
            false
        } finally {
            bitmap?.recycle()
        }
    }
    
    private fun loadBitmap(uri: Uri, maxDimension: Int = 2048): Bitmap? {
        return try {
            // First decode bounds only to get dimensions
            val boundsOptions = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            
            contentResolver.openInputStream(uri)?.use { inputStream ->
                BitmapFactory.decodeStream(inputStream, null, boundsOptions)
            }
            
            val width = boundsOptions.outWidth
            val height = boundsOptions.outHeight
            
            if (width <= 0 || height <= 0) {
                com.photosearch.utils.AppLogger.w("PhotoRepository", "SKIP: Invalid image dimensions ${width}x${height} for $uri")
                return null
            }
            
            // Calculate inSampleSize to downsample large images
            // Target max dimension of 2048px (reduces 12MP+ images significantly)
            var inSampleSize = 1
            if (width > maxDimension || height > maxDimension) {
                val halfWidth = width / 2
                val halfHeight = height / 2
                while ((halfWidth / inSampleSize) >= maxDimension || (halfHeight / inSampleSize) >= maxDimension) {
                    inSampleSize *= 2
                }
            }
            
            if (inSampleSize > 1) {
                com.photosearch.utils.AppLogger.d("PhotoRepository", "DOWNSAMPLE: ${width}x${height} with inSampleSize=$inSampleSize for $uri")
            }
            
            // Now decode with downsampling
            contentResolver.openInputStream(uri)?.use { inputStream ->
                val options = BitmapFactory.Options().apply {
                    this.inSampleSize = inSampleSize
                    inPreferredConfig = Bitmap.Config.RGB_565  // Use less memory
                }
                BitmapFactory.decodeStream(inputStream, null, options)
            }
        } catch (e: OutOfMemoryError) {
            com.photosearch.utils.AppLogger.e("PhotoRepository", "OOM: Out of memory loading $uri", e)
            null
        } catch (e: Exception) {
            com.photosearch.utils.AppLogger.e("PhotoRepository", "Error loading bitmap for $uri", e)
            null
        }
    }
    
    private fun buildPhoneSearchText(phoneNumbers: List<PhoneNumber>): String {
        return phoneNumbers.joinToString(" ") { "${it.normalized} ${it.formatted}" }
    }
    
    private fun phoneNumbersToJson(phoneNumbers: List<PhoneNumber>): String {
        val jsonArray = JSONArray()
        phoneNumbers.forEach { phone ->
            val jsonObject = JSONObject()
            jsonObject.put("normalized", phone.normalized)
            jsonObject.put("formatted", phone.formatted)
            jsonArray.put(jsonObject)
        }
        return jsonArray.toString()
    }
    
    private fun tagsToJson(tags: List<DetectedTag>): String {
        val jsonArray = JSONArray()
        tags.forEach { tag ->
            val jsonObject = JSONObject()
            jsonObject.put("label", tag.label)
            jsonObject.put("confidence", tag.confidence)
            jsonArray.put(jsonObject)
        }
        return jsonArray.toString()
    }
    
    private fun buildDateTags(date: Date): String {
        val calendar = Calendar.getInstance().apply { time = date }
        val year = calendar.get(Calendar.YEAR)
        val month = calendar.get(Calendar.MONTH)
        
        // Month names in English and Korean
        val monthsEn = arrayOf("January", "February", "March", "April", "May", "June",
            "July", "August", "September", "October", "November", "December")
        val monthsKo = arrayOf("1월", "2월", "3월", "4월", "5월", "6월",
            "7월", "8월", "9월", "10월", "11월", "12월")
        
        val monthEn = monthsEn[month]
        val monthKo = monthsKo[month]
        val monthNum = String.format("%02d", month + 1)
        
        // Format: "2024, March/3월, 2024-03"
        return "$year, $monthEn/$monthKo, $year-$monthNum"
    }
    
    /**
     * Re-index EXIF data only for already-indexed photos (cheap pass, no OCR/YOLO)
     */
    suspend fun reindexExifOnly(uri: Uri): Boolean = withContext(Dispatchers.IO) {
        try {
            // Get existing photo
            val existing = photoDao.getPhotoByUri(uri.toString()) ?: return@withContext false
            
            // Extract EXIF data
            val exifData = try {
                exifExtractor.extractExif(uri)
            } catch (e: Exception) {
                com.photosearch.utils.AppLogger.e("PhotoRepository", "EXIF extraction failed for $uri during re-index", e)
                null
            }
            
            // Reverse geocode location
            val location = if (exifData?.latitude != null && exifData.longitude != null) {
                try {
                    offlineGeocoder.reverseGeocode(exifData.latitude, exifData.longitude)
                } catch (e: Exception) {
                    com.photosearch.utils.AppLogger.e("PhotoRepository", "Geocoding failed for $uri during re-index", e)
                    null
                }
            } else {
                null
            }
            
            // Build location tags (bilingual + country aliases + v1.0.16 modern city/district aliases)
            val locationTags = if (location != null) {
                val withCountry = com.photosearch.location.CountryAliases.withAliases(context,
                    "${location.cityEn}/${location.cityKo}, ${location.countryEn}/${location.countryKo}",
                    location.countryCode, exifData?.latitude, exifData?.longitude)
                TextNormalizer.normalize(PlaceAliases.normalizeLocationTags(withCountry, exifData?.latitude, exifData?.longitude, uri.toString()))
            } else {
                ""
            }
            
            // Build date tags
            val dateTags = if (exifData?.dateTaken != null) {
                buildDateTags(exifData.dateTaken)
            } else {
                ""
            }
            
            // Find nearby landmarks (GPS-based)
            val landmarkTags = if (exifData?.latitude != null && exifData.longitude != null) {
                try {
                    val landmarks = landmarkFinder.findNearestLandmarks(exifData.latitude, exifData.longitude)
                    if (landmarks.isNotEmpty()) {
                        landmarks.joinToString(", ") { "${it.name}/${it.nameKo}" }
                    } else {
                        ""
                    }
                } catch (e: Exception) {
                    com.photosearch.utils.AppLogger.e("PhotoRepository", "Landmark search failed for $uri during re-index", e)
                    ""
                }
            } else {
                ""
            }
            
            // Vision landmarks for photos indexed before vision models existed.
            // Only runs when the photo has no landmark tags yet; otherwise keeps existing tags.
            val visionOrExisting: List<String> = if (existing.landmarkTags.isBlank()) {
                var small: Bitmap? = null
                try {
                    small = loadBitmap(uri, 1024)
                    if (small != null) classifyVisionLandmarks(small, exifData?.latitude, exifData?.longitude, uri) else emptyList()
                } finally {
                    small?.recycle()
                }
            } else {
                existing.landmarkTags.split(", ")
            }
            val mergedLandmarkTags = mergeLandmarkTags(landmarkTags, visionOrExisting)

            // Update only EXIF + landmark fields (no OCR/YOLO)
            val updated = existing.copy(
                locationTags = locationTags,
                dateTags = dateTags,
                latitude = exifData?.latitude,
                longitude = exifData?.longitude,
                dateTaken = exifData?.dateTaken?.time,
                landmarkTags = mergedLandmarkTags,
                // Persisted per photo so a restart resumes after the last finished photo. If EXIF could not
                // be read at all (exception), leave it 0 so the photo is tried again next run.
                rescanned = if (exifData != null) 1 else 0
            )
            
            photoDao.insertPhoto(updated)
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            // Throwable (not only Exception): an OutOfMemoryError here used to end the whole re-scan with no log.
            com.photosearch.utils.AppLogger.e("PhotoRepository", "Failed to re-index EXIF for $uri (${com.photosearch.utils.MemStats.describe()})", e)
            false
        }
    }
    
    fun parsePhoneNumbers(json: String): List<PhoneNumber> {
        return try {
            val jsonArray = JSONArray(json)
            List(jsonArray.length()) { i ->
                val obj = jsonArray.getJSONObject(i)
                PhoneNumber(
                    normalized = obj.getString("normalized"),
                    formatted = obj.getString("formatted")
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }
    
    fun parseTags(json: String): List<DetectedTag> {
        return try {
            val jsonArray = JSONArray(json)
            List(jsonArray.length()) { i ->
                val obj = jsonArray.getJSONObject(i)
                DetectedTag(
                    label = obj.getString("label"),
                    confidence = obj.getDouble("confidence").toFloat()
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }
}
