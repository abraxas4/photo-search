package com.photosearch.faces

/**
 * Every face-related limit in one place. NONE of these are approved yet (v1.0.8 provisional values);
 * each one logs when it triggers and is listed on the Logs/info screen.
 *
 * Measured on the box (LFW, 1100 same-person + 1100 different-person pairs, MobileFaceNet, 4-point alignment):
 * same-person cosine median 0.77 (5th pct 0.57), different-person median ~0.0 (99th pct 0.40, max 0.46).
 * At 0.50: 98.0% of same-person pairs match, 0 of 1100 different-person pairs match.
 */
object FaceConfig {
    /** PROVISIONAL. A new face joins the most similar unnamed cluster if cosine(face, cluster mean) >= this. Logs FACE_CLUSTER_JOIN / FACE_CLUSTER_NEW. */
    const val FACE_CLUSTER_SIM = 0.50f

    /** PROVISIONAL. A new face gets a named person's name automatically if cosine(face, person mean) >= this. Logs FACE_AUTO_ASSIGN. */
    const val FACE_AUTO_ASSIGN_SIM = 0.50f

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
