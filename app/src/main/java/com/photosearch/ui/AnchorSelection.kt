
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
