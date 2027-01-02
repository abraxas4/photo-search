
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
class V1029FixesTest {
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



    @Test fun excludedFacesStayExcludedAfterYearScreenRoundTrip() = runBlocking {
        val dong = person("동휘")
        val other = person("다른 아이"); face(N, other, 1)
        val manuallyExcluded = face(D, dong)
        val keep = face(D, dong)
        val ambiguous = face(v(.7f, .7f), dong)
        val ids = setOf(manuallyExcluded, keep, ambiguous)
        val first = fi.checkAnchorCandidates(dong, ids)
        var sel = com.photosearch.ui.AnchorSelection().recheck(ids, null, first)
        sel = sel.toggle(manuallyExcluded)
        assertTrue(manuallyExcluded in sel.excluded)
        assertFalse(keep in sel.excluded)

        // Return without changing anything.
        val unchanged = sel.recheck(ids, first, fi.checkAnchorCandidates(dong, ids))
        assertEquals(sel.excluded, unchanged.excluded)
        assertNull(unchanged.notice)

        // Save through the year screen, then return.
        fi.saveAnchorBatch(dong, setOf(keep))
        val second = fi.checkAnchorCandidates(dong, ids)
        sel = sel.recheck(ids, first, second)
        assertTrue(manuallyExcluded in sel.excluded)
        assertNotNull(sel.notice)
        assertFalse(keep in sel.excluded)

        // A second visit must not bring it back either.
        sel = sel.recheck(ids, second, fi.checkAnchorCandidates(dong, ids))
        assertTrue(manuallyExcluded in sel.excluded)

        val ui = src("ui/FaceSplitUi.kt")
        val screen = ui.substring(ui.indexOf("fun AnchorConfirmScreen"), ui.indexOf("fun AnchorByYearScreen"))
        assertTrue(screen.contains("selection.recheck("))
        assertTrue(screen.contains("selection = selection.toggle(f.id)"))
        assertFalse(screen.contains("excluded = checks!!"))
        assertTrue(screen.contains("AnchorByYearScreen(personId, label, vm, onClose = { byYear = false; recheck++ })"))
        assertTrue(screen.contains("selection.notice"))
    }

    @Test fun recheckRerunsWarningsAndExcludesMovedFaces() = runBlocking {
        val dong = person("동휘")
        val dao = db.faceDao()
        val a = face(v(.4f, .9f), dong)
        val b = face(D, dong)
        val c = face(D, dong)
        val ids = setOf(a, b, c)
        val first = fi.checkAnchorCandidates(dong, ids)
        var sel = com.photosearch.ui.AnchorSelection().recheck(ids, null, first)
        assertFalse(first.single { it.faceId == a }.warn)

        val other = person("다른 아이"); val otherAnchor = face(N, other, 1)
        dao.setFacePerson(c, other)
        val second = fi.checkAnchorCandidates(dong, ids)
        sel = sel.recheck(ids, first, second)
        assertTrue(second.single { it.faceId == a }.warn)
        assertTrue(a in sel.excluded)
        assertTrue(c in sel.excluded)
        assertFalse(b in sel.excluded)
        assertNotNull(sel.notice)

        // Warning disappears: still excluded until the user taps it.
        assertTrue(fi.releaseAnchor(otherAnchor))
        val third = fi.checkAnchorCandidates(dong, ids)
        sel = sel.recheck(ids, second, third)
        assertFalse(third.single { it.faceId == a }.warn)
        assertTrue(a in sel.excluded)
        assertNotNull(sel.notice)
        sel = sel.toggle(a)
        assertFalse(a in sel.excluded)

        dao.deleteFaces(listOf(b))
        val fourth = fi.checkAnchorCandidates(dong, ids)
        sel = sel.recheck(ids, third, fourth)
        assertTrue(b in sel.excluded)
        assertNotNull(sel.notice)
    }

    @Test fun noAnchorNoticeClearsWhenSameSelectedFacesAreSavedByYear() = runBlocking {
        val dong = person("동휘")
        val a = face(D, dong)
        val b = face(v(.9f, .1f), dong)
        assertTrue(fi.checkAnchorCandidates(dong, setOf(a, b)).all { it.noTargetAnchors })
        fi.saveAnchorBatch(dong, setOf(a))
        val one = fi.checkAnchorCandidates(dong, setOf(a, b)).associateBy { it.faceId }
        assertFalse(one[a]!!.noTargetAnchors)
        assertFalse(one[b]!!.noTargetAnchors)
        assertTrue(one[a]!!.simTarget.isNaN()) // does not compare a face with itself
        assertFalse(one[b]!!.simTarget.isNaN())
        fi.saveAnchorBatch(dong, setOf(b))
        val both = fi.checkAnchorCandidates(dong, setOf(a, b))
        assertTrue(both.all { !it.noTargetAnchors && !it.simTarget.isNaN() })
    }

    @Test fun yearlyScreenIncludesLegacyFacesAndUsesConfirmation() = runBlocking {
        val dong = person("동휘")
        val dao = db.faceDao()
        val anchor = face(D, dong)
        fi.saveAnchorBatch(dong, setOf(anchor))
        val legacy = face(D, dong, 1)
        dao.insertAssignment(FaceAssignmentEntity(faceId = legacy, personId = dong, source = "legacy_confirmed", path = "MIGRATED", createdAt = 1))
        val fresh = face(D, dong)
        val other = person("다른 아이"); face(N, other, 1)
        val wrong = face(N, dong)

        val listed = fi.anchorFacesByYear(dong).flatMap { it.second }
        assertEquals(setOf(legacy, fresh, wrong), listed.map { it.id }.toSet())
        assertEquals(1, listed.single { it.id == legacy }.confirmed)
        val checks = fi.checkAnchorCandidates(dong, setOf(legacy, wrong)).associateBy { it.faceId }
        assertTrue(checks[wrong]!!.warn)
        assertFalse(checks[legacy]!!.warn)

        fi.saveAnchorBatch(dong, setOf(legacy))
        assertFalse(legacy in dao.getLegacyConfirmedFaceIds())
        assertFalse(fi.anchorFacesByYear(dong).flatMap { it.second }.any { it.id == legacy })
        assertEquals(1, fi.undoLastAnchorBatch(dong))
        assertTrue(legacy in dao.getLegacyConfirmedFaceIds())

        val ui = src("ui/FaceSplitUi.kt")
        val year = ui.substring(ui.indexOf("fun AnchorByYearScreen"))
        assertTrue(year.contains("\"이전 확인\""))
        assertTrue(year.contains("AnchorConfirmScreen("))
        assertTrue(year.contains("allowYearScreen = false"))
        val confirm = ui.substring(ui.indexOf("fun AnchorConfirmScreen"), ui.indexOf("fun AnchorByYearScreen"))
        assertTrue(confirm.contains("if (allowYearScreen) OutlinedButton(onClick = { byYear = true })"))
        val people = src("ui/PeopleScreen.kt")
        assertTrue(people.contains("Text(\"연도별로 기준 얼굴 저장\")"))
        assertTrue(people.contains("AnchorByYearScreen(person.id, PeoplePicker.label(person)"))
    }

    @Test fun anchorHistoryUndoesAnyRecentSave() = runBlocking {
        val dong = person("동휘")
        val dao = db.faceDao()
        val other = person("다른 아이")
        val a = face(D, dong); val b = face(D, dong); val c = face(D, dong); val x = face(N, other)
        fi.saveAnchorBatch(dong, setOf(a))
        fi.saveAnchorBatch(dong, setOf(b))
        fi.saveAnchorBatch(other, setOf(x))
        fi.saveAnchorBatch(dong, setOf(c))
        val h = fi.anchorSaveHistory(dong)
        assertEquals(listOf(listOf(c), listOf(b), listOf(a)), h.map { it.faceIds })
        assertTrue(h.all { it.savedAt > 0L })

        assertEquals(0, fi.undoAnchorBatch(other, h[1].id))
        assertEquals(1, fi.undoAnchorBatch(dong, h[1].id))
        assertEquals(0, dao.getFace(b)!!.confirmed)
        assertEquals(1, dao.getFace(a)!!.confirmed)
        assertEquals(1, dao.getFace(c)!!.confirmed)
        assertEquals(1, fi.undoAnchorBatch(dong, h[2].id))
        assertEquals(0, dao.getFace(a)!!.confirmed)
        assertEquals(0, fi.undoAnchorBatch(dong, h[2].id))
        assertEquals(listOf(listOf(c)), fi.anchorSaveHistory(dong).map { it.faceIds })
        assertEquals(listOf(listOf(x)), fi.anchorSaveHistory(other).map { it.faceIds })
        assertEquals(dong, dao.getFace(a)!!.personId)
        assertTrue(src("ui/PeopleScreen.kt").contains("최근 기준 저장 기록"))
    }

    @Test fun overlappingSavesCanBeUndoneInEitherOrder() = runBlocking {
        val dong = person("동휘")
        val dao = db.faceDao()
        val a = face(D, dong); val b = face(D, dong)
        fi.saveAnchorBatch(dong, setOf(a, b))
        fi.saveAnchorBatch(dong, setOf(a))
        val h = fi.anchorSaveHistory(dong)
        assertEquals(listOf(b), h[1].faceIds)
        assertEquals(1, fi.undoAnchorBatch(dong, h[1].id))
        assertEquals(0, dao.getFace(b)!!.confirmed)
        assertEquals(1, dao.getFace(a)!!.confirmed)
        assertEquals(1, fi.undoAnchorBatch(dong, h[0].id))
        assertEquals(listOf(a), fi.anchorSaveHistory(dong).single().faceIds)
        assertEquals(1, fi.undoAnchorBatch(dong, h[1].id))
        assertEquals(0, dao.getFace(a)!!.confirmed)
        assertTrue(fi.anchorSaveHistory(dong).isEmpty())
    }

    @Test fun anchorHistoryMigratesOldRecordAndLogsTrimming() = runBlocking {
        val dong = person("동휘")
        val prefs = ctx.getSharedPreferences("anchor_undo", Context.MODE_PRIVATE)
        val a = face(D, dong)
        fi.saveAnchorBatch(dong, setOf(a))
        val history = org.json.JSONArray(prefs.getString("history", "[]"))
        prefs.edit().clear().putString("last", history.getJSONObject(0).getJSONArray("faces").toString()).commit()
        val migrated = fi.anchorSaveHistory(dong).single()
        assertEquals(listOf(a), migrated.faceIds)
        assertEquals(0L, migrated.savedAt)

        val ids = ArrayList<Long>()
        repeat(Limits.FACE_ANCHOR_UNDO_HISTORY - 1) {
            val f = face(D, dong); ids.add(f); fi.saveAnchorBatch(dong, setOf(f))
        }
        assertEquals(Limits.FACE_ANCHOR_UNDO_HISTORY, fi.anchorSaveHistory(dong).size)
        assertEquals(Limits.FACE_ANCHOR_UNDO_HISTORY, fi.anchorSaveHistory(dong).map { it.id }.toSet().size)
        assertFalse(log.readText().contains("FACE_ANCHOR_HISTORY_TRIMMED"))
        val last = face(D, dong); fi.saveAnchorBatch(dong, setOf(last))
        val h = fi.anchorSaveHistory(dong)
        assertEquals(Limits.FACE_ANCHOR_UNDO_HISTORY, h.size)
        assertFalse(h.any { a in it.faceIds })
        assertEquals(1, db.faceDao().getFace(a)!!.confirmed)
        assertEquals(1, log.readText().lines().count { it.contains("FACE_ANCHOR_HISTORY_TRIMMED") })

        fi.resetCacheNow()
        assertTrue(fi.anchorSaveHistory(dong).isEmpty())
    }

    @Test fun mergeHintExclusionsAreLoggedAsOneLinePerRun() = runBlocking {
        val dong = person("동휘"); face(T, dong, 1)
        val n = person(null); face(v(.8f, .6f), n, 1)
        face(v(0f, 0f, 0f, 1f), n, 1); face(v(-1f), n, 1)
        val other = person("다른 아이"); face(N, other, 1)
        val fragments = ArrayList<Long>()
        repeat(3) {
            val p = person(null); face(v(.3f, .95f), p, 1); fragments.add(p)
        }
        log.writeText("")
        fi.planSplitCleanup(dong, n)!!
        var lines = log.readText().lines().filter { it.contains("FACE_SPLIT_SIMILAR_UNNAMED_SKIP:") }
        assertEquals(lines.toString(), 1, lines.size)
        assertTrue(lines.single(), lines.single().contains("3 fragments"))
        for (p in fragments) assertTrue(lines.single(), lines.single().contains(p.toString()))
        fi.planSplitCleanup(dong, n)!!
        lines = log.readText().lines().filter { it.contains("FACE_SPLIT_SIMILAR_UNNAMED_SKIP:") }
        assertEquals(2, lines.size)
    }

    @Test fun approvalsAreMarkedWithDates() {
        val l = src("utils/Limits.kt")
        for (name in listOf("MIN_PARTICLE_STEM_LEN", "MIN_PREFIX_TERM_LEN", "FACE_REINDEX_MATCH_MIN_IOU", "SEARCH_TEXT_REBUILD_BATCH_ROWS")) {
            val before = l.substringBefore("const val " + name)
            val comment = before.substring(before.lastIndexOf("/**"))
            assertTrue(name + comment, comment.contains("APPROVED by user on 2027-01-02 09:02"))
            assertFalse(name + comment, comment.contains("NEEDS APPROVAL"))
        }
        for (name in listOf("FACE_EDIT_BACKUP_KEEP_DAILY_FIRST", "FACE_MERGE_HINT_DISPLAY_NAMES")) {
            val before = l.substringBefore("const val " + name)
            val comment = before.substring(before.lastIndexOf("/**"))
            assertTrue(name + comment, comment.contains("APPROVED by user on 2027-01-02 20:10"))
            assertFalse(name + comment, comment.contains("NEEDS APPROVAL"))
        }
        val remaining = l.lines().filter { it.contains("NEEDS APPROVAL") }
        assertTrue(remaining.toString(), remaining.all { it.contains("v1.0.29") || it.contains("v1.0.32") })
    }
}
