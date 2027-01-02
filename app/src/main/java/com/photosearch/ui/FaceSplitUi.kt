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

fun mb(bytes: Long): String = String.format(java.util.Locale.US, "%.1f MB", bytes / 1048576.0)

/** v1.0.25: full-screen multi-select of one person's faces. Photos where this person has 2+ faces come first. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FaceSelectScreen(
    person: PersonSummary,
    vm: PeopleViewModel,
    onCancel: () -> Unit,
    onNewPerson: (Set<Long>) -> Unit,
    onAddToExisting: (Set<Long>, Long) -> Unit,
    onSaveAnchors: (Set<Long>) -> Unit,
    unnamedTargets: List<PersonSummary>
) {
    var ordered by remember(person.id) { mutableStateOf<List<FaceEntity>?>(null) }
    var selected by remember(person.id) { mutableStateOf(emptySet<Long>()) }
    var zoom by remember { mutableStateOf<FaceEntity?>(null) }
    var pickExisting by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<Pair<Set<Long>, Long?>?>(null) }
    LaunchedEffect(person.id) { ordered = vm.facesForSelection(person.id) }
    Dialog(onDismissRequest = onCancel, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().padding(12.dp)) {
                Text("${PeoplePicker.label(person)}: 같은 아이를 모두 고르세요 (${selected.size}개 선택)", style = MaterialTheme.typography.titleMedium)
                Text("한 사진에 이 사람으로 된 얼굴이 2개 이상이면 먼저 보여요. 길게 누르면 크게 봐요. 여러 시기의 얼굴을 10개쯤 고르면 나머지를 더 잘 찾아요.", style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))
                val list = ordered
                if (list == null) Text("불러오는 중…")
                else LazyVerticalGrid(columns = GridCells.Adaptive(80.dp), modifier = Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(list, key = { it.id }) { f ->
                        val on = f.id in selected
                        Box(
                            Modifier.combinedClickable(
                                onClick = { selected = if (on) selected - f.id else selected + f.id },
                                onLongClick = { zoom = f }
                            ).alpha(if (on) 1f else 0.75f)
                        ) {
                            FaceThumb(f.id, vm, 76.dp, f)
                            if (on) Text("✓", Modifier.align(Alignment.TopEnd).background(MaterialTheme.colorScheme.primaryContainer), color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onCancel) { Text("취소") }
                    if (unnamedTargets.isNotEmpty()) TextButton(enabled = selected.isNotEmpty(), onClick = { pickExisting = true }) { Text("기존 이름 없는 인물에 추가") }
                    TextButton(enabled = selected.isNotEmpty(), onClick = { onSaveAnchors(selected) }) { Text("기준 얼굴로 저장") }
                    Button(enabled = selected.isNotEmpty(), onClick = { confirm = selected to null }) { Text("새 인물로 옮기기 (${selected.size}개)") }
                }
            }
        }
    }
    zoom?.let { f ->
        FaceZoomDialog(f, vm, sourceLabel = null, onConfirmSource = null, onDismiss = { zoom = null })
    }
    confirm?.let { (ids, into) ->
        val chosen = (ordered ?: emptyList()).filter { it.id in ids }
        SplitConfirmScreen(
            sourceLabel = PeoplePicker.label(person), faces = chosen, vm = vm, intoExisting = into != null,
            onBack = { confirm = null },
            onConfirm = { finalIds ->
                confirm = null
                if (into == null) onNewPerson(finalIds) else onAddToExisting(finalIds, into)
            }
        )
    }
    if (pickExisting) {
        AlertDialog(
            onDismissRequest = { pickExisting = false },
            title = { Text("어느 인물에 추가할까요?") },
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
    destCovers: Map<Long, Long> = emptyMap()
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
                if (plan.similarUnnamed.isNotEmpty()) Text("같은 아이일 수 있는 이름 없는 인물이 있어요: ${plan.similarUnnamed.joinToString(", ") { "이름 없음 $it" }}. 먼저 합칠까요? (얼굴을 꼭 확인하세요)", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
                LazyColumn(Modifier.weight(1f)) {
                    val sections = ArrayList<Triple<String, List<FaceIndex.SplitCandidate>, Boolean>>()
                    if (plan.isGeneral) {
                        // v1.0.26 (MEDIUM 3): general check grouped by destination person.
                        for ((base, lst) in listOf("제안" to plan.proposed, "$sourceLabel 기준에도 없는 모습" to plan.notInAnchors)) {
                            for ((d, g) in lst.groupBy { it.destPersonId ?: -1L }) {
                                sections.add(Triple("$base → ${destLabels[d] ?: "이름 없음 $d"}", g, true))
                            }
                        }
                    } else {
                        sections.add(Triple("제안", plan.proposed, true))
                        sections.add(Triple("$sourceLabel 기준에도 없는 모습", plan.notInAnchors, true))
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
                                if (plan.isGeneral && allowAll && list.isNotEmpty()) list.first().destPersonId?.let { d -> destCovers[d]?.let { FaceThumb(it, vm, 32.dp) } }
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
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SplitConfirmScreen(sourceLabel: String, faces: List<FaceEntity>, vm: PeopleViewModel, intoExisting: Boolean, onBack: () -> Unit, onConfirm: (Set<Long>) -> Unit) {
    val anchors = remember(faces) { faces.filter { it.confirmed == 1 }.map { it.id }.toSet() }
    var includedAnchors by remember(faces) { mutableStateOf(emptySet<Long>()) }
    var removed by remember(faces) { mutableStateOf(emptySet<Long>()) }
    val finalIds = faces.map { it.id }.filter { it !in removed && (it !in anchors || it in includedAnchors) }.toSet()
    LaunchedEffect(faces) {
        if (anchors.isNotEmpty()) AppLogger.w("People", "FACE_SPLIT_ANCHOR_SELECTED: ${anchors.size} selected faces are confirmed anchors of the source; excluded until the user explicitly includes them")
    }
    Dialog(onDismissRequest = onBack, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().padding(12.dp)) {
                Text("옮길 얼굴 확인 (${finalIds.size}개)", style = MaterialTheme.typography.titleMedium)
                Text("고른 얼굴만 보여 줘요. 눌러서 뺄 수 있어요. 옮긴 얼굴은 $sourceLabel 의 '아님'으로 기억되고 새 인물의 기준 얼굴이 돼요.", style = MaterialTheme.typography.bodySmall)
                if (anchors.isNotEmpty()) {
                    Text("⚠ 고른 얼굴 중 ${anchors.size}개는 $sourceLabel 의 '본인 맞음' 기준 얼굴이에요. 정말 다른 아이라면 그 얼굴을 눌러 '포함'하세요. 포함하지 않으면 옮기지 않아요.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                }
                Spacer(Modifier.height(8.dp))
                LazyVerticalGrid(columns = GridCells.Adaptive(110.dp), modifier = Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(faces, key = { it.id }) { f ->
                        val isAnchor = f.id in anchors
                        val included = f.id !in removed && (!isAnchor || f.id in includedAnchors)
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Box(Modifier.combinedClickable(onClick = {
                                if (isAnchor) includedAnchors = if (f.id in includedAnchors) includedAnchors - f.id else includedAnchors + f.id
                                else removed = if (f.id in removed) removed - f.id else removed + f.id
                            }).alpha(if (included) 1f else 0.35f)) {
                                FaceThumb(f.id, vm, 104.dp, f)
                            }
                            if (isAnchor) Text(if (f.id in includedAnchors) "$sourceLabel 기준 얼굴 · 포함됨" else "$sourceLabel 기준 얼굴 · 눌러서 포함", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                            else if (f.id in removed) Text("뺌", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onBack) { Text("다시 고르기") }
                    Button(enabled = finalIds.isNotEmpty(), onClick = {
                        AppLogger.i("People", "FACE_SPLIT_CONFIRM: ${finalIds.size} of ${faces.size} selected faces confirmed for moving; ${anchors.size - includedAnchors.size} source anchors left out, ${includedAnchors.size} source anchors explicitly included")
                        onConfirm(finalIds)
                    }) { Text(if (intoExisting) "체크된 ${finalIds.size}개 추가" else "체크된 ${finalIds.size}개 새 인물로 옮기기") }
                }
            }
        }
    }
}
