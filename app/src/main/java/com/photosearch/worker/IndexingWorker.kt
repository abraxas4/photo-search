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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

class IndexingWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {
    
    companion object {
        const val WORK_NAME = "photo_indexing"
        const val NOTIFICATION_CHANNEL_ID = "photo_indexing"
        const val NOTIFICATION_ID = 1001
        private const val BATCH_SIZE = 10
    }
    
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val runAttemptCount = runAttemptCount
        com.photosearch.utils.AppLogger.i("IndexingWorker", "===== INDEXING STARTED (attempt $runAttemptCount, run ID: ${id}) =====")
        
        try {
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
            
            // Get already indexed photos for EXIF re-indexing check
            val indexedPhotos = try {
                // first(): a Room Flow never completes, so collect {} here would hang the worker forever
                database.photoDao().getAllPhotos().first()
            } catch (e: Exception) {
                com.photosearch.utils.AppLogger.e("IndexingWorker", "Error getting indexed photos", e)
                emptyList()
            }
            
            val indexedUris = indexedPhotos.map { it.contentUri }.toSet()
            
            // Filter out already indexed images
            val imagesToIndex = allImages.filter { image ->
                !indexedUris.contains(image.uri.toString())
            }
            
            // Find photos that need EXIF re-indexing (already indexed but no location/date)
            val needsExifReindex = indexedPhotos.filter { photo ->
                photo.locationTags.isEmpty() && photo.dateTags.isEmpty()
            }
            
            com.photosearch.utils.AppLogger.i("IndexingWorker", "Found ${allImages.size} total images, ${imagesToIndex.size} new to index, ${needsExifReindex.size} need EXIF re-index")
            
            // First, do EXIF re-index for existing photos (cheap, no OCR/YOLO)
            if (needsExifReindex.isNotEmpty()) {
                com.photosearch.utils.AppLogger.i("IndexingWorker", "===== EXIF RE-INDEX PASS STARTED (${needsExifReindex.size} photos) =====")
                var exifProcessed = 0
                var exifSuccess = 0
                
                needsExifReindex.forEach { photo ->
                    try {
                        val uri = android.net.Uri.parse(photo.contentUri)
                        val success = repository.reindexExifOnly(uri)
                        if (success) exifSuccess++ else {
                            com.photosearch.utils.AppLogger.w("IndexingWorker", "EXIF_SKIP: Failed to re-index ${photo.contentUri}")
                        }
                    } catch (e: Exception) {
                        com.photosearch.utils.AppLogger.e("IndexingWorker", "EXIF_SKIP: Exception re-indexing ${photo.contentUri}", e)
                    }
                    exifProcessed++
                    
                    // Update notification
                    try {
                        setForeground(createForegroundInfo(exifProcessed, needsExifReindex.size))
                    } catch (e: Exception) {
                        // Foreground update can fail, just log and continue
                    }
                }
                
                com.photosearch.utils.AppLogger.i("IndexingWorker", "===== EXIF RE-INDEX COMPLETED: $exifSuccess successful, ${exifProcessed - exifSuccess} skipped =====")
            }
            
            if (imagesToIndex.isEmpty()) {
                com.photosearch.utils.AppLogger.i("IndexingWorker", "No new images to index")
                return@withContext Result.success()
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
            
            // Cleanup
            try {
                textRecognizer.close()
                objectDetector.close()
            } catch (e: Exception) {
                com.photosearch.utils.AppLogger.e("IndexingWorker", "Error during cleanup", e)
            }
            
            com.photosearch.utils.AppLogger.i("IndexingWorker", "===== INDEXING COMPLETED: $successCount successful, $skipCount skipped, $processedCount total processed =====")
            
            Result.success()
        } catch (e: Exception) {
            com.photosearch.utils.AppLogger.e("IndexingWorker", "FATAL: Uncaught exception during indexing", e)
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
