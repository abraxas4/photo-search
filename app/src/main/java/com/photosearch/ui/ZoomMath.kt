package com.photosearch.ui

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** v1.0.14: pure math for pinch/double-tap zoom in the full-screen viewer (unit-tested). */
object ZoomMath {
    const val MIN_SCALE = 1f
    const val DOUBLE_TAP_SCALE = 2.5f
    /** Zooming further than the image's own pixels is allowed up to this (beyond that it is only blur). */
    const val MAX_SCALE = 8f

    data class State(val scale: Float = 1f, val offsetX: Float = 0f, val offsetY: Float = 0f) {
        val isZoomed: Boolean get() = scale > MIN_SCALE + 0.01f
    }

    /** Size of the image as drawn with ContentScale.Fit inside the container (before zoom). */
    fun fittedSize(imgW: Float, imgH: Float, boxW: Float, boxH: Float): Pair<Float, Float> {
        if (imgW <= 0f || imgH <= 0f || boxW <= 0f || boxH <= 0f) return boxW to boxH
        val f = min(boxW / imgW, boxH / imgH)
        return imgW * f to imgH * f
    }

    /** Keeps the image covering the container: no empty gap is dragged in on an axis where the image is larger. */
    fun clampOffset(ox: Float, oy: Float, scale: Float, imgW: Float, imgH: Float, boxW: Float, boxH: Float): Pair<Float, Float> {
        val (fw, fh) = fittedSize(imgW, imgH, boxW, boxH)
        val maxX = max(0f, (fw * scale - boxW) / 2f)
        val maxY = max(0f, (fh * scale - boxH) / 2f)
        return ox.coerceIn(-maxX, maxX) to oy.coerceIn(-maxY, maxY)
    }

    /**
     * Applies a gesture: zoom by [zoom] around ([centroidX], [centroidY]) (container coordinates, origin = centre)
     * and pan by ([panX], [panY]). The point under the fingers stays under the fingers.
     */
    fun transform(s: State, zoom: Float, panX: Float, panY: Float, centroidX: Float, centroidY: Float,
                  imgW: Float, imgH: Float, boxW: Float, boxH: Float): State {
        val newScale = (s.scale * zoom).coerceIn(MIN_SCALE, MAX_SCALE)
        val k = newScale / s.scale
        // content point under centroid: (centroid - offset) / scale ; keep it
        var ox = centroidX - (centroidX - s.offsetX) * k + panX
        var oy = centroidY - (centroidY - s.offsetY) * k + panY
        if (newScale <= MIN_SCALE + 0.001f) { ox = 0f; oy = 0f }
        val (cx, cy) = clampOffset(ox, oy, newScale, imgW, imgH, boxW, boxH)
        return State(newScale, cx, cy)
    }

    /** Double tap: 1x -> 2.5x centred on the tap, or back to 1x. */
    fun doubleTap(s: State, tapX: Float, tapY: Float, imgW: Float, imgH: Float, boxW: Float, boxH: Float): State =
        if (s.isZoomed) State()
        else transform(s, DOUBLE_TAP_SCALE / s.scale, 0f, 0f, tapX, tapY, imgW, imgH, boxW, boxH)

    /**
     * Decode size for the zoomed image: the image's own resolution, unless that bitmap would take more than
     * [budgetBytes] (then the largest power-of-two sample that fits). Returns (sampleSize, decodedLongSide).
     */
    fun decodeSample(imgW: Int, imgH: Int, budgetBytes: Long, bytesPerPixel: Int = 4): Int {
        var sample = 1
        while ((imgW.toLong() / sample) * (imgH.toLong() / sample) * bytesPerPixel > budgetBytes && sample < 64) sample *= 2
        return sample
    }

    /** Memory the zoomed bitmap may use: a quarter of the heap still free, never more than 96 MB. */
    fun zoomBudgetBytes(maxHeap: Long, usedHeap: Long): Long =
        min(96L * 1024 * 1024, max(16L * 1024 * 1024, (maxHeap - usedHeap) / 4))

    fun dist(x1: Float, y1: Float, x2: Float, y2: Float) = sqrt((x2 - x1) * (x2 - x1) + (y2 - y1) * (y2 - y1))
    fun near(a: Float, b: Float, eps: Float = 0.01f) = abs(a - b) < eps
}
