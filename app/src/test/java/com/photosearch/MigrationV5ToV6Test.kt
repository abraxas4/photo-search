package com.photosearch

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.photosearch.data.PhotoDatabase
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MigrationV5ToV6Test {
    @Test
    fun addsRejectsAlignedAndUnsortedKeepingFacesAndPeople() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val f = ctx.getDatabasePath("m56.db"); f.parentFile?.mkdirs(); f.delete()
        val db = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(f, null)
        db.execSQL("CREATE TABLE IF NOT EXISTS `faces` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `photoUri` TEXT NOT NULL, `boxLeft` REAL NOT NULL, `boxTop` REAL NOT NULL, `boxRight` REAL NOT NULL, `boxBottom` REAL NOT NULL, `embedding` BLOB NOT NULL, `personId` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `confirmed` INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `persons` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT, `createdAt` INTEGER NOT NULL)")
        db.execSQL("INSERT INTO persons (id, name, createdAt) VALUES (3, '동휘', 1)")
        db.execSQL("INSERT INTO faces (photoUri, boxLeft, boxTop, boxRight, boxBottom, embedding, personId, createdAt, confirmed) VALUES ('u', 0, 0, 1, 1, x'00', 3, 1, 1)")
        db.close()
        val sdb = androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory().create(
            androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(ctx).name("m56.db").callback(object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(1) {
                override fun onCreate(db: SupportSQLiteDatabase) {}
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
            }).build()).writableDatabase
        PhotoDatabase.MIGRATION_5_6.migrate(sdb)
        val c = sdb.query("SELECT COUNT(*), SUM(confirmed), SUM(aligned), MAX(personId) FROM faces")
        c.moveToFirst()
        assertEquals(1, c.getInt(0)); assertEquals(1, c.getInt(1)); assertEquals(1, c.getInt(2)); assertEquals(3, c.getInt(3))
        c.close()
        val p = sdb.query("SELECT name, unsorted FROM persons WHERE id = 3")
        p.moveToFirst()
        assertEquals("동휘", p.getString(0)); assertEquals(0, p.getInt(1))
        p.close()
        sdb.execSQL("INSERT INTO face_rejects (personId, faceId, embedding, createdAt) VALUES (3, 1, x'00', 1)")
        val r = sdb.query("SELECT COUNT(*) FROM face_rejects WHERE personId = 3")
        r.moveToFirst(); assertEquals(1, r.getInt(0)); r.close()
        sdb.close()
    }
}
