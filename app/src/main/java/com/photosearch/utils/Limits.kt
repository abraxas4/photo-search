package com.photosearch.utils

import com.photosearch.faces.FaceConfig
import com.photosearch.location.LandmarkFinder
import com.photosearch.ml.VisionLandmarkClassifier
import com.photosearch.ui.ResultListDebounce

/** All limits/thresholds in one place (logged at worker start, shown on the Logs/info screen). */
object Limits {
    /** NEEDS APPROVAL (awaiting user approval since v1.0.17): minimum Korean stem length after particle stripping (prevents e.g. '회의' -> '회'). */
    const val MIN_PARTICLE_STEM_LEN = 2

    /** NEEDS APPROVAL (awaiting user approval since v1.0.17): minimum term length for FTS prefix '*' wildcard (prevents 1-char prefix false positives). */
    const val MIN_PREFIX_TERM_LEN = 2

    /** NEEDS APPROVAL (new in v1.0.18): minimum IoU to match an old face box to a re-detected face box on the same photo during reindex. */
    const val FACE_REINDEX_MATCH_MIN_IOU = 0.30f

    /**
     * NEEDS APPROVAL (new in v1.0.22): internal performance parameter, not a content rule. Number of photo rows read and
     * updated per batch when rebuilding photos.searchText (DB migration 10->11 and the text backfill), so the whole
     * table is never held in memory at once. Each batch is logged (SEARCH_TEXT_REBUILD_BATCH).
     */
    const val SEARCH_TEXT_REBUILD_BATCH_ROWS = 300

    fun lines(): List<String> = listOf(
        "GPS landmark radius: ${LandmarkFinder.LANDMARK_DISTANCE_KM} km, top 10 (approved)",
        "Vision landmark threshold: ${VisionLandmarkClassifier.LANDMARK_CONFIDENCE_THRESHOLD} (approved)",
        "Battery: index only when >= ${BatteryUtils.MIN_BATTERY_PERCENT}% or charging (approved)",
        "FACE_CLUSTER_SIM: ${FaceConfig.FACE_CLUSTER_SIM} (approved)",
        "FACE_AUTO_ASSIGN_SIM: ${FaceConfig.FACE_AUTO_ASSIGN_SIM} (approved; also used for FACE_MERGE_PREVIEW and FACE_RECLASSIFY_PREVIEW)",
        "FACE_DETECTOR_MIN_FACE_SIZE: ${FaceConfig.FACE_DETECTOR_MIN_FACE_SIZE} of image width (ML Kit default, provisional)",
        "Max faces per photo: ${FaceConfig.FACE_MAX_PER_PHOTO}",
        "Face move (FACE_REASSIGN): move-along needs sim_target >= ${FaceConfig.FACE_AUTO_ASSIGN_SIM} (approved); move-along faces are NOT added to reject list (v1.0.16, FACE_MOVEALONG_NOT_REJECTED); excluded faces are NOT confirmed (v1.0.18, FACE_MOVE_EXCLUDED_NOT_CONFIRMED)",
        "Face reindex matching (v1.0.18, NEEDS APPROVAL): FACE_REINDEX_MATCH_MIN_IOU=$FACE_REINDEX_MATCH_MIN_IOU (IoU-only 1:1 over all faces of the photo since v1.0.19; center-distance fallback removed); unmatched confirmed faces are kept as orphaned (FACE_CONFIRMED_KEPT_UNMATCHED, never deleted, not anchors)",
        "RESULTS_DEBOUNCE_MS: ${ResultListDebounce.RESULTS_DEBOUNCE_MS} ms (provisional, approved in principle)",
        "Viewer zoom (v1.0.14): double-tap ${com.photosearch.ui.ZoomMath.DOUBLE_TAP_SCALE}x, max pinch ${com.photosearch.ui.ZoomMath.MAX_SCALE.toInt()}x; zoomed image decoded at full resolution unless the bitmap would exceed a quarter of the free heap (16-96 MB) - then downsampled, logged ZOOM_IMAGE_CAPPED",
        "searchText rebuild batch (v1.0.22, NEEDS APPROVAL): SEARCH_TEXT_REBUILD_BATCH_ROWS=$SEARCH_TEXT_REBUILD_BATCH_ROWS rows per batch (performance only, logged SEARCH_TEXT_REBUILD_BATCH)",
        "Search (v1.0.18): particle-strip min stem=$MIN_PARTICLE_STEM_LEN (NEEDS APPROVAL), FTS prefix '*' min Korean term len=$MIN_PREFIX_TERM_LEN (NEEDS APPROVAL); Latin terms use word-boundary non-tags FTS + exact JSON tag label match (no substring LIKE); v1.0.20 splits only Latin<->Hangul boundaries, only in the search-only searchText column (original text kept for display; digit<->Hangul and digit<->Latin never split)"
    )

    fun describe(): String = lines().joinToString("; ")
}
