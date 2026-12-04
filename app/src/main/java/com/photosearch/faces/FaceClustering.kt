package com.photosearch.faces

import kotlin.math.sqrt

/**
 * Pure (Android-free, unit-tested) incremental clustering. Each cluster keeps the SUM of its members'
 * L2-normalised embeddings; similarity = cosine(face, normalised sum). A new face joins the best cluster if
 * it passes the threshold for that cluster (named -> FACE_AUTO_ASSIGN_SIM, unnamed -> FACE_CLUSTER_SIM),
 * otherwise it starts a new cluster.
 *
 * v1.0.13, learning from the user's corrections: a cluster can carry a [RejectModel] (faces the user took out
 * of it). A face is not given to that cluster when it is at least as similar to the rejected faces as to the
 * cluster itself ([FaceConfig.FACE_REJECT_RULE]); the next best cluster is used instead.
 */
class FaceClustering(
    private val clusterSim: Float = FaceConfig.FACE_CLUSTER_SIM,
    private val autoAssignSim: Float = FaceConfig.FACE_AUTO_ASSIGN_SIM
) {
    class Cluster(val id: Long, var named: Boolean, val sum: FloatArray, var count: Int)

    enum class Kind { AUTO_ASSIGN, JOIN, NEW }

    /**
     * [rejectedClusterId]: the cluster this face would otherwise have gone to (most similar, and at or above its
     * threshold), skipped because a face the user took out of it is at least as similar ([rejectedSim] = face vs
     * that cluster, [rejectSim] = face vs its rejected faces). null when nothing was skipped.
     */
    data class Decision(
        val kind: Kind, val clusterId: Long?, val bestClusterId: Long?, val bestSim: Float, val threshold: Float,
        val rejectedClusterId: Long? = null, val rejectedSim: Float = Float.NaN, val rejectSim: Float = Float.NaN
    )

    private val clusters = LinkedHashMap<Long, Cluster>()
    /** Kept apart from [clusters]: what was learned stays even while a person has no faces counted. */
    private val rejects = HashMap<Long, RejectModel>()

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

    /** Replaces what is known to be "not [id]". */
    fun setRejects(id: Long, members: List<FloatArray>) {
        if (members.isEmpty()) rejects.remove(id) else rejects[id] = RejectModel(clusterSim).also { m -> members.forEach { m.add(it) } }
    }

    /** "[e] is not [id]" (the user took this face out of it). */
    fun addReject(id: Long, e: FloatArray) { rejects.getOrPut(id) { RejectModel(clusterSim) }.add(e) }

    fun rejectCount(id: Long): Int = rejects[id]?.size ?: 0

    /** Similarity of [e] to what the user took out of [id]; NaN if nothing. */
    fun rejectSim(id: Long, e: FloatArray): Float = rejects[id]?.sim(e) ?: Float.NaN

    private fun threshold(c: Cluster) = if (c.named) autoAssignSim else clusterSim

    /** Decide where a face goes, without changing anything. */
    fun decide(e: FloatArray): Decision {
        var best: Cluster? = null
        var bestSim = -2f
        var blocked: Cluster? = null
        var blockedSim = -2f
        var blockedRejectSim = Float.NaN
        for (c in clusters.values) {
            if (c.count == 0) continue
            val s = cosineToSum(e, c.sum)
            if (s <= bestSim) continue
            val r = rejects[c.id]?.sim(e)
            if (r != null && r >= s) {
                if (s > blockedSim) { blocked = c; blockedSim = s; blockedRejectSim = r }
                continue
            }
            bestSim = s; best = c
        }
        // Report a skip only when it changed the outcome: the skipped cluster was the most similar and would have passed.
        val skip = blocked?.takeIf { blockedSim > bestSim && blockedSim >= threshold(it) }
        val rid = skip?.id
        val rs = if (skip != null) blockedSim else Float.NaN
        val rr = if (skip != null) blockedRejectSim else Float.NaN
        if (best == null) return Decision(Kind.NEW, null, null, Float.NaN, clusterSim, rid, rs, rr)
        val th = threshold(best)
        return if (bestSim >= th) {
            Decision(if (best.named) Kind.AUTO_ASSIGN else Kind.JOIN, best.id, best.id, bestSim, th, rid, rs, rr)
        } else {
            Decision(Kind.NEW, null, best.id, bestSim, th, rid, rs, rr)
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

    /** Merge cluster [from] into [into] (what was learned for [from] now holds for [into] too). */
    fun merge(from: Long, into: Long) {
        rejects.remove(from)?.let { r -> val t = rejects.getOrPut(into) { RejectModel(clusterSim) }; r.members.forEach { t.add(it) } }
        val f = clusters.remove(from) ?: return
        val t = clusters.getOrPut(into) { Cluster(into, false, FloatArray(f.sum.size), 0) }
        for (i in f.sum.indices) t.sum[i] += f.sum[i]
        t.count += f.count
    }

    /**
     * Faces the user took out of one person, grouped the same way faces are clustered (a removed face joins the
     * most similar group if cosine >= FACE_CLUSTER_SIM, else starts a group). Comparing a face with a group's mean
     * puts "not this person" on the same footing as the person's own mean: one removed face is a weak example,
     * five removed faces of the same look-alike are a strong one. Several different look-alikes stay apart.
     */
    class RejectModel(private val joinSim: Float = FaceConfig.FACE_CLUSTER_SIM) {
        private val groups = ArrayList<FloatArray>()
        val members = ArrayList<FloatArray>()
        val size: Int get() = members.size
        val groupCount: Int get() = groups.size

        fun add(e: FloatArray) {
            members.add(e)
            var best = -1; var bestSim = -2f
            for ((i, g) in groups.withIndex()) { val s = cosine(e, g); if (s > bestSim) { bestSim = s; best = i } }
            if (best >= 0 && bestSim >= joinSim) { val g = groups[best]; for (i in e.indices) g[i] += e[i] }
            else groups.add(e.copyOf())
        }

        /** Highest similarity of [e] to a group of rejected faces; NaN when there are none. */
        fun sim(e: FloatArray): Float {
            if (groups.isEmpty()) return Float.NaN
            var best = -2f
            for (g in groups) { val s = cosine(e, g); if (s > best) best = s }
            return best
        }

        /** True if [e] goes with the rejected faces rather than with a person whose similarity is [personSim]. */
        fun blocks(e: FloatArray, personSim: Float): Boolean = groups.isNotEmpty() && sim(e) >= personSim

        companion object {
            fun of(members: List<FloatArray>, joinSim: Float = FaceConfig.FACE_CLUSTER_SIM) =
                RejectModel(joinSim).also { m -> members.forEach { m.add(it) } }
        }
    }

    /** [sum] of the [members] faces that make up a person's centre; [how] says where it started (for the log). */
    class Center(val sum: FloatArray, val members: Int, val how: String)

    companion object {
        /**
         * A person's centre that wrong faces cannot drag (for 정리): starts from the face with the most look-alikes
         * (cosine >= [sim]) among at most [sample] faces, then three times: centre = all faces at least [sim] similar
         * to the current centre. A plain mean of a mixed-up person is a blur that every face is a little like; this
         * finds the biggest consistent group. (User-confirmed faces are not used as the start: one unusual confirmed
         * face, e.g. a baby photo, would pull the centre to itself. They are simply never proposed by 정리.)
         */
        fun robustCenter(faces: List<FloatArray>, sim: Float, sample: Int = FaceConfig.FACE_CLEANUP_SAMPLE): Center {
            val dim = faces.firstOrNull()?.size ?: 128
            if (faces.isEmpty()) return Center(FloatArray(dim), 0, "no faces")
            var sum = FloatArray(dim)
            val step = if (faces.size > sample) faces.size.toDouble() / sample else 1.0
            val idx = (0 until minOf(sample, faces.size)).map { (it * step).toInt() }.distinct()
            var best = idx[0]; var bestN = -1
            for (a in idx) {
                var n = 0
                for (b in idx) if (a != b && cosine(faces[a], faces[b]) >= sim) n++
                if (n > bestN) { bestN = n; best = a }
            }
            for (b in idx) if (b == best || cosine(faces[best], faces[b]) >= sim) { val v = faces[b]; for (i in sum.indices) sum[i] += v[i] }
            val how = "the face with the most look-alikes ($bestN of ${idx.size})"
            var members = 0
            repeat(3) {
                val next = FloatArray(dim); var n = 0
                for (f in faces) if (cosine(f, sum) >= sim) { for (i in next.indices) next[i] += f[i]; n++ }
                if (n == 0) return Center(sum, members, how)
                sum = next; members = n
            }
            return Center(sum, members, how)
        }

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
