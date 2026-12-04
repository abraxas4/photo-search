package com.photosearch.faces

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import com.photosearch.utils.AppLogger
import kotlinx.coroutines.suspendCancellableCoroutine
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * A face found in an upright photo: normalised box + L2-normalised 128-d embedding. [labelsSwapped]: ML Kit's
 * left/right landmarks fitted the face only the other way round (see FaceAligner.alignFromSubjectLandmarks).
 */
class DetectedFace(val left: Float, val top: Float, val right: Float, val bottom: Float, val embedding: FloatArray, val aligned: Boolean, val labelsSwapped: Boolean = false)

/**
 * On-device face pipeline: ML Kit face detection (bundled model, no network) -> 4-point similarity
 * alignment to 112x112 -> MobileFaceNet (TFLite, Apache-2.0) embedding.
 */
class FaceEngine(private val context: Context) {

    companion object {
        const val MODEL_PATH = "face_models/mobilefacenet.tflite"
    }

    private val detector by lazy {
        val opts = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
            .setContourMode(FaceDetectorOptions.CONTOUR_MODE_NONE)
            .setMinFaceSize(FaceConfig.FACE_DETECTOR_MIN_FACE_SIZE)
            .build()
        AppLogger.i("FaceEngine", "FACE_DETECTOR_CONFIG: ML Kit accurate mode, landmarks=all, minFaceSize=${FaceConfig.FACE_DETECTOR_MIN_FACE_SIZE} (faces narrower than this fraction of the image are not reported by ML Kit); ${FaceConfig.describe()}")
        FaceDetection.getClient(opts)
    }

    private val interpreter: Interpreter by lazy {
        val fd = context.assets.openFd(MODEL_PATH)
        val buf: MappedByteBuffer = FileInputStream(fd.fileDescriptor).channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
        val itp = Interpreter(buf, Interpreter.Options().apply { setNumThreads(2) })
        AppLogger.i("FaceEngine", "Loaded MobileFaceNet (input ${itp.getInputTensor(0).shape().contentToString()}, output ${itp.getOutputTensor(0).shape().contentToString()})")
        itp
    }

    private val size = FaceConfig.FACE_INPUT_SIZE
    private val input: ByteBuffer by lazy { ByteBuffer.allocateDirect(size * size * 3 * 4).order(ByteOrder.nativeOrder()) }
    private val pixels = IntArray(size * size)

    /** [upright] must be ARGB_8888 and already rotated per EXIF. */
    suspend fun detectAndEmbed(upright: Bitmap, uriForLog: String): List<DetectedFace> {
        val faces = suspendCancellableCoroutine { cont ->
            detector.process(InputImage.fromBitmap(upright, 0))
                .addOnSuccessListener { cont.resume(it) }
                .addOnFailureListener { cont.resumeWithException(it) }
        }
        if (faces.isEmpty()) return emptyList()
        val w = upright.width.toFloat()
        val h = upright.height.toFloat()
        val out = ArrayList<DetectedFace>(faces.size)
        val swapNotes = ArrayList<String>()
        for (f in faces) {
            // ML Kit LEFT/RIGHT are documented as the subject's left/right (image right/left); the geometry decides.
            fun p(type: Int) = f.getLandmark(type)?.position?.let { floatArrayOf(it.x, it.y) }
            val al = FaceAligner.alignFromSubjectLandmarks(
                subjectLeftEye = p(FaceLandmark.LEFT_EYE), subjectRightEye = p(FaceLandmark.RIGHT_EYE),
                subjectLeftMouth = p(FaceLandmark.MOUTH_LEFT), subjectRightMouth = p(FaceLandmark.MOUTH_RIGHT)
            )
            val t = al?.transform
            if (al != null) {
                if (al.labelsSwapped) { alignSwapped++; swapNotes.add("rms ${"%.1f".format(al.rms)} vs ${"%.1f".format(al.otherRms)} px") } else alignAsDocumented++
            }
            val crop = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(crop)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
            val box: Rect = f.boundingBox
            if (t != null) {
                val m = Matrix()
                m.setValues(floatArrayOf(t[0], -t[1], t[2], t[1], t[0], t[3], 0f, 0f, 1f))
                canvas.drawBitmap(upright, m, paint)
            } else {
                // Not a filter: the face is kept, only aligned by its box instead of by its eyes.
                AppLogger.w("FaceEngine", "FACE_NO_LANDMARKS: no eye landmarks for a face in $uriForLog, using box crop (embedding less reliable)")
                val m = Matrix()
                m.setRectToRect(android.graphics.RectF(box), android.graphics.RectF(0f, 0f, size.toFloat(), size.toFloat()), Matrix.ScaleToFit.FILL)
                canvas.drawBitmap(upright, m, paint)
            }
            val e = embed(crop)
            crop.recycle()
            out.add(DetectedFace(
                (box.left / w).coerceIn(0f, 1f), (box.top / h).coerceIn(0f, 1f),
                (box.right / w).coerceIn(0f, 1f), (box.bottom / h).coerceIn(0f, 1f),
                e, t != null, al?.labelsSwapped == true
            ))
        }
        if (swapNotes.isNotEmpty()) {
            val first = !swapLogged; swapLogged = true
            AppLogger.i("FaceEngine", "FACE_ALIGN_LABELS_SWAPPED: ${swapNotes.size} of ${faces.size} faces in $uriForLog fit only with ML Kit's left/right the other way round (${swapNotes.joinToString("; ")}); " +
                "so far this run: $alignSwapped swapped, $alignAsDocumented as documented" +
                if (first) ". Faces indexed before v1.0.13 were cropped the wrong way: run Index Now" else "")
        }
        return out
    }

    /** v1.0.13 alignment check counters (this process). */
    @Volatile var alignSwapped = 0; private set
    @Volatile var alignAsDocumented = 0; private set
    @Volatile private var swapLogged = false

    private fun embed(crop: Bitmap): FloatArray {
        crop.getPixels(pixels, 0, size, 0, 0, size, size)
        input.rewind()
        for (px in pixels) {
            // RGB, (v - 127.5) / 128 — same as the box measurement (RGB beat BGR on LFW: 99.3% vs 99.1%)
            input.putFloat((((px shr 16) and 0xFF) - 127.5f) / 128f)
            input.putFloat((((px shr 8) and 0xFF) - 127.5f) / 128f)
            input.putFloat(((px and 0xFF) - 127.5f) / 128f)
        }
        input.rewind()
        val output = Array(1) { FloatArray(interpreter.getOutputTensor(0).shape()[1]) }
        interpreter.run(input, output)
        return FaceClustering.l2normalize(output[0])
    }

    fun close() {
        try { detector.close() } catch (_: Throwable) {}
    }
}
