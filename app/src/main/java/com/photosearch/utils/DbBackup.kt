package com.photosearch.utils

import android.content.Context
import android.net.Uri
import androidx.work.WorkManager
import com.photosearch.faces.FaceIndex
import com.photosearch.worker.IndexingWorker
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.sqlite.db.SupportSQLiteDatabase
import com.photosearch.data.PhotoDatabase
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * v1.0.17: WAL-safe Room DB backups using VACUUM INTO, non-deleting corruption handler,
 * post-backup integrity verification (quick_check + user_version + face count), and restore support.
 * Logs FACE_DB_BACKUP / FACE_DB_BACKUP_FAILED / FACE_DB_CORRUPTION_DETECTED / FACE_DB_RESTORE.
 */
object DbBackup {
    const val DB_NAME = "photo_search.db"
    const val BACKUP_DIR = "db_backups"

    sealed class BackupResult {
        object NotNeeded : BackupResult()
        data class Success(val file: File, val userVersion: Int, val faceCount: Int) : BackupResult()
        data class Failed(val reason: String, val noSpace: Boolean = false) : BackupResult()
    }

    /**
     * Never deletes the database file if SQLite reports corruption (Android's DefaultDatabaseErrorHandler
     * would silently unlink the user's DB).
     */
    val NON_DELETING_ERROR_HANDLER = DatabaseErrorHandler { dbObj ->
        AppLogger.e("DbBackup", "FACE_DB_CORRUPTION_DETECTED: SQLite reported corruption on ${dbObj.path} — refusing to delete original DB")
    }

    private fun timestamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())

    private fun sqlQuote(path: String): String = "'" + path.replace("'", "''") + "'"

    /**
     * Checks existing DB user_version before Room opens it; if in 1 until [targetVersion],
     * creates a verified WAL-safe backup via VACUUM INTO.
     * Version 0 (empty/uninitialized DB) and >= targetVersion return [BackupResult.NotNeeded].
     */
    fun backupBeforeMigrationIfNeeded(
        context: Context,
        targetVersion: Int,
        dbName: String = DB_NAME
    ): BackupResult {
        val dbFile = context.getDatabasePath(dbName)
        if (!dbFile.exists() || dbFile.length() == 0L) return BackupResult.NotNeeded

        val meta = try {
            readDbMetadata(dbFile)
        } catch (e: Exception) {
            val msg = "could not inspect DB before migration: ${e.javaClass.simpleName}: ${e.message}"
            AppLogger.e("DbBackup", "FACE_DB_BACKUP_FAILED: $msg", e)
            return BackupResult.Failed(msg)
        }

        if (meta.userVersion <= 0 || meta.userVersion >= targetVersion) {
            return BackupResult.NotNeeded
        }

        val reason = "pre_migration_v${meta.userVersion}_to_v$targetVersion"
        return try {
            val dest = prepareDestFile(context, reason)
            var usedFallback = false
            SQLiteDatabase.openDatabase(
                dbFile.path,
                null,
                SQLiteDatabase.OPEN_READWRITE,
                NON_DELETING_ERROR_HANDLER
            ).use { sdb ->
                try {
                    sdb.execSQL("VACUUM INTO " + sqlQuote(dest.absolutePath))
                } catch (e: SQLiteException) {
                    if (isVacuumIntoUnsupported(e)) {
                        usedFallback = true
                        checkpointAndCopy(sdb, dbFile, dest)
                    } else {
                        throw e
                    }
                }
            }
            verifyAndFinalize(dest, meta.userVersion, meta.faceCount, reason, usedFallback)
        } catch (e: Exception) {
            val msg = "pre-migration backup failed ($reason): ${e.javaClass.simpleName}: ${e.message}"
            AppLogger.e("DbBackup", "FACE_DB_BACKUP_FAILED: $msg", e)
            BackupResult.Failed(msg)
        }
    }

    /**
     * Creates a verified WAL-safe backup of an open [PhotoDatabase] using VACUUM INTO.
     */
    fun backupOpenDatabase(
        context: Context,
        db: PhotoDatabase,
        reason: String
    ): BackupResult {
        val sdb = db.openHelper.writableDatabase
        return backupOpenSupportDb(context, sdb, context.getDatabasePath(DB_NAME), reason)
    }

    fun backupOpenSupportDb(
        context: Context,
        sdb: SupportSQLiteDatabase,
        sourceFile: File?,
        reason: String
    ): BackupResult {
        var partial: File? = null
        return try {
            val userVersion = sdb.query("PRAGMA user_version").use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
            if (userVersion <= 0) {
                return BackupResult.NotNeeded
            }
            val faceCount = countFacesSupport(sdb)
            val dest = prepareDestFile(context, reason)
            partial = dest
            var usedFallback = false
            try {
                sdb.execSQL("VACUUM INTO " + sqlQuote(dest.absolutePath))
            } catch (e: SQLiteException) {
                if (isVacuumIntoUnsupported(e) && sourceFile != null && sourceFile.exists()) {
                    usedFallback = true
                    checkpointAndCopySupport(sdb, sourceFile, dest)
                } else {
                    throw e
                }
            }
            verifyAndFinalize(dest, userVersion, faceCount, reason, usedFallback)
        } catch (e: Exception) {
            val msg = "open DB backup failed ($reason): ${e.javaClass.simpleName}: ${e.message}"
            partial?.let { p ->
                if (p.exists()) {
                    if (p.delete()) AppLogger.w("DbBackup", "FACE_DB_BACKUP_PARTIAL_DELETED: removed incomplete backup ${p.name}")
                    else AppLogger.e("DbBackup", "FACE_DB_BACKUP_PARTIAL_DELETE_FAILED: ${p.name}")
                }
            }
            AppLogger.e("DbBackup", "FACE_DB_BACKUP_FAILED: $msg", e)
            BackupResult.Failed(msg, noSpace = isNoSpaceError(e))
        }
    }

    /** Creates a manual verified backup of the live database. */
    fun createManualBackup(context: Context): BackupResult {
        val db = PhotoDatabase.getInstance(context)
        return backupOpenDatabase(context, db, "manual")
    }

    /**
     * v1.0.18: Exports a verified backup file to a user-chosen SAF destination URI (no INTERNET permission).
     * Logs FACE_DB_BACKUP_EXPORT / FACE_DB_BACKUP_EXPORT_FAILED.
     */
    fun exportBackupToUri(context: Context, backupFile: File, destUri: Uri): Boolean {
        if (!backupFile.exists() || backupFile.length() == 0L) {
            AppLogger.e("DbBackup", "FACE_DB_BACKUP_EXPORT_FAILED: source backup missing or empty: ${backupFile.absolutePath}")
            return false
        }
        val err = verifyBackupFile(backupFile, expectedVersion = null, expectedFaceCount = null)
        if (err != null) {
            AppLogger.e("DbBackup", "FACE_DB_BACKUP_EXPORT_FAILED: source backup failed verification: $err")
            return false
        }
        return try {
            val out = context.contentResolver.openOutputStream(destUri)
                ?: throw IllegalStateException("openOutputStream returned null for $destUri")
            out.use { os ->
                backupFile.inputStream().use { ins -> ins.copyTo(os) }
                os.flush()
            }
            AppLogger.i("DbBackup", "FACE_DB_BACKUP_EXPORT: exported ${backupFile.name} (${backupFile.length()} bytes) to $destUri")
            true
        } catch (e: Exception) {
            AppLogger.e("DbBackup", "FACE_DB_BACKUP_EXPORT_FAILED: ${e.javaClass.simpleName}: ${e.message}", e)
            false
        }
    }

    private fun rebuildFtsAndReadMaxGen(liveFile: File): Int {
        return try {
            SQLiteDatabase.openDatabase(
                liveFile.path,
                null,
                SQLiteDatabase.OPEN_READWRITE,
                NON_DELETING_ERROR_HANDLER
            ).use { sdb ->
                val hasFts = sdb.rawQuery(
                    "SELECT COUNT(*) FROM sqlite_master WHERE name='photos_fts'", null
                ).use { c -> c.moveToFirst() && c.getInt(0) > 0 }
                if (hasFts) {
                    sdb.execSQL("INSERT INTO photos_fts(photos_fts) VALUES('rebuild')")
                    AppLogger.i("DbBackup", "FACE_DB_RESTORE_FTS_REBUILD: photos_fts rebuilt after restore")
                }
                val hasPhotos = sdb.rawQuery(
                    "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='photos'", null
                ).use { c -> c.moveToFirst() && c.getInt(0) > 0 }
                if (!hasPhotos) return 0
                val hasIndexGen = sdb.rawQuery("PRAGMA table_info(photos)", null).use { c ->
                    var found = false
                    while (c.moveToNext()) {
                        if (c.getString(1) == "indexGen") { found = true; break }
                    }
                    found
                }
                if (!hasIndexGen) 0 else sdb.rawQuery("SELECT COALESCE(MAX(indexGen), 0) FROM photos", null).use { c ->
                    if (c.moveToFirst()) c.getInt(0) else 0
                }
            }
        } catch (e: Exception) {
            AppLogger.w("DbBackup", "FACE_DB_RESTORE_FTS_REBUILD: warning during post-restore FTS/maxGen check: ${e.message}")
            0
        }
    }

    fun listBackups(context: Context): List<File> {
        val dir = File(context.filesDir, BACKUP_DIR)
        if (!dir.exists()) return emptyList()
        return dir.listFiles { f -> f.isFile && f.name.endsWith(".db") }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
    }


    private val PRE_EDIT = Regex("^photo_search_(face_remove|face_split|face_cleanup|face_split_cleanup|reclassify|face_fragment_merge)_\\d{8}_\\d{6}_\\d{3}\\.db$")
    private val editBackupLock = Any()

    /** Free bytes available for backups. Replaceable in tests. */
    @Volatile var freeSpaceProvider: (File) -> Long = { it.usableSpace }

    fun isPreEditBackup(f: File): Boolean = PRE_EDIT.matches(f.name)

    private fun preEditBackups(context: Context): List<File> =
        listBackups(context).filter { isPreEditBackup(it) }
            .sortedWith(compareByDescending<File> { it.name.takeLast(22) }.thenByDescending { it.lastModified() })

    private fun isNoSpaceError(e: Throwable): Boolean {
        var c: Throwable? = e
        while (c != null) {
            if (c is android.database.sqlite.SQLiteFullException) return true
            val m = (c.message ?: "").lowercase(Locale.US)
            if (m.contains("sqlite_full") || m.contains("database or disk is full") || m.contains("no space left") || m.contains("enospc")) return true
            c = c.cause
        }
        return false
    }

    private fun deleteBackupFiles(f: File): Boolean {
        val ok = !f.exists() || f.delete()
        if (ok) for (suffix in listOf("-wal", "-shm", "-journal")) File(f.path + suffix).delete()
        return ok
    }

    private fun backupDay(f: File): String = f.name.takeLast(22).take(8)

    /** The earliest remaining automatic pre-edit backup of each calendar day (from the timestamp in the file name). */
    fun dailyFirstBackups(context: Context, newest: File? = null): Set<String> {
        val all = preEditBackups(context)
        val ordered = if (newest != null) listOf(newest) + all.filter { it.name != newest.name } else all
        val first = LinkedHashMap<String, File>()
        for (f in ordered.asReversed()) {
            val day = backupDay(f)
            if (day !in first) first[day] = f
        }
        return first.values.map { it.name }.toSet()
    }

    private fun rotatePreEdit(context: Context, keep: Int, newest: File? = null) {
        val all = preEditBackups(context)
        val ordered = if (newest != null) listOf(newest) + all.filter { it.name != newest.name } else all
        val daily = dailyFirstBackups(context, newest)
        val prefs = context.getSharedPreferences("db_backup_policy", Context.MODE_PRIVATE)
        val firstAfterUpdate = !prefs.getBoolean("daily_first_v28", false)
        var keptDaily = 0
        for (f in ordered.drop(keep)) {
            val size = f.length()
            if (f.name in daily) {
                keptDaily++
                continue
            }
            if (deleteBackupFiles(f)) AppLogger.i("DbBackup", "FACE_DB_BACKUP_ROTATED: deleted old pre-edit backup ${f.name} ($size bytes); keeping newest $keep plus first automatic backup of each day (FACE_EDIT_BACKUP_KEEP=${Limits.FACE_EDIT_BACKUP_KEEP}, approved)")
            else AppLogger.e("DbBackup", "FACE_DB_BACKUP_ROTATE_FAILED: could not delete ${f.name}")
        }
        if (keptDaily > 0 && newest != null) AppLogger.i("DbBackup", "FACE_DB_BACKUP_DAILY_KEPT: $keptDaily older pre-edit backups kept because each is the first automatic backup of its day: ${ordered.drop(keep).filter { it.name in daily }.joinToString(",") { it.name }}")
        if (firstAfterUpdate) {
            val remaining = preEditBackups(context)
            AppLogger.i("DbBackup", "FACE_DB_BACKUP_POLICY_V28: first rotation after update; before=${ordered.size}, remaining=${remaining.size}, daily first backups=${daily.size}, newest kept=$keep; pre-existing backups were pruned only by the same rule")
            prefs.edit().putBoolean("daily_first_v28", true).apply()
        }
    }

    enum class Consent { PROCEED_WITHOUT_BACKUP, RETRY, CANCEL }
    class ConsentRequest(val reason: String, val message: String) {
        val answer = kotlinx.coroutines.CompletableDeferred<Consent>()
    }
    val consentRequest = kotlinx.coroutines.flow.MutableStateFlow<ConsentRequest?>(null)
    @Volatile var consentUiAvailable: Boolean = false

    private fun requiredBackupBytes(context: Context, db: PhotoDatabase): Long {
        return try {
            val sdb = db.openHelper.writableDatabase
            fun q(p: String): Long = sdb.query("PRAGMA $p").use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
            maxOf(0L, q("page_count") - q("freelist_count")) * q("page_size")
        } catch (e: Exception) {
            context.getDatabasePath(DB_NAME).length()
        }
    }

    /** v1.0.27: automatic pre-edit backup. Only these automatic backups rotate; manual, imported, migration and restore backups stay. */
    private fun makePreEditBackup(context: Context, db: PhotoDatabase, reason: String): BackupResult = synchronized(editBackupLock) {
        rotatePreEdit(context, Limits.FACE_EDIT_BACKUP_KEEP)
        val dir = File(context.filesDir, BACKUP_DIR).apply { mkdirs() }
        val need = requiredBackupBytes(context, db)
        var free = freeSpaceProvider(dir)
        if (free < need) {
            val all = preEditBackups(context)
            val daily = dailyFirstBackups(context)
            // Candidates: everything except the newest pre-edit backup. Non-daily backups first, oldest first; daily first backups last.
            val older = all.drop(1).asReversed()
            val candidates = older.filter { it.name !in daily } + older.filter { it.name in daily }
            val reclaimable = candidates.sumOf { it.length() }
            AppLogger.w("DbBackup", "FACE_DB_BACKUP_SPACE_CHECK: before $reason free=$free, need=$need, shortfall=${need-free}, reclaimable=$reclaimable from ${candidates.size} deletable automatic backups")
            if (free + reclaimable >= need) {
                for (f in candidates) {
                    if (free >= need) break
                    val size = f.length()
                    if (!deleteBackupFiles(f)) {
                        AppLogger.e("DbBackup", "FACE_DB_BACKUP_ROTATE_FAILED: could not delete ${f.name} to free space")
                        break
                    }
                    AppLogger.w("DbBackup", "FACE_DB_BACKUP_ROTATED: low space before $reason (free=$free, need=$need); deleted pre-edit backup ${f.name} ($size bytes, dailyFirst=${f.name in daily}); newest pre-edit backup kept")
                    free = maxOf(freeSpaceProvider(dir), free + size)
                }
                if (free >= need) {
                    val actual = freeSpaceProvider(dir)
                    if (actual < free) AppLogger.w("DbBackup", "FACE_DB_BACKUP_SPACE_CHECK: reported free space $actual after deletion, estimated $free")
                }
            } else {
                AppLogger.w("DbBackup", "FACE_DB_BACKUP_NO_DELETE: deleting all reclaimable backups would not free enough space before $reason (free=$free + reclaimable=$reclaimable < need=$need); no backup deleted, asking the user")
            }
        }
        if (free < need) {
            val msg = "not enough storage for backup before $reason: need $need bytes, free $free bytes"
            AppLogger.e("DbBackup", "FACE_DB_BACKUP_NO_SPACE: $msg")
            return@synchronized BackupResult.Failed(msg, noSpace = true)
        }
        val res = backupOpenDatabase(context, db, reason)
        if (res is BackupResult.Success) rotatePreEdit(context, Limits.FACE_EDIT_BACKUP_KEEP, res.file)
        res
    }

    /** Thrown before any edit is written; the caller releases the face lock, asks the user, and reruns the edit. */
    class ConsentRequired(val reason: String, message: String) : RuntimeException(message)

    class Decision(val reason: String, val consent: Consent) : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
        companion object Key : kotlin.coroutines.CoroutineContext.Key<Decision>
        var used = false
    }

    private val consentMutex = kotlinx.coroutines.sync.Mutex()

    suspend fun askConsent(reason: String, message: String): Consent {
        consentMutex.lock()
        val req = ConsentRequest(reason, message)
        try {
            consentRequest.value = req
            return req.answer.await()
        } finally {
            consentRequest.compareAndSet(req, null)
            consentMutex.unlock()
        }
    }

    /**
     * Returns true when the edit may proceed: a backup was made, or storage was insufficient and the user explicitly
     * chose to continue without a backup for this one edit.
     */
    suspend fun preEditBackup(context: Context, db: PhotoDatabase, reason: String): Boolean {
        val decision = kotlinx.coroutines.currentCoroutineContext()[Decision.Key]?.takeIf { it.reason == reason && !it.used }
        decision?.used = true
        if (decision?.consent == Consent.CANCEL) {
            AppLogger.i("FaceIndex", "FACE_DB_BACKUP_ABORT: $reason aborted; storage insufficient and the user did not confirm continuing without backup")
            return false
        }
        if (decision?.consent == Consent.PROCEED_WITHOUT_BACKUP) {
            // If space became available meanwhile, still make the backup.
            val dir = File(context.filesDir, BACKUP_DIR)
            if (freeSpaceProvider(dir) >= requiredBackupBytes(context, db)) {
                val again = makePreEditBackup(context, db, reason)
                if (again !is BackupResult.Failed) return true
            }
            AppLogger.w("FaceIndex", "FACE_DB_BACKUP_SKIPPED_BY_USER: $reason proceeds without a new backup because storage is insufficient and the user explicitly confirmed")
            return true
        }
        val res = makePreEditBackup(context, db, reason)
        if (res !is BackupResult.Failed) return true
        if (!res.noSpace || !consentUiAvailable) {
            AppLogger.e("FaceIndex", "FACE_DB_BACKUP_ABORT: $reason aborted because DB backup failed: ${res.reason}")
            return false
        }
        throw ConsentRequired(reason, res.reason)
    }

    /** Manual deletion from the in-app backup list. Only files directly inside the backup folder can be deleted. */
    fun deleteBackup(context: Context, file: File): Boolean {
        if (restoreMutex.isLocked) {
            AppLogger.w("DbBackup", "FACE_DB_BACKUP_DELETE_REFUSED: restore in progress; ${file.name} not deleted")
            return false
        }
        return synchronized(editBackupLock) {
            val dir = File(context.filesDir, BACKUP_DIR).canonicalFile
            if (file.canonicalFile.parentFile != dir || !file.name.endsWith(".db")) {
                AppLogger.e("DbBackup", "FACE_DB_BACKUP_DELETE_REFUSED: ${file.name} is not a backup file")
                return@synchronized false
            }
            val size = file.length()
            val ok = deleteBackupFiles(file)
            if (ok) AppLogger.i("DbBackup", "FACE_DB_BACKUP_DELETED: user deleted ${file.name} ($size bytes)")
            else AppLogger.e("DbBackup", "FACE_DB_BACKUP_DELETE_FAILED: could not delete ${file.name}")
            ok
        }
    }

    /** Current DB schema version (Room). Backups with a higher user_version cannot be opened by this app. */
    const val CURRENT_DB_VERSION = 11

    /**
     * v1.0.19: cancels the unique indexing work and blocks until no work with that name is RUNNING/ENQUEUED/BLOCKED.
     * Returns false if it is still active after the wait (caller must not swap the DB then).
     */
    fun cancelIndexingAndWait(context: Context): Boolean {
        val wm = try {
            WorkManager.getInstance(context)
        } catch (_: Throwable) {
            return true // WorkManager not initialised (unit tests): nothing can be running
        }
        return try {
            wm.cancelUniqueWork(IndexingWorker.WORK_NAME).result.get()
            var loggedWaitingRun = false
            while (true) {
                val infos = wm.getWorkInfosForUniqueWork(IndexingWorker.WORK_NAME).get()
                val active = infos.filter {
                    it.state == androidx.work.WorkInfo.State.RUNNING || it.state == androidx.work.WorkInfo.State.ENQUEUED || it.state == androidx.work.WorkInfo.State.BLOCKED
                }
                // v1.0.20: WorkManager can mark cancelled work as finished while doWork is still running; also wait
                // until no doWork execution is active in this process.
                val running = IndexingWorker.activeRuns.get()
                if (active.isEmpty() && running == 0) {
                    AppLogger.i("DbBackup", "FACE_DB_RESTORE_WORKERS_STOPPED: indexing work stopped after cancel (states=${infos.joinToString { it.state.name }}, activeRuns=0)")
                    return true
                }
                if (active.isEmpty() && !loggedWaitingRun) {
                    loggedWaitingRun = true
                    AppLogger.i("DbBackup", "FACE_DB_RESTORE_WORKERS_STOPPED: WorkManager reports no active work but $running doWork execution(s) still running; waiting for them to finish")
                }
                // Still finishing its current photo: keep waiting (no time limit added).
                Thread.sleep(200)
            }
            @Suppress("UNREACHABLE_CODE") true
        } catch (e: Exception) {
            AppLogger.e("DbBackup", "FACE_DB_RESTORE_WORKERS_STOPPED: wait failed: ${e.javaClass.simpleName}: ${e.message}", e)
            false
        }
    }

    /**
     * v1.0.19: copies a user-chosen external backup (SAF) into the app backup folder after an integrity check
     * (SQLite header, quick_check, required tables, user_version <= CURRENT_DB_VERSION). Returns the stored file or null.
     */
    fun importBackupFromUri(context: Context, srcUri: Uri): File? {
        val dir = File(context.filesDir, BACKUP_DIR).apply { mkdirs() }
        val tmp = File(dir, "import_tmp_${timestamp()}.db")
        return try {
            val ins = context.contentResolver.openInputStream(srcUri)
                ?: throw IllegalStateException("openInputStream returned null for $srcUri")
            ins.use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
            val err = checkImportable(tmp)
            if (err != null) {
                tmp.delete()
                AppLogger.e("DbBackup", "FACE_DB_BACKUP_IMPORT_REJECTED: $srcUri failed integrity check: $err")
                return null
            }
            val dest = File(dir, "imported_${timestamp()}.db")
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            val v = readDbMetadata(dest).userVersion
            AppLogger.i("DbBackup", "FACE_DB_BACKUP_IMPORT: imported $srcUri as ${dest.name} (${dest.length()} bytes, user_version=$v, quick_check=ok)")
            dest
        } catch (e: Exception) {
            tmp.delete()
            AppLogger.e("DbBackup", "FACE_DB_BACKUP_IMPORT_REJECTED: ${e.javaClass.simpleName}: ${e.message}", e)
            null
        }
    }

    /** Null if [file] is a usable backup for this app version, otherwise the reason. */
    fun checkImportable(file: File, requirePhotosTable: Boolean = true): String? {
        if (!file.exists() || file.length() < 100L) return "file missing or too small"
        val header = ByteArray(16)
        file.inputStream().use { it.read(header) }
        if (String(header, Charsets.US_ASCII) != "SQLite format 3\u0000") return "not a SQLite database"
        val base = verifyBackupFile(file, expectedVersion = null, expectedFaceCount = null)
        if (base != null) return base
        return try {
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY, NON_DELETING_ERROR_HANDLER).use { sdb ->
                val v = sdb.rawQuery("PRAGMA user_version", null).use { c -> if (c.moveToFirst()) c.getInt(0) else -1 }
                if (v > CURRENT_DB_VERSION) {
                    AppLogger.w("DbBackup", "FACE_DB_BACKUP_IMPORT_REJECTED: backup user_version=$v is newer than app DB version $CURRENT_DB_VERSION")
                    return "backup version $v is newer than this app supports ($CURRENT_DB_VERSION)"
                }
                if (v < 1) return "backup has no schema version"
                val tables = sdb.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null).use { c ->
                    val t = HashSet<String>(); while (c.moveToNext()) t.add(c.getString(0)); t
                }
                if (requirePhotosTable && "photos" !in tables) return "not a photo-search backup (no photos table)"
                null
            }
        } catch (e: Exception) {
            "open/check error: ${e.javaClass.simpleName}: ${e.message}"
        }
    }

    /**
     * Restores a verified backup file over the live database.
     * Validates quick_check on [backupFile] before touching the live DB, closes Room,
     * saves a safety copy of the current DB, replaces the DB and deletes stale WAL/SHM sidecars.
     */
    fun restoreBackup(context: Context, backupFile: File, dbName: String = DB_NAME): Boolean {
        if (!restoreMutex.isLocked) lastRestoreFailureMessage = null
        if (!backupFile.exists() || backupFile.length() == 0L) {
            AppLogger.e("DbBackup", "FACE_DB_RESTORE_FAILED: backup file missing or empty: ${backupFile.absolutePath}")
            return false
        }
        // v1.0.19: same integrity rules as import (header, quick_check, photos table, user_version <= CURRENT_DB_VERSION).
        val check = checkImportable(backupFile, requirePhotosTable = false)
        if (check != null) {
            AppLogger.e("DbBackup", "FACE_DB_RESTORE_FAILED: backup failed integrity check: $check")
            return false
        }
        // v1.0.20: one restore at a time.
        if (!restoreMutex.tryLock()) {
            AppLogger.w("DbBackup", "FACE_DB_RESTORE_FAILED: another restore is already running; refused")
            return false
        }
        restoreClosed = false
        restoreSafety = null
        restoreSwapped = false
        restorePrefs = null
        lastRestoreFailureMessage = null
        var result = false
        try {
            result = restoreLocked(context, backupFile, dbName)
        } finally {
            // Unlock first, then re-subscribe screens (only if the old instance was closed).
            if (PhotoDatabase.isRestoreInProgress) {
                // v1.0.21: open the restored DB (migration + pre-migration backup) here on the restore thread,
                // before unlocking and notifying screens, so the main thread never opens/migrates it.
                // v1.0.23: if the restored DB cannot be opened, the restore is reported as failed.
                if (restoreClosed && !PhotoDatabase.openAfterRestore(context)) {
                    AppLogger.e("DbBackup", "FACE_DB_RESTORE_FAILED: restored DB could not be opened/migrated after the swap; reporting restore as failed")
                    result = false
                    // v1.0.24: automatically put the previous DB back before unlocking.
                    rollbackAfterOpenFailure(context, dbName)
                }
                PhotoDatabase.endRestore(notifyScreens = restoreClosed)
            }
            restoreMutex.unlock()
        }
        return result
    }

    private fun restoreLocked(context: Context, backupFile: File, dbName: String): Boolean {
        try {
            // v1.0.19: cancel the indexing worker and WAIT until it has really stopped before closing/swapping the DB
            // (cancelUniqueWork only requests cancellation). If it does not stop, the restore is refused.
            if (!cancelIndexingAndWait(context.applicationContext)) {
                AppLogger.e("DbBackup", "FACE_DB_RESTORE_FAILED: indexing worker did not stop after cancel; restore refused to avoid writing into a swapped DB")
                return false
            }
            // v1.0.20: lock DB opens BEFORE closing, so no screen/worker can reopen the DB while the file is swapped.
            PhotoDatabase.beginRestore()
            PhotoDatabase.closeInstanceForRestore()
            restoreClosed = true
            val liveFile = context.getDatabasePath(dbName)
            liveFile.parentFile?.mkdirs()
            if (liveFile.exists() && liveFile.length() > 0L) {
                restorePrefs = IndexPrefs.snapshotForRestore(context.applicationContext)
                val safety = prepareDestFile(context, "pre_restore_safety")
                try {
                    SQLiteDatabase.openDatabase(
                        liveFile.path, null, SQLiteDatabase.OPEN_READWRITE, NON_DELETING_ERROR_HANDLER
                    ).use { sdb ->
                        sdb.execSQL("VACUUM INTO " + sqlQuote(safety.absolutePath))
                    }
                } catch (_: Exception) {
                    liveFile.copyTo(safety, overwrite = true)
                }
                restoreSafety = safety
            }
            // v1.0.20: atomic swap: copy to a temp file in the same directory, fsync, then rename over the live DB.
            File(liveFile.path + "-wal").delete()
            File(liveFile.path + "-shm").delete()
            val tmp = File(liveFile.parentFile, liveFile.name + ".restore_tmp")
            java.io.FileInputStream(backupFile).use { ins ->
                java.io.FileOutputStream(tmp).use { out ->
                    ins.copyTo(out)
                    out.flush()
                    out.fd.sync()
                }
            }
            restoreSwapped = true
            try {
                java.nio.file.Files.move(tmp.toPath(), liveFile.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            } catch (e: Exception) {
                AppLogger.w("DbBackup", "FACE_DB_RESTORE_SWAPPED: atomic move failed (${e.javaClass.simpleName}); falling back to rename")
                if (!tmp.renameTo(liveFile)) {
                    tmp.copyTo(liveFile, overwrite = true)
                    tmp.delete()
                }
            }
            File(liveFile.path + "-wal").delete()
            File(liveFile.path + "-shm").delete()
            AppLogger.i("DbBackup", "FACE_DB_RESTORE_SWAPPED: ${backupFile.name} swapped in atomically (${liveFile.length()} bytes)")
            val postCheck = verifyBackupFile(liveFile, expectedVersion = null, expectedFaceCount = null)
            if (postCheck != null) {
                AppLogger.e("DbBackup", "FACE_DB_RESTORE_FAILED: restored DB failed integrity check: $postCheck")
                return false
            }
            // v1.0.18: Run FTS rebuild + sync IndexPrefs (targetGen & backfill flags) + reset FaceIndex cache.
            val restoredMaxGen = rebuildFtsAndReadMaxGen(liveFile)
            IndexPrefs.syncAfterRestore(context.applicationContext, restoredMaxGen)
            AppLogger.i("DbBackup", "FACE_DB_RESTORE_PREFS: synced full_reindex_target_gen=$restoredMaxGen and reset cheap backfill flags")
            FaceIndex.resetCacheIfInitialized()
            AppLogger.i("DbBackup", "FACE_DB_RESTORE: restored ${backupFile.name} (${liveFile.length()} bytes) to $dbName")
            return true
        } catch (e: Exception) {
            AppLogger.e("DbBackup", "FACE_DB_RESTORE_FAILED: ${e.javaClass.simpleName}: ${e.message}", e)
            return false
        }
    }

    /** v1.0.24: user-facing message when the restored DB failed to open; null for other outcomes. */
    @Volatile var lastRestoreFailureMessage: String? = null
        private set

    private fun rollbackAfterOpenFailure(context: Context, dbName: String) {
        val safety = restoreSafety
        if (!restoreSwapped || safety == null || !safety.exists() || safety.length() == 0L) {
            AppLogger.e("DbBackup", "FACE_DB_RESTORE_ROLLBACK_SKIPPED: no pre_restore_safety copy for this restore (swapped=$restoreSwapped)")
            lastRestoreFailureMessage = "복원한 DB를 열 수 없었어요. 이번 복원에서 만든 이전 DB의 안전 사본(pre_restore_safety)을 찾지 못해 자동으로 되돌리지 못했어요. 로그를 확인해 주세요."
            return
        }
        AppLogger.w("DbBackup", "FACE_DB_RESTORE_ROLLBACK_START: automatically restoring previous DB from ${safety.name}")
        var copied = false
        try {
            PhotoDatabase.discardInstanceForRestore()
            val liveFile = context.getDatabasePath(dbName)
            val tmp = File(liveFile.parentFile, liveFile.name + ".rollback_tmp")
            java.io.FileInputStream(safety).use { ins ->
                java.io.FileOutputStream(tmp).use { out ->
                    ins.copyTo(out)
                    out.flush()
                    out.fd.sync()
                }
            }
            File(liveFile.path + "-wal").delete()
            File(liveFile.path + "-shm").delete()
            java.nio.file.Files.move(tmp.toPath(), liveFile.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            File(liveFile.path + "-wal").delete()
            File(liveFile.path + "-shm").delete()
            copied = true
            restorePrefs?.let { IndexPrefs.rollbackRestore(context.applicationContext, it) }
            FaceIndex.resetCacheIfInitialized()
            if (!PhotoDatabase.openAfterRestore(context)) throw IllegalStateException("previous DB could not be opened after rollback")
            AppLogger.i("DbBackup", "FACE_DB_RESTORE_ROLLBACK_DONE: previous DB restored automatically from ${safety.name} and opened; safety copy kept")
            lastRestoreFailureMessage = "복원하려던 DB를 열 수 없어서 복원 실패로 처리했어요. 이전 DB는 안전 사본 '${safety.name}'(pre_restore_safety)에 보관되어 있으며, 그 사본으로 이전 DB를 자동으로 되돌렸어요."
        } catch (e: Exception) {
            AppLogger.e("DbBackup", "FACE_DB_RESTORE_ROLLBACK_FAILED: copied=$copied, safety=${safety.name}: ${e.javaClass.simpleName}: ${e.message}", e)
            lastRestoreFailureMessage = "복원하려던 DB를 열 수 없었고, 이전 DB로 자동으로 되돌리는 것도 실패했어요. 이전 DB는 안전 사본 '${safety.name}'(pre_restore_safety)에 보관되어 있어요. 백업 목록에서 이 사본으로 복원해 주세요."
        }
    }

    private val restoreMutex = java.util.concurrent.locks.ReentrantLock()
    @Volatile private var restoreClosed = false
    private var restoreSafety: File? = null
    private var restoreSwapped = false
    private var restorePrefs: Map<String, Any?>? = null

    private data class DbMeta(val userVersion: Int, val faceCount: Int)

    private fun readDbMetadata(dbFile: File): DbMeta {
        return SQLiteDatabase.openDatabase(
            dbFile.path,
            null,
            SQLiteDatabase.OPEN_READONLY,
            NON_DELETING_ERROR_HANDLER
        ).use { sdb ->
            val ver = sdb.rawQuery("PRAGMA user_version", null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
            val faces = countFacesAndroid(sdb)
            DbMeta(ver, faces)
        }
    }

    private fun countFacesAndroid(sdb: SQLiteDatabase): Int {
        val hasFaces = sdb.rawQuery(
            "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='faces'", null
        ).use { c -> c.moveToFirst() && c.getInt(0) > 0 }
        if (!hasFaces) return -1
        return sdb.rawQuery("SELECT COUNT(*) FROM faces", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    private fun countFacesSupport(sdb: SupportSQLiteDatabase): Int {
        val hasFaces = sdb.query(
            "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='faces'"
        ).use { c -> c.moveToFirst() && c.getInt(0) > 0 }
        if (!hasFaces) return -1
        return sdb.query("SELECT COUNT(*) FROM faces").use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    private fun isVacuumIntoUnsupported(e: SQLiteException): Boolean {
        val m = e.message?.lowercase(Locale.US) ?: return false
        return m.contains("syntax error") && m.contains("into")
    }

    private fun checkpointAndCopy(sdb: SQLiteDatabase, src: File, dest: File) {
        val busy = sdb.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 1
        }
        if (busy != 0) throw IllegalStateException("WAL checkpoint busy (busy=$busy); refusing unsafe raw copy")
        src.copyTo(dest, overwrite = true)
    }

    private fun checkpointAndCopySupport(sdb: SupportSQLiteDatabase, src: File, dest: File) {
        val busy = sdb.query("PRAGMA wal_checkpoint(TRUNCATE)").use { c ->
            if (c.moveToFirst()) c.getInt(0) else 1
        }
        if (busy != 0) throw IllegalStateException("WAL checkpoint busy (busy=$busy); refusing unsafe raw copy")
        src.copyTo(dest, overwrite = true)
    }

    private fun prepareDestFile(context: Context, reason: String): File {
        val dir = File(context.filesDir, BACKUP_DIR)
        if (!dir.exists() && !dir.mkdirs()) {
            throw IllegalStateException("Could not create backup directory: ${dir.absolutePath}")
        }
        val safeReason = reason.replace(Regex("[^A-Za-z0-9_.-]"), "_")
        return File(dir, "photo_search_${safeReason}_${timestamp()}.db")
    }

    private fun verifyAndFinalize(
        dest: File,
        expectedVersion: Int,
        expectedFaceCount: Int,
        reason: String,
        usedFallback: Boolean
    ): BackupResult {
        val err = verifyBackupFile(dest, expectedVersion, expectedFaceCount)
        if (err != null) {
            dest.delete()
            AppLogger.e("DbBackup", "FACE_DB_BACKUP_FAILED: verification failed for ${dest.name} ($reason): $err")
            return BackupResult.Failed("verification failed: $err")
        }
        val mode = if (usedFallback) "wal_checkpoint_truncate" else "VACUUM_INTO"
        AppLogger.i(
            "DbBackup",
            "FACE_DB_BACKUP: backed up $DB_NAME (${dest.length()} bytes) to ${dest.name} " +
                "(reason=$reason, mode=$mode, user_version=$expectedVersion, faces=$expectedFaceCount, quick_check=ok)"
        )
        return BackupResult.Success(dest, expectedVersion, expectedFaceCount)
    }

    /** Returns null if OK, or an error description if verification failed. */
    fun verifyBackupFile(file: File, expectedVersion: Int?, expectedFaceCount: Int?): String? {
        if (!file.exists() || file.length() == 0L) return "file missing or empty"
        return try {
            SQLiteDatabase.openDatabase(
                file.path,
                null,
                SQLiteDatabase.OPEN_READONLY,
                NON_DELETING_ERROR_HANDLER
            ).use { sdb ->
                val qc = sdb.rawQuery("PRAGMA quick_check", null).use { c ->
                    if (c.moveToFirst()) c.getString(0) else ""
                }
                if (!qc.equals("ok", ignoreCase = true)) return "quick_check=$qc"
                if (expectedVersion != null) {
                    val v = sdb.rawQuery("PRAGMA user_version", null).use { c ->
                        if (c.moveToFirst()) c.getInt(0) else -1
                    }
                    if (v != expectedVersion) return "user_version mismatch: got $v expected $expectedVersion"
                }
                if (expectedFaceCount != null && expectedFaceCount >= 0) {
                    val fc = countFacesAndroid(sdb)
                    if (fc != expectedFaceCount) return "face count mismatch: got $fc expected $expectedFaceCount"
                }
                null
            }
        } catch (e: Exception) {
            "open/check error: ${e.javaClass.simpleName}: ${e.message}"
        }
    }
}
