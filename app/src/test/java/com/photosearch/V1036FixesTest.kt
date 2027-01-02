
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
class V1036FixesTest {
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
        val u = uri ?: "v36-${seq++}"
        if (db.photoDao().getPhotoByUri(u) == null) {
            val t = year?.let { Calendar.getInstance().apply { set(it, 5, 1) }.timeInMillis }
            db.photoDao().insertPhoto(PhotoEntity(contentUri = u, dateModified = t ?: 1L, size = 1, ocrText = "", phoneNumbers = "[]", tags = "[]", isBusinessCard = false, indexedAt = 1, dateTaken = t))
        }
        return db.faceDao().insertFace(FaceEntity(photoUri = u, boxLeft = .1f, boxTop = .1f, boxRight = .4f, boxBottom = .4f, embedding = FaceClustering.toBytes(e), personId = p, createdAt = 1, confirmed = confirmed, aligned = aligned))
    }

    private suspend fun anchors(p: Long, n: Int = 3, year: Int? = 2024) {
        repeat(n) { face(D, p, 1, year) }
    }

    @Test fun addToExistingChildUsesSafeFlowBackupAndUndo() = runBlocking {
        val dong = person("동휘")
        anchors(dong)
        val target = person(null)
        val original = face(N, target)
        val a = face(N, dong)
        val b = face(T, dong)
        val similar = face(D, dong)
        val confirmed = face(v(0f, 0f, 0f, 1f), dong, confirmed = 1)
        val all = setOf(a, b, similar, confirmed)
        val plan = fi.planMultiSplit(dong, all)!!
        assertEquals(all, (plan.groups.flatMap { it.faceIds } + plan.unsorted).toSet())
        assertEquals(setOf(similar, confirmed), plan.defaultExcluded)
        com.photosearch.utils.AppLogger.initialize(ctx)

        val groups = plan.groups.map { it.faceIds } + listOf(plan.unsorted)
        val r = fi.applyMultiSplit(dong, groups, all, emptySet(), existingTargetId = target)!!
        assertEquals(2, r.moved)
        for (id in listOf(a, b, original)) assertEquals(target, db.faceDao().getFace(id)!!.personId)
        assertEquals(dong, db.faceDao().getFace(similar)!!.personId)
        assertEquals(dong, db.faceDao().getFace(confirmed)!!.personId)
        assertEquals(0, db.faceDao().getFace(a)!!.confirmed)
        assertEquals(0, db.faceDao().getFace(b)!!.confirmed)
        val backups = java.io.File(ctx.filesDir, com.photosearch.utils.DbBackup.BACKUP_DIR).listFiles() ?: emptyArray()
        assertTrue(backups.any { it.isFile && it.length() > 0 })
        assertTrue(com.photosearch.utils.AppLogger.getLogContent().contains("FACE_EDIT_BACKUP: backup step before face_add_existing"))

        val h = fi.multiSplitUndoHistory(dong)
        assertEquals(r.opId, h.single().opId)
        assertEquals("add_existing", h.single().kind)
        assertEquals(2, fi.undoMultiSplit(dong, r.opId))
        assertEquals(dong, db.faceDao().getFace(a)!!.personId)
        assertEquals(dong, db.faceDao().getFace(b)!!.personId)
        assertEquals(target, db.faceDao().getFace(original)!!.personId)
        assertNotNull(db.faceDao().getPerson(target))
        assertTrue(db.faceDao().getRejectsForPerson(dong).none { it.faceId in all })

        val again = fi.planMultiSplit(dong, setOf(similar, confirmed))!!
        val explicit = fi.applyMultiSplit(dong, again.groups.map { it.faceIds }, setOf(similar, confirmed), setOf(similar, confirmed), existingTargetId = target)!!
        assertEquals(2, explicit.moved)
        assertEquals(0, db.faceDao().getFace(confirmed)!!.confirmed)
        assertEquals(2, fi.undoMultiSplit(dong, explicit.opId))
        assertEquals(1, db.faceDao().getFace(confirmed)!!.confirmed)
        assertEquals(dong, db.faceDao().getFace(similar)!!.personId)
        assertTrue(db.faceDao().getRejectsForPerson(dong).none { it.faceId == similar || it.faceId == confirmed })
    }

    @Test fun addToExistingChildhoodGroupNotLearnedAndFailuresMoveNothing() = runBlocking {
        val dong = person("동휘")
        anchors(dong)
        val target = person(null)
        val child = face(N, dong, year = 2016)
        val undated = face(T, dong, year = null)
        val normal = face(v(0f, 0f, 0f, 1f), dong)
        val ids = setOf(child, undated, normal)
        val plan = fi.planMultiSplit(dong, ids)!!
        val groups = plan.groups.map { it.faceIds }

        val backup = com.photosearch.utils.DbBackup
        val oldSpace = backup.freeSpaceProvider
        val oldConsent = backup.consentUiAvailable
        val failed = FaceIndex.MultiMoveFailureReport()
        try {
            backup.freeSpaceProvider = { 0L }
            backup.consentUiAvailable = false
            assertNull(fi.applyMultiSplit(dong, groups, ids, emptySet(), failure = failed, existingTargetId = target))
        } finally {
            backup.freeSpaceProvider = oldSpace
            backup.consentUiAvailable = oldConsent
        }
        assertEquals(FaceIndex.MultiMoveFailure.BACKUP, failed.value)
        for (id in ids) assertEquals(dong, db.faceDao().getFace(id)!!.personId)

        val invalid = FaceIndex.MultiMoveFailureReport()
        assertNull(fi.applyMultiSplit(dong, groups, ids, emptySet(), failure = invalid, existingTargetId = dong))
        assertEquals(FaceIndex.MultiMoveFailure.TARGET_CHANGED, invalid.value)
        assertNull(fi.applyMultiSplit(dong, groups, ids, emptySet(), failure = invalid, existingTargetId = 999999L))

        val r = fi.applyMultiSplit(dong, groups, ids, emptySet(), existingTargetId = target)!!
        assertEquals(3, r.moved)
        val rejects = db.faceDao().getRejectsForPerson(dong).map { it.faceId }.toSet()
        assertFalse(child in rejects)
        assertFalse(undated in rejects)
        assertTrue(normal in rejects)
        assertEquals(3, fi.undoMultiSplit(dong, r.opId))
        assertNotNull(db.faceDao().getPerson(target))
        assertTrue(db.faceDao().getRejectsForPerson(dong).none { it.faceId in ids })
    }

    @Test fun existingChildPickerOpensSafeConfirmationAndCancelledPlanningKeepsReasons() {
        val ui = java.io.File("src/main/java/com/photosearch/ui/FaceSplitUi.kt").readText()
        val select = ui.substring(ui.indexOf("fun FaceSelectScreen("), ui.indexOf("fun FaceZoomDialog("))
        val existing = select.substring(select.indexOf("confirm?.let { (ids, into) ->"))
        assertTrue(existing.contains("MultiSplitConfirmScreen("))
        assertTrue(existing.contains("targetPersonId = target.id"))
        assertFalse(existing.lines().any { it.trim().startsWith("SplitConfirmScreen(") })
        assertFalse(select.contains("onBack = { excluded -> backToSelection(excluded, if (into == null)"))
        assertTrue(ui.contains("youngConfirmed, report, targetPersonId)"))
        val leave = ui.substring(ui.indexOf("fun leaveConfirmation"), ui.indexOf("val ex = excluded ?: emptySet()"))
        assertFalse(leave.contains("onBackDetails(emptyMap(), emptySet())"))
        val people = java.io.File("src/main/java/com/photosearch/ui/PeopleScreen.kt").readText()
        assertTrue(people.contains("onAddExistingApplied ="))
        assertTrue(people.contains("\"이전에 빼낸 다른 아이에게 추가\"".replace("이전에 빼낸 다른 아이에게 추가", "이전 아이에게 추가")))
    }

    @Test fun exclusionLogSummaryGroupsReasons() = runBlocking {
        val dong = person("동휘")
        anchors(dong)
        val a = face(N, dong)
        val similar = face(D, dong)
        val confirmed = face(T, dong, confirmed = 1)
        val plan = fi.planMultiSplit(dong, setOf(a, similar, confirmed))!!
        val summary = com.photosearch.ui.V1036UiAccess.summary(plan, listOf(a, similar, confirmed))
        assertTrue(summary, summary.contains("manual=1 [$a]"))
        assertTrue(summary, summary.contains("similar=1 [$similar]"))
        assertTrue(summary, summary.contains("previouslyConfirmed=1 [$confirmed]"))
        assertFalse(summary.contains("\n"))
    }
}
