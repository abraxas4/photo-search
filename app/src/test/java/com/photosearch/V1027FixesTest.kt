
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
class V1027FixesTest {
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

    // ---- MEDIUM 1 ----
    @Test fun anchorCheckWarnsWhenFaceLooksMoreLikeAnotherPerson() = runBlocking {
        val dong = person("동휘"); face(D, dong, 1)
        val n = person(null); face(N, n, 1)
        val good = face(v(1f, .05f), dong)
        val bad = face(v(.05f, 1f), dong)
        val r = fi.checkAnchorCandidates(dong, setOf(good, bad)).associateBy { it.faceId }
        assertFalse(r[good]!!.warn)
        assertTrue(r[bad]!!.warn)
        assertEquals(n, r[bad]!!.otherPersonId)
        assertEquals("이름 없음 $n", r[bad]!!.otherLabel)
        assertEquals(0, db.faceDao().getFace(bad)!!.confirmed)
        assertTrue(log.readText().contains("FACE_ANCHOR_SAVE_WARNING"))
    }

    @Test fun undoLastAnchorBatchRestoresPreviousState() = runBlocking {
        val dao = db.faceDao()
        val dong = person("동휘")
        val already = face(D, dong, 1)
        val a = face(v(1f,.1f), dong)
        val orphan = face(v(1f,.2f), dong, 1)
        dao.markFaceOrphaned(orphan)
        assertEquals(3, fi.saveAnchorBatch(dong, setOf(already, a, orphan)))
        assertEquals(1, dao.getFace(a)!!.confirmed)
        assertEquals(0, dao.getFace(orphan)!!.orphaned)
        assertEquals(setOf(already, a, orphan), fi.lastAnchorBatch(dong).toSet())
        assertEquals(3, fi.undoLastAnchorBatch(dong))
        assertEquals(1, dao.getFace(already)!!.confirmed)
        assertEquals(0, dao.getFace(a)!!.confirmed)
        assertEquals(1, dao.getFace(orphan)!!.orphaned)
        assertEquals(dong, dao.getFace(a)!!.personId)
        assertTrue(dao.getRejectsForPerson(dong).isEmpty())
        assertTrue(fi.lastAnchorBatch(dong).isEmpty())
        assertEquals(0, fi.undoLastAnchorBatch(dong))
    }

    @Test fun perFaceReleaseAndUndoSkipLaterChanges() = runBlocking {
        val dao = db.faceDao()
        val dong = person("동휘")
        face(D, dong, 1)
        val a = face(v(1f,.1f), dong)
        val b = face(v(1f,.2f), dong)
        fi.saveAnchorBatch(dong, setOf(a, b))
        assertTrue(fi.releaseAnchor(a))
        assertEquals(0, dao.getFace(a)!!.confirmed)
        assertEquals(dong, dao.getFace(a)!!.personId)
        assertFalse(fi.releaseAnchor(a))
        val other = person("다른 사람")
        dao.setFacePerson(b, other)
        assertEquals(0, fi.undoLastAnchorBatch(dong))
        assertEquals(1, dao.getFace(b)!!.confirmed)
        assertTrue(dao.getRejectsForPerson(dong).isEmpty())
    }

    // ---- MEDIUM 2 ----
    @Test fun automaticBackupsRotateAndProtectedBackupsStay() = runBlocking {
        val p = person("동휘")
        face(D, p, 1)
        dir().mkdirs()
        val manual = (DbBackup.createManualBackup(ctx) as DbBackup.BackupResult.Success).file
        val protectedNames = listOf("imported_20200101_000000_000.db", "photo_search_pre_migration_v10_to_v11_20200101_000000_000.db", "photo_search_pre_restore_safety_20200101_000000_000.db")
        for (n in protectedNames) manual.copyTo(File(dir(), n))
        val old = (0 until 5).map { i -> manual.copyTo(File(dir(), "photo_search_face_remove_20200101_00000${i}_000.db")) }
        removeOne(p)
        val auto = DbBackup.listBackups(ctx).filter { DbBackup.isPreEditBackup(it) }
        assertEquals(Limits.FACE_EDIT_BACKUP_KEEP + 1, auto.size)   // + first backup of 2020-01-01 (v1.0.28)
        assertEquals(3, Limits.FACE_EDIT_BACKUP_KEEP)
        assertTrue(old[0].exists())
        assertFalse(old[1].exists())
        assertTrue(old[4].exists())
        assertTrue(manual.exists())
        for (n in protectedNames) assertTrue(n, File(dir(), n).exists())
        assertTrue(log.readText().contains("FACE_DB_BACKUP_ROTATED"))
    }

    @Test fun userCanDeleteBackupButNotFilesOutsideBackupFolder() = runBlocking {
        val p = person("동휘"); face(D, p, 1)
        val b = (DbBackup.createManualBackup(ctx) as DbBackup.BackupResult.Success).file
        val outside = File(ctx.filesDir, "outside.db").apply { writeText("x") }
        assertFalse(DbBackup.deleteBackup(ctx, outside))
        assertTrue(outside.exists())
        outside.delete()
        assertTrue(DbBackup.deleteBackup(ctx, b))
        assertFalse(b.exists())
        assertTrue(log.readText().contains("FACE_DB_BACKUP_DELETED"))
    }

    @Test fun noSpaceRequiresExplicitConfirmation() = runBlocking {
        val dao = db.faceDao()
        val p = person("동휘"); face(D, p, 1)
        val x = face(T, p)
        val plan = fi.planRemove(x)!!
        DbBackup.freeSpaceProvider = { 0L }

        // No UI available: abort as before.
        assertFalse(fi.applyRemove(plan, checkedLookalikes = emptySet()))
        assertEquals(p, dao.getFace(x)!!.personId)

        DbBackup.consentUiAvailable = true
        val cancel = async(Dispatchers.Default) { fi.applyRemove(plan, checkedLookalikes = emptySet()) }
        val r1 = withTimeout(10000) { DbBackup.consentRequest.first { it != null }!! }
        assertEquals(p, dao.getFace(x)!!.personId)
        r1.answer.complete(DbBackup.Consent.CANCEL)
        assertFalse(cancel.await())
        assertEquals(p, dao.getFace(x)!!.personId)

        val proceed = async(Dispatchers.Default) { fi.applyRemove(plan, checkedLookalikes = emptySet()) }
        val r2 = withTimeout(10000) { DbBackup.consentRequest.first { it != null && it !== r1 }!! }
        r2.answer.complete(DbBackup.Consent.PROCEED_WITHOUT_BACKUP)
        assertTrue(proceed.await())
        assertNotEquals(p, dao.getFace(x)!!.personId)
        assertTrue(log.readText().contains("FACE_DB_BACKUP_SKIPPED_BY_USER"))

        // Consent applies to one edit only.
        val y = face(N, p)
        DbBackup.consentUiAvailable = false
        assertNull(fi.splitFacesToNewPerson(p, setOf(y)))
        assertEquals(p, dao.getFace(y)!!.personId)
    }

    @Test fun noSpaceRetryMakesBackupWhenSpaceIsAvailable() = runBlocking {
        val p = person("동휘"); face(D, p, 1)
        val x = face(T, p)
        DbBackup.freeSpaceProvider = { 0L }
        DbBackup.consentUiAvailable = true
        val job = async(Dispatchers.Default) { fi.splitFacesToNewPerson(p, setOf(x)) }
        val r = withTimeout(10000) { DbBackup.consentRequest.first { it != null }!! }
        DbBackup.freeSpaceProvider = defaultSpace
        r.answer.complete(DbBackup.Consent.RETRY)
        assertNotNull(job.await())
        assertEquals(1, DbBackup.listBackups(ctx).count { it.name.contains("face_split") })
    }

    @Test fun lowSpaceRotatesOlderAutomaticBackupsButKeepsNewest() = runBlocking {
        val p = person("동휘"); face(D, p, 1)
        dir().mkdirs()
        val base = (DbBackup.createManualBackup(ctx) as DbBackup.BackupResult.Success).file
        val a = base.copyTo(File(dir(), "photo_search_face_remove_20200101_000001_000.db"))
        val b = base.copyTo(File(dir(), "photo_search_face_remove_20200101_000002_000.db"))
        DbBackup.freeSpaceProvider = { if (a.exists()) 0L else Long.MAX_VALUE }
        removeOne(p)
        assertFalse(a.exists())
        assertTrue(b.exists())
        assertTrue(base.exists())
        assertTrue(log.readText().contains("FACE_DB_BACKUP_ROTATED: low space"))
    }

    // ---- LOWs ----
    @Test fun reclassifyReportsAndLogsActualVetoCount() = runBlocking {
        val dao = db.faceDao()
        val s = person("출발"); face(T, s, 1)
        val dong = person("동휘"); face(D, dong, 1)
        val e = v(1f,.02f)
        val x = face(e, s)
        assertEquals(0, fi.planReclassify().vetoedByReject)
        dao.insertReject(FaceRejectEntity(personId = dong, faceId = x, embedding = FaceClustering.toBytes(e), createdAt = 1))
        log.writeText("")
        val rc = fi.planReclassify()
        assertEquals(1, rc.vetoedByReject)
        assertFalse(rc.changes.any { it.faceId == x && it.toPersonId == dong })
        val line = log.readText().lines().first { it.contains("FACE_RECLASSIFY_REJECTS_IGNORED") }
        assertTrue(line, line.contains("1 moves vetoed"))
    }

    @Test fun cleanupLogCountsLowAndLikeRemovedIndependently() = runBlocking {
        val dong = person("동휘"); face(D, dong, 1)
        val low = face(T, dong)
        db.faceDao().insertReject(FaceRejectEntity(personId = dong, faceId = low, embedding = FaceClustering.toBytes(T), createdAt = 1))
        face(D, dong)
        fi.planSplitCleanup(dong, null)
        val line = log.readText().lines().last { it.contains("FACE_CLEANUP_PLAN:") }
        assertTrue(line, line.contains("low=1"))
        assertTrue(line, line.contains("likeRemoved=1"))
    }

    @Test fun mergeHintFindsSingleFaceFragmentsAndMergePreviewMergesThem() = runBlocking {
        val dao = db.faceDao()
        val dong = person("동휘"); face(T, dong, 1)
        val n = person(null)
        // Target anchors span several appearances: a single fragment matches one of them.
        face(v(1f), n, 1)
        face(v(0f,1f), n, 1)
        face(v(0f,0f,0f,1f), n, 1)
        face(v(-1f), n, 1)
        val fragment = person(null)
        val f1 = face(v(.05f,1f), fragment, 1)
        val plain = person(null)
        val f2 = face(v(.04f,1f), plain, 0)
        val unrelated = person(null)
        face(v(0f,0f,0f,-1f), unrelated, 1)

        val plan = fi.planSplitCleanup(dong, n)!!
        assertTrue(plan.similarUnnamed.toString(), fragment in plan.similarUnnamed)
        assertTrue(plan.similarUnnamed.toString(), plain in plan.similarUnnamed)
        assertFalse(unrelated in plan.similarUnnamed)
        assertFalse(dong in plan.similarUnnamed)

        val mp = fi.planFragmentMerge(fragment, n)!!
        assertEquals(listOf(f1), mp.candidates.map { it.faceId })
        assertEquals(fragment, dao.getFace(f1)!!.personId)
        assertEquals(0, fi.applyMergePreview(mp, emptySet()))
        assertEquals(1, fi.applyMergePreview(mp, setOf(f1)))
        assertEquals(n, dao.getFace(f1)!!.personId)
        assertEquals(1, dao.getFace(f1)!!.confirmed)
        assertNull(dao.getPerson(fragment))
        assertEquals(plain, dao.getFace(f2)!!.personId)
    }

    @Test fun uiContainsConfirmationUndoBackupDeletionAndLowFixes() {
        val split = src("ui/FaceSplitUi.kt")
        val people = src("ui/PeopleScreen.kt")
        val backup = src("ui/BackupDialogs.kt")
        assertFalse(split.contains("onClick = { confirmAnchors = selected }"))
        assertTrue(split.contains("fun AnchorConfirmScreen"))
        assertTrue(people.contains("최근 기준 저장 취소"))
        assertTrue(people.contains("{ Text(\"기준 해제\") }"))
        assertTrue(backup.contains("백업 없이 진행"))
        assertTrue(people.contains("confirmDeleteBackup = f"))
        assertTrue(people.contains("전체 용량:"))
        assertTrue(people.contains("rp.vetoedByReject > 0"))
        assertTrue(people.contains("BackupDialogsHost(vm)"))
        val legacy = people.substringAfter("if (showLegacy) {").substringBefore("legacyRemovePlan?.let")
        assertTrue(legacy.contains("vm.backupFailedNotice"))
        assertTrue(split.contains("sections.add(Triple(\"제안\", plan.proposed, true))"))
        assertTrue(split.contains("기준에도 없는 모습\", plan.notInAnchors, false)"))
        assertTrue(split.contains("g, base == \"제안\")"))
        assertTrue(people.contains("vm.planFragmentMerge(fid, tid)"))
        val limits = src("utils/Limits.kt")
        assertFalse(limits.contains("and to every other person"))
        assertFalse(limits.contains("N must beat ALL other persons"))
    }
}
