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
        "FACE_CLUSTER_SIM: ${FaceConfig.FACE_CLUSTER_SIM} (approved)",
        "FACE_AUTO_ASSIGN_SIM: ${FaceConfig.FACE_AUTO_ASSIGN_SIM} (approved; also used for PERSON_AUTO_MERGE)",
        "FACE_DETECTOR_MIN_FACE_SIZE: ${FaceConfig.FACE_DETECTOR_MIN_FACE_SIZE} of image width (ML Kit default, provisional)",
        "Max faces per photo: ${FaceConfig.FACE_MAX_PER_PHOTO}",
        "Face move (FACE_REASSIGN): a face moves along when it is closer to the target than to the source AND sim_target >= ${FaceConfig.FACE_AUTO_ASSIGN_SIM} (approved; else FACE_REASSIGN_SKIP); user can exclude faces in the preview",
        "RESULTS_DEBOUNCE_MS: ${ResultListDebounce.RESULTS_DEBOUNCE_MS} ms (provisional, approved in principle)"
        , "Viewer zoom (v1.0.14): double-tap ${com.photosearch.ui.ZoomMath.DOUBLE_TAP_SCALE}x, max pinch ${com.photosearch.ui.ZoomMath.MAX_SCALE.toInt()}x; zoomed image decoded at full resolution unless the bitmap would exceed a quarter of the free heap (16-96 MB) - then downsampled, logged ZOOM_IMAGE_CAPPED"
    )

    fun describe(): String = lines().joinToString("; ")
}
