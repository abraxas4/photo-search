package com.photosearch

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.photosearch.data.FaceAssignmentEntity
import com.photosearch.data.FaceEntity
import com.photosearch.data.PersonEntity
import com.photosearch.data.PhotoDatabase
import com.photosearch.data.PhotoEntity
import com.photosearch.faces.DetectedFace
import com.photosearch.faces.FaceClustering
import com.photosearch.faces.FaceIndex
import com.photosearch.ml.ObjectDetector
import com.photosearch.ml.TextRecognizer
import com.photosearch.repository.PhotoRepository
import com.photosearch.utils.DbBackup
import com.photosearch.utils.SearchQueryBuilder
import com.photosearch.utils.TextNormalizer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Calendar

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V1020FixesTest {
    private lateinit var ctx: Context
    private lateinit var db: PhotoDatabase
    private lateinit var repo: PhotoRepository

    @Before
    fun setUp() {
        PhotoDatabase.closeInstance()
        val fiField = FaceIndex::class.java.getDeclaredField("instance")
        fiField.isAccessible = true
        fiField.set(null, null)
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getDatabasePath("photo_search.db").delete()
        File(ctx.getDatabasePath("photo_search.db").path + "-wal").delete()
        ctx.getSharedPreferences("indexing", Context.MODE_PRIVATE).edit().clear().commit()
        File(ctx.filesDir, DbBackup.BACKUP_DIR).deleteRecursively()
        db = PhotoDatabase.getInstance(ctx)
        repo = PhotoRepository(db.photoDao(), ctx.contentResolver, TextRecognizer(), ObjectDetector(ctx), ctx)
    }

    private fun vec(vararg v: Float): FloatArray {
        val a = FloatArray(128)
        for (i in v.indices) a[i] = v[i]
        return FaceClustering.l2normalize(a)
    }

    /** Inserts a photo the way the indexer does (searchText computed). */
    private suspend fun put(uri: String, ocr: String = "", date: String = "", persons: String = "") {
        val o = TextNormalizer.normalize(ocr)
        db.photoDao().insertPhoto(
            PhotoEntity(
                contentUri = uri, dateModified = 1, size = 1, ocrText = o, phoneNumbers = "[]", tags = "[]",
                isBusinessCard = false, indexedAt = 1, dateTags = date, personNames = persons,
                searchText = TextNormalizer.buildSearchText(o, "", "", persons, date)
            )
        )
    }

    private suspend fun uris(q: String) = repo.searchPhotosOnce(q).map { it.contentUri }.toSet()

    // ---- HIGH: date search regression (3월 / 1월) ----

    @Test
    fun digitBoundariesAreNotSplit() {
        assertEquals("3월", TextNormalizer.splitScriptBoundaries("3월"))
        assertEquals("2024년", TextNormalizer.splitScriptBoundaries("2024년"))
        assertEquals("3층", TextNormalizer.splitScriptBoundaries("3층"))
        assertEquals("A4", TextNormalizer.splitScriptBoundaries("A4"))
        assertEquals("iPhone12", TextNormalizer.splitScriptBoundaries("iPhone12"))
        assertEquals("LG 전자", TextNormalizer.splitScriptBoundaries("LG전자"))
        assertEquals("전자 LG", TextNormalizer.splitScriptBoundaries("전자LG"))
        assertEquals("3월", TextNormalizer.normalizeQuery("3 월"))
        val plan = SearchQueryBuilder.build("3월")
        assertEquals(1, plan.termGroups.size)
    }

    @Test
    fun monthSearchDoesNotMatchOtherNumbersOrThirteenMonth() = runBlocking {
        // date tags as written by the indexer: "2024, March/3월, 2024-03, 2024년"
        put("mar24", date = "2024, March/3월, 2024-03, 2024년")
        put("mar23", date = "2023, March/3월, 2023-03, 2023년")
        put("jan24", date = "2024, January/1월, 2024-01, 2024년")
        put("nov24", date = "2024, November/11월, 2024-11, 2024년")
        put("dec23", date = "2023, December/12월, 2023-12, 2023년")
        put("ocr13", ocr = "13월의 행사 안내 3층")
        put("num3", ocr = "3번 출구 2023")
        assertEquals(setOf("mar24", "mar23"), uris("3월"))
        assertEquals(setOf("jan24"), uris("1월"))
        assertEquals(setOf("nov24"), uris("11월"))
        assertEquals(setOf("mar24", "jan24", "nov24"), uris("2024년"))
        assertEquals(setOf("mar24", "jan24", "nov24"), uris("2024"))
        assertEquals(setOf("mar24", "mar23"), uris("March"))
    }

    @Test
    fun attachedLatinHangulKeepsOriginalAndSplitForms() = runBlocking {
        put("lg", ocr = "LG전자 서비스센터")
        put("lgonly", ocr = "LG 노트북")
        put("jeonja", ocr = "전자 계산기")
        put("ip", ocr = "iPhone으로 찍음")
        assertEquals("LG전자 서비스센터", db.photoDao().getPhotoByUri("lg")!!.ocrText)
        assertTrue(db.photoDao().getPhotoByUri("lg")!!.searchText.contains("LG 전자"))
        assertEquals(setOf("lg"), uris("LG전자"))
        assertEquals(setOf("lg", "lgonly"), uris("LG"))
        assertEquals(setOf("ip"), uris("iPhone"))
        assertEquals(setOf("ip"), uris("iPhone으로"))
    }

    @Test
    fun backfillV3RejoinsDigitHangulAddsYearAndKeepsDisplayText() = runBlocking {
        val pDao = db.photoDao()
        // rows as v1.0.19 left them: digit-Hangul split in stored columns
        pDao.insertPhoto(PhotoEntity(contentUri = "old", dateModified = 1, size = 1, ocrText = "LG 전자 3 층", phoneNumbers = "[]", tags = "[]",
            isBusinessCard = false, indexedAt = 1, dateTags = "2024, March/3 월, 2024-03"))
        ctx.getSharedPreferences("indexing", Context.MODE_PRIVATE).edit().putInt("text_norm_backfill_version", 2).commit()
        TextNormalizer.applyToExisting(ctx, db)
        val row = pDao.getPhotoByUri("old")!!
        // v1.0.21: stored text is kept as is (v1.0.20 rejoined it to "LG 전자 3층"); joined form is in searchText.
        assertEquals("LG 전자 3 층", row.ocrText)
        assertEquals("2024, March/3 월, 2024-03, 2024년", row.dateTags)
        assertTrue(row.searchText.contains("3층"))
        assertEquals(setOf("old"), uris("3월"))
        assertEquals(setOf("old"), uris("2024년"))
        assertEquals(setOf("old"), uris("LG"))
    }

    @Test
    fun dateTagsContainKoreanYear() {
        val m = PhotoRepository::class.java.getDeclaredMethod("buildDateTags", java.util.Date::class.java)
        m.isAccessible = true
        val cal = Calendar.getInstance().apply { set(2024, Calendar.MARCH, 15) }
        val tags = m.invoke(repo, cal.time) as String
        assertEquals("2024, March/3월, 2024-03, 2024년", tags)
    }

    @Test
    fun migration9To10AddsSearchTextAndKeepsSearch() = runBlocking {
        // fresh v10 DB exists; check schema column and FTS column exist
        val cols = db.openHelper.writableDatabase.query("PRAGMA table_info(photos)").use { c ->
            val l = ArrayList<String>(); while (c.moveToNext()) l.add(c.getString(1)); l
        }
        assertTrue(cols.contains("searchText"))
        assertEquals(11, db.openHelper.writableDatabase.version)
        assertTrue(File("schemas/com.photosearch.data.PhotoDatabase/10.json").exists())
    }

    // ---- LOW: renamed person indexed with split form ----

    @Test
    fun renamedPersonWithAttachedLatinHangulIsFoundByLatinPart() = runBlocking {
        val dao = db.faceDao()
        put("pp", ocr = "가족")
        val p = dao.insertPerson(PersonEntity(createdAt = 1))
        dao.insertFace(FaceEntity(photoUri = "pp", boxLeft = 0f, boxTop = 0f, boxRight = 0.2f, boxBottom = 0.2f, embedding = FaceClustering.toBytes(vec(1f, 0f)), personId = p, createdAt = 1))
        FaceIndex.get(ctx).rename(p, "Tom아빠")
        val row = db.photoDao().getPhotoByUri("pp")!!
        assertEquals("Tom아빠", row.personNames)
        assertTrue(row.searchText.contains("Tom 아빠"))
        assertEquals(setOf("pp"), uris("tom"))
        assertEquals(setOf("pp"), uris("Tom아빠"))
    }

    // ---- HIGH: restore lock ----

    @Test
    fun getInstanceWaitsWhileRestoreLockHeldAndEpochBumpsOnlyAfterUnlock() {
        val before = PhotoDatabase.dbEpoch.value
        PhotoDatabase.closeInstanceForRestore()
        PhotoDatabase.beginRestore()
        assertTrue(PhotoDatabase.isRestoreInProgress)
        var opened = false
        val t = Thread { PhotoDatabase.getInstance(ctx); opened = true }
        t.start()
        Thread.sleep(400)
        assertFalse("getInstance must wait while restore lock is held", opened)
        assertEquals(before, PhotoDatabase.dbEpoch.value)
        PhotoDatabase.endRestore(notifyScreens = true)
        t.join(5000)
        assertTrue(opened)
        assertEquals(before + 1, PhotoDatabase.dbEpoch.value)
    }

    @Test
    fun restoreUnderConcurrentReadersKeepsDbIntact() = runBlocking {
        val pDao = db.photoDao()
        put("keep", ocr = "백업시점")
        val backup = (DbBackup.createManualBackup(ctx) as DbBackup.BackupResult.Success).file
        put("later", ocr = "백업이후")
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val errors = java.util.concurrent.atomic.AtomicInteger(0)
        val readerErrors = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val readers = (1..3).map {
            Thread {
                while (!stop.get()) {
                    try { PhotoDatabase.getInstance(ctx).openHelper.writableDatabase.query("PRAGMA quick_check").use { c -> c.moveToFirst() } }
                    catch (e: Exception) { errors.incrementAndGet(); readerErrors.add(e.javaClass.simpleName + ": " + e.message) }
                }
            }.apply { start() }
        }
        val epochBefore = PhotoDatabase.dbEpoch.value
        assertTrue(DbBackup.restoreBackup(ctx, backup))
        stop.set(true)
        readers.forEach { it.join(5000) }
        println("READER_ERRORS=" + readerErrors)
        // A reader holding the OLD instance while restore closes it may see "connection pool closed"; that is expected.
        // Any other error (e.g. malformed/corrupt DB) is a failure.
        val unexpected = readerErrors.filter { !(it.contains("closed", ignoreCase = true)) }
        assertEquals(unexpected.toString(), 0, unexpected.size)
        assertTrue(PhotoDatabase.dbEpoch.value > epochBefore)
        assertFalse(PhotoDatabase.isRestoreInProgress)
        val check = PhotoDatabase.getInstance(ctx).openHelper.writableDatabase.query("PRAGMA quick_check").use { c -> c.moveToFirst(); c.getString(0) }
        assertEquals("ok", check)
        assertEquals(setOf("keep"), uris("백업시점"))
        assertEquals(emptySet<String>(), uris("백업이후"))
    }

    // ---- MEDIUM: matched unconfirmed face without eyes -> in-place update ----

    @Test
    fun matchedUnconfirmedFaceWithoutEyesIsUpdatedInPlaceNoDuplicateUnsorted() = runBlocking {
        val dao = db.faceDao()
        val fi = FaceIndex.get(ctx)
        val a = dao.insertPerson(PersonEntity(name = "A", createdAt = 1))
        val id = dao.insertFace(FaceEntity(photoUri = "u", boxLeft = 0.1f, boxTop = 0.1f, boxRight = 0.3f, boxBottom = 0.3f, embedding = FaceClustering.toBytes(vec(1f, 0f)), personId = a, createdAt = 1, confirmed = 0, aligned = 1))
        fi.assignFaces("u", listOf(DetectedFace(0.11f, 0.1f, 0.31f, 0.3f, vec(0.9f, 0.2f), aligned = false)))
        val faces = dao.getFacesForPhoto("u")
        assertEquals(1, faces.size)
        assertEquals(id, faces[0].id)
        assertEquals(a, faces[0].personId)
        assertEquals(0, faces[0].aligned)
        assertEquals("REINDEX_UNALIGNED_KEPT", dao.getLatestAssignmentForFace(id)?.path)
    }

    // ---- MEDIUM: legacy_confirmed not anchors until re-confirmed ----

    @Test
    fun legacyConfirmedFacesAreNotAnchorsUntilReconfirmed() = runBlocking {
        val dao = db.faceDao()
        val fi = FaceIndex.get(ctx)
        val a = dao.insertPerson(PersonEntity(name = "A", createdAt = 1))
        val legacy = dao.insertFace(FaceEntity(photoUri = "l1", boxLeft = 0f, boxTop = 0f, boxRight = 0.2f, boxBottom = 0.2f, embedding = FaceClustering.toBytes(vec(1f, 0f)), personId = a, createdAt = 1, confirmed = 1))
        dao.insertAssignment(FaceAssignmentEntity(faceId = legacy, personId = a, source = "legacy_confirmed", path = "MIGRATED", createdAt = 1))
        assertEquals(listOf(legacy), dao.getLegacyConfirmedFaceIds())
        var plan = fi.planReclassify()
        assertEquals(0, plan.confirmedAnchorsCount)
        assertEquals(1, plan.legacyAnchorsExcluded)
        assertEquals(listOf(legacy), fi.legacyConfirmedFaces().map { it.faceId })
        assertEquals(0, fi.anchorCountsByPerson()[a])
        fi.confirmFace(legacy)
        plan = fi.planReclassify()
        assertEquals(1, plan.confirmedAnchorsCount)
        assertEquals(0, plan.legacyAnchorsExcluded)
        assertTrue(fi.legacyConfirmedFaces().isEmpty())
        assertEquals(1, fi.anchorCountsByPerson()[a])
    }

    // ---- MEDIUM: orphan faces excluded from merge / move / remove / cleanup ----

    @Test
    fun orphanFacesExcludedFromMergeMoveRemoveAndCleanup() = runBlocking {
        val dao = db.faceDao()
        val fi = FaceIndex.get(ctx)
        val a = dao.insertPerson(PersonEntity(name = "A", createdAt = 1))
        val unnamed = dao.insertPerson(PersonEntity(createdAt = 1))
        // A's evidence: one normal face (1,0) and one orphan that looks like (0,1)
        val a1 = dao.insertFace(FaceEntity(photoUri = "a1", boxLeft = 0f, boxTop = 0f, boxRight = 0.2f, boxBottom = 0.2f, embedding = FaceClustering.toBytes(vec(1f, 0f)), personId = a, createdAt = 1, confirmed = 1))
        val orphan = dao.insertFace(FaceEntity(photoUri = "a2", boxLeft = 0f, boxTop = 0f, boxRight = 0.2f, boxBottom = 0.2f, embedding = FaceClustering.toBytes(vec(0f, 1f)), personId = a, createdAt = 1, confirmed = 1, orphaned = 1))
        // unnamed face close to the orphan direction only
        val u1 = dao.insertFace(FaceEntity(photoUri = "u1", boxLeft = 0f, boxTop = 0f, boxRight = 0.2f, boxBottom = 0.2f, embedding = FaceClustering.toBytes(vec(0.05f, 1f)), personId = unnamed, createdAt = 1))
        val merge = fi.planMergePreview(a)!!
        assertFalse("orphan must not pull (0,1)-looking faces into A", merge.candidates.any { it.faceId == u1 })

        // cleanup: orphan must not be proposed and must not shift the centre
        val cleanup = fi.planCleanup(a)!!
        assertFalse(cleanup.removes.any { it.faceId == orphan })

        // remove plan of a1 must not propose the orphan
        val rem = fi.planRemove(a1)!!
        assertFalse(rem.removes.any { it.faceId == orphan })

        // move plan: orphan unconfirmed? orphans are confirmed; make an unconfirmed orphan-like row is impossible normally,
        // so check an orphan is not in move-along list
        val b = dao.insertPerson(PersonEntity(name = "B", createdAt = 1))
        dao.insertFace(FaceEntity(photoUri = "b1", boxLeft = 0f, boxTop = 0f, boxRight = 0.2f, boxBottom = 0.2f, embedding = FaceClustering.toBytes(vec(0f, 1f)), personId = b, createdAt = 1, confirmed = 1))
        val mv = fi.planMove(a1, b)
        if (mv != null) assertFalse(mv.moves.any { it.faceId == orphan })
    }
}
