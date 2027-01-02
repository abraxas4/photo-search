
package com.photosearch

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.photosearch.data.*
import com.photosearch.faces.FaceClustering
import com.photosearch.faces.FaceIndex
import com.photosearch.faces.MultiSplitMath
import com.photosearch.utils.Limits
import java.util.Calendar
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V1034FixesTest {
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
    private val D = v(1f)
    private val N = v(0f, 1f)
    private val T = v(0f, 0f, 1f)
    private suspend fun person(name: String?) = db.faceDao().insertPerson(PersonEntity(name = name, createdAt = 1))
    private suspend fun face(e: FloatArray, p: Long, confirmed: Int = 0, year: Int? = 2024, aligned: Int = 1): Long {
        val u = "v34-${seq++}"
        val t = year?.let { Calendar.getInstance().apply { set(it, 5, 1) }.timeInMillis }
        db.photoDao().insertPhoto(PhotoEntity(contentUri = u, dateModified = t ?: 1L, size = 1, ocrText = "", phoneNumbers = "[]", tags = "[]", isBusinessCard = false, indexedAt = 1, dateTaken = t))
        return db.faceDao().insertFace(FaceEntity(photoUri = u, boxLeft = .1f, boxTop = .1f, boxRight = .4f, boxBottom = .4f, embedding = FaceClustering.toBytes(e), personId = p, createdAt = 1, confirmed = confirmed, aligned = aligned))
    }
    private suspend fun anchors(p: Long, n: Int = 3, year: Int? = 2024) { repeat(n) { face(D, p, 1, year) } }

    @get:org.junit.Rule val tmp = org.junit.rules.TemporaryFolder()

    private suspend fun split(src: Long, vararg ids: Long): FaceIndex.MultiSplitResult {
        val s = ids.toSet()
        val p = fi.planMultiSplit(src, s)!!
        return fi.applyMultiSplit(src, p.groups.map { it.faceIds }, s, emptySet())!!
    }
    private fun count(sql: String): Int = db.openHelper.writableDatabase.query(sql).use { it.moveToFirst(); it.getInt(0) }

    @Test fun emptyNewerSplitDoesNotBlockEarlierUndo() = runBlocking {
        val dong = person("동휘")
        anchors(dong)
        val a = face(N, dong); val b = face(N, dong)
        val first = split(dong, a, b)
        val c = face(T, dong); val d = face(T, dong)
        val second = split(dong, c, d)
        assertEquals(-4, fi.undoMultiSplit(dong, first.opId))
        val merged = person("다른 사람")
        db.faceDao().setFacePerson(c, merged)
        db.faceDao().setFacePerson(d, merged)
        val h = fi.multiSplitUndoHistory(dong)
        assertEquals(second.opId, h[0].opId)
        assertTrue(h[0].nothingToUndo)
        assertFalse(h[1].nothingToUndo)
        assertEquals(2, fi.undoMultiSplit(dong, first.opId))
        assertEquals(dong, db.faceDao().getFace(a)!!.personId)
        assertEquals(dong, db.faceDao().getFace(b)!!.personId)
        assertEquals(merged, db.faceDao().getFace(c)!!.personId)
        assertEquals(2, count("SELECT undone FROM multi_split_ops WHERE id = ${second.opId}"))
        assertTrue(fi.multiSplitUndoHistory(dong).isEmpty())
        val people = java.io.File("src/main/java/com/photosearch/ui/PeopleScreen.kt").readText()
        assertTrue(people.contains("되돌릴 얼굴이 없어 건너뜀"))
        assertTrue(people.contains("history.firstOrNull { !it.nothingToUndo }"))
    }

    @Test fun similarSearchIncludesEarlierSplitPersons() = runBlocking {
        val dong = person("동휘")
        anchors(dong)
        val first = split(dong, face(N, dong), face(N, dong))
        val namedVec = v(0f, 0f, 0f, 1f)
        val named = split(dong, face(namedVec, dong), face(namedVec, dong))
        db.faceDao().setPersonName(named.createdPersonIds.single(), "이름 있음")
        val undoneVec = v(0f, 0f, 0f, 0f, 1f)
        val gone = split(dong, face(undoneVec, dong), face(undoneVec, dong))
        assertEquals(2, fi.undoMultiSplit(dong, gone.opId))
        val last = split(dong, face(T, dong), face(T, dong))
        val nearFirst = face(N, dong)
        val nearLast = face(T, dong)
        val nearNamed = face(namedVec, dong)
        val sp = fi.planSimilarSplit(dong, last.opId)!!
        assertEquals(first.createdPersonIds.single(), sp.candidates.first { it.faceId == nearFirst }.destPersonId)
        assertEquals(last.createdPersonIds.single(), sp.candidates.first { it.faceId == nearLast }.destPersonId)
        assertTrue(sp.candidates.any { it.faceId == nearNamed && it.destPersonId == named.createdPersonIds.single() })
        assertFalse(sp.candidates.any { it.destPersonId == gone.createdPersonIds.single() })
        assertEquals(1, fi.applySimilarSplit(sp, setOf(nearFirst), sp.prechecked))
        assertEquals(first.createdPersonIds.single(), db.faceDao().getFace(nearFirst)!!.personId)
    }

    @Test fun detachIsImmediateAndMatchesFullReplan() = runBlocking {
        val dong = person("동휘")
        anchors(dong)
        val selected = ArrayList<Long>()
        val rnd = kotlin.random.Random(34)
        for (k in 1..20) {
            val p = person(null)
            val e = FloatArray(128); e[k] = 1f
            repeat(5) { face(e, p) }
        }
        for (i in 0 until 300) {
            val e = FloatArray(128)
            e[1 + i % 20] = 1f
            e[127] = rnd.nextFloat() * 0.1f
            selected.add(face(FaceClustering.l2normalize(e), dong, year = if (i % 7 == 0) 2016 else 2024))
        }
        val ids = selected.toSet()
        var t = System.nanoTime()
        val initial = fi.planMultiSplit(dong, ids)!!
        val initialMs = (System.nanoTime() - t) / 1e6
        val detachIds = initial.groups.filter { it.faceIds.size > 2 }.take(5).map { it.faceIds.last() }
        assertEquals(5, detachIds.size)
        val done = LinkedHashSet<Long>()
        var preview = initial
        var deferred = initial
        val previews = ArrayList<Double>()
        val updates = ArrayList<Double>()
        for (id in detachIds) {
            done.add(id)
            t = System.nanoTime()
            preview = fi.detachPreview(preview, id)
            previews.add((System.nanoTime() - t) / 1e6)
            assertTrue(preview.groups.any { it.faceIds == listOf(id) && it.singleton })
            t = System.nanoTime()
            deferred = fi.detachMultiSplit(dong, ids, done.toSet())!!
            updates.add((System.nanoTime() - t) / 1e6)
            assertEquals(preview.groups.map { it.faceIds }, deferred.groups.map { it.faceIds })
            for (g in initial.groups) if (g.faceIds.none { it in done }) {
                assertTrue(deferred.groups.any { it === g })
            }
        }
        t = System.nanoTime()
        val full = fi.planMultiSplit(dong, ids, done)!!
        val fullMs = (System.nanoTime() - t) / 1e6
        assertEquals(full, deferred)
        val report = "PERF v1.0.34 detach 300 faces, 20 persons: initial plan %.2f ms; immediate preview avg %.3f ms max %.3f ms; deferred update avg %.2f ms max %.2f ms; full replan %.2f ms"
            .format(java.util.Locale.US, initialMs, previews.average(), previews.max(), updates.average(), updates.max(), fullMs)
        println(report)
        val out = tmp.newFile("detach-perf.txt")
        out.writeText(report)
        assertEquals(report, out.readText())
        assertTrue(report, previews.max() < 1000)
        assertTrue(report, updates.max() < 1000)
    }

    @Test fun reselectedFaceIsIncludedWithoutRetapping() = runBlocking {
        val dong = person("동휘")
        anchors(dong)
        val a = face(N, dong); val b = face(N, dong); val c = face(T, dong)
        val warned = face(D, dong)
        val plan = fi.planMultiSplit(dong, setOf(a, b, c, warned))!!
        val previous = setOf(a, b, warned)
        val uiAccess = com.photosearch.ui.V1034UiAccess
        assertEquals(previous, uiAccess.initial(plan, previous, emptySet(), emptySet()).first)
        val re = uiAccess.initial(plan, previous, emptySet(), setOf(a, warned))
        assertEquals(setOf(b, warned), re.first)
        assertFalse(warned in re.second)
        val included = setOf(a, b, c, warned) - re.first
        val r = fi.applyMultiSplit(dong, plan.groups.map { it.faceIds }, included, re.second.intersect(included))!!
        assertEquals(2, r.moved)
        assertNotEquals(dong, db.faceDao().getFace(a)!!.personId)
        assertEquals(dong, db.faceDao().getFace(warned)!!.personId)
        assertEquals(dong, db.faceDao().getFace(b)!!.personId)

        val ui = java.io.File("src/main/java/com/photosearch/ui/FaceSplitUi.kt").readText()
        assertTrue(ui.contains("multiReselected = multiReselected + f.id"))
        assertTrue(ui.contains("reselected = multiReselected"))
        assertTrue(ui.contains("next.initialExclusions(excluded, explicit, reselected)"))
    }

    @Test fun moveAndBackupFailuresHaveDifferentMessages() = runBlocking {
        val dong = person("동휘")
        val a = face(N, dong); val b = face(N, dong)
        val noAnchor = FaceIndex.MultiMoveFailureReport()
        assertNull(fi.applyMultiSplit(dong, listOf(listOf(a, b)), setOf(a, b), emptySet(), failure = noAnchor))
        assertEquals(FaceIndex.MultiMoveFailure.NO_ANCHORS, noAnchor.value)
        anchors(dong)

        val move = FaceIndex.MultiMoveFailureReport()
        assertNull(fi.applyMultiSplit(dong, listOf(listOf(a, b)), emptySet(), emptySet(), failure = move))
        assertEquals(FaceIndex.MultiMoveFailure.MOVE, move.value)
        val other = person("다른 사람")
        db.faceDao().setFacePerson(a, other)
        val stale = FaceIndex.MultiMoveFailureReport()
        assertNull(fi.applyMultiSplit(dong, listOf(listOf(a)), setOf(a), emptySet(), failure = stale))
        assertEquals(FaceIndex.MultiMoveFailure.MOVE, stale.value)

        val dbBackup = com.photosearch.utils.DbBackup
        val oldSpace = dbBackup.freeSpaceProvider
        val oldConsent = dbBackup.consentUiAvailable
        val backup = FaceIndex.MultiMoveFailureReport()
        try {
            dbBackup.freeSpaceProvider = { 0L }
            dbBackup.consentUiAvailable = false
            assertNull(fi.applyMultiSplit(dong, listOf(listOf(b)), setOf(b), emptySet(), failure = backup))
        } finally {
            dbBackup.freeSpaceProvider = oldSpace
            dbBackup.consentUiAvailable = oldConsent
        }
        assertEquals(FaceIndex.MultiMoveFailure.BACKUP, backup.value)
        assertEquals(dong, db.faceDao().getFace(b)!!.personId)
        assertNotEquals(move.value.message, backup.value.message)
        assertTrue(backup.value.message.contains("백업"))
        val ui = java.io.File("src/main/java/com/photosearch/ui/FaceSplitUi.kt").readText()
        assertTrue(ui.contains("failure = report.value"))
        assertTrue(ui.contains("Text(it.message"))
    }

    @Test fun onlyActiveUndoRecordsCountTowardTen() = runBlocking {
        val dong = person("동휘")
        anchors(dong)
        val ops = ArrayList<Long>()
        repeat(10) { ops.add(split(dong, face(N, dong)).opId) }
        assertEquals(10, fi.multiSplitUndoHistory(dong).size)
        for (i in 0 until 2) assertEquals(1, fi.undoMultiSplit(dong, fi.multiSplitUndoHistory(dong).first().opId))
        val n1 = split(dong, face(T, dong)).opId
        val n2 = split(dong, face(T, dong)).opId
        val expected = listOf(n2, n1) + ops.take(8).reversed()
        assertEquals(expected, fi.multiSplitUndoHistory(dong).map { it.opId })
        assertEquals(10, count("SELECT COUNT(*) FROM multi_split_ops WHERE sourceId = $dong"))
        val n3 = split(dong, face(T, dong)).opId
        val h = fi.multiSplitUndoHistory(dong).map { it.opId }
        assertEquals(10, h.size)
        assertEquals(n3, h.first())
        assertFalse(ops.first() in h)
    }
}
