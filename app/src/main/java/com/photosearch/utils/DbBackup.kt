package com.photosearch.utils

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.photosearch.data.PhotoDatabase
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * v1.0.16: App-private Room DB backups before migrations and face reclassify steps.
 * Logs FACE_DB_BACKUP on every backup attempt.
 */
object DbBackup {
    private const val DB_NAME = "photo_search.db"
    private const val BACKUP_DIR = "db_backups"

    private fun timestamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    /**
     * Checks existing DB user_version before Room opens it; if lower than [targetVersion],
     * copies the database file (and any WAL/SHM sidecars) into filesDir/db_backups.
     */
    fun backupBeforeMigrationIfNeeded(context: Context, targetVersion: Int): File? {
        val dbFile = context.getDatabasePath(DB_NAME)
        if (!dbFile.exists() || dbFile.length() == 0L) return null
        val currentVersion = readUserVersion(dbFile)
        if (currentVersion <= 0 || currentVersion >= targetVersion) return null
        return copyDbFiles(context, dbFile, "pre_migration_v${currentVersion}_to_v$targetVersion")
    }

    /**
     * Checkpoints WAL on an open [PhotoDatabase] and copies it to filesDir/db_backups.
     */
    fun backupOpenDatabase(context: Context, db: PhotoDatabase, reason: String): File? {
        val dbFile = context.getDatabasePath(DB_NAME)
        if (!dbFile.exists()) {
            AppLogger.w("DbBackup", "FACE_DB_BACKUP: skipped (db file does not exist) reason=$reason")
            return null
        }
        try {
            db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(FULL)").use { c ->
                c.moveToFirst()
            }
        } catch (e: Exception) {
            AppLogger.w("DbBackup", "FACE_DB_BACKUP: WAL checkpoint warning for $reason: ${e.message}")
        }
        return copyDbFiles(context, dbFile, reason)
    }

    private fun readUserVersion(dbFile: File): Int = try {
        SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY).use { sdb ->
            sdb.rawQuery("PRAGMA user_version", null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
        }
    } catch (e: Exception) {
        AppLogger.w("DbBackup", "FACE_DB_BACKUP: could not read user_version: ${e.message}")
        0
    }

    private fun copyDbFiles(context: Context, dbFile: File, reason: String): File? {
        return try {
            val dir = File(context.filesDir, BACKUP_DIR)
            if (!dir.exists()) dir.mkdirs()
            val safeReason = reason.replace(Regex("[^A-Za-z0-9_.-]"), "_")
            val baseName = "photo_search_${safeReason}_${timestamp()}.db"
            val dest = File(dir, baseName)
            dbFile.copyTo(dest, overwrite = true)
            for (suffix in listOf("-wal", "-shm")) {
                val sidecar = File(dbFile.path + suffix)
                if (sidecar.exists() && sidecar.length() > 0L) {
                    sidecar.copyTo(File(dir, baseName + suffix), overwrite = true)
                }
            }
            AppLogger.i(
                "DbBackup",
                "FACE_DB_BACKUP: backed up $DB_NAME (${dest.length()} bytes) to ${dest.name} (reason=$reason)"
            )
            dest
        } catch (e: Exception) {
            AppLogger.e("DbBackup", "FACE_DB_BACKUP: failed for reason=$reason", e)
            null
        }
    }
}
