
package com.photosearch

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.photosearch.data.*
import com.photosearch.faces.FaceClustering
import com.photosearch.faces.FaceIndex
import com.photosearch.utils.AppLogger
import com.photosearch.utils.DbBackup
import com.photosearch.utils.Limits
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V1030FixesTest {
    private lateinit var ctx: Context
    private lateinit var db: PhotoDatabase
    private lateinit var fi: FaceIndex
    private var seq = 0
    private var previousLog: File? = null
    private lateinit var log: File

    private val defaultSpace: (File) -> Long = { it.usableSpace }

    @Before fun setUp() {
        PhotoDatabase.closeInstance()
        val f = FaceIndex::class.java.getDeclaredField("instance"); f.isAccessible = true; f.set(null, null)
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getDatabasePath("photo_search.db").delete()
        ctx.getSharedPreferences("indexing", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("anchor_undo", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("db_backup_policy", Context.MODE_PRIVATE).edit().clear().commit()
        dir().deleteRecursively()
        DbBackup.freeSpaceProvider = defaultSpace
        DbBackup.consentUiAvailable = false
        DbBackup.consentRequest.value = null
        db = PhotoDatabase.getInstance(ctx)
        fi = FaceIndex.get(ctx)
        log = File(ctx.cacheDir, "v1027-log.txt"); log.writeText("")
        val lf = AppLogger::class.java.getDeclaredField("logFile"); lf.isAccessible = true
        previousLog = lf.get(null) as File?
        lf.set(null, log)
    }

    @After fun tearDown() {
        DbBackup.freeSpaceProvider = defaultSpace
        DbBackup.consentUiAvailable = false
        DbBackup.consentRequest.value = null
        val lf = AppLogger::class.java.getDeclaredField("logFile"); lf.isAccessible = true
        lf.set(null, previousLog)
    }

    private fun dir() = File(ctx.filesDir, DbBackup.BACKUP_DIR)
    private fun src(p: String) = File("src/main/java/com/photosearch/$p").readText()
    private fun v(x: Float, y: Float = 0f, z: Float = 0f, w: Float = 0f): FloatArray {
        val a = FloatArray(128); a[0] = x; a[1] = y; a[2] = z; a[3] = w
        return FaceClustering.l2normalize(a)
    }
    private val D = v(1f)
    private val N = v(0f, 1f)
    private val T = v(0f, 0f, 1f)

    private suspend fun person(name: String?) = db.faceDao().insertPerson(PersonEntity(name = name, createdAt = 1))
    private suspend fun face(e: FloatArray, p: Long, confirmed: Int = 0): Long {
        val uri = "v1027-${seq++}"
        db.photoDao().insertPhoto(PhotoEntity(contentUri = uri, dateModified = 1L, size = 1, ocrText = "", phoneNumbers = "[]", tags = "[]", isBusinessCard = false, indexedAt = 1))
        return db.faceDao().insertFace(FaceEntity(photoUri = uri, boxLeft = .1f, boxTop = .1f, boxRight = .4f, boxBottom = .4f, embedding = FaceClustering.toBytes(e), personId = p, createdAt = 1, confirmed = confirmed, aligned = 1))
    }
    private suspend fun removeOne(p: Long) {
        val id = face(T, p)
        fi.applyRemove(fi.planRemove(id)!!)
    }




    @Test fun anchorSaveBackDeselectsExcludedFaces() = runBlocking {
        val dong = person("동휘")
        val a = face(D, dong)
        val b = face(D, dong)
        val other = person("다른 아이"); face(N, other, 1)
        val warned = face(N, dong)
        var selected = setOf(a, b, warned)
        val first = fi.checkAnchorCandidates(dong, selected)
        var state = com.photosearch.ui.AnchorSelection().recheck(selected, null, first)
        state = state.toggle(a)
        assertEquals(setOf(a, warned), state.excluded)

        selected = com.photosearch.ui.restoreSelectionAfterConfirmation(selected, state.excluded, "anchor-save")
        assertEquals(setOf(b), selected)

        // Reopening with the restored selection does not include previously excluded faces.
        val reopened = com.photosearch.ui.AnchorSelection().recheck(selected, null, fi.checkAnchorCandidates(dong, selected))
        val save = selected - reopened.excluded
        fi.saveAnchorBatch(dong, save)
        assertEquals(1, db.faceDao().getFace(b)!!.confirmed)
        assertEquals(0, db.faceDao().getFace(a)!!.confirmed)
        assertEquals(0, db.faceDao().getFace(warned)!!.confirmed)

        val ui = src("ui/FaceSplitUi.kt")
        assertTrue(ui.contains("onBack = { excluded -> backToSelection(excluded, \"anchor-save\"); confirmAnchors = null }"))
        assertTrue(ui.contains("selected = restoreSelectionAfterConfirmation(selected, excluded, flow)"))
        assertTrue(ui.contains("val goBack = { if (canGoBack) onBack(selection.excluded) }"))
        assertTrue(ui.contains("picked = restoreSelectionAfterConfirmation(picked, excluded, \"year-anchor-save\")"))
    }

    @Test fun moveBackDeselectsExcludedFacesAndProtectsDongAnchor() = runBlocking {
        val dao = db.faceDao()
        val dong = person("동휘")
        // The selection screen opened before this face became a 동휘 anchor.
        val dongFace = face(D, dong)
        val otherChild = face(N, dong)
        val third = face(T, dong)
        val snapshot = fi.facesForSelection(dong)
        val ids = listOf(dongFace, otherChild, third)
        val chosen = snapshot.filter { it.id in ids }
        assertTrue(chosen.all { it.confirmed == 0 })
        fi.saveAnchorBatch(dong, setOf(dongFace))

        var state = com.photosearch.ui.SplitSelection().refresh(dong, chosen, fi.facesForSelection(dong))
        assertEquals(setOf(dongFace), state.anchors)
        assertEquals(setOf(otherChild, third), state.finalIds(ids))
        state = state.toggle(third)
        var selected = com.photosearch.ui.restoreSelectionAfterConfirmation(ids.toSet(), state.excluded(chosen), "move-new")
        assertEquals(setOf(otherChild), selected)

        // Reopen and move only what remains selected.
        val reopenedFaces = fi.facesForSelection(dong).filter { it.id in selected }
        val reopened = com.photosearch.ui.SplitSelection().refresh(dong, reopenedFaces, fi.facesForSelection(dong))
        val moved = fi.splitFacesToNewPerson(dong, reopened.finalIds(selected), allowedConfirmed = reopened.includedAnchors)!!
        assertEquals(1, moved.moved)
        assertEquals(dong, dao.getFace(dongFace)!!.personId)
        assertEquals(1, dao.getFace(dongFace)!!.confirmed)
        assertEquals(dong, dao.getFace(third)!!.personId)
        assertEquals(listOf(otherChild), dao.getRejectsForPerson(dong).map { it.faceId })

        // Even if a confirmed 동휘 face reaches the move without explicit inclusion, the backend protects it.
        val existing = moved.newPersonId
        assertNull(fi.splitFacesToNewPerson(dong, setOf(dongFace), intoPersonId = existing, allowedConfirmed = emptySet()))
        assertEquals(dong, dao.getFace(dongFace)!!.personId)
        assertEquals(listOf(otherChild), dao.getRejectsForPerson(dong).map { it.faceId })
        assertTrue(log.readText().contains("FACE_SPLIT_ANCHOR_PROTECTED"))

        // Explicitly reselecting and including the anchor allows moving it.
        selected = setOf(dongFace)
        val againFaces = fi.facesForSelection(dong).filter { it.id in selected }
        var again = com.photosearch.ui.SplitSelection().refresh(dong, againFaces, fi.facesForSelection(dong))
        assertTrue(again.finalIds(selected).isEmpty())
        again = again.toggle(dongFace)
        val explicit = fi.splitFacesToNewPerson(dong, again.finalIds(selected), intoPersonId = existing, allowedConfirmed = again.includedAnchors)!!
        assertEquals(1, explicit.moved)
        assertEquals(existing, dao.getFace(dongFace)!!.personId)

        val ui = src("ui/FaceSplitUi.kt")
        assertTrue(ui.contains("backToSelection(excluded, if (into == null) \"move-new\" else \"move-existing\")"))
        assertTrue(ui.contains("sourcePersonId = person.id"))
        assertTrue(src("ui/PeopleScreen.kt").contains("vm.splitFacesProtected(person.id, ids, into, allowedConfirmed)"))
    }

    @Test fun moveConfirmationReflectsAnchorChangesWhileOpen() = runBlocking {
        val dong = person("동휘")
        val a = face(D, dong)
        val b = face(N, dong)
        val chosen = fi.facesForSelection(dong)
        val first = com.photosearch.ui.SplitSelection().refresh(dong, chosen, chosen)
        assertEquals(setOf(a, b), first.finalIds(listOf(a, b)))
        fi.saveAnchorBatch(dong, setOf(a))
        val next = first.refresh(dong, chosen, fi.facesForSelection(dong))
        assertEquals(setOf(a), next.anchors)
        assertEquals(setOf(b), next.finalIds(listOf(a, b)))
        assertNotNull(next.notice)

        // Releasing the anchor later does not silently re-include it.
        fi.releaseAnchor(a)
        val released = next.refresh(dong, chosen, fi.facesForSelection(dong))
        assertEquals(setOf(b), released.finalIds(listOf(a, b)))
    }

    @Test fun reanalysisKeepsAnchorUndoHistory() = runBlocking {
        val dao = db.faceDao()
        val dong = person("동휘")
        val legacy = face(D, dong, 1)
        dao.insertAssignment(FaceAssignmentEntity(faceId = legacy, personId = dong, source = "legacy_confirmed", path = "MIGRATED", createdAt = 1))
        val a = face(D, dong)
        fi.saveAnchorBatch(dong, setOf(legacy, a))
        for (id in listOf(legacy, a)) {
            val uri = dao.getFace(id)!!.photoUri
            fi.assignFaces(uri, listOf(com.photosearch.faces.DetectedFace(.11f, .1f, .41f, .4f, D, true)))
            assertEquals("CONFIRMED_KEPT", dao.getLatestAssignmentForFace(id)!!.path)
        }
        assertEquals(setOf(legacy, a), fi.anchorSaveHistory(dong).single().faceIds.toSet())

        // A second reanalysis still keeps the history.
        val uriA = dao.getFace(a)!!.photoUri
        fi.assignFaces(uriA, listOf(com.photosearch.faces.DetectedFace(.11f, .1f, .41f, .4f, D, true)))
        assertEquals(2, fi.undoLastAnchorBatch(dong))
        assertEquals(0, dao.getFace(a)!!.confirmed)
        assertEquals(1, dao.getFace(legacy)!!.confirmed)
        assertTrue(legacy in dao.getLegacyConfirmedFaceIds())
        assertEquals("legacy_confirmed", dao.getLatestAssignmentForFace(legacy)!!.source)
    }

    @Test fun reanalysisDoesNotHideLaterUserChangesAndLogsUnmappedUndo() = runBlocking {
        val dao = db.faceDao()
        val dong = person("동휘")
        val a = face(D, dong)
        val b = face(D, dong)
        val c = face(D, dong)
        fi.saveAnchorBatch(dong, setOf(a, b, c))
        fi.releaseAnchor(a)
        fi.assignFaces(dao.getFace(a)!!.photoUri, listOf(com.photosearch.faces.DetectedFace(.1f, .1f, .4f, .4f, D, true)))
        dao.deleteFaces(listOf(b))

        val h = fi.anchorSaveHistory(dong).single()
        assertEquals(listOf(c), h.faceIds)
        val logs = log.readText().lines().filter { it.contains("FACE_ANCHOR_UNDO_UNMAPPED") }
        assertEquals(1, logs.size)
        assertTrue(logs.single(), logs.single().contains("later_change=1 faceIds=[" + a + "]"))
        assertTrue(logs.single(), logs.single().contains("face_missing=1 faceIds=[" + b + "]"))
        fi.anchorSaveHistory(dong)
        assertEquals(1, log.readText().lines().count { it.contains("FACE_ANCHOR_UNDO_UNMAPPED") })

        assertEquals(1, fi.undoAnchorBatch(dong, h.id))
        assertEquals(0, dao.getFace(a)!!.confirmed)
        assertEquals(0, dao.getFace(c)!!.confirmed)
    }

    @Test fun overlappingUndoSurvivesReanalysis() = runBlocking {
        val dao = db.faceDao()
        val dong = person("동휘")
        val a = face(D, dong)
        fi.saveAnchorBatch(dong, setOf(a))
        val uri = dao.getFace(a)!!.photoUri
        val det = listOf(com.photosearch.faces.DetectedFace(.1f, .1f, .4f, .4f, D, true))
        fi.assignFaces(uri, det)
        fi.saveAnchorBatch(dong, setOf(a))
        fi.assignFaces(uri, det)
        assertEquals(1, fi.undoLastAnchorBatch(dong))
        assertEquals(1, dao.getFace(a)!!.confirmed)
        assertEquals(listOf(a), fi.anchorSaveHistory(dong).single().faceIds)
        assertEquals(1, fi.undoLastAnchorBatch(dong))
        assertEquals(0, dao.getFace(a)!!.confirmed)
    }

    @Test fun comparisonErrorsAndYearSaveResultsAreExplicit() {
        val ui = src("ui/FaceSplitUi.kt")
        val anchor = ui.substring(ui.indexOf("fun AnchorConfirmScreen"), ui.indexOf("fun AnchorByYearScreen"))
        assertTrue(anchor.contains("FACE_ANCHOR_CHECK_FAILED"))
        assertTrue(anchor.contains("얼굴을 비교하지 못했어요."))
        assertTrue(anchor.contains("다시 비교"))
        assertTrue(anchor.contains("!checking && !checkError"))
        assertFalse(anchor.contains("FaceIndex.AnchorCheck(it.id, Float.NaN"))

        val year = ui.substring(ui.indexOf("fun AnchorByYearScreen"))
        assertTrue(year.contains("saveResult = result"))
        assertTrue(year.contains("FACE_ANCHOR_BY_YEAR_SAVE_FAILED"))
        val ok = com.photosearch.ui.YearSaveResult(3, 3)
        assertTrue(ok.success)
        assertEquals("3개 얼굴을 기준 얼굴로 저장했어요.", ok.message())
        val partial = com.photosearch.ui.YearSaveResult(2, 3)
        assertTrue(partial.message().contains("2개"))
        assertTrue(partial.message().contains("1개"))
        val failed = com.photosearch.ui.YearSaveResult(0, 3, "disk full")
        assertFalse(failed.success)
        assertTrue(failed.message().contains("disk full"))
        assertFalse(com.photosearch.ui.YearSaveResult(0, 3).success)
        assertEquals(10, Limits.FACE_ANCHOR_UNDO_HISTORY)
        val historyComment = src("utils/Limits.kt").substringBefore("const val FACE_ANCHOR_UNDO_HISTORY").substringAfterLast("/**")
        assertTrue(historyComment, historyComment.contains("APPROVED by user on 2027-01-02 20:37 KST"))
        assertFalse(historyComment, historyComment.contains("NEEDS APPROVAL"))
        assertTrue(src("utils/Limits.kt").lines().filter { it.contains("NEEDS APPROVAL") }.all { it.contains("v1.0.32") })
    }
}
