package com.photosearch.ui

import android.app.Application
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.photosearch.data.FaceEntity
import com.photosearch.data.PersonSummary
import com.photosearch.faces.FaceIndex
import com.photosearch.utils.AppLogger
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive

fun mb(bytes: Long): String = String.format(java.util.Locale.US, "%.1f MB", bytes / 1048576.0)

/** v1.0.25: full-screen multi-select of one person's faces. Photos where this person has 2+ faces come first. */
@OptIn(ExperimentalFoundationApi::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun FaceSelectScreen(
    person: PersonSummary,
    vm: PeopleViewModel,
    onCancel: () -> Unit,
    onNewPerson: (Set<Long>) -> Unit,
    onAddToExisting: (Set<Long>, Long) -> Unit,
    onSaveAnchors: (Set<Long>) -> Unit,
    unnamedTargets: List<PersonSummary>,
    onProtectedMove: ((Set<Long>, Long?, Set<Long>) -> Unit)? = null,
    onMultiApplied: ((FaceIndex.MultiSplitResult) -> Unit)? = null,
    onAddExistingApplied: ((FaceIndex.MultiSplitResult, PersonSummary) -> Unit)? = null
) {
    var ordered by remember(person.id) { mutableStateOf<List<FaceEntity>?>(null) }
    var selected by remember(person.id) { mutableStateOf(emptySet<Long>()) }
    var zoom by remember { mutableStateOf<FaceEntity?>(null) }
    var pickExisting by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<Pair<Set<Long>, Long?>?>(null) }
    var multi by remember { mutableStateOf<Set<Long>?>(null) }
    var multiDetached by remember { mutableStateOf(emptySet<Long>()) }
    var multiExcluded by remember { mutableStateOf<Set<Long>?>(null) }
    var multiExplicit by remember { mutableStateOf(emptySet<Long>()) }
    var multiReselected by remember { mutableStateOf(emptySet<Long>()) }
    var multiReasons by remember { mutableStateOf(emptyMap<Long, String>()) }
    var multiWarned by remember { mutableStateOf(emptySet<Long>()) }
    var confirmAnchors by remember { mutableStateOf<Set<Long>?>(null) }
    val selectScope = rememberCoroutineScope()
    var selectionNotice by remember(person.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(person.id) { ordered = vm.facesForSelection(person.id) }
    fun backToSelection(excluded: Set<Long>, flow: String) {
        val dropped = selected.intersect(excluded)
        selected = restoreSelectionAfterConfirmation(selected, excluded, flow)
        selectionNotice = if (dropped.isNotEmpty()) "확인 화면에서 뺀 얼굴 ${dropped.size}개는 선택을 해제했어요. 다시 넣으려면 직접 눌러 선택하세요." else null
        selectScope.launch {
            val current = vm.currentFacesForSelection(person.id)
            if (current != null) ordered = current
        }
    }
    Dialog(onDismissRequest = onCancel, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().padding(12.dp)) {
                Text("${PeoplePicker.label(person)}${subjectParticle(PeoplePicker.label(person))} 아닌 얼굴을 모두 고르세요 (여러 아이가 섞여도 괜찮아요)", style = MaterialTheme.typography.titleMedium)
                Text("${PeoplePicker.label(person)} 얼굴은 고르지 마세요 · ${PeoplePicker.label(person)}의 어릴 때일 수 있으면 고르지 마세요 · 고른 얼굴은 닮은 얼굴끼리 자동으로 나눠요 (${selected.size}개 선택)", style = MaterialTheme.typography.bodyMedium)
                Text("한 사진에 이 폴더로 분류된 얼굴이 2개 이상이면 먼저 보여요. 길게 누르면 크게 봐요. 모르는 얼굴은 모두 골라도 괜찮아요.", style = MaterialTheme.typography.bodySmall)
                selectionNotice?.let { Text(it, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall) }
                Spacer(Modifier.height(8.dp))
                val list = ordered
                if (list == null) Text("불러오는 중…")
                else LazyVerticalGrid(columns = GridCells.Adaptive(80.dp), modifier = Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(list, key = { it.id }) { f ->
                        val on = f.id in selected
                        Column {
                        Box(
                            Modifier.combinedClickable(
                                onClick = {
                                    if (on) selected = selected - f.id
                                    else {
                                        selected = selected + f.id
                                        val prev = multiExcluded
                                        if (prev != null && f.id in prev) {
                                            multiReselected = multiReselected + f.id
                                            if (f.id in multiWarned) AppLogger.i("People", "FACE_MULTI_SPLIT_WARNED_KEPT_EXCLUDED: source ${person.id} face ${f.id} reselected on the selection screen; ${multiReasons[f.id]}; remains excluded until the user taps '포함' on the confirmation screen")
                                            else AppLogger.i("People", "FACE_MULTI_SPLIT_RESELECTED: face ${f.id} was excluded on the confirmation screen and reselected; it will be included on the confirmation screen")
                                        }
                                    }
                                },
                                onLongClick = { zoom = f }
                            ).alpha(if (on) 1f else 0.75f)
                        ) {
                            FaceThumb(f.id, vm, 76.dp, f)
                            if (on) Text("✓", Modifier.align(Alignment.TopEnd).background(MaterialTheme.colorScheme.primaryContainer), color = MaterialTheme.colorScheme.primary)
                        }
                        val reason = multiReasons[f.id]
                        if (reason != null && (!on || f.id in multiWarned)) {
                            val warned = f.id in multiWarned
                            Text(
                                (if (on) "⚠ " else "선택 해제: ") + reason + (if (on && warned) " · 확인 화면에서 '포함'을 눌러야 포함돼요" else ""),
                                color = if (warned) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSecondaryContainer,
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.width(76.dp).background(if (warned) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer).padding(2.dp)
                            )
                        }
                        }
                    }
                }
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onCancel) { Text("취소") }
                    if (unnamedTargets.isNotEmpty()) TextButton(enabled = selected.isNotEmpty(), onClick = { pickExisting = true }) { Text("이전에 빼낸 다른 아이에게 추가") }
                    Button(enabled = selected.isNotEmpty(), onClick = { multi = selected }) { Text("고른 얼굴을 닮은 얼굴끼리 나눠 옮기기 (${selected.size}개)") }
                }
            }
        }
    }
    zoom?.let { f ->
        FaceZoomDialog(f, vm, sourceLabel = null, onConfirmSource = null, onDismiss = { zoom = null })
    }
    confirmAnchors?.let { ids ->
        val chosen = (ordered ?: emptyList()).filter { it.id in ids }
        AnchorConfirmScreen(
            personId = person.id, label = PeoplePicker.label(person), faces = chosen, vm = vm,
            onBack = { excluded -> backToSelection(excluded, "anchor-save"); confirmAnchors = null },
            onConfirm = { finalIds -> confirmAnchors = null; onSaveAnchors(finalIds) }
        )
    }
    multi?.let { ids ->
        MultiSplitConfirmScreen(
            sourcePersonId = person.id,
            sourceLabel = PeoplePicker.label(person),
            faceIds = ids,
            vm = vm,
            initialDetached = multiDetached,
            initialExcluded = multiExcluded,
            initialExplicit = multiExplicit,
            reselected = multiReselected,
            onBackDetails = { reasons, warned ->
                multiReasons = reasons
                multiWarned = warned
            },
            onBack = { excluded, detached, explicit ->
                multiDetached = detached
                multiExplicit = explicit
                multiExcluded = excluded
                multiReselected = emptySet()
                backToSelection(excluded, "multi-split")
                multi = null
            },
            onApplied = { r -> multi = null; onMultiApplied?.invoke(r) }
        )
    }
    confirm?.let { (ids, into) ->
        val target = unnamedTargets.firstOrNull { it.id == into }
        if (target != null) {
            MultiSplitConfirmScreen(
                sourcePersonId = person.id,
                sourceLabel = PeoplePicker.label(person),
                faceIds = ids,
                vm = vm,
                initialDetached = multiDetached,
                initialExcluded = multiExcluded,
                initialExplicit = multiExplicit,
                reselected = multiReselected,
                targetPersonId = target.id,
                targetLabel = PeoplePicker.label(target),
                onBackDetails = { reasons, warned ->
                    multiReasons = reasons
                    multiWarned = warned
                },
                onBack = { excluded, detached, explicit ->
                    multiDetached = detached
                    multiExplicit = explicit
                    multiExcluded = excluded
                    multiReselected = emptySet()
                    backToSelection(excluded, "add-existing")
                    confirm = null
                },
                onApplied = { r -> confirm = null; onAddExistingApplied?.invoke(r, target) }
            )
        } else {
            LaunchedEffect(confirm) {
                AppLogger.w("People", "FACE_ADD_EXISTING_TARGET_CHANGED: source ${person.id} target $into is no longer available; returned to selection")
                selectionNotice = FaceIndex.MultiMoveFailure.TARGET_CHANGED.message
                confirm = null
            }
        }
    }
    if (pickExisting) {
        AlertDialog(
            onDismissRequest = { pickExisting = false },
            title = { Text("이전에 빼낸 다른 아이 중 누구에게 추가할까요?") },
            text = {
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    items(unnamedTargets, key = { it.id }) { t ->
                        Row(Modifier.fillMaxWidth().combinedClickable(onClick = { pickExisting = false; confirm = selected to t.id }).padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            FaceThumb(t.coverFaceId, vm, 40.dp)
                            Text("${PeoplePicker.label(t)} · 사진 ${t.photoCount}장")
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { pickExisting = false }) { Text("취소") } }
        )
    }
}

/** Long-press zoom. In previews the only extra action is the separate "맞음" button (long-press itself only zooms). */
@Composable
fun FaceZoomDialog(face: FaceEntity, vm: PeopleViewModel, sourceLabel: String?, onConfirmSource: (() -> Unit)?, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        text = { Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { FaceThumb(face.id, vm, 260.dp, face) } },
        confirmButton = {
            Row {
                if (onConfirmSource != null && sourceLabel != null) TextButton(onClick = { onConfirmSource(); onDismiss() }) { Text("$sourceLabel 맞음") }
                TextButton(onClick = onDismiss) { Text("닫기") }
            }
        }
    )
}

/** v1.0.25: full-screen preview of split / cleanup candidates. Everything starts UNCHECKED; only checked faces move. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SplitPreviewScreen(
    plan: FaceIndex.SplitPlan,
    sourceLabel: String,
    targetLabel: String?,
    vm: PeopleViewModel,
    onApply: (Set<Long>) -> Unit,
    onConfirmSource: (Long) -> Unit,
    onCancel: () -> Unit,
    destLabels: Map<Long, String> = emptyMap(),
    destCovers: Map<Long, Long> = emptyMap(),
    onMergeFragment: ((Long) -> Unit)? = null
) {
    var checked by remember(plan) { mutableStateOf(emptySet<Long>()) }
    var zoom by remember { mutableStateOf<FaceIndex.SplitCandidate?>(null) }
    var zoomFace by remember { mutableStateOf<Long?>(null) }
    val all = plan.proposed + plan.notInAnchors + plan.ambiguous
    Dialog(onDismissRequest = onCancel, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().padding(12.dp)) {
                Text(if (targetLabel != null) "$sourceLabel → $targetLabel: 같은 아이로 보이는 얼굴" else "$sourceLabel: 다른 인물이 확실히 더 닮은 얼굴", style = MaterialTheme.typography.titleMedium)
                val years = plan.anchorYears.entries.joinToString(", ") { "${it.key}년 ${it.value}개" } + if (plan.unknownYearAnchors > 0) ", 연도 모름 ${plan.unknownYearAnchors}개" else ""
                Text("$sourceLabel 기준 얼굴 ${plan.sourceAnchorCount}개" + (if (targetLabel != null) ", $targetLabel 기준 얼굴 ${plan.targetAnchorCount}개" else "") + (if (years.isNotBlank()) " · 기준 얼굴 촬영 연도: $years" else ""), style = MaterialTheme.typography.bodySmall)
                if (plan.missingYears.isNotEmpty()) {
                    Text("기준 얼굴이 없는 시기: ${plan.missingYears.joinToString(", ") { "${it}년" }}. 이 시기의 $sourceLabel 얼굴이 잘못 나올 수 있으니 확인하세요.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                Text("처음에는 모두 선택 해제예요. 체크한 얼굴만 옮겨요. 길게 누르면 크게 봐요.", style = MaterialTheme.typography.bodySmall)
                if (plan.needsSourceAnchors) Text("$sourceLabel 의 '본인 맞음' 기준 얼굴이 없어요. 확실한 얼굴을 눌러 '본인 맞음'으로 저장한 뒤 다시 해 주세요.", color = MaterialTheme.colorScheme.error)
                if (plan.needsTargetAnchors) Text("대상 인물에 기준 얼굴이 없어요.", color = MaterialTheme.colorScheme.error)
                val hintMax = com.photosearch.utils.Limits.FACE_MERGE_HINT_DISPLAY_NAMES
                var showAllHints by remember(plan) { mutableStateOf(false) }
                LaunchedEffect(plan) {
                    if (plan.similarUnnamed.size > hintMax) AppLogger.i("People", "FACE_MERGE_HINT_DISPLAY: " + plan.similarUnnamed.size + " similar unnamed persons; showing first " + hintMax)
                }
                if (plan.similarUnnamed.isNotEmpty()) Text("같은 아이일 수도, 닮은 다른 아이일 수도 있는 이름 없는 인물이 있어요: " +
                    plan.similarUnnamed.take(hintMax).joinToString(", ") { "이름 없음 $it" } +
                    (if (plan.similarUnnamed.size > hintMax) " 외 ${plan.similarUnnamed.size - hintMax}명" else "") +
                    ". 먼저 합칠까요? (얼굴을 꼭 확인하세요)", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)

                if (plan.similarUnnamed.isNotEmpty() && onMergeFragment != null) {
                    LazyColumn(Modifier.heightIn(max = 132.dp)) {
                        items(if (showAllHints) plan.similarUnnamed else plan.similarUnnamed.take(hintMax), key = { "merge-$it" }) { fid ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                destCovers[fid]?.let { FaceThumb(it, vm, 32.dp) }
                                Text("이름 없음 $fid", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                TextButton(onClick = { onMergeFragment(fid) }) { Text("합치기") }
                            }
                        }
                    }
                    if (plan.similarUnnamed.size > hintMax) TextButton(onClick = {
                        showAllHints = !showAllHints
                        AppLogger.i("People", "FACE_MERGE_HINT_DISPLAY: ${plan.similarUnnamed.size} similar unnamed persons; " + if (showAllHints) "showing all" else "showing first $hintMax")
                    }) { Text(if (showAllHints) "접기" else "나머지 ${plan.similarUnnamed.size - hintMax}명도 보기") }
                }
                LazyColumn(Modifier.weight(1f)) {
                    val sections = ArrayList<Triple<String, List<FaceIndex.SplitCandidate>, Boolean>>()
                    if (plan.isGeneral) {
                        // v1.0.26 (MEDIUM 3): general check grouped by destination person.
                        for ((base, lst) in listOf("제안" to plan.proposed, "$sourceLabel 기준에도 없는 모습" to plan.notInAnchors)) {
                            for ((d, g) in lst.groupBy { it.destPersonId ?: -1L }) {
                                sections.add(Triple("$base → ${destLabels[d] ?: "이름 없음 $d"}", g, base == "제안"))
                            }
                        }
                    } else {
                        sections.add(Triple("제안", plan.proposed, true))
                        sections.add(Triple("$sourceLabel 기준에도 없는 모습", plan.notInAnchors, false))
                    }
                    sections.add(Triple("애매한 얼굴", plan.ambiguous, false))
                    for ((title, list, allowAll) in sections) {
                        if (list.isEmpty()) continue
                        item(key = "h-$title") {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("$title (${list.size}개)", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                                if (allowAll) TextButton(onClick = {
                                    checked = checked + list.map { it.faceId }
                                    AppLogger.i("People", "FACE_SPLIT_CHECK_ALL: section '$title' ${list.size} candidates checked by the user")
                                }) { Text("모두 체크") }
                                if (plan.isGeneral && title != "애매한 얼굴" && list.isNotEmpty()) list.first().destPersonId?.let { d -> destCovers[d]?.let { FaceThumb(it, vm, 32.dp) } }
                            }
                        }
                        items(list.chunked(4), key = { row -> "$title-" + row.first().faceId }) { row ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                for (x in row) {
                                    val on = x.faceId in checked
                                    Column(Modifier.weight(1f).padding(2.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                        Box(Modifier.combinedClickable(
                                            onClick = { checked = if (on) checked - x.faceId else checked + x.faceId },
                                            onLongClick = { zoom = x }
                                        ).alpha(if (on) 1f else 0.55f)) {
                                            FaceThumb(x.faceId, vm, 72.dp)
                                            if (on) Text("✓", Modifier.align(Alignment.TopEnd).background(MaterialTheme.colorScheme.primaryContainer))
                                        }
                                        Text("${fmt(x.simSource)} / ${fmt(x.simTarget)}", style = MaterialTheme.typography.labelSmall)
                                        if (plan.isGeneral && x.destPersonId != null) Text("→ ${destLabels[x.destPersonId] ?: "이름 없음 ${x.destPersonId}"}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                                        if (x.reason != "제안") Text(x.reason, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                    if (all.isEmpty() && !plan.needsSourceAnchors && !plan.needsTargetAnchors) item { Text("옮길 얼굴이 없어요.") }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onCancel) { Text("취소") }
                    Button(enabled = checked.isNotEmpty(), onClick = { onApply(checked) }) { Text("체크한 ${checked.size}개 옮기기") }
                }
            }
        }
    }
    zoom?.let { x ->
        val app = LocalContext.current.applicationContext as Application
        var f by remember(x.faceId) { mutableStateOf<FaceEntity?>(null) }
        LaunchedEffect(x.faceId) { f = vm.face(x.faceId) }
        f?.let { face ->
            FaceZoomDialog(face, vm, sourceLabel = sourceLabel, onConfirmSource = { onConfirmSource(face.id) }, onDismiss = { zoom = null })
        }
    }
}

private fun fmt(v: Float) = if (v.isNaN()) "-" else String.format(java.util.Locale.US, "%.2f", v)

/**
 * v1.0.26 (MEDIUM 1): confirmation screen showing ONLY the selected faces before moving them.
 * Selected faces that are confirmed anchors of the source person are excluded until the user explicitly taps to include them.
 * v1.0.30: anchors are read from the database when this screen opens and again before moving.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SplitConfirmScreen(sourcePersonId: Long, sourceLabel: String, faces: List<FaceEntity>, vm: PeopleViewModel, intoExisting: Boolean, onBack: (Set<Long>) -> Unit, onConfirm: (Set<Long>, Set<Long>) -> Unit) {
    var state by remember(sourcePersonId) { mutableStateOf(SplitSelection()) }
    var loading by remember(sourcePersonId) { mutableStateOf(true) }
    var error by remember(sourcePersonId) { mutableStateOf(false) }
    var retry by remember { mutableStateOf(0) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(sourcePersonId, faces, retry) {
        loading = true
        val current = vm.currentFacesForSelection(sourcePersonId)
        if (current == null) {
            error = true
            AppLogger.w("People", "FACE_SPLIT_CHECK_FAILED: source $sourcePersonId: could not read current faces; moving disabled")
        } else {
            state = state.refresh(sourcePersonId, faces, current)
            error = false
            if (state.anchors.isNotEmpty()) AppLogger.w("People", "FACE_SPLIT_ANCHOR_SELECTED: ${state.anchors.size} selected faces are confirmed anchors of the source; excluded until the user explicitly includes them")
        }
        loading = false
    }
    val anchors = state.anchors
    val ids = faces.map { it.id }
    val finalIds = state.finalIds(ids)
    Dialog(onDismissRequest = { if (!loading) onBack(state.excluded(faces)) }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().padding(12.dp)) {
                Text("$sourceLabel 폴더에서 빼낼 다른 아이 한 명의 얼굴 확인 (${finalIds.size}개)", style = MaterialTheme.typography.titleMedium)
                Text("아래 얼굴은 모두 이 폴더 주인($sourceLabel)이 아닌 다른 아이 한 명의 얼굴이어야 해요. $sourceLabel 얼굴이나 또 다른 아이의 얼굴은 눌러서 빼세요. 옮긴 얼굴은 이 폴더 주인($sourceLabel)의 '아님'으로 기억되고, " + (if (intoExisting) "추가할 다른 아이의 기준 얼굴이 돼요." else "새 인물의 기준 얼굴이 돼요."), style = MaterialTheme.typography.bodySmall)
                if (anchors.isNotEmpty()) {
                    Text("⚠ 고른 얼굴 중 ${anchors.size}개는 이 폴더 주인($sourceLabel)의 '본인 맞음' 기준 얼굴이에요. 정말 빼낼 다른 아이의 얼굴이라면 그 얼굴을 눌러 '포함'하세요. 포함하지 않으면 옮기지 않아요.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                }
                state.notice?.let { Text("⚠ $it", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
                if (error) {
                    Text("현재 얼굴 상태를 불러오지 못했어요. 다시 시도한 뒤에 옮길 수 있어요.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                    OutlinedButton(enabled = !loading, onClick = { retry++ }) { Text("다시 시도") }
                }
                Spacer(Modifier.height(8.dp))
                if (!state.loaded && loading) Text("현재 기준 얼굴을 확인하는 중…", Modifier.weight(1f))
                else LazyVerticalGrid(columns = GridCells.Adaptive(110.dp), modifier = Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(faces, key = { it.id }) { f ->
                        val isAnchor = f.id in anchors
                        val included = state.included(f.id)
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Box(Modifier.combinedClickable(enabled = !loading && !error, onClick = { state = state.toggle(f.id) }).alpha(if (included) 1f else 0.35f)) {
                                FaceThumb(f.id, vm, 104.dp, f)
                            }
                            if (f.id in state.unavailable) Text("옮겼거나 없어진 얼굴", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                            else if (isAnchor) Text(if (included) "이 폴더 주인($sourceLabel) 기준 얼굴 · 포함됨" else "이 폴더 주인($sourceLabel) 기준 얼굴 · 눌러서 포함", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                            else if (f.id in state.removed) Text("뺌", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(enabled = !loading, onClick = { onBack(state.excluded(faces)) }) { Text("다시 고르기") }
                    Button(enabled = !loading && !error && state.loaded && finalIds.isNotEmpty(), onClick = {
                        loading = true
                        scope.launch {
                            val current = vm.currentFacesForSelection(sourcePersonId)
                            if (current == null) {
                                error = true
                                AppLogger.w("People", "FACE_SPLIT_CHECK_FAILED: source $sourcePersonId: could not read current faces before moving; nothing moved")
                            } else {
                                val next = state.refresh(sourcePersonId, faces, current)
                                val unchanged = next.finalIds(ids) == finalIds && next.anchors == state.anchors
                                state = next
                                if (unchanged) {
                                    val allowed = state.includedAnchors.intersect(finalIds)
                                    AppLogger.i("People", "FACE_SPLIT_CONFIRM: ${finalIds.size} of ${faces.size} selected faces confirmed for moving; ${state.anchors.size - state.includedAnchors.size} source anchors left out, ${allowed.size} source anchors explicitly included")
                                    onConfirm(finalIds, allowed)
                                } else {
                                    AppLogger.w("People", "FACE_SPLIT_CONFIRM_CHANGED: source $sourcePersonId: current anchors or faces changed before moving; confirmation required again")
                                    if (state.notice == null) state = state.copy(notice = "얼굴 상태가 바뀌었어요. 다시 확인해 주세요.")
                                }
                            }
                            loading = false
                        }
                    }) { Text(if (intoExisting) "다른 아이 한 명에게 ${finalIds.size}개 추가" else "다른 아이 한 명을 새 인물로 옮기기 (${finalIds.size}개)") }
                }
            }
        }
    }
}

/** v1.0.27: shows the faces before saving them as anchors. Faces that look more like another person start excluded. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AnchorConfirmScreen(personId: Long, label: String, faces: List<FaceEntity>, vm: PeopleViewModel, onBack: (Set<Long>) -> Unit, allowYearScreen: Boolean = true, onConfirm: (Set<Long>) -> Unit) {
    var checks by remember(personId) { mutableStateOf<List<FaceIndex.AnchorCheck>?>(null) }
    var selection by remember(personId) { mutableStateOf(AnchorSelection()) }
    var checking by remember(personId) { mutableStateOf(true) }
    var checkError by remember(personId) { mutableStateOf(false) }
    var byYear by remember { mutableStateOf(false) }
    var recheck by remember { mutableStateOf(0) }
    LaunchedEffect(faces, recheck) {
        checking = true
        val result = vm.checkAnchorCandidates(personId, faces.map { it.id }.toSet())
        if (result == null) {
            checkError = true
            checking = false
            AppLogger.w("People", "FACE_ANCHOR_CHECK_FAILED: person $personId: comparison failed for ${faces.size} faces; previous comparison and selection kept (previous=${checks != null}); saving disabled until retry succeeds")
        } else {
            val current = result
            val next = selection.recheck(faces.map { it.id }.toSet(), checks, current)
            selection = next
            checks = current
            checkError = false
            checking = false
            if (recheck > 0 || next.notice != null) AppLogger.i("People", "FACE_ANCHOR_RECHECK: person $personId: ${next.excluded.size} of ${faces.size} faces excluded after recheck; previously excluded faces kept excluded; changed=${next.notice != null}")
        }
    }
    val canGoBack = !checking
    val goBack = { if (canGoBack) onBack(selection.excluded) }
    val excluded = selection.excluded
    val byId = (checks ?: emptyList()).associateBy { it.faceId }
    val warned = (checks ?: emptyList()).filter { it.warn }
    val finalIds = faces.map { it.id }.filter { it !in excluded }.toSet()
    Dialog(onDismissRequest = goBack, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().padding(12.dp)) {
                Text("$label 기준 얼굴로 저장할 얼굴 확인 (${finalIds.size}개)", style = MaterialTheme.typography.titleMedium)
                Text("이 얼굴들은 모두 $label 본인 얼굴이어야 해요. 다른 아이라면 눌러서 빼세요. 저장한 뒤에도 '최근 기준 저장 취소'나 '기준 해제'로 되돌릴 수 있어요.", style = MaterialTheme.typography.bodySmall)
                if ((checks ?: emptyList()).any { it.noTargetAnchors }) {
                    Text("$label 의 확인된 기준 얼굴이 없어 비교할 수 없어요. 먼저 시기별로 확실한 얼굴을 '본인 맞음'으로 저장하세요." +
                        if ((checks ?: emptyList()).any { it.otherPersonId != null }) " 지금은 다른 인물의 확인된 기준 얼굴과만 비교했어요." else " 다른 인물에도 비교할 확인된 기준 얼굴이 없어요.",
                        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                }
                if (allowYearScreen) OutlinedButton(onClick = { byYear = true }) { Text("연도별로 기준 얼굴 저장하기") }
                if (checkError) {
                    Text("얼굴을 비교하지 못했어요. " + (if (checks != null) "이전 비교 결과와 선택 상태를 유지하고 있어요. " else "") + "다시 시도한 뒤에 저장할 수 있어요.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                    OutlinedButton(enabled = !checking, onClick = { checking = true; recheck++ }) { Text("다시 비교") }
                }
                selection.notice?.let { Text("⚠ $it", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
                if (warned.isNotEmpty()) {
                    Text("⚠ 고른 얼굴 중 ${warned.size}개는 $label 보다 다른 인물을 더 닮았어요. 다른 아이를 기준 얼굴로 저장하면 그 아이를 찾기 어려워져요. 이 얼굴은 눌러서 포함해야 저장돼요.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                }
                Spacer(Modifier.height(8.dp))
                if (checks == null && !checkError) Text("다른 인물과 비교하는 중…", Modifier.weight(1f))
                else LazyVerticalGrid(columns = GridCells.Adaptive(110.dp), modifier = Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(faces, key = { it.id }) { f ->
                        val ch = byId[f.id]
                        val on = f.id !in excluded
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Box(Modifier.combinedClickable(enabled = !checking && !checkError, onClick = { selection = selection.toggle(f.id) }).alpha(if (on) 1f else 0.35f)) {
                                FaceThumb(f.id, vm, 104.dp, f)
                            }
                            if (ch?.warn == true) {
                                Text(if (ch.otherPersonId != null && ch.noTargetAnchors) "⚠ ${ch.otherLabel} 닮음 (${fmt(ch.simOther)})"
                                else if (ch.otherPersonId != null) "⚠ ${ch.otherLabel} 닮음 (${fmt(ch.simOther)}) / $label ${fmt(ch.simTarget)}" else "⚠ 비교하지 못했어요", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                                Text(if (on) "저장에 포함됨" else "눌러서 포함", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                            } else if (!on) Text("뺌", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(enabled = canGoBack, onClick = goBack) { Text("다시 고르기") }
                    Button(enabled = !checking && !checkError && checks != null && finalIds.isNotEmpty(), onClick = {
                        AppLogger.i("People", "FACE_ANCHOR_SAVE_CONFIRM: ${finalIds.size} of ${faces.size} selected faces confirmed as anchors; ${warned.size} warned, ${warned.count { it.faceId in finalIds }} warned faces explicitly included")
                        onConfirm(finalIds)
                    }) { Text("$label 맞아요 (${finalIds.size}개 기준 저장)") }
                }
            }
        }
    }
    if (byYear) AnchorByYearScreen(personId, label, vm, onClose = { byYear = false; recheck++ })
}

/** v1.0.28: lets the user pick clearly matching faces per capture year and save them as the first anchors. Nothing starts selected. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AnchorByYearScreen(personId: Long, label: String, vm: PeopleViewModel, onClose: () -> Unit) {
    var groups by remember { mutableStateOf<List<Pair<Int?, List<FaceEntity>>>?>(null) }
    var picked by remember { mutableStateOf(emptySet<Long>()) }
    var saving by remember { mutableStateOf(false) }
    var zoom by remember { mutableStateOf<FaceEntity?>(null) }
    var confirming by remember { mutableStateOf<List<FaceEntity>?>(null) }
    var saveResult by remember { mutableStateOf<YearSaveResult?>(null) }
    var backNotice by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(personId) { groups = vm.anchorFacesByYear(personId) }
    Dialog(onDismissRequest = { if (!saving) onClose() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().padding(12.dp)) {
                Text("$label: 연도별로 기준 얼굴 저장", style = MaterialTheme.typography.titleMedium)
                Text("연도마다 $label 가 확실한 사진을 하나씩 고르세요. 다른 아이일 수 있으면 고르지 마세요. 길게 누르면 크게 봐요. \"이전 확인\"은 예전에 확인했지만 지금은 기준으로 쓰지 않는 얼굴이에요.", style = MaterialTheme.typography.bodySmall)
                if (saving) Text("저장하는 중…", style = MaterialTheme.typography.bodySmall)
                backNotice?.let { Text(it, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall) }
                Spacer(Modifier.height(8.dp))
                val g = groups
                if (g == null) Text("불러오는 중…", Modifier.weight(1f))
                else LazyColumn(Modifier.weight(1f)) {
                    for ((year, list) in g) {
                        item(key = "y-$year") { Text(if (year != null) "${year}년 (${list.size}개)" else "연도 모름 (${list.size}개)", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp)) }
                        items(list.chunked(4), key = { row -> "y-$year-${row.first().id}" }) { row ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                for (f in row) {
                                    val on = f.id in picked
                                    Box(Modifier.weight(1f).padding(2.dp)) {
                                        Box(Modifier.combinedClickable(
                                            onClick = { picked = if (on) picked - f.id else picked + f.id },
                                            onLongClick = { zoom = f }
                                        )) {
                                            FaceThumb(f.id, vm, 76.dp, f)
                                            if (f.confirmed == 1) Text("이전 확인", Modifier.align(Alignment.TopCenter).background(MaterialTheme.colorScheme.secondaryContainer), color = MaterialTheme.colorScheme.onSecondaryContainer, style = MaterialTheme.typography.labelSmall)
                                            if (on) Text("본인 맞음", Modifier.align(Alignment.BottomCenter).background(MaterialTheme.colorScheme.primaryContainer), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelSmall)
                                        }
                                    }
                                }
                                repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                    if (g.isEmpty()) item { Text("기준으로 저장할 수 있는 얼굴이 없어요.") }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(enabled = !saving, onClick = onClose) { Text("돌아가기") }
                    Button(enabled = !saving && picked.isNotEmpty(), onClick = {
                        confirming = (groups ?: emptyList()).flatMap { it.second }.filter { it.id in picked }
                    }) { Text("고른 ${picked.size}개 본인 맞음으로 저장") }
                }
            }
        }
    }
    zoom?.let { f -> FaceZoomDialog(f, vm, sourceLabel = null, onConfirmSource = null, onDismiss = { zoom = null }) }
    confirming?.let { chosen ->
        AnchorConfirmScreen(
            personId = personId, label = label, faces = chosen, vm = vm,
            onBack = { excluded ->
                if (!saving) {
                    val dropped = picked.intersect(excluded)
                    picked = restoreSelectionAfterConfirmation(picked, excluded, "year-anchor-save")
                    backNotice = if (dropped.isNotEmpty()) "확인 화면에서 뺀 얼굴 ${dropped.size}개는 선택을 해제했어요. 다시 넣으려면 직접 눌러 선택하세요." else null
                    confirming = null
                }
            },
            allowYearScreen = false,
            onConfirm = { finalIds ->
                // Keep confirmation-screen exclusions even if saving fails and the user retries.
                val dropped = picked - finalIds
                picked = restoreSelectionAfterConfirmation(picked, dropped, "year-anchor-save-confirm")
                backNotice = if (dropped.isNotEmpty()) "확인 화면에서 뺀 얼굴 ${dropped.size}개는 선택을 해제했어요. 다시 넣으려면 직접 눌러 선택하세요." else null
                saving = true
                confirming = null
                scope.launch {
                    val result = vm.saveAnchorBatchWithResult(personId, finalIds)
                    if (result.success) AppLogger.i("People", "FACE_ANCHOR_BY_YEAR_SAVED: person $personId: ${result.saved} of ${finalIds.size} confirmed faces across years saved as anchors by the user after confirmation screen")
                    else AppLogger.w("People", "FACE_ANCHOR_BY_YEAR_SAVE_FAILED: person $personId: saved ${result.saved} of ${finalIds.size}; error=${result.error ?: "no faces saved"}")
                    saving = false
                    saveResult = result
                }
            }
        )
    }
    saveResult?.let { result ->
        val dismiss = {
            saveResult = null
            if (result.success) onClose()
            else scope.launch {
                val current = vm.anchorFacesByYear(personId)
                groups = current
                val available = current.flatMap { it.second }.map { it.id }.toSet()
                picked = picked.intersect(available)
            }
            Unit
        }
        AlertDialog(
            onDismissRequest = dismiss,
            title = { Text(if (result.success) "기준 얼굴 저장 완료" else "기준 얼굴 저장 실패") },
            text = { Text(result.message()) },
            confirmButton = { TextButton(onClick = dismiss) { Text("확인") } }
        )
    }
}

/** Korean subject particle: 동휘 -> 동휘가, 사람 -> 사람이. */
fun subjectParticle(name: String): String {
    val ch = name.trim().lastOrNull() ?: return "가"
    if (ch in '\uAC00'..'\uD7A3') return if ((ch.code - 0xAC00) % 28 == 0) "가" else "이"
    if (ch.isDigit()) return if (ch in "013678") "이" else "가"
    return "가"
}

/** Faces the user excluded manually and then reselected are included again. Faces that may be the source person stay excluded until the user taps '포함' for that face on the confirmation screen. */
fun FaceIndex.MultiSplitPlan.initialExclusions(previousExcluded: Set<Long>?, previousExplicit: Set<Long>, reselected: Set<Long>): Pair<Set<Long>, Set<Long>> {
    val re = reselected.intersect(selected.toSet()) - defaultExcluded
    val base = if (previousExcluded == null) defaultExcluded else previousExcluded + (defaultExcluded - previousExplicit)
    val keptWarned = reselected.intersect(selected.toSet()).intersect(defaultExcluded).intersect(base)
    return (base - re) to (previousExplicit - keptWarned)
}

fun multiRiskReason(risk: FaceIndex.MultiFaceRisk, sourceLabel: String): String {
    val reasons = ArrayList<String>()
    if (risk.confirmedAnchor) reasons.add("이전에 ${sourceLabel}로 확인한 얼굴")
    val limit = com.photosearch.utils.Limits.FACE_MULTI_SPLIT_SOURCE_WARN_SIM
    if (!risk.simSource.isNaN() && risk.simSource >= limit) {
        reasons.add("${sourceLabel}와 닮음 (유사도 ${String.format(java.util.Locale.US, "%.2f", risk.simSource)})")
    }
    return if (reasons.isEmpty()) "${sourceLabel}일 수 있음" else reasons.joinToString(" · ")
}

/** One summary of excluded faces: counts and face ids grouped by the kind of reason. */
fun multiExclusionLogSummary(plan: FaceIndex.MultiSplitPlan, ids: Collection<Long>): String {
    val groups = LinkedHashMap<String, MutableList<Long>>()
    val risks = plan.risks.associateBy { it.faceId }
    val limit = com.photosearch.utils.Limits.FACE_MULTI_SPLIT_SOURCE_WARN_SIM
    for (id in ids) {
        val r = risks[id]
        val similar = r != null && !r.simSource.isNaN() && r.simSource >= limit
        val kind = when {
            r == null || !r.warn -> "manual"
            r.confirmedAnchor && similar -> "previouslyConfirmed+similar"
            r.confirmedAnchor -> "previouslyConfirmed"
            else -> "similar"
        }
        groups.getOrPut(kind) { ArrayList() }.add(id)
    }
    return groups.entries.joinToString("; ") { (kind, list) -> "$kind=${list.size} $list" }
}

fun FaceIndex.MultiSplitPlan.exclusionReasons(excluded: Set<Long>, sourceLabel: String): Map<Long, String> =
    excluded.intersect(selected.toSet()).associateWith { id ->
        val risk = risks.firstOrNull { it.faceId == id }
        if (risk?.warn == true) multiRiskReason(risk, sourceLabel) else "확인 화면에서 직접 뺌"
    }

@OptIn(ExperimentalFoundationApi::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun MultiSplitConfirmScreen(
    sourcePersonId: Long,
    sourceLabel: String,
    faceIds: Set<Long>,
    vm: PeopleViewModel,
    initialDetached: Set<Long> = emptySet(),
    initialExcluded: Set<Long>? = null,
    initialExplicit: Set<Long> = emptySet(),
    reselected: Set<Long> = emptySet(),
    targetPersonId: Long? = null,
    targetLabel: String? = null,
    onBackDetails: (reasons: Map<Long, String>, warned: Set<Long>) -> Unit = { _, _ -> },
    onBack: (excluded: Set<Long>, detached: Set<Long>, explicit: Set<Long>) -> Unit,
    onApplied: (FaceIndex.MultiSplitResult) -> Unit
) {
    var plan by remember(sourcePersonId, faceIds) { mutableStateOf<FaceIndex.MultiSplitPlan?>(null) }
    var detached by remember(sourcePersonId, faceIds) { mutableStateOf(initialDetached) }
    var excluded by remember(sourcePersonId, faceIds) { mutableStateOf(initialExcluded) }
    var explicit by remember(sourcePersonId, faceIds) { mutableStateOf(initialExplicit) }
    var youngConfirmed by remember(sourcePersonId, faceIds) { mutableStateOf(emptySet<Long>()) }
    var busy by remember { mutableStateOf(false) }
    var planning by remember { mutableStateOf(true) }
    var failure by remember { mutableStateOf<FaceIndex.MultiMoveFailure?>(null) }
    var progress by remember { mutableStateOf(0f) }
    var zoom by remember { mutableStateOf<FaceEntity?>(null) }
    var planJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    val scope = rememberCoroutineScope()
    var initialPlanDone by remember(sourcePersonId, faceIds) { mutableStateOf(false) }
    LaunchedEffect(sourcePersonId, faceIds, detached) {
        if (initialPlanDone) {
            // The groups were already split in memory when the user tapped "떼기". Refine only the hints afterwards.
            kotlinx.coroutines.delay(150)
            val next = vm.detachMultiSplit(sourcePersonId, faceIds, detached)
            ensureActive()
            if (next != null) plan = next
            else AppLogger.w("People", "FACE_MULTI_SPLIT_DETACH_REFRESH_FAILED: source $sourcePersonId: keeping the shown groups")
            return@LaunchedEffect
        }
        planning = true
        progress = 0f
        val next = vm.planMultiSplit(sourcePersonId, faceIds, detached) { progress = it }
        plan = next
        if (next == null) failure = FaceIndex.MultiMoveFailure.GROUPING
        else {
            val initial = next.initialExclusions(excluded, explicit, reselected)
            excluded = initial.first
            explicit = initial.second
            val keptWarned = next.defaultExcluded.intersect(initial.first)
            if (keptWarned.isNotEmpty()) {
                AppLogger.i("People", "FACE_MULTI_SPLIT_WARNED_KEPT_EXCLUDED: source $sourcePersonId target=$targetPersonId: ${keptWarned.size} faces remain excluded until the user taps '포함' on the confirmation screen; ${multiExclusionLogSummary(next, keptWarned)}; reselected=${keptWarned.intersect(reselected)}")
            }
            initialPlanDone = true
        }
        planning = false
    }
    val p = plan
    fun includeWarned(id: Long) {
        val current = plan ?: return
        if (busy || planning) {
            AppLogger.i("People", "FACE_MULTI_SPLIT_INCLUDE_IGNORED: source $sourcePersonId face $id: confirmation screen is busy")
            return
        }
        val risk = current.risks.firstOrNull { it.faceId == id } ?: return
        excluded = (excluded ?: emptySet()) - id
        explicit = explicit + id
        AppLogger.i("People", "FACE_MULTI_SPLIT_WARNED_INCLUDED: source $sourcePersonId face $id: user explicitly tapped '포함' on the confirmation screen; ${multiRiskReason(risk, sourceLabel)}")
    }
    fun leaveConfirmation(e: Set<Long>, d: Set<Long>, explicitNow: Set<Long>) {
        val current = plan
        if (current != null) {
            val reasons = current.exclusionReasons(e, sourceLabel)
            onBackDetails(reasons, e.intersect(current.defaultExcluded))
            if (reasons.isNotEmpty()) {
                AppLogger.i("People", "FACE_MULTI_SPLIT_SELECTION_REASON: source $sourcePersonId: ${reasons.size} faces deselected on the selection screen; ${multiExclusionLogSummary(current, reasons.keys)}")
            }
        } else {
            AppLogger.i("People", "FACE_MULTI_SPLIT_SELECTION_REASON_KEPT: source $sourcePersonId: confirmation closed before planning finished; previous deselection reasons kept")
        }
        onBack(e, d, explicitNow)
    }
    val ex = excluded ?: emptySet()
    val included = (p?.selected ?: emptyList()).filter { it !in ex }.toSet()
    val canMove = !busy && !planning && p != null && !p.noSourceAnchors && included.isNotEmpty()
    Dialog(onDismissRequest = { if (!busy) leaveConfirmation(ex, detached, explicit) }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().padding(12.dp)) {
                if (targetPersonId != null) {
                    Text("$targetLabel 아이에게 추가하기 (${included.size}개 옮김)", style = MaterialTheme.typography.titleMedium)
                    Text("포함한 얼굴은 모두 $targetLabel 한 아이에게 추가돼요. 여러 묶음이 있으면 서로 다른 아이일 수 있으니 확인하세요. 옮기기 전에 자동으로 백업하고, '최근 얼굴 나누기 취소'로 되돌릴 수 있어요. 얼굴을 누르면 빼거나 넣을 수 있어요. 길게 누르면 크게 봐요.", style = MaterialTheme.typography.bodySmall)
                    if (p != null && p.groups.count { g -> g.faceIds.any { it !in ex } } > 1) {
                        Text("⚠ 서로 다른 묶음의 얼굴이 함께 $targetLabel 아이에게 추가돼요.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                } else {
                    Text("${sourceLabel}${subjectParticle(sourceLabel)} 아닌 얼굴 확인 (${included.size}개 옮김)", style = MaterialTheme.typography.titleMedium)
                    Text("고른 얼굴은 닮은 얼굴끼리 자동으로 나눠 각각 새 인물로 옮겨요. ${sourceLabel}의 어릴 때일 수 있으면 고르지 마세요. 얼굴을 누르면 빼거나 넣을 수 있어요. 길게 누르면 크게 봐요. 묶음 안의 '떼기'를 누르면 그 얼굴만 따로 떨어져요.", style = MaterialTheme.typography.bodySmall)
                }
                if (planning) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(progress = { progress.coerceIn(0f, 1f) }, modifier = Modifier.size(28.dp))
                        Text("묶는 중… ${(progress * 100).toInt()}%")
                        TextButton(onClick = {
                            AppLogger.i("People", "FACE_MULTI_SPLIT_CLUSTER_CANCELLED: user cancelled grouping on the confirmation screen")
                            leaveConfirmation(ex, detached, explicit)
                        }) { Text("취소") }
                    }
                }
                failure?.let { Text(it.message, color = MaterialTheme.colorScheme.error) }
                if (p != null && p.noSourceAnchors) {
                    Text("⚠ ${sourceLabel}의 '본인 맞음' 기준 얼굴이 없어서 옮길 수 없어요. 먼저 시기별로 ${sourceLabel}의 확실한 얼굴을 기준 얼굴로 저장한 뒤 다시 해 주세요.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                }
                if (p != null && p.defaultExcluded.isNotEmpty()) {
                    Text("⚠ 고른 얼굴 중 ${p.defaultExcluded.size}개는 ${sourceLabel}일 수 있어요(기준 얼굴과 많이 닮았거나 예전에 확인한 얼굴). 처음에는 빼 두었어요. 정말 ${sourceLabel}가 아니라면 그 얼굴 아래의 '포함' 버튼을 누르세요. 직접 포함한 경우에만 '아님'으로 기억해요.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                }
                Spacer(Modifier.height(6.dp))
                LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (p != null) {
                        val multi = p.groups.filter { !it.singleton }
                        val singles = p.groups.filter { it.singleton }
                        items(multi.size) { gi ->
                            val g = multi[gi]
                            GroupBlock(g, gi + 1, sourceLabel, p, ex, detached, vm, youngConfirmed,
                                onToggle = { id ->
                                    val nowExcluded = id in (excluded ?: emptySet())
                                    if (nowExcluded && id in p.defaultExcluded) {
                                        AppLogger.i("People", "FACE_MULTI_SPLIT_WARNED_KEPT_EXCLUDED: source $sourcePersonId face $id: tapping the photo does not include a warned face; use its '포함' button")
                                    } else {
                                        excluded = if (nowExcluded) (excluded ?: emptySet()) - id else (excluded ?: emptySet()) + id
                                        if (!nowExcluded) explicit = explicit - id
                                    }
                                },
                                onIncludeWarned = { includeWarned(it) },
                                    onDetach = { id ->
                                val shown = plan
                                if (!planning && !busy && shown != null) {
                                    plan = vm.detachPreview(shown, id)
                                    detached = detached + id
                                }
                            },
                                onZoom = { id -> zoom = FaceEntity(id = id, photoUri = "", boxLeft = 0f, boxTop = 0f, boxRight = 0f, boxBottom = 0f, embedding = ByteArray(0), personId = 0, createdAt = 0) },
                                onYoungConfirm = { ids -> youngConfirmed = if (ids.any { it in youngConfirmed }) youngConfirmed - ids else youngConfirmed + ids }
                            )
                        }
                        if (singles.isNotEmpty()) item {
                            Text(if (targetPersonId != null) "혼자인 얼굴 ${singles.size}명" else "혼자인 얼굴 ${singles.size}명 (각각 따로 옮겨요)", style = MaterialTheme.typography.titleSmall)
                        }
                        items(singles.size) { si ->
                            val g = singles[si]
                            GroupBlock(g, null, sourceLabel, p, ex, detached, vm, youngConfirmed,
                                onToggle = { id ->
                                    val nowExcluded = id in (excluded ?: emptySet())
                                    if (nowExcluded && id in p.defaultExcluded) {
                                        AppLogger.i("People", "FACE_MULTI_SPLIT_WARNED_KEPT_EXCLUDED: source $sourcePersonId face $id: tapping the photo does not include a warned face; use its '포함' button")
                                    } else {
                                        excluded = if (nowExcluded) (excluded ?: emptySet()) - id else (excluded ?: emptySet()) + id
                                        if (!nowExcluded) explicit = explicit - id
                                    }
                                },
                                onIncludeWarned = { includeWarned(it) },
                                onDetach = null,
                                onZoom = { id -> zoom = FaceEntity(id = id, photoUri = "", boxLeft = 0f, boxTop = 0f, boxRight = 0f, boxBottom = 0f, embedding = ByteArray(0), personId = 0, createdAt = 0) },
                                onYoungConfirm = { ids -> youngConfirmed = if (ids.any { it in youngConfirmed }) youngConfirmed - ids else youngConfirmed + ids }
                            )
                        }
                        if (p.unsorted.isNotEmpty()) item {
                            Text("눈을 못 찾은 얼굴 ${p.unsorted.size}개는 '자동 분류 안 됨'으로 보내요.", style = MaterialTheme.typography.bodySmall)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                for (id in p.unsorted) {
                                    val on = id !in ex
                                    val risk = p.risks.firstOrNull { it.faceId == id }
                                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(if (risk?.warn == true) 112.dp else 84.dp)) {
                                        Box(Modifier.combinedClickable(
                                            onClick = {
                                                if (!on && risk?.warn == true) {
                                                    AppLogger.i("People", "FACE_MULTI_SPLIT_WARNED_KEPT_EXCLUDED: source $sourcePersonId face $id: tapping the photo does not include a warned face; use its '포함' button")
                                                } else {
                                                    excluded = if (on) ex + id else ex - id
                                                    if (on) explicit = explicit - id
                                                }
                                            },
                                            onLongClick = { zoom = FaceEntity(id = id, photoUri = "", boxLeft = 0f, boxTop = 0f, boxRight = 0f, boxBottom = 0f, embedding = ByteArray(0), personId = 0, createdAt = 0) }
                                        ).alpha(if (on) 1f else 0.35f)) { FaceThumb(id, vm, 72.dp) }
                                        if (risk?.warn == true) WarnedFaceChoice(risk, sourceLabel, on, { includeWarned(id) })
                                        else if (!on) Text("뺌", style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(enabled = !busy, onClick = { leaveConfirmation(ex, detached, explicit) }) { Text("다시 고르기") }
                    Button(enabled = canMove, onClick = {
                        val cur = p ?: return@Button
                        busy = true
                        failure = null
                        scope.launch {
                            val groups = cur.groups.map { it.faceIds } + listOf(cur.unsorted)
                            val report = FaceIndex.MultiMoveFailureReport()
                            val r = vm.applyMultiSplit(sourcePersonId, groups, included, explicit.intersect(included), youngConfirmed, report, targetPersonId)
                            busy = false
                            if (r == null) {
                                failure = report.value
                                AppLogger.w("People", "FACE_MULTI_SPLIT_MOVE_FAILED: source $sourcePersonId: ${report.value.name}")
                            } else onApplied(r)
                        }
                    }) { Text(if (planning) "묶는 중…" else if (targetPersonId != null) "$targetLabel 아이에게 추가하기 (${included.size}개)" else "고른 얼굴을 닮은 얼굴끼리 나눠 옮기기 (${included.size}개)") }
                }
            }
        }
    }
    zoom?.let { f ->
        FaceZoomDialog(f, vm, sourceLabel = null, onConfirmSource = null, onDismiss = { zoom = null })
    }
}

@OptIn(ExperimentalFoundationApi::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun GroupBlock(
    g: FaceIndex.MultiGroup,
    index: Int?,
    sourceLabel: String,
    plan: FaceIndex.MultiSplitPlan,
    excluded: Set<Long>,
    detached: Set<Long>,
    vm: PeopleViewModel,
    youngConfirmed: Set<Long>,
    onToggle: (Long) -> Unit,
    onIncludeWarned: (Long) -> Unit,
    onDetach: ((Long) -> Unit)?,
    onZoom: (Long) -> Unit,
    onYoungConfirm: (Set<Long>) -> Unit
) {
    Column {
        val title = if (index != null) "묶음 $index · ${g.faceIds.size}개" else "혼자인 얼굴"
        Text(title, style = MaterialTheme.typography.titleSmall)
        if (g.warnYoung) {
            Text("⚠ ${sourceLabel}의 어릴 때 얼굴이 아닌지 확인하세요. 확인하기 전에는 이 묶음을 '아님'으로 기억하지 않아요.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            val confirmed = g.faceIds.any { it in youngConfirmed }
            TextButton(onClick = { onYoungConfirm(g.faceIds.toSet()) }) {
                Text(if (confirmed) "${sourceLabel}가 아님을 확인함" else "이 묶음은 ${sourceLabel}가 아님을 확인했어요")
            }
        }
        if (g.similarExisting.isNotEmpty()) Text("이미 있는 ${g.similarExisting.joinToString(", ") { it.second }}와 닮았어요. 자동으로 합치지는 않아요.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (id in g.faceIds) {
                val on = id !in excluded
                val risk = plan.risks.firstOrNull { it.faceId == id }
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(if (risk?.warn == true) 112.dp else 84.dp)) {
                    Box(Modifier.combinedClickable(onClick = { onToggle(id) }, onLongClick = { onZoom(id) }).alpha(if (on) 1f else 0.35f)) {
                        FaceThumb(id, vm, 72.dp)
                    }
                    if (risk?.warn == true) WarnedFaceChoice(risk, sourceLabel, on, { onIncludeWarned(id) })
                    else if (!on) Text("뺌", style = MaterialTheme.typography.labelSmall)
                    if (onDetach != null && g.faceIds.size > 1) TextButton(onClick = { onDetach(id) }) { Text("떼기") }
                    if (id in detached) Text("떼어 냄", style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

@Composable
private fun WarnedFaceChoice(risk: FaceIndex.MultiFaceRisk, sourceLabel: String, included: Boolean, onInclude: () -> Unit) {
    Text(
        "⚠ ${multiRiskReason(risk, sourceLabel)}" + if (included) " · 포함됨" else "",
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.labelSmall
    )
    if (!included) OutlinedButton(onClick = onInclude, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp)) { Text("포함") }
}

@OptIn(ExperimentalFoundationApi::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun SimilarSplitScreen(
    sourceLabel: String,
    plan: FaceIndex.SimilarSplitPlan,
    vm: PeopleViewModel,
    onCancel: () -> Unit,
    onApply: (Set<Long>, Set<Long>) -> Unit
) {
    val shown = remember(plan) { plan.prechecked }
    var checked by remember(plan) { mutableStateOf(shown) }
    var covers by remember(plan) { mutableStateOf<Map<Long, Long>>(emptyMap()) }
    LaunchedEffect(plan) { covers = vm.personCoverFaces() }
    Dialog(onDismissRequest = onCancel, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().padding(12.dp)) {
                Text("${sourceLabel}에 남은 비슷한 얼굴", style = MaterialTheme.typography.titleMedium)
                if (plan.blockedNoAnchors) {
                    Text("⚠ ${sourceLabel}의 기준 얼굴이 없어서 비슷한 얼굴을 제안하지 않아요. 먼저 시기별로 기준 얼굴을 저장해 주세요.", color = MaterialTheme.colorScheme.error)
                } else {
                    Text("차이가 크고 가까운 시기의 기준 얼굴이 충분한 얼굴만 처음부터 체크했어요. 체크한 얼굴만 옮겨요. 옮긴 얼굴은 기준 얼굴이 되지 않고 '아님'으로도 기억하지 않아요. 같은 사진 규칙에 걸린 얼굴은 체크할 수 없어요.", style = MaterialTheme.typography.bodySmall)
                }
                val groups = (plan.candidates + plan.ambiguous).groupBy { it.destPersonId }.toList().sortedBy { it.first }
                LazyColumn(Modifier.weight(1f)) {
                    groups.forEach { (dest, list) ->
                        item(key = "dest-$dest") {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 6.dp)) {
                                covers[dest]?.let { FaceThumb(it, vm, 48.dp) }
                                Text((plan.destinationNames[dest] ?: "이름 없음 $dest") + " 묶음 (${list.size}개)", style = MaterialTheme.typography.titleSmall)
                            }
                        }
                        items(list, key = { it.faceId }) { x ->
                            val blocked = x.reason == "같은 사진 규칙"
                            val on = x.faceId in checked && !blocked
                            Row(
                                Modifier.fillMaxWidth().combinedClickable(enabled = !blocked, onClick = { checked = if (on) checked - x.faceId else checked + x.faceId }).padding(4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                FaceThumb(x.faceId, vm, 64.dp)
                                Column {
                                    Text(if (blocked) "같은 사진 규칙 · 옮기지 않음" else if (on) "✓ 옮김" else "옮기지 않음")
                                    Text("${sourceLabel} ${fmt(x.simSource)} / 묶음 ${fmt(x.simDest)} · ${x.reason}", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                    if (groups.isEmpty() && !plan.blockedNoAnchors) item { Text("비슷한 얼굴이 없어요.") }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onCancel) { Text("나중에") }
                    Button(enabled = checked.isNotEmpty() && !plan.blockedNoAnchors, onClick = { onApply(checked, shown) }) { Text("체크한 ${checked.size}개 옮기기") }
                }
            }
        }
    }
}
