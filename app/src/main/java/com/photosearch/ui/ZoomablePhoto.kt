package com.photosearch.ui

import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.size.Precision
import coil.size.Size
import com.photosearch.utils.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * v1.0.14: one page of the full-screen viewer with pinch-to-zoom, double-tap zoom (1x <-> 2.5x) and pan.
 * At 1x one-finger horizontal drags are not consumed, so the pager swipes between photos. When zoomed,
 * the pager is disabled ([onZoomChanged]) and drags pan the image. Zoom resets when [isCurrent] becomes false.
 * While zoomed, a higher-resolution decode is loaded (the image's own resolution, within a memory budget).
 */
@Composable
fun ZoomablePhoto(
    uri: String,
    isCurrent: Boolean,
    onZoomChanged: (Boolean) -> Unit,
    onTap: () -> Unit
) {
    val context = LocalContext.current
    var zoom by remember(uri) { mutableStateOf(ZoomMath.State()) }
    var imgSize by remember(uri) { mutableStateOf(IntSize(0, 0)) }       // image pixels (bounds; ignores EXIF rotation, pan limits are approximate only)
    var hiRes by remember(uri) { mutableStateOf<ImageRequest?>(null) }

    LaunchedEffect(isCurrent) { if (!isCurrent && zoom != ZoomMath.State()) zoom = ZoomMath.State() }
    LaunchedEffect(zoom.isZoomed, isCurrent) { if (isCurrent) onZoomChanged(zoom.isZoomed) }

    // Higher-resolution image once zoomed
    LaunchedEffect(zoom.isZoomed) {
        if (zoom.isZoomed && hiRes == null) {
            hiRes = withContext(Dispatchers.IO) {
                try {
                    val u = Uri.parse(uri)
                    val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    context.contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it, null, b) }
                    val w = b.outWidth; val h = b.outHeight
                    if (w <= 0 || h <= 0) return@withContext null
                    val rt = Runtime.getRuntime()
                    val budget = ZoomMath.zoomBudgetBytes(rt.maxMemory(), rt.totalMemory() - rt.freeMemory())
                    val sample = ZoomMath.decodeSample(w, h, budget)
                    if (sample > 1) AppLogger.i("Zoom", "ZOOM_IMAGE_CAPPED: $uri ${w}x$h decoded at 1/$sample (budget ${budget shr 20} MB, a quarter of the free heap, max 96 MB)")
                    else AppLogger.d("Zoom", "ZOOM_IMAGE_FULL: $uri ${w}x$h decoded at full resolution (budget ${budget shr 20} MB)")
                    ImageRequest.Builder(context).data(u)
                        .size(Size((w / sample).coerceAtLeast(1), (h / sample).coerceAtLeast(1)))
                        .precision(Precision.INEXACT)
                        .memoryCacheKey("zoom:$uri:$sample")
                        .build()
                } catch (e: Exception) {
                    AppLogger.w("Zoom", "ZOOM_IMAGE_FAILED: $uri ${e.javaClass.simpleName}: ${e.message}")
                    null
                }
            }
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val boxW = constraints.maxWidth.toFloat()
        val boxH = constraints.maxHeight.toFloat()
        val imgW = if (imgSize.width > 0) imgSize.width.toFloat() else boxW
        val imgH = if (imgSize.height > 0) imgSize.height.toFloat() else boxH

        androidx.compose.foundation.layout.Box(
            Modifier
                .fillMaxSize()
                .pointerInput(uri) {
                    detectTapGestures(
                        onTap = { onTap() },
                        onDoubleTap = { p ->
                            zoom = ZoomMath.doubleTap(zoom, p.x - boxW / 2f, p.y - boxH / 2f, imgW, imgH, boxW, boxH)
                        }
                    )
                }
                .pointerInput(uri) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        do {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.count { it.pressed }
                            if (pressed >= 2 || zoom.isZoomed) {
                                val z = if (pressed >= 2) event.calculateZoom() else 1f
                                val pan = event.calculatePan()
                                val c = event.calculateCentroid(useCurrent = true)
                                if (c != Offset.Unspecified && (z != 1f || pan != Offset.Zero)) {
                                    zoom = ZoomMath.transform(zoom, z, pan.x, pan.y, c.x - boxW / 2f, c.y - boxH / 2f, imgW, imgH, boxW, boxH)
                                }
                                event.changes.forEach { if (it.positionChanged()) it.consume() }
                            }
                        } while (event.changes.any { it.pressed })
                    }
                }
        ) {
            val layer = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = zoom.scale; scaleY = zoom.scale
                    translationX = zoom.offsetX; translationY = zoom.offsetY
                }
            AsyncImage(
                model = Uri.parse(uri),
                contentDescription = null,
                modifier = layer,
                contentScale = ContentScale.Fit,
                onSuccess = { st ->
                    val d = st.result.drawable
                    if (d.intrinsicWidth > 0 && imgSize.width == 0) imgSize = IntSize(d.intrinsicWidth, d.intrinsicHeight)
                }
            )
            if (zoom.isZoomed && hiRes != null) {
                AsyncImage(
                    model = hiRes,
                    contentDescription = null,
                    modifier = layer,
                    contentScale = ContentScale.Fit
                )
            }
        }
    }
}
