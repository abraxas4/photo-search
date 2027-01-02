package com.photosearch.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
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
import androidx.compose.ui.draw.alpha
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
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalCoroutinesApi::class)
class PeopleViewModel(app: Application) : AndroidViewModel(app) {
    private val faces = FaceIndex.get(app)
    val people: StateFlow<List<PersonSummary>> =
        // v1.0.19: re-subscribe to the new DB instance after a restore.
        com.photosearch.data.PhotoDatabase.dbEpoch.flatMapLatest { ioDb { faces.observePeople() }.safeDb("people list") }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun facesOf(personId: Long) = com.photosearch.data.PhotoDatabase.dbEpoch.flatMapLatest { ioDb { faces.observeFaces(personId) }.safeDb("faces of person $personId") }

    fun rename(personId: Long, name: String, done: (Long) -> Unit = {}) = viewModelScope.launch(Dispatchers.IO) {
        try { val r = faces.rename(personId, name); withContext(Dispatchers.Main) { done(r) } } catch (e: Exception) { AppLogger.e("People", "rename failed", e) }
    }

    /** Unnamed cluster -> an existing person picked from the list (same result as typing that name). */
    fun assignTo(from: Long, into: PersonSummary, done: (Long) -> Unit = {}) = viewModelScope.launch(Dispatchers.IO) {
        try {
            AppLogger.i("People", "PERSON_ASSIGN_PICK: cluster $from assigned to existing person ${into.id} '${into.name}' from the name list")
            faces.merge(from, into.id)
            withContext(Dispatchers.Main) { done(into.id) }
        } catch (e: Exception) { AppLogger.e("People", "assign failed", e) }
    }

    fun merge(from: Long, into: Long) = viewModelScope.launch(Dispatchers.IO) {
        try { faces.merge(from, into) } catch (e: Exception) { AppLogger.e("People", "merge failed", e) }
    }

    /** v1.0.20: anchor count per named person (same rules as reclassify). */
    suspend fun anchorCounts(): Map<Long, Int> = withContext(Dispatchers.IO) { try { faces.anchorCountsByPerson() } catch (e: Exception) { AppLogger.e("People", "anchor count failed", e); emptyMap() } }

    /** v1.0.20: legacy confirmed faces for the re-check dialog. */
    suspend fun legacyFaces(): List<FaceIndex.LegacyConfirmedFace> = withContext(Dispatchers.IO) { try { faces.legacyConfirmedFaces() } catch (e: Exception) { AppLogger.e("People", "legacy list failed", e); emptyList() } }

    fun confirmFace(faceId: Long, done: () -> Unit = {}) = viewModelScope.launch(Dispatchers.IO) {
        try { faces.confirmFace(faceId); withContext(Dispatchers.Main) { done() } } catch (e: Exception) { AppLogger.e("People", "confirm failed", e) }
    }

    /** v1.0.16: merge preview after naming (replaces silent background auto-merge). */
    suspend fun planMergePreview(personId: Long) = withContext(Dispatchers.Default) { faces.planMergePreview(personId) }

    fun applyMergePreview(plan: FaceIndex.MergePreviewPlan, confirmedIds: Set<Long>, done: (Int) -> Unit) = viewModelScope.launch(Dispatchers.Default) {
        try {
            val n = faces.applyMergePreview(plan, confirmedIds)
            withContext(Dispatchers.Main) { done(n) }
        } catch (e: Exception) { AppLogger.e("People", "merge preview apply failed", e) }
    }

    /** v1.0.16: reclassify preview using only user-confirmed faces as references. */
    suspend fun planReclassify() = withContext(Dispatchers.Default) { faces.planReclassify() }

    fun applyReclassify(plan: FaceIndex.ReclassifyPlan, acceptedIds: Set<Long>, done: (Int) -> Unit) = viewModelScope.launch(Dispatchers.Default) {
        try {
            val n = faces.applyReclassify(plan, acceptedIds)
            withContext(Dispatchers.Main) { done(n) }
        } catch (e: Exception) { AppLogger.e("People", "reclassify apply failed", e) }
    }

    fun removeFace(faceId: Long) = viewModelScope.launch(Dispatchers.IO) {
        try { faces.removeFace(faceId) } catch (e: Exception) { AppLogger.e("People", "remove face failed", e) }
    }

    /** 빼기 preview (the face + look-alikes); computed off the main thread. */
    suspend fun planRemove(faceId: Long) = withContext(Dispatchers.Default) { faces.planRemove(faceId) }

    // ---- v1.0.25 face split ----
    suspend fun currentFacesForSelection(personId: Long) = withContext(Dispatchers.IO) { try { faces.facesForSelection(personId) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { AppLogger.e("People", "current faces read failed", e); null } }
    suspend fun saveAnchorBatchWithResult(personId: Long, ids: Set<Long>): YearSaveResult = withContext(Dispatchers.IO) {
        try { YearSaveResult(faces.saveAnchorBatch(personId, ids), ids.size) }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { AppLogger.e("People", "save anchors failed", e); YearSaveResult(0, ids.size, e.localizedMessage?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName) }
    }
    suspend fun splitFacesProtected(sourceId: Long, ids: Set<Long>, into: Long?, allowedConfirmed: Set<Long>) = withContext(Dispatchers.IO) { try { faces.splitFacesToNewPerson(sourceId, ids, into, allowedConfirmed) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { AppLogger.e("People", "split failed", e); null } }
    suspend fun facesForSelection(personId: Long) = withContext(Dispatchers.IO) { try { faces.facesForSelection(personId) } catch (e: Exception) { AppLogger.e("People", "selection list failed", e); emptyList() } }
    suspend fun splitFacesToNewPerson(sourceId: Long, ids: Set<Long>, into: Long? = null) = withContext(Dispatchers.IO) { try { faces.splitFacesToNewPerson(sourceId, ids, into) } catch (e: Exception) { AppLogger.e("People", "split failed", e); null } }
    suspend fun planSplitCleanup(sourceId: Long, targetId: Long?) = withContext(Dispatchers.Default) { try { faces.planSplitCleanup(sourceId, targetId) } catch (e: Exception) { AppLogger.e("People", "split cleanup plan failed", e); null } }
    suspend fun applySplitCleanup(plan: FaceIndex.SplitPlan, checked: Set<Long>) = withContext(Dispatchers.IO) { try { faces.applySplitCleanup(plan, checked) } catch (e: Exception) { AppLogger.e("People", "split cleanup apply failed", e); -3 } }
    suspend fun checkAnchorCandidates(personId: Long, ids: Set<Long>) = withContext(Dispatchers.Default) { try { faces.checkAnchorCandidates(personId, ids) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { AppLogger.e("People", "anchor check failed", e); null } }
    suspend fun anchorFacesByYear(personId: Long) = withContext(Dispatchers.IO) { try { faces.anchorFacesByYear(personId) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { AppLogger.e("People", "anchor faces by year failed", e); emptyList() } }
    suspend fun saveAnchorBatch(personId: Long, ids: Set<Long>) = withContext(Dispatchers.IO) { try { faces.saveAnchorBatch(personId, ids) } catch (e: Exception) { AppLogger.e("People", "save anchors failed", e); 0 } }
    suspend fun anchorSaveHistory(personId: Long) = withContext(Dispatchers.IO) { try { faces.anchorSaveHistory(personId) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { AppLogger.e("People", "anchor history failed", e); emptyList() } }
    suspend fun undoAnchorBatch(personId: Long, batchId: Long) = withContext(Dispatchers.IO) { try { faces.undoAnchorBatch(personId, batchId) } catch (e: Exception) { AppLogger.e("People", "undo anchor batch failed", e); 0 } }
    suspend fun lastAnchorBatch(personId: Long) = withContext(Dispatchers.IO) { try { faces.lastAnchorBatch(personId) } catch (e: Exception) { AppLogger.e("People", "last anchors failed", e); emptyList() } }
    suspend fun undoLastAnchorBatch(personId: Long) = withContext(Dispatchers.IO) { try { faces.undoLastAnchorBatch(personId) } catch (e: Exception) { AppLogger.e("People", "undo anchors failed", e); 0 } }
    suspend fun releaseAnchor(faceId: Long) = withContext(Dispatchers.IO) { try { faces.releaseAnchor(faceId) } catch (e: Exception) { AppLogger.e("People", "release anchor failed", e); false } }
    suspend fun planFragmentMerge(fragmentId: Long, targetId: Long) = withContext(Dispatchers.Default) { try { faces.planFragmentMerge(fragmentId, targetId) } catch (e: Exception) { AppLogger.e("People", "fragment merge plan failed", e); null } }
    suspend fun deleteBackup(file: java.io.File) = withContext(Dispatchers.IO) { com.photosearch.utils.DbBackup.deleteBackup(getApplication(), file) }

    suspend fun confirmAnchors(ids: Set<Long>) = withContext(Dispatchers.IO) { try { faces.confirmFacesAsAnchors(ids) } catch (e: Exception) { AppLogger.e("People", "confirm anchors failed", e); 0 } }
    suspend fun backupFolderBytes() = faces.backupFolderBytes()
    suspend fun planMultiSplit(sourceId: Long, ids: Set<Long>, detached: Set<Long>, onProgress: ((Float) -> Unit)? = null) = withContext(Dispatchers.Default) { try { faces.planMultiSplit(sourceId, ids, detached, onProgress) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { AppLogger.e("People", "multi split plan failed", e); null } }
    fun detachPreview(plan: FaceIndex.MultiSplitPlan, faceId: Long) = faces.detachPreview(plan, faceId)
    suspend fun detachMultiSplit(sourceId: Long, ids: Set<Long>, detached: Set<Long>) = withContext(Dispatchers.Default) { try { faces.detachMultiSplit(sourceId, ids, detached) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { AppLogger.e("People", "multi split detach failed", e); null } }
    suspend fun applyMultiSplit(sourceId: Long, groups: List<List<Long>>, included: Set<Long>, explicit: Set<Long>, youngConfirmed: Set<Long> = emptySet(), failure: FaceIndex.MultiMoveFailureReport? = null, existingTargetId: Long? = null) = withContext(Dispatchers.IO) { try { faces.applyMultiSplit(sourceId, groups, included, explicit, youngConfirmed, failure, existingTargetId) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { AppLogger.e("People", "multi split apply failed", e); null } }
    suspend fun planSimilarSplit(sourceId: Long, moveOpId: Long) = withContext(Dispatchers.Default) { try { faces.planSimilarSplit(sourceId, moveOpId) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { AppLogger.e("People", "similar split plan failed", e); null } }
    suspend fun applySimilarSplit(plan: FaceIndex.SimilarSplitPlan, checked: Set<Long>, shown: Set<Long>) = withContext(Dispatchers.IO) { try { faces.applySimilarSplit(plan, checked, shown) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { AppLogger.e("People", "similar split apply failed", e); -5 } }
    suspend fun multiSplitUndoHistory(sourceId: Long) = withContext(Dispatchers.IO) { try { faces.multiSplitUndoHistory(sourceId) } catch (e: Exception) { AppLogger.e("People", "multi split history failed", e); emptyList() } }
    suspend fun undoMultiSplit(sourceId: Long, opId: Long) = withContext(Dispatchers.IO) { try { faces.undoMultiSplit(sourceId, opId) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { AppLogger.e("People", "multi split undo failed", e); 0 } }
    suspend fun personCoverFaces() = withContext(Dispatchers.IO) { try { faces.personCoverFaces() } catch (e: Exception) { AppLogger.e("People", "cover faces failed", e); emptyMap() } }
    suspend fun latestMultiSplitMoveOp(sourceId: Long) = withContext(Dispatchers.IO) { try { faces.latestMultiSplitMoveOp(sourceId) } catch (e: Exception) { AppLogger.e("People", "latest multi split failed", e); null } }
    suspend fun singletonSplitPersonIds() = withContext(Dispatchers.IO) { try { faces.singletonSplitPersonIds() } catch (e: Exception) { AppLogger.e("People", "singleton list failed", e); emptySet() } }


    /** 정리 preview (faces that do not fit the person); computed off the main thread. */
    suspend fun planCleanup(personId: Long) = withContext(Dispatchers.Default) { faces.planCleanup(personId) }

    fun applyRemove(plan: FaceIndex.RemovePlan, kept: Set<Long>, done: () -> Unit) = viewModelScope.launch(Dispatchers.Default) {
        try {
            val ok = faces.applyRemove(plan, kept)
            withContext(Dispatchers.Main) { if (ok) done() else notifyBackupFailed() }
        } catch (e: Exception) { AppLogger.e("People", "remove failed", e) }
    }

    /** v1.0.26: look-alike removal where candidates started unchecked; only [checked] look-alikes are removed. */
    fun applyRemoveChecked(plan: FaceIndex.RemovePlan, checked: Set<Long>, done: () -> Unit) = viewModelScope.launch(Dispatchers.Default) {
        try {
            val ok = faces.applyRemove(plan, emptySet(), checkedLookalikes = checked)
            withContext(Dispatchers.Main) { if (ok) done() else notifyBackupFailed() }
        } catch (e: Exception) { AppLogger.e("People", "remove failed", e) }
    }

    var backupFailedNotice by androidx.compose.runtime.mutableStateOf(false)
    private fun notifyBackupFailed() { backupFailedNotice = true }

    fun learnedCount(personId: Long) = com.photosearch.data.PhotoDatabase.dbEpoch.flatMapLatest { ioDb { faces.observeRejectCount(personId) }.safeDb("learned count") }

    /**
     * v1.0.22: a DB read can fail (DatabaseBusyException while a restore swaps the DB or the DB is opening in the
     * background, or an open failure). Log it and emit nothing for this epoch instead of crashing the app;
     * dbEpoch.flatMapLatest re-subscribes on the next epoch.
     */
    /**
     * v1.0.22: create the Room flow (which calls getInstance()) on Dispatchers.IO, so the main thread never opens
     * the DB or waits for a background open (e.g. People screen right after an update while the pre-migration backup runs).
     */
    private fun <T> ioDb(block: () -> kotlinx.coroutines.flow.Flow<T>): kotlinx.coroutines.flow.Flow<T> =
        kotlinx.coroutines.flow.flow { emitAll(withContext(Dispatchers.IO) { block() }) }

    private fun <T> kotlinx.coroutines.flow.Flow<T>.safeDb(what: String): kotlinx.coroutines.flow.Flow<T> =
        this.catch { e -> AppLogger.w("People", "PEOPLE_DB_READ_FAILED: $what: ${e.javaClass.simpleName}: ${e.message}; waiting for the next DB epoch") }

    fun forgetLearned(personId: Long, done: (Int) -> Unit) = viewModelScope.launch(Dispatchers.IO) {
        try { val n = faces.forgetLearned(personId); withContext(Dispatchers.Main) { done(n) } } catch (e: Exception) { AppLogger.e("People", "forget failed", e) }
    }

    suspend fun rejectsForPerson(personId: Long) = withContext(Dispatchers.IO) { faces.rejectsForPerson(personId) }

    fun deleteReject(personId: Long, rejectId: Long, done: (Boolean) -> Unit) = viewModelScope.launch(Dispatchers.IO) {
        val ok = try { faces.deleteReject(personId, rejectId) } catch (e: Exception) { AppLogger.e("People", "deleteReject failed", e); false }
        withContext(Dispatchers.Main) { done(ok) }
    }

    fun listBackups(): List<java.io.File> = com.photosearch.utils.DbBackup.listBackups(getApplication())

    fun createManualBackup(done: (com.photosearch.utils.DbBackup.BackupResult) -> Unit) = viewModelScope.launch(Dispatchers.IO) {
        val res = com.photosearch.utils.DbBackup.createManualBackup(getApplication())
        withContext(Dispatchers.Main) { done(res) }
    }

    fun exportBackup(file: java.io.File, destUri: android.net.Uri, done: (Boolean) -> Unit) = viewModelScope.launch(Dispatchers.IO) {
        val ok = com.photosearch.utils.DbBackup.exportBackupToUri(getApplication(), file, destUri)
        withContext(Dispatchers.Main) { done(ok) }
    }

    fun importBackup(uri: android.net.Uri, done: (java.io.File?) -> Unit) = viewModelScope.launch(Dispatchers.IO) {
        val f = com.photosearch.utils.DbBackup.importBackupFromUri(getApplication(), uri)
        withContext(Dispatchers.Main) { done(f) }
    }

    fun restoreBackup(file: java.io.File, done: (Boolean) -> Unit) = viewModelScope.launch(Dispatchers.IO) {
        val ok = com.photosearch.utils.DbBackup.restoreBackup(getApplication(), file)
        withContext(Dispatchers.Main) { done(ok) }
    }

    suspend fun face(id: Long) = withContext(Dispatchers.IO) { try { faces.face(id) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { AppLogger.w("People", "PEOPLE_DB_READ_FAILED: face $id thumbnail: ${e.javaClass.simpleName}: ${e.message}"); null } }

    /** v1.0.23: off the main thread; on failure logs and returns null (no move dialog). */
    suspend fun planMove(faceId: Long, targetId: Long): FaceIndex.MovePlan? = withContext(Dispatchers.Default) {
        try { faces.planMove(faceId, targetId) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
            AppLogger.e("People", "PEOPLE_PLAN_MOVE_FAILED: face $faceId -> person $targetId: ${e.javaClass.simpleName}: ${e.message}", e); null
        }
    }

    fun applyMove(plan: FaceIndex.MovePlan, excluded: Set<Long>, learnExcluded: Boolean, done: () -> Unit) = viewModelScope.launch(Dispatchers.IO) {
        try { faces.applyMove(plan, excluded, learnExcluded = learnExcluded); withContext(Dispatchers.Main) { done() } } catch (e: Exception) { AppLogger.e("People", "move failed", e) }
    }
}

/** Existing named people for the "pick a name" list: unnamed excluded, sorted 가나다 (Korean collation). */
object PeoplePicker {
    /** Move targets: named people 가나다, then unnamed clusters (biggest first, the list order). */
    fun moveTargets(all: List<PersonSummary>, excludeId: Long): List<PersonSummary> =
        namedSorted(all, excludeId) + all.filter { it.id != excludeId && it.name.isNullOrBlank() && !it.isUnsorted }

    /** "자동 분류 안 됨" for the bucket of faces without eye landmarks, "이름 없음" for other unnamed people. */
    fun label(p: PersonSummary): String = p.name?.takeIf { it.isNotBlank() } ?: if (p.isUnsorted) "자동 분류 안 됨" else "이름 없음 ${p.id}"

    /** v1.0.25: label for a person known by id (unnamed persons are told apart by id). */
    fun labelOf(all: List<PersonSummary>, id: Long?, name: String?): String =
        name?.takeIf { it.isNotBlank() } ?: all.firstOrNull { it.id == id }?.let { label(it) } ?: if (id != null) "이름 없음 $id" else "이름 없음"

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
    val listState = androidx.compose.foundation.lazy.grid.rememberLazyGridState()
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val notify: (String) -> Unit = { msg -> scope.launch { snackbar.showSnackbar(msg) } }
    var mergePreview by remember { mutableStateOf<FaceIndex.MergePreviewPlan?>(null) }
    var reclassifyPlan by remember { mutableStateOf<FaceIndex.ReclassifyPlan?>(null) }
    var reclassifying by remember { mutableStateOf(false) }
    var showBackups by remember { mutableStateOf(false) }
    var anchorCounts by remember { mutableStateOf<Map<Long, Int>>(emptyMap()) }
    var singletonIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var showSingletons by remember { mutableStateOf(false) }
    LaunchedEffect(people) { singletonIds = vm.singletonSplitPersonIds() }
    var showLegacy by remember { mutableStateOf(false) }
    var legacyList by remember { mutableStateOf<List<FaceIndex.LegacyConfirmedFace>>(emptyList()) }
    var legacyRefresh by remember { mutableStateOf(0) }
    // v1.0.21: move / remove a legacy confirmed face directly from the re-check dialog
    var legacyMove by remember { mutableStateOf<FaceIndex.LegacyConfirmedFace?>(null) }
    var legacyMovePlan by remember { mutableStateOf<FaceIndex.MovePlan?>(null) }
    var legacyRemovePlan by remember { mutableStateOf<FaceIndex.RemovePlan?>(null) }
    LaunchedEffect(people, legacyRefresh) { anchorCounts = vm.anchorCounts() }
    var backupsRefreshKey by remember { mutableStateOf(0) }
    var confirmRestore by remember { mutableStateOf<java.io.File?>(null) }
    var confirmDeleteBackup by remember { mutableStateOf<java.io.File?>(null) }
    confirmDeleteBackup?.let { f ->
        DeleteBackupDialog(f, onCancel = { confirmDeleteBackup = null }, onDelete = {
            confirmDeleteBackup = null
            scope.launch {
                val ok = vm.deleteBackup(f)
                backupsRefreshKey++
                notify(if (ok) "백업을 지웠어요" else "백업을 지우지 못했어요. 로그를 확인해 주세요")
            }
        })
    }
    var restoreFailureNotice by remember { mutableStateOf<String?>(null) }
    restoreFailureNotice?.let { msg ->
        AlertDialog(
            onDismissRequest = { restoreFailureNotice = null },
            title = { Text("복원 실패") },
            text = { Text(msg) },
            confirmButton = { TextButton(onClick = { restoreFailureNotice = null; backupsRefreshKey++ }) { Text("확인") } }
        )
    }
    var pendingExportFile by remember { mutableStateOf<java.io.File?>(null) }
    var warnExport by remember { mutableStateOf(false) }
    var confirmImportRestore by remember { mutableStateOf<java.io.File?>(null) }
    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { srcUri ->
        if (srcUri != null) {
            vm.importBackup(srcUri) { f ->
                backupsRefreshKey++
                if (f != null) confirmImportRestore = f else notify("가져온 파일이 백업 검사를 통과하지 못했어요. 로그를 확인해 주세요.")
            }
        }
    }
    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/x-sqlite3")
    ) { destUri ->
        val src = pendingExportFile
        pendingExportFile = null
        if (destUri != null && src != null) {
            vm.exportBackup(src, destUri) { ok ->
                notify(if (ok) "백업을 외부 위치로 내보냈어요" else "백업 내보내기에 실패했어요")
            }
        }
    }

    val requestMergePreview: (Long) -> Unit = { personId ->
        scope.launch {
            val plan = vm.planMergePreview(personId)
            if (plan != null && plan.candidates.isNotEmpty()) {
                mergePreview = plan
            }
        }
    }

    val openSummary = openPerson?.let { pid -> people.firstOrNull { it.id == pid } }
    if (openPerson != null && openSummary == null) {
        LaunchedEffect(openPerson) { openPerson = null }
    }

    if (openSummary != null) {
        PersonDetailScreen(
            person = openSummary,
            all = people,
            vm = vm,
            snackbar = snackbar,
            notify = notify,
            onRequestMergePreview = requestMergePreview,
            onBack = { openPerson = null }
        )
    } else {
        Scaffold(snackbarHost = { SnackbarHost(snackbar) }, topBar = {
            TopAppBar(
                title = { Text("People (${people.size})") },
                navigationIcon = { IconButton(onClick = onBackClick) { Icon(Icons.Default.ArrowBack, contentDescription = "Back") } },
                actions = {
                    TextButton(onClick = {
                        scope.launch { legacyList = vm.legacyFaces(); showLegacy = true }
                    }) { Text("이전 확인 점검") }
                    TextButton(onClick = { showBackups = true }) { Text("백업") }
                    TextButton(enabled = !reclassifying, onClick = {
                        reclassifying = true
                        scope.launch {
                            val plan = vm.planReclassify()
                            reclassifying = false
                            if (plan.confirmedAnchorsCount == 0 && plan.deferredMovesNoAnchor == 0) {
                                notify("확인된 기준 얼굴이 없어요. 각 사람 화면에서 얼굴을 눌러 '본인 맞음'을 먼저 지정해 주세요.")
                            } else if (plan.changes.isEmpty() && plan.deferredMovesNoAnchor == 0) {
                                notify("변경할 얼굴이 없어요 (기준 얼굴 ${plan.confirmedAnchorsCount}개)")
                            } else {
                                reclassifyPlan = plan
                            }
                        }
                    }) { Text(if (reclassifying) "계산 중…" else "재분류") }
                }
            )
        }) { padding ->
            if (people.isEmpty()) {
                Box(Modifier.fillMaxSize().padding(padding).padding(24.dp), contentAlignment = Alignment.Center) {
                    Text("아직 찾은 얼굴이 없어요. 'Index Now'(전체 다시 인덱싱)를 하면 모든 사진에서 얼굴을 찾고, 새 사진은 자동으로 찾아요.")
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(104.dp),
                    state = listState,
                    modifier = Modifier.fillMaxSize().padding(padding),
                    contentPadding = PaddingValues(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    val shownPeople = people.filter { it.id !in singletonIds }
                    items(shownPeople, key = { it.id }) { p ->
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.clickable { openPerson = p.id }
                        ) {
                            FaceThumb(p.coverFaceId, vm, 88.dp)
                            Text(PeoplePicker.label(p), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (p.name == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface)
                            Text("사진 ${p.photoCount}장", style = MaterialTheme.typography.bodySmall)
                            if (p.name != null && !p.isUnsorted && anchorCounts[p.id] == 0) {
                                Text("기준 얼굴 없음", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                    val singles = people.filter { it.id in singletonIds }
                    if (singles.isNotEmpty()) {
                        item(span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) }) {
                            TextButton(onClick = { showSingletons = !showSingletons }) {
                                Text(if (showSingletons) "혼자인 얼굴 ${singles.size}명 접기" else "혼자인 얼굴 ${singles.size}명 펼치기")
                            }
                        }
                        if (showSingletons) items(singles, key = { "single-${it.id}" }) { p ->
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier.clickable { openPerson = p.id }
                            ) {
                                FaceThumb(p.coverFaceId, vm, 88.dp)
                                Text(PeoplePicker.label(p), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text("사진 ${p.photoCount}장", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        }
    }

    // v1.0.17: Merge preview dialog — defaults to UNCHECKED, lowest similarity (most suspicious) at top.
    mergePreview?.let { mp ->
        MergePreviewDialog(mp, vm, notify, onDismiss = { mergePreview = null })
    }

    // v1.0.18: Reclassify preview dialog — defaults ALL proposals (moves & unassigns) to UNCHECKED, shows deferred moves for unanchored persons.
    reclassifyPlan?.let { rp ->
        val defaultUnchecked = remember(rp) { rp.changes.map { it.faceId }.toSet() }
        var unchecked by remember(rp) { mutableStateOf(defaultUnchecked) }
        val acceptedIds = rp.changes.map { it.faceId }.filter { it !in unchecked }.toSet()
        val anchorSummary = remember(rp) { rp.anchorsPerPerson.values.joinToString(", ") { "${it.first} ${it.second}개" } }
        AlertDialog(
            onDismissRequest = { reclassifyPlan = null },
            title = { Text("재분류 미리보기 (${rp.changes.size}개)") },
            text = {
                Column {
                    Text("기준 얼굴 ${rp.confirmedAnchorsCount}개(${rp.peopleWithAnchors}명)로 계산했어요. 적용 전에 DB를 안전 백업합니다.")
                    if (anchorSummary.isNotBlank()) {
                        Text("사람별 기준: $anchorSummary", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (rp.skippedNoAnchor > 0 || rp.peopleWithAnchors < 2) {
                        Text("확인된 기준 얼굴이 없는 사람(${rp.skippedNoAnchor}명)으로는 얼굴이 옮겨지지 않아요. 섞인 두 사람 모두 '본인 맞음'을 먼저 지정해 주세요.", style = MaterialTheme.typography.bodySmall)
                    }
                    if (rp.legacyAnchorsExcluded > 0) {
                        Text("이전 버전에서 확인된 얼굴 ${rp.legacyAnchorsExcluded}개는 기준에서 제외했어요. 위의 '이전 확인 점검'에서 다시 확인해 주세요.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                    if (rp.deferredMovesNoAnchor > 0) {
                        val namesHint = if (rp.deferredNoAnchorNames.isNotEmpty()) " (${rp.deferredNoAnchorNames.joinToString(", ")})" else ""
                        Text("재색인에서 보류된 이동 ${rp.deferredMovesNoAnchor}건이 기준 얼굴 없는 인물에 남아 있어요$namesHint. 해당 인물의 얼굴에서 '본인 맞음'을 지정하면 제안에 표시돼요.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    }
                    if (rp.vetoedByReject > 0) Text("'아님' 기억 때문에 제안하지 않은 얼굴 ${rp.vetoedByReject}개. 잘못된 '아님' 기억이 있으면 인물 화면의 '점검/비우기'에서 정리하세요.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    Text("모든 이동·분리 제안은 기본 해제되어 있어요. 확인한 항목만 체크하세요.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(8.dp))
                    LazyColumn(Modifier.heightIn(max = 320.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(rp.changes, key = { it.faceId }) { ch ->
                            val checked = ch.faceId !in unchecked
                            Row(
                                Modifier.fillMaxWidth().clickable {
                                    unchecked = if (checked) unchecked + ch.faceId else unchecked - ch.faceId
                                }.alpha(if (checked) 1f else 0.4f),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Checkbox(checked = checked, onCheckedChange = {
                                    unchecked = if (it) unchecked - ch.faceId else unchecked + ch.faceId
                                })
                                FaceThumb(ch.faceId, vm, 40.dp)
                                Column(Modifier.weight(1f)) {
                                    Text("${PeoplePicker.labelOf(people, ch.fromPersonId, ch.fromName)} → ${if (ch.toPersonId == null) "미분류" else PeoplePicker.labelOf(people, ch.toPersonId, ch.toName)}", style = MaterialTheme.typography.bodyMedium)
                                    Text("유사도 ${"%.2f".format(ch.sim)}${if (ch.isDeferredMove) " · 재색인 보류 이동" else ""}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = acceptedIds.isNotEmpty(), onClick = {
                    reclassifyPlan = null
                    vm.applyReclassify(rp, acceptedIds) { n ->
                        when (n) {
                            -1 -> notify("재색인이 실행되어 미리보기가 오래되었어요. 다시 계산해 주세요.")
                            -2 -> notify("DB 백업에 실패해 재분류를 중단했어요. 저장 공간을 확인해 주세요.")
                            else -> notify("${n}개 얼굴을 재분류했어요")
                        }
                    }
                }) { Text("${acceptedIds.size}개 적용") }
            },
            dismissButton = { TextButton(onClick = { reclassifyPlan = null }) { Text("취소") } }
        )
    }

    if (showLegacy) {
        AlertDialog(
            onDismissRequest = { showLegacy = false },
            title = { Text("이전 버전 확인 얼굴 점검 (${legacyList.size}개)") },
            text = {
                Column {
                    Text("예전 버전에서 '확인'으로 넘어온 얼굴이에요. 다시 확인하기 전에는 재분류 기준으로 쓰지 않아요. 본인이 맞으면 '본인 맞음'을 누르세요.", style = MaterialTheme.typography.bodySmall)
                    if (vm.backupFailedNotice) Text("DB 백업에 실패해서 아무것도 바꾸지 않았어요. 로그를 확인해 주세요.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                    if (legacyList.isEmpty()) Text("다시 확인할 이전 확인 얼굴이 없어요.", style = MaterialTheme.typography.bodySmall)
                    LazyColumn(Modifier.heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(legacyList, key = { it.faceId }) { lf ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FaceThumb(lf.faceId, vm, 48.dp)
                                Text((lf.personName?.takeIf { it.isNotBlank() } ?: "이름 없음 ${lf.personId}") + if (lf.orphaned) " (다시 검출 안 됨)" else "", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                                Column(horizontalAlignment = Alignment.End) {
                                    TextButton(onClick = {
                                        vm.confirmFace(lf.faceId) {
                                            legacyList = legacyList.filter { it.faceId != lf.faceId }
                                            legacyRefresh++
                                        }
                                    }) { Text("본인 맞음") }
                                    Row {
                                        TextButton(onClick = { legacyMove = lf }) { Text("옮기기") }
                                        TextButton(onClick = {
                                            scope.launch { legacyRemovePlan = vm.planRemove(lf.faceId) }
                                        }) { Text("빼기") }
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showLegacy = false }) { Text("닫기") } }
        )
    }

    legacyMove?.let { lf ->
        val targets = remember(people, lf.personId) { PeoplePicker.moveTargets(people, lf.personId) }
        AlertDialog(
            onDismissRequest = { legacyMove = null },
            icon = { FaceThumb(lf.faceId, vm, 72.dp) },
            title = { Text("누구로 옮길까요?") },
            text = {
                if (targets.isEmpty()) Text("옮길 다른 사람이 없어요.", style = MaterialTheme.typography.bodySmall)
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(targets, key = { it.id }) { t ->
                        Row(
                            Modifier.fillMaxWidth().clickable {
                                legacyMove = null
                                scope.launch { legacyMovePlan = vm.planMove(lf.faceId, t.id) }
                            }.padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            FaceThumb(t.coverFaceId, vm, 40.dp)
                            Text("${PeoplePicker.label(t)} · 사진 ${t.photoCount}장")
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { legacyMove = null }) { Text("취소") } }
        )
    }

    legacyMovePlan?.let { mp ->
        val along = mp.moves.filter { !it.picked }
        // v1.0.22: move-along faces are shown as thumbnails and start UNCHECKED (like the merge preview);
        // only faces the user taps are moved along with the picked face.
        var checkedAlong by remember(mp) { mutableStateOf(emptySet<Long>()) }
        AlertDialog(
            onDismissRequest = { legacyMovePlan = null },
            title = { Text("이 얼굴을 옮길까요?") },
            text = {
                Column {
                    Text(if (along.isNotEmpty()) "고른 얼굴과 닮은 얼굴 ${along.size}개가 있어요. 같이 옮길 얼굴만 눌러 선택하세요. 선택하지 않은 얼굴은 그대로 남아요." else "고른 얼굴을 옮기고 '본인 맞음'으로 저장해요.")
                    Spacer(Modifier.height(8.dp))
                    LazyVerticalGrid(columns = GridCells.Adaptive(56.dp), modifier = Modifier.heightIn(max = 300.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        items(mp.moves, key = { it.faceId }) { m ->
                            val on = m.picked || m.faceId in checkedAlong
                            Box(Modifier.clickable(enabled = !m.picked) {
                                checkedAlong = if (m.faceId in checkedAlong) checkedAlong - m.faceId else checkedAlong + m.faceId
                            }.alpha(if (on) 1f else 0.4f)) {
                                FaceThumb(m.faceId, vm, 52.dp)
                                Text(if (m.picked) "선택" else if (on) "같이" else "안 옮김", Modifier.align(Alignment.BottomCenter),
                                    color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    legacyMovePlan = null
                    val excluded = along.map { it.faceId }.filter { it !in checkedAlong }.toSet()
                    AppLogger.i("People", "FACE_LEGACY_MOVE_PREVIEW: picked ${mp.pickedFaceId}, move-along ${along.size} shown, ${checkedAlong.size} checked by user, ${excluded.size} not moved")
                    vm.applyMove(mp, excluded, learnExcluded = false) {
                        scope.launch { legacyList = vm.legacyFaces(); legacyRefresh++ }
                        notify(if (checkedAlong.isEmpty()) "고른 얼굴만 옮겼어요" else "${checkedAlong.size + 1}개 옮겼어요")
                    }
                }) { Text(if (checkedAlong.isEmpty()) "이것만 옮기기" else "${checkedAlong.size + 1}개 옮기기") }
            },
            dismissButton = { TextButton(onClick = { legacyMovePlan = null }) { Text("취소") } }
        )
    }

    legacyRemovePlan?.let { rp ->
        AlertDialog(
            onDismissRequest = { legacyRemovePlan = null },
            title = { Text("이 얼굴을 뺄까요?") },
            text = { Text("이 얼굴만 이 사람에서 빼서 따로 '이름 없음' 사람으로 떼어내요.") },
            confirmButton = {
                TextButton(onClick = {
                    legacyRemovePlan = null
                    vm.applyRemove(rp.copy(removes = rp.removes.filter { it.picked }), emptySet()) {
                        scope.launch { legacyList = vm.legacyFaces(); legacyRefresh++ }
                        notify("뺐어요")
                    }
                }) { Text("빼기") }
            },
            dismissButton = { TextButton(onClick = { legacyRemovePlan = null }) { Text("취소") } }
        )
    }

    if (showBackups) {
        val backups = remember(showBackups, backupsRefreshKey) { vm.listBackups() }
        AlertDialog(
            onDismissRequest = { showBackups = false },
            title = { Text("DB 백업 목록 (${backups.size}개)") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("앱 삭제 시 내부 백업도 지워집니다. 중요한 백업은 '내보내기'로 외부 폴더에 보관하세요.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("내보낸 백업 파일은 암호화되지 않아요. 얼굴 정보와 사진 속 글자(OCR)가 그대로 들어 있으니 안전한 곳에만 보관하세요.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    Text("전체 용량: ${backupSize(backups.sumOf { it.length() })}", style = MaterialTheme.typography.bodyMedium)
                    Text("편집 전 자동 백업은 최근 ${com.photosearch.utils.Limits.FACE_EDIT_BACKUP_KEEP}개와 날마다 처음 만든 백업을 보관해요. 직접 만든 백업, 가져온 백업, 업데이트·복원 전 백업은 자동으로 지우지 않아요.", style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = { importLauncher.launch(arrayOf("*/*")) }) { Text("외부 백업 가져오기") }
                    if (backups.isEmpty()) {
                        Text("저장된 DB 백업이 없어요. 아래 '지금 백업'으로 만들거나 마이그레이션·재분류 시 자동 생성돼요.")
                    } else {
                        LazyColumn(Modifier.heightIn(max = 280.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(backups, key = { it.name }) { f ->
                                Row(
                                    Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(f.name, style = MaterialTheme.typography.bodySmall)
                                        Text(backupSize(f.length()), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        TextButton(onClick = { confirmDeleteBackup = f }) { Text("삭제") }
                                    }
                                    TextButton(onClick = {
                                        pendingExportFile = f
                                        warnExport = true
                                    }) { Text("내보내기") }
                                    TextButton(onClick = { showBackups = false; confirmRestore = f }) { Text("복원") }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    vm.createManualBackup { res ->
                        backupsRefreshKey++
                        when (res) {
                            is com.photosearch.utils.DbBackup.BackupResult.Success -> notify("백업을 만들었어요 (${res.file.name})")
                            is com.photosearch.utils.DbBackup.BackupResult.Failed -> notify("백업 실패: ${res.reason}")
                            else -> notify("백업할 데이터가 아직 없어요")
                        }
                    }
                }) { Text("지금 백업") }
            },
            dismissButton = { TextButton(onClick = { showBackups = false }) { Text("닫기") } }
        )
    }

    if (warnExport) {
        AlertDialog(
            onDismissRequest = { warnExport = false; pendingExportFile = null },
            title = { Text("암호화되지 않은 백업") },
            text = { Text("내보내는 백업은 암호화되지 않아요. 얼굴 데이터와 사진에서 읽은 글자가 그대로 들어 있어요. 계속할까요?") },
            confirmButton = {
                TextButton(onClick = {
                    warnExport = false
                    val f = pendingExportFile
                    com.photosearch.utils.AppLogger.i("People", "FACE_DB_BACKUP_EXPORT_UNENCRYPTED_WARNED: user confirmed export of ${f?.name}")
                    if (f != null) exportLauncher.launch(f.name)
                }) { Text("내보내기") }
            },
            dismissButton = { TextButton(onClick = { warnExport = false; pendingExportFile = null }) { Text("취소") } }
        )
    }

    confirmImportRestore?.let { file ->
        AlertDialog(
            onDismissRequest = { confirmImportRestore = null },
            title = { Text("가져온 백업으로 복원할까요?") },
            text = { Text("'${file.name}' 검사를 통과했어요. 지금 복원하지 않으면 백업 목록에 남아 있어요.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmImportRestore = null
                    vm.restoreBackup(file) { ok ->
                        if (!ok && com.photosearch.utils.DbBackup.lastRestoreFailureMessage != null) restoreFailureNotice = com.photosearch.utils.DbBackup.lastRestoreFailureMessage
                        else notify(if (ok) "가져온 백업으로 복원했어요" else "복원에 실패했어요. 로그를 확인해 주세요.")
                    }
                }) { Text("복원") }
            },
            dismissButton = { TextButton(onClick = { confirmImportRestore = null }) { Text("나중에") } }
        )
    }

    confirmRestore?.let { file ->
        AlertDialog(
            onDismissRequest = { confirmRestore = null },
            title = { Text("백업으로 복원할까요?") },
            text = { Text("'${file.name}' 시점으로 얼굴·검색 DB를 되돌려요. 현재 DB는 안전 사본으로 먼저 보관합니다. 복원 후 앱을 다시 열면 반영돼요.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmRestore = null
                    vm.restoreBackup(file) { ok ->
                        if (!ok && com.photosearch.utils.DbBackup.lastRestoreFailureMessage != null) restoreFailureNotice = com.photosearch.utils.DbBackup.lastRestoreFailureMessage
                        else notify(if (ok) "DB를 복원했어요. 앱을 다시 실행해 주세요." else "백업 복원에 실패했어요. 로그를 확인해 주세요.")
                    }
                }) { Text("복원") }
            },
            dismissButton = { TextButton(onClick = { confirmRestore = null }) { Text("취소") } }
        )
    }
    BackupDialogsHost(vm)
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun PersonDetailScreen(
    person: PersonSummary,
    all: List<PersonSummary>,
    vm: PeopleViewModel,
    snackbar: SnackbarHostState,
    notify: (String) -> Unit,
    onRequestMergePreview: (Long) -> Unit,
    onBack: () -> Unit
) {
    val afterAssign: (Long, String) -> Unit = { newId, msg -> notify(msg); if (newId != person.id) onBack() }
    val faceGrid = androidx.compose.foundation.lazy.grid.rememberLazyGridState()
    val scope = rememberCoroutineScope()
    var moveFace by remember { mutableStateOf<FaceEntity?>(null) }
    var plan by remember { mutableStateOf<FaceIndex.MovePlan?>(null) }
    var removePlan by remember { mutableStateOf<FaceIndex.RemovePlan?>(null) }
    var checking by remember { mutableStateOf(false) }
    var askForget by remember { mutableStateOf(false) }
    // v1.0.25 face split
    var selecting by remember { mutableStateOf(false) }
    var splitChoice by remember { mutableStateOf(false) }
    var pickSplitTarget by remember { mutableStateOf(false) }
    var splitPreview by remember { mutableStateOf<FaceIndex.SplitPlan?>(null) }
    var splitBusy by remember { mutableStateOf(false) }
    var createdPerson by remember { mutableStateOf<Long?>(null) }
    var splitPreviewRefresh by remember { mutableStateOf(0) }
    val faces by remember(person.id) { vm.facesOf(person.id) }.collectAsState(initial = emptyList())
    val learned by remember(person.id) { vm.learnedCount(person.id) }.collectAsState(initial = 0)
    var askName by remember(person.id) { mutableStateOf(person.name == null && !person.isUnsorted) }
    var pickMerge by remember { mutableStateOf(false) }
    var faceAction by remember { mutableStateOf<FaceEntity?>(null) }
    var undoAnchors by remember { mutableStateOf<FaceIndex.AnchorBatchInfo?>(null) }
    var showAnchorHistory by remember { mutableStateOf(false) }
    var showAnchorByYear by remember(person.id) { mutableStateOf(false) }
    var anchorHistoryRefresh by remember { mutableStateOf(0) }
    var fragmentMerge by remember { mutableStateOf<FaceIndex.MergePreviewPlan?>(null) }
    var multiDone by remember { mutableStateOf<FaceIndex.MultiSplitResult?>(null) }
    var similarPlan by remember { mutableStateOf<FaceIndex.SimilarSplitPlan?>(null) }
    var multiUndoRefresh by remember { mutableStateOf(0) }
    var showMultiUndo by remember { mutableStateOf(false) }

    Scaffold(snackbarHost = { SnackbarHost(snackbar) }, topBar = {
        TopAppBar(
            title = { Text(PeoplePicker.label(person)) },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, contentDescription = "Back") } },
            actions = { if (!person.isUnsorted) IconButton(onClick = { askName = true }) { Icon(Icons.Default.Edit, contentDescription = "이름") } }
        )
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                FaceThumb(person.coverFaceId, vm, 64.dp)
                Column {
                    Text("사진 ${person.photoCount}장 · 얼굴 ${person.faceCount}개")
                    if (!person.isUnsorted) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { askName = true }) { Text(if (person.name == null) "이름 붙이기" else "이름 바꾸기") }
                        OutlinedButton(onClick = { pickMerge = true }) { Text("다른 사람과 합치기") }
                    }
                }
            }
            if (person.isUnsorted) {
                Text("눈 위치를 못 찾은 얼굴(주로 옆얼굴)이에요. 정확하지 않아서 자동으로 사람에 넣지 않아요. 아는 얼굴은 눌러서 그 사람으로 옮기세요.", style = MaterialTheme.typography.bodySmall)
            } else {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(enabled = !checking, onClick = {
                        checking = true
                        scope.launch {
                            checking = false
                            splitChoice = true
                        }
                    }) { Text(if (checking) "확인 중…" else "안 맞는 얼굴 정리") }
                    OutlinedButton(onClick = { selecting = true }) { Text("여러 얼굴 선택") }
                    if (learned > 0) {
                        Text("아님 기억 ${learned}개", style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { askForget = true }) { Text("점검/비우기") }
                    }
                }
                Text("잘못 들어간 얼굴은 눌러서 옮기거나 빼세요. '본인 맞음'으로 확인한 얼굴은 재분류 기준으로 쓰여요.", style = MaterialTheme.typography.bodySmall)
                val undoHistory by produceState(initialValue = emptyList<FaceIndex.AnchorBatchInfo>(), person.id, faces, anchorHistoryRefresh) { value = vm.anchorSaveHistory(person.id) }
                if (!person.isUnsorted) Column {
                    TextButton(onClick = { showAnchorByYear = true }) { Text("연도별로 기준 얼굴 저장") }
                    if (undoHistory.isNotEmpty()) TextButton(onClick = { showAnchorHistory = true }) { Text("최근 기준 저장 취소 (기록 ${undoHistory.size}회)") }
                    val multiUndo by produceState(initialValue = emptyList<FaceIndex.MultiUndoInfo>(), person.id, faces, multiUndoRefresh) { value = vm.multiSplitUndoHistory(person.id) }
                    if (multiUndo.isNotEmpty()) TextButton(onClick = { showMultiUndo = true }) { Text("최근 얼굴 나누기 취소 (기록 ${multiUndo.size}회)") }
                    if (multiUndo.any { it.kind == "move" }) TextButton(onClick = {
                        scope.launch {
                            val op = vm.latestMultiSplitMoveOp(person.id)
                            if (op == null) notify("다시 찾을 얼굴 나누기 기록이 없어요")
                            else {
                                val sp = vm.planSimilarSplit(person.id, op)
                                if (sp == null) notify("비슷한 얼굴을 찾지 못했어요. 로그를 확인해 주세요")
                                else similarPlan = sp
                            }
                        }
                    }) { Text("비슷한 얼굴 다시 찾기") }
                }
            }
            LazyVerticalGrid(columns = GridCells.Adaptive(80.dp), state = faceGrid, horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(faces, key = { it.id }) { f ->
                    Box(Modifier.combinedClickable(onClick = { faceAction = f }, onLongClick = { if (!person.isUnsorted) selecting = true })) {
                        FaceThumb(f.id, vm, 76.dp, f)
                        if (f.confirmed == 1) {
                            Text("확인", Modifier.align(Alignment.BottomCenter), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        }
    }

    if (askName) {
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
                    if (p != null) {
                        vm.assignTo(person.id, p) { newId ->
                            afterAssign(newId, "${p.name}(으)로 합침")
                            onRequestMergePreview(newId)
                        }
                    } else {
                        val n = text.trim()
                        vm.rename(person.id, text) { newId ->
                            afterAssign(newId, if (n.isEmpty()) "이름 지움" else "'$n' 저장")
                            if (n.isNotEmpty()) onRequestMergePreview(newId)
                        }
                    }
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
                    items(all.filter { it.id != person.id && !it.isUnsorted }, key = { it.id }) { other ->
                        Row(
                            Modifier.fillMaxWidth().clickable {
                                pickMerge = false
                                if (person.name != null && other.name == null) { vm.merge(other.id, person.id); notify("합침") }
                                else { vm.merge(person.id, other.id); afterAssign(other.id, "${PeoplePicker.label(other)}(으)로 합침") }
                            }.padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            FaceThumb(other.coverFaceId, vm, 44.dp)
                            Text("${PeoplePicker.label(other)} · 사진 ${other.photoCount}장")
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
            title = { Text("이 얼굴을 어떻게 할까요?") },
            text = {
                Text(if (person.isUnsorted) "아는 얼굴이면 그 사람으로 옮기세요."
                else "다른 사람으로 옮기면 비슷한 얼굴도 같이 옮길지 먼저 보여드려요. '빼기'는 따로 '이름 없음' 사람으로 떼어내요. '본인 맞음'은 재분류 기준 얼굴로 저장해요.")
            },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    if (!person.isUnsorted && f.confirmed == 0) {
                        TextButton(onClick = {
                            faceAction = null
                            vm.confirmFace(f.id) { notify("기준 얼굴로 확인했어요") }
                        }) { Text("본인 맞음 (기준 저장)") }
                    }
                    if (!person.isUnsorted && f.confirmed == 1) {
                        TextButton(onClick = {
                            faceAction = null
                            scope.launch {
                                if (vm.releaseAnchor(f.id)) notify("기준 얼굴에서 해제했어요. 이 얼굴은 이 사람에 그대로 있어요")
                                else notify("기준을 해제하지 못했어요")
                            }
                        }) { Text("기준 해제") }
                    }
                    Row {
                        TextButton(onClick = { faceAction = null; moveFace = f }) { Text("다른 사람으로 옮기기") }
                        if (!person.isUnsorted) TextButton(onClick = {
                            faceAction = null
                            scope.launch {
                                val p = vm.planRemove(f.id) ?: return@launch
                                if (p.removes.size == 1) vm.applyRemove(p, emptySet()) { notify("뺐어요. 닮은 얼굴은 이 사람에 다시 안 넣어요") }
                                else removePlan = p
                            }
                        }) { Text("빼기") }
                    }
                }
            },
            dismissButton = { TextButton(onClick = { faceAction = null }) { Text("취소") } }
        )
    }

    moveFace?.let { f ->
        val targets = remember(all, person.id) { PeoplePicker.moveTargets(all, person.id) }
        AlertDialog(
            onDismissRequest = { moveFace = null },
            icon = { FaceThumb(f.id, vm, 72.dp, f) },
            title = { Text("누구로 옮길까요?") },
            text = {
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(targets, key = { it.id }) { t ->
                        Row(
                            Modifier.fillMaxWidth().clickable {
                                moveFace = null
                                scope.launch { plan = vm.planMove(f.id, t.id) }
                            }.padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            FaceThumb(t.coverFaceId, vm, 40.dp)
                            Text("${PeoplePicker.label(t)} · 사진 ${t.photoCount}장")
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { moveFace = null }) { Text("취소") } }
        )
    }

    if (splitChoice) {
        AlertDialog(
            onDismissRequest = { splitChoice = false },
            title = { Text("안 맞는 얼굴 정리") },
            text = { Text("'${PeoplePicker.label(person)}${subjectParticle(PeoplePicker.label(person))} 아닌 얼굴을 모두 고르기'를 누르면 ${PeoplePicker.label(person)}${subjectParticle(PeoplePicker.label(person))} 아닌 얼굴을 모두 고를 수 있어요. 여러 아이가 섞여도 괜찮아요. ${PeoplePicker.label(person)} 얼굴과 ${PeoplePicker.label(person)}의 어릴 때일 수 있는 얼굴은 고르지 마세요. 기준 얼굴로 전체를 확인하면 다른 인물의 '본인 맞음' 얼굴과 비교해 확실히 다른 사람인 얼굴만 보여 줘요. 결과는 모두 선택 해제 상태로 보여 주고, 체크한 얼굴만 옮겨요.") },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    TextButton(onClick = { splitChoice = false; selecting = true }) { Text("${PeoplePicker.label(person)}${subjectParticle(PeoplePicker.label(person))} 아닌 얼굴을 모두 고르기 (여러 얼굴 선택)") }
                    if (all.any { it.id != person.id && !it.isUnsorted && it.name.isNullOrBlank() }) TextButton(onClick = { splitChoice = false; pickSplitTarget = true }) { Text("이미 나눈 이름 없는 인물로 찾기") }
                    TextButton(onClick = {
                        splitChoice = false
                        scope.launch {
                            val p = vm.planSplitCleanup(person.id, null)
                            if (p == null) notify("정리 확인에 실패했어요. 로그를 확인해 주세요") else splitPreview = p
                        }
                    }) { Text("기준 얼굴로 전체 확인") }
                }
            },
            dismissButton = { TextButton(onClick = { splitChoice = false }) { Text("취소") } }
        )
    }

    if (pickSplitTarget) {
        AlertDialog(
            onDismissRequest = { pickSplitTarget = false },
            title = { Text("어느 아이의 얼굴을 찾을까요?") },
            text = {
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    items(all.filter { it.id != person.id && !it.isUnsorted && it.name.isNullOrBlank() }, key = { it.id }) { t ->
                        Row(Modifier.fillMaxWidth().clickable {
                            pickSplitTarget = false
                            scope.launch { splitPreview = vm.planSplitCleanup(person.id, t.id) }
                        }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            FaceThumb(t.coverFaceId, vm, 40.dp)
                            Text("${PeoplePicker.label(t)} · 사진 ${t.photoCount}장")
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { pickSplitTarget = false }) { Text("취소") } }
        )
    }

    if (selecting) {
        FaceSelectScreen(
            person = person, vm = vm, onCancel = { selecting = false },
            unnamedTargets = all.filter { it.id != person.id && !it.isUnsorted && it.name.isNullOrBlank() },
            onMultiApplied = { r ->
                selecting = false
                notify("${r.moved}개를 닮은 얼굴끼리 나눠 옮겼어요 (묶음 ${r.groups}개, 혼자인 얼굴 ${r.singletons}명) · 백업 폴더 ${mb(r.backupBytes)}")
                multiDone = r
                multiUndoRefresh++
            },
            onAddExistingApplied = { r, target ->
                selecting = false
                notify("${r.moved}개를 ${PeoplePicker.label(target)}에 추가했어요 · 백업 폴더 ${mb(r.backupBytes)} · '최근 얼굴 나누기 취소'로 되돌릴 수 있어요" + if (r.skipped > 0) " · ${r.skipped}개는 옮기지 않았어요" else "")
                createdPerson = target.id
                multiUndoRefresh++
            },
            onProtectedMove = { ids, into, allowedConfirmed ->
                selecting = false
                scope.launch {
                    val r = vm.splitFacesProtected(person.id, ids, into, allowedConfirmed)
                    val skippedFaces = ids.size - (r?.moved ?: 0)
                    if (r == null) notify("옮기지 못했어요 (백업 실패 또는 얼굴 상태 변경). 로그를 확인해 주세요")
                    else {
                        notify("${r.moved}개를 이름 없음 ${r.newPersonId}(으)로 옮겼어요 · 백업 폴더 ${mb(r.backupBytes)}" + if (skippedFaces > 0) " · ${skippedFaces}개는 상태가 바뀌어 옮기지 않았어요" else "")
                        createdPerson = r.newPersonId
                    }
                }
            },
            onNewPerson = { ids ->
                selecting = false
                scope.launch {
                    val r = vm.splitFacesToNewPerson(person.id, ids)
                    if (r == null) notify("새 인물로 옮기지 못했어요 (백업 실패 등). 로그를 확인해 주세요")
                    else { notify("${r.moved}개를 이름 없음 ${r.newPersonId}(으)로 옮겼어요 · 백업 폴더 ${mb(r.backupBytes)}"); createdPerson = r.newPersonId }
                }
            },
            onSaveAnchors = { ids ->
                selecting = false
                scope.launch {
                    val result = vm.saveAnchorBatchWithResult(person.id, ids)
                    if (result.success) AppLogger.i("People", "FACE_ANCHOR_SELECTION_SAVED: person ${person.id}: ${result.saved} of ${ids.size} saved")
                    else AppLogger.w("People", "FACE_ANCHOR_SELECTION_SAVE_FAILED: person ${person.id}: saved ${result.saved} of ${ids.size}")
                    notify(result.message())
                }
            },
            onAddToExisting = { ids, into ->
                selecting = false
                scope.launch {
                    val r = vm.splitFacesToNewPerson(person.id, ids, into)
                    if (r == null) notify("옮기지 못했어요. 로그를 확인해 주세요")
                    else { notify("${r.moved}개를 이름 없음 ${r.newPersonId}에 추가했어요 · 백업 폴더 ${mb(r.backupBytes)}"); createdPerson = r.newPersonId }
                }
            }
        )
    }

    multiDone?.let { done ->
        AlertDialog(
            onDismissRequest = { multiDone = null },
            title = { Text("나눠서 옮겼어요") },
            text = { Text("${done.moved}개를 옮겼어요. ${PeoplePicker.label(person)}에 남은 비슷한 얼굴을 찾아볼까요? 옮긴 얼굴은 기준 얼굴로 저장되지 않아요.") },
            confirmButton = {
                TextButton(onClick = {
                    multiDone = null
                    scope.launch {
                        val sp = vm.planSimilarSplit(person.id, done.opId)
                        if (sp == null) notify("비슷한 얼굴을 찾지 못했어요. 로그를 확인해 주세요")
                        else similarPlan = sp
                    }
                }) { Text("비슷한 얼굴도 빼기") }
            },
            dismissButton = { TextButton(onClick = { multiDone = null }) { Text("나중에") } }
        )
    }

    similarPlan?.let { sp ->
        SimilarSplitScreen(
            sourceLabel = PeoplePicker.label(person),
            plan = sp,
            vm = vm,
            onCancel = { similarPlan = null },
            onApply = { checked, shown ->
                similarPlan = null
                scope.launch {
                    val n = vm.applySimilarSplit(sp, checked, shown)
                    multiUndoRefresh++
                    notify(when {
                        n >= 0 -> "${n}개 옮겼어요"
                        n == -2 -> "백업에 실패해서 옮기지 않았어요"
                        n == -3 -> "${PeoplePicker.label(person)}의 기준 얼굴이 없어서 옮기지 않았어요. 먼저 기준 얼굴을 저장해 주세요"
                        n == -1 -> "사진 분석이 다시 실행되어 옮기지 않았어요. 다시 확인해 주세요"
                        n == -5 -> "옮기지 못했어요. 로그를 확인해 주세요"
                        else -> "옮기지 못했어요. 다시 확인해 주세요"
                    })
                }
            }
        )
    }

    if (showMultiUndo) {
        val history by produceState(initialValue = emptyList<FaceIndex.MultiUndoInfo>(), person.id, multiUndoRefresh) { value = vm.multiSplitUndoHistory(person.id) }
        AlertDialog(
            onDismissRequest = { showMultiUndo = false },
            title = { Text("최근 얼굴 나누기 취소") },
            text = {
                Column {
                    Text("가장 최근 작업부터 취소할 수 있어요. 취소하면 옮긴 얼굴이 돌아오고, 그때 기억한 '아님'도 지워져요.", style = MaterialTheme.typography.bodySmall)
                    val firstUndoable = history.firstOrNull { !it.nothingToUndo }?.opId
                    history.forEach { h ->
                        val label = when (h.kind) { "similar" -> "비슷한 얼굴 옮기기"; "add_existing" -> "이전 아이에게 추가"; else -> "고른 얼굴 나누기" }
                        TextButton(enabled = h.opId == firstUndoable, onClick = {
                            showMultiUndo = false
                            scope.launch {
                                val n = vm.undoMultiSplit(person.id, h.opId)
                                multiUndoRefresh++
                                notify(when {
                                    n > 0 -> "${n}개를 되돌렸어요"
                                    n == -2 -> "백업에 실패해서 되돌리지 않았어요"
                                    n == -4 -> "더 최근 작업부터 취소해 주세요"
                                    else -> "되돌리지 못했어요. 로그를 확인해 주세요"
                                })
                            }
                        }) {
                            Text("$label · 얼굴 ${h.faces}개" + when {
                                h.nothingToUndo -> " · 되돌릴 얼굴이 없어 건너뜀"
                                h.opId == firstUndoable -> {
                                    val skipped = history.takeWhile { it.opId != h.opId }.count { it.nothingToUndo }
                                    if (skipped > 0) " · 최근 작업 $skipped 개는 되돌릴 얼굴이 없어 건너뜀" else ""
                                }
                                else -> " (최근 작업 먼저)"
                            })
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showMultiUndo = false }) { Text("닫기") } }
        )
    }

    createdPerson?.let { nid ->
        AlertDialog(
            onDismissRequest = { createdPerson = null },
            title = { Text("이름 없음 $nid") },
            text = { Text("고른 얼굴을 '이름 없음 $nid'(으)로 옮겼어요. ${PeoplePicker.label(person)}에 남은 이 아이의 얼굴을 찾아볼까요?") },
            confirmButton = {
                TextButton(onClick = {
                    createdPerson = null
                    scope.launch { splitPreview = vm.planSplitCleanup(person.id, nid) }
                }) { Text("${PeoplePicker.label(person)}에 남은 이 아이의 얼굴 찾기") }
            },
            dismissButton = { TextButton(onClick = { createdPerson = null }) { Text("나중에") } }
        )
    }

    splitPreview?.let { sp ->
        key(splitPreviewRefresh) {
        SplitPreviewScreen(
            plan = sp, sourceLabel = PeoplePicker.label(person),
            targetLabel = sp.targetId?.let { tid -> all.firstOrNull { it.id == tid }?.let { PeoplePicker.label(it) } ?: "이름 없음 $tid" },
            destLabels = all.associate { it.id to PeoplePicker.label(it) },
            destCovers = all.associate { it.id to it.coverFaceId },
            vm = vm,
            onCancel = { splitPreview = null },
            onMergeFragment = { fid ->
                val tid = sp.targetId
                if (tid != null) scope.launch {
                    val mp = vm.planFragmentMerge(fid, tid)
                    if (mp == null || mp.candidates.isEmpty()) notify("합칠 얼굴을 불러오지 못했어요")
                    else fragmentMerge = mp
                }
            },
            onConfirmSource = { fid -> scope.launch { vm.confirmAnchors(setOf(fid)); notify("${PeoplePicker.label(person)} 기준 얼굴로 저장했어요") } },
            onApply = { checked ->
                splitPreview = null
                scope.launch {
                    val n = vm.applySplitCleanup(sp, checked)
                    val size = vm.backupFolderBytes()
                    notify(when {
                        n >= 0 -> "${n}개 옮겼어요 · 백업 폴더 ${mb(size)}"
                        n == -2 -> "백업에 실패해서 옮기지 않았어요"
                        else -> "옮기지 못했어요. 다시 확인해 주세요"
                    })
                }
            }
        )
        }
    }

    fragmentMerge?.let { mp ->
        MergePreviewDialog(mp, vm, notify, onDismiss = { fragmentMerge = null }, onApplied = { n ->
            val sp = splitPreview
            if (n > 0 && sp != null) scope.launch {
                splitPreview = vm.planSplitCleanup(sp.sourceId, sp.targetId)
                splitPreviewRefresh++
            }
        })
    }

    if (showAnchorByYear) {
        AnchorByYearScreen(person.id, PeoplePicker.label(person), vm, onClose = { showAnchorByYear = false; anchorHistoryRefresh++ })
    }
    if (showAnchorHistory) {
        val history by produceState(initialValue = emptyList<FaceIndex.AnchorBatchInfo>(), person.id, anchorHistoryRefresh) { value = vm.anchorSaveHistory(person.id) }
        AlertDialog(
            onDismissRequest = { showAnchorHistory = false },
            title = { Text("최근 기준 저장 기록") },
            text = {
                Column {
                    Text("취소할 저장을 고르세요. 최근 저장이 위에 있어요.")
                    LazyColumn(Modifier.heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(history, key = { it.id }) { h ->
                            Column(Modifier.fillMaxWidth().clickable { showAnchorHistory = false; undoAnchors = h }.padding(vertical = 4.dp)) {
                                val whenText = if (h.savedAt > 0L) java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.KOREA).format(java.util.Date(h.savedAt)) else "이전 저장"
                                Text("$whenText · ${h.faceIds.size}개 취소 가능", style = MaterialTheme.typography.bodyMedium)
                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    for (id in h.faceIds.take(5)) FaceThumb(id, vm, 44.dp)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showAnchorHistory = false }) { Text("닫기") } }
        )
    }
    undoAnchors?.let { batch ->
        val ids = batch.faceIds
        AlertDialog(
            onDismissRequest = { undoAnchors = null },
            title = { Text("이 기준 저장을 취소할까요?") },
            text = {
                Column {
                    Text("아래 얼굴을 저장하기 전 상태로 되돌려요. 얼굴은 ${PeoplePicker.label(person)}에 그대로 남고, '아님'으로 기억하지 않아요.")
                    LazyVerticalGrid(columns = GridCells.Adaptive(64.dp), modifier = Modifier.heightIn(max = 280.dp)) {
                        items(ids, key = { it }) { id -> FaceThumb(id, vm, 60.dp) }
                    }
                }
            },
            confirmButton = { TextButton(onClick = {
                undoAnchors = null
                scope.launch {
                    val n = vm.undoAnchorBatch(person.id, batch.id)
                    anchorHistoryRefresh++
                    notify("${n}개 얼굴을 기준 저장 전 상태로 되돌렸어요")
                }
            }) { Text("기준 저장 취소") } },
            dismissButton = { TextButton(onClick = { undoAnchors = null }) { Text("닫기") } }
        )
    }

    removePlan?.let { rp ->
        // v1.0.26: look-alike candidates start UNCHECKED; only checked ones are removed.
        var checked by remember(rp) { mutableStateOf(emptySet<Long>()) }
        val going = rp.removes.filter { it.picked || it.faceId in checked }
        val goingPhotos = going.map { it.photoUri }.distinct().size
        AlertDialog(
            onDismissRequest = { removePlan = null },
            title = { Text(if (rp.isCleanup) "안 맞는 얼굴 ${rp.removes.size}개" else "닮은 얼굴 ${rp.removes.size - 1}개도 같이 뺄까요?") },
            text = {
                Column {
                    Text(if (rp.isCleanup) "이 사람의 다른 얼굴들과 덜 닮은 얼굴이에요(덜 닮은 순). 이 사람이 맞는 얼굴은 눌러서 남기세요. 뺀 얼굴은 더 닮은 사람에게 가거나 '이름 없음'이 돼요."
                        else "고른 얼굴과 닮은 얼굴이에요. 처음에는 모두 선택 해제예요. 같이 뺄 얼굴만 눌러서 체크하세요.")
                    Text("뺀 얼굴(고른 얼굴과 체크한 얼굴)만 기억해서, 앞으로 닮은 얼굴은 이 사람에 자동으로 넣지 않아요. 적용 전에 DB를 백업해요.", style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(8.dp))
                    LazyVerticalGrid(columns = GridCells.Adaptive(56.dp), modifier = Modifier.heightIn(max = 300.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        items(rp.removes, key = { it.faceId }) { r ->
                            val on = r.faceId in checked
                            Box(Modifier.clickable(enabled = !r.picked) {
                                checked = if (on) checked - r.faceId else checked + r.faceId
                            }.alpha(if (r.picked || on) 1f else 0.45f)) {
                                FaceThumb(r.faceId, vm, 52.dp)
                                if (on) Text("뺄 얼굴", Modifier.align(Alignment.Center), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                                if (r.picked) Text("선택", Modifier.align(Alignment.BottomCenter), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Row {
                    if (!rp.isCleanup) TextButton(onClick = {
                        removePlan = null
                        vm.applyRemove(rp.copy(removes = rp.removes.filter { it.picked }), emptySet()) { notify("고른 얼굴만 뺐어요") }
                    }) { Text("이것만") }
                    TextButton(enabled = going.isNotEmpty(), onClick = {
                        removePlan = null
                        val ck = checked
                        AppLogger.i("People", "FACE_REMOVE_PREVIEW: 빼기 person ${rp.personId}: ${rp.removes.size - 1} look-alikes proposed, ${ck.size} checked, ${going.size} out (started unchecked)")
                        vm.applyRemoveChecked(rp, ck) { notify("${going.size}개 뺐어요 (사진 ${goingPhotos}장)") }
                    }) { Text("${going.size}개 빼기") }
                }
            },
            dismissButton = { TextButton(onClick = { removePlan = null }) { Text("취소") } }
        )
    }

    if (askForget) {
        var rejects by remember(askForget, learned) { mutableStateOf<List<com.photosearch.data.FaceRejectEntity>?>(null) }
        LaunchedEffect(askForget, learned) { rejects = vm.rejectsForPerson(person.id) }
        AlertDialog(
            onDismissRequest = { askForget = false },
            title = { Text("'아님' 기억 점검 (${learned}개)") },
            text = {
                Column {
                    Text("이 사람에 대해 기억 중인 '아님' 얼굴이에요. 이전 버전에서 잘못 기억된 항목은 얼굴을 보고 하나씩 지울 수 있어요. 모두 비우면 현재 얼굴은 그대로 두고 '아님' 기억만 초기화합니다.")
                    Spacer(Modifier.height(8.dp))
                    val list = rejects
                    if (list == null) {
                        Text("불러오는 중…", style = MaterialTheme.typography.bodySmall)
                    } else if (list.isEmpty()) {
                        Text("기억 중인 '아님' 얼굴이 없어요.", style = MaterialTheme.typography.bodySmall)
                    } else {
                        LazyVerticalGrid(
                            columns = GridCells.Adaptive(64.dp), modifier = Modifier.heightIn(max = 320.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            items(list, key = { it.id }) { r ->
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    FaceThumb(r.faceId, vm, 56.dp)
                                    TextButton(onClick = {
                                        vm.deleteReject(person.id, r.id) { ok ->
                                            notify(if (ok) "'아님' 기억 1개를 지웠어요" else "지우지 못했어요")
                                        }
                                    }) { Text("지우기", style = MaterialTheme.typography.labelSmall) }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { askForget = false; vm.forgetLearned(person.id) { notify("${it}개 '아님' 기억을 비웠어요") } }) { Text("모두 비우기") } },
            dismissButton = { TextButton(onClick = { askForget = false }) { Text("닫기") } }
        )
    }

    plan?.let { pl ->
        val targetName = all.firstOrNull { it.id == pl.targetId }?.let { PeoplePicker.label(it) } ?: "이름 없음 ${pl.targetId}"
        var excluded by remember(pl) { mutableStateOf(emptySet<Long>()) }
        val moving = pl.moves.filter { it.picked || it.faceId !in excluded }
        val movingPhotos = moving.map { it.photoUri }.distinct().size
        AlertDialog(
            onDismissRequest = { plan = null },
            title = { Text("${movingPhotos}장이 같이 옮겨집니다") },
            text = {
                Column {
                    Text("${PeoplePicker.label(person)} → $targetName: 고른 얼굴 1개 + 더 닮은 얼굴 ${moving.size - 1}개 (사진 ${movingPhotos}장)")
                    if (pl.moves.size > 1) Text("아닌 얼굴은 눌러서 빼세요. 뺀 얼굴은 그대로 남아요.", style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(8.dp))
                    LazyVerticalGrid(columns = GridCells.Adaptive(56.dp), modifier = Modifier.heightIn(max = 300.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        items(pl.moves, key = { it.faceId }) { m ->
                            val out = m.faceId in excluded
                            Box(Modifier.clickable(enabled = !m.picked) {
                                excluded = if (out) excluded - m.faceId else excluded + m.faceId
                            }.alpha(if (out) 0.3f else 1f)) {
                                FaceThumb(m.faceId, vm, 52.dp)
                                if (out) Text("빼기", Modifier.align(Alignment.Center), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                                if (m.picked) Text("선택", Modifier.align(Alignment.BottomCenter), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    plan = null
                    val ex = excluded
                    AppLogger.i("People", "FACE_REASSIGN_PREVIEW: ${pl.moves.size} proposed, ${ex.size} excluded, ${moving.size} confirmed")
                    vm.applyMove(pl, ex, learnExcluded = true) { notify("${targetName}로 ${movingPhotos}장 옮김") }
                }) { Text("옮기기") }
            },
            dismissButton = { TextButton(onClick = { plan = null }) { Text("취소") } }
        )
    }
}


@Composable
fun MergePreviewDialog(mp: FaceIndex.MergePreviewPlan, vm: PeopleViewModel, notify: (String) -> Unit, onDismiss: () -> Unit, onApplied: (Int) -> Unit = {}) {
        var checked by remember(mp) { mutableStateOf(emptySet<Long>()) }
        val allIds = remember(mp) { mp.candidates.map { it.faceId }.toSet() }
        AlertDialog(
            onDismissRequest = { onDismiss() },
            title = { Text("'${mp.targetName}' 닮은 얼굴 ${mp.candidates.size}개 확인") },
            text = {
                Column {
                    Text("의심스러운 얼굴이 위에 있어요. 합칠 얼굴만 눌러 선택하세요. 선택하지 않은 얼굴은 '아님'으로 학습되지 않아요.")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { checked = allIds }) { Text("전체 선택") }
                        TextButton(onClick = { checked = emptySet() }) { Text("전체 해제") }
                    }
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(56.dp),
                        modifier = Modifier.heightIn(max = 300.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        items(mp.candidates, key = { it.faceId }) { c ->
                            val selected = c.faceId in checked
                            Box(Modifier.clickable {
                                checked = if (selected) checked - c.faceId else checked + c.faceId
                            }.alpha(if (selected) 1f else 0.45f)) {
                                FaceThumb(c.faceId, vm, 52.dp)
                                Text(
                                    if (selected) "선택" else "%.2f".format(c.sim),
                                    Modifier.align(Alignment.BottomCenter),
                                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = checked.isNotEmpty(), onClick = {
                    onDismiss()
                    vm.applyMergePreview(mp, checked) { n ->
                        if (n == -2) notify("DB 백업에 실패해서 합치지 않았어요")
                        else if (n < 0) notify("재색인이 실행되어 미리보기가 오래되었어요. 다시 열어 주세요.")
                        else { notify("'${mp.targetName}'에 ${n}개 합쳤어요"); onApplied(n) }
                    }
                }) { Text("${checked.size}개 합치기") }
            },
            dismissButton = { TextButton(onClick = { onDismiss() }) { Text("건너뛰기") } }
        )
}
