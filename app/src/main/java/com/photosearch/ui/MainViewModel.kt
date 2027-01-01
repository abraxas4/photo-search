package com.photosearch.ui

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.Dispatchers
import com.photosearch.data.PhotoDatabase
import com.photosearch.data.PhotoEntity
import com.photosearch.ml.ObjectDetector
import com.photosearch.ml.TextRecognizer
import com.photosearch.repository.MediaStoreReader
import com.photosearch.repository.PhotoRepository
import com.photosearch.worker.IndexingWorker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

enum class FilterType {
    ALL, BUSINESS_CARDS, TAGS
}

data class MainUiState(
    val searchQuery: String = "",
    val filterType: FilterType = FilterType.ALL,
    val photos: List<PhotoEntity> = emptyList(),
    val indexedCount: Int = 0,
    val rescannedCount: Int = 0,
    val totalPhotos: Int = 0,
    val isIndexing: Boolean = false,
    val indexingStatus: String = "",
    val hasStoragePermission: Boolean = false,
    val hasFullAccess: Boolean = false,
    val detail: DetailSession<PhotoEntity>? = null,
    val fullTargetGen: Int = 0,
    val fullDoneCount: Int = 0,
    val mlInitialized: Boolean = false,
    val mlInitError: String? = null
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    
    private val _uiState = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()
    
    @Volatile private var repository: PhotoRepository? = null
    /** v1.0.21: a loadPhotos() requested before the repository was ready (permission check can finish first). */
    @Volatile private var loadPendingBeforeRepo = false
    private val repoLock = Any()
    private val workManager = WorkManager.getInstance(application)
    
    init {
        // v1.0.20: opening the DB (migration + pre-migration backup) must not run on the main thread.
        viewModelScope.launch(Dispatchers.IO) { initRepository(getApplication()) }
    }

    private fun initRepository(application: Application) {
        repository = try {
            val database = PhotoDatabase.getInstance(application)
            val textRecognizer = TextRecognizer()
            val objectDetector = ObjectDetector(application)
            
            // Initialize object detector - may fail on some devices
            val detectorInitialized = try {
                objectDetector.initialize()
            } catch (e: Throwable) {
                // v1.0.21: also Errors (e.g. native library missing) - otherwise init aborted before the repository
                // was published and the photo list never loaded.
                android.util.Log.w("MainViewModel", "Failed to initialize object detector", e)
                com.photosearch.utils.AppLogger.w("MainViewModel", "OBJECT_DETECTOR_INIT_FAILED: ${e.javaClass.simpleName}: ${e.message}; tagging disabled, photo list still loads")
                false
            }
            
            if (!detectorInitialized) {
                android.util.Log.w("MainViewModel", "Object detector not available, tagging will be disabled")
            }
            
            val repo =             PhotoRepository(
                photoDao = database.photoDao(),
                contentResolver = application.contentResolver,
                textRecognizer = textRecognizer,
                objectDetector = objectDetector,
                context = application
            )
            
            _uiState.update { it.copy(mlInitialized = true) }

            // v1.0.11: country aliases (uk, gbr, 영국, ...) for already indexed photos, once, without re-indexing
            viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                try { com.photosearch.location.CountryAliases.applyToExisting(application, database) }
                catch (e: Exception) { com.photosearch.utils.AppLogger.e("MainViewModel", "COUNTRY_ALIAS_ERROR: ${e.javaClass.simpleName}: ${e.message}", e) }
            }
            
            // Observe indexed count (v1.0.19: re-subscribed after a DB restore via dbEpoch)
            viewModelScope.launch {
                try {
                    PhotoDatabase.dbEpoch.collectLatest { epoch ->
                    try {
                    if (epoch > 0) com.photosearch.utils.AppLogger.i("MainViewModel", "DB_REOPENED_AFTER_RESTORE: main screen re-subscribes indexed count (epoch=$epoch)")
                    repo.getIndexedCount().collectLatest { count ->
                        _uiState.update { it.copy(indexedCount = count) }
                    }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        com.photosearch.utils.AppLogger.w("MainViewModel", "DB_OBSERVE_RETRY_ON_NEXT_EPOCH: indexed count (epoch=$epoch): ${e.javaClass.simpleName}: ${e.message}")
                    }
                    }
                } catch (e: Exception) {
                    com.photosearch.utils.AppLogger.e("MainViewModel", "DB_ERROR: observing indexed count failed: ${e.javaClass.simpleName}: ${e.message}", e)
                }
            }
            
            // Observe location/landmark re-scan progress (photos with rescanned = 1)
            viewModelScope.launch {
                try {
                    PhotoDatabase.dbEpoch.collectLatest { ep ->
                    try {
                    repo.getRescannedCount().collectLatest { count ->
                        _uiState.update { it.copy(rescannedCount = count) }
                    }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        com.photosearch.utils.AppLogger.w("MainViewModel", "DB_OBSERVE_RETRY_ON_NEXT_EPOCH: re-scan count (epoch=$ep): ${e.javaClass.simpleName}: ${e.message}")
                    }
                    }
                } catch (e: Exception) {
                    com.photosearch.utils.AppLogger.e("MainViewModel", "DB_ERROR: observing re-scan count failed: ${e.javaClass.simpleName}: ${e.message}", e)
                }
            }
            
            // Full re-index progress: photos at the requested generation / indexed photos
            viewModelScope.launch {
                try {
                    com.photosearch.utils.IndexPrefs.targetFlow(application).collectLatest { gen ->
                        _uiState.update { it.copy(fullTargetGen = gen) }
                        if (gen > 0) PhotoDatabase.dbEpoch.collectLatest { ep ->
                            // v1.0.22: a failure (e.g. DB busy during a restore) ends only this epoch's collection;
                            // the next dbEpoch re-subscribes instead of killing the progress observer until restart.
                            try {
                                repo.observeCountAtGen(gen).collectLatest { done ->
                                    _uiState.update { it.copy(fullDoneCount = done) }
                                }
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                com.photosearch.utils.AppLogger.w("MainViewModel", "DB_OBSERVE_RETRY_ON_NEXT_EPOCH: full re-index progress gen $gen (epoch=$ep): ${e.javaClass.simpleName}: ${e.message}")
                            }
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    com.photosearch.utils.AppLogger.e("MainViewModel", "DB_ERROR: observing full re-index progress failed: ${e.message}", e)
                }
            }

            // Observe work status
            observeWorkStatus()
            
            // Initial load
            loadPhotos()
            // v1.0.19: after a restore, reload the result list from the new DB instance.
            viewModelScope.launch {
                PhotoDatabase.dbEpoch.collect { epoch ->
                    if (epoch > 0) {
                        com.photosearch.utils.AppLogger.i("MainViewModel", "DB_REOPENED_AFTER_RESTORE: main screen reloads photos from the new DB (epoch=$epoch)")
                        loadPhotos()
                    }
                }
            }
            
            // v1.0.21: publish the repository only after it is fully wired, then load the list.
            // Before, loadPhotos() inside init ran while repository was still null and returned without loading.
            val pending: Boolean
            synchronized(repoLock) {
                repository = repo
                pending = loadPendingBeforeRepo
                loadPendingBeforeRepo = false
            }
            com.photosearch.utils.AppLogger.i("MainViewModel", "MAIN_LIST_INITIAL_LOAD: repository ready; loading photo list (load requested before init finished=$pending)")
            loadPhotos()
            repo
        } catch (e: Exception) {
            android.util.Log.e("MainViewModel", "Failed to initialize ViewModel", e)
            _uiState.update { it.copy(
                mlInitError = "Initialization failed: ${e.message}"
            ) }
            null
        }
    }
    
    fun updateSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
        loadPhotos()
    }
    
    fun updateFilterType(filterType: FilterType) {
        _uiState.update { it.copy(filterType = filterType) }
        loadPhotos()
    }
    
    fun setStoragePermissionGranted(granted: Boolean, hasFullAccess: Boolean = true) {
        _uiState.update { it.copy(
            hasStoragePermission = granted,
            hasFullAccess = hasFullAccess
        ) }
        if (granted) {
            loadPhotos()
            updateTotalPhotos()
            
            // Auto-start indexing if battery allows
            if (com.photosearch.utils.BatteryUtils.shouldIndexBasedOnBattery(getApplication())) {
                startIndexing()
            } else {
                _uiState.update { it.copy(
                    indexingStatus = "Waiting: battery below 50% and not charging"
                ) }
            }
        }
    }
    
    fun startIndexing() = enqueue(ExistingWorkPolicy.KEEP)

    private fun enqueue(policy: ExistingWorkPolicy) {
        viewModelScope.launch {
            try {
                com.photosearch.utils.AppLogger.i("MainViewModel", "User requested indexing start")
                
                // Check battery first
                if (!com.photosearch.utils.BatteryUtils.shouldIndexBasedOnBattery(getApplication())) {
                    _uiState.update { it.copy(
                        indexingStatus = "Cannot start: battery below 50% and not charging"
                    ) }
                    return@launch
                }
                
                // Battery-aware constraints
                val constraints = Constraints.Builder()
                    .setRequiresBatteryNotLow(true)  // System check for "low" (usually <15%)
                    .build()
                
                // NOTE: setExpedited() must NOT be combined with setRequiresBatteryNotLow(): WorkManager's
                // build() throws IllegalArgumentException("Expedited jobs only support network and storage
                // constraints"), so Index Now never enqueued anything (bug since v1.0.3). The worker calls
                // setForeground() itself, so it still runs as a foreground service and survives app close.
                val workRequest = OneTimeWorkRequestBuilder<IndexingWorker>()
                    .setConstraints(constraints)
                    .build()
                
                workManager.enqueueUniqueWork(
                    IndexingWorker.WORK_NAME,
                    policy,
                    workRequest
                )
                
                com.photosearch.utils.AppLogger.i("MainViewModel", "Indexing work enqueued (foreground worker, battery-not-low constraint)")
                _uiState.update { it.copy(indexingStatus = "Starting...") }
            } catch (e: Exception) {
                com.photosearch.utils.AppLogger.e("MainViewModel", "START_FAILED: ${e.javaClass.simpleName}: ${e.message}", e)
            }
        }
    }
    
    private fun updateTotalPhotos() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val mediaReader = com.photosearch.repository.MediaStoreReader(
                    getApplication<Application>().contentResolver
                )
                val allImages = mediaReader.getAllImages()
                com.photosearch.utils.AppLogger.i("MainViewModel", "Found ${allImages.size} total photos")
                _uiState.update { it.copy(totalPhotos = allImages.size) }
            } catch (e: Exception) {
                com.photosearch.utils.AppLogger.e("MainViewModel", "Error getting total photos", e)
            }
        }
    }
    
    /** Opens the swipeable detail view on the current result list (snapshot, same order as the grid). */
    fun selectPhoto(photo: PhotoEntity?) {
        _uiState.update { it.copy(
            detail = photo?.let { DetailPager.open(_uiState.value.photos, it) { p -> p.contentUri } }
        ) }
    }

    /** Index Now: full re-index of every photo (resumable). New photos keep being indexed automatically. */
    fun startFullReindex() {
        val repo = repository ?: return
        viewModelScope.launch {
            try {
                val gen = com.photosearch.utils.IndexPrefs.requestFullReindex(getApplication(), repo.maxIndexGen())
                com.photosearch.utils.AppLogger.i("MainViewModel", "FULL_REINDEX_REQUESTED: target gen $gen for ${_uiState.value.indexedCount} photos")
                enqueue(ExistingWorkPolicy.REPLACE)
            } catch (e: Exception) {
                com.photosearch.utils.AppLogger.e("MainViewModel", "START_FAILED: full re-index: ${e.javaClass.simpleName}: ${e.message}", e)
            }
        }
    }
    
    /** v1.0.18: Re-analyze ONLY photos that have EXIF rotation/flip (no full Index Now needed). */
    fun startRotatedReindex() {
        viewModelScope.launch {
            try {
                com.photosearch.utils.IndexPrefs.requestRotatedReindex(getApplication())
                com.photosearch.utils.AppLogger.i("MainViewModel", "ROTATED_REINDEX_REQUESTED: queued rotated-only photo re-analysis")
                enqueue(ExistingWorkPolicy.REPLACE)
            } catch (e: Exception) {
                com.photosearch.utils.AppLogger.e("MainViewModel", "START_FAILED: rotated re-index: ${e.javaClass.simpleName}: ${e.message}", e)
            }
        }
    }

    private var loadJob: kotlinx.coroutines.Job? = null

    private fun loadPhotos() {
        val repo: PhotoRepository? = synchronized(repoLock) {
            val r = repository
            if (r == null) loadPendingBeforeRepo = true
            r
        }
        if (repo == null) {
            com.photosearch.utils.AppLogger.i("MainViewModel", "MAIN_LIST_LOAD_DEFERRED: repository not ready yet; the list will be loaded as soon as initialization finishes")
            return
        }
        // One collector at a time (previously every query change added another collector that kept writing).
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            try {
                val flow = when (_uiState.value.filterType) {
                    FilterType.ALL -> {
                        if (_uiState.value.searchQuery.isBlank()) {
                            repo.getAllPhotos()
                        } else {
                            repo.searchPhotos(_uiState.value.searchQuery)
                        }
                    }
                    FilterType.BUSINESS_CARDS -> repo.getBusinessCards()
                    FilterType.TAGS -> repo.getPhotosWithTags()
                }
                val label = "${_uiState.value.filterType}/'${_uiState.value.searchQuery}'"
                with(ResultListDebounce) {
                    flow.throttleLatest { n ->
                        com.photosearch.utils.AppLogger.d("MainViewModel", "RESULTS_DEBOUNCED: n_updates=$n coalesced into 1 for $label (RESULTS_DEBOUNCE_MS=${ResultListDebounce.RESULTS_DEBOUNCE_MS})")
                    }
                }.collect { photos ->
                    _uiState.update { it.copy(photos = photos) }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                com.photosearch.utils.AppLogger.e("MainViewModel", "DB_ERROR: loading photos failed: ${e.javaClass.simpleName}: ${e.message}", e)
            }
        }
    }
    
    private fun observeWorkStatus() {
        viewModelScope.launch {
            workManager.getWorkInfosForUniqueWorkFlow(IndexingWorker.WORK_NAME)
                .collectLatest { workInfos ->
                    val isIndexing = workInfos.any { it.state == WorkInfo.State.RUNNING }
                    val isPending = workInfos.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }
                    
                    val status = when {
                        isIndexing -> "Indexing photos..."
                        isPending -> "Waiting to start..."
                        else -> {
                            val batteryStatus = com.photosearch.utils.BatteryUtils.getBatteryStatus(getApplication())
                            if (!batteryStatus.isCharging && batteryStatus.batteryPercent < 50) {
                                "Paused: battery below 50%"
                            } else {
                                ""
                            }
                        }
                    }
                    
                    _uiState.update { it.copy(
                        isIndexing = isIndexing,
                        indexingStatus = status
                    ) }
                }
        }
    }
    
    fun parsePhoneNumbers(json: String) = repository?.parsePhoneNumbers(json) ?: emptyList()
    fun parseTags(json: String) = repository?.parseTags(json) ?: emptyList()
}
