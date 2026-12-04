package com.photosearch

import com.photosearch.faces.FaceAligner
import com.photosearch.faces.FaceClustering
import com.photosearch.faces.FaceConfig
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class FaceClusteringTest {
    private val rnd = Random(42)

    private fun unit(dim: Int = 128) = FaceClustering.l2normalize(FloatArray(dim) { rnd.nextGaussian().toFloat() })

    /** A face of [center] with noise; noise 0.6 gives cosine to the centre ~0.85 (like same-person photos). */
    private fun around(center: FloatArray, noise: Float = 0.6f): FloatArray {
        val n = unit(center.size)
        return FaceClustering.l2normalize(FloatArray(center.size) { center[it] + noise * n[it] })
    }

    /** Runs the same assign loop FaceIndex uses and returns the cluster id per face. */
    private fun cluster(c: FaceClustering, faces: List<FloatArray>, startId: Long = 1): List<Long> {
        var next = startId
        return faces.map { e ->
            val d = c.decide(e)
            val id = d.clusterId ?: next++
            c.add(id, e)
            id
        }
    }

    @Test
    fun threePeopleBecomeThreeClusters() {
        val people = List(3) { unit() }
        val faces = (0 until 60).map { people[it % 3] }.map { around(it) }
        val c = FaceClustering()
        val ids = cluster(c, faces)
        assertEquals(3, c.size)
        for (p in 0 until 3) {
            val idsOfP = ids.filterIndexed { i, _ -> i % 3 == p }.toSet()
            assertEquals("all faces of person $p in one cluster", 1, idsOfP.size)
        }
        assertEquals(3, ids.toSet().size)
    }

    @Test
    fun namedPersonGetsNewFacesAutomaticallyAndStrangersDoNot() {
        val dongwi = unit()
        val c = FaceClustering()
        c.put(7, named = true, members = List(5) { around(dongwi) })
        val d = c.decide(around(dongwi))
        assertEquals(FaceClustering.Kind.AUTO_ASSIGN, d.kind)
        assertEquals(7L, d.clusterId)
        assertTrue(d.bestSim >= FaceConfig.FACE_AUTO_ASSIGN_SIM)
        val stranger = c.decide(around(unit()))
        assertEquals(FaceClustering.Kind.NEW, stranger.kind)
        assertEquals(7L, stranger.bestClusterId)
        assertTrue(stranger.bestSim < FaceConfig.FACE_CLUSTER_SIM)
    }

    @Test
    fun mergeAndRemoveKeepSumsConsistent() {
        val a = unit()
        val c = FaceClustering()
        val f1 = around(a); val f2 = around(a); val f3 = around(a)
        c.add(1, f1); c.add(2, f2); c.add(2, f3)
        c.merge(2, 1)
        assertEquals(1, c.size)
        assertEquals(3, c.cluster(1)!!.count)
        c.subtract(1, f3); c.add(9, f3)   // "not this person"
        assertEquals(2, c.cluster(1)!!.count)
        assertEquals(1, c.cluster(9)!!.count)
        val expected = FloatArray(128) { f1[it] + f2[it] }
        assertArrayEquals(expected, c.cluster(1)!!.sum, 1e-5f)
        c.subtract(9, f3)
        assertEquals(null, c.cluster(9))
    }

    @Test
    fun embeddingBytesRoundTrip() {
        val e = unit()
        assertArrayEquals(e, FaceClustering.fromBytes(FaceClustering.toBytes(e)), 0f)
    }

    @Test
    fun alignmentMatchesBoxMeasurementScript() {
        // Same points through measure.py's umeyama() / cv2.estimateAffinePartial2D gave
        // [[0.645672, 0.002645, -28.307656], [-0.002645, 0.645672, -24.565054]]
        val t = FaceAligner.similarity(floatArrayOf(100f, 120f, 160f, 118f, 110f, 180f, 150f, 182f), FaceAligner.TEMPLATE)
        assertEquals(0.645672f, t[0], 1e-4f)
        assertEquals(-0.002645f, t[1], 1e-4f)
        assertEquals(-28.307656f, t[2], 1e-3f)
        assertEquals(-24.565054f, t[3], 1e-3f)
        assertNotEquals(null, FaceAligner.transformFor(floatArrayOf(1f, 1f), floatArrayOf(5f, 1f), null, null))
        assertEquals(null, FaceAligner.transformFor(null, floatArrayOf(5f, 1f), null, null))
    }
}
