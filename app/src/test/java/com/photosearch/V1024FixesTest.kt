
package com.photosearch

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.photosearch.faces.FaceClustering
import com.photosearch.faces.DetectedFace
import com.photosearch.utils.AppLogger
import com.photosearch.data.FaceEntity
import com.photosearch.data.PersonEntity
import com.photosearch.data.PhotoDatabase
import com.photosearch.data.PhotoEntity
import com.photosearch.faces.FaceIndex
import com.photosearch.utils.DbBackup
import com.photosearch.utils.SearchQueryBuilder
import com.photosearch.utils.TextNormalizer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V1024FixesTest {
    private lateinit var ctx: Context
    private lateinit var db: PhotoDatabase
    private lateinit var repo: com.photosearch.repository.PhotoRepository
    private val rnd = Random(7)

    @Before
    fun setUp() {
        PhotoDatabase.closeInstance()
        val fiField = FaceIndex::class.java.getDeclaredField("instance")
        fiField.isAccessible = true
        fiField.set(null, null)
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getDatabasePath("photo_search.db").delete()
        File(ctx.getDatabasePath("photo_search.db").path + "-wal").delete()
        ctx.getSharedPreferences("indexing", Context.MODE_PRIVATE).edit().clear().commit()
        File(ctx.filesDir, DbBackup.BACKUP_DIR).deleteRecursively()
        db = PhotoDatabase.getInstance(ctx)
        repo = com.photosearch.repository.PhotoRepository(db.photoDao(), ctx.contentResolver, com.photosearch.ml.TextRecognizer(), com.photosearch.ml.ObjectDetector(ctx), ctx)
    }

    private suspend fun put(uri: String, ocr: String = "", date: String = "") {
        db.photoDao().insertPhoto(
            PhotoEntity(
                contentUri = uri, dateModified = 1, size = 1, ocrText = ocr, phoneNumbers = "[]", tags = "[]",
                isBusinessCard = false, indexedAt = 1, dateTags = date,
                searchText = TextNormalizer.buildSearchText(ocr, "", "", "", date)
            )
        )
    }

    private suspend fun uris(q: String) = repo.searchPhotosOnce(q).map { it.contentUri }.toSet()
    // ---- MEDIUM 2 ----
    @Test
    fun monthLikeTokensDoNotMatchInsideLongerNumbers() = runBlocking<Unit> {
        val cases = listOf(Triple("1월초", "11월초", "a"), Triple("1월호", "11월호", "b"), Triple("2월말", "12월말", "c"))
        for ((q, longer, id) in cases) {
            put("$id-exact", ocr = "$q 여행")
            put("$id-longer", ocr = "$longer 여행")
            put("$id-year", ocr = "2024년$q 기록")
            put("$id-both", ocr = "$longer 그리고 $q")
        }
        put("mar", date = "2024, March/3월, 2024-03, 2024년")
        put("jan", date = "2024, January/1월, 2024-01, 2024년")
        val log = startLog()
        for ((q, _, id) in cases) {
            assertEquals(q, setOf("$id-exact", "$id-year", "$id-both"), uris(q))
            assertTrue(q, log.readText().lines().any { it.contains("SEARCH_MONTH_BOUNDARY_FILTER") && it.contains("term='$q'") })
        }
        assertTrue(uris("3월초에").isEmpty())
        put("cho", ocr = "3월초 일정")
        assertEquals(setOf("cho"), uris("3월초에"))
        stopLog()
    }

    private fun startLog(): File {
        val f = File(ctx.cacheDir, "v1024-log.txt")
        f.writeText("")
        val field = AppLogger::class.java.getDeclaredField("logFile")
        field.isAccessible = true
        previousLog = field.get(null) as File?
        field.set(null, f)
        return f
    }
    private var previousLog: File? = null
    private fun stopLog() {
        val field = AppLogger::class.java.getDeclaredField("logFile")
        field.isAccessible = true
        field.set(null, previousLog)
    }

    // ---- MEDIUM 1 ----
    private class Scene(val src: Long, val tgt: Long, val picked: Long, val along: Long, val later: Long, val alongEmb: FloatArray)

    private fun v(a: Float, b: Float, c: Float) = FaceClustering.l2normalize(floatArrayOf(a, b, c) + FloatArray(125))

    private suspend fun scene(prefix: String): Scene {
        val dao = db.faceDao()
        val src = dao.insertPerson(PersonEntity(name = "사람A", createdAt = 1))
        val tgt = dao.insertPerson(PersonEntity(name = "사람B", createdAt = 1))
        suspend fun f(name: String, emb: FloatArray, p: Long, conf: Int): Long {
            val uri = "content://media/external/images/media/$prefix-$name"
            put(uri)
            return dao.insertFace(FaceEntity(photoUri = uri, boxLeft = 0f, boxTop = 0f, boxRight = 0.2f, boxBottom = 0.2f,
                embedding = FaceClustering.toBytes(emb), personId = p, createdAt = 1, confirmed = conf, aligned = 1))
        }
        f("s1", v(1f, 0f, 0f), src, 1)
        val picked = f("s2", v(0.3f, 0.95f, 0f), src, 0)
        val alongEmb = v(0.1f, 0.99f, 0f)
        val along = f("s3", alongEmb, src, 0)
        val later = f("s4", v(1f, 0f, 0f), src, 0)
        f("t1", v(0f, 1f, 0f), tgt, 1)
        return Scene(src, tgt, picked, along, later, alongEmb)
    }

    @Test
    fun explicitlyExcludedFaceIsLearnedAndNotProposedAgain() = runBlocking<Unit> {
        val fi = FaceIndex.get(ctx)
        val dao = db.faceDao()
        val s = scene("explicit")
        val plan = fi.planMove(s.picked, s.tgt)!!
        assertTrue(plan.moves.any { it.faceId == s.along })
        val log = startLog()
        try {
            fi.applyMove(plan, excluded = setOf(s.along), learnExcluded = true)
            val text = log.readText()
            val lines = text.lines().filter { it.contains("FACE_MOVE_EXCLUDED_") || it.contains("FACE_MOVE_LEARNED_SUMMARY") || it.contains("FACE_MOVE_UNCHECKED_NOT_LEARNED") }
            assertTrue(lines.any { it.contains("FACE_MOVE_EXCLUDED_LEARNED: 1 faces explicitly excluded by the user stayed on person ${s.src}; +1 learned as '아님' for person ${s.tgt}") })
            assertTrue(lines.any { it.contains("FACE_MOVE_LEARNED_SUMMARY") && it.contains("learnExcluded=true") })
            assertFalse(lines.any { it.contains("FACE_MOVE_UNCHECKED_NOT_LEARNED") || it.contains("MovePlan(") || it.contains("content://") || it.contains("explicit-") })
        } finally { stopLog() }
        assertEquals(s.src, dao.getFace(s.along)!!.personId)
        assertEquals(0, dao.getFace(s.along)!!.confirmed)
        assertTrue(dao.getRejectsForPerson(s.tgt).any { it.faceId == s.along })

        val again = fi.planMove(s.later, s.tgt)!!
        assertFalse("excluded face proposed again by a later move", again.moves.any { it.faceId == s.along })
        assertFalse("excluded face proposed by reclassify", fi.planReclassify().changes.any { it.faceId == s.along && it.toPersonId == s.tgt })

        val uri = dao.getFace(s.along)!!.photoUri
        fi.assignFaces(uri, listOf(DetectedFace(0.7f, 0.7f, 0.9f, 0.9f, s.alongEmb, true)))
        val after = dao.getFacesForPhoto(uri)
        assertEquals(1, after.size)
        assertFalse("rotated reanalysis assigned the excluded face to the target", after.any { it.personId == s.tgt })
    }

    @Test
    fun uncheckedFaceStaysUnlearnedAndLogsOnlyIds() = runBlocking<Unit> {
        val fi = FaceIndex.get(ctx)
        val dao = db.faceDao()
        val s = scene("unchecked")
        val plan = fi.planMove(s.picked, s.tgt)!!
        assertTrue(plan.moves.any { it.faceId == s.along })
        val log = startLog()
        try {
            fi.applyMove(plan, excluded = setOf(s.along), learnExcluded = false)
            val lines = log.readText().lines().filter { it.contains("FACE_MOVE_EXCLUDED_") || it.contains("FACE_MOVE_LEARNED_SUMMARY") || it.contains("FACE_MOVE_UNCHECKED_NOT_LEARNED") }
            assertTrue(lines.any { it.contains("FACE_MOVE_UNCHECKED_NOT_LEARNED: 1 unchecked move-along faces stayed on person ${s.src} and were NOT learned as '아님' for person ${s.tgt}") })
            assertTrue(lines.any { it.contains("FACE_MOVE_LEARNED_SUMMARY: learned '아님' +1 (picked face on source ${s.src}: +1;") })
            assertFalse(lines.any { it.contains("FACE_MOVE_EXCLUDED_LEARNED") || it.contains("MovePlan(") || it.contains("content://") || it.contains("unchecked-") })
        } finally { stopLog() }
        assertEquals(s.src, dao.getFace(s.along)!!.personId)
        assertTrue(dao.getRejectsForPerson(s.tgt).none { it.faceId == s.along })

        // Control: without learning, reanalysis at a different position assigns the face to the target.
        val uri = dao.getFace(s.along)!!.photoUri
        fi.assignFaces(uri, listOf(DetectedFace(0.7f, 0.7f, 0.9f, 0.9f, s.alongEmb, true)))
        assertTrue(dao.getFacesForPhoto(uri).any { it.personId == s.tgt })
    }

    @Test
    fun peopleScreenAndLegacyReviewPassDifferentLearningFlags() {
        val p = File("src/main/java/com/photosearch/ui/PeopleScreen.kt").readText()
        assertTrue(p.contains("vm.applyMove(mp, excluded, learnExcluded = false)"))
        assertTrue(p.contains("vm.applyMove(pl, ex, learnExcluded = true)"))
        val main = File("src/main/java/com/photosearch")
        val pattern = Regex("""\$[A-Za-z_]\w*\.[A-Za-z_]""")
        val found = main.walkTopDown().filter { it.isFile && it.extension == "kt" }.flatMap { f ->
            f.readLines().mapIndexedNotNull { i, l ->
                if (pattern.containsMatchIn(l)) l.trim() else null
            }
        }.toList()
        // The remaining ones are literal file extensions after a string value, which is correct.
        assertEquals(
            setOf(
                "private fun modelPath(continent: String) = \"landmark_models/\$continent.tflite\"",
                "val out = File(dir, \"photo-search-logs-\$stamp.txt\")"
            ),
            found.toSet()
        )
    }

    // ---- LOW: rollback when restored DB cannot be opened ----
    @Test
    fun failedOpenAfterRestoreRollsBackToSafetyCopy() = runBlocking<Unit> {
        put("previous", ocr = "이전 사진")
        val prefs = ctx.getSharedPreferences("indexing", Context.MODE_PRIVATE)
        prefs.edit().putInt("full_reindex_target_gen", 7).putInt("text_norm_backfill_version", 5).commit()

        val bad = File(ctx.cacheDir, "incompatible-backup.db")
        bad.delete()
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(bad, null).use { d ->
            d.execSQL("CREATE TABLE photos (contentUri TEXT PRIMARY KEY)")
            d.version = 11
        }
        assertEquals(null, DbBackup.checkImportable(bad, requirePhotosTable = false))

        val log = startLog()
        try {
            assertFalse(DbBackup.restoreBackup(ctx, bad))
            val safety = File(ctx.filesDir, DbBackup.BACKUP_DIR).listFiles()!!.filter { it.name.contains("pre_restore_safety") }
            assertEquals(1, safety.size)
            val msg = DbBackup.lastRestoreFailureMessage ?: ""
            assertTrue(msg, msg.contains(safety[0].name) && msg.contains("자동으로 되돌렸어요"))
            assertTrue(log.readText().contains("FACE_DB_RESTORE_ROLLBACK_START"))
            assertTrue(log.readText().contains("FACE_DB_RESTORE_ROLLBACK_DONE"))
        } finally { stopLog() }

        db = PhotoDatabase.getInstance(ctx)
        assertEquals("이전 사진", db.photoDao().getPhotoByUri("previous")!!.ocrText)
        assertEquals(7, prefs.getInt("full_reindex_target_gen", -1))
        assertEquals(5, prefs.getInt("text_norm_backfill_version", -1))
        assertFalse(PhotoDatabase.isRestoreInProgress)

        val good = (DbBackup.createManualBackup(ctx) as DbBackup.BackupResult.Success).file
        assertTrue(DbBackup.restoreBackup(ctx, good))
        assertEquals(null, DbBackup.lastRestoreFailureMessage)
        bad.delete()
    }
}
