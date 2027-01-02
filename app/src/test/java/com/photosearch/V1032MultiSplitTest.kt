
package com.photosearch

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.photosearch.data.*
import com.photosearch.faces.FaceClustering
import com.photosearch.faces.FaceIndex
import com.photosearch.faces.MultiSplitMath
import com.photosearch.utils.Limits
import java.util.Calendar
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V1032MultiSplitTest {
    private lateinit var ctx: Context
    private lateinit var db: PhotoDatabase
    private lateinit var fi: FaceIndex
    private var seq = 0

    @Before fun setUp() {
        PhotoDatabase.closeInstance()
        val f = FaceIndex::class.java.getDeclaredField("instance"); f.isAccessible = true; f.set(null, null)
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getDatabasePath("photo_search.db").delete()
        ctx.getSharedPreferences("indexing", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("anchor_undo", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("db_backup_policy", Context.MODE_PRIVATE).edit().clear().commit()
        db = PhotoDatabase.getInstance(ctx)
        fi = FaceIndex.get(ctx)
    }

    private fun v(vararg xs: Float): FloatArray { val a = FloatArray(128); xs.forEachIndexed { i, x -> a[i] = x }; return FaceClustering.l2normalize(a) }
    private fun mix(a: FloatArray, b: FloatArray, wa: Float, wb: Float) = FaceClustering.l2normalize(FloatArray(128) { wa * a[it] + wb * b[it] })
    private val D = v(1f)
    private val N = v(0f, 1f)
    private val T = v(0f, 0f, 1f)

    private suspend fun person(name: String?) = db.faceDao().insertPerson(PersonEntity(name = name, createdAt = 1))
    private suspend fun face(e: FloatArray, p: Long, confirmed: Int = 0, year: Int? = 2024, aligned: Int = 1, uri: String? = null): Long {
        val u = uri ?: "m-${seq++}"
        if (db.photoDao().getPhotoByUri(u) == null) {
            val t = year?.let { Calendar.getInstance().apply { set(it, 5, 1) }.timeInMillis }
            db.photoDao().insertPhoto(PhotoEntity(contentUri = u, dateModified = t ?: 1L, size = 1, ocrText = "", phoneNumbers = "[]", tags = "[]", isBusinessCard = false, indexedAt = 1, dateTaken = t))
        }
        return db.faceDao().insertFace(FaceEntity(photoUri = u, boxLeft = .1f, boxTop = .1f, boxRight = .4f, boxBottom = .4f, embedding = FaceClustering.toBytes(e), personId = p, createdAt = 1, confirmed = confirmed, aligned = aligned))
    }

    private suspend fun anchors(p: Long, n: Int = 3, year: Int? = 2024) {
        repeat(n) { face(D, p, 1, year) }
    }

    @Test fun recommendedValuesAreSeparateAndMarkedForApproval() {
        assertEquals(0.60f, Limits.FACE_MULTI_SPLIT_CLUSTER_SIM)
        assertEquals(0.10f, Limits.FACE_SPLIT_MARGIN)
        assertEquals(0.20f, Limits.FACE_SPLIT_PRECHECK_MARGIN)
        assertEquals(2, Limits.FACE_SPLIT_PRECHECK_MIN_CLUSTER)
        assertEquals(1, Limits.FACE_SPLIT_PRECHECK_NEARBY_YEARS)
        assertEquals(3, Limits.FACE_SPLIT_PRECHECK_MIN_NEARBY_ANCHORS)
        assertEquals(0.60f, Limits.FACE_MULTI_SPLIT_SOURCE_WARN_SIM)
        assertEquals(10, Limits.FACE_MULTI_SPLIT_UNDO_HISTORY)
        val src = java.io.File("src/main/java/com/photosearch/utils/Limits.kt").readText()
        assertTrue(src.contains("approved by user 2027-01-02 23:58 KST"))
        assertFalse(src.contains("NEEDS APPROVAL"))
        for (name in listOf("FACE_MULTI_SPLIT_CLUSTER_SIM", "FACE_SPLIT_MARGIN", "FACE_SPLIT_PRECHECK_MARGIN", "FACE_SPLIT_PRECHECK_MIN_CLUSTER", "FACE_SPLIT_PRECHECK_NEARBY_YEARS", "FACE_SPLIT_PRECHECK_MIN_NEARBY_ANCHORS", "FACE_MULTI_SPLIT_SOURCE_WARN_SIM", "FACE_MULTI_SPLIT_UNDO_HISTORY", "FACE_MULTI_SPLIT_BLOCK_WITHOUT_SOURCE_ANCHORS")) {
            val before = src.substringBefore("const val " + name + " ")
            val comment = before.substring(before.lastIndexOf("/**"))
            assertTrue(name + comment, comment.contains("approved by user 2027-01-02 23:58 KST"))
        }
        assertTrue(Limits.FACE_MULTI_SPLIT_BLOCK_WITHOUT_SOURCE_ANCHORS)
        val ui = java.io.File("src/main/java/com/photosearch/ui/FaceSplitUi.kt").readText()
        assertTrue(ui.contains("아닌 얼굴을 모두 고르세요 (여러 아이가 섞여도 괜찮아요)"))
        assertFalse(ui.contains("다른 아이 한 명의 얼굴을 모두 고르세요"))
    }

    @Test fun averageLinkageKeepsDifferentChildrenAndSamePhotoApart() {
        val a1 = MultiSplitMath.Item(1, "p1", N)
        val a2 = MultiSplitMath.Item(2, "p2", N)
        val b1 = MultiSplitMath.Item(3, "p3", T)
        val same = MultiSplitMath.Item(4, "p1", N)
        val groups = MultiSplitMath.cluster(listOf(a1, a2, b1, same))
        assertTrue(groups.any { it.toSet() == setOf(1L, 2L) })
        assertTrue(groups.any { it == listOf(3L) })
        assertTrue(groups.any { it == listOf(4L) })
        assertEquals(3, groups.size)
    }

    @Test fun highSourceScoreStartsExcludedAndIsNotLearnedUnlessExplicit() = runBlocking {
        val dong = person("동휘")
        anchors(dong)
        val other1 = face(N, dong)
        val other2 = face(N, dong)
        val lookalike = face(D, dong)
        val plan = fi.planMultiSplit(dong, setOf(other1, other2, lookalike))!!
        assertTrue(lookalike in plan.defaultExcluded)
        assertFalse(other1 in plan.defaultExcluded)
        val groups = plan.groups.map { it.faceIds }
        val r = fi.applyMultiSplit(dong, groups, setOf(other1, other2, lookalike), emptySet())!!
        assertEquals(dong, db.faceDao().getFace(lookalike)!!.personId)
        assertEquals(2, r.moved)
        assertEquals(0, db.faceDao().getFace(other1)!!.confirmed)
        val rejects = db.faceDao().getRejectsForPerson(dong).map { it.faceId }.toSet()
        assertTrue(other1 in rejects)
        assertFalse(lookalike in rejects)

        val look2 = face(D, dong)
        val plan2 = fi.planMultiSplit(dong, setOf(look2))!!
        val r2 = fi.applyMultiSplit(dong, plan2.groups.map { it.faceIds }, setOf(look2), setOf(look2))!!
        assertEquals(1, r2.moved)
        assertTrue(look2 in db.faceDao().getRejectsForPerson(dong).map { it.faceId })
        assertEquals(1, fi.undoMultiSplit(dong, r2.opId))
        assertFalse(look2 in db.faceDao().getRejectsForPerson(dong).map { it.faceId })
        assertEquals(dong, db.faceDao().getFace(look2)!!.personId)
    }

    @Test fun undoRemovesLearnedNotMemoryOfSelectedFaces() = runBlocking {
        val dong = person("동휘")
        anchors(dong)
        val a = face(N, dong)
        val b = face(N, dong)
        val plan = fi.planMultiSplit(dong, setOf(a, b))!!
        val r = fi.applyMultiSplit(dong, plan.groups.map { it.faceIds }, setOf(a, b), emptySet())!!
        assertTrue(db.faceDao().getRejectsForPerson(dong).any { it.faceId == a })
        val created = r.createdPersonIds.single()
        assertEquals(2, fi.undoMultiSplit(dong, r.opId))
        assertEquals(dong, db.faceDao().getFace(a)!!.personId)
        assertEquals(dong, db.faceDao().getFace(b)!!.personId)
        assertTrue(db.faceDao().getRejectsForPerson(dong).none { it.faceId == a || it.faceId == b })
        assertNull(db.faceDao().getPerson(created))
    }

    @Test fun detachedFaceBecomesItsOwnPersonAndMovedFacesAreNotAnchors() = runBlocking {
        val dong = person("동휘")
        anchors(dong)
        val a = face(N, dong)
        val b = face(N, dong)
        val c = face(N, dong)
        val plan = fi.planMultiSplit(dong, setOf(a, b, c), detached = setOf(c))!!
        assertEquals(1, plan.groups.count { c in it.faceIds && it.singleton })
        assertTrue(plan.groups.any { it.faceIds.toSet() == setOf(a, b) })
        val r = fi.applyMultiSplit(dong, plan.groups.map { it.faceIds }, setOf(a, b, c), emptySet())!!
        assertEquals(1, r.groups)
        assertEquals(1, r.singletons)
        assertEquals(0, db.faceDao().getFace(a)!!.confirmed)
        assertEquals(0, db.faceDao().getFace(c)!!.confirmed)
        assertNotEquals(db.faceDao().getFace(a)!!.personId, db.faceDao().getFace(c)!!.personId)
        assertTrue(db.faceDao().getFace(c)!!.personId in fi.singletonSplitPersonIds())
    }

    @Test fun precheckNeedsNearbyAnchorsAndCaptureDate() = runBlocking {
        val dong = person("동휘")
        anchors(dong, 3, 2024)
        val a = face(N, dong, year = 2024)
        val b = face(N, dong, year = 2024)
        val plan = fi.planMultiSplit(dong, setOf(a, b))!!
        val r = fi.applyMultiSplit(dong, plan.groups.map { it.faceIds }, setOf(a, b), emptySet())!!
        val near = face(N, dong, year = 2024)
        val far = face(N, dong, year = 2018)
        val undated = face(N, dong, year = null)
        val sp = fi.planSimilarSplit(dong, r.opId)!!
        val byId = (sp.candidates + sp.ambiguous).associateBy { it.faceId }
        assertTrue(byId[near]!!.precheck)
        assertNotNull(byId[far])
        assertNotNull(byId[undated])
        assertFalse(byId[far]!!.precheck)
        assertFalse(byId[undated]!!.precheck)
        assertEquals("가까운 시기 기준 부족", byId[far]!!.reason)
        assertEquals("촬영일 없음", byId[undated]!!.reason)
    }

    @Test fun noSourceAnchorsBlocksMoveAndSuggestions() = runBlocking {
        val dong = person("동휘")
        val a = face(N, dong)
        val b = face(N, dong)
        val plan = fi.planMultiSplit(dong, setOf(a, b))!!
        assertTrue(plan.noSourceAnchors)
        assertNull(fi.applyMultiSplit(dong, plan.groups.map { it.faceIds }, setOf(a, b), emptySet()))
        assertEquals(dong, db.faceDao().getFace(a)!!.personId)
    }

    @Test fun undoKeepsPersonThatLaterReceivedOtherFacesAndRecordsLiveInDb() = runBlocking {
        val dong = person("동휘")
        anchors(dong)
        val a = face(N, dong)
        val b = face(N, dong)
        val plan = fi.planMultiSplit(dong, setOf(a, b))!!
        val r = fi.applyMultiSplit(dong, plan.groups.map { it.faceIds }, setOf(a, b), emptySet())!!
        val created = r.createdPersonIds.single()
        val extra = face(T, created)
        db.openHelper.writableDatabase.query("SELECT COUNT(*) FROM multi_split_ops WHERE id = ${r.opId}").use { c ->
            assertTrue(c.moveToFirst()); assertEquals(1, c.getInt(0))
        }
        assertEquals(2, fi.undoMultiSplit(dong, r.opId))
        assertNotNull(db.faceDao().getPerson(created))
        assertEquals(created, db.faceDao().getFace(extra)!!.personId)
        assertEquals(dong, db.faceDao().getFace(a)!!.personId)
    }

    @Test fun unalignedSelectedFaceGoesToUnsortedBucket() = runBlocking {
        val dong = person("동휘")
        anchors(dong)
        val a = face(N, dong)
        val u = face(T, dong, aligned = 0)
        val plan = fi.planMultiSplit(dong, setOf(a, u))!!
        assertEquals(listOf(u), plan.unsorted)
        val r = fi.applyMultiSplit(dong, plan.groups.map { it.faceIds } + listOf(plan.unsorted), setOf(a, u), emptySet())!!
        assertEquals(1, r.unsorted)
        val bucket = db.faceDao().getUnsortedPerson()!!
        assertEquals(bucket.id, db.faceDao().getFace(u)!!.personId)
    }

    @Test fun similarApplyMovesOnlyCheckedFacesThatStillQualify() = runBlocking {
        val dong = person("동휘")
        anchors(dong, 3, 2024)
        val a = face(N, dong, year = 2024)
        val b = face(N, dong, year = 2024)
        val plan = fi.planMultiSplit(dong, setOf(a, b))!!
        val r = fi.applyMultiSplit(dong, plan.groups.map { it.faceIds }, setOf(a, b), emptySet())!!
        val near = face(N, dong, year = 2024)
        val other = face(N, dong, year = 2024)
        val sp = fi.planSimilarSplit(dong, r.opId)!!
        assertTrue(sp.candidates.any { it.faceId == near })
        val dest = sp.candidates.first { it.faceId == near }.destPersonId
        val moved = fi.applySimilarSplit(sp, setOf(near), sp.prechecked)
        assertEquals(1, moved)
        assertEquals(dest, db.faceDao().getFace(near)!!.personId)
        assertEquals(dong, db.faceDao().getFace(other)!!.personId)
        assertEquals(0, db.faceDao().getFace(near)!!.confirmed)
        assertTrue(db.faceDao().getRejectsForPerson(dong).none { it.faceId == near })
    }

    @Test fun undoRecordIsInsideTheDatabaseFile() = runBlocking {
        val dong = person("동휘")
        anchors(dong)
        val a = face(N, dong)
        val b = face(N, dong)
        val plan = fi.planMultiSplit(dong, setOf(a, b))!!
        val r = fi.applyMultiSplit(dong, plan.groups.map { it.faceIds }, setOf(a, b), emptySet())!!
        val dbFile = ctx.getDatabasePath("photo_search.db")
        db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(FULL)").use { it.moveToFirst() }
        val copy = java.io.File(ctx.cacheDir, "multi-copy.db")
        dbFile.copyTo(copy, overwrite = true)
        android.database.sqlite.SQLiteDatabase.openDatabase(copy.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use { sdb ->
            sdb.rawQuery("SELECT COUNT(*) FROM multi_split_ops WHERE id = ?", arrayOf(r.opId.toString())).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(1, c.getInt(0))
            }
        }
    }

}
