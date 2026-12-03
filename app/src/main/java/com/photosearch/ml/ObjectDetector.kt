package com.photosearch.ml

import android.content.Context
import android.graphics.Bitmap
import com.photosearch.data.DetectedTag
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.CompatibilityList
import org.tensorflow.lite.gpu.GpuDelegate
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

class ObjectDetector(private val context: Context) {
    
    private var interpreter: Interpreter? = null
    private var gpuDelegate: GpuDelegate? = null
    
    companion object {
        private const val MODEL_PATH = "yolo11n.tflite"
        private const val INPUT_SIZE = 640
        private const val CONFIDENCE_THRESHOLD = 0.5f
        
        // COCO class names
        val CLASS_NAMES = arrayOf(
            "person", "bicycle", "car", "motorcycle", "airplane", "bus", "train", "truck", "boat",
            "traffic light", "fire hydrant", "stop sign", "parking meter", "bench", "bird", "cat",
            "dog", "horse", "sheep", "cow", "elephant", "bear", "zebra", "giraffe", "backpack",
            "umbrella", "handbag", "tie", "suitcase", "frisbee", "skis", "snowboard", "sports ball",
            "kite", "baseball bat", "baseball glove", "skateboard", "surfboard", "tennis racket",
            "bottle", "wine glass", "cup", "fork", "knife", "spoon", "bowl", "banana", "apple",
            "sandwich", "orange", "broccoli", "carrot", "hot dog", "pizza", "donut", "cake",
            "chair", "couch", "potted plant", "bed", "dining table", "toilet", "tv", "laptop",
            "mouse", "remote", "keyboard", "cell phone", "microwave", "oven", "toaster", "sink",
            "refrigerator", "book", "clock", "vase", "scissors", "teddy bear", "hair drier",
            "toothbrush"
        )
    }
    
    fun initialize(): Boolean {
        return try {
            val model = loadModelFile()
            val options = Interpreter.Options()
            
            // Try to use GPU delegate if available
            try {
                val compatList = CompatibilityList()
                if (compatList.isDelegateSupportedOnThisDevice) {
                    gpuDelegate = GpuDelegate()
                    options.addDelegate(gpuDelegate)
                    com.photosearch.utils.AppLogger.i("ObjectDetector", "Using GPU delegate")
                } else {
                    // Use fewer threads to avoid crashes
                    options.setNumThreads(2)  // Reduced from 4
                    options.setUseXNNPACK(true)
                    com.photosearch.utils.AppLogger.i("ObjectDetector", "Using CPU with XNNPACK (2 threads)")
                }
            } catch (e: Exception) {
                com.photosearch.utils.AppLogger.e("ObjectDetector", "GPU delegate not available, using CPU", e)
                options.setNumThreads(2)
                options.setUseXNNPACK(true)
            }
            
            interpreter = Interpreter(model, options)
            android.util.Log.d("ObjectDetector", "Model loaded successfully")
            true
        } catch (e: Exception) {
            android.util.Log.e("ObjectDetector", "Error initializing model", e)
            false
        }
    }
    
    private fun loadModelFile(): MappedByteBuffer {
        val fileDescriptor = context.assets.openFd(MODEL_PATH)
        val inputStream = FileInputStream(fileDescriptor.fileDescriptor)
        val fileChannel = inputStream.channel
        val startOffset = fileDescriptor.startOffset
        val declaredLength = fileDescriptor.declaredLength
        return fileChannel.map(FileChannel.MapMode.READ_ONLY, startOffset, declaredLength)
    }
    
    fun detectObjects(bitmap: Bitmap): List<DetectedTag> {
        val interp = interpreter ?: run {
            android.util.Log.w("ObjectDetector", "Interpreter not initialized, skipping detection")
            return emptyList()
        }
        
        return try {
            // Preprocess image
            val resizedBitmap = Bitmap.createScaledBitmap(bitmap, INPUT_SIZE, INPUT_SIZE, true)
            val inputBuffer = bitmapToByteBuffer(resizedBitmap)
            
            // Output buffer - YOLO11n format: [1, 84, 8400]
            // 84 = 4 (bbox) + 80 (classes)
            val outputBuffer = Array(1) { Array(84) { FloatArray(8400) } }
            
            // Run inference
            interp.run(inputBuffer, outputBuffer)
            
            // Parse detections
            val detections = parseDetections(outputBuffer[0])
            
            resizedBitmap.recycle()
            detections
        } catch (e: Exception) {
            android.util.Log.e("ObjectDetector", "Error detecting objects", e)
            emptyList()
        }
    }
    
    private fun bitmapToByteBuffer(bitmap: Bitmap): ByteBuffer {
        val byteBuffer = ByteBuffer.allocateDirect(4 * INPUT_SIZE * INPUT_SIZE * 3)
        byteBuffer.order(ByteOrder.nativeOrder())
        
        val intValues = IntArray(INPUT_SIZE * INPUT_SIZE)
        bitmap.getPixels(intValues, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        
        // Model expects NCHW format: [1, 3, 640, 640]
        // Fill channel by channel (R, then G, then B)
        for (c in 0 until 3) {
            var pixel = 0
            for (i in 0 until INPUT_SIZE) {
                for (j in 0 until INPUT_SIZE) {
                    val value = intValues[pixel++]
                    val channelValue = when (c) {
                        0 -> ((value shr 16) and 0xFF)  // Red
                        1 -> ((value shr 8) and 0xFF)   // Green
                        else -> (value and 0xFF)        // Blue
                    }
                    byteBuffer.putFloat(channelValue / 255.0f)
                }
                // Reset pixel counter for next channel
                if (i == INPUT_SIZE - 1 && c < 2) pixel = 0
            }
        }
        
        return byteBuffer
    }
    
    private fun parseDetections(output: Array<FloatArray>): List<DetectedTag> {
        val detections = mutableListOf<DetectedTag>()
        val classConfidences = mutableMapOf<String, Float>()
        
        // Output format: [84, 8400]
        // First 4 rows: bbox coordinates
        // Next 80 rows: class confidences
        
        for (i in 0 until output[0].size) {
            // Get class confidences
            var maxConf = 0f
            var maxIdx = -1
            
            for (c in 4 until 84) {
                val conf = output[c][i]
                if (conf > maxConf) {
                    maxConf = conf
                    maxIdx = c - 4
                }
            }
            
            if (maxConf > CONFIDENCE_THRESHOLD && maxIdx >= 0 && maxIdx < CLASS_NAMES.size) {
                val className = CLASS_NAMES[maxIdx]
                // Keep only the highest confidence for each class
                val existingConf = classConfidences[className] ?: 0f
                if (maxConf > existingConf) {
                    classConfidences[className] = maxConf
                }
            }
        }
        
        // Convert to list of tags
        classConfidences.forEach { (className, confidence) ->
            detections.add(DetectedTag(className, confidence))
        }
        
        return detections.sortedByDescending { it.confidence }
    }
    
    fun close() {
        interpreter?.close()
        gpuDelegate?.close()
        interpreter = null
        gpuDelegate = null
    }
}
