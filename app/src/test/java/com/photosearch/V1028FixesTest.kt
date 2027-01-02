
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
class V1028FixesTest {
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


    // ---- v1.0.28 ----
    private suspend fun copies(names: List<String>): List<File> {
        dir().mkdirs()
        val base = (DbBackup.createManualBackup(ctx) as DbBackup.BackupResult.Success).file
        val out = names.map { base.copyTo(File(dir(), "photo_search_face_remove_$it.db")) }
        base.delete()
        return out
    }

    @Test fun firstEditAfterUpdateKeepsDailyFirstAndNewestThree() = runBlocking {
        val p = person("동휘"); face(D, p, 1)
        val old = copies(listOf(
            "20200101_080000_000", "20200101_090000_000", "20200101_100000_000",
            "20200102_080000_000", "20200102_090000_000",
            "20200103_080000_000", "20200103_090000_000"
        ))
        removeOne(p)
        // Kept: daily first of Jan 1 and Jan 2, plus newest 3: Jan 2 09:00, Jan 3 08:00, Jan 3 09:00
        // Newest 3 = new backup, old[6], old[5]. Also daily first old[0], old[3].
        val expected = setOf(old[0].name, old[3].name, old[5].name, old[6].name)
        val auto = DbBackup.listBackups(ctx).filter { DbBackup.isPreEditBackup(it) }
        assertEquals(expected.size + 1, auto.size)
        assertTrue(auto.map { it.name }.containsAll(expected))
        assertFalse(old[1].exists()); assertFalse(old[2].exists()); assertFalse(old[4].exists())
        assertTrue(log.readText().contains("FACE_DB_BACKUP_POLICY_V28: first rotation after update; before=7"))

        val firstToday = auto.first { it.name !in expected }
        repeat(4) { removeOne(p) }
        assertTrue("first automatic backup of today must stay", firstToday.exists())
        assertTrue(old[0].exists())
        assertEquals(1, log.readText().lines().count { it.contains("FACE_DB_BACKUP_POLICY_V28:") })
    }

    @Test fun lowSpaceDeletesNothingWhenReclaimableSpaceIsInsufficient() = runBlocking {
        val p = person("동휘"); face(D, p, 1)
        val x = face(T, p)
        val old = copies(listOf("20200101_080000_000", "20200101_090000_000", "20200101_100000_000"))
        DbBackup.freeSpaceProvider = { 0L }
        old[0].writeBytes(ByteArray(10)); old[1].writeBytes(ByteArray(10))
        DbBackup.consentUiAvailable = true
        val job = async(Dispatchers.Default) { fi.applyRemove(fi.planRemove(x)!!, checkedLookalikes = emptySet()) }
        val r = withTimeout(10000) { DbBackup.consentRequest.first { it != null }!! }
        assertTrue(old.all { it.exists() })
        val text = log.readText()
        assertTrue(text.contains("FACE_DB_BACKUP_SPACE_CHECK"))
        assertTrue(text.contains("reclaimable=20"))
        assertTrue(text.contains("FACE_DB_BACKUP_NO_DELETE"))
        r.answer.complete(DbBackup.Consent.CANCEL)
        assertFalse(job.await())
        assertEquals(p, db.faceDao().getFace(x)!!.personId)
        assertTrue(old.all { it.exists() })
    }

    @Test fun lowSpacePrefersDeletingNonDailyBackups() = runBlocking {
        val p = person("동휘"); face(D, p, 1)
        val old = copies(listOf("20200101_080000_000", "20200101_090000_000", "20200102_080000_000"))
        DbBackup.freeSpaceProvider = { if (old[1].exists() && old[0].exists()) 0L else Long.MAX_VALUE }
        removeOne(p)
        assertTrue(old[0].exists())
        assertFalse(old[1].exists())
        assertTrue(old[2].exists())
    }

    @Test fun dialogReleasesLockAndEditIsRecheckedAfterwards() = runBlocking {
        val p = person("동휘"); face(D, p, 1)
        val x = face(T, p)
        DbBackup.freeSpaceProvider = { 0L }
        DbBackup.consentUiAvailable = true
        val mf = FaceIndex::class.java.getDeclaredField("mutex"); mf.isAccessible = true
        val mutex = mf.get(fi) as kotlinx.coroutines.sync.Mutex

        val job = async(Dispatchers.Default) { fi.splitFacesToNewPerson(p, setOf(x)) }
        val r = withTimeout(10000) { DbBackup.consentRequest.first { it != null }!! }
        assertFalse(mutex.isLocked)
        // Other face work can run while the dialog is open.
        val list = withTimeout(10000) { fi.facesForSelection(p) }
        assertTrue(list.any { it.id == x })

        // The source person disappears while waiting: the rerun must notice.
        db.faceDao().deletePerson(p)
        r.answer.complete(DbBackup.Consent.PROCEED_WITHOUT_BACKUP)
        assertNull(withTimeout(10000) { job.await() })
        assertFalse(mutex.isLocked)
        assertTrue(log.readText().contains("FACE_LOCK_RELEASED"))
        assertTrue(log.readText().contains("FACE_LOCK_REACQUIRE"))
    }

    @Test fun noAnchorTargetDoesNotCompareWithMixedUnconfirmedFaces() = runBlocking {
        val dong = person("동휘")
        // Many other-child faces mixed into 동휘, which has no confirmed anchors.
        repeat(5) { face(N, dong) }
        val other = person("다른 아이"); face(N, other, 1)
        val bad = face(v(.02f, 1f), dong)
        val good = face(D, dong)
        val r = fi.checkAnchorCandidates(dong, setOf(bad, good)).associateBy { it.faceId }
        assertTrue(r[bad]!!.noTargetAnchors)
        assertTrue(r[bad]!!.simTarget.isNaN())
        assertTrue(r[bad]!!.warn)
        assertEquals(other, r[bad]!!.otherPersonId)
        assertFalse(r[good]!!.warn)
        assertTrue(log.readText().contains("FACE_ANCHOR_NO_TARGET_ANCHORS"))

        assertEquals(1, fi.saveAnchorBatch(dong, setOf(good)))
        val after = fi.checkAnchorCandidates(dong, setOf(bad)).single()
        assertFalse(after.noTargetAnchors)
        assertTrue(after.warn)
    }

    @Test fun noAnchorsAnywhereStillShowsNotice() = runBlocking {
        val dong = person("동휘")
        val a = face(D, dong)
        val r = fi.checkAnchorCandidates(dong, setOf(a)).single()
        assertTrue(r.noTargetAnchors)
        assertFalse(r.warn)
        val ui = src("ui/FaceSplitUi.kt")
        assertTrue(ui.contains("먼저 시기별로 확실한 얼굴을 '본인 맞음'으로 저장하세요."))
        assertTrue(ui.contains("OutlinedButton(onClick = { byYear = true }) { Text(\"연도별로 기준 얼굴 저장하기\") }"))
    }

    @Test fun yearlyAnchorScreenGroupsByCaptureYear() = runBlocking {
        val dong = person("동휘")
        val dao = db.faceDao()
        fun time(y: Int) = java.util.Calendar.getInstance().apply { set(y, 5, 1) }.timeInMillis
        suspend fun dated(uri: String, y: Int?): Long {
            db.photoDao().insertPhoto(PhotoEntity(contentUri = uri, dateModified = y?.let { time(it) } ?: 0L, size = 1, ocrText = "", phoneNumbers = "[]", tags = "[]", isBusinessCard = false, indexedAt = 1, dateTaken = y?.let { time(it) }))
            return dao.insertFace(FaceEntity(photoUri = uri, boxLeft = .1f, boxTop = .1f, boxRight = .4f, boxBottom = .4f, embedding = FaceClustering.toBytes(D), personId = dong, createdAt = 1, aligned = 1))
        }
        val unknown = dated("unknown", null)
        val b = dated("y22", 2022)
        val a = dated("y20", 2020)
        val a2 = dated("y20b", 2020)
        face(D, dong, 1)
        val g = fi.anchorFacesByYear(dong)
        assertEquals(listOf(2020, 2022, null), g.map { it.first })
        assertEquals(setOf(a, a2), g[0].second.map { it.id }.toSet())
        assertEquals(listOf(b), g[1].second.map { it.id })
        assertEquals(listOf(unknown), g[2].second.map { it.id })
        fi.saveAnchorBatch(dong, setOf(a, b))
        assertEquals(1, dao.getFace(a)!!.confirmed)
        assertEquals(1, dao.getFace(b)!!.confirmed)
    }

    @Test fun mergeHintSkipsFragmentThatMatchesAnotherPersonBetter() = runBlocking {
        val dong = person("동휘"); face(T, dong, 1)
        val n = person(null); face(v(.8f, .6f), n, 1)
        face(v(0f, 0f, 0f, 1f), n, 1); face(v(-1f), n, 1)
        val other = person("다른 아이"); face(N, other, 1)
        val mixed = person(null)
        face(v(.3f, .95f), mixed, 1)       // similar to N (>= 0.60) but closer to 다른 아이
        val same = person(null)
        face(v(.85f, .52f), same, 1)
        val plan = fi.planSplitCleanup(dong, n)!!
        assertTrue(plan.similarUnnamed.toString(), same in plan.similarUnnamed)
        assertFalse(plan.similarUnnamed.toString(), mixed in plan.similarUnnamed)
        val skipLogs = log.readText().lines().filter { it.contains("FACE_SPLIT_SIMILAR_UNNAMED_SKIP:") }
        assertEquals(1, skipLogs.size)
        assertTrue(skipLogs.single(), skipLogs.single().contains("[$mixed]".replace("$mixed", mixed.toString())))
        val ui = src("ui/FaceSplitUi.kt")
        assertTrue(ui.contains("plan.similarUnnamed.take(hintMax).joinToString"))
        assertTrue(ui.contains(" 외 "))
        assertEquals(3, Limits.FACE_MERGE_HINT_DISPLAY_NAMES)
    }

    @Test fun approvedRulesAreMarkedApproved() {
        val l = src("utils/Limits.kt")
        for (name in listOf("FACE_SPLIT_MARGIN", "FACE_SPLIT_TOP_K", "FACE_SPLIT_BEAT_ALL_RULE", "FACE_SPLIT_SAME_PHOTO_RULE", "FACE_EDIT_BACKUP_KEEP")) {
            val before = l.substringBefore("const val $".replace("$","") + name)
            val comment = before.substring(before.lastIndexOf("/**"))
            assertTrue(name + comment, comment.contains("APPROVED by user"))
            assertFalse(name + comment, comment.contains("NEEDS APPROVAL"))
        }
    }
}
