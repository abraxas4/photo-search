package com.photosearch.utils

import com.photosearch.faces.FaceConfig
import com.photosearch.location.LandmarkFinder
import com.photosearch.ml.VisionLandmarkClassifier
import com.photosearch.ui.ResultListDebounce

/** All limits/thresholds in one place (logged at worker start, shown on the Logs/info screen). */
object Limits {
    /** APPROVED by user on 2027-01-02 09:02 KST (since v1.0.17): minimum Korean stem length after particle stripping (prevents e.g. '회의' -> '회'). */
    const val MIN_PARTICLE_STEM_LEN = 2

    /** APPROVED by user on 2027-01-02 09:02 KST (since v1.0.17): minimum term length for FTS prefix '*' wildcard (prevents 1-char prefix false positives). */
    const val MIN_PREFIX_TERM_LEN = 2

    /** APPROVED by user on 2027-01-02 09:02 KST (new in v1.0.18): minimum IoU to match an old face box to a re-detected face box on the same photo during reindex. */
    const val FACE_REINDEX_MATCH_MIN_IOU = 0.30f

    /**
     * APPROVED by user on 2027-01-02 09:02 KST (new in v1.0.22): internal performance parameter, not a content rule. Number of photo rows read and
     * updated per batch when rebuilding photos.searchText (DB migration 10->11 and the text backfill), so the whole
     * table is never held in memory at once. Each batch is logged (SEARCH_TEXT_REBUILD_BATCH).
     */
    const val SEARCH_TEXT_REBUILD_BATCH_ROWS = 300

    /**
     * APPROVED by user on 2027-01-02 (new in v1.0.25): face split / anchor-based cleanup. A face is proposed for another person N
     * only when its score to N is at least this much higher than its score to the source person. v1.0.26: against other persons, N only needs to be top-1.
     * Multi split candidate margin 0.10: approved by user 2027-01-02 23:58 KST.
     */
    const val FACE_SPLIT_MARGIN = 0.10f

    /** APPROVED by user on 2027-01-02 (new in v1.0.25): score to a person = mean cosine to its K most similar confirmed anchor faces. */
    const val FACE_SPLIT_TOP_K = 3

    /** APPROVED by user on 2027-01-02 (new in v1.0.25, changed in v1.0.26): rule. N must be the most similar person (top-1) among all other persons, compared with their confirmed anchors. No margin against other persons. */
    const val FACE_SPLIT_BEAT_ALL_RULE = "propose for N only if N is the most similar person (top-1) among all other persons; FACE_SPLIT_MARGIN applies only against the source person (v1.0.26)"

    /** APPROVED by user on 2027-01-02 (new in v1.0.25): rule. Same-photo: a photo that already has any face of N is not proposed; at most one candidate per photo (highest score); the rest go to '애매한 얼굴'. */
    const val FACE_SPLIT_SAME_PHOTO_RULE = "no candidate from a photo that already has a face of N; one candidate per photo (highest score)"

    /** APPROVED by user on 2027-01-02 (new in v1.0.27): number of automatic pre-edit DB backups kept. Older automatic ones are deleted when a new one is made (FACE_DB_BACKUP_ROTATED). Manual, imported, migration and pre-restore backups are never rotated. */
    const val FACE_EDIT_BACKUP_KEEP = 3

    /** APPROVED by user on 2027-01-02 20:10 KST ("편리할것같은것은 전부 적용") (new in v1.0.28): in addition to the newest FACE_EDIT_BACKUP_KEEP, the first automatic pre-edit backup of each calendar day is kept. Under low space, non-daily backups are deleted first; daily ones only if needed. */
    const val FACE_EDIT_BACKUP_KEEP_DAILY_FIRST = "keep the first automatic pre-edit backup of each day in addition to FACE_EDIT_BACKUP_KEEP"

    /** APPROVED by user on 2027-01-02 20:10 KST ("편리할것같은것은 전부 적용") (new in v1.0.28): number of unnamed persons shown in the merge hint before "외 N명". Display only; the user can expand the list (FACE_MERGE_HINT_DISPLAY). */
    const val FACE_MERGE_HINT_DISPLAY_NAMES = 3

    /** APPROVED by user on 2027-01-02 20:37 KST (new in v1.0.29): number of recent anchor saves per person that can be undone as a batch. Older undo records are removed; saved faces are unchanged (FACE_ANCHOR_HISTORY_TRIMMED). */
    const val FACE_ANCHOR_UNDO_HISTORY = 10

    /** approved by user 2027-01-02 23:58 KST (new in v1.0.32): average-linkage threshold for grouping the faces selected as "not this person". Separate from FACE_CLUSTER_SIM, which compares a face with a cluster centre. */
    const val FACE_MULTI_SPLIT_CLUSTER_SIM = 0.60f

    /** approved by user 2027-01-02 23:58 KST (new in v1.0.32): "비슷한 얼굴도 빼기" candidates with margin >= this and the nearby-anchor rule start checked. */
    const val FACE_SPLIT_PRECHECK_MARGIN = 0.20f

    /** approved by user 2027-01-02 23:58 KST (new in v1.0.32): minimum faces in the destination group before a candidate may start checked. */
    const val FACE_SPLIT_PRECHECK_MIN_CLUSTER = 2

    /** approved by user 2027-01-02 23:58 KST (new in v1.0.32): minimum source anchors with a capture date within +/- this many years of the candidate photo for pre-check. */
    const val FACE_SPLIT_PRECHECK_NEARBY_YEARS = 1

    /** approved by user 2027-01-02 23:58 KST (new in v1.0.32): minimum number of nearby source anchors for pre-check. Photos without a capture date are never pre-checked. */
    const val FACE_SPLIT_PRECHECK_MIN_NEARBY_ANCHORS = 3

    /** approved by user 2027-01-02 23:58 KST (new in v1.0.32): before moving, selected faces whose score to the source anchors is >= this start excluded and are learned as '아님' only if the user explicitly includes them. */
    const val FACE_MULTI_SPLIT_SOURCE_WARN_SIM = 0.60f

    /** approved by user 2027-01-02 23:58 KST (new in v1.0.32): number of recent multi-split operations per source person kept for undo (stored in the DB, so a restore restores them together). */
    const val FACE_MULTI_SPLIT_UNDO_HISTORY = 10

    /** approved by user 2027-01-02 23:58 KST (new in v1.0.32, listed separately in v1.0.33): block moving selected faces when the source person has no confirmed anchor faces, and do not suggest similar faces until anchors are saved. */
    const val FACE_MULTI_SPLIT_BLOCK_WITHOUT_SOURCE_ANCHORS = true

    /** APPROVED by user on 2027-01-02: other v1.0.27 behaviour (low-space deletion of old automatic backups, one-time edit without backup after explicit confirmation, excluding warned faces initially when saving anchors, merge hint). */

    /** Diagnostic only (not a rule): margins whose candidate counts are logged on the first split preview. */
    val FACE_SPLIT_MARGIN_LOG_VALUES = listOf(0.05f, 0.10f, 0.15f)

    fun lines(): List<String> = listOf(
        "Pre-edit backups (v1.0.27, approved 2027-01-02): keep the most recent FACE_EDIT_BACKUP_KEEP=$FACE_EDIT_BACKUP_KEEP automatic backups; also the first automatic backup of each day is kept (v1.0.28, approved 2027-01-02 20:10 KST); insufficient storage allows an edit only after explicit user confirmation; merge hint shows $FACE_MERGE_HINT_DISPLAY_NAMES names (v1.0.28, approved 2027-01-02 20:10 KST)",
        "Anchor save undo history (v1.0.29, approved 2027-01-02 20:37 KST): FACE_ANCHOR_UNDO_HISTORY=$FACE_ANCHOR_UNDO_HISTORY recent saves per person",
        "Multi split (v1.0.32, approved by user 2027-01-02 23:58 KST): cluster=$FACE_MULTI_SPLIT_CLUSTER_SIM average linkage, candidate margin=FACE_SPLIT_MARGIN=$FACE_SPLIT_MARGIN, precheck margin=$FACE_SPLIT_PRECHECK_MARGIN, precheck min cluster=$FACE_SPLIT_PRECHECK_MIN_CLUSTER, nearby anchors >= $FACE_SPLIT_PRECHECK_MIN_NEARBY_ANCHORS within +/-$FACE_SPLIT_PRECHECK_NEARBY_YEARS year, undated never prechecked, source warning >= $FACE_MULTI_SPLIT_SOURCE_WARN_SIM, undo history=$FACE_MULTI_SPLIT_UNDO_HISTORY, block move without source anchors=$FACE_MULTI_SPLIT_BLOCK_WITHOUT_SOURCE_ANCHORS",
        "GPS landmark radius: ${LandmarkFinder.LANDMARK_DISTANCE_KM} km, top 10 (approved)",
        "Vision landmark threshold: ${VisionLandmarkClassifier.LANDMARK_CONFIDENCE_THRESHOLD} (approved)",
        "Battery: index only when >= ${BatteryUtils.MIN_BATTERY_PERCENT}% or charging (approved)",
        "FACE_CLUSTER_SIM: ${FaceConfig.FACE_CLUSTER_SIM} (approved)",
        "FACE_AUTO_ASSIGN_SIM: ${FaceConfig.FACE_AUTO_ASSIGN_SIM} (approved; also used for FACE_MERGE_PREVIEW and FACE_RECLASSIFY_PREVIEW)",
        "FACE_DETECTOR_MIN_FACE_SIZE: ${FaceConfig.FACE_DETECTOR_MIN_FACE_SIZE} of image width (ML Kit default, provisional)",
        "Max faces per photo: ${FaceConfig.FACE_MAX_PER_PHOTO}",
        "Face move (FACE_REASSIGN): move-along needs sim_target >= ${FaceConfig.FACE_AUTO_ASSIGN_SIM} (approved); move-along faces are NOT added to reject list (v1.0.16, FACE_MOVEALONG_NOT_REJECTED); excluded faces are NOT confirmed (v1.0.18, FACE_MOVE_EXCLUDED_NOT_CONFIRMED)",
        "Face reindex matching (v1.0.18, approved 2027-01-02 09:02 KST): FACE_REINDEX_MATCH_MIN_IOU=$FACE_REINDEX_MATCH_MIN_IOU (IoU-only 1:1 over all faces of the photo since v1.0.19; center-distance fallback removed); unmatched confirmed faces are kept as orphaned (FACE_CONFIRMED_KEPT_UNMATCHED, never deleted, not anchors)",
        "RESULTS_DEBOUNCE_MS: ${ResultListDebounce.RESULTS_DEBOUNCE_MS} ms (provisional, approved in principle)",
        "Viewer zoom (v1.0.14): double-tap ${com.photosearch.ui.ZoomMath.DOUBLE_TAP_SCALE}x, max pinch ${com.photosearch.ui.ZoomMath.MAX_SCALE.toInt()}x; zoomed image decoded at full resolution unless the bitmap would exceed a quarter of the free heap (16-96 MB) - then downsampled, logged ZOOM_IMAGE_CAPPED",
        "Face split (v1.0.25, approved 2027-01-02): FACE_SPLIT_MARGIN=$FACE_SPLIT_MARGIN, FACE_SPLIT_TOP_K=$FACE_SPLIT_TOP_K, rule: $FACE_SPLIT_BEAT_ALL_RULE, rule: $FACE_SPLIT_SAME_PHOTO_RULE",
        "searchText rebuild batch (v1.0.22, approved 2027-01-02 09:02 KST): SEARCH_TEXT_REBUILD_BATCH_ROWS=$SEARCH_TEXT_REBUILD_BATCH_ROWS rows per batch (performance only, logged SEARCH_TEXT_REBUILD_BATCH)",
        "Search (v1.0.18): particle-strip min stem=$MIN_PARTICLE_STEM_LEN (approved 2027-01-02 09:02 KST), FTS prefix '*' min Korean term len=$MIN_PREFIX_TERM_LEN (approved 2027-01-02 09:02 KST); Latin terms use word-boundary non-tags FTS + exact JSON tag label match (no substring LIKE); v1.0.20 splits only Latin<->Hangul boundaries, only in the search-only searchText column (original text kept for display; digit<->Hangul and digit<->Latin never split)"
    )

    fun describe(): String = lines().joinToString("; ")
}
