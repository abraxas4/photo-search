package com.photosearch

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.photosearch.data.PhotoDatabase
import com.photosearch.data.PhotoEntity
import com.photosearch.faces.FaceIndex
import com.photosearch.utils.DbBackup
import com.photosearch.utils.IndexPrefs
import com.photosearch.utils.Limits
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V1022FixesTest {
    private lateinit var ctx: Context
    private lateinit var db: PhotoDatabase
    private lateinit var repo: com.photosearch.repository.PhotoRepository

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

    private suspend fun put(uri: String, ocr: String = "", date: String = "", tags: String = "[]") {
        db.photoDao().insertPhoto(
            PhotoEntity(
                contentUri = uri, dateModified = 1, size = 1, ocrText = ocr, phoneNumbers = "[]", tags = tags,
                isBusinessCard = false, indexedAt = 1, dateTags = date,
                searchText = TextNormalizer.buildSearchText(ocr, "", "", "", date)
            )
        )
    }

    private suspend fun uris(q: String) = repo.searchPhotosOnce(q).map { it.contentUri }.toSet()

    // ---- MEDIUM 3 ----
    @Test
    fun englishSynonymCountersDoNotMatchDigitCounterText() = runBlocking {
        put("apple3", ocr = "사과 3개")
        put("water2", ocr = "생수 2병")
        put("coffee1", ocr = "커피 1잔")
        put("sales3", ocr = "매출 3배")
        put("dogtag", tags = """[{"label":"dog","confidence":0.9}]""")
        put("puppy", ocr = "강아지 사진")
        put("realbottle", ocr = "유리 병")
        assertFalse(uris("dog").contains("apple3"))
        assertFalse(uris("bottle").contains("water2"))
        assertFalse(uris("cup").contains("coffee1"))
        assertFalse(uris("boat").contains("sales3"))
        assertTrue(uris("dog").contains("dogtag"))
        assertTrue(uris("dog").contains("puppy"))
        assertTrue(uris("bottle").contains("realbottle"))
        assertFalse(TextNormalizer.buildSearchText("사과 3개", "", "", "", "").contains("3 개"))
        // spaced/unspaced digit-Hangul queries still both work
        put("spaced", ocr = "2024 제주 여행")
        put("joined", ocr = "2024제주 여행")
        for (q in listOf("2024 제주", "2024제주")) assertEquals(q, setOf("spaced", "joined"), uris(q))
    }

    // ---- LOW: month spelling variants ----
    @Test
    fun zeroPaddedMonthAndSpacedDayAreFound() = runBlocking {
        put("mar", date = "2024, March/3월, 2024-03, 2024년")
        put("day", ocr = "3월 15일 행사")
        put("nov", date = "2024, November/11월, 2024-11, 2024년")
        assertEquals(setOf("mar", "day"), uris("03월"))
        assertEquals(setOf("mar", "day"), uris("3월"))
        assertTrue(uris("3월15일").contains("day"))
        assertTrue(uris("3월 15일").contains("day"))
        assertFalse(uris("03월").contains("nov"))
    }

    // ---- MEDIUM 1: batched rebuild across several batches ----
    @Test
    fun batchedBackfillRebuildsAllRowsAcrossBatches() = runBlocking {
        val n = Limits.SEARCH_TEXT_REBUILD_BATCH_ROWS * 2 + 7
        val pDao = db.photoDao()
        for (i in 0 until n) {
            pDao.insertPhoto(PhotoEntity(contentUri = "b$i", dateModified = 1, size = 1, ocrText = "2024 제주 $i LG전자", phoneNumbers = "[]", tags = "[]",
                isBusinessCard = false, indexedAt = 1, searchText = ""))
        }
        ctx.getSharedPreferences("indexing", Context.MODE_PRIVATE).edit().putInt("text_norm_backfill_version", 4).commit()
        TextNormalizer.applyToExisting(ctx, db)
        var ok = 0
        for (i in 0 until n) {
            val r = pDao.getPhotoByUri("b$i")!!
            if (r.searchText.contains("2024제주") && r.searchText.contains("LG 전자") && r.ocrText == "2024 제주 $i LG전자") ok++
        }
        assertEquals(n, ok)
        assertEquals(5, ctx.getSharedPreferences("indexing", Context.MODE_PRIVATE).getInt("text_norm_backfill_version", 0))
    }

    @Test
    fun batchedMigration10To11RebuildsAllRowsAcrossBatches() {
        val n = Limits.SEARCH_TEXT_REBUILD_BATCH_ROWS * 2 + 3
        val sdb0 = db.openHelper.writableDatabase
        for (i in 0 until n) {
            sdb0.execSQL(
                "INSERT INTO photos (contentUri, dateModified, size, ocrText, phoneNumbers, tags, isBusinessCard, indexedAt, locationTags, dateTags, landmarkTags, rescanned, personNames, indexGen, searchText) " +
                    "VALUES ('m$i', 1, 1, '2024 제주 $i', '[]', '[]', 0, 1, '', '', '', 0, '', 0, '')"
            )
        }
        val path = sdb0.path!!
        PhotoDatabase.closeInstance()
        android.database.sqlite.SQLiteDatabase.openDatabase(path, null, android.database.sqlite.SQLiteDatabase.OPEN_READWRITE).use { it.version = 10 }
        db = PhotoDatabase.getInstance(ctx)
        val sdb = db.openHelper.writableDatabase
        assertEquals(11, sdb.version)
        val c = sdb.query("SELECT COUNT(*) FROM photos WHERE searchText LIKE '%2024제주%' AND ocrText LIKE '2024 제주 %'")
        c.moveToFirst()
        assertEquals(n, c.getInt(0))
        c.close()
    }

    // ---- MEDIUM 2: target gen not published while restore lock held ----
    @Test
    fun restoreTargetGenIsPublishedOnlyAfterUnlock() {
        val flow = IndexPrefs.targetFlow(ctx)
        val before = flow.value
        PhotoDatabase.beginRestore()
        IndexPrefs.syncAfterRestore(ctx, before + 5)
        assertEquals("target must not be published while restore lock is held", before, flow.value)
        PhotoDatabase.endRestore(notifyScreens = true)
        assertEquals(before + 5, flow.value)
    }

    @Test
    fun monthLikeVariantsCoverSpellings() {
        val v = SearchQueryBuilder.monthLikeVariants("03월")
        assertTrue(v.contains("3월"))
        val d = SearchQueryBuilder.monthLikeVariants("3월15일")
        assertTrue(d.contains("3월 15일"))
    }
}
