package com.photosearch

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.photosearch.data.PhotoDatabase
import com.photosearch.utils.DbBackup
import org.junit.Assert.assertEquals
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
    fun migration6to7And7to8PreserveFacesAndBackfillProvenance() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ctx.getDatabasePath("m678.db").delete()
        val db = ctx.openOrCreateDatabase("m678.db", Context.MODE_PRIVATE, null)
        db.execSQL("CREATE TABLE IF NOT EXISTS `persons` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT, `createdAt` INTEGER NOT NULL, `unsorted` INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `faces` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `photoUri` TEXT NOT NULL, `boxLeft` REAL NOT NULL, `boxTop` REAL NOT NULL, `boxRight` REAL NOT NULL, `boxBottom` REAL NOT NULL, `embedding` BLOB NOT NULL, `personId` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `confirmed` INTEGER NOT NULL DEFAULT 0, `aligned` INTEGER NOT NULL DEFAULT 1)")
        db.execSQL("INSERT INTO persons (id, name, createdAt, unsorted) VALUES (1, '문준', 10, 0)")
        db.execSQL("INSERT INTO faces (id, photoUri, boxLeft, boxTop, boxRight, boxBottom, embedding, personId, createdAt, confirmed, aligned) VALUES (10, 'u1', 0.1, 0.2, 0.3, 0.4, x'00', 1, 100, 1, 1)")
        db.execSQL("INSERT INTO faces (id, photoUri, boxLeft, boxTop, boxRight, boxBottom, embedding, personId, createdAt, confirmed, aligned) VALUES (11, 'u2', 0.5, 0.6, 0.7, 0.8, x'00', 1, 101, 0, 1)")
        db.close()

        val sdb = androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory().create(
            androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(ctx).name("m678.db").callback(object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(6) {
                override fun onCreate(db: SupportSQLiteDatabase) {}
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
            }).build()
        ).writableDatabase

        PhotoDatabase.MIGRATION_6_7.migrate(sdb)
        PhotoDatabase.MIGRATION_7_8.migrate(sdb)

        val c = sdb.query("SELECT faceId, personId, source, path, photoUri, boxLeft FROM face_assignments ORDER BY faceId")
        assertEquals(2, c.count)
        c.moveToFirst()
        assertEquals(10L, c.getLong(0))
        assertEquals(1L, c.getLong(1))
        assertEquals("legacy_confirmed", c.getString(2))
        assertEquals("MIGRATED", c.getString(3))
        assertEquals("u1", c.getString(4))
        assertEquals(0.1f, c.getFloat(5), 0.001f)
        c.moveToNext()
        assertEquals(11L, c.getLong(0))
        assertEquals(1L, c.getLong(1))
        assertEquals("unknown", c.getString(2))
        assertEquals("MIGRATED", c.getString(3))
        assertEquals("u2", c.getString(4))
        c.close()
        sdb.close()
    }

    @Test
    fun dbBackupIsWalSafeVerifiesAndRestores() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "wal_backup_test.db"
        val dbFile = ctx.getDatabasePath(dbName)
        dbFile.delete()
        File(dbFile.path + "-wal").delete()
        File(dbFile.path + "-shm").delete()
        File(ctx.filesDir, DbBackup.BACKUP_DIR).deleteRecursively()

        val db = ctx.openOrCreateDatabase(dbName, Context.MODE_PRIVATE, null)
        db.enableWriteAheadLogging()
        db.version = 6
        db.execSQL("CREATE TABLE faces (id INTEGER PRIMARY KEY, name TEXT)")
        for (i in 1..25) {
            db.execSQL("INSERT INTO faces (id, name) VALUES ($i, 'face_$i')")
        }
        db.close()

        val res = DbBackup.backupBeforeMigrationIfNeeded(ctx, 8, dbName)
        assertTrue("expected Success, got $res", res is DbBackup.BackupResult.Success)
        val ok = res as DbBackup.BackupResult.Success
        assertTrue(ok.file.exists())
        assertEquals(6, ok.userVersion)
        assertEquals(25, ok.faceCount)
        assertTrue(ok.file.name.contains("pre_migration_v6_to_v8"))

        // Mutate live DB, then restore from backup and confirm 25 rows are back
        val db2 = ctx.openOrCreateDatabase(dbName, Context.MODE_PRIVATE, null)
        db2.execSQL("DELETE FROM faces")
        db2.close()

        assertTrue(DbBackup.restoreBackup(ctx, ok.file, dbName))
        val db3 = ctx.openOrCreateDatabase(dbName, Context.MODE_PRIVATE, null)
        val count = db3.rawQuery("SELECT COUNT(*) FROM faces", null).use { c -> c.moveToFirst(); c.getInt(0) }
        db3.close()
        assertEquals(25, count)
    }

    @Test
    fun dbBackupSkipsVersionZeroEmptyDatabase() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "v0_empty_test.db"
        ctx.getDatabasePath(dbName).delete()
        val db = ctx.openOrCreateDatabase(dbName, Context.MODE_PRIVATE, null)
        db.version = 0
        db.close()

        val res = DbBackup.backupBeforeMigrationIfNeeded(ctx, 8, dbName)
        assertTrue("expected NotNeeded for v0 DB, got $res", res is DbBackup.BackupResult.NotNeeded)
    }

    @Test
    fun dbBackupDoesNotDeleteCorruptOriginalDatabase() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "corrupt_test.db"
        val dbFile = ctx.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()
        dbFile.writeBytes("NOT A VALID SQLITE DATABASE HEADER AT ALL 1234567890".toByteArray())

        val res = DbBackup.backupBeforeMigrationIfNeeded(ctx, 8, dbName)
        assertTrue("expected Failed on corrupt DB, got $res", res is DbBackup.BackupResult.Failed)
        assertTrue("corrupt original DB file must NEVER be deleted", dbFile.exists())
        dbFile.delete()
    }
}
