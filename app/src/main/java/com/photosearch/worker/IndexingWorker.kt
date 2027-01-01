package com.photosearch.worker

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.photosearch.R
import com.photosearch.data.PhotoDatabase
import com.photosearch.ml.ObjectDetector
import com.photosearch.ml.TextRecognizer
import com.photosearch.repository.MediaStoreReader
import com.photosearch.repository.PhotoRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

class IndexingWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {
    
    companion object {
        const val WORK_NAME = "photo_indexing"
        /** v1.0.20: number of doWork executions currently running in this process. */
        val activeRuns = java.util.concurrent.atomic.AtomicInteger(0)
        const val NOTIFICATION_CHANNEL_ID = "photo_indexing"
        const val NOTIFICATION_ID = 1001
        private const val BATCH_SIZE = 10
        private const val RESCAN_LOG_EVERY = 25
    }
    
    override suspend fun doWork(): Result {
        // v1.0.20: count real executions so a restore can wait until the worker code has actually finished
        // (WorkManager may report CANCELLED while the coroutine is still running).
        activeRuns.incrementAndGet()
        try {
            return doWorkInternal()
        } finally {
            activeRuns.decrementAndGet()
        }
    }

    private suspend fun doWorkInternal(): Result = withContext(Dispatchers.IO) {
        try { com.photosearch.utils.UpdateGuard.awaitReady() } catch (e: Exception) { com.photosearch.utils.AppLogger.w("IndexingWorker", "UPDATE_CHECK wait failed: ${e.message}") }
        val runAttemptCount = runAttemptCount
        com.photosearch.utils.AppLogger.i("IndexingWorker", "===== INDEXING STARTED (attempt $runAttemptCount, run ID: ${id}) =====")
        
        try {
            try { com.photosearch.location.CountryAliases.applyToExisting(applicationContext) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { com.photosearch.utils.AppLogger.e("IndexingWorker", "COUNTRY_ALIAS_ERROR: ${e.javaClass.simpleName}: ${e.message}", e) }
            try { com.photosearch.location.PlaceAliases.applyToExisting(applicationContext) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { com.photosearch.utils.AppLogger.e("IndexingWorker", "PLACE_ALIAS_ERROR: ${e.javaClass.simpleName}: ${e.message}", e) }
            try { com.photosearch.utils.TextNormalizer.applyToExisting(applicationContext) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { com.photosearch.utils.AppLogger.e("IndexingWorker", "TEXT_NORM_ERROR: ${e.javaClass.simpleName}: ${e.message}", e) }
            // Check battery before starting
            val batteryStatus = com.photosearch.utils.BatteryUtils.getBatteryStatus(applicationContext)
            com.photosearch.utils.AppLogger.i("IndexingWorker", "Battery: ${batteryStatus.batteryPercent}%, charging: ${batteryStatus.isCharging}")
            
            if (!com.photosearch.utils.BatteryUtils.shouldIndexBasedOnBattery(applicationContext)) {
                com.photosearch.utils.AppLogger.i("IndexingWorker", "PAUSE_REASON: Battery too low (${batteryStatus.batteryPercent}%), will retry later")
                return@withContext Result.retry()
            }
            
            com.photosearch.utils.AppLogger.i("IndexingWorker", "START_REASON: Battery sufficient, starting indexing")
            
            // Create notification channel
            createNotificationChannel()
            
            // Set foreground - wrap in try-catch as this can fail
            try {
                setForeground(createForegroundInfo(0, 0))
                com.photosearch.utils.AppLogger.d("IndexingWorker", "Foreground service started")
            } catch (e: Exception) {
                com.photosearch.utils.AppLogger.e("IndexingWorker", "Failed to set foreground, continuing anyway", e)
            }
            
            // Initialize components with error handling
            val database = try {
                val db = PhotoDatabase.getInstance(applicationContext)
                com.photosearch.utils.AppLogger.d("IndexingWorker", "Database initialized")
                db
            } catch (e: Exception) {
                com.photosearch.utils.AppLogger.e("IndexingWorker", "FATAL: Failed to initialize database", e)
                return@withContext Result.failure()
            }
            
            val textRecognizer = TextRecognizer()
            com.photosearch.utils.AppLogger.d("IndexingWorker", "TextRecognizer created")
            
            val objectDetector = ObjectDetector(applicationContext)
            
            val detectorInitialized = try {
                val success = objectDetector.initialize()
                if (success) {
                    com.photosearch.utils.AppLogger.i("IndexingWorker", "YOLO detector initialized successfully")
                } else {
                    com.photosearch.utils.AppLogger.w("IndexingWorker", "YOLO detector initialization returned false")
                }
                success
            } catch (e: Exception) {
                com.photosearch.utils.AppLogger.e("IndexingWorker", "Failed to initialize object detector, tagging disabled", e)
                false
            }
            
            if (!detectorInitialized) {
                com.photosearch.utils.AppLogger.w("IndexingWorker", "LIMIT: Object tagging disabled due to detector initialization failure")
            }
            
            val repository = PhotoRepository(
                photoDao = database.photoDao(),
                contentResolver = applicationContext.contentResolver,
                textRecognizer = textRecognizer,
                objectDetector = objectDetector,
                context = applicationContext
            )
            
            val mediaReader = MediaStoreReader(applicationContext.contentResolver)
            
            // Get all images from MediaStore
            val allImages = try {
                val images = mediaReader.getAllImages()
                com.photosearch.utils.AppLogger.i("IndexingWorker", "Found ${images.size} total images in MediaStore")
                images
            } catch (e: Exception) {
                com.photosearch.utils.AppLogger.e("IndexingWorker", "FATAL: Failed to read MediaStore", e)
                return@withContext Result.failure()
            }
            
            // Only the URIs / the re-scan queue are loaded (not every full row with its OCR text).
            val dao = database.photoDao()
            val tQuery = System.currentTimeMillis()
            val indexedUris: Set<String> = try {
                dao.getAllUris().toHashSet()
            } catch (e: Exception) {
                com.photosearch.utils.AppLogger.e("IndexingWorker", "Error getting indexed photos", e)
                emptySet()
            }
            // Full re-index queue (Index Now): photos below the target generation, newest first. Persisted per photo.
            val targetGen = com.photosearch.utils.IndexPrefs.targetGen(applicationContext)
            val needsFull: List<String> = try {
                if (targetGen > 0) dao.getUrisBelowGen(targetGen) else emptyList()
            } catch (e: Exception) {
                com.photosearch.utils.AppLogger.e("IndexingWorker", "Error getting full re-index queue", e)
                emptyList()
            }
            com.photosearch.utils.AppLogger.i("IndexingWorker", "LIMITS: ${com.photosearch.utils.Limits.describe()}")
            // Persisted queue: rescanned=0 photos, newest first. A restart simply continues with what is left.
            // Skipped while a full re-index is pending: the full pass redoes EXIF/landmarks for those photos anyway.
            val needsRescan: List<String> = try {
                if (needsFull.isNotEmpty()) {
                    com.photosearch.utils.AppLogger.i("IndexingWorker", "RESCAN_SKIPPED: full re-index pending (${needsFull.size} photos, target gen $targetGen) covers EXIF/landmarks")
                    emptyList()
                } else dao.getUrisNeedingRescan()
            } catch (e: Exception) {
                com.photosearch.utils.AppLogger.e("IndexingWorker", "Error getting re-scan queue", e)
                emptyList()
            }
            com.photosearch.utils.AppLogger.i("IndexingWorker", "Loaded ${indexedUris.size} indexed URIs and ${needsRescan.size} re-scan candidates in ${System.currentTimeMillis() - tQuery} ms (${com.photosearch.utils.MemStats.describe()})")
            
            // Filter out already indexed images
            val imagesToIndex = allImages.filter { image ->
                !indexedUris.contains(image.uri.toString())
            }
            
            com.photosearch.utils.AppLogger.i("IndexingWorker", "Found ${allImages.size} total images, ${imagesToIndex.size} new to index, ${needsRescan.size} need location/landmark re-scan")
            
            // First, re-scan EXIF place/date + landmarks for existing photos (cheap, no OCR/YOLO)
            if (needsRescan.isNotEmpty()) {
                val total = needsRescan.size
                com.photosearch.utils.AppLogger.i("IndexingWorker", "===== RESCAN PASS STARTED ($total photos, ${com.photosearch.utils.MemStats.describe()}) =====")
                var processed = 0
                var ok = 0
                var skipped = 0
                var reason = "COMPLETED"
                val tPass = System.currentTimeMillis()
                try {
                    for (uriString in needsRescan) {
                        if (isStopped) {
                            reason = "STOPPED_BY_SYSTEM (isStopped=true)"
                            break
                        }
                        currentCoroutineContext().ensureActive()
                        try {
                            if (repository.reindexExifOnly(android.net.Uri.parse(uriString))) ok++ else {
                                skipped++
                                com.photosearch.utils.AppLogger.w("IndexingWorker", "EXIF_SKIP: Failed to re-index $uriString")
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            skipped++
                            com.photosearch.utils.AppLogger.e("IndexingWorker", "EXIF_SKIP: ${e.javaClass.simpleName} re-indexing $uriString (${com.photosearch.utils.MemStats.describe()})", e)
                        }
                        processed++
                        
                        if (processed % RESCAN_LOG_EVERY == 0) {
                            val sec = (System.currentTimeMillis() - tPass) / 1000.0
                            com.photosearch.utils.AppLogger.i("IndexingWorker", "RESCAN_PROGRESS: $processed / $total (ok=$ok, skipped=$skipped, ${String.format("%.1f", processed / maxOf(sec, 0.001))} photos/s, ${com.photosearch.utils.MemStats.describe()})")
                        }
                        
                        // Update notification
                        try {
                            setForeground(createForegroundInfo(processed, total))
                        } catch (e: Exception) {
                            // Foreground update can fail, just log and continue
                        }
                    }
                } catch (e: CancellationException) {
                    reason = "CANCELLED (${e.message})"
                    throw e
                } catch (e: Throwable) {
                    reason = "ERROR ${e.javaClass.name}: ${e.message}"
                    throw e
                } finally {
                    com.photosearch.utils.AppLogger.i("IndexingWorker", "===== RESCAN PASS ENDED: reason=$reason, $processed / $total processed (ok=$ok, skipped=$skipped) in ${(System.currentTimeMillis() - tPass) / 1000}s, ${com.photosearch.utils.MemStats.describe()} =====")
                }
                if (reason != "COMPLETED") return@withContext Result.failure()
            }
            
            if (imagesToIndex.isEmpty()) {
                com.photosearch.utils.AppLogger.i("IndexingWorker", "No new images to index")
            }
            
            var processedCount = 0
            var successCount = 0
            var skipCount = 0
            
            // Process new photos in batches
            imagesToIndex.chunked(BATCH_SIZE).forEachIndexed { batchIndex, batch ->
                if (isStopped) {
                    com.photosearch.utils.AppLogger.i("IndexingWorker", "STOP_REASON: Worker stopped by system (isStopped=true)")
                    return@withContext Result.failure()
                }
                
                // Check battery between batches
                val batteryNow = com.photosearch.utils.BatteryUtils.getBatteryStatus(applicationContext)
                if (!com.photosearch.utils.BatteryUtils.shouldIndexBasedOnBattery(applicationContext)) {
                    com.photosearch.utils.AppLogger.i("IndexingWorker", "PAUSE_REASON: Battery dropped to ${batteryNow.batteryPercent}% during batch $batchIndex")
                    return@withContext Result.retry()
                }
                
                batch.forEach { image ->
                    try {
                        val success = repository.indexPhoto(image)
                        if (success) {
                            successCount++
                        } else {
                            skipCount++
                            com.photosearch.utils.AppLogger.w("IndexingWorker", "SKIP: Failed to index ${image.uri}")
                        }
                    } catch (e: Exception) {
                        skipCount++
                        com.photosearch.utils.AppLogger.e("IndexingWorker", "SKIP: Exception indexing ${image.uri}", e)
                    }
                    processedCount++
                    
                    // Update notification
                    try {
                        setForeground(createForegroundInfo(processedCount, imagesToIndex.size))
                    } catch (e: Exception) {
                        // Foreground update can fail, just log and continue
                    }
                }
            }
            
            // v1.0.19: after an app update an unfinished full re-index waits for the user's decision (notice).
            val fullHeld = needsFull.isNotEmpty() && com.photosearch.utils.UpdateGuard.isFullReindexHeld(applicationContext)
            if (fullHeld) {
                com.photosearch.utils.AppLogger.w("IndexingWorker", "FULL_REINDEX_HELD_AFTER_UPDATE: ${needsFull.size} photos of gen $targetGen not resumed; waiting for the user's decision in the update notice")
            }
            // Full re-index pass (Index Now): OCR, YOLO, EXIF place/date, GPS + vision landmarks, faces.
            if (needsFull.isNotEmpty() && !fullHeld) {
                val total = needsFull.size
                com.photosearch.utils.AppLogger.i("IndexingWorker", "===== FULL RE-INDEX PASS STARTED (gen $targetGen, $total photos, ${com.photosearch.utils.MemStats.describe()}) =====")
                var processed = 0
                var ok = 0
                var skipped = 0
                var reason = "COMPLETED"
                val tPass = System.currentTimeMillis()
                try {
                    loop@ for ((batchIndex, batch) in needsFull.chunked(BATCH_SIZE).withIndex()) {
                        if (isStopped) { reason = "STOPPED_BY_SYSTEM (isStopped=true)"; break@loop }
                        // Same battery rule as new photos (>= 50% or charging), checked between batches
                        val batteryNow = com.photosearch.utils.BatteryUtils.getBatteryStatus(applicationContext)
                        if (!com.photosearch.utils.BatteryUtils.shouldIndexBasedOnBattery(applicationContext)) {
                            reason = "PAUSE_REASON: battery ${batteryNow.batteryPercent}% (not charging) at batch $batchIndex"
                            break@loop
                        }
                        for (uriString in batch) {
                            if (isStopped) { reason = "STOPPED_BY_SYSTEM (isStopped=true)"; break@loop }
                            currentCoroutineContext().ensureActive()
                            try {
                                if (repository.reindexFull(uriString, targetGen)) ok++ else {
                                    skipped++
                                    com.photosearch.utils.AppLogger.w("IndexingWorker", "FULL_REINDEX_SKIP: could not re-index $uriString (kept old tags, retried next run)")
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                skipped++
                                com.photosearch.utils.AppLogger.e("IndexingWorker", "FULL_REINDEX_SKIP: ${e.javaClass.simpleName} for $uriString (${com.photosearch.utils.MemStats.describe()})", e)
                            }
                            processed++
                            if (processed % RESCAN_LOG_EVERY == 0) {
                                val sec = (System.currentTimeMillis() - tPass) / 1000.0
                                com.photosearch.utils.AppLogger.i("IndexingWorker", "FULL_REINDEX_PROGRESS: $processed / $total (ok=$ok, skipped=$skipped, ${String.format("%.2f", processed / maxOf(sec, 0.001))} photos/s, ${com.photosearch.utils.MemStats.describe()})")
                            }
                            try { setForeground(createForegroundInfo(processed, total)) } catch (e: Exception) { }
                        }
                    }
                } catch (e: CancellationException) {
                    reason = "CANCELLED (${e.message})"
                    throw e
                } catch (e: Throwable) {
                    reason = "ERROR ${e.javaClass.name}: ${e.message}"
                    throw e
                } finally {
                    com.photosearch.utils.AppLogger.i("IndexingWorker", "===== FULL RE-INDEX PASS ENDED: reason=$reason, $processed / $total processed (ok=$ok, skipped=$skipped) in ${(System.currentTimeMillis() - tPass) / 1000}s, ${com.photosearch.utils.MemStats.describe()} =====")
                }
                if (reason.startsWith("PAUSE_REASON")) return@withContext Result.retry()
                if (reason != "COMPLETED") return@withContext Result.failure()
            }

            // v1.0.18: Rotated-only re-index pass (re-analyzes ONLY photos with non-zero EXIF rotation/flip).
            if (com.photosearch.utils.IndexPrefs.isRotatedReindexPending(applicationContext)) {
                val allIndexedUris = try { dao.getAllUris() } catch (_: Exception) { emptyList() }
                val rotatedUris = allIndexedUris.filter { uriStr ->
                    com.photosearch.utils.ImageOrientation.hasExifRotation(applicationContext.contentResolver, android.net.Uri.parse(uriStr))
                }
                val total = rotatedUris.size
                com.photosearch.utils.AppLogger.i("IndexingWorker", "ROTATED_REINDEX_STARTED: $total rotated photos out of ${allIndexedUris.size} indexed (${com.photosearch.utils.MemStats.describe()})")
                var processed = 0
                var ok = 0
                var skipped = 0
                var reason = "COMPLETED"
                val tPass = System.currentTimeMillis()
                try {
                    loop@ for ((batchIndex, batch) in rotatedUris.chunked(BATCH_SIZE).withIndex()) {
                        if (isStopped) { reason = "STOPPED_BY_SYSTEM (isStopped=true)"; break@loop }
                        val batteryNow = com.photosearch.utils.BatteryUtils.getBatteryStatus(applicationContext)
                        if (!com.photosearch.utils.BatteryUtils.shouldIndexBasedOnBattery(applicationContext)) {
                            reason = "PAUSE_REASON: battery ${batteryNow.batteryPercent}% (not charging) at rotated batch $batchIndex"
                            break@loop
                        }
                        for (uriString in batch) {
                            if (isStopped) { reason = "STOPPED_BY_SYSTEM (isStopped=true)"; break@loop }
                            currentCoroutineContext().ensureActive()
                            try {
                                if (repository.reindexFull(uriString, targetGen)) ok++ else {
                                    skipped++
                                    com.photosearch.utils.AppLogger.w("IndexingWorker", "ROTATED_REINDEX_SKIP: could not re-index $uriString")
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                skipped++
                                com.photosearch.utils.AppLogger.e("IndexingWorker", "ROTATED_REINDEX_SKIP: ${e.javaClass.simpleName} for $uriString", e)
                            }
                            processed++
                            if (processed % RESCAN_LOG_EVERY == 0) {
                                com.photosearch.utils.AppLogger.i("IndexingWorker", "ROTATED_REINDEX_PROGRESS: $processed / $total (ok=$ok, skipped=$skipped)")
                            }
                            try { setForeground(createForegroundInfo(processed, total)) } catch (_: Exception) { }
                        }
                    }
                } catch (e: CancellationException) {
                    reason = "CANCELLED (${e.message})"
                    throw e
                } catch (e: Throwable) {
                    reason = "ERROR ${e.javaClass.name}: ${e.message}"
                    throw e
                } finally {
                    if (reason == "COMPLETED") {
                        com.photosearch.utils.IndexPrefs.clearRotatedReindex(applicationContext)
                    }
                    com.photosearch.utils.AppLogger.i("IndexingWorker", "ROTATED_REINDEX_ENDED: reason=$reason, $processed / $total (ok=$ok, skipped=$skipped) in ${(System.currentTimeMillis() - tPass) / 1000}s")
                }
                if (reason.startsWith("PAUSE_REASON")) return@withContext Result.retry()
                if (reason != "COMPLETED") return@withContext Result.failure()
            }

            // Cleanup
            try {
                textRecognizer.close()
                objectDetector.close()
            } catch (e: Exception) {
                com.photosearch.utils.AppLogger.e("IndexingWorker", "Error during cleanup", e)
            }
            
            com.photosearch.utils.AppLogger.i("IndexingWorker", "===== INDEXING COMPLETED: $successCount successful, $skipCount skipped, $processedCount total processed =====")
            
            Result.success()
        } catch (e: CancellationException) {
            com.photosearch.utils.AppLogger.i("IndexingWorker", "STOP_REASON: worker cancelled (${e.message}) (${com.photosearch.utils.MemStats.describe()})")
            throw e
        } catch (e: Throwable) {
            // Throwable: an OutOfMemoryError used to fail the worker without a single log line.
            com.photosearch.utils.AppLogger.e("IndexingWorker", "STOP_REASON: FATAL ${e.javaClass.name} during indexing (${com.photosearch.utils.MemStats.describe()})", e)
            Result.failure()
        }
    }
    
    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                applicationContext.getString(R.string.indexing_notification_channel),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = applicationContext.getString(R.string.indexing_notification_channel_desc)
            }
            
            val notificationManager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.createNotificationChannel(channel)
        }
    }
    
    private fun createForegroundInfo(progress: Int, total: Int): ForegroundInfo {
        val notification = NotificationCompat.Builder(applicationContext, NOTIFICATION_CHANNEL_ID)
            .setContentTitle(applicationContext.getString(R.string.indexing_notification_title))
            .setContentText(
                if (total > 0) {
                    applicationContext.getString(R.string.indexing_notification_progress, progress, total)
                } else {
                    applicationContext.getString(R.string.indexing)
                }
            )
            .setSmallIcon(android.R.drawable.ic_menu_gallery)
            .setProgress(total, progress, total == 0)
            .setOngoing(true)
            .build()
        
        // Android 14+ requires foreground service type
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ForegroundInfo(
                NOTIFICATION_ID,
                notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }
}
