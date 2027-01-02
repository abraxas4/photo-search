package com.photosearch.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [PhotoEntity::class, PhotoFtsEntity::class, FaceEntity::class, PersonEntity::class, FaceRejectEntity::class, FaceAssignmentEntity::class],
    version = 11,
    exportSchema = true
)
abstract class PhotoDatabase : RoomDatabase() {
    
    abstract fun photoDao(): PhotoDao

    abstract fun faceDao(): FaceDao
    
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

        /**
         * v1.0.8: faces + persons tables (people search), photos.personNames (also in FTS) and photos.indexGen
         * (resumable full re-index). Same FTS rebuild recipe as 1->2: drop the content-sync triggers, recreate
         * the FTS table with Room's exact SQL (now 7 columns), 'rebuild', recreate the triggers.
         */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(database: SupportSQLiteDatabase) {
                com.photosearch.utils.AppLogger.i("PhotoDatabase", "===== MIGRATION 3->4 STARTED =====")
                database.execSQL("ALTER TABLE photos ADD COLUMN personNames TEXT NOT NULL DEFAULT ''")
                database.execSQL("ALTER TABLE photos ADD COLUMN indexGen INTEGER NOT NULL DEFAULT 0")
                database.execSQL("CREATE TABLE IF NOT EXISTS `faces` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `photoUri` TEXT NOT NULL, `boxLeft` REAL NOT NULL, `boxTop` REAL NOT NULL, `boxRight` REAL NOT NULL, `boxBottom` REAL NOT NULL, `embedding` BLOB NOT NULL, `personId` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_faces_photoUri` ON `faces` (`photoUri`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_faces_personId` ON `faces` (`personId`)")
                database.execSQL("CREATE TABLE IF NOT EXISTS `persons` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT, `createdAt` INTEGER NOT NULL)")

                for (t in listOf("BEFORE_UPDATE", "BEFORE_DELETE", "AFTER_UPDATE", "AFTER_INSERT")) {
                    database.execSQL("DROP TRIGGER IF EXISTS room_fts_content_sync_photos_fts_$t")
                }
                database.execSQL("DROP TABLE IF EXISTS photos_fts")
                database.execSQL(
                    "CREATE VIRTUAL TABLE IF NOT EXISTS `photos_fts` USING FTS4(" +
                        "`ocrText` TEXT NOT NULL, `phoneNumbers` TEXT NOT NULL, `tags` TEXT NOT NULL, " +
                        "`locationTags` TEXT NOT NULL, `dateTags` TEXT NOT NULL, `landmarkTags` TEXT NOT NULL, " +
                        "`personNames` TEXT NOT NULL, content=`photos`)"
                )
                database.execSQL("INSERT INTO photos_fts(photos_fts) VALUES('rebuild')")
                val cols = "`ocrText`, `phoneNumbers`, `tags`, `locationTags`, `dateTags`, `landmarkTags`, `personNames`"
                val newCols = "NEW.`ocrText`, NEW.`phoneNumbers`, NEW.`tags`, NEW.`locationTags`, NEW.`dateTags`, NEW.`landmarkTags`, NEW.`personNames`"
                database.execSQL("CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_photos_fts_BEFORE_UPDATE BEFORE UPDATE ON `photos` BEGIN DELETE FROM `photos_fts` WHERE `docid`=OLD.`rowid`; END")
                database.execSQL("CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_photos_fts_BEFORE_DELETE BEFORE DELETE ON `photos` BEGIN DELETE FROM `photos_fts` WHERE `docid`=OLD.`rowid`; END")
                database.execSQL("CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_photos_fts_AFTER_UPDATE AFTER UPDATE ON `photos` BEGIN INSERT INTO `photos_fts`(`docid`, $cols) VALUES (NEW.`rowid`, $newCols); END")
                database.execSQL("CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_photos_fts_AFTER_INSERT AFTER INSERT ON `photos` BEGIN INSERT INTO `photos_fts`(`docid`, $cols) VALUES (NEW.`rowid`, $newCols); END")
                val c = database.query("SELECT COUNT(*) FROM photos")
                c.moveToFirst()
                com.photosearch.utils.AppLogger.i("PhotoDatabase", "===== MIGRATION 3->4 COMPLETED: ${c.getInt(0)} rows, faces/persons tables created, FTS rebuilt with personNames =====")
                c.close()
            }
        }

        /** v1.0.10: faces.confirmed (faces the user placed by hand; auto steps never move them). */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(database: SupportSQLiteDatabase) {
                com.photosearch.utils.AppLogger.i("PhotoDatabase", "===== MIGRATION 4->5 STARTED =====")
                database.execSQL("ALTER TABLE faces ADD COLUMN confirmed INTEGER NOT NULL DEFAULT 0")
                val c = database.query("SELECT COUNT(*) FROM faces")
                c.moveToFirst()
                com.photosearch.utils.AppLogger.i("PhotoDatabase", "===== MIGRATION 4->5 COMPLETED: ${c.getInt(0)} faces (none marked confirmed: earlier versions did not record hand-placed faces) =====")
                c.close()
            }
        }

        /**
         * v1.0.13: face_rejects ("this face is not this person", learned from the user's corrections; starts empty:
         * v1.0.10-1.0.12 did not record which person a removed face came from), faces.aligned (1 = aligned by the
         * eyes; old faces start as 1 until Index Now) and persons.unsorted (the "자동 분류 안 됨" bucket).
         */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(database: SupportSQLiteDatabase) {
                com.photosearch.utils.AppLogger.i("PhotoDatabase", "===== MIGRATION 5->6 STARTED =====")
                database.execSQL("CREATE TABLE IF NOT EXISTS `face_rejects` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `personId` INTEGER NOT NULL, `faceId` INTEGER NOT NULL, `embedding` BLOB NOT NULL, `createdAt` INTEGER NOT NULL)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_face_rejects_personId` ON `face_rejects` (`personId`)")
                database.execSQL("ALTER TABLE faces ADD COLUMN aligned INTEGER NOT NULL DEFAULT 1")
                database.execSQL("ALTER TABLE persons ADD COLUMN unsorted INTEGER NOT NULL DEFAULT 0")
                val c = database.query("SELECT COUNT(*) FROM faces")
                c.moveToFirst()
                com.photosearch.utils.AppLogger.i("PhotoDatabase", "===== MIGRATION 5->6 COMPLETED: ${c.getInt(0)} faces kept (aligned=1 until re-indexed), persons.unsorted added, face_rejects created (empty: earlier versions did not record which person a removed face came from) =====")
                c.close()
            }
        }

        /**
         * v1.0.16: face_assignments table storing per-face assignment provenance (path, best/second-best sim, source).
         * Existing faces are seeded as 'manual' if confirmed=1 else 'unknown'.
         */
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(database: SupportSQLiteDatabase) {
                com.photosearch.utils.AppLogger.i("PhotoDatabase", "===== MIGRATION 6->7 STARTED =====")
                database.execSQL(
                    "CREATE TABLE IF NOT EXISTS `face_assignments` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`faceId` INTEGER NOT NULL, " +
                        "`personId` INTEGER NOT NULL, " +
                        "`source` TEXT NOT NULL, " +
                        "`path` TEXT NOT NULL, " +
                        "`bestSim` REAL, " +
                        "`secondBestSim` REAL, " +
                        "`secondBestPersonId` INTEGER, " +
                        "`createdAt` INTEGER NOT NULL)"
                )
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_face_assignments_faceId` ON `face_assignments` (`faceId`)")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_face_assignments_personId` ON `face_assignments` (`personId`)")
                database.execSQL(
                    "INSERT INTO face_assignments (faceId, personId, source, path, bestSim, secondBestSim, secondBestPersonId, createdAt) " +
                        "SELECT id, personId, CASE WHEN confirmed = 1 THEN 'legacy_confirmed' ELSE 'unknown' END, 'MIGRATED', NULL, NULL, NULL, createdAt FROM faces"
                )
                val c = database.query("SELECT COUNT(*) FROM face_assignments")
                c.moveToFirst()
                val seeded = c.getInt(0)
                c.close()
                com.photosearch.utils.AppLogger.i("PhotoDatabase", "===== MIGRATION 6->7 COMPLETED: face_assignments created, seeded $seeded existing faces =====")
            }
        }

        /**
         * v1.0.17: Adds photoUri + bounding box columns to face_assignments so provenance survives
         * faceId changes across reindex, and relabels pre-v1.0.16 migrated confirmed rows as 'legacy_confirmed'.
         */
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(database: SupportSQLiteDatabase) {
                com.photosearch.utils.AppLogger.i("PhotoDatabase", "===== MIGRATION 7->8 STARTED =====")
                database.execSQL("ALTER TABLE face_assignments ADD COLUMN photoUri TEXT NOT NULL DEFAULT ''")
                database.execSQL("ALTER TABLE face_assignments ADD COLUMN boxLeft REAL")
                database.execSQL("ALTER TABLE face_assignments ADD COLUMN boxTop REAL")
                database.execSQL("ALTER TABLE face_assignments ADD COLUMN boxRight REAL")
                database.execSQL("ALTER TABLE face_assignments ADD COLUMN boxBottom REAL")
                database.execSQL("CREATE INDEX IF NOT EXISTS `index_face_assignments_photoUri` ON `face_assignments` (`photoUri`)")
                database.execSQL(
                    "UPDATE face_assignments SET " +
                        "photoUri = COALESCE((SELECT f.photoUri FROM faces f WHERE f.id = face_assignments.faceId), ''), " +
                        "boxLeft = (SELECT f.boxLeft FROM faces f WHERE f.id = face_assignments.faceId), " +
                        "boxTop = (SELECT f.boxTop FROM faces f WHERE f.id = face_assignments.faceId), " +
                        "boxRight = (SELECT f.boxRight FROM faces f WHERE f.id = face_assignments.faceId), " +
                        "boxBottom = (SELECT f.boxBottom FROM faces f WHERE f.id = face_assignments.faceId)"
                )
                database.execSQL(
                    "UPDATE face_assignments SET source = 'legacy_confirmed' WHERE source = 'manual' AND path = 'MIGRATED'"
                )
                com.photosearch.utils.AppLogger.i("PhotoDatabase", "===== MIGRATION 7->8 COMPLETED =====")
            }
        }

        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(database: SupportSQLiteDatabase) {
                com.photosearch.utils.AppLogger.i("PhotoDatabase", "===== MIGRATION 8->9 STARTED =====")
                database.execSQL("ALTER TABLE faces ADD COLUMN orphaned INTEGER NOT NULL DEFAULT 0")
                com.photosearch.utils.AppLogger.i("PhotoDatabase", "===== MIGRATION 8->9 COMPLETED =====")
            }
        }


        /**
         * v1.0.20: photos.searchText, a search-only column (FTS-indexed) holding the original text plus the
         * Latin<->Hangul split form, so display columns can keep the original OCR / person names.
         * Same FTS rebuild recipe as 3->4. searchText starts as the concatenation of the searchable columns;
         * the v3 text backfill then adds the split forms, rejoins v1.0.19 digit-Hangul spaces and adds "<year>년".
         */
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(database: SupportSQLiteDatabase) {
                com.photosearch.utils.AppLogger.i("PhotoDatabase", "===== MIGRATION 9->10 STARTED =====")
                database.execSQL("ALTER TABLE photos ADD COLUMN searchText TEXT NOT NULL DEFAULT ''")
                database.execSQL(
                    "UPDATE photos SET searchText = `ocrText` || ' ' || `locationTags` || ' ' || `landmarkTags` || ' ' || `personNames` || ' ' || `dateTags`"
                )
                for (t in listOf("BEFORE_UPDATE", "BEFORE_DELETE", "AFTER_UPDATE", "AFTER_INSERT")) {
                    database.execSQL("DROP TRIGGER IF EXISTS room_fts_content_sync_photos_fts_$t")
                }
                database.execSQL("DROP TABLE IF EXISTS photos_fts")
                database.execSQL(
                    "CREATE VIRTUAL TABLE IF NOT EXISTS `photos_fts` USING FTS4(" +
                        "`ocrText` TEXT NOT NULL, `phoneNumbers` TEXT NOT NULL, `tags` TEXT NOT NULL, " +
                        "`locationTags` TEXT NOT NULL, `dateTags` TEXT NOT NULL, `landmarkTags` TEXT NOT NULL, " +
                        "`personNames` TEXT NOT NULL, `searchText` TEXT NOT NULL, content=`photos`)"
                )
                database.execSQL("INSERT INTO photos_fts(photos_fts) VALUES('rebuild')")
                val cols = "`ocrText`, `phoneNumbers`, `tags`, `locationTags`, `dateTags`, `landmarkTags`, `personNames`, `searchText`"
                val newCols = "NEW.`ocrText`, NEW.`phoneNumbers`, NEW.`tags`, NEW.`locationTags`, NEW.`dateTags`, NEW.`landmarkTags`, NEW.`personNames`, NEW.`searchText`"
                database.execSQL("CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_photos_fts_BEFORE_UPDATE BEFORE UPDATE ON `photos` BEGIN DELETE FROM `photos_fts` WHERE `docid`=OLD.`rowid`; END")
                database.execSQL("CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_photos_fts_BEFORE_DELETE BEFORE DELETE ON `photos` BEGIN DELETE FROM `photos_fts` WHERE `docid`=OLD.`rowid`; END")
                database.execSQL("CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_photos_fts_AFTER_UPDATE AFTER UPDATE ON `photos` BEGIN INSERT INTO `photos_fts`(`docid`, $cols) VALUES (NEW.`rowid`, $newCols); END")
                database.execSQL("CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_photos_fts_AFTER_INSERT AFTER INSERT ON `photos` BEGIN INSERT INTO `photos_fts`(`docid`, $cols) VALUES (NEW.`rowid`, $newCols); END")
                val c = database.query("SELECT COUNT(*) FROM photos")
                c.moveToFirst()
                com.photosearch.utils.AppLogger.i("PhotoDatabase", "===== MIGRATION 9->10 COMPLETED: ${c.getInt(0)} rows, photos.searchText added, FTS rebuilt with searchText =====")
                c.close()
            }
        }

        /**
         * v1.0.21: no schema change. Rebuilds the search-only photos.searchText from the stored columns, adding the
         * digit<->Hangul joined and spaced derived forms (so "2024 제주" and "2024제주" both match). Stored/display
         * columns are NOT modified. If v1.0.20 backfill (v3) already rejoined digit-space-Hangul in stored text,
         * that original spacing is not recoverable; this is logged (TEXT_RAW_SPACING_NOT_RECOVERABLE by the backfill).
         */
        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(database: SupportSQLiteDatabase) {
                com.photosearch.utils.AppLogger.i("PhotoDatabase", "===== MIGRATION 10->11 STARTED =====")
                // v1.0.22: streamed by rowid ranges in batches (Limits.SEARCH_TEXT_REBUILD_BATCH_ROWS). Each batch is read,
                // updated and released before the next one, so new searchText values are never all held in memory
                // (v1.0.21 collected every changed value in a list; ~6x the OCR text).
                val batchSize = com.photosearch.utils.Limits.SEARCH_TEXT_REBUILD_BATCH_ROWS
                var rows = 0
                var updated = 0
                var digitHangul = 0
                var lastRowId = -1L
                var batchNo = 0
                while (true) {
                    val ids = ArrayList<Long>()
                    val texts = ArrayList<String?>()
                    database.query(
                        "SELECT rowid, ocrText, locationTags, landmarkTags, personNames, dateTags, searchText FROM photos WHERE rowid > ? ORDER BY rowid LIMIT ?",
                        arrayOf<Any>(lastRowId, batchSize)
                    ).use { c ->
                        while (c.moveToNext()) {
                            rows++
                            val id = c.getLong(0)
                            lastRowId = id
                            val ocr = c.getString(1) ?: ""
                            val loc = c.getString(2) ?: ""
                            val lm = c.getString(3) ?: ""
                            val pn = c.getString(4) ?: ""
                            val dt = c.getString(5) ?: ""
                            val old = c.getString(6) ?: ""
                            val st = com.photosearch.utils.TextNormalizer.buildSearchText(ocr, loc, lm, pn, dt)
                            val all = "$ocr $loc $lm $pn $dt"
                            if (com.photosearch.utils.TextNormalizer.joinDigitHangul(all) != all) digitHangul++
                            ids.add(id)
                            texts.add(if (st != old) st else null)
                        }
                    }
                    if (ids.isEmpty()) break
                    batchNo++
                    var batchUpdated = 0
                    for (k in ids.indices) {
                        val st = texts[k] ?: continue
                        database.execSQL("UPDATE photos SET searchText = ? WHERE rowid = ?", arrayOf<Any>(st, ids[k]))
                        updated++
                        batchUpdated++
                    }
                    com.photosearch.utils.AppLogger.i("PhotoDatabase", "SEARCH_TEXT_REBUILD_BATCH: migration 10->11 batch $batchNo: ${ids.size} rows (rowid<=$lastRowId), $batchUpdated updated (batch size $batchSize, approved 2027-01-02 09:02 KST)")
                    if (ids.size < batchSize) break
                }
                // v1.0.23: Room drops the FTS sync triggers before migrations, so the FTS index must be rebuilt after
                // changing searchText (v1.0.20 -> v11 upgrades and restores of v10 backups).
                database.execSQL("INSERT INTO photos_fts(photos_fts) VALUES('rebuild')")
                com.photosearch.utils.AppLogger.i("PhotoDatabase", "MIGRATION_10_11_FTS_REBUILT: photos_fts rebuilt after searchText rebuild")
                com.photosearch.utils.AppLogger.i("PhotoDatabase", "===== MIGRATION 10->11 COMPLETED: searchText rebuilt for $updated of $rows rows from stored columns (stored text unchanged); $digitHangul rows have spaced digit-Hangul (joined form added to searchText only); $batchNo batches =====")
            }
        }

        /** v1.0.19: incremented every time the Room instance is closed (restore), so screens re-subscribe to the new DB. */
        private val _dbEpoch = kotlinx.coroutines.flow.MutableStateFlow(0)
        val dbEpoch: kotlinx.coroutines.flow.StateFlow<Int> = _dbEpoch

        // ---- v1.0.20: global restore lock ----
        private val restoreGate = Object()
        @Volatile private var restoreInProgress = false
        val isRestoreInProgress: Boolean get() = restoreInProgress

        /** v1.0.21: true from restore start until the restored DB is opened and unlocked; UI shows a non-dismissable progress overlay. */
        private val _restoreUiState = kotlinx.coroutines.flow.MutableStateFlow(false)
        val restoreUiState: kotlinx.coroutines.flow.StateFlow<Boolean> = _restoreUiState

        /** Blocks getInstance()/closeInstance from touching the DB until [endRestore] (file swap finished). */
        fun beginRestore() {
            synchronized(restoreGate) { restoreInProgress = true }
            _restoreUiState.value = true
            com.photosearch.utils.AppLogger.i("PhotoDatabase", "FACE_DB_RESTORE_LOCKED: DB open locked; getInstance() waits until the restore swap is finished")
        }

        /** Releases the restore lock and only THEN tells screens to re-subscribe (dbEpoch++). */
        fun endRestore(notifyScreens: Boolean) {
            synchronized(restoreGate) {
                restoreInProgress = false
                restoreGate.notifyAll()
            }
            _restoreUiState.value = false
            if (notifyScreens) _dbEpoch.value = _dbEpoch.value + 1
            // v1.0.22: target-gen observers are notified only now, after the lock is released and dbEpoch changed.
            com.photosearch.utils.IndexPrefs.publishAfterRestore()
            com.photosearch.utils.AppLogger.i("PhotoDatabase", "FACE_DB_RESTORE_UNLOCKED: DB open unlocked (screens notified=$notifyScreens, epoch=${_dbEpoch.value})")
        }

        private fun waitWhileRestoring(caller: String) {
            synchronized(restoreGate) {
                if (!restoreInProgress) return
                com.photosearch.utils.AppLogger.i("PhotoDatabase", "FACE_DB_RESTORE_OPEN_WAIT: $caller waits because a restore is swapping the DB file")
                while (restoreInProgress) {
                    try { restoreGate.wait() } catch (e: InterruptedException) { Thread.currentThread().interrupt(); return }
                }
            }
        }

        /** Closes the Room instance WITHOUT notifying screens (restore uses this; it notifies after the swap). */
        fun closeInstanceForRestore() {
            synchronized(this) {
                INSTANCE?.close()
                INSTANCE = null
            }
        }

        /** v1.0.24: drops a DB instance that failed to open, always clearing INSTANCE even if closing it fails. */
        fun discardInstanceForRestore() {
            synchronized(this) {
                try {
                    INSTANCE?.close()
                } catch (e: Exception) {
                    com.photosearch.utils.AppLogger.w("PhotoDatabase", "FACE_DB_RESTORE_ROLLBACK: closing the failed DB instance: ${e.javaClass.simpleName}: ${e.message}")
                } finally {
                    INSTANCE = null
                }
            }
        }

        fun closeInstance() {
            waitWhileRestoring("closeInstance")
            synchronized(this) {
                INSTANCE?.close()
                INSTANCE = null
            }
            _dbEpoch.value = _dbEpoch.value + 1
        }

        private fun isMainThread(): Boolean =
            android.os.Looper.myLooper() != null && android.os.Looper.myLooper() == android.os.Looper.getMainLooper()

        /**
         * v1.0.21: thrown on the MAIN thread when the DB cannot be handed out without blocking
         * (restore swapping the DB file, or DB not open yet). Screens show the restore progress overlay and
         * re-subscribe when dbEpoch changes, so the main thread never waits for the restore lock or a migration.
         */
        class DatabaseBusyException(message: String) : IllegalStateException(message)

        fun getInstance(context: Context): PhotoDatabase {
            if (isMainThread()) return getInstanceForMainThread(context)
            waitWhileRestoring("getInstance")
            // Never wait while holding the instance lock (restore needs it to close the instance).
            while (true) {
                INSTANCE?.let { if (!restoreInProgress) return it }
                val built = synchronized(this) {
                    if (restoreInProgress) null else INSTANCE ?: buildInstance(context).also { INSTANCE = it }
                }
                if (built != null) return built
                waitWhileRestoring("getInstance")
            }
        }

        /** Main thread: never waits for the restore lock and never opens/migrates the DB itself. */
        private fun getInstanceForMainThread(context: Context): PhotoDatabase {
            if (!restoreInProgress) INSTANCE?.let { return it }
            if (restoreInProgress) {
                com.photosearch.utils.AppLogger.w("PhotoDatabase", "DB_RESTORE_MAIN_THREAD_NO_WAIT: getInstance() on the main thread while a restore is swapping the DB; not waiting (progress overlay shown), caller retries after dbEpoch changes")
                throw DatabaseBusyException("DB restore in progress")
            }
            // Not open yet and no restore: open (migration + pre-migration backup) on a background thread, then use it.
            // People screen callers use Dispatchers.IO (v1.0.22) so the UI thread does not reach this path.
            com.photosearch.utils.AppLogger.w("PhotoDatabase", "DB_OPEN_OFFLOADED_FROM_MAIN_THREAD: getInstance() on the main thread while the DB is not open; opening on a background thread")
            val err = arrayOfNulls<Throwable>(1)
            val t = Thread({
                // Never wait for a restore lock here: the main thread is waiting for this thread.
                try {
                    if (restoreInProgress) throw DatabaseBusyException("DB restore in progress")
                    synchronized(this) {
                        if (restoreInProgress) throw DatabaseBusyException("DB restore in progress")
                        if (INSTANCE == null) INSTANCE = buildInstance(context)
                    }
                } catch (e: Throwable) { err[0] = e }
            }, "db-open-from-main")
            t.start()
            t.join()
            err[0]?.let { throw it }
            if (restoreInProgress) {
                com.photosearch.utils.AppLogger.w("PhotoDatabase", "DB_RESTORE_MAIN_THREAD_NO_WAIT: a restore started while the DB was opening; main thread does not wait")
                throw DatabaseBusyException("DB restore in progress")
            }
            return INSTANCE ?: throw DatabaseBusyException("DB not open")
        }

        /**
         * v1.0.21: called by the restore thread BEFORE releasing the restore lock. Opens the (possibly old-version)
         * restored DB here, so its migration and pre-migration backup run on this background thread, not on the
         * main thread when screens re-subscribe.
         */
        /** @return true if the restored DB was opened (and migrated if needed). */
        fun openAfterRestore(context: Context): Boolean {
            try {
                val inst = synchronized(this) {
                    INSTANCE ?: buildInstance(context).also { INSTANCE = it }
                }
                // v1.0.22: Room opens lazily; touch the DB so migration + schema check really run here on the restore thread.
                val v = inst.openHelper.writableDatabase.version
                com.photosearch.utils.AppLogger.i("PhotoDatabase", "FACE_DB_RESTORE_OPENED_IN_BACKGROUND: restored DB opened and migrated if needed on the restore thread before unlocking (version=$v)")
                return true
            } catch (e: Exception) {
                com.photosearch.utils.AppLogger.e("PhotoDatabase", "FACE_DB_RESTORE_OPEN_FAILED: ${e.javaClass.simpleName}: ${e.message}", e)
                return false
            }
        }

        private fun buildInstance(context: Context): PhotoDatabase {
            return run {
                val backupRes = com.photosearch.utils.DbBackup.backupBeforeMigrationIfNeeded(context.applicationContext, 11)
                if (backupRes is com.photosearch.utils.DbBackup.BackupResult.Failed) {
                    com.photosearch.utils.AppLogger.e("PhotoDatabase", "FACE_DB_BACKUP_ABORT: migration to v11 aborted: ${backupRes.reason}")
                    throw IllegalStateException("DB backup failed before migration: ${backupRes.reason}")
                }
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    PhotoDatabase::class.java,
                    "photo_search.db"
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11)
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
