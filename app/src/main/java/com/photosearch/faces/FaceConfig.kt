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

    /**
     * v1.0.13, learning from corrections (a rule, not a new number). Faces the user takes out of a person
     * (빼기, moving a face to someone else, faces left out of a move preview for that target) are remembered for
     * that person, grouped by FACE_CLUSTER_SIM. A face is then never given to that person by an automatic step
     * (new photos, Index Now, auto-merge after naming, faces that move along) if it is at least as similar to one
     * of those groups as to the person itself. The 빼기 preview offers the person's other faces that this rule
     * already puts on the removed side and that are at least FACE_AUTO_ASSIGN_SIM similar to it.
     * Logs FACE_REJECT_LEARNED, FACE_REJECT_BLOCK, FACE_REMOVE_PLAN, PERSON_AUTO_MERGE_REJECT_SKIP, FACE_REASSIGN_REJECT_SKIP.
     */
    const val FACE_REJECT_RULE = "skip a person when the face is at least as similar to the faces removed from it"

    /**
     * Not a tuning limit (v1.0.13): the same photo, the same detection box and the same face pipeline give the same
     * embedding (cosine ~1.000). Below this, the stored embedding was made by an older pipeline (e.g. before the
     * v1.0.13 left/right alignment check), so during Index Now a face of a named person keeps its name instead of
     * being compared with embeddings that are not comparable. Logs FACE_EMBEDDING_CHANGED / FACE_LABEL_CARRIED.
     */
    const val FACE_SAME_EMBEDDING_SIM = 0.98f

    /** 정리 (person check): at most this many faces are compared all-against-all to find the person's centre (speed). */
    const val FACE_CLEANUP_SAMPLE = 1500

    fun describe(): String =
        "FACE_CLUSTER_SIM=$FACE_CLUSTER_SIM, FACE_AUTO_ASSIGN_SIM=$FACE_AUTO_ASSIGN_SIM, " +
            "FACE_DETECTOR_MIN_FACE_SIZE=$FACE_DETECTOR_MIN_FACE_SIZE (ML Kit default), max faces/photo=$FACE_MAX_PER_PHOTO, " +
            "learning: $FACE_REJECT_RULE"
}
