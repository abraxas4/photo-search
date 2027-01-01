package com.photosearch

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.photosearch.data.PhotoDatabase
import com.photosearch.utils.DbBackup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MigrationV6ToV7Test {
    @Test
    fun migration6to7CreatesFaceAssignmentsAndSeedsExistingFaces() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ctx.getDatabasePath("m67.db").delete()
        val db = ctx.openOrCreateDatabase("m67.db", Context.MODE_PRIVATE, null)
        db.execSQL("CREATE TABLE IF NOT EXISTS `persons` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT, `createdAt` INTEGER NOT NULL, `unsorted` INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `faces` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `photoUri` TEXT NOT NULL, `boxLeft` REAL NOT NULL, `boxTop` REAL NOT NULL, `boxRight` REAL NOT NULL, `boxBottom` REAL NOT NULL, `embedding` BLOB NOT NULL, `personId` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `confirmed` INTEGER NOT NULL DEFAULT 0, `aligned` INTEGER NOT NULL DEFAULT 1)")
        db.execSQL("INSERT INTO persons (id, name, createdAt, unsorted) VALUES (1, '문준', 10, 0)")
        db.execSQL("INSERT INTO faces (id, photoUri, boxLeft, boxTop, boxRight, boxBottom, embedding, personId, createdAt, confirmed, aligned) VALUES (10, 'u1', 0, 0, 1, 1, x'00', 1, 100, 1, 1)")
        db.execSQL("INSERT INTO faces (id, photoUri, boxLeft, boxTop, boxRight, boxBottom, embedding, personId, createdAt, confirmed, aligned) VALUES (11, 'u2', 0, 0, 1, 1, x'00', 1, 101, 0, 1)")
        db.close()

        val sdb = androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory().create(
            androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(ctx).name("m67.db").callback(object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(6) {
                override fun onCreate(db: SupportSQLiteDatabase) {}
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
            }).build()
        ).writableDatabase

        PhotoDatabase.MIGRATION_6_7.migrate(sdb)

        val c = sdb.query("SELECT faceId, personId, source, path FROM face_assignments ORDER BY faceId")
        assertEquals(2, c.count)
        c.moveToFirst()
        assertEquals(10L, c.getLong(0)); assertEquals(1L, c.getLong(1)); assertEquals("manual", c.getString(2)); assertEquals("MIGRATED", c.getString(3))
        c.moveToNext()
        assertEquals(11L, c.getLong(0)); assertEquals(1L, c.getLong(1)); assertEquals("unknown", c.getString(2)); assertEquals("MIGRATED", c.getString(3))
        c.close()
        sdb.close()
    }

    @Test
    fun dbBackupCopiesPreMigrationDatabase() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbFile = ctx.getDatabasePath("photo_search.db")
        dbFile.delete()
        File(ctx.filesDir, "db_backups").deleteRecursively()
        val db = ctx.openOrCreateDatabase("photo_search.db", Context.MODE_PRIVATE, null)
        db.version = 6
        db.execSQL("CREATE TABLE t (id INTEGER)")
        db.close()

        val backedUp = DbBackup.backupBeforeMigrationIfNeeded(ctx, 7)
        assertNotNull(backedUp)
        assertTrue(backedUp!!.exists())
        assertTrue(backedUp.length() > 0L)
        assertTrue(backedUp.name.contains("pre_migration_v6_to_v7"))
    }
}
