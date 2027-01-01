package com.photosearch

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.photosearch.data.PhotoDatabase
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Builds a database exactly like v1.0.3 wrote it (8-column photos table, 4-column FTS4 with
 * Room's content-sync triggers, user_version=1), opens it through the real Room database class
 * (real MIGRATION_1_2 + Room's schema validation) and checks rows, search and new inserts.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MigrationV1ToV2Test {

    @org.junit.Before
    fun resetSingleton() {
        // PhotoDatabase caches one instance per JVM; tests need a fresh open of the file they just built.
        val f = PhotoDatabase.Companion::class.java.declaringClass.getDeclaredField("INSTANCE")
        f.isAccessible = true
        (f.get(null) as? PhotoDatabase)?.close()
        f.set(null, null)
    }

    private fun createV1Db(context: Context, rows: Int) {
        val f = context.getDatabasePath("photo_search.db")
        f.parentFile?.mkdirs(); f.delete()
        val db = SQLiteDatabase.openOrCreateDatabase(f, null)
        db.execSQL("CREATE TABLE IF NOT EXISTS `photos` (`contentUri` TEXT NOT NULL, `dateModified` INTEGER NOT NULL, `size` INTEGER NOT NULL, `ocrText` TEXT NOT NULL, `phoneNumbers` TEXT NOT NULL, `tags` TEXT NOT NULL, `isBusinessCard` INTEGER NOT NULL, `indexedAt` INTEGER NOT NULL, PRIMARY KEY(`contentUri`))")
        db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS `photos_fts` USING FTS4(`ocrText` TEXT NOT NULL, `phoneNumbers` TEXT NOT NULL, `tags` TEXT NOT NULL, content=`photos`)")
        db.execSQL("CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_photos_fts_BEFORE_UPDATE BEFORE UPDATE ON `photos` BEGIN DELETE FROM `photos_fts` WHERE `docid`=OLD.`rowid`; END")
        db.execSQL("CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_photos_fts_BEFORE_DELETE BEFORE DELETE ON `photos` BEGIN DELETE FROM `photos_fts` WHERE `docid`=OLD.`rowid`; END")
        db.execSQL("CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_photos_fts_AFTER_UPDATE AFTER UPDATE ON `photos` BEGIN INSERT INTO `photos_fts`(`docid`, `ocrText`, `phoneNumbers`, `tags`) VALUES (NEW.`rowid`, NEW.`ocrText`, NEW.`phoneNumbers`, NEW.`tags`); END")
        db.execSQL("CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_photos_fts_AFTER_INSERT AFTER INSERT ON `photos` BEGIN INSERT INTO `photos_fts`(`docid`, `ocrText`, `phoneNumbers`, `tags`) VALUES (NEW.`rowid`, NEW.`ocrText`, NEW.`phoneNumbers`, NEW.`tags`); END")
        db.execSQL("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)")
        db.execSQL("INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, 'v1-hash-not-checked')")
        for (i in 0 until rows) {
            db.execSQL("INSERT INTO photos VALUES(?,?,?,?,?,?,?,?)",
                arrayOf<Any>("content://media/$i", 1L, 1L, if (i % 2 == 0) "hello invoice $i" else "", "[]", if (i % 3 == 0) "[{\"label\":\"dog\",\"confidence\":0.9}]" else "[]", 0, 1L))
        }
        db.version = 1
        db.close()
    }

    @Test
    fun upgradeKeepsRowsSearchWorksAndNewColumnsAreSearchable() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        createV1Db(ctx, 300)
        val db = PhotoDatabase.getInstance(ctx)
        val dao = db.photoDao()

        assertEquals(300, dao.getIndexedCount().first())               // rows survived, no Room validation error
        assertEquals(300, dao.getAllPhotos().first().size)
        assertEquals(150, dao.searchPhotos("invoice").first().size)   // old FTS content searchable after rebuild

        val p = dao.getPhotoByUri("content://media/0")!!
        dao.insertPhoto(p.copy(locationTags = "London/런던", landmarkTags = "Eiffel Tower/에펠탑", indexedAt = 5L))
        assertEquals(1, dao.searchPhotos("Eiffel").first().size)       // new FTS columns + recreated triggers
        assertEquals(1, dao.searchPhotos("London").first().size)
        assertTrue(db.openHelper.writableDatabase.version == 11)
        assertEquals(0, dao.getRescannedCount().first())              // nothing had tags yet, whole queue still pending
        assertEquals(300, dao.getUrisNeedingRescan().size)
        db.close()
    }
}
