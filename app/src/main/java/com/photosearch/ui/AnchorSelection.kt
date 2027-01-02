
package com.photosearch.ui

import com.photosearch.faces.FaceIndex

/** v1.0.29: inclusion state of the anchor-save confirmation screen. Rechecking never re-includes an excluded face. */
data class AnchorSelection(
    val excluded: Set<Long> = emptySet(),
    val initialized: Boolean = false,
    val notice: String? = null
) {
    fun toggle(id: Long): AnchorSelection =
        copy(excluded = if (id in excluded) excluded - id else excluded + id)

    fun recheck(faceIds: Set<Long>, previous: List<FaceIndex.AnchorCheck>?, current: List<FaceIndex.AnchorCheck>): AnchorSelection {
        val warned = current.filter { it.warn }.map { it.faceId }.toSet()
        val missing = faceIds - current.map { it.faceId }.toSet()
        if (!initialized || previous == null) {
            return AnchorSelection(excluded + warned + missing, initialized = true)
        }
        val old = previous.associateBy { it.faceId }
        val now = current.associateBy { it.faceId }
        val changed = faceIds.filter { id ->
            val a = old[id]
            val b = now[id]
            a == null || b == null || a.personId != b.personId || a.confirmed != b.confirmed
        }.toSet()
        val newWarnings = warned - previous.filter { it.warn }.map { it.faceId }.toSet()
        val droppedWarnings = previous.filter { it.warn }.map { it.faceId }.toSet() - warned
        val anchorsChanged = previous.any { it.noTargetAnchors } != current.any { it.noTargetAnchors }

        // Union only: excluded faces stay excluded. New warnings and missing faces are excluded.
        // Faces that disappeared or moved to another person are excluded. Faces whose confirmation changed are only reported.
        val reassigned = changed.filter { id -> old[id] == null || now[id] == null || old[id]?.personId != now[id]?.personId }.toSet()
        val next = excluded + newWarnings + missing + reassigned
        val parts = ArrayList<String>()
        if (changed.isNotEmpty()) parts.add("얼굴 ${changed.size}개의 상태가 바뀌었어요." + if (reassigned.isNotEmpty()) " 다른 인물로 옮겨졌거나 없어진 얼굴 ${reassigned.size}개는 저장에서 뺐어요." else "")
        if (newWarnings.isNotEmpty()) parts.add("새로 경고가 뜬 얼굴 ${newWarnings.size}개를 뺐어요.")
        if (droppedWarnings.isNotEmpty()) parts.add("경고가 사라진 얼굴 ${droppedWarnings.size}개도 다시 확인한 뒤 직접 눌러 포함하세요.")
        if (anchorsChanged) parts.add("기준 얼굴이 바뀌어 다시 비교했어요.")
        if (parts.isNotEmpty()) parts.add("직접 뺀 얼굴은 그대로 빠져 있어요.")
        return AnchorSelection(next, true, parts.takeIf { it.isNotEmpty() }?.joinToString(" "))
    }
}


/** v1.0.30: returning to the selection screen deselects every face left out on the confirmation screen. */
fun restoreSelectionAfterConfirmation(selected: Set<Long>, excluded: Set<Long>, flow: String): Set<Long> {
    val dropped = selected.intersect(excluded)
    com.photosearch.utils.AppLogger.i("People", "FACE_SELECTION_RESTORED: $flow: ${dropped.size} faces excluded on the confirmation screen were deselected; ${(selected - excluded).size} remain selected")
    return selected - excluded
}

/** v1.0.30: move confirmation state based on the current faces in the database. */
data class SplitSelection(
    val loaded: Boolean = false,
    val anchors: Set<Long> = emptySet(),
    val includedAnchors: Set<Long> = emptySet(),
    val removed: Set<Long> = emptySet(),
    val unavailable: Set<Long> = emptySet(),
    val notice: String? = null
) {
    fun included(id: Long): Boolean =
        loaded && id !in removed && id !in unavailable && (id !in anchors || id in includedAnchors)

    fun finalIds(ids: Collection<Long>): Set<Long> = ids.filter { included(it) }.toSet()

    fun excluded(faces: List<com.photosearch.data.FaceEntity>): Set<Long> =
        if (loaded) faces.map { it.id }.filter { !included(it) }.toSet()
        else faces.filter { it.confirmed == 1 }.map { it.id }.toSet()

    fun toggle(id: Long): SplitSelection {
        if (!loaded || id in unavailable) return this
        return if (id in anchors) {
            if (included(id)) copy(includedAnchors = includedAnchors - id)
            else copy(includedAnchors = includedAnchors + id, removed = removed - id)
        } else copy(removed = if (id in removed) removed - id else removed + id)
    }

    fun refresh(personId: Long, faces: List<com.photosearch.data.FaceEntity>, current: List<com.photosearch.data.FaceEntity>): SplitSelection {
        val byId = current.filter { it.personId == personId }.associateBy { it.id }
        val ids = faces.map { it.id }.toSet()
        val nowAnchors = ids.filter { byId[it]?.confirmed == 1 }.toSet()
        val missing = ids - byId.keys
        val newlyAnchored = if (loaded) nowAnchors - anchors else emptySet()
        val released = if (loaded) (anchors - nowAnchors).filter { it !in includedAnchors }.toSet() else emptySet()
        val parts = ArrayList<String>()
        if (newlyAnchored.isNotEmpty()) parts.add("기준 얼굴이 된 얼굴 ${newlyAnchored.size}개를 옮길 목록에서 뺐어요.")
        if (missing.isNotEmpty() && (!loaded || missing != unavailable)) parts.add("다른 인물로 옮겨졌거나 없어진 얼굴 ${missing.size}개는 옮기지 않아요.")
        return copy(
            loaded = true,
            anchors = nowAnchors,
            includedAnchors = includedAnchors.intersect(nowAnchors),
            removed = removed + released,
            unavailable = missing,
            notice = if (parts.isNotEmpty()) parts.joinToString(" ") else notice
        )
    }
}

data class YearSaveResult(val saved: Int, val requested: Int, val error: String? = null) {
    val success: Boolean get() = error == null && saved > 0
    fun message(): String = when {
        error != null -> "기준 얼굴을 저장하지 못했어요. $error"
        saved == 0 -> "기준 얼굴을 저장하지 못했어요. 고른 얼굴이 다른 인물로 옮겨졌거나 없어졌는지 확인해 주세요."
        saved < requested -> "고른 ${requested}개 중 ${saved}개를 기준 얼굴로 저장했어요. ${requested - saved}개는 다른 인물로 옮겨졌거나 없어져서 저장하지 않았어요."
        else -> "${saved}개 얼굴을 기준 얼굴로 저장했어요."
    }
}
