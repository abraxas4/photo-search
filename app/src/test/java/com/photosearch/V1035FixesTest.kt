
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
class V1035FixesTest {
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
        val u = uri ?: "v35-${seq++}"
        if (db.photoDao().getPhotoByUri(u) == null) {
            val t = year?.let { Calendar.getInstance().apply { set(it, 5, 1) }.timeInMillis }
            db.photoDao().insertPhoto(PhotoEntity(contentUri = u, dateModified = t ?: 1L, size = 1, ocrText = "", phoneNumbers = "[]", tags = "[]", isBusinessCard = false, indexedAt = 1, dateTaken = t))
        }
        return db.faceDao().insertFace(FaceEntity(photoUri = u, boxLeft = .1f, boxTop = .1f, boxRight = .4f, boxBottom = .4f, embedding = FaceClustering.toBytes(e), personId = p, createdAt = 1, confirmed = confirmed, aligned = aligned))
    }

    private suspend fun anchors(p: Long, n: Int = 3, year: Int? = 2024) {
        repeat(n) { face(D, p, 1, year) }
    }

    private suspend fun split(src: Long, vararg ids: Long): FaceIndex.MultiSplitResult {
        val s = ids.toSet()
        val p = fi.planMultiSplit(src, s)!!
        return fi.applyMultiSplit(src, p.groups.map { it.faceIds }, s, emptySet())!!
    }

    @Test fun reselectedWarnedFacesStayExcludedUntilExplicitConfirmation() = runBlocking {
        val dong = person("동휘")
        anchors(dong)
        val manual = face(N, dong)
        val other = face(N, dong)
        val similar = face(mix(D, T, 0.7f, 0.7f), dong)
        val confirmed = face(v(0f, 0f, 0f, 1f), dong, confirmed = 1)
        val all = setOf(manual, other, similar, confirmed)
        val plan = fi.planMultiSplit(dong, all)!!
        assertEquals(setOf(similar, confirmed), plan.defaultExcluded)
        val access = com.photosearch.ui.V1035UiAccess
        val reasons = access.reasons(plan, setOf(manual, similar, confirmed), "동휘")
        assertEquals("확인 화면에서 직접 뺌", reasons[manual])
        assertTrue(reasons[similar]!!.contains("동휘와 닮음"))
        assertTrue(reasons[confirmed]!!.contains("이전에 동휘로 확인한 얼굴"))

        val re = access.initial(plan, setOf(manual, similar, confirmed), emptySet(), setOf(manual, similar, confirmed))
        assertEquals(setOf(similar, confirmed), re.first)
        assertTrue(re.second.isEmpty())

        // Even if the caller includes a warned face, the backend keeps it unless it was explicitly included.
        val first = fi.applyMultiSplit(dong, plan.groups.map { it.faceIds }, all - re.first + similar + confirmed, re.second)!!
        assertEquals(2, first.moved)
        assertEquals(dong, db.faceDao().getFace(similar)!!.personId)
        assertEquals(dong, db.faceDao().getFace(confirmed)!!.personId)
        assertTrue(db.faceDao().getRejectsForPerson(dong).none { it.faceId == similar || it.faceId == confirmed })

        val again = fi.planMultiSplit(dong, setOf(similar, confirmed))!!
        val kept = access.initial(again, setOf(similar, confirmed), emptySet(), setOf(similar, confirmed))
        assertEquals(setOf(similar, confirmed), kept.first)
        val second = fi.applyMultiSplit(dong, again.groups.map { it.faceIds }, setOf(similar), setOf(similar))!!
        assertEquals(1, second.moved)
        assertNotEquals(dong, db.faceDao().getFace(similar)!!.personId)
        assertEquals(dong, db.faceDao().getFace(confirmed)!!.personId)

        val ui = java.io.File("src/main/java/com/photosearch/ui/FaceSplitUi.kt").readText()
        assertTrue(ui.contains(""""선택 해제: """"))
        assertTrue(ui.contains("OutlinedButton(onClick = onInclude"))
        assertTrue(ui.contains("""{ Text("포함") }"""))
        assertTrue(ui.contains("FACE_MULTI_SPLIT_WARNED_KEPT_EXCLUDED"))
        assertTrue(ui.contains("FACE_MULTI_SPLIT_WARNED_INCLUDED"))
        assertTrue(ui.contains("onBackDetails = { reasons, warned ->"))
    }

    @Test fun namedSplitChildWithoutAnchorsStillComparedByItsFaces() = runBlocking {
        val dong = person("동휘")
        anchors(dong)
        val n1 = face(N, dong); val n2 = face(N, dong)
        val named = split(dong, n1, n2)
        val namedId = named.createdPersonIds.single()
        db.faceDao().setPersonName(namedId, "민수")

        val anchoredVec = v(0f, 0f, 0f, 1f)
        val anchored = split(dong, face(anchoredVec, dong), face(anchoredVec, dong))
        val anchoredId = anchored.createdPersonIds.single()
        db.faceDao().setPersonName(anchoredId, "지수")
        face(anchoredVec, anchoredId, confirmed = 1)

        val last = split(dong, face(T, dong), face(T, dong))
        val nearNamed = face(N, dong)
        val nearAnchored = face(anchoredVec, dong)
        com.photosearch.utils.AppLogger.initialize(ctx)
        val sp = fi.planSimilarSplit(dong, last.opId)!!
        assertEquals(namedId, sp.candidates.first { it.faceId == nearNamed }.destPersonId)
        assertEquals("민수", sp.destinationNames[namedId])
        assertFalse(sp.candidates.any { it.faceId == nearAnchored && it.destPersonId != anchoredId })
        val logs = com.photosearch.utils.AppLogger.getLogContent()
        assertTrue(logs.contains("earlier named without saved anchors=1"))
        assertEquals(1, fi.applySimilarSplit(sp, setOf(nearNamed), sp.prechecked))
        assertEquals(namedId, db.faceDao().getFace(nearNamed)!!.personId)
        assertEquals(0, db.faceDao().getFace(nearNamed)!!.confirmed)
    }

    @Test fun skippedUndoIsLoggedOncePerRecord() = runBlocking {
        val dong = person("동휘")
        anchors(dong)
        val first = split(dong, face(N, dong), face(N, dong))
        val c = face(T, dong); val d = face(T, dong)
        val second = split(dong, c, d)
        val elsewhere = person("다른 사람")
        db.faceDao().setFacePerson(c, elsewhere)
        db.faceDao().setFacePerson(d, elsewhere)
        val log = java.io.File(ctx.filesDir, "logs/app_log.txt")
        log.writeText("")
        com.photosearch.utils.AppLogger.initialize(ctx)
        fun lines(id: Long) = com.photosearch.utils.AppLogger.getLogContent().lines().count {
            it.contains("FACE_MULTI_SPLIT_UNDO_SKIPPED: person $dong op $id:")
        }
        repeat(3) { assertTrue(fi.multiSplitUndoHistory(dong).first().nothingToUndo) }
        assertEquals(1, lines(second.opId))
        assertEquals(2, fi.undoMultiSplit(dong, first.opId))
        repeat(2) { fi.multiSplitUndoHistory(dong) }
        assertEquals(2, lines(second.opId))
        assertEquals(1, com.photosearch.utils.AppLogger.getLogContent().lines().count {
            it.contains("op " + second.opId + ": marked skipped (2)")
        })

        // A different record gets its own single log, even when undo itself detects it first.
        val third = split(dong, face(N, dong), face(N, dong))
        val e = face(T, dong)
        val fourth = split(dong, e)
        db.faceDao().setFacePerson(e, elsewhere)
        assertEquals(2, fi.undoMultiSplit(dong, third.opId))
        fi.multiSplitUndoHistory(dong)
        assertEquals(2, lines(fourth.opId))
        assertEquals(2, lines(second.opId))
    }
}
