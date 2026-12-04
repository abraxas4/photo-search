package com.photosearch

import com.photosearch.faces.FaceAligner
import com.photosearch.faces.FaceClustering
import com.photosearch.faces.FaceConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.atan2

/** v1.0.13, pure parts: learning from removed faces, the robust person centre, the left/right alignment check. */
class FaceLearningTest {
    private val rnd = Random(7)
    private fun unit() = FaceClustering.l2normalize(FloatArray(128) { rnd.nextGaussian().toFloat() })
    private fun mix(a: FloatArray, b: FloatArray, wa: Float, wb: Float) = FaceClustering.l2normalize(FloatArray(128) { wa * a[it] + wb * b[it] })
    private fun around(c: FloatArray, noise: Float = 0.35f) = mix(c, unit(), 1f, noise)

    private val M = unit()                          // 문준
    private val D = mix(M, unit(), 0.75f, 0.66f)    // look-alike, cos(M, D) ~ 0.75

    @Test
    fun aFaceThatLooksLikeTheRemovedFacesIsNotGivenToThePerson() {
        val c = FaceClustering()
        c.put(1, named = true, members = List(6) { around(M) })
        val newD = around(D)
        // without learning the look-alike passes the approved threshold and would get 문준's name
        val before = c.decide(newD)
        assertEquals(FaceClustering.Kind.AUTO_ASSIGN, before.kind)
        assertEquals(1L, before.clusterId)
        assertTrue(before.bestSim >= FaceConfig.FACE_AUTO_ASSIGN_SIM)

        repeat(3) { c.addReject(1, around(D)) }      // the user took three 동휘 faces out of 문준
        val after = c.decide(newD)
        assertNotEquals(1L, after.clusterId)
        assertEquals(1L, after.rejectedClusterId)
        assertTrue(after.rejectSim >= after.rejectedSim)
        // a real 문준 face still gets the name
        val m = c.decide(around(M))
        assertEquals(1L, m.clusterId)
        assertNull(m.rejectedClusterId)
    }

    @Test
    fun aBlockedPersonGivesWayToTheNextBestCluster() {
        val c = FaceClustering()
        val munjun = List(6) { around(M) }
        c.put(1, named = true, members = munjun)
        val loose = mix(D, unit(), 1f, 1.05f)                 // one blurry 동휘 face in an unnamed cluster
        c.put(2, named = false, members = listOf(loose))
        val newD = around(D)
        val toMunjun = FaceClustering.cosine(newD, FloatArray(128) { i -> munjun.sumOf { it[i].toDouble() }.toFloat() })
        val toLoose = FaceClustering.cosine(newD, loose)
        assertTrue("setup: $toLoose < $toMunjun, both >= 0.60", toLoose >= FaceConfig.FACE_CLUSTER_SIM && toLoose < toMunjun)
        assertEquals(1L, c.decide(newD).clusterId)              // before learning: 문준 wins
        repeat(3) { c.addReject(1, around(D)) }
        assertEquals(2L, c.decide(newD).clusterId)              // after: the next best, the 동휘 cluster
    }

    @Test
    fun removedFacesAreGroupedByLookAlikeAndMergeWithThePerson() {
        val other = unit()
        val model = FaceClustering.RejectModel.of(List(3) { around(D) } + List(2) { around(other) })
        assertEquals(5, model.size)
        assertEquals(2, model.groupCount)
        assertTrue(model.sim(around(D)) > 0.85f)
        assertTrue(model.sim(around(M)) < model.sim(around(D)))
        assertTrue(FaceClustering.RejectModel.of(emptyList()).sim(around(M)).isNaN())

        val c = FaceClustering()
        c.addReject(5, around(D)); c.add(5, around(M)); c.add(6, around(M))
        c.merge(5, 6)                                  // same person: what was learned moves along
        assertEquals(0, c.rejectCount(5))
        assertEquals(1, c.rejectCount(6))
    }

    @Test
    fun robustCentreFindsTheBiggestConsistentGroupNotTheBlur() {
        val a = unit(); val b = unit(); val x = unit()
        val faces = List(12) { around(a) } + List(6) { around(b) } + List(5) { around(x) }
        val center = FaceClustering.robustCenter(faces.shuffled(Random(1)), FaceConfig.FACE_AUTO_ASSIGN_SIM)
        assertEquals(12, center.members)
        assertTrue(FaceClustering.cosine(around(a), center.sum) > 0.85f)
        assertTrue(FaceClustering.cosine(around(b), center.sum) < FaceConfig.FACE_AUTO_ASSIGN_SIM)
        // the plain mean of the same faces: a real B face is far less like it than an A face is like the robust centre
        val plain = FloatArray(128) { i -> faces.sumOf { it[i].toDouble() }.toFloat() }
        assertTrue(FaceClustering.cosine(around(a), plain) < 0.85f)
        // more faces than the sample size still works (only the start is sampled)
        val many = List(40) { around(a) } + List(20) { around(b) }
        assertEquals(40, FaceClustering.robustCenter(many, FaceConfig.FACE_AUTO_ASSIGN_SIM, sample = 15).members)
    }

    // ---- left/right alignment check ----

    /** Template points moved into a photo: rotate by [deg], scale 3, shift; returns subject-labelled landmarks. */
    private fun photoPoints(deg: Double): Map<String, FloatArray> {
        val t = FaceAligner.TEMPLATE
        val r = Math.toRadians(deg); val cs = Math.cos(r).toFloat() * 3f; val sn = Math.sin(r).toFloat() * 3f
        fun p(i: Int) = floatArrayOf(cs * t[2 * i] - sn * t[2 * i + 1] + 400f, sn * t[2 * i] + cs * t[2 * i + 1] + 300f)
        // template order: image-left eye, image-right eye, image-left mouth, image-right mouth.
        // The subject's right eye is on the image's left (ML Kit's documented convention).
        return mapOf("RIGHT_EYE" to p(0), "LEFT_EYE" to p(1), "MOUTH_RIGHT" to p(2), "MOUTH_LEFT" to p(3))
    }

    private fun angle(t: FloatArray) = Math.toDegrees(atan2(t[1].toDouble(), t[0].toDouble()))

    @Test
    fun alignmentUsesTheDocumentedSidesWhenTheyFit() {
        val p = photoPoints(12.0)
        val al = FaceAligner.alignFromSubjectLandmarks(p["LEFT_EYE"], p["RIGHT_EYE"], p["MOUTH_LEFT"], p["MOUTH_RIGHT"])!!
        assertFalse(al.labelsSwapped)
        assertTrue(al.rms < 0.01f)
        assertTrue(al.otherRms > 5f)                       // the other reading does not fit
        assertEquals(-12.0, angle(al.transform), 0.01)     // undoes the 12 degree tilt
    }

    @Test
    fun alignmentFixesLeftRightLabelsThatComeTheOtherWayRound() {
        val p = photoPoints(12.0)
        // ML Kit reporting LEFT/RIGHT from the viewer's side: every label on the other side
        val al = FaceAligner.alignFromSubjectLandmarks(p["RIGHT_EYE"], p["LEFT_EYE"], p["MOUTH_RIGHT"], p["MOUTH_LEFT"])!!
        assertTrue(al.labelsSwapped)
        assertTrue(al.rms < 0.01f)
        assertEquals(-12.0, angle(al.transform), 0.01)
        // what v1.0.12 did with such labels: an upright fit that shrinks the face to a fraction of the crop
        val old = FaceAligner.transformFor(p["LEFT_EYE"], p["RIGHT_EYE"], p["MOUTH_LEFT"], p["MOUTH_RIGHT"])!!
        val oldScale = Math.hypot(old[0].toDouble(), old[1].toDouble())
        val goodScale = Math.hypot(al.transform[0].toDouble(), al.transform[1].toDouble())
        assertTrue("old crop scale $oldScale vs $goodScale", oldScale < goodScale * 0.5)
    }

    @Test
    fun withOnlyTheEyesTheUprightReadingWinsAndARealUpsideDownFaceStaysUpsideDown() {
        val p = photoPoints(5.0)
        val swappedEyes = FaceAligner.alignFromSubjectLandmarks(p["RIGHT_EYE"], p["LEFT_EYE"], null, null)!!
        assertTrue(swappedEyes.labelsSwapped)
        assertEquals(-5.0, angle(swappedEyes.transform), 0.01)
        val documentedEyes = FaceAligner.alignFromSubjectLandmarks(p["LEFT_EYE"], p["RIGHT_EYE"], null, null)!!
        assertFalse(documentedEyes.labelsSwapped)
        // someone hanging upside down, 4 points: the fit, not the prior, decides
        val u = photoPoints(180.0)
        val upside = FaceAligner.alignFromSubjectLandmarks(u["LEFT_EYE"], u["RIGHT_EYE"], u["MOUTH_LEFT"], u["MOUTH_RIGHT"])!!
        assertFalse(upside.labelsSwapped)
        assertEquals(180.0, Math.abs(angle(upside.transform)), 0.01)
        assertNull(FaceAligner.alignFromSubjectLandmarks(null, p["RIGHT_EYE"], null, null))
    }
}
