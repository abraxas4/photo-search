package com.photosearch.utils

import com.photosearch.faces.FaceConfig
import com.photosearch.location.LandmarkFinder
import com.photosearch.ml.VisionLandmarkClassifier
import com.photosearch.ui.ResultListDebounce

/** All limits/thresholds in one line (logged at worker start, shown on the Logs/info screen). */
object Limits {
    fun lines(): List<String> = listOf(
        "GPS landmark radius: ${LandmarkFinder.LANDMARK_DISTANCE_KM} km, top 10 (approved)",
        "Vision landmark threshold: ${VisionLandmarkClassifier.LANDMARK_CONFIDENCE_THRESHOLD} (approved)",
        "Battery: index only when >= ${BatteryUtils.MIN_BATTERY_PERCENT}% or charging (approved)",
        "FACE_CLUSTER_SIM: ${FaceConfig.FACE_CLUSTER_SIM} (provisional, not approved)",
        "FACE_AUTO_ASSIGN_SIM: ${FaceConfig.FACE_AUTO_ASSIGN_SIM} (provisional, not approved)",
        "FACE_DETECTOR_MIN_FACE_SIZE: ${FaceConfig.FACE_DETECTOR_MIN_FACE_SIZE} of image width (ML Kit default, provisional)",
        "Max faces per photo: ${FaceConfig.FACE_MAX_PER_PHOTO}",
        "RESULTS_DEBOUNCE_MS: ${ResultListDebounce.RESULTS_DEBOUNCE_MS} ms (provisional, approved in principle)"
    )

    fun describe(): String = lines().joinToString("; ")
}
