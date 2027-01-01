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
        "FACE_AUTO_ASSIGN_SIM: ${FaceConfig.FACE_AUTO_ASSIGN_SIM} (approved; also used for FACE_MERGE_PREVIEW and FACE_RECLASSIFY_PREVIEW)",
        "FACE_DETECTOR_MIN_FACE_SIZE: ${FaceConfig.FACE_DETECTOR_MIN_FACE_SIZE} of image width (ML Kit default, provisional)",
        "Max faces per photo: ${FaceConfig.FACE_MAX_PER_PHOTO}",
        "Face move (FACE_REASSIGN): move-along needs sim_target >= ${FaceConfig.FACE_AUTO_ASSIGN_SIM} (approved); move-along faces are NOT added to reject list (v1.0.16, FACE_MOVEALONG_NOT_REJECTED)",
        "RESULTS_DEBOUNCE_MS: ${ResultListDebounce.RESULTS_DEBOUNCE_MS} ms (provisional, approved in principle)",
        "Viewer zoom (v1.0.14): double-tap ${com.photosearch.ui.ZoomMath.DOUBLE_TAP_SCALE}x, max pinch ${com.photosearch.ui.ZoomMath.MAX_SCALE.toInt()}x; zoomed image decoded at full resolution unless the bitmap would exceed a quarter of the free heap (16-96 MB) - then downsampled, logged ZOOM_IMAGE_CAPPED",
        "Search (v1.0.17): particle-strip min stem=${SearchQueryBuilder.MIN_PARTICLE_STEM_LEN} (needs approval), FTS prefix '*' min user term len=${SearchQueryBuilder.MIN_PREFIX_TERM_LEN} (needs approval), per-term FTS union LIKE always enabled (no count cap)"
    )

    fun describe(): String = lines().joinToString("; ")
}
