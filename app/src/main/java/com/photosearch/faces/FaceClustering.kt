package com.photosearch.faces

import kotlin.math.sqrt

/**
 * Pure (Android-free, unit-tested) incremental clustering. Each cluster keeps the SUM of its members'
 * L2-normalised embeddings; similarity = cosine(face, normalised sum). A new face joins the best cluster if
 * it passes the threshold for that cluster (named -> FACE_AUTO_ASSIGN_SIM, unnamed -> FACE_CLUSTER_SIM),
 * otherwise it starts a new cluster.
 */
class FaceClustering(
    private val clusterSim: Float = FaceConfig.FACE_CLUSTER_SIM,
    private val autoAssignSim: Float = FaceConfig.FACE_AUTO_ASSIGN_SIM
) {
    class Cluster(val id: Long, var named: Boolean, val sum: FloatArray, var count: Int)

    enum class Kind { AUTO_ASSIGN, JOIN, NEW }

    data class Decision(val kind: Kind, val clusterId: Long?, val bestClusterId: Long?, val bestSim: Float, val threshold: Float)

    private val clusters = LinkedHashMap<Long, Cluster>()

    val size: Int get() = clusters.size
    fun cluster(id: Long): Cluster? = clusters[id]

    fun put(id: Long, named: Boolean, members: List<FloatArray>) {
        val dim = members.firstOrNull()?.size ?: 128
        val sum = FloatArray(dim)
        members.forEach { m -> for (i in sum.indices) sum[i] += m[i] }
        clusters[id] = Cluster(id, named, sum, members.size)
    }

    fun remove(id: Long) { clusters.remove(id) }

    fun setNamed(id: Long, named: Boolean) { clusters[id]?.named = named }

    /** Decide where a face goes, without changing anything. */
    fun decide(e: FloatArray): Decision {
        var best: Cluster? = null
        var bestSim = -2f
        for (c in clusters.values) {
            if (c.count == 0) continue
            val s = cosineToSum(e, c.sum)
            if (s > bestSim) { bestSim = s; best = c }
        }
        if (best == null) return Decision(Kind.NEW, null, null, Float.NaN, clusterSim)
        val th = if (best.named) autoAssignSim else clusterSim
        return if (bestSim >= th) {
            Decision(if (best.named) Kind.AUTO_ASSIGN else Kind.JOIN, best.id, best.id, bestSim, th)
        } else {
            Decision(Kind.NEW, null, best.id, bestSim, th)
        }
    }

    fun add(clusterId: Long, e: FloatArray) {
        val c = clusters.getOrPut(clusterId) { Cluster(clusterId, false, FloatArray(e.size), 0) }
        for (i in e.indices) c.sum[i] += e[i]
        c.count++
    }

    fun subtract(clusterId: Long, e: FloatArray) {
        val c = clusters[clusterId] ?: return
        for (i in e.indices) c.sum[i] -= e[i]
        c.count--
        if (c.count <= 0) clusters.remove(clusterId)
    }

    /** Merge cluster [from] into [into]. */
    fun merge(from: Long, into: Long) {
        val f = clusters.remove(from) ?: return
        val t = clusters.getOrPut(into) { Cluster(into, false, FloatArray(f.sum.size), 0) }
        for (i in f.sum.indices) t.sum[i] += f.sum[i]
        t.count += f.count
    }

    companion object {
        fun l2normalize(v: FloatArray): FloatArray {
            var n = 0.0
            for (x in v) n += x * x
            val inv = if (n > 0) (1.0 / sqrt(n)).toFloat() else 0f
            return FloatArray(v.size) { v[it] * inv }
        }

        fun cosine(a: FloatArray, b: FloatArray): Float {
            var dot = 0.0; var na = 0.0; var nb = 0.0
            for (i in a.indices) { dot += a[i] * b[i]; na += a[i] * a[i]; nb += b[i] * b[i] }
            return if (na == 0.0 || nb == 0.0) 0f else (dot / (sqrt(na) * sqrt(nb))).toFloat()
        }

        fun cosineToSum(e: FloatArray, sum: FloatArray): Float = cosine(e, sum)

        fun toBytes(v: FloatArray): ByteArray {
            val bb = java.nio.ByteBuffer.allocate(v.size * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            v.forEach { bb.putFloat(it) }
            return bb.array()
        }

        fun fromBytes(b: ByteArray): FloatArray {
            val bb = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            return FloatArray(b.size / 4) { bb.getFloat() }
        }
    }
}
