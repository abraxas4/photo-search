
package com.photosearch

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.photosearch.faces.FaceClustering
import com.photosearch.data.FaceEntity
import com.photosearch.data.PersonEntity
import com.photosearch.data.PhotoDatabase
import com.photosearch.data.PhotoEntity
import com.photosearch.faces.FaceIndex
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
import java.util.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V1023FixesTest {
    private lateinit var ctx: Context
    private lateinit var db: PhotoDatabase
    private lateinit var repo: com.photosearch.repository.PhotoRepository
    private val rnd = Random(7)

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
        repo = com.photosearch.repository.PhotoRepository(db.photoDao(), ctx.contentResolver, com.photosearch.ml.TextRecognizer(), com.photosearch.ml.ObjectDetector(ctx), ctx)
    }

    private suspend fun put(uri: String, ocr: String = "", date: String = "") {
        db.photoDao().insertPhoto(
            PhotoEntity(
                contentUri = uri, dateModified = 1, size = 1, ocrText = ocr, phoneNumbers = "[]", tags = "[]",
                isBusinessCard = false, indexedAt = 1, dateTags = date,
                searchText = TextNormalizer.buildSearchText(ocr, "", "", "", date)
            )
        )
    }

    private suspend fun uris(q: String) = repo.searchPhotosOnce(q).map { it.contentUri }.toSet()

    // ---- MEDIUM 2 ----
    @Test
    fun nonMonthTokensStartingWithMonthAreNotExpanded() = runBlocking {
        put("mar", date = "2024, March/3월, 2024-03, 2024년")
        put("day", ocr = "3월 15일 행사")
        put("jan", date = "2024, January/1월, 2024-01, 2024년")
        put("cho", ocr = "3월초 여행")
        put("ho", ocr = "잡지 3월호")
        put("mal", ocr = "3월말 정산")
        put("lotte", ocr = "롯데 1월드타워")
        for (q in listOf("3월초", "3월호", "3월말")) {
            val r = uris(q)
            assertFalse(q, r.contains("mar"))
            assertFalse(q, r.contains("day"))
            assertEquals(SearchQueryBuilder.monthLikeVariants(q), emptyList<String>())
            assertEquals(SearchQueryBuilder.monthPatternFor(q), null)
        }
        assertTrue(uris("3월초").contains("cho"))
        assertTrue(uris("3월호").contains("ho"))
        assertTrue(uris("3월말").contains("mal"))
        val j = uris("1월드타워")
        assertFalse(j.contains("jan"))
        assertTrue(j.contains("lotte"))
        assertEquals(SearchQueryBuilder.monthPatternFor("1월드타워"), null)
    }

    @Test
    fun exactMonthTokensAndParticleFormsStillExpand() = runBlocking {
        put("mar", date = "2024, March/3월, 2024-03, 2024년")
        put("day", ocr = "3월 15일 행사")
        put("nov", date = "2024, November/11월, 2024-11, 2024년")
        for (q in listOf("3월", "03월", "3월에", "3월의")) {
            val r = uris(q)
            assertTrue(q, r.contains("mar"))
            assertTrue(q, r.contains("day"))
            assertFalse(q, r.contains("nov"))
        }
        assertTrue(uris("3월15일").contains("day"))
        assertTrue(uris("3월 15일").contains("day"))
        assertFalse(uris("3월15일").contains("mar"))
        assertTrue(SearchQueryBuilder.monthLikeVariants("3월15일").contains("3월 15일"))
    }

    // ---- MEDIUM 1 ----
    private fun vec(seed: Int) = FaceClustering.l2normalize(FloatArray(128) { Random(seed.toLong()).nextGaussian().toFloat() })

    @Test
    fun uncheckedMoveAlongFacesAreNotLearnedAsReject() = runBlocking {
        val fi = FaceIndex.get(ctx)
        val dao = db.faceDao()
        val src = dao.insertPerson(PersonEntity(name = "사람A", createdAt = 1))
        val tgt = dao.insertPerson(PersonEntity(name = "사람B", createdAt = 1))
        fun v(a: Float, b: Float, c: Float) = FaceClustering.l2normalize(floatArrayOf(a, b, c) + FloatArray(125))
        val e = v(1f, 0f, 0f); val t = v(0f, 1f, 0f); val alongEmb = v(0.1f, 0.99f, 0f)
        suspend fun f(uri: String, emb: FloatArray, p: Long, conf: Int) = dao.insertFace(
            FaceEntity(photoUri = uri, boxLeft = 0f, boxTop = 0f, boxRight = 0.2f, boxBottom = 0.2f,
                embedding = FaceClustering.toBytes(emb), personId = p, createdAt = 1, confirmed = conf, aligned = 1))
        f("s1", e, src, 1)
        val picked = f("s2", t, src, 0)
        val along = f("s3", alongEmb, src, 0)
        f("t1", t, tgt, 1)
        val plan = fi.planMove(picked, tgt)!!
        assertTrue(plan.moves.any { it.faceId == along })
        // "이것만 옮기기": the move-along face is left unchecked -> passed as excluded
        fi.applyMove(plan, excluded = setOf(along))
        assertEquals(tgt, dao.getFace(picked)!!.personId)
        assertEquals(src, dao.getFace(along)!!.personId)
        assertTrue("unchecked face must not be learned as '아님' for target", dao.getRejectsForPerson(tgt).none { it.faceId == along })
        assertTrue("picked face is learned as '아님' for source", dao.getRejectsForPerson(src).any { it.faceId == picked })
    }

    // ---- LOW: migration 10->11 rebuilds FTS ----
    @Test
    fun migration10To11RebuildsFtsIndex() = runBlocking {
        put("m1", ocr = "2024 제주 여행")
        val sdb0 = db.openHelper.writableDatabase
        // simulate v10: searchText not yet derived, and FTS stale for it
        sdb0.execSQL("UPDATE photos SET searchText = ''")
        val path = sdb0.path!!
        PhotoDatabase.closeInstance()
        android.database.sqlite.SQLiteDatabase.openDatabase(path, null, android.database.sqlite.SQLiteDatabase.OPEN_READWRITE).use { it.version = 10 }
        db = PhotoDatabase.getInstance(ctx)
        repo = com.photosearch.repository.PhotoRepository(db.photoDao(), ctx.contentResolver, com.photosearch.ml.TextRecognizer(), com.photosearch.ml.ObjectDetector(ctx), ctx)
        assertEquals(11, db.openHelper.writableDatabase.version)
        val c = db.openHelper.writableDatabase.query("SELECT COUNT(*) FROM photos_fts WHERE photos_fts MATCH '2024제주'")
        c.moveToFirst()
        assertEquals("FTS index must contain the rebuilt searchText", 1, c.getInt(0))
        c.close()
        assertTrue(uris("2024제주").contains("m1"))
    }

    // ---- LOW: restore reports failure when restored DB cannot be opened ----
    @Test
    fun openAfterRestoreReportsFailure() {
        assertTrue(PhotoDatabase.openAfterRestore(ctx))
        PhotoDatabase.closeInstance()
        val f = ctx.getDatabasePath("photo_search.db")
        File(f.path + "-wal").delete(); File(f.path + "-shm").delete()
        f.writeBytes(ByteArray(8192) { 0x5A })
        assertFalse(PhotoDatabase.openAfterRestore(ctx))
        PhotoDatabase.closeInstance()
    }

    // ---- LOW: backfill reads inside the transaction; result still correct ----
    @Test
    fun backfillInsideTransactionRebuildsSearchText() = runBlocking {
        val pDao = db.photoDao()
        for (i in 0 until 5) pDao.insertPhoto(PhotoEntity(contentUri = "b$i", dateModified = 1, size = 1, ocrText = "2024 제주 $i", phoneNumbers = "[]", tags = "[]",
            isBusinessCard = false, indexedAt = 1, searchText = ""))
        ctx.getSharedPreferences("indexing", Context.MODE_PRIVATE).edit().putInt("text_norm_backfill_version", 4).commit()
        TextNormalizer.applyToExisting(ctx, db)
        for (i in 0 until 5) assertTrue(pDao.getPhotoByUri("b$i")!!.searchText.contains("2024제주"))
        assertTrue(uris("2024제주").contains("b3"))
    }

    // ---- unmarked: People actions run off the main thread ----
    @Test
    fun peopleActionsAndDeleteRunOnBackgroundDispatchers() {
        val p = File("src/main/java/com/photosearch/ui/PeopleScreen.kt").readText()
        for (sig in listOf("fun rename(", "fun assignTo(", "fun merge(", "fun confirmFace(", "fun removeFace(", "fun forgetLearned(", "fun applyMove(")) {
            val line = p.lines().first { it.contains(sig) && it.contains("viewModelScope.launch") }
            assertTrue(sig, line.contains("Dispatchers.IO"))
        }
        val plan = p.lines().first { it.contains("suspend fun planMove(") }
        assertTrue(plan.contains("Dispatchers.Default"))
        assertTrue(p.contains("PEOPLE_PLAN_MOVE_FAILED"))
        assertTrue(p.contains("catch (e: kotlinx.coroutines.CancellationException) { throw e }"))
        val a = File("src/main/java/com/photosearch/media/PhotoActions.kt").readText()
        assertTrue(a.contains("Dispatchers.IO"))
    }
}
