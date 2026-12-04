package com.photosearch.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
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
    // Hoisted so the grid keeps its scroll position across list updates and screen switches
    val gridState = androidx.compose.foundation.lazy.grid.rememberLazyGridState()
    
    if (showLogs) {
        LogsScreen(onBackClick = { showLogs = false })
        return
    }
    if (showPeople) {
        PeopleScreen(onBackClick = { showPeople = false })
        return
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
        topBar = {
            TopAppBar(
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
                    onPhotoClick = { viewModel.selectPhoto(it) },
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

    uiState.detail?.let { session ->
        PhotoPagerDialog(
            session = session,
            onDismiss = { viewModel.selectPhoto(null) },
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
            }
        }
    }
}

@Composable
fun PhotoGrid(
    photos: List<PhotoEntity>,
    gridState: androidx.compose.foundation.lazy.grid.LazyGridState,
    onPhotoClick: (PhotoEntity) -> Unit,
    modifier: Modifier = Modifier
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
                AsyncImage(
                    model = Uri.parse(photo.contentUri),
                    contentDescription = null,
                    modifier = Modifier
                        .aspectRatio(1f)
                        .clickable { onPhotoClick(photo) },
                    contentScale = ContentScale.Crop
                )
            }
        }
    }
}

@Composable
fun PhotoPagerDialog(
    session: DetailSession<PhotoEntity>,
    onDismiss: () -> Unit,
    parsePhoneNumbers: (String) -> List<com.photosearch.data.PhoneNumber>,
    parseTags: (String) -> List<com.photosearch.data.DetectedTag>
) {
    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current
    var showDetails by remember { mutableStateOf(false) }
    // Swipe left/right = next/previous photo of the result list the user tapped from (same order as the grid)
    val pagerState = androidx.compose.foundation.pager.rememberPagerState(initialPage = session.startIndex) { session.items.size }
    
    // Full-screen dialog with photo and optional details overlay
    Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)
    ) {
        androidx.compose.foundation.pager.HorizontalPager(
            state = pagerState,
            key = { session.items[it].contentUri },
            beyondViewportPageCount = 1,
            modifier = Modifier.fillMaxSize()
        ) { page ->
        val photo = session.items[page]
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clickable(onClick = { showDetails = !showDetails })
        ) {
            // Full-screen photo
            AsyncImage(
                model = Uri.parse(photo.contentUri),
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Fit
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
                    Text("${page + 1} / ${session.items.size}", modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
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
