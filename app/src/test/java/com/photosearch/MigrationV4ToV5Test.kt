package com.photosearch

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.sqlite.db.SupportSQLiteDatabase
import com.photosearch.data.PhotoDatabase
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MigrationV4ToV5Test {
    @Test
    fun addsConfirmedColumnKeepingFaces() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val f = ctx.getDatabasePath("m45.db"); f.parentFile?.mkdirs(); f.delete()
        val db = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(f, null)
        db.execSQL("CREATE TABLE IF NOT EXISTS `faces` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `photoUri` TEXT NOT NULL, `boxLeft` REAL NOT NULL, `boxTop` REAL NOT NULL, `boxRight` REAL NOT NULL, `boxBottom` REAL NOT NULL, `embedding` BLOB NOT NULL, `personId` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL)")
        db.execSQL("INSERT INTO faces (photoUri, boxLeft, boxTop, boxRight, boxBottom, embedding, personId, createdAt) VALUES ('u', 0, 0, 1, 1, x'00', 3, 1)")
        val helper = androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory().create(
            androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(ctx).name(null).callback(object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(1) {
                override fun onCreate(db: SupportSQLiteDatabase) {}
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
            }).build())
        db.close()
        // run the real migration on the file through a SupportSQLiteDatabase wrapper
        val sdb = androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory().create(
            androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(ctx).name("m45.db").callback(object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(1) {
                override fun onCreate(db: SupportSQLiteDatabase) {}
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
            }).build()).writableDatabase
        PhotoDatabase.MIGRATION_4_5.migrate(sdb)
        val c = sdb.query("SELECT COUNT(*), SUM(confirmed), MAX(personId) FROM faces")
        c.moveToFirst()
        assertEquals(1, c.getInt(0)); assertEquals(0, c.getInt(1)); assertEquals(3, c.getInt(2))
        c.close(); sdb.close(); helper.close()
    }
}
