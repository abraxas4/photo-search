package com.photosearch

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.photosearch.data.FaceEntity
import com.photosearch.data.PersonEntity
import com.photosearch.data.PhotoDatabase
import com.photosearch.data.PhotoEntity
import com.photosearch.faces.DetectedFace
import com.photosearch.faces.FaceClustering
import com.photosearch.faces.FaceConfig
import com.photosearch.faces.FaceIndex
import com.photosearch.utils.IndexPrefs
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Random

/** Look-alike father/son (문준/동휘): Index Now re-clustering, face move with preview, auto-merge after naming. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FaceIndexBehaviourTest {
    private val rnd = Random(3)
    private lateinit var ctx: Context
    private lateinit var db: PhotoDatabase
    private lateinit var fi: FaceIndex

    @Before
    fun setUp() {
        for ((cls, field) in listOf(PhotoDatabase::class.java to "INSTANCE", FaceIndex::class.java to "instance")) {
            val f = cls.getDeclaredField(field); f.isAccessible = true
            (f.get(null) as? PhotoDatabase)?.close(); f.set(null, null)
        }
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getDatabasePath("photo_search.db").delete()
        ctx.getSharedPreferences("indexing", Context.MODE_PRIVATE).edit().clear().commit()
        IndexPrefs.targetGen(ctx)
        db = PhotoDatabase.getInstance(ctx)
        fi = FaceIndex.get(ctx)
    }

    private fun unit() = FaceClustering.l2normalize(FloatArray(128) { rnd.nextGaussian().toFloat() })
    private fun mix(a: FloatArray, b: FloatArray, wa: Float, wb: Float) = FaceClustering.l2normalize(FloatArray(128) { wa * a[it] + wb * b[it] })
    private fun around(c: FloatArray, noise: Float = 0.35f) = mix(c, unit(), 1f, noise)

    private val M = unit()                              // 문준
    private val D = mix(M, unit(), 0.75f, 0.66f)        // 동휘: look-alike (cos(M, D) ~ 0.75)

    private suspend fun photo(uri: String, gen: Int = 0) = db.photoDao().insertPhoto(
        PhotoEntity(contentUri = uri, dateModified = 1, size = 1, ocrText = "", phoneNumbers = "[]", tags = "[]", isBusinessCard = false, indexedAt = 1, indexGen = gen))

    private suspend fun face(uri: String, e: FloatArray, person: Long, confirmed: Int = 0): Long {
        photo(uri)
        return db.faceDao().insertFace(FaceEntity(photoUri = uri, boxLeft = .1f, boxTop = .1f, boxRight = .4f, boxBottom = .4f,
            embedding = FaceClustering.toBytes(e), personId = person, createdAt = 1, confirmed = confirmed))
    }

    private suspend fun person(name: String?) = db.faceDao().insertPerson(PersonEntity(name = name, createdAt = 1))

    @Test
    fun thresholdsAreTheApprovedValues() {
        assertEquals(0.60f, FaceConfig.FACE_CLUSTER_SIM)
        assertEquals(0.60f, FaceConfig.FACE_AUTO_ASSIGN_SIM)
    }

    @Test
    fun indexNowReclustersUnnamedAndNamedPeopleKeepTheirFaces() = runBlocking {
        val faces = db.faceDao()
        val munjun = person("문준"); val dongwi = person("동휘"); val unnamed = person(null)
        val mFaces = (0..2).map { around(M) }
        mFaces.forEachIndexed { i, e -> face("m$i", e, munjun) }
        val wrong = (0..1).map { around(D) }                 // 동휘 faces wrongly under 문준 (v1.0.9 at 0.50)
        wrong.forEachIndexed { i, e -> face("w$i", e, munjun) }
        (0..2).forEach { face("d$it", around(D), dongwi) }
        val other = unit()                                    // somebody else, old unnamed cluster
        val x0 = around(other); val x1 = around(other)
        face("x0", x0, unnamed); face("x1", x1, unnamed)

        IndexPrefs.requestFullReindex(ctx, 0)                 // Index Now -> gen 1

        // v1.0.17: reindex does NOT silently move unconfirmed faces between persons without preview
        fi.assignFaces("w0", listOf(DetectedFace(.1f, .1f, .4f, .4f, wrong[0], true)))
        assertEquals(munjun, faces.getFacesForPhoto("w0").single().personId)
        // a real 문준 face stays 문준
        fi.assignFaces("m0", listOf(DetectedFace(.1f, .1f, .4f, .4f, mFaces[0], true)))
        assertEquals(munjun, faces.getFacesForPhoto("m0").single().personId)
        // existing unnamed cluster faces also stay put during reindex (no silent move without preview)
        fi.assignFaces("x0", listOf(DetectedFace(.1f, .1f, .4f, .4f, x0, true)))
        assertEquals(unnamed, faces.getFacesForPhoto("x0").single().personId)
        fi.assignFaces("x1", listOf(DetectedFace(.1f, .1f, .4f, .4f, x1, true)))
        assertEquals(unnamed, faces.getFacesForPhoto("x1").single().personId)
        assertEquals("문준", faces.getPerson(munjun)!!.name)   // names survive
        assertEquals("동휘", faces.getPerson(dongwi)!!.name)
    }

    @Test
    fun moveOneFaceMovesTheLookAlikesAfterPreviewAndConfirmsThePickedFace() = runBlocking {
        val faces = db.faceDao()
        val munjun = person("문준"); val dongwi = person("동휘")
        (0..3).forEach { face("m$it", around(M), munjun) }
        val wrongIds = (0..2).map { face("w$it", around(D), munjun) }
        face("d0", around(D), dongwi)

        val plan = fi.planMove(wrongIds[0], dongwi)!!
        assertEquals(wrongIds.toSet(), plan.moves.map { it.faceId }.toSet())   // the other 동휘 faces come along, 문준 faces stay
        assertTrue(plan.moves.filter { !it.picked }.all { it.simTarget > it.simSource })
        assertEquals(3, plan.photoCount)
        assertEquals(7, faces.getFacesForPerson(munjun).size)                   // preview changes nothing

        fi.applyMove(plan)
        assertEquals(4, faces.getFacesForPerson(munjun).size)
        assertEquals(4, faces.getFacesForPerson(dongwi).size)
        assertEquals(1, faces.getFace(wrongIds[0])!!.confirmed)                 // picked by the user
        assertEquals(0, faces.getFace(wrongIds[1])!!.confirmed)
        assertEquals(3, db.photoDao().searchPhotos("동휘").first().count { it.contentUri.startsWith("w") })

        // a confirmed face never moves along with a later move
        val back = fi.planMove(wrongIds[1], munjun)!!
        assertTrue(back.moves.none { it.faceId == wrongIds[0] })
    }

    @Test
    fun savingANameDoesNotSilentAutoMergeAndMergePreviewMergesOnlyConfirmed() = runBlocking {
        val faces = db.faceDao()
        val dongwi = person(null)
        (0..2).forEach { face("a$it", around(D), dongwi) }
        val c1 = person(null)
        val b0 = face("b0", around(D), c1)
        val b1 = face("b1", around(D), c1)
        val confirmedInC1 = face("b9", around(D), c1, confirmed = 1)
        val stranger = person(null); (0..1).forEach { face("s$it", around(unit()), stranger) }

        fi.rename(dongwi, "동휘")
        // v1.0.16: naming does NOT silently auto-merge unnamed clusters
        assertEquals(3, faces.getFacesForPerson(dongwi).size)

        val preview = fi.planMergePreview(dongwi)!!
        assertEquals(setOf(b0, b1), preview.candidates.map { it.faceId }.toSet())
        assertTrue(confirmedInC1 !in preview.candidates.map { it.faceId })

        // User confirms only b0, unchecks b1
        val merged = fi.applyMergePreview(preview, confirmedFaceIds = setOf(b0))
        assertEquals(1, merged)
        assertEquals(4, faces.getFacesForPerson(dongwi).size)
        assertEquals(dongwi, faces.getFace(b0)!!.personId)
        assertEquals(c1, faces.getFace(b1)!!.personId)
        assertEquals(c1, faces.getFace(confirmedInC1)!!.personId)
        assertEquals(2, faces.getFacesForPerson(stranger).size)
        val b0Assign = faces.getAssignmentsForFace(b0).first()
        assertEquals("merge", b0Assign.source)
        assertEquals("MERGE_CONFIRMED", b0Assign.path)
    }

    @Test
    fun moveAlongNeedsTargetSimAtThresholdAndPreviewExclusionsStayConfirmed() = runBlocking {
        val faces = db.faceDao()
        val src = person("문준"); val tgt = person("동휘")
        (0..3).forEach { face("m$it", around(M, 0.2f), src) }
        val good = (0..1).map { face("g$it", around(D, 0.2f), src) }
        // closer to 동휘 than to 문준, but only weakly like either: must not move along
        val weak = face("k0", mix(D, unit(), 0.55f, 1f), src)
        face("d0", around(D, 0.2f), tgt)

        val plan = fi.planMove(good[0], tgt)!!
        val ids = plan.moves.map { it.faceId }.toSet()
        assertEquals(setOf(good[0], good[1]), ids)
        assertTrue(weak !in ids)
        assertTrue(plan.moves.all { it.picked || it.simTarget >= FaceConfig.FACE_AUTO_ASSIGN_SIM })

        fi.applyMove(plan, excluded = setOf(good[1]))
        assertEquals(tgt, faces.getFace(good[0])!!.personId)
        assertEquals(src, faces.getFace(good[1])!!.personId)                   // excluded: stays
        assertEquals(0, faces.getFace(good[1])!!.confirmed)                    // v1.0.18: excluded from target, NOT confirmed as source anchor
        // v1.0.23: the excluded face is not learned as '아님' for the target, so a later move may propose it again
        assertTrue(faces.getRejectsForPerson(tgt).none { it.faceId == good[1] })
        val again = fi.planMove(faces.getFacesForPerson(src).first { it.photoUri.startsWith("m") }.id, tgt)!!
        assertTrue(good[1] in again.moves.map { it.faceId })
    }

    @Test
    fun confirmedFacesAreNotRematchedOnReindex() = runBlocking {
        val faces = db.faceDao()
        val munjun = person("문준"); val dongwi = person("동휘")
        (0..2).forEach { face("m$it", around(M), munjun) }
        (0..2).forEach { face("d$it", around(D), dongwi) }
        val e = around(D)                       // looks like 동휘, but the user put it under 문준
        val id = face("p0", e, munjun, confirmed = 1)
        val old = faces.getFace(id)!!
        IndexPrefs.requestFullReindex(ctx, 0)
        fi.assignFaces("p0", listOf(DetectedFace(old.boxLeft, old.boxTop, old.boxRight, old.boxBottom, e, true)))
        val now = faces.getFacesForPhoto("p0").single()
        assertEquals(munjun, now.personId)
        assertEquals(1, now.confirmed)
        // merge preview never proposes a confirmed face either
        val loose = person(null); face("l0", around(D), loose)
        val preview = fi.planMergePreview(dongwi)!!
        assertTrue(now.id !in preview.candidates.map { it.faceId })
        assertEquals(munjun, faces.getFacesForPhoto("p0").single().personId)
    }
}
