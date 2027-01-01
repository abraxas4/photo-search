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
    @Suppress("UNUSED_PARAMETER") photoDao: PhotoDao,
    private val contentResolver: ContentResolver,
    private val textRecognizer: TextRecognizer,
    private val objectDetector: ObjectDetector,
    private val context: Context
) {
    
    /**
     * v1.0.19: always the DAO of the CURRENT Room instance. After a restore the old instance is closed,
     * so a DAO captured at construction would fail (or read the old DB).
     */
    private val photoDao: PhotoDao
        get() = com.photosearch.data.PhotoDatabase.getInstance(context).photoDao()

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
    
    private suspend fun getKnownPersonNamesSafe(): Set<String> = try {
        com.photosearch.data.PhotoDatabase.getInstance(context).faceDao().getAllNamedPersonNames().toHashSet()
    } catch (_: Exception) {
        emptySet()
    }

    fun searchPhotos(query: String): Flow<List<PhotoEntity>> {
        if (query.isBlank()) return photoDao.getAllPhotos()
        // Re-runs whenever photos table changes (Room invalidation tracker triggers getIndexedCount()).
        // v1.0.19: while indexing, the photos table changes after every photo; coalesce those triggers BEFORE
        // re-running the search (v1.0.17/18 only coalesced the displayed list, so the search itself still ran
        // per photo). Reuses the existing RESULTS_DEBOUNCE_MS (no new limit).
        return com.photosearch.ui.ResultListDebounce.run {
            photoDao.getIndexedCount().throttleLatest { n ->
                AppLogger.d("PhotoRepository", "SEARCH_RERUN_DEBOUNCED: '$query' $n index updates coalesced into 1 search re-run (RESULTS_DEBOUNCE_MS=${com.photosearch.ui.ResultListDebounce.RESULTS_DEBOUNCE_MS})")
            }
        }.map {
            searchPhotosOnce(query)
        }.flowOn(Dispatchers.IO)
    }

    /**
     * v1.0.17: Per-term (FTS union LIKE), then AND-intersect across terms in Kotlin.
     * Eliminates FTS3/4 parenthesis/AND syntax issues and ensures compound Korean words
     * (e.g. 해운대해수욕장) are never missed when FTS returns partial results.
     */
    suspend fun searchPhotosOnce(
        query: String,
        knownPersonNames: Set<String>? = null
    ): List<PhotoEntity> {
        if (query.isBlank()) return emptyList()
        val personNames = knownPersonNames ?: getKnownPersonNamesSafe()
        val plan = SearchQueryBuilder.build(query, personNames)
        if (plan.termGroups.isEmpty() && !plan.isBusinessCardQuery) {
            AppLogger.i("PhotoRepository", "SEARCH_NO_RESULT: raw='$query' (no searchable tokens)")
            return emptyList()
        }
        if (plan.wasExpanded) {
            AppLogger.i(
                "PhotoRepository",
                "SEARCH_QUERY_EXPANDED: raw='$query' -> fts='${plan.ftsQuery}' (businessCard=${plan.isBusinessCardQuery})"
            )
        }

        val termLogs = ArrayList<String>()
        val fullMatched = intersectTermGroups(plan.termGroups, termLogs)
        val merged = LinkedHashMap<String, PhotoEntity>()
        fullMatched.forEach { merged[it.contentUri] = it }

        if (plan.isBusinessCardQuery) {
            val bcAll = photoDao.getBusinessCardsOnce()
            val bcMatched = if (plan.remainingTermGroups.isEmpty()) {
                bcAll
            } else {
                val remUris = intersectTermGroups(plan.remainingTermGroups, null).map { it.contentUri }.toHashSet()
                bcAll.filter { it.contentUri in remUris }
            }
            bcMatched.forEach { merged.putIfAbsent(it.contentUri, it) }
            termLogs.add("bc=${bcMatched.size}")
        }

        val result = merged.values.sortedByDescending { it.indexedAt }
        AppLogger.i(
            "PhotoRepository",
            "SEARCH_RESULT_SUMMARY: raw='$query' final=${result.size} terms=[${termLogs.joinToString(", ")}]"
        )
        if (result.isEmpty()) {
            AppLogger.i("PhotoRepository", "SEARCH_NO_RESULT: raw='$query', fts='${plan.ftsQuery}'")
        }
        return result
    }

    private suspend fun intersectTermGroups(
        groups: List<SearchQueryBuilder.TermGroup>,
        termLogs: MutableList<String>?
    ): List<PhotoEntity> {
        if (groups.isEmpty()) return emptyList()
        var intersection: LinkedHashMap<String, PhotoEntity>? = null
        for (tg in groups) {
            val ftsRows = if (tg.ftsQuery != null) {
                try {
                    photoDao.searchPhotosFtsOnce(tg.ftsQuery)
                } catch (e: Exception) {
                    AppLogger.w("PhotoRepository", "SEARCH_FTS_FALLBACK: term='${tg.rawTerm}' fts='${tg.ftsQuery}' err=${e.message}")
                    emptyList()
                }
            } else {
                emptyList()
            }
            val likeRows = if (tg.likeTerms.isNotEmpty() || tg.tagLabels.isNotEmpty()) {
                runLikeSingleGroup(tg.likeTerms, tg.tagLabels)
            } else {
                emptyList()
            }
            val unionMap = LinkedHashMap<String, PhotoEntity>()
            ftsRows.forEach { unionMap[it.contentUri] = it }
            likeRows.forEach { unionMap.putIfAbsent(it.contentUri, it) }
            // v1.0.21: month terms - drop candidates whose text does not contain the month as a whole number
            // (e.g. "1월에" must not match "11월"; "3월" matches "2024년3월15일" and "03월").
            val mp = tg.monthPattern
            if (mp != null) {
                val before = unionMap.size
                val kept = unionMap.values.filter { p ->
                    mp.containsMatchIn(p.ocrText) || mp.containsMatchIn(p.locationTags) || mp.containsMatchIn(p.dateTags) ||
                        mp.containsMatchIn(p.landmarkTags) || mp.containsMatchIn(p.personNames) || mp.containsMatchIn(p.phoneNumbers) ||
                        mp.containsMatchIn(p.searchText)
                }
                if (kept.size != before) {
                    if (tg.literalDigitBoundary) {
                        AppLogger.i("PhotoRepository", "SEARCH_MONTH_BOUNDARY_FILTER: term='${tg.rawTerm}' dropped ${before - kept.size} of $before candidates (no occurrence of the typed token that is not preceded by a digit)")
                    } else {
                        AppLogger.i("PhotoRepository", "SEARCH_MONTH_FILTER: term='${tg.rawTerm}' pattern=/${mp.pattern}/ dropped ${before - kept.size} of $before candidates (other month numbers)")
                    }
                    unionMap.clear()
                    kept.forEach { unionMap[it.contentUri] = it }
                }
            }
            termLogs?.add("'${tg.rawTerm}'(fts=${ftsRows.size},like=${likeRows.size},union=${unionMap.size})")

            if (intersection == null) {
                intersection = unionMap
            } else {
                intersection.keys.retainAll(unionMap.keys)
            }
            if (intersection.isEmpty()) break
        }
        return intersection?.values?.toList() ?: emptyList()
    }

    private suspend fun runLikeSingleGroup(variants: List<String>, tagLabels: List<String> = emptyList()): List<PhotoEntity> {
        if (variants.isEmpty() && tagLabels.isEmpty()) return emptyList()
        // v1.0.18: Exclude raw JSON `tags` column from general LIKE (never match JSON keys like "label"/"confidence");
        // YOLO tag matches use exact `tagLabels` (`%"label":"<x>"%`) below.
        // v1.0.20: searchText holds the Latin<->Hangul split forms; the display columns keep the original text.
        val cols = listOf("ocrText", "locationTags", "dateTags", "landmarkTags", "personNames", "phoneNumbers", "searchText")
        val orClauses = ArrayList<String>()
        val args = ArrayList<Any>()
        for (v in variants) {
            val escaped = v.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
            val pattern = "%$escaped%"
            for (col in cols) {
                orClauses.add("$col LIKE ? ESCAPE '\\'")
                args.add(pattern)
            }
        }
        for (label in tagLabels) {
            val escaped = label.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
            orClauses.add("tags LIKE ? ESCAPE '\\'")
            args.add("%\"label\":\"$escaped\"%")
        }
        if (orClauses.isEmpty()) return emptyList()
        val sql = "SELECT * FROM photos WHERE (" + orClauses.joinToString(" OR ") + ") ORDER BY indexedAt DESC"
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
                indexGen = gen,
                searchText = TextNormalizer.buildSearchText(ocrText, locationTags, mergedLandmarkTags, personNames, dateTags)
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
        // v1.0.20: also "<year>년" so a Korean year query finds photos by shooting date.
        return "$year, $monthEn/$monthKo, $year-$monthNum, ${year}년"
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
            ).let { u ->
                u.copy(searchText = TextNormalizer.buildSearchText(u.ocrText, u.locationTags, u.landmarkTags, u.personNames, u.dateTags))
            }
            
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
