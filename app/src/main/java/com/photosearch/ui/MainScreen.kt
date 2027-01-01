package com.photosearch.ui

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import coil.compose.AsyncImage
import com.photosearch.data.PhotoEntity

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun MainScreen(viewModel: MainViewModel) {
    val uiState by viewModel.uiState.collectAsState()
    val context = LocalContext.current
    var showLogs by remember { mutableStateOf(false) }
    var showPeople by remember { mutableStateOf(false) }
    var confirmFullReindex by remember { mutableStateOf(false) }
    var confirmRotatedReindex by remember { mutableStateOf(false) }
    // Hoisted so the grid keeps its scroll position across list updates and screen switches
    val gridState = androidx.compose.foundation.lazy.grid.rememberLazyGridState()
    // v1.0.14: long-press selection in the photo grid
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    val selecting = selected.isNotEmpty()
    var infoPhoto by remember { mutableStateOf<PhotoEntity?>(null) }
    var pendingDelete by remember { mutableStateOf<List<String>>(emptyList()) }
    var pendingKind by remember { mutableStateOf(com.photosearch.media.PhotoActions.DeleteKind.TRASH) }
    // v1.0.15: delete started from the viewer's trash button (then the viewer moves to the next photo)
    var pendingFromViewer by remember { mutableStateOf(false) }
    var viewerDeleted by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val deleteLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val uris = pendingDelete
        pendingDelete = emptyList()
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            scope.launch {
                try {
                    val n = com.photosearch.media.PhotoActions.removeFromIndex(context, uris)
                    selected = emptySet()
                    if (pendingFromViewer) { viewerDeleted = uris.firstOrNull(); pendingFromViewer = false }
                    snackbar.showSnackbar(if (pendingKind == com.photosearch.media.PhotoActions.DeleteKind.TRASH) "${n}장 휴지통으로 이동 (복구 가능)" else "${n}장 삭제됨")
                } catch (e: Exception) {
                    com.photosearch.utils.AppLogger.e("MainScreen", "PHOTO_DELETE_FAILED: removing from the index failed: ${e.javaClass.simpleName}: ${e.message}", e)
                    snackbar.showSnackbar("삭제 후 목록 갱신 실패: ${e.message}")
                }
            }
        } else {
            pendingFromViewer = false
            com.photosearch.utils.AppLogger.i("MainScreen", "PHOTO_DELETE_CANCELLED: ${uris.size} photos, nothing changed (result ${result.resultCode})")
        }
    }
    val startDeleteFrom: (List<String>, Boolean) -> Unit = { uris, fromViewer ->
        pendingFromViewer = fromViewer
        try {
            val req = com.photosearch.media.PhotoActions.requestDelete(context, uris)
            pendingKind = req.kind
            if (req.sender != null) {
                pendingDelete = uris
                deleteLauncher.launch(androidx.activity.result.IntentSenderRequest.Builder(req.sender).build())
            } else if (req.doneNow.isNotEmpty()) {
                scope.launch {
                    com.photosearch.media.PhotoActions.removeFromIndex(context, req.doneNow.map { it.toString() })
                    selected = emptySet()
                    if (pendingFromViewer) { viewerDeleted = uris.firstOrNull(); pendingFromViewer = false }
                }
            } else {
                com.photosearch.utils.AppLogger.w("MainScreen", "PHOTO_DELETE_FAILED: no system confirmation and nothing deleted")
            }
        } catch (e: Exception) {
            com.photosearch.utils.AppLogger.e("MainScreen", "PHOTO_DELETE_FAILED: ${e.javaClass.simpleName}: ${e.message}", e)
            scope.launch { snackbar.showSnackbar("삭제 실패: ${e.javaClass.simpleName}") }
        }
    }
    val startDelete: (List<String>) -> Unit = { uris -> startDeleteFrom(uris, false) }
    androidx.activity.compose.BackHandler(enabled = selecting) { selected = emptySet() }
    
    if (showLogs) {
        LogsScreen(onBackClick = { showLogs = false })
        return
    }
    if (showPeople) {
        PeopleScreen(onBackClick = { showPeople = false })
        return
    }

    // v1.0.19: notice before an unfinished full re-index resumes after an app update.
    var fullReindexHeld by remember { mutableStateOf(false) }
    // v1.0.20: the update check runs in the background (it opens the DB), so read the hold flag after it finishes.
    LaunchedEffect(Unit) {
        fullReindexHeld = withContext(Dispatchers.IO) {
            com.photosearch.utils.UpdateGuard.awaitReady()
            com.photosearch.utils.UpdateGuard.isFullReindexHeld(context.applicationContext)
        }
    }
    if (fullReindexHeld) {
        val remaining = com.photosearch.utils.UpdateGuard.heldRemaining(context.applicationContext)
        AlertDialog(
            onDismissRequest = { },
            title = { Text("업데이트 후 전체 재색인 안내") },
            text = { Text("끝나지 않은 전체 재색인이 ${remaining}장 남아 있어요. 업데이트 직후에는 자동으로 이어서 하지 않아요. 먼저 새로 찍은 세로 사진의 방향을 확인한 뒤 계속할지 정해 주세요.") },
            confirmButton = {
                TextButton(onClick = {
                    com.photosearch.utils.UpdateGuard.decide(context.applicationContext, true)
                    fullReindexHeld = false
                    viewModel.startIndexing()
                }) { Text("계속하기") }
            },
            dismissButton = {
                TextButton(onClick = {
                    com.photosearch.utils.UpdateGuard.decide(context.applicationContext, false)
                    fullReindexHeld = false
                }) { Text("나중에") }
            }
        )
    }
    
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val readMediaGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions[Manifest.permission.READ_MEDIA_IMAGES] == true
        } else {
            permissions[Manifest.permission.READ_EXTERNAL_STORAGE] == true
        }
        
        // Check if we have full or partial access
        val hasFullAccess = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            context.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == 
                android.content.pm.PackageManager.PERMISSION_GRANTED
        } else {
            readMediaGranted
        }
        
        // Log ACCESS_MEDIA_LOCATION permission
        val mediaLocationGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            permissions[Manifest.permission.ACCESS_MEDIA_LOCATION] == true
        } else {
            true // Not needed before Android 10
        }
        
        if (!mediaLocationGranted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            com.photosearch.utils.AppLogger.w("MainScreen", "PERMISSION: ACCESS_MEDIA_LOCATION denied, GPS EXIF may be redacted")
        }
        
        viewModel.setStoragePermissionGranted(readMediaGranted, hasFullAccess)
    }
    
    LaunchedEffect(Unit) {
        try {
            val permissions = mutableListOf<String>()
            
            // Storage permission
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                permissions.add(Manifest.permission.READ_MEDIA_IMAGES)
            } else {
                permissions.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
            
            // Media location permission (Android 10+)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                permissions.add(Manifest.permission.ACCESS_MEDIA_LOCATION)
            }
            
            permissionLauncher.launch(permissions.toTypedArray())
        } catch (e: Exception) {
            android.util.Log.e("MainScreen", "Error launching permission request", e)
        }
    }
    
    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            if (selecting) {
                val chosen = uiState.photos.filter { it.contentUri in selected }
                BottomAppBar {
                    TextButton(onClick = { startDelete(selected.toList()) }) { Text("삭제") }
                    TextButton(onClick = {
                        if (!com.photosearch.media.PhotoActions.share(context, selected.toList()))
                            scope.launch { snackbar.showSnackbar("공유 실패 (로그 참고)") }
                    }) { Text("공유") }
                    TextButton(enabled = selected.size == 1, onClick = { com.photosearch.media.PhotoActions.openInGallery(context, selected.first()) }) { Text("갤러리에서 열기") }
                    TextButton(enabled = selected.size == 1, onClick = { infoPhoto = chosen.firstOrNull() ?: uiState.photos.firstOrNull { it.contentUri in selected } }) { Text("정보") }
                }
            }
        },
        topBar = {
            if (selecting) TopAppBar(
                title = { Text("${selected.size}개 선택") },
                navigationIcon = {
                    IconButton(onClick = { selected = emptySet() }) { Icon(Icons.Default.Close, contentDescription = "선택 해제") }
                }
            ) else TopAppBar(
                title = { Text("Photo Search") },
                actions = {
                    IconButton(onClick = { showPeople = true }) {
                        Icon(
                            imageVector = Icons.Default.Person,
                            contentDescription = "People"
                        )
                    }
                    IconButton(onClick = { showLogs = true }) {
                        Icon(
                            imageVector = Icons.Default.Info,
                            contentDescription = "View logs"
                        )
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            // Show ML init error if present
            uiState.mlInitError?.let { error ->
                Text(
                    text = "Warning: $error",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(16.dp)
                )
            }
            
            if (!uiState.hasStoragePermission) {
                PermissionRequiredScreen()
            } else {
                // Show prompt for partial access
                if (!uiState.hasFullAccess && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    PartialAccessWarning(
                        modifier = Modifier.padding(16.dp)
                    )
                }
                
                SearchBar(
                    query = uiState.searchQuery,
                    onQueryChange = { viewModel.updateSearchQuery(it) },
                    modifier = Modifier.padding(16.dp)
                )
                
                FilterChips(
                    selectedFilter = uiState.filterType,
                    onFilterChange = { viewModel.updateFilterType(it) },
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
                
                IndexingStatusCard(
                    indexedCount = uiState.indexedCount,
                    rescannedCount = uiState.rescannedCount,
                    fullTargetGen = uiState.fullTargetGen,
                    fullDoneCount = uiState.fullDoneCount,
                    totalPhotos = uiState.totalPhotos,
                    isIndexing = uiState.isIndexing,
                    status = uiState.indexingStatus,
                    onIndexNowClick = { confirmFullReindex = true },
                    onRotatedReindexClick = { confirmRotatedReindex = true },
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                )
                
                // Show result count during search
                if (uiState.searchQuery.isNotEmpty() || uiState.filterType != FilterType.ALL) {
                    val resultText = if (uiState.isIndexing && uiState.totalPhotos > 0) {
                        "${uiState.photos.size} results (searching ${uiState.indexedCount} of ${uiState.totalPhotos} indexed)"
                    } else {
                        "${uiState.photos.size} results"
                    }
                    Text(
                        text = resultText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                    )
                }
                
                PhotoGrid(
                    photos = uiState.photos,
                    gridState = gridState,
                    selected = selected,
                    selecting = selecting,
                    onPhotoClick = { if (selecting) selected = if (it.contentUri in selected) selected - it.contentUri else selected + it.contentUri else viewModel.selectPhoto(it) },
                    onPhotoLongClick = { selected = selected + it.contentUri },
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
    
    if (confirmFullReindex) {
        AlertDialog(
            onDismissRequest = { confirmFullReindex = false },
            title = { Text("전체 다시 인덱싱할까요?") },
            text = {
                Text(
                    "모든 사진 (${uiState.indexedCount}장)의 글자(OCR), 사물, 위치/날짜, 랜드마크, 얼굴을 처음부터 다시 분석합니다. " +
                        "폰에서만 처리하고 오래 걸립니다 (몇 시간). 배터리 50% 이상이거나 충전 중일 때 백그라운드에서 진행되고, " +
                        "중간에 멈춰도 이어서 합니다. 붙여둔 사람 이름은 유지됩니다."
                )
            },
            confirmButton = {
                TextButton(onClick = { confirmFullReindex = false; viewModel.startFullReindex() }) { Text("다시 인덱싱") }
            },
            dismissButton = {
                TextButton(onClick = { confirmFullReindex = false }) { Text("취소") }
            }
        )
    }

    if (confirmRotatedReindex) {
        AlertDialog(
            onDismissRequest = { confirmRotatedReindex = false },
            title = { Text("회전된 사진만 재분석할까요?") },
            text = {
                Text(
                    "EXIF 회전 정보가 있는 사진만 골라 글자(OCR), 사물, 얼굴을 다시 분석합니다. " +
                        "전체 다시 인덱싱보다 훨씬 빠르며, 붙여둔 사람 이름과 확인된 얼굴은 유지됩니다."
                )
            },
            confirmButton = {
                TextButton(onClick = { confirmRotatedReindex = false; viewModel.startRotatedReindex() }) { Text("회전 사진 재분석") }
            },
            dismissButton = {
                TextButton(onClick = { confirmRotatedReindex = false }) { Text("취소") }
            }
        )
    }

    infoPhoto?.let { p ->
        PhotoInfoDialog(p, { viewModel.parsePhoneNumbers(it) }, { viewModel.parseTags(it) }, onDismiss = { infoPhoto = null })
    }

    uiState.detail?.let { session ->
        PhotoPagerDialog(
            session = session,
            onDismiss = { viewModel.selectPhoto(null) },
            onDelete = { uri -> startDeleteFrom(listOf(uri), true) },
            deletedUri = viewerDeleted,
            onDeletedHandled = { viewerDeleted = null },
            parsePhoneNumbers = { viewModel.parsePhoneNumbers(it) },
            parseTags = { viewModel.parseTags(it) }
        )
    }
}

@Composable
fun SearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = modifier.fillMaxWidth(),
        placeholder = { Text("Search photos by text, tags, or phone number…") },
        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
        singleLine = true
    )
}

@Composable
fun FilterChips(
    selectedFilter: FilterType,
    onFilterChange: (FilterType) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        FilterType.values().forEach { filter ->
            FilterChip(
                selected = selectedFilter == filter,
                onClick = { onFilterChange(filter) },
                label = {
                    Text(
                        when (filter) {
                            FilterType.ALL -> "All"
                            FilterType.BUSINESS_CARDS -> "Business Cards"
                            FilterType.TAGS -> "Tags"
                        }
                    )
                }
            )
        }
    }
}

@Composable
fun PartialAccessWarning(modifier: Modifier = Modifier) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer
        )
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                imageVector = Icons.Default.Warning,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error
            )
            Column {
                Text(
                    text = "Limited photo access",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.error
                )
                Text(
                    text = "Grant full access in Settings to index all photos",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}

@Composable
fun IndexingStatusCard(
    indexedCount: Int,
    rescannedCount: Int,
    fullTargetGen: Int,
    fullDoneCount: Int,
    totalPhotos: Int,
    isIndexing: Boolean,
    status: String,
    onIndexNowClick: () -> Unit,
    onRotatedReindexClick: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    var expanded by remember { mutableStateOf(false) }
    val fullActive = fullTargetGen > 0 && indexedCount > 0 && fullDoneCount < indexedCount
    
    Card(
        modifier = modifier
            .fillMaxWidth()
            .clickable { expanded = !expanded },
        colors = CardDefaults.cardColors(
            containerColor = if (isIndexing) 
                MaterialTheme.colorScheme.primaryContainer 
            else 
                MaterialTheme.colorScheme.secondaryContainer
        )
    ) {
        if (!expanded) {
            // Slim one-line status bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (isIndexing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp
                        )
                    }
                    Column {
                        Text(
                            text = if (totalPhotos > 0) {
                                "$indexedCount / $totalPhotos indexed"
                            } else {
                                "$indexedCount indexed"
                            },
                            style = MaterialTheme.typography.bodyMedium
                        )
                        if (fullActive) {
                            Text(
                                text = "Full re-index ${fullDoneCount.coerceAtMost(indexedCount)} / $indexedCount",
                                style = MaterialTheme.typography.bodySmall
                            )
                        } else if (indexedCount > 0 && rescannedCount < indexedCount) {
                            Text(
                                text = "Location/landmark re-scan $rescannedCount / $indexedCount",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
                
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = onIndexNowClick) {
                        Text("Index Now")
                    }
                    Icon(
                        imageVector = Icons.Default.KeyboardArrowDown,
                        contentDescription = "Expand"
                    )
                }
            }
        } else {
            // Expanded view with full details
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            text = "Indexing Progress",
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = if (totalPhotos > 0) {
                                "$indexedCount / $totalPhotos photos"
                            } else {
                                "$indexedCount photos indexed"
                            },
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                    
                    Icon(
                        imageVector = Icons.Default.KeyboardArrowUp,
                        contentDescription = "Collapse",
                        modifier = Modifier.clickable { expanded = false }
                    )
                }
                
                if (totalPhotos > 0 && indexedCount > 0) {
                    LinearProgressIndicator(
                        progress = { indexedCount.toFloat() / totalPhotos.toFloat() },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                
                if (fullActive) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "Full re-index ${fullDoneCount.coerceAtMost(indexedCount)} / $indexedCount",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        LinearProgressIndicator(
                            progress = { fullDoneCount.coerceAtMost(indexedCount).toFloat() / indexedCount.toFloat() },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
                
                if (!fullActive && indexedCount > 0 && rescannedCount < indexedCount) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "Location/landmark re-scan $rescannedCount / $indexedCount",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        LinearProgressIndicator(
                            progress = { rescannedCount.toFloat() / indexedCount.toFloat() },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
                
                if (status.isNotBlank()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (isIndexing) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        }
                        Text(
                            text = status,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (status.contains("Paused") || status.contains("Cannot")) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            }
                        )
                    }
                }
                
                Button(
                    onClick = onIndexNowClick,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Index Now (full re-index)")
                }
                OutlinedButton(
                    onClick = onRotatedReindexClick,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("회전된 사진만 재분석")
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PhotoGrid(
    photos: List<PhotoEntity>,
    gridState: androidx.compose.foundation.lazy.grid.LazyGridState,
    onPhotoClick: (PhotoEntity) -> Unit,
    modifier: Modifier = Modifier,
    selected: Set<String> = emptySet(),
    selecting: Boolean = false,
    onPhotoLongClick: (PhotoEntity) -> Unit = {}
) {
    if (photos.isEmpty()) {
        Box(
            modifier = modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Text("No photos found", style = MaterialTheme.typography.bodyLarge)
        }
    } else {
        LazyVerticalGrid(
            columns = GridCells.Fixed(3),
            state = gridState,
            modifier = modifier,
            contentPadding = PaddingValues(16.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            // Stable key: an item that is still in the list keeps its place and its loaded image
            items(photos, key = { it.contentUri }) { photo ->
                val isSel = photo.contentUri in selected
                Box(
                    modifier = Modifier
                        .aspectRatio(1f)
                        .combinedClickable(onClick = { onPhotoClick(photo) }, onLongClick = { onPhotoLongClick(photo) })
                ) {
                    AsyncImage(
                        model = Uri.parse(photo.contentUri),
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize().then(if (isSel) Modifier.padding(10.dp) else Modifier),
                        contentScale = ContentScale.Crop
                    )
                    if (selecting) {
                        androidx.compose.material3.Checkbox(
                            checked = isSel,
                            onCheckedChange = null,
                            modifier = Modifier.align(Alignment.TopStart)
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun PhotoPagerDialog(
    session: DetailSession<PhotoEntity>,
    onDismiss: () -> Unit,
    onDelete: (String) -> Unit = {},
    deletedUri: String? = null,
    onDeletedHandled: () -> Unit = {},
    parsePhoneNumbers: (String) -> List<com.photosearch.data.PhoneNumber>,
    parseTags: (String) -> List<com.photosearch.data.DetectedTag>
) {
    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current
    var showDetails by remember { mutableStateOf(false) }
    // Swipe left/right = next/previous photo of the result list the user tapped from (same order as the grid)
    // The viewer's own list: the snapshot, minus photos deleted from the viewer (v1.0.15)
    var items by remember(session) { mutableStateOf(session.items) }
    val pagerState = androidx.compose.foundation.pager.rememberPagerState(initialPage = session.startIndex) { items.size }
    var zoomed by remember { mutableStateOf(false) }

    LaunchedEffect(deletedUri) {
        val d = deletedUri ?: return@LaunchedEffect
        val idx = items.indexOfFirst { it.contentUri == d }
        if (idx >= 0) {
            val r = ViewerDelete.afterDelete(items, idx, { it.contentUri })
            if (r.closed) {
                onDismiss()
            } else {
                // Jump first (no animation) so the deleted page is never shown, then drop it from the list.
                val samePage = idx == r.index
                if (!samePage) pagerState.scrollToPage(r.index)
                items = r.items
            }
        }
        onDeletedHandled()
    }
    
    // Full-screen dialog with photo and optional details overlay
    Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)
    ) {
        androidx.compose.foundation.pager.HorizontalPager(
            state = pagerState,
            key = { items[it].contentUri },
            beyondViewportPageCount = 1,
            userScrollEnabled = !zoomed,   // when zoomed, horizontal drags pan the image
            modifier = Modifier.fillMaxSize()
        ) { page ->
        val photo = items.getOrNull(page) ?: return@HorizontalPager
        Box(
            modifier = Modifier.fillMaxSize()
        ) {
            // Full-screen photo with pinch / double-tap zoom (v1.0.14)
            ZoomablePhoto(
                uri = photo.contentUri,
                isCurrent = page == pagerState.currentPage,
                onZoomChanged = { zoomed = it },
                onTap = { showDetails = !showDetails }
            )
            
            // Top bar with close button
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(
                    onClick = { showDetails = !showDetails },
                    modifier = Modifier.then(
                        Modifier.size(48.dp)
                    )
                ) {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.8f)
                    ) {
                        Icon(
                            imageVector = if (showDetails) Icons.Default.KeyboardArrowUp else Icons.Default.Info,
                            contentDescription = if (showDetails) "Hide details" else "Show details",
                            modifier = Modifier.padding(12.dp)
                        )
                    }
                }
                
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.8f),
                    modifier = Modifier.align(Alignment.CenterVertically)
                ) {
                    Text("${page + 1} / ${items.size}", modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
                }
                
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                IconButton(
                    onClick = { onDelete(photo.contentUri) },
                    modifier = Modifier.size(48.dp)
                ) {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.8f)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Delete,
                            contentDescription = "휴지통",
                            modifier = Modifier.padding(12.dp)
                        )
                    }
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(48.dp)
                ) {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.8f)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Close",
                            modifier = Modifier.padding(12.dp)
                        )
                    }
                }
                }
            }
            
            // Details overlay at bottom
            if (showDetails) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .fillMaxHeight(0.5f)
                        .align(Alignment.BottomCenter),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.95f),
                    shape = MaterialTheme.shapes.large
                ) {
                    Column(
                        modifier = Modifier
                            .padding(16.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        Text("Details", style = MaterialTheme.typography.titleLarge)
                        
                        Spacer(modifier = Modifier.height(16.dp))
                        
                        // People (named persons recognised in this photo)
                        if (photo.personNames.isNotBlank()) {
                            Text("People:", style = MaterialTheme.typography.titleMedium)
                            Text(photo.personNames.replace(",", ", "), style = MaterialTheme.typography.bodyMedium)
                            Spacer(modifier = Modifier.height(8.dp))
                        }
                        
                        // Location
                        if (photo.locationTags.isNotBlank()) {
                            Text("Location:", style = MaterialTheme.typography.titleMedium)
                            Text(com.photosearch.location.CountryAliases.display(photo.locationTags), style = MaterialTheme.typography.bodyMedium)
                            Spacer(modifier = Modifier.height(8.dp))
                        }
                        
                        // Date
                        if (photo.dateTags.isNotBlank()) {
                            Text("Date:", style = MaterialTheme.typography.titleMedium)
                            Text(photo.dateTags, style = MaterialTheme.typography.bodyMedium)
                            Spacer(modifier = Modifier.height(8.dp))
                        }
                        
                        // Landmarks
                        if (photo.landmarkTags.isNotBlank()) {
                            Text("Landmarks:", style = MaterialTheme.typography.titleMedium)
                            Text(photo.landmarkTags, style = MaterialTheme.typography.bodyMedium)
                            Spacer(modifier = Modifier.height(8.dp))
                        }
                        
                        if (photo.ocrText.isNotBlank()) {
                            Text("Detected Text:", style = MaterialTheme.typography.titleMedium)
                            Text(photo.ocrText, style = MaterialTheme.typography.bodyMedium)
                            Spacer(modifier = Modifier.height(8.dp))
                        }
                        
                        val phoneNumbers = parsePhoneNumbers(photo.phoneNumbers)
                        if (phoneNumbers.isNotEmpty()) {
                            Text("Phone Numbers:", style = MaterialTheme.typography.titleMedium)
                            phoneNumbers.forEach { phone ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(phone.formatted, style = MaterialTheme.typography.bodyMedium)
                                    Row {
                                        TextButton(onClick = {
                                            clipboardManager.setText(AnnotatedString(phone.formatted))
                                        }) {
                                            Text("Copy")
                                        }
                                        TextButton(onClick = {
                                            val intent = Intent(Intent.ACTION_DIAL).apply {
                                                data = Uri.parse("tel:${phone.normalized}")
                                            }
                                            context.startActivity(intent)
                                        }) {
                                            Text("Dial")
                                        }
                                    }
                                }
                            }
                            Spacer(modifier = Modifier.height(8.dp))
                        }
                        
                        val tags = parseTags(photo.tags)
                        if (tags.isNotEmpty()) {
                            Text("Detected Objects:", style = MaterialTheme.typography.titleMedium)
                            Text(tags.joinToString(", ") { it.label }, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        }
        }
    }
}

@Composable
fun PermissionRequiredScreen() {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Icon(
                imageVector = Icons.Default.Warning,
                contentDescription = null,
                modifier = Modifier.size(64.dp)
            )
            Text(
                "Storage Permission Required",
                style = MaterialTheme.typography.titleLarge
            )
            Text(
                "This app needs storage permission to read your photos.",
                style = MaterialTheme.typography.bodyMedium
            )
        }
    }
}

/** v1.0.14: 정보 from the long-press selection: what the index knows about one photo. */
@Composable
fun PhotoInfoDialog(
    photo: PhotoEntity,
    parsePhoneNumbers: (String) -> List<com.photosearch.data.PhoneNumber>,
    parseTags: (String) -> List<com.photosearch.data.DetectedTag>,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("사진 정보") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                AsyncImage(model = Uri.parse(photo.contentUri), contentDescription = null,
                    modifier = Modifier.fillMaxWidth().height(180.dp), contentScale = ContentScale.Fit)
                @Composable fun row(label: String, value: String) {
                    Text(label, style = MaterialTheme.typography.titleSmall)
                    Text(value.ifBlank { "-" }, style = MaterialTheme.typography.bodyMedium)
                }
                row("사람", photo.personNames.replace(",", ", "))
                row("장소", com.photosearch.location.CountryAliases.display(photo.locationTags))
                row("랜드마크", photo.landmarkTags)
                row("날짜", photo.dateTags)
                row("글자 (OCR)", photo.ocrText)
                row("사물", parseTags(photo.tags).joinToString(", ") { it.label })
                row("전화번호", parsePhoneNumbers(photo.phoneNumbers).joinToString(", ") { it.formatted })
                row("파일", photo.contentUri)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("닫기") } }
    )
}
