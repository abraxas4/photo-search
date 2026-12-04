package com.photosearch

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.photosearch.data.FaceEntity
import com.photosearch.data.PersonEntity
import com.photosearch.data.PhotoDatabase
import com.photosearch.data.PhotoEntity
import com.photosearch.faces.DetectedFace
import com.photosearch.faces.FaceClustering
import com.photosearch.faces.FaceIndex
import com.photosearch.utils.IndexPrefs
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Random

/**
 * v1.0.13: what the app learns when the user takes faces out of a person (빼기, 정리, moving), the
 * "자동 분류 안 됨" bucket for faces without eye landmarks, and names surviving a changed face pipeline.
 * Look-alike father/son as in FaceIndexBehaviourTest (문준 / 동휘, cos ~0.75).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FaceLearningBehaviourTest {
    private val rnd = Random(11)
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

    private val M = unit()
    private val D = mix(M, unit(), 0.75f, 0.66f)

    private suspend fun photo(uri: String) = db.photoDao().insertPhoto(
        PhotoEntity(contentUri = uri, dateModified = 1, size = 1, ocrText = "", phoneNumbers = "[]", tags = "[]", isBusinessCard = false, indexedAt = 1, indexGen = 0))

    private suspend fun face(uri: String, e: FloatArray, person: Long, confirmed: Int = 0, aligned: Int = 1): Long {
        photo(uri)
        return db.faceDao().insertFace(FaceEntity(photoUri = uri, boxLeft = .1f, boxTop = .1f, boxRight = .4f, boxBottom = .4f,
            embedding = FaceClustering.toBytes(e), personId = person, createdAt = 1, confirmed = confirmed, aligned = aligned))
    }

    private suspend fun person(name: String?) = db.faceDao().insertPerson(PersonEntity(name = name, createdAt = 1))

    private fun detected(e: FloatArray, aligned: Boolean = true) = DetectedFace(.1f, .1f, .4f, .4f, e, aligned)

    /** 문준 with 5 real faces and 3 동휘 faces that got in by mistake. */
    private suspend fun mixedMunjun(): Triple<Long, List<Long>, List<Long>> {
        val munjun = person("문준")
        val m = (0..4).map { face("m$it", around(M), munjun) }
        val w = (0..2).map { face("w$it", around(D), munjun) }
        return Triple(munjun, m, w)
    }

    @Test
    fun removingOneFaceOffersTheLookAlikesAndLearnsThem() = runBlocking {
        val faces = db.faceDao()
        val (munjun, m, w) = mixedMunjun()
        for (i in 0..2) faces.refreshPersonNames("w$i")
        assertEquals(3, db.photoDao().searchPhotos("문준").first().count { it.contentUri.startsWith("w") })
        val plan = fi.planRemove(w[0])!!
        assertEquals(w.toSet(), plan.removes.map { it.faceId }.toSet())        // the other 동휘 faces come along, 문준 faces stay
        assertTrue(plan.removes.filter { !it.picked }.all { it.simRemoved > it.simPerson })
        assertEquals(8, faces.getFacesForPerson(munjun).size)                  // preview changes nothing

        fi.applyRemove(plan, kept = setOf(w[2]))                               // the user says w2 is 문준 after all
        assertEquals(m.toSet() + w[2], faces.getFacesForPerson(munjun).map { it.id }.toSet())
        assertEquals(1, faces.getFace(w[2])!!.confirmed)
        val out = faces.getFace(w[0])!!.personId
        assertNotEquals(munjun, out)
        assertEquals(out, faces.getFace(w[1])!!.personId)                      // the removed faces stay together
        assertEquals(1, faces.getFace(w[0])!!.confirmed)                       // picked by the user
        assertEquals(2, faces.observeRejectCount(munjun).first())              // learned: w0, w1 are not 문준
        assertEquals(1, db.photoDao().searchPhotos("문준").first().count { it.contentUri.startsWith("w") })
    }

    @Test
    fun namingAgainDoesNotPullTheRemovedFacesBack() = runBlocking {
        val faces = db.faceDao()
        val (munjun, _, w) = mixedMunjun()
        fi.applyRemove(fi.planRemove(w[0])!!)
        val out = faces.getFace(w[1])!!.personId
        // v1.0.12: the removed (unnamed) cluster is 0.75 like 문준, so auto-merge after naming took w1, w2 back
        fi.autoMergeInto(munjun)
        assertEquals(out, faces.getFace(w[1])!!.personId)
        assertEquals(out, faces.getFace(w[2])!!.personId)
        assertEquals(5, faces.getFacesForPerson(munjun).size)
    }

    @Test
    fun learnedFacesKeepNewLookAlikesOutEvenAfterTheRemovedPhotosAreGone() = runBlocking {
        val faces = db.faceDao()
        val (munjun, _, w) = mixedMunjun()
        fi.applyRemove(fi.planRemove(w[0])!!)
        // the removed photos are deleted from the phone; what was learned stays with 문준
        for (i in 0..2) faces.deleteFacesForPhoto("w$i")
        faces.deleteEmptyUnnamedPersons()
        IndexPrefs.requestFullReindex(ctx, 0)                                  // reload everything from the DB
        assertEquals(3, faces.observeRejectCount(munjun).first())

        fi.assignFaces("n0", listOf(detected(around(D))))                      // a new 동휘 photo
        assertNotEquals(munjun, faces.getFacesForPhoto("n0").single().personId)
        fi.assignFaces("n1", listOf(detected(around(M))))                      // a new 문준 photo
        assertEquals(munjun, faces.getFacesForPhoto("n1").single().personId)
    }

    @Test
    fun movingAFaceBackForgetsWhatWasLearnedForIt() = runBlocking {
        val faces = db.faceDao()
        val (munjun, _, w) = mixedMunjun()
        fi.removeFace(w[0])                                                    // only this face, by mistake
        assertEquals(1, faces.observeRejectCount(munjun).first())
        fi.applyMove(fi.planMove(w[0], munjun)!!)                              // the user puts it back
        assertEquals(munjun, faces.getFace(w[0])!!.personId)
        assertEquals(0, faces.observeRejectCount(munjun).first())
        // and moving faces away teaches "not the source"
        val dongwi = person("동휘")
        face("d0", around(D), dongwi)
        fi.applyMove(fi.planMove(w[1], dongwi)!!)
        assertTrue(faces.observeRejectCount(munjun).first() >= 1)
        // 동휘 and 문준 merged by the user after all: faces that are now 문준's own are not "not 문준" any more
        fi.merge(dongwi, munjun)
        assertEquals(0, faces.observeRejectCount(munjun).first())
        // forget everything
        fi.removeFace(faces.getFacesForPerson(munjun).first { it.photoUri == "w2" }.id)
        assertEquals(1, faces.observeRejectCount(munjun).first())
        fi.forgetLearned(munjun)
        assertEquals(0, faces.observeRejectCount(munjun).first())
    }

    @Test
    fun cleanupFindsTheFacesThatDoNotFitAndSendsThemWhereTheyBelong() = runBlocking {
        val faces = db.faceDao()
        val mom = person("엄마")
        val dad = person("아빠")
        val momC = unit(); val dadC = unit(); val stranger = unit()
        val good = (0..9).map { face("g$it", around(momC), mom) }
        val dadFaces = (0..2).map { face("p$it", around(dadC), mom) }          // 아빠 faces under 엄마
        val strangers = (0..1).map { face("s$it", around(stranger), mom) }
        val confirmedOdd = face("c0", around(unit()), mom, confirmed = 1)       // user put it here: never proposed
        (0..2).forEach { face("a$it", around(dadC), dad) }

        val plan = fi.planCleanup(mom)!!
        assertNull(plan.pickedFaceId)
        assertEquals((dadFaces + strangers).toSet(), plan.removes.map { it.faceId }.toSet())
        assertTrue(confirmedOdd !in plan.removes.map { it.faceId })

        fi.applyRemove(plan)
        assertEquals(good.toSet() + confirmedOdd, faces.getFacesForPerson(mom).map { it.id }.toSet())
        assertTrue(dadFaces.all { faces.getFace(it)!!.personId == dad })       // went to 아빠 (named, closest)
        val s0 = faces.getFace(strangers[0])!!.personId
        assertTrue(s0 != mom && s0 != dad)
        assertEquals(s0, faces.getFace(strangers[1])!!.personId)                // the two strangers together
        assertEquals(5, faces.observeRejectCount(mom).first())
        assertEquals(0, fi.planCleanup(mom)!!.removes.size)                     // nothing left to clean
    }

    @Test
    fun facesWithoutEyeLandmarksGoToTheUnsortedBucket() = runBlocking {
        val faces = db.faceDao()
        val munjun = person("문준")
        (0..2).forEach { face("m$it", around(M), munjun) }
        val e = around(M)                                                       // even if it would match 문준
        fi.assignFaces("u0", listOf(detected(e, aligned = false)))
        fi.assignFaces("u1", listOf(detected(around(unit()), aligned = false)))
        val bucket = faces.getUnsortedPerson()!!
        assertEquals(bucket.id, faces.getFacesForPhoto("u0").single().personId)
        assertEquals(bucket.id, faces.getFacesForPhoto("u1").single().personId)
        assertEquals(0, faces.getFacesForPhoto("u0").single().aligned)
        val people = faces.observePeople().first()
        assertEquals(bucket.id, people.last().id)                               // listed last
        assertTrue(people.last().isUnsorted)
        // it cannot be named or merged
        assertEquals(bucket.id, fi.rename(bucket.id, "누구"))
        assertNull(faces.getPerson(bucket.id)!!.name)
        fi.merge(bucket.id, munjun)
        assertNotNull(faces.getPerson(bucket.id))
        assertNull(fi.planRemove(faces.getFacesForPhoto("u0").single().id))
        // the user moves a known face to 문준: only that face moves, it is confirmed, and survives Index Now
        val id = faces.getFacesForPhoto("u0").single().id
        val plan = fi.planMove(id, munjun)!!
        assertEquals(1, plan.moves.size)
        fi.applyMove(plan)
        assertEquals(munjun, faces.getFace(id)!!.personId)
        assertEquals(1, faces.getFace(id)!!.confirmed)
        assertEquals(0, faces.observeRejectCount(munjun).first())                // nothing learned from box crops
        IndexPrefs.requestFullReindex(ctx, 0)
        fi.assignFaces("u0", listOf(detected(e, aligned = false)))
        assertEquals(munjun, faces.getFacesForPhoto("u0").single().personId)
    }

    @Test
    fun aChangedFacePipelineKeepsNamesDuringIndexNow() = runBlocking {
        val faces = db.faceDao()
        val munjun = person("문준")
        val unnamed = person(null)
        face("m0", around(M), munjun)
        face("x0", unit(), unnamed)
        IndexPrefs.requestFullReindex(ctx, 0)
        // the new pipeline gives a completely different embedding for the same detections
        val newM = unit()
        fi.assignFaces("m0", listOf(detected(newM)))
        assertEquals(munjun, faces.getFacesForPhoto("m0").single().personId)    // name kept (FACE_LABEL_CARRIED)
        fi.assignFaces("x0", listOf(detected(unit())))
        assertNotEquals(munjun, faces.getFacesForPhoto("x0").single().personId) // unnamed: matched again
        // the same embedding as stored is just matched as before
        fi.assignFaces("m0", listOf(detected(newM)))
        assertEquals(munjun, faces.getFacesForPhoto("m0").single().personId)
    }
}
