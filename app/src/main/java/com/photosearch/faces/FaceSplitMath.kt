package com.photosearch.faces

import com.photosearch.utils.Limits

/** v1.0.25: pure scoring helpers for the face split / anchor-based cleanup (unit-tested without a DB). */
object FaceSplitMath {
    /** Mean cosine of [e] to its [k] most similar anchors (fewer if there are fewer anchors). NaN if no anchors. */
    fun topKMean(e: FloatArray, anchors: List<FloatArray>, k: Int = Limits.FACE_SPLIT_TOP_K): Float {
        if (anchors.isEmpty()) return Float.NaN
        val sims = anchors.map { FaceClustering.cosine(e, it) }.sortedDescending()
        val n = minOf(k, sims.size)
        var s = 0f
        for (i in 0 until n) s += sims[i]
        return s / n
    }

    enum class Verdict { PROPOSE, BELOW_GATE, MARGIN_SOURCE, NOT_BEST_OTHER, NO_TARGET_ANCHORS }

    /**
     * Proposal rule for moving face x from the source person to target N:
     * v1.0.26: B >= FACE_AUTO_ASSIGN_SIM, B - A >= margin (margin only against the source person), and
     * (rule "N must be top-1") B >= bestOther, where bestOther is the best score against any OTHER person's
     * confirmed anchors (NaN if none). No margin against other persons, so fragments of the same child do not block N.
     */
    fun judge(a: Float, b: Float, bestOther: Float, margin: Float = Limits.FACE_SPLIT_MARGIN): Verdict {
        if (b.isNaN()) return Verdict.NO_TARGET_ANCHORS
        if (b < FaceConfig.FACE_AUTO_ASSIGN_SIM) return Verdict.BELOW_GATE
        if (!a.isNaN() && b - a < margin) return Verdict.MARGIN_SOURCE
        if (!bestOther.isNaN() && b < bestOther) return Verdict.NOT_BEST_OTHER
        return Verdict.PROPOSE
    }

    /** Years that have faces of the person but no confirmed anchor face. */
    fun missingYears(faceYears: Collection<Int?>, anchorYears: Collection<Int?>): List<Int> {
        val anchors = anchorYears.filterNotNull().toSet()
        return faceYears.filterNotNull().toSet().filter { it !in anchors }.sorted()
    }
}
