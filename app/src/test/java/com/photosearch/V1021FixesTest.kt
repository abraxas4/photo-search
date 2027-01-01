package com.photosearch

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.photosearch.data.PhotoDatabase
import com.photosearch.data.PhotoEntity
import com.photosearch.faces.FaceIndex
import com.photosearch.ui.MainViewModel
import com.photosearch.utils.DbBackup
import com.photosearch.utils.SearchQueryBuilder
import com.photosearch.utils.TextNormalizer
import kotlinx.coroutines.cancel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V1021FixesTest {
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

    // ---- HIGH 1: main list loads after repository init ----

    @Test
    fun mainListLoadsWhenPermissionCheckFinishesBeforeRepositoryInit() = runBlocking {
        put("p1", ocr = "hello")
        put("p2", ocr = "world")
        try {
            androidx.work.WorkManager.initialize(ctx, androidx.work.Configuration.Builder().build())
        } catch (_: Throwable) {
        }
        val vm = MainViewModel(ctx as Application)
        // permission result arrives immediately, before the background DB init has published the repository
        vm.setStoragePermissionGranted(true, true)
        val deadline = System.currentTimeMillis() + 20000
        while (vm.uiState.value.photos.size < 2 && System.currentTimeMillis() < deadline) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            delay(50)
        }
        shadowOf(android.os.Looper.getMainLooper()).idle()
        androidx.work.WorkManager.getInstance(ctx).cancelAllWork().result.get()
        vm.viewModelScope.cancel()
        assertEquals(setOf("p1", "p2"), vm.uiState.value.photos.map { it.contentUri }.toSet())
    }

    // ---- HIGH 2: digit + space + Hangul ----

    @Test
    fun digitSpaceHangulQueryIsNotGluedAndBothFormsMatch() = runBlocking {
        assertEquals("2024 제주", TextNormalizer.normalizeQuery("2024 제주"))
        assertEquals("2024 강아지", TextNormalizer.normalizeQuery("2024 강아지"))
        assertEquals("02-123-4567 홍길동", TextNormalizer.normalizeQuery("02-123-4567 홍길동"))
        assertEquals("iPhone 15 프로", TextNormalizer.normalizeQuery("iPhone 15 프로"))
        assertEquals("3월", TextNormalizer.normalizeQuery("3 월"))
        assertEquals("2024년", TextNormalizer.normalizeQuery("2024 년"))
        assertEquals(2, SearchQueryBuilder.build("2024 제주").termGroups.size)

        put("spaced", ocr = "2024 제주 여행")
        put("joined", ocr = "2024제주 여행 사진")
        put("dog", ocr = "2024 강아지")
        put("card", ocr = "02-123-4567 홍길동 명함")
        put("phone", ocr = "iPhone 15 프로 후기")
        for (q in listOf("2024 제주", "2024제주", "제주 2024")) assertEquals(q, setOf("spaced", "joined"), uris(q))
        assertEquals(setOf("dog"), uris("2024 강아지"))
        assertEquals(setOf("card"), uris("02-123-4567 홍길동"))
        assertEquals(setOf("phone"), uris("iPhone 15 프로"))
    }

    @Test
    fun backfillV4NeverChangesStoredOcrText() = runBlocking {
        val pDao = db.photoDao()
        pDao.insertPhoto(PhotoEntity(contentUri = "card", dateModified = 1, size = 1, ocrText = "02-123-4567 홍길동", phoneNumbers = "[]", tags = "[]",
            isBusinessCard = true, indexedAt = 1))
        pDao.insertPhoto(PhotoEntity(contentUri = "j", dateModified = 1, size = 1, ocrText = "2024제주 여행", phoneNumbers = "[]", tags = "[]",
            isBusinessCard = false, indexedAt = 1))
        pDao.insertPhoto(PhotoEntity(contentUri = "v19", dateModified = 1, size = 1, ocrText = "3 층 안내", phoneNumbers = "[]", tags = "[]",
            isBusinessCard = false, indexedAt = 1, dateTags = "2024, March/3 월"))
        ctx.getSharedPreferences("indexing", Context.MODE_PRIVATE).edit().putInt("text_norm_backfill_version", 2).commit()
        TextNormalizer.applyToExisting(ctx, db)
        assertEquals("02-123-4567 홍길동", pDao.getPhotoByUri("card")!!.ocrText)
        assertEquals("2024제주 여행", pDao.getPhotoByUri("j")!!.ocrText)
        assertEquals("3 층 안내", pDao.getPhotoByUri("v19")!!.ocrText)
        assertEquals("2024, March/3 월, 2024년", pDao.getPhotoByUri("v19")!!.dateTags)
        assertEquals(setOf("card"), uris("02-123-4567 홍길동"))
        assertEquals(setOf("j"), uris("2024 제주"))
        assertEquals(setOf("v19"), uris("3층"))
        assertEquals(setOf("v19"), uris("3월"))
    }

    @Test
    fun migration10To11RebuildsSearchTextAndKeepsStoredText() {
        // simulate a v10 DB file: create current, then set user_version back to 10 with old searchText
        val path = db.openHelper.writableDatabase.path!!
        db.openHelper.writableDatabase.execSQL(
            "INSERT INTO photos (contentUri, dateModified, size, ocrText, phoneNumbers, tags, isBusinessCard, indexedAt, locationTags, dateTags, landmarkTags, rescanned, personNames, indexGen, searchText) " +
                "VALUES ('m', 1, 1, '2024제주 여행', '[]', '[]', 0, 1, '', '', '', 0, '', 0, '2024제주 여행')"
        )
        PhotoDatabase.closeInstance()
        android.database.sqlite.SQLiteDatabase.openDatabase(path, null, android.database.sqlite.SQLiteDatabase.OPEN_READWRITE).use { it.version = 10 }
        db = PhotoDatabase.getInstance(ctx)
        val sdb = db.openHelper.writableDatabase
        assertEquals(11, sdb.version)
        sdb.query("SELECT ocrText, searchText FROM photos WHERE contentUri = 'm'").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("2024제주 여행", c.getString(0))
            // v1.0.22: the spaced digit-Hangul form is no longer derived (it caused dog -> "3개" matches).
            assertFalse(c.getString(1).contains("2024 제주"))
        }
        runBlocking { assertEquals(setOf("m"), uris("2024 제주")) }
    }

    // ---- MEDIUM 3: month search ----

    @Test
    fun monthSearchFindsAttachedAndZeroPaddedMonthsButNotOtherMonths() = runBlocking {
        put("ocr", ocr = "2024년3월15일 행사")
        put("zero", ocr = "03월 정기 모임")
        put("tag", date = "2024, March/3월, 2024-03, 2024년")
        put("nov", date = "2024, November/11월, 2024-11, 2024년")
        put("jan", date = "2024, January/1월, 2024-01, 2024년")
        put("thirteen", ocr = "13월의 행사")
        assertEquals(setOf("ocr", "zero", "tag"), uris("3월"))
        assertEquals(setOf("jan"), uris("1월"))
        assertEquals(setOf("jan"), uris("1월에"))
        assertEquals(setOf("nov"), uris("11월"))
        assertFalse(uris("1월에").contains("nov"))
    }
}
