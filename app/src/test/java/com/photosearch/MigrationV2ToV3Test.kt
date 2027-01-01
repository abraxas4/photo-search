package com.photosearch

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.photosearch.data.PhotoDatabase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * v1.0.6-shaped database (version 2, FTS in Room's exact form) opened through the real v1.0.7 Room class:
 * rows survive, the new rescanned column is back-filled from existing tags, and progress persists per photo.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MigrationV2ToV3Test {

    @org.junit.Before
    fun resetSingleton() {
        // PhotoDatabase caches one instance per JVM; tests need a fresh open of the file they just built.
        val f = PhotoDatabase.Companion::class.java.declaringClass.getDeclaredField("INSTANCE")
        f.isAccessible = true
        (f.get(null) as? PhotoDatabase)?.close()
        f.set(null, null)
    }

    private fun createV2Db(context: Context) {
        val f = context.getDatabasePath("photo_search.db")
        f.parentFile?.mkdirs(); f.delete()
        val db = SQLiteDatabase.openOrCreateDatabase(f, null)
        db.execSQL("CREATE TABLE IF NOT EXISTS `photos` (`contentUri` TEXT NOT NULL, `dateModified` INTEGER NOT NULL, `size` INTEGER NOT NULL, `ocrText` TEXT NOT NULL, `phoneNumbers` TEXT NOT NULL, `tags` TEXT NOT NULL, `isBusinessCard` INTEGER NOT NULL, `indexedAt` INTEGER NOT NULL, `locationTags` TEXT NOT NULL, `dateTags` TEXT NOT NULL, `latitude` REAL, `longitude` REAL, `dateTaken` INTEGER, `landmarkTags` TEXT NOT NULL, PRIMARY KEY(`contentUri`))")
        db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS `photos_fts` USING FTS4(`ocrText` TEXT NOT NULL, `phoneNumbers` TEXT NOT NULL, `tags` TEXT NOT NULL, `locationTags` TEXT NOT NULL, `dateTags` TEXT NOT NULL, `landmarkTags` TEXT NOT NULL, content=`photos`)")
        for (ev in listOf("BEFORE UPDATE", "BEFORE DELETE")) {
            db.execSQL("CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_photos_fts_${ev.replace(' ', '_')} $ev ON `photos` BEGIN DELETE FROM `photos_fts` WHERE `docid`=OLD.`rowid`; END")
        }
        for (ev in listOf("AFTER UPDATE", "AFTER INSERT")) {
            db.execSQL("CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_photos_fts_${ev.replace(' ', '_')} $ev ON `photos` BEGIN INSERT INTO `photos_fts`(`docid`, `ocrText`, `phoneNumbers`, `tags`, `locationTags`, `dateTags`, `landmarkTags`) VALUES (NEW.`rowid`, NEW.`ocrText`, NEW.`phoneNumbers`, NEW.`tags`, NEW.`locationTags`, NEW.`dateTags`, NEW.`landmarkTags`); END")
        }
        db.execSQL("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)")
        db.execSQL("INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, 'd41f7ea1d79f4776def2f62e8a6a90bc')")
        for (i in 0 until 100) {
            // 0..29 already re-scanned by v1.0.6 (have a place tag); 30..59 only a date tag; 60..99 nothing yet
            val loc = if (i < 30) "Seoul/서울, South Korea/대한민국" else ""
            val date = if (i in 30..59) "2024, December" else ""
            db.execSQL("INSERT INTO photos VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                arrayOf<Any?>("content://media/$i", 1L, 1L, "invoice $i", "[]", "[]", 0, 1000L + i, loc, date, null, null, null, ""))
        }
        db.version = 2
        db.close()
    }

    @Test
    fun upgradeBackfillsRescannedAndProgressPersistsPerPhoto() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        createV2Db(ctx)
        val db = PhotoDatabase.getInstance(ctx)
        val dao = db.photoDao()

        assertEquals(100, dao.getIndexedCount().first())
        assertEquals(60, dao.getRescannedCount().first())
        val queue = dao.getUrisNeedingRescan()
        assertEquals(40, queue.size)
        assertEquals("content://media/99", queue.first())               // newest first
        assertEquals(100, dao.getAllUris().size)
        assertEquals(100, dao.searchPhotos("invoice").first().size)     // FTS intact after the column was added

        // one photo finished by the worker -> persisted -> a "restart" (queue re-read) no longer contains it
        val p = dao.getPhotoByUri("content://media/99")!!
        dao.insertPhoto(p.copy(locationTags = "Busan/부산", rescanned = 1))
        assertEquals(61, dao.getRescannedCount().first())
        assertEquals(39, dao.getUrisNeedingRescan().size)
        assertEquals(1, dao.searchPhotos("Busan").first().size)
        assertTrue(db.openHelper.writableDatabase.version == 11)
        db.close()
    }
}
