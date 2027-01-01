package com.photosearch

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.photosearch.data.FaceEntity
import com.photosearch.data.PersonEntity
import com.photosearch.data.PhotoDatabase
import com.photosearch.faces.FaceClustering
import com.photosearch.faces.FaceIndex
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** v1.0.7 database (version 3) opened by v1.0.8: rows kept, FTS rebuilt with personNames, people search works. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MigrationV3ToV4Test {

    @Before
    fun resetSingletons() {
        for ((cls, field) in listOf(PhotoDatabase::class.java to "INSTANCE", FaceIndex::class.java to "instance")) {
            val f = cls.getDeclaredField(field); f.isAccessible = true
            (f.get(null) as? PhotoDatabase)?.close()
            f.set(null, null)
        }
    }

    private fun createV3Db(context: Context) {
        val f = context.getDatabasePath("photo_search.db")
        f.parentFile?.mkdirs(); f.delete()
        val db = SQLiteDatabase.openOrCreateDatabase(f, null)
        db.execSQL("CREATE TABLE IF NOT EXISTS `photos` (`contentUri` TEXT NOT NULL, `dateModified` INTEGER NOT NULL, `size` INTEGER NOT NULL, `ocrText` TEXT NOT NULL, `phoneNumbers` TEXT NOT NULL, `tags` TEXT NOT NULL, `isBusinessCard` INTEGER NOT NULL, `indexedAt` INTEGER NOT NULL, `locationTags` TEXT NOT NULL, `dateTags` TEXT NOT NULL, `latitude` REAL, `longitude` REAL, `dateTaken` INTEGER, `landmarkTags` TEXT NOT NULL, `rescanned` INTEGER NOT NULL, PRIMARY KEY(`contentUri`))")
        db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS `photos_fts` USING FTS4(`ocrText` TEXT NOT NULL, `phoneNumbers` TEXT NOT NULL, `tags` TEXT NOT NULL, `locationTags` TEXT NOT NULL, `dateTags` TEXT NOT NULL, `landmarkTags` TEXT NOT NULL, content=`photos`)")
        val cols = "`ocrText`, `phoneNumbers`, `tags`, `locationTags`, `dateTags`, `landmarkTags`"
        val newCols = "NEW.`ocrText`, NEW.`phoneNumbers`, NEW.`tags`, NEW.`locationTags`, NEW.`dateTags`, NEW.`landmarkTags`"
        db.execSQL("CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_photos_fts_BEFORE_UPDATE BEFORE UPDATE ON `photos` BEGIN DELETE FROM `photos_fts` WHERE `docid`=OLD.`rowid`; END")
        db.execSQL("CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_photos_fts_BEFORE_DELETE BEFORE DELETE ON `photos` BEGIN DELETE FROM `photos_fts` WHERE `docid`=OLD.`rowid`; END")
        db.execSQL("CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_photos_fts_AFTER_UPDATE AFTER UPDATE ON `photos` BEGIN INSERT INTO `photos_fts`(`docid`, $cols) VALUES (NEW.`rowid`, $newCols); END")
        db.execSQL("CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_photos_fts_AFTER_INSERT AFTER INSERT ON `photos` BEGIN INSERT INTO `photos_fts`(`docid`, $cols) VALUES (NEW.`rowid`, $newCols); END")
        db.execSQL("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)")
        db.execSQL("INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, 'v3')")
        for (i in 0 until 50) {
            db.execSQL("INSERT INTO photos VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                arrayOf<Any?>("content://media/$i", 1L, 1L, "receipt $i", "[]", "[]", 0, 1000L + i, if (i < 10) "Seoul/서울" else "", "", null, null, null, "", if (i < 10) 1 else 0))
        }
        db.version = 3
        db.close()
    }

    private fun emb(seed: Int) = FaceClustering.l2normalize(FloatArray(128) { ((it * 31 + seed * 17) % 13 - 6).toFloat() })

    @Test
    fun upgradeThenNameMergeRemoveAreSearchable() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        createV3Db(ctx)
        val db = PhotoDatabase.getInstance(ctx)
        val dao = db.photoDao()
        val faces = db.faceDao()

        assertEquals(50, dao.getIndexedCount().first())
        assertEquals(10, dao.getRescannedCount().first())                  // v1.0.7 progress kept
        assertEquals(50, dao.searchPhotos("receipt").first().size)          // old FTS content searchable
        assertEquals(10, dao.searchPhotos("Seoul").first().size)
        assertEquals(50, dao.getUrisBelowGen(1).size)                       // full re-index queue = all photos
        assertEquals(11, db.openHelper.writableDatabase.version)

        // two clusters of the same child (e.g. different ages) in photos 0..2 and 3..4, one other person in 5
        val a = faces.insertPerson(PersonEntity(createdAt = 1))
        val b = faces.insertPerson(PersonEntity(createdAt = 1))
        val c = faces.insertPerson(PersonEntity(createdAt = 1))
        for (i in 0..2) faces.insertFace(FaceEntity(photoUri = "content://media/$i", boxLeft = 0f, boxTop = 0f, boxRight = .5f, boxBottom = .5f, embedding = FaceClustering.toBytes(emb(1)), personId = a, createdAt = 1))
        for (i in 3..4) faces.insertFace(FaceEntity(photoUri = "content://media/$i", boxLeft = 0f, boxTop = 0f, boxRight = .5f, boxBottom = .5f, embedding = FaceClustering.toBytes(emb(2)), personId = b, createdAt = 1))
        val wrong = faces.insertFace(FaceEntity(photoUri = "content://media/5", boxLeft = 0f, boxTop = 0f, boxRight = .5f, boxBottom = .5f, embedding = FaceClustering.toBytes(emb(3)), personId = a, createdAt = 1))
        faces.insertFace(FaceEntity(photoUri = "content://media/6", boxLeft = 0f, boxTop = 0f, boxRight = .5f, boxBottom = .5f, embedding = FaceClustering.toBytes(emb(4)), personId = c, createdAt = 1))

        val fi = FaceIndex.get(ctx)
        assertEquals(a, fi.rename(a, " 동휘 "))
        assertEquals(4, dao.searchPhotos("동휘").first().size)               // photos 0,1,2 + the wrong face's photo 5
        fi.removeFace(wrong)                                                 // "not this person"
        assertEquals(3, dao.searchPhotos("동휘").first().size)
        assertEquals(a, fi.rename(b, "동휘"))                                 // same name -> merged into a
        assertEquals(5, dao.searchPhotos("동휘").first().size)
        fi.rename(c, "다미")
        assertEquals(1, dao.searchPhotos("다미").first().size)
        fi.merge(c, a)                                                       // explicit merge keeps the target's name
        assertEquals(6, dao.searchPhotos("동휘").first().size)
        assertEquals(0, dao.searchPhotos("다미").first().size)
        val people = faces.observePeople().first()
        assertEquals("biggest first", a, people.first().id)
        assertEquals(6, people.first().photoCount)
        assertTrue(people.none { it.id == b || it.id == c })

        // An unnamed cluster with MORE photos still sorts below every named person
        val big = faces.insertPerson(PersonEntity(createdAt = 1))
        for (i in 10..19) faces.insertFace(FaceEntity(photoUri = "content://media/$i", boxLeft = 0f, boxTop = 0f, boxRight = .5f, boxBottom = .5f, embedding = FaceClustering.toBytes(emb(9)), personId = big, createdAt = 1))
        val d = faces.insertPerson(PersonEntity(createdAt = 1))
        faces.insertFace(FaceEntity(photoUri = "content://media/30", boxLeft = 0f, boxTop = 0f, boxRight = .5f, boxBottom = .5f, embedding = FaceClustering.toBytes(emb(8)), personId = d, createdAt = 1))
        fi.rename(d, "문준")
        val ordered = faces.observePeople().first()
        // named (biggest first), then unnamed (biggest first; the 1-photo cluster from "빼기" is last)
        assertEquals(listOf(a, d, big), ordered.take(3).map { it.id })
        assertEquals(listOf("동휘", "문준", null, null), ordered.map { it.name })
        assertEquals(listOf(6, 1, 10, 1), ordered.map { it.photoCount })
        db.close()
    }
}
