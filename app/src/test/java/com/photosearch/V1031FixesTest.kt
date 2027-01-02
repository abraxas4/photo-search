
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
class V1031FixesTest {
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





    @Test fun unmappedUndoLogsOneSummaryWithoutPhotoUris() = runBlocking {
        val dao = db.faceDao()
        val dong = person("동휘")
        val a = face(D, dong)
        val b = face(D, dong)
        val c = face(D, dong)
        val d = face(D, dong)
        val uriA = dao.getFace(a)!!.photoUri
        val uriB = dao.getFace(b)!!.photoUri
        fi.saveAnchorBatch(dong, setOf(a, c))
        fi.saveAnchorBatch(dong, setOf(b, d))
        dao.deleteFaces(listOf(a, b))
        fi.releaseAnchor(d)

        log.writeText("")
        val h = fi.anchorSaveHistory(dong)
        assertEquals(1, h.size)
        var logs = log.readText().lines().filter { it.contains("FACE_ANCHOR_UNDO_UNMAPPED") }
        assertEquals(logs.toString(), 1, logs.size)
        val line = logs.single()
        assertFalse(line, line.contains(uriA))
        assertFalse(line, line.contains(uriB))
        assertTrue(line, line.contains("3 undo entries"))
        assertTrue(line, line.contains("face_missing=2 faceIds=[" + b + ", " + a + "]"))
        assertTrue(line, line.contains("later_change=1 faceIds=[" + d + "]"))

        log.writeText("")
        assertEquals(1, fi.undoAnchorBatch(dong, h.single().id))
        logs = log.readText().lines().filter { it.contains("FACE_ANCHOR_UNDO_UNMAPPED") }
        assertEquals(logs.toString(), 1, logs.size)
        assertFalse(logs.single(), logs.single().contains(uriA))
        assertTrue(logs.single(), logs.single().contains("face_missing=1 faceIds=[" + a + "]"))

        val fiSrc = src("faces/FaceIndex.kt")
        val resolver = fiSrc.substring(fiSrc.indexOf("private suspend fun resolveUndo"), fiSrc.indexOf("private suspend fun undoableFaces"))
        assertFalse(resolver.contains("photoUri +"))
        assertFalse(resolver.contains("+ s.photoUri"))
    }

    @Test fun yearSaveFailureKeepsConfirmationExclusionsForRetry() = runBlocking {
        val dong = person("동휘")
        val keep = face(D, dong)
        val excluded = face(N, dong)
        var picked = setOf(keep, excluded)
        var selection = com.photosearch.ui.AnchorSelection().recheck(picked, null, fi.checkAnchorCandidates(dong, picked))
        if (excluded !in selection.excluded) selection = selection.toggle(excluded)
        val finalIds = picked - selection.excluded

        // Trigger a failure inside the save transaction.
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_anchor_save BEFORE UPDATE OF confirmed ON faces WHEN NEW.id = $keep BEGIN SELECT RAISE(ABORT, 'test save failure'); END")
        var failed = false
        try {
            fi.saveAnchorBatch(dong, finalIds)
        } catch (e: Exception) {
            failed = true
        }
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_anchor_save")
        assertTrue(failed)
        assertEquals(0, db.faceDao().getFace(keep)!!.confirmed)

        val ui = src("ui/FaceSplitUi.kt")
        val year = ui.substring(ui.indexOf("fun AnchorByYearScreen"))
        val confirm = year.substring(year.indexOf("onConfirm = { finalIds ->"), year.indexOf("val result = vm.saveAnchorBatchWithResult"))
        assertTrue(confirm.contains("picked = restoreSelectionAfterConfirmation(picked, dropped, \"year-anchor-save-confirm\")"))
        picked = com.photosearch.ui.restoreSelectionAfterConfirmation(picked, picked - finalIds, "year-anchor-save-confirm")
        assertEquals(setOf(keep), picked)

        assertEquals(1, fi.saveAnchorBatch(dong, picked))
        assertEquals(1, db.faceDao().getFace(keep)!!.confirmed)
        assertEquals(0, db.faceDao().getFace(excluded)!!.confirmed)
    }

    @Test fun addingFacesToExistingPersonStillOffersRemainingFaceSearch() = runBlocking {
        val dong = person("동휘")
        face(D, dong)
        val other = face(N, dong)
        val existing = person(null)
        face(N, existing, 1)
        val r = fi.splitFacesToNewPerson(dong, setOf(other), intoPersonId = existing, allowedConfirmed = emptySet())!!
        assertEquals(existing, r.newPersonId)

        val p = src("ui/PeopleScreen.kt")
        val move = p.substring(p.indexOf("onProtectedMove = {"), p.indexOf("onNewPerson = {"))
        assertTrue(move, move.lines().any { it.trim() == "createdPerson = r.newPersonId" })
        assertFalse(move.contains("if (into == null) createdPerson"))
        assertTrue(p.contains("남은 이 아이의 얼굴을 찾아볼까요?"))
    }

    @Test fun selectionScreenAnchorSaveFailureShowsError() = runBlocking {
        val dong = person("동휘")
        val a = face(D, dong)
        val vm = com.photosearch.ui.PeopleViewModel(ctx.applicationContext as android.app.Application)

        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_anchor_save BEFORE UPDATE OF confirmed ON faces WHEN NEW.id = $a BEGIN SELECT RAISE(ABORT, 'test save failure'); END")
        val failed = vm.saveAnchorBatchWithResult(dong, setOf(a))
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_anchor_save")
        assertFalse(failed.success)
        assertTrue(failed.message(), failed.message().contains("기준 얼굴을 저장하지 못했어요"))
        assertTrue(failed.message(), failed.message().contains("test save failure"))
        assertFalse(failed.message().contains("0개를 기준 얼굴로 저장했어요"))

        val zero = vm.saveAnchorBatchWithResult(dong, emptySet())
        assertFalse(zero.success)
        assertTrue(zero.message().contains("기준 얼굴을 저장하지 못했어요"))

        val ok = vm.saveAnchorBatchWithResult(dong, setOf(a))
        assertTrue(ok.success)
        assertEquals("1개 얼굴을 기준 얼굴로 저장했어요.", ok.message())

        val p = src("ui/PeopleScreen.kt")
        val save = p.substring(p.indexOf("onSaveAnchors = {"), p.indexOf("onAddToExisting = {"))
        assertTrue(save, save.contains("vm.saveAnchorBatchWithResult(person.id, ids)"))
        assertTrue(save.contains("notify(result.message())"))
        assertTrue(save.contains("FACE_ANCHOR_SELECTION_SAVE_FAILED"))
        assertFalse(save.contains("개를 기준 얼굴로 저장했어요"))
    }
}
