package com.photosearch.faces

import com.photosearch.utils.Limits
import java.util.PriorityQueue

/** v1.0.32: average-linkage grouping of the faces the user selected as "not this person". */
object MultiSplitMath {
    class Item(val id: Long, val photoUri: String, val embedding: FloatArray)

    private class Cand(val avg: Double, val i: Int, val j: Int, val vi: Int, val vj: Int)

    /**
     * v1.0.33: same average-linkage result as before, computed from one pairwise similarity matrix.
     * Cluster-pair sums are updated by addition when two clusters merge (Lance-Williams), and only pairs whose
     * average is >= [threshold] are kept in a max-heap, so each merge does not rescan every face pair.
     * Groups that share a photo are never merged. Result groups are ordered by their smallest face id.
     * [checkCancelled] is called regularly and may throw to stop. [onProgress] receives 0..1.
     */
    fun cluster(
        items: List<Item>,
        threshold: Float = Limits.FACE_MULTI_SPLIT_CLUSTER_SIM,
        onSamePhotoBlock: ((List<Long>, List<Long>, Float) -> Unit)? = null,
        checkCancelled: (() -> Unit)? = null,
        onProgress: ((Float) -> Unit)? = null
    ): List<List<Long>> {
        val sorted = items.sortedBy { it.id }
        val n = sorted.size
        if (n <= 1) return if (n == 1) listOf(listOf(sorted[0].id)) else emptyList()
        val photoIds = HashMap<String, Int>()
        val photo = IntArray(n) { photoIds.getOrPut(sorted[it].photoUri) { photoIds.size } }
        val sim = FloatArray(n * n)
        for (i in 0 until n) {
            checkCancelled?.invoke()
            val ei = sorted[i].embedding
            for (j in i + 1 until n) {
                val s = FaceClustering.cosine(ei, sorted[j].embedding)
                sim[i * n + j] = s
                sim[j * n + i] = s
            }
            onProgress?.invoke(0.7f * (i + 1) / n)
        }
        // Sum of cross similarities between clusters, indexed by cluster slot.
        val sum = DoubleArray(n * n)
        for (k in sim.indices) sum[k] = sim[k].toDouble()
        val size = IntArray(n) { 1 }
        val alive = BooleanArray(n) { true }
        val version = IntArray(n)
        val photos = Array(n) { hashSetOf(photo[it]) }
        val members = Array(n) { mutableListOf(sorted[it].id) }
        val heap = PriorityQueue<Cand>(compareByDescending<Cand> { it.avg }.thenBy { it.i }.thenBy { it.j })
        val thr = threshold.toDouble()
        for (i in 0 until n) for (j in i + 1 until n) {
            if (photo[i] != photo[j] && sum[i * n + j] >= thr) heap.add(Cand(sum[i * n + j], i, j, 0, 0))
        }
        var merges = 0
        while (heap.isNotEmpty()) {
            checkCancelled?.invoke()
            val c = heap.poll()
            val i = c.i
            val j = c.j
            if (!alive[i] || !alive[j] || version[i] != c.vi || version[j] != c.vj) continue
            if (photos[i].any { it in photos[j] }) {
                onSamePhotoBlock?.invoke(members[i].toList(), members[j].toList(), c.avg.toFloat())
                continue
            }
            // merge j into i
            members[i].addAll(members[j])
            photos[i].addAll(photos[j])
            alive[j] = false
            version[i]++
            version[j]++
            val si = size[i]
            val sj = size[j]
            for (k in 0 until n) {
                if (!alive[k] || k == i) continue
                val s = sum[i * n + k] + sum[j * n + k]
                sum[i * n + k] = s
                sum[k * n + i] = s
                val avg = s / ((si + sj).toDouble() * size[k])
                if (avg >= thr) {
                    val a = minOf(i, k)
                    val b = maxOf(i, k)
                    heap.add(Cand(avg, a, b, version[a], version[b]))
                }
            }
            size[i] = si + sj
            merges++
            onProgress?.invoke(0.7f + 0.3f * merges / n)
        }
        onProgress?.invoke(1f)
        return (0 until n).filter { alive[it] }.map { k -> members[k].sorted() }.sortedBy { it.first() }
    }
}
