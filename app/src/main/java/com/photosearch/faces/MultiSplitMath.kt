package com.photosearch.faces

import com.photosearch.utils.Limits

/** v1.0.32: average-linkage grouping of the faces the user selected as "not this person". */
object MultiSplitMath {
    class Item(val id: Long, val photoUri: String, val embedding: FloatArray)

    /**
     * Repeatedly merges the two groups with the highest mean cosine over all cross pairs while that mean is
     * >= [threshold]. Groups that share a photo are never merged. Result groups are ordered by their smallest face id.
     */
    fun cluster(
        items: List<Item>,
        threshold: Float = Limits.FACE_MULTI_SPLIT_CLUSTER_SIM,
        onSamePhotoBlock: ((List<Long>, List<Long>, Float) -> Unit)? = null
    ): List<List<Long>> {
        val sorted = items.sortedBy { it.id }
        val groups = sorted.map { mutableListOf(it) }.toMutableList()
        val loggedBlocks = HashSet<String>()
        while (groups.size > 1) {
            var best = -2f
            var bi = -1
            var bj = -1
            for (i in groups.indices) for (j in i + 1 until groups.size) {
                var sum = 0f
                for (a in groups[i]) for (b in groups[j]) sum += FaceClustering.cosine(a.embedding, b.embedding)
                val avg = sum / (groups[i].size * groups[j].size)
                if (avg < threshold) continue
                val photosI = groups[i].map { it.photoUri }.toHashSet()
                if (groups[j].any { it.photoUri in photosI }) {
                    val key = "$i-$j"
                    if (loggedBlocks.add(key)) onSamePhotoBlock?.invoke(groups[i].map { it.id }, groups[j].map { it.id }, avg)
                    continue
                }
                if (avg > best) { best = avg; bi = i; bj = j }
            }
            if (bi < 0) break
            groups[bi].addAll(groups[bj])
            groups.removeAt(bj)
        }
        return groups.map { g -> g.map { it.id }.sorted() }.sortedBy { it.first() }
    }
}
