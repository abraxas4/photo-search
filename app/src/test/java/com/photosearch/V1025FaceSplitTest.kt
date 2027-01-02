package com.photosearch

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.photosearch.data.FaceEntity
import com.photosearch.data.PersonEntity
import com.photosearch.data.PhotoDatabase
import com.photosearch.data.PhotoEntity
import com.photosearch.faces.FaceClustering
import com.photosearch.faces.FaceIndex
import com.photosearch.faces.FaceSplitMath
import com.photosearch.ui.PeoplePicker
import com.photosearch.data.PersonSummary
import com.photosearch.utils.Limits
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Calendar

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V1025FaceSplitTest {
    private lateinit var ctx: Context
    private lateinit var db: PhotoDatabase
    private lateinit var fi: FaceIndex

    @Before
    fun setUp() {
        PhotoDatabase.closeInstance()
        val f = FaceIndex::class.java.getDeclaredField("instance"); f.isAccessible = true; f.set(null, null)
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getDatabasePath("photo_search.db").delete()
        ctx.getSharedPreferences("indexing", Context.MODE_PRIVATE).edit().clear().commit()
        db = PhotoDatabase.getInstance(ctx)
        fi = FaceIndex.get(ctx)
    }

    private fun v(vararg xs: Float): FloatArray { val a = FloatArray(128); xs.forEachIndexed { i, x -> a[i] = x }; return FaceClustering.l2normalize(a) }
    private fun mix(a: FloatArray, b: FloatArray, wa: Float, wb: Float) = FaceClustering.l2normalize(FloatArray(128) { wa * a[it] + wb * b[it] })

    private val D = v(1f, 0f, 0f, 0f)          // 동휘
    private val N = v(0.75f, 0.66f, 0f, 0f)    // other child, look-alike of 동휘
    private val T = v(0f, 0f, 1f, 0f)          // third child

    private suspend fun person(name: String?) = db.faceDao().insertPerson(PersonEntity(name = name, createdAt = 1))

    private suspend fun photo(uri: String, year: Int? = null) {
        val t = year?.let { Calendar.getInstance().apply { set(it, 5, 1) }.timeInMillis } ?: 1L
        db.photoDao().insertPhoto(PhotoEntity(contentUri = uri, dateModified = t, size = 1, ocrText = "", phoneNumbers = "[]", tags = "[]", isBusinessCard = false, indexedAt = 1, dateTaken = year?.let { t }))
    }

    private suspend fun face(uri: String, e: FloatArray, p: Long, confirmed: Int = 0, year: Int? = null): Long {
        photo(uri, year)
        return db.faceDao().insertFace(FaceEntity(photoUri = uri, boxLeft = .1f, boxTop = .1f, boxRight = .4f, boxBottom = .4f, embedding = FaceClustering.toBytes(e), personId = p, createdAt = 1, confirmed = confirmed, aligned = 1))
    }

    private fun near(base: FloatArray, k: Float, axis: Int) = mix(base, v(*FloatArray(4).also { it[axis] = 1f }), 1f, k)

    @Test
    fun limitsAreTheProposedValues() {
        assertEquals(0.10f, Limits.FACE_SPLIT_MARGIN)
        assertEquals(3, Limits.FACE_SPLIT_TOP_K)
    }

    @Test
    fun topKMeanAndJudgeRules() {
        val anchors = listOf(v(1f, 0f), v(1f, 0.1f), v(1f, 0.2f), v(0f, 1f))
        val e = v(1f, 0f)
        val expect = anchors.map { FaceClustering.cosine(e, it) }.sortedDescending().take(3).average().toFloat()
        assertEquals(expect, FaceSplitMath.topKMean(e, anchors, 3), 1e-5f)
        assertEquals(FaceSplitMath.Verdict.PROPOSE, FaceSplitMath.judge(0.55f, 0.74f, Float.NaN, 0.10f))
        assertEquals(FaceSplitMath.Verdict.MARGIN_SOURCE, FaceSplitMath.judge(0.68f, 0.72f, Float.NaN, 0.10f))
        assertEquals(FaceSplitMath.Verdict.BELOW_GATE, FaceSplitMath.judge(0.1f, 0.5f, Float.NaN, 0.10f))
        // N must beat all other persons
        assertEquals(FaceSplitMath.Verdict.NOT_BEST_OTHER, FaceSplitMath.judge(0.3f, 0.75f, 0.80f, 0.10f))
        assertEquals(listOf(2021), FaceSplitMath.missingYears(listOf(2020, 2021, 2022), listOf(2020, 2022)))
    }

    @Test
    fun unnamedLabelsIncludeId() {
        val p = PersonSummary(id = 7, name = null, photoCount = 1, faceCount = 1, coverFaceId = 1)
        assertEquals("이름 없음 7", PeoplePicker.label(p))
        assertEquals("이름 없음 9", PeoplePicker.labelOf(emptyList(), 9, null))
        val src = java.io.File("src/main/java/com/photosearch/ui/PeopleScreen.kt").readText()
        assertFalse(src.contains("?: \"이름 없음\""))
    }

    @Test
    fun selectedFacesBecomeNewUnnamedPersonAnchorsAndRejectsForSource() = runBlocking {
        val dong = person("동휘")
        val dAnchor = face("d0", D, dong, confirmed = 1)
        val n1 = face("n1", N, dong); val n2 = face("n2", near(N, 0.05f, 3), dong)
        val stay = face("d1", near(D, 0.05f, 3), dong)
        val r = fi.splitFacesToNewPerson(dong, setOf(n1, n2))!!
        val dao = db.faceDao()
        val np = dao.getPerson(r.newPersonId)!!
        assertNull(np.name)
        assertEquals(r.newPersonId, dao.getFace(n1)!!.personId)
        assertEquals(1, dao.getFace(n1)!!.confirmed)
        assertEquals(1, dao.getFace(n2)!!.confirmed)
        assertEquals(dong, dao.getFace(stay)!!.personId)
        assertEquals(0, dao.getFace(stay)!!.confirmed)
        val rej = dao.getRejectsForPerson(dong).map { it.faceId }.toSet()
        assertEquals(setOf(n1, n2), rej)
        assertTrue(dAnchor > 0)
        assertTrue(java.io.File(ctx.filesDir, com.photosearch.utils.DbBackup.BACKUP_DIR).listFiles()!!.any { it.name.contains("face_split") })
    }

    /** 동휘 anchors + N anchors, returns ids. */
    private class Scene(val dong: Long, val n: Long, val nFaces: List<Long>, val dFaces: List<Long>)

    private suspend fun scene(third: Boolean = false): Scene {
        val dong = person("동휘")
        repeat(3) { face("da$it", near(D, 0.03f * it, 3), dong, confirmed = 1) }
        val nFaces = (0 until 3).map { face("nf$it", near(N, 0.03f * it, 3), dong) }
        val created = fi.splitFacesToNewPerson(dong, nFaces.toSet())!!
        val dFaces = (0 until 3).map { face("df$it", near(D, 0.04f * it, 2), dong) }
        if (third) { val t = person("셋째"); repeat(3) { face("tf$it", near(T, 0.03f * it, 3), t, confirmed = 1) } }
        return Scene(dong, created.newPersonId, nFaces, dFaces)
    }

    @Test
    fun splitCleanupProposesOtherChildButNotDonghwi() = runBlocking {
        val s = scene()
        val more = (0 until 2).map { face("nm$it", near(N, 0.02f * it, 2), s.dong) }
        val plan = fi.planSplitCleanup(s.dong, s.n)!!
        val ids = (plan.proposed + plan.notInAnchors).map { it.faceId }.toSet()
        assertTrue(ids.containsAll(more))
        assertTrue(s.dFaces.none { it in ids })
        assertFalse(plan.needsSourceAnchors)
    }

    @Test
    fun thirdChildIsNotProposedForN() = runBlocking {
        val s = scene(third = true)
        val tFace = face("tx", near(T, 0.02f, 2), s.dong)
        val plan = fi.planSplitCleanup(s.dong, s.n)!!
        val ids = (plan.proposed + plan.notInAnchors).map { it.faceId }.toSet()
        assertFalse("third child must not be proposed for N", tFace in ids)
    }

    @Test
    fun pollutedRejectMemoryIsNotUsedByGeneralCheck() = runBlocking {
        val dong = person("동휘")
        repeat(3) { face("da$it", near(D, 0.03f * it, 3), dong, confirmed = 1) }
        val d = face("dx", near(D, 0.02f, 2), dong)
        // polluted memory: 동휘's own face stored as '아님' for 동휘
        db.faceDao().insertReject(com.photosearch.data.FaceRejectEntity(personId = dong, faceId = d, embedding = FaceClustering.toBytes(near(D, 0.02f, 2)), createdAt = 1))
        val plan = fi.planSplitCleanup(dong, null)!!
        assertFalse((plan.proposed + plan.notInAnchors + plan.ambiguous).any { it.faceId == d })
    }

    @Test
    fun generalCheckProposesOnlyWhenAnotherPersonIsClearlyBetter() = runBlocking {
        val s = scene()
        val more = face("nm", near(N, 0.02f, 2), s.dong)
        val plan = fi.planSplitCleanup(s.dong, null)!!
        val c = (plan.proposed + plan.notInAnchors).firstOrNull { it.faceId == more }
        assertNotNull(c)
        assertEquals(s.n, c!!.destPersonId)
        assertTrue(s.dFaces.none { d -> (plan.proposed + plan.notInAnchors).any { it.faceId == d } })
    }

    @Test
    fun samePhotoRuleOneCandidatePerPhotoAndPhotosAlreadyHavingN() = runBlocking {
        val s = scene()
        // two N-like faces on one photo, both assigned to 동휘
        val a = db.faceDao().insertFace(FaceEntity(photoUri = "nm0", boxLeft = .5f, boxTop = .5f, boxRight = .8f, boxBottom = .8f, embedding = FaceClustering.toBytes(near(N, 0.01f, 3)), personId = s.dong, createdAt = 1, aligned = 1))
        val b = db.faceDao().insertFace(FaceEntity(photoUri = "nm0", boxLeft = .1f, boxTop = .5f, boxRight = .3f, boxBottom = .8f, embedding = FaceClustering.toBytes(near(N, 0.02f, 3)), personId = s.dong, createdAt = 1, aligned = 1))
        // a photo that already has an unconfirmed face of N
        photo("shared")
        db.faceDao().insertFace(FaceEntity(photoUri = "shared", boxLeft = .1f, boxTop = .1f, boxRight = .3f, boxBottom = .3f, embedding = FaceClustering.toBytes(N), personId = s.n, createdAt = 1, confirmed = 0, aligned = 1))
        val c = db.faceDao().insertFace(FaceEntity(photoUri = "shared", boxLeft = .5f, boxTop = .5f, boxRight = .8f, boxBottom = .8f, embedding = FaceClustering.toBytes(near(N, 0.01f, 2)), personId = s.dong, createdAt = 1, aligned = 1))
        val plan = fi.planSplitCleanup(s.dong, s.n)!!
        val main = (plan.proposed + plan.notInAnchors).map { it.faceId }
        assertEquals(1, listOf(a, b).count { it in main })
        assertTrue(listOf(a, b).any { id -> plan.ambiguous.any { it.faceId == id } })
        assertFalse(c in main)
        assertTrue(plan.ambiguous.any { it.faceId == c })
    }

    @Test
    fun applyMovesOnlyCheckedFacesWithoutLearningOrConfirming() = runBlocking {
        val s = scene()
        val m1 = face("nm1", near(N, 0.02f, 2), s.dong)
        val m2 = face("nm2", near(N, 0.03f, 2), s.dong)
        val plan = fi.planSplitCleanup(s.dong, s.n)!!
        val ids = (plan.proposed + plan.notInAnchors + plan.ambiguous).map { it.faceId }
        assertTrue(m1 in ids && m2 in ids)
        val before = db.faceDao().getRejectsForPerson(s.dong).size
        assertEquals(0, fi.applySplitCleanup(plan, emptySet()))
        assertEquals(s.dong, db.faceDao().getFace(m1)!!.personId)
        assertEquals(1, fi.applySplitCleanup(plan, setOf(m1)))
        assertEquals(s.n, db.faceDao().getFace(m1)!!.personId)
        assertEquals(0, db.faceDao().getFace(m1)!!.confirmed)
        assertEquals(s.dong, db.faceDao().getFace(m2)!!.personId)
        assertEquals(0, db.faceDao().getFace(m2)!!.confirmed)
        assertEquals(before, db.faceDao().getRejectsForPerson(s.dong).size)
    }

    @Test
    fun reclassifyDoesNotSendSplitFacesBackToDonghwi() = runBlocking {
        val s = scene()
        val m1 = face("nm1", near(N, 0.02f, 2), s.dong)
        val plan = fi.planSplitCleanup(s.dong, s.n)!!
        fi.applySplitCleanup(plan, setOf(m1))
        val rc = fi.planReclassify()
        assertFalse(rc.changes.any { it.faceId == m1 && it.toPersonId == s.dong })
        assertFalse(rc.changes.any { it.faceId in s.nFaces && it.toPersonId == s.dong })
    }

    @Test
    fun missingAnchorYearsAreReported() = runBlocking {
        val dong = person("동휘")
        face("a20", D, dong, confirmed = 1, year = 2020)
        face("a22", near(D, 0.02f, 3), dong, confirmed = 1, year = 2022)
        face("f21", near(D, 0.03f, 3), dong, year = 2021)
        val plan = fi.planSplitCleanup(dong, null)!!
        assertEquals(listOf(2021), plan.missingYears)
        assertEquals(1, plan.anchorYears[2020])
    }

    @Test
    fun selectionListsPhotosWithTwoFacesOfSamePersonFirst() = runBlocking {
        val dong = person("동휘")
        val single = face("s1", D, dong)
        photo("two")
        val t1 = db.faceDao().insertFace(FaceEntity(photoUri = "two", boxLeft = .1f, boxTop = .1f, boxRight = .3f, boxBottom = .3f, embedding = FaceClustering.toBytes(D), personId = dong, createdAt = 1, aligned = 1))
        val t2 = db.faceDao().insertFace(FaceEntity(photoUri = "two", boxLeft = .5f, boxTop = .1f, boxRight = .7f, boxBottom = .3f, embedding = FaceClustering.toBytes(N), personId = dong, createdAt = 1, aligned = 1))
        val order = fi.facesForSelection(dong).map { it.id }
        assertEquals(setOf(t1, t2), order.take(2).toSet())
        assertEquals(single, order.last())
    }

    @Test
    fun saveAsAnchorConfirmsFaces() = runBlocking {
        val s = scene()
        val m1 = face("nm1", near(N, 0.02f, 2), s.dong)
        fi.applySplitCleanup(fi.planSplitCleanup(s.dong, s.n)!!, setOf(m1))
        fi.confirmFacesAsAnchors(setOf(m1))
        assertEquals(1, db.faceDao().getFace(m1)!!.confirmed)
    }
}
