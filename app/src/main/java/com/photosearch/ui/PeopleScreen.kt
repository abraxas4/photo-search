package com.photosearch.ui

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.photosearch.data.FaceEntity
import com.photosearch.data.PersonSummary
import com.photosearch.faces.FaceIndex
import com.photosearch.utils.AppLogger
import com.photosearch.utils.ImageOrientation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class PeopleViewModel(app: Application) : AndroidViewModel(app) {
    private val faces = FaceIndex.get(app)
    val people: StateFlow<List<PersonSummary>> =
        faces.observePeople().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun facesOf(personId: Long) = faces.observeFaces(personId)

    fun rename(personId: Long, name: String, done: (Long) -> Unit = {}) = viewModelScope.launch {
        try { done(faces.rename(personId, name)) } catch (e: Exception) { AppLogger.e("People", "rename failed", e) }
    }

    /** Unnamed cluster -> an existing person picked from the list (same result as typing that name). */
    fun assignTo(from: Long, into: PersonSummary, done: (Long) -> Unit = {}) = viewModelScope.launch {
        try {
            AppLogger.i("People", "PERSON_ASSIGN_PICK: cluster $from assigned to existing person ${into.id} '${into.name}' from the name list")
            faces.merge(from, into.id)
            done(into.id)
        } catch (e: Exception) { AppLogger.e("People", "assign failed", e) }
    }

    fun merge(from: Long, into: Long) = viewModelScope.launch {
        try { faces.merge(from, into) } catch (e: Exception) { AppLogger.e("People", "merge failed", e) }
    }

    fun removeFace(faceId: Long) = viewModelScope.launch {
        try { faces.removeFace(faceId) } catch (e: Exception) { AppLogger.e("People", "remove face failed", e) }
    }

    suspend fun face(id: Long) = faces.face(id)
}

/** Existing named people for the "pick a name" list: unnamed excluded, sorted 가나다 (Korean collation). */
object PeoplePicker {
    fun namedSorted(all: List<PersonSummary>, excludeId: Long): List<PersonSummary> {
        val collator = java.text.Collator.getInstance(java.util.Locale.KOREAN)
        return all.filter { it.id != excludeId && !it.name.isNullOrBlank() }
            .sortedWith { a, b -> collator.compare(a.name!!, b.name!!) }
    }
}

/** Face thumbnails cut from the photo itself (no crops are stored in the DB). */
object FaceCropCache {
    private val cache = LruCache<Long, Bitmap>(300)

    suspend fun load(app: Application, face: FaceEntity, px: Int = 192): Bitmap? = cache.get(face.id) ?: withContext(Dispatchers.IO) {
        try {
            val full = ImageOrientation.decodeUpright(app.contentResolver, Uri.parse(face.photoUri), 1024) ?: return@withContext null
            val w = full.width; val h = full.height
            val bw = (face.boxRight - face.boxLeft) * w; val bh = (face.boxBottom - face.boxTop) * h
            val m = 0.25f
            val l = ((face.boxLeft * w) - bw * m).toInt().coerceIn(0, w - 1)
            val t = ((face.boxTop * h) - bh * m).toInt().coerceIn(0, h - 1)
            val r = ((face.boxRight * w) + bw * m).toInt().coerceIn(l + 1, w)
            val b = ((face.boxBottom * h) + bh * m).toInt().coerceIn(t + 1, h)
            val crop = Bitmap.createBitmap(full, l, t, r - l, b - t)
            val scaled = Bitmap.createScaledBitmap(crop, px, (px * (b - t).toFloat() / (r - l)).toInt().coerceAtLeast(1), true)
            if (crop !== full) full.recycle()
            cache.put(face.id, scaled)
            scaled
        } catch (e: Exception) {
            AppLogger.w("People", "Face thumbnail failed for ${face.photoUri}: ${e.message}")
            null
        }
    }
}

@Composable
fun FaceThumb(faceId: Long, vm: PeopleViewModel, size: androidx.compose.ui.unit.Dp, face: FaceEntity? = null) {
    val app = LocalContext.current.applicationContext as Application
    var bmp by remember(faceId) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(faceId) {
        val f = face ?: vm.face(faceId)
        if (f != null) bmp = FaceCropCache.load(app, f)
    }
    Box(
        modifier = Modifier.size(size).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center
    ) {
        bmp?.let { Image(it.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PeopleScreen(onBackClick: () -> Unit, vm: PeopleViewModel = viewModel()) {
    val people by vm.people.collectAsState()
    var openPerson by remember { mutableStateOf<Long?>(null) }

    openPerson?.let { pid ->
        val summary = people.firstOrNull { it.id == pid }
        if (summary == null) { LaunchedEffect(pid) { openPerson = null } } else {
            PersonDetailScreen(summary, people, vm, onBack = { openPerson = null }, onIdChanged = { openPerson = it })
            return
        }
    }

    Scaffold(topBar = {
        TopAppBar(
            title = { Text("People (${people.size})") },
            navigationIcon = { IconButton(onClick = onBackClick) { Icon(Icons.Default.ArrowBack, contentDescription = "Back") } }
        )
    }) { padding ->
        if (people.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(padding).padding(24.dp), contentAlignment = Alignment.Center) {
                Text("아직 찾은 얼굴이 없어요. 'Index Now'(전체 다시 인덱싱)를 하면 모든 사진에서 얼굴을 찾고, 새 사진은 자동으로 찾아요.")
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(104.dp),
                modifier = Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                items(people, key = { it.id }) { p ->
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.clickable { openPerson = p.id }
                    ) {
                        FaceThumb(p.coverFaceId, vm, 88.dp)
                        Text(p.name ?: "이름 없음", maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (p.name == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface)
                        Text("사진 ${p.photoCount}장", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PersonDetailScreen(
    person: PersonSummary,
    all: List<PersonSummary>,
    vm: PeopleViewModel,
    onBack: () -> Unit,
    onIdChanged: (Long) -> Unit
) {
    val faces by remember(person.id) { vm.facesOf(person.id) }.collectAsState(initial = emptyList())
    // Unnamed person: ask right away, like Google Photos
    var askName by remember(person.id) { mutableStateOf(person.name == null) }
    var pickMerge by remember { mutableStateOf(false) }
    var faceAction by remember { mutableStateOf<FaceEntity?>(null) }

    Scaffold(topBar = {
        TopAppBar(
            title = { Text(person.name ?: "이름 없음") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, contentDescription = "Back") } },
            actions = { IconButton(onClick = { askName = true }) { Icon(Icons.Default.Edit, contentDescription = "Rename") } }
        )
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                FaceThumb(person.coverFaceId, vm, 72.dp)
                Column {
                    Text("사진 ${person.photoCount}장 · 얼굴 ${person.faceCount}개")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { askName = true }) { Text(if (person.name == null) "이름 붙이기" else "이름 바꾸기") }
                        OutlinedButton(onClick = { pickMerge = true }) { Text("다른 사람과 합치기") }
                    }
                }
            }
            Text("잘못 들어간 얼굴은 눌러서 빼세요.", style = MaterialTheme.typography.bodySmall)
            LazyVerticalGrid(columns = GridCells.Adaptive(80.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(faces, key = { it.id }) { f ->
                    Box(Modifier.clickable { faceAction = f }) { FaceThumb(f.id, vm, 76.dp, f) }
                }
            }
        }
    }

    if (askName) {
        // New name: empty field with a gray "길동" hint. Unnamed cluster: existing names can also be picked.
        var text by remember { mutableStateOf(person.name ?: "") }
        val choices = remember(all, person.id) { if (person.name == null) PeoplePicker.namedSorted(all, person.id) else emptyList() }
        var picked by remember { mutableStateOf<PersonSummary?>(null) }
        AlertDialog(
            onDismissRequest = { askName = false },
            icon = { FaceThumb(person.coverFaceId, vm, 96.dp) },
            title = { Text("이 사람은 누구예요?") },
            text = {
                Column {
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it; if (it.isNotEmpty()) picked = null },
                        singleLine = true,
                        placeholder = { Text("길동", color = androidx.compose.ui.graphics.Color.Gray) }
                    )
                    Text("이미 있는 이름을 쓰면 같은 사람으로 합쳐져요.", style = MaterialTheme.typography.bodySmall)
                    if (choices.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        Text("또는 이미 있는 사람 고르기", style = MaterialTheme.typography.titleSmall)
                        LazyColumn(Modifier.heightIn(max = 260.dp)) {
                            items(choices, key = { it.id }) { c ->
                                Row(
                                    Modifier.fillMaxWidth().clickable { picked = c; text = "" },
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    RadioButton(selected = picked?.id == c.id, onClick = { picked = c; text = "" })
                                    FaceThumb(c.coverFaceId, vm, 32.dp)
                                    Spacer(Modifier.width(8.dp))
                                    Text("${c.name} · 사진 ${c.photoCount}장")
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    askName = false
                    val p = picked
                    if (p != null) vm.assignTo(person.id, p) { onIdChanged(it) }
                    else vm.rename(person.id, text) { onIdChanged(it) }
                }) { Text("저장") }
            },
            dismissButton = { TextButton(onClick = { askName = false }) { Text("나중에") } }
        )
    }

    if (pickMerge) {
        AlertDialog(
            onDismissRequest = { pickMerge = false },
            title = { Text("누구와 같은 사람인가요?") },
            text = {
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(all.filter { it.id != person.id }, key = { it.id }) { other ->
                        Row(
                            Modifier.fillMaxWidth().clickable {
                                pickMerge = false
                                // keep the named one as the target
                                if (person.name != null && other.name == null) vm.merge(other.id, person.id)
                                else { vm.merge(person.id, other.id); onIdChanged(other.id) }
                            }.padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            FaceThumb(other.coverFaceId, vm, 44.dp)
                            Text("${other.name ?: "이름 없음"} · 사진 ${other.photoCount}장")
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { pickMerge = false }) { Text("취소") } }
        )
    }

    faceAction?.let { f ->
        AlertDialog(
            onDismissRequest = { faceAction = null },
            icon = { FaceThumb(f.id, vm, 96.dp, f) },
            title = { Text("이 얼굴을 ${person.name ?: "이 사람"}에서 뺄까요?") },
            text = { Text("빼낸 얼굴은 따로 '이름 없음' 사람이 돼요.") },
            confirmButton = { TextButton(onClick = { faceAction = null; vm.removeFace(f.id) }) { Text("빼기") } },
            dismissButton = { TextButton(onClick = { faceAction = null }) { Text("취소") } }
        )
    }
}
