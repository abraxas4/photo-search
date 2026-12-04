package com.photosearch.faces

/**
 * Every face-related limit in one place. The two similarity thresholds are approved (0.60, v1.0.11); the rest are provisional;
 * each one logs when it triggers and is listed on the Logs/info screen.
 *
 * Measured on the box (LFW, 1100 same-person + 1100 different-person pairs, MobileFaceNet, 4-point alignment):
 * same-person cosine median 0.77 (5th pct 0.57), different-person median ~0.0 (99th pct 0.40, max 0.46).
 * At 0.50: 98.0% of same-person pairs match, 0 of 1100 different-person pairs match; at 0.55: 96.5% / 0; at 0.60: 91.5% / 0.
 */
object FaceConfig {
    /** APPROVED 0.60 (user, v1.0.11; 0.55 in v1.0.10 still flipped faces between people; 0.50 before). A new face joins the most similar unnamed cluster if cosine(face, cluster mean) >= this. Logs FACE_CLUSTER_JOIN / FACE_CLUSTER_NEW. */
    const val FACE_CLUSTER_SIM = 0.60f

    /** APPROVED 0.60 (user, v1.0.11; was 0.55). A new face gets a named person's name automatically if cosine(face, person mean) >= this; also used when a name is saved to pull matching unnamed clusters in (PERSON_AUTO_MERGE), and as the minimum sim_target for faces that move along in a face move (FACE_REASSIGN_SKIP). Logs FACE_AUTO_ASSIGN. */
    const val FACE_AUTO_ASSIGN_SIM = 0.60f

    /**
     * PROVISIONAL, ML Kit's own default (not chosen by us): the detector does not report faces whose width is
     * below this fraction of the image width. ML Kit filters internally, so it cannot be logged per face;
     * the value is logged once when the detector starts (FACE_DETECTOR_CONFIG).
     */
    const val FACE_DETECTOR_MIN_FACE_SIZE = 0.1f

    /** Not a limit: model input size (MobileFaceNet is trained on 112x112 aligned crops). */
    const val FACE_INPUT_SIZE = 112

    /** No max-faces-per-photo limit and no extra quality/size filter are applied (on purpose). */
    const val FACE_MAX_PER_PHOTO = "none"

    fun describe(): String =
        "FACE_CLUSTER_SIM=$FACE_CLUSTER_SIM, FACE_AUTO_ASSIGN_SIM=$FACE_AUTO_ASSIGN_SIM, " +
            "FACE_DETECTOR_MIN_FACE_SIZE=$FACE_DETECTOR_MIN_FACE_SIZE (ML Kit default), max faces/photo=$FACE_MAX_PER_PHOTO"
}
