package com.photosearch.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [PhotoEntity::class, PhotoFtsEntity::class],
    version = 3,
    exportSchema = true
)
abstract class PhotoDatabase : RoomDatabase() {
    
    abstract fun photoDao(): PhotoDao
    
    companion object {
        @Volatile
        private var INSTANCE: PhotoDatabase? = null
        
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(database: SupportSQLiteDatabase) {
                com.photosearch.utils.AppLogger.i("PhotoDatabase", "===== MIGRATION 1->2 STARTED =====")
                
                // Count existing rows
                val cursor = database.query("SELECT COUNT(*) FROM photos")
                cursor.moveToFirst()
                val existingCount = cursor.getInt(0)
                cursor.close()
                com.photosearch.utils.AppLogger.i("PhotoDatabase", "Migrating $existingCount existing photos")
                
                // Add new columns to photos table
                database.execSQL("ALTER TABLE photos ADD COLUMN locationTags TEXT NOT NULL DEFAULT ''")
                database.execSQL("ALTER TABLE photos ADD COLUMN dateTags TEXT NOT NULL DEFAULT ''")
                database.execSQL("ALTER TABLE photos ADD COLUMN latitude REAL")
                database.execSQL("ALTER TABLE photos ADD COLUMN longitude REAL")
                database.execSQL("ALTER TABLE photos ADD COLUMN dateTaken INTEGER")
                database.execSQL("ALTER TABLE photos ADD COLUMN landmarkTags TEXT NOT NULL DEFAULT ''")
                
                com.photosearch.utils.AppLogger.i("PhotoDatabase", "Added new columns to photos table")
                
                // Rebuild the FTS table so it matches EXACTLY what Room expects for schema v2
                // (app/schemas/.../2.json). Room compares the FTS options string literally:
                // it expects content=`photos` (backticks); content='photos' (quotes) is a different
                // string and makes Room reject the whole migration (v1.0.5 bug: migration looped,
                // photo list stayed empty). So the table is created with Room's own SQL, not renamed.
                //
                // The content-sync triggers from v1.0.3 reference photos_fts with only 4 columns, and
                // newer SQLite refuses DROP+RENAME while triggers point at a missing table, so drop
                // them first and recreate the v2 versions (all 6 columns) afterwards.
                for (t in listOf("BEFORE_UPDATE", "BEFORE_DELETE", "AFTER_UPDATE", "AFTER_INSERT")) {
                    database.execSQL("DROP TRIGGER IF EXISTS room_fts_content_sync_photos_fts_$t")
                }
                database.execSQL("DROP TABLE IF EXISTS photos_fts_new")
                database.execSQL("DROP TABLE IF EXISTS photos_fts")
                database.execSQL(
                    "CREATE VIRTUAL TABLE IF NOT EXISTS `photos_fts` USING FTS4(" +
                        "`ocrText` TEXT NOT NULL, `phoneNumbers` TEXT NOT NULL, `tags` TEXT NOT NULL, " +
                        "`locationTags` TEXT NOT NULL, `dateTags` TEXT NOT NULL, `landmarkTags` TEXT NOT NULL, " +
                        "content=`photos`)"
                )
                // External-content FTS: rebuild the index from the photos table (all rows, all 6 columns)
                database.execSQL("INSERT INTO photos_fts(photos_fts) VALUES('rebuild')")
                val cols = "`ocrText`, `phoneNumbers`, `tags`, `locationTags`, `dateTags`, `landmarkTags`"
                val newCols = "NEW.`ocrText`, NEW.`phoneNumbers`, NEW.`tags`, NEW.`locationTags`, NEW.`dateTags`, NEW.`landmarkTags`"
                database.execSQL("CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_photos_fts_BEFORE_UPDATE BEFORE UPDATE ON `photos` BEGIN DELETE FROM `photos_fts` WHERE `docid`=OLD.`rowid`; END")
                database.execSQL("CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_photos_fts_BEFORE_DELETE BEFORE DELETE ON `photos` BEGIN DELETE FROM `photos_fts` WHERE `docid`=OLD.`rowid`; END")
                database.execSQL("CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_photos_fts_AFTER_UPDATE AFTER UPDATE ON `photos` BEGIN INSERT INTO `photos_fts`(`docid`, $cols) VALUES (NEW.`rowid`, $newCols); END")
                database.execSQL("CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_photos_fts_AFTER_INSERT AFTER INSERT ON `photos` BEGIN INSERT INTO `photos_fts`(`docid`, $cols) VALUES (NEW.`rowid`, $newCols); END")

                com.photosearch.utils.AppLogger.i("PhotoDatabase", "Rebuilt FTS table with new columns (Room-exact definition, triggers recreated)")
                
                // Verify migration
                val verifyOcr = database.query("SELECT COUNT(*) FROM photos WHERE ocrText != ''")
                verifyOcr.moveToFirst()
                val ocrCount = verifyOcr.getInt(0)
                verifyOcr.close()
                
                val verifyTags = database.query("SELECT COUNT(*) FROM photos WHERE tags != '[]' AND tags != ''")
                verifyTags.moveToFirst()
                val tagsCount = verifyTags.getInt(0)
                verifyTags.close()
                
                com.photosearch.utils.AppLogger.i("PhotoDatabase", "===== MIGRATION 1->2 COMPLETED: $existingCount rows, $ocrCount with OCR, $tagsCount with tags =====")
            }
        }
        
        /**
         * v1.0.7: adds photos.rescanned so the EXIF/landmark re-scan can resume after a restart.
         * Photos that already carry place/date/landmark tags were re-scanned by v1.0.6, so they start as done.
         */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(database: SupportSQLiteDatabase) {
                com.photosearch.utils.AppLogger.i("PhotoDatabase", "===== MIGRATION 2->3 STARTED =====")
                database.execSQL("ALTER TABLE photos ADD COLUMN rescanned INTEGER NOT NULL DEFAULT 0")
                database.execSQL("UPDATE photos SET rescanned = 1 WHERE locationTags != '' OR dateTags != '' OR landmarkTags != ''")
                val c = database.query("SELECT COUNT(*), SUM(rescanned) FROM photos")
                c.moveToFirst()
                com.photosearch.utils.AppLogger.i("PhotoDatabase", "===== MIGRATION 2->3 COMPLETED: ${c.getInt(0)} rows, ${c.getInt(1)} already re-scanned =====")
                c.close()
            }
        }

        fun getInstance(context: Context): PhotoDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    PhotoDatabase::class.java,
                    "photo_search.db"
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                    .addCallback(object : RoomDatabase.Callback() {
                        override fun onOpen(db: SupportSQLiteDatabase) {
                            com.photosearch.utils.AppLogger.i("PhotoDatabase", "DB_OPEN_OK version=${db.version}")
                        }
                    })
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
