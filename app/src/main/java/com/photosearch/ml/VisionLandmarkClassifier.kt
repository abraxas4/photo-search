package com.photosearch.ml

import android.content.Context
import android.graphics.Bitmap
import com.photosearch.utils.AppLogger
import org.json.JSONObject
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/**
 * Vision-based landmark classifier using Google's on-device landmark TFLite models
 * (landmarks_classifier_<continent>_V1, Kaggle google/landmarks/tfLite).
 *
 * Model facts (checked against the shipped files):
 * - input: uint8 [1, 321, 321, 3], raw RGB 0..255 (no normalization)
 * - output: float32 [1, N] per-class scores in 0..1 (independent scores, NOT softmax;
 *   thousands of classes can be above 0.3 at once), so only the top-1 class is used.
 * - labels: assets/landmark_models/<continent>_labels.txt (one English name per line,
 *   line i = output index i), extracted from the model's embedded probability-labels-en.txt.
 *
 * Models and labels are loaded lazily per continent to keep memory low.
 */
class VisionLandmarkClassifier(private val context: Context) {

    companion object {
        // LIMIT: Minimum confidence threshold for landmark recognition
        // 0.9 per user request (user previously approved 0.3; 0.9 chosen after box tests)
        // Logs LANDMARK_LOW_CONF when the top-1 score is below threshold
        const val LANDMARK_CONFIDENCE_THRESHOLD = 0.9f

        private const val MODEL_INPUT_SIZE = 321
        private const val PIXEL_SIZE = 3 // RGB

        private val CONTINENTS = listOf(
            "europe", "asia", "north_america", "south_america", "africa", "oceania_antarctica"
        )

        private fun modelPath(continent: String) = "landmark_models/$continent.tflite"
        private fun labelsPath(continent: String) = "landmark_models/${continent}_labels.txt"
    }

    data class LandmarkLabel(
        val nameEn: String,
        val nameKo: String
    ) {
        fun toBilingualTag(): String = if (nameKo.isNotEmpty() && nameKo != nameEn) {
            "$nameEn/$nameKo"
        } else {
            nameEn
        }
    }

    private data class Prediction(val continent: String, val index: Int, val label: String, val score: Float)

    private val interpreters = mutableMapOf<String, Interpreter>()
    private val labelMaps = mutableMapOf<String, List<String>>()
    private val failedContinents = mutableSetOf<String>()
    private val koreanLookup = mutableMapOf<String, LandmarkLabel>()
    private var initialized = false
    private var koreanCoverage = 0.0

    @Synchronized
    fun initialize(): Boolean {
        if (initialized) return true
        try {
            loadKoreanLabelMappings()
            val available = CONTINENTS.filter { assetExists(modelPath(it)) && assetExists(labelsPath(it)) }
            initialized = available.isNotEmpty()
            if (initialized) {
                AppLogger.i("VisionLandmarkClassifier", "Vision landmark classifier ready (${available.size} / ${CONTINENTS.size} models present: ${available.joinToString()}; loaded on first use)")
            } else {
                AppLogger.w("VisionLandmarkClassifier", "LIMIT: No vision landmark models found in assets/landmark_models")
            }
            return initialized
        } catch (e: Exception) {
            AppLogger.e("VisionLandmarkClassifier", "Failed to initialize vision landmark classifier", e)
            return false
        }
    }

    private fun assetExists(path: String): Boolean = try {
        context.assets.openFd(path).use { true }
    } catch (e: Exception) {
        // openFd fails for compressed assets; fall back to open()
        try { context.assets.open(path).use { true } } catch (e2: Exception) { false }
    }

    private fun getInterpreter(continent: String): Interpreter? {
        interpreters[continent]?.let { return it }
        if (continent in failedContinents) return null
        return try {
            val options = Interpreter.Options().apply { setNumThreads(2) }
            val interpreter = Interpreter(loadModelFile(modelPath(continent)), options)
            val labels = context.assets.open(labelsPath(continent)).bufferedReader(Charsets.UTF_8).use { r ->
                r.readLines().let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }
            }
            val inT = interpreter.getInputTensor(0)
            val outShape = interpreter.getOutputTensor(0).shape()
            if (outShape.size != 2 || outShape[1] != labels.size) {
                AppLogger.w("VisionLandmarkClassifier", "LABEL_MISMATCH: $continent model has ${outShape.contentToString()} outputs but ${labels.size} labels")
            }
            interpreters[continent] = interpreter
            labelMaps[continent] = labels
            AppLogger.i("VisionLandmarkClassifier", "Loaded $continent model (input ${inT.shape().contentToString()} ${inT.dataType()}, ${labels.size} labels)")
            interpreter
        } catch (e: Throwable) {
            failedContinents.add(continent)
            AppLogger.w("VisionLandmarkClassifier", "Failed to load $continent model: ${e.message}")
            null
        }
    }

    private fun loadKoreanLabelMappings() {
        try {
            val json = context.assets.open("landmark_labels_lookup.json").bufferedReader().use { it.readText() }
            val root = JSONObject(json)
            val lookupObj = root.optJSONObject("lookup")
            if (lookupObj != null) {
                val keys = lookupObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val labelObj = lookupObj.getJSONObject(key)
                    koreanLookup[key] = LandmarkLabel(labelObj.getString("en"), labelObj.optString("ko", ""))
                }
            }
            koreanCoverage = root.optDouble("korean_coverage_pct", 0.0)
            AppLogger.i("VisionLandmarkClassifier", "Loaded landmark Korean lookup: ${koreanLookup.size} entries")
        } catch (e: Exception) {
            AppLogger.w("VisionLandmarkClassifier", "Failed to load Korean label lookup: ${e.message}")
            koreanCoverage = 0.0
        }
    }

    /** Returns "English/한글" if a Korean name is known, otherwise the English name. */
    private fun lookupKoreanName(englishLabel: String): String {
        val normalized = englishLabel.lowercase()
        koreanLookup[normalized]?.let { return LandmarkLabel(englishLabel, it.nameKo).toBilingualTag() }
        koreanLookup[normalized.replace(" ", "")]?.let { return LandmarkLabel(englishLabel, it.nameKo).toBilingualTag() }
        koreanLookup[normalized.replace("-", " ")]?.let { return LandmarkLabel(englishLabel, it.nameKo).toBilingualTag() }
        return englishLabel
    }

    /**
     * Classify the landmark in the image.
     * With GPS: runs only the model for that continent.
     * Without GPS: runs Europe and Asia and keeps only the single best-scoring answer
     * (each model always names one of its own landmarks, so keeping both would add a wrong tag).
     * @return at most one bilingual landmark tag
     */
    @Synchronized
    fun classifyLandmarks(bitmap: Bitmap, latitude: Double? = null, longitude: Double? = null): List<String> {
        if (!initialized && !initialize()) {
            AppLogger.d("VisionLandmarkClassifier", "LANDMARK_SKIP: No models available")
            return emptyList()
        }
        var resized: Bitmap? = null
        try {
            val continentsToRun = if (latitude != null && longitude != null) {
                listOf(getContinentFromGPS(latitude, longitude))
            } else {
                listOf("europe", "asia")
            }

            resized = Bitmap.createScaledBitmap(bitmap, MODEL_INPUT_SIZE, MODEL_INPUT_SIZE, true)
            val pixels = IntArray(MODEL_INPUT_SIZE * MODEL_INPUT_SIZE)
            resized.getPixels(pixels, 0, MODEL_INPUT_SIZE, 0, 0, MODEL_INPUT_SIZE, MODEL_INPUT_SIZE)

            var best: Prediction? = null
            for (continent in continentsToRun) {
                val interpreter = getInterpreter(continent) ?: continue
                val p = runInference(interpreter, pixels, continent) ?: continue
                if (best == null || p.score > best.score) best = p
            }
            val top = best ?: return emptyList()
            return if (top.score >= LANDMARK_CONFIDENCE_THRESHOLD) {
                val tag = lookupKoreanName(top.label)
                AppLogger.d("VisionLandmarkClassifier", "LANDMARK_DETECTED: $tag (${top.continent}#${top.index}, confidence: ${String.format("%.3f", top.score)})")
                listOf(tag)
            } else {
                AppLogger.d("VisionLandmarkClassifier", "LANDMARK_LOW_CONF: ${top.label} (${top.continent}, confidence: ${String.format("%.3f", top.score)} < $LANDMARK_CONFIDENCE_THRESHOLD)")
                emptyList()
            }
        } catch (e: Throwable) {
            AppLogger.e("VisionLandmarkClassifier", "Vision landmark classification failed", e)
            return emptyList()
        } finally {
            if (resized != null && resized !== bitmap) resized.recycle()
        }
    }

    private fun runInference(interpreter: Interpreter, pixels: IntArray, continent: String): Prediction? {
        val inputType = interpreter.getInputTensor(0).dataType()
        val input = if (inputType == DataType.UINT8) toUint8Buffer(pixels) else toFloatBuffer(pixels)

        val numClasses = interpreter.getOutputTensor(0).shape()[1]
        val output = Array(1) { FloatArray(numClasses) }
        interpreter.run(input, output)

        val scores = output[0]
        var bestIdx = 0
        var bestScore = Float.NEGATIVE_INFINITY
        for (i in scores.indices) {
            if (scores[i] > bestScore) { bestScore = scores[i]; bestIdx = i }
        }
        val labels = labelMaps[continent]
        val label = labels?.getOrNull(bestIdx)?.takeIf { it.isNotBlank() } ?: return null
        return Prediction(continent, bestIdx, label, bestScore)
    }

    private fun toUint8Buffer(pixels: IntArray): ByteBuffer {
        val buffer = ByteBuffer.allocateDirect(MODEL_INPUT_SIZE * MODEL_INPUT_SIZE * PIXEL_SIZE)
        buffer.order(ByteOrder.nativeOrder())
        for (value in pixels) {
            buffer.put(((value shr 16) and 0xFF).toByte())
            buffer.put(((value shr 8) and 0xFF).toByte())
            buffer.put((value and 0xFF).toByte())
        }
        buffer.rewind()
        return buffer
    }

    private fun toFloatBuffer(pixels: IntArray): ByteBuffer {
        val buffer = ByteBuffer.allocateDirect(4 * MODEL_INPUT_SIZE * MODEL_INPUT_SIZE * PIXEL_SIZE)
        buffer.order(ByteOrder.nativeOrder())
        for (value in pixels) {
            buffer.putFloat(((value shr 16) and 0xFF) / 255.0f)
            buffer.putFloat(((value shr 8) and 0xFF) / 255.0f)
            buffer.putFloat((value and 0xFF) / 255.0f)
        }
        buffer.rewind()
        return buffer
    }

    private fun getContinentFromGPS(lat: Double, lon: Double): String {
        return when {
            lat >= 35.0 && lat <= 72.0 && lon >= -25.0 && lon <= 45.0 -> "europe"
            lat >= -10.0 && lat <= 60.0 && lon >= 60.0 && lon <= 180.0 -> "asia"
            lat >= 15.0 && lat <= 72.0 && lon >= -170.0 && lon <= -50.0 -> "north_america"
            lat >= -56.0 && lat <= 15.0 && lon >= -82.0 && lon <= -35.0 -> "south_america"
            lat >= -35.0 && lat <= 37.0 && lon >= -18.0 && lon <= 52.0 -> "africa"
            else -> "oceania_antarctica"
        }
    }

    private fun loadModelFile(path: String): MappedByteBuffer {
        context.assets.openFd(path).use { fd ->
            FileInputStream(fd.fileDescriptor).use { input ->
                return input.channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
            }
        }
    }

    @Synchronized
    fun close() {
        interpreters.values.forEach { it.close() }
        interpreters.clear()
        labelMaps.clear()
        initialized = false
    }
}
