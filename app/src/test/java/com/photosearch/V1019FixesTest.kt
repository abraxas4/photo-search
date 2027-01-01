package com.photosearch

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.photosearch.data.FaceAssignmentEntity
import com.photosearch.data.FaceEntity
import com.photosearch.data.PersonEntity
import com.photosearch.data.PhotoDatabase
import com.photosearch.data.PhotoEntity
import com.photosearch.faces.DetectedFace
import com.photosearch.faces.FaceClustering
import com.photosearch.faces.FaceIndex
import com.photosearch.ml.ObjectDetector
import com.photosearch.ml.TextRecognizer
import com.photosearch.repository.PhotoRepository
import com.photosearch.utils.DbBackup
import com.photosearch.utils.Limits
import com.photosearch.utils.TextNormalizer
import com.photosearch.utils.UpdateGuard
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V1019FixesTest {
    private lateinit var ctx: Context
    private lateinit var db: PhotoDatabase
    private lateinit var repo: PhotoRepository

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
        repo = PhotoRepository(db.photoDao(), ctx.contentResolver, TextRecognizer(), ObjectDetector(ctx), ctx)
    }

    private fun vec(vararg v: Float): FloatArray {
        val a = FloatArray(128)
        for (i in v.indices) a[i] = v[i]
        return FaceClustering.l2normalize(a)
    }

    private fun photo(uri: String, ocr: String = "", date: String = "") =
        PhotoEntity(contentUri = uri, dateModified = 1, size = 1, ocrText = ocr, phoneNumbers = "[]", tags = "[]", isBusinessCard = false, indexedAt = 1, dateTags = date)

    // ---- HIGH: IoU-only 1:1 matching, neighbour never gets the confirmed name ----

    @Test
    fun centerDistanceRuleRemovedFromLimits() {
        assertTrue(Limits::class.java.declaredFields.none { it.name.contains("CENTER_DIST") })
        assertFalse(Limits.describe().contains("CENTER_DIST"))
    }

    @Test
    fun confirmedFaceNotDetectedNeighbourDetectedDoesNotInheritName() = runBlocking {
        val fi = FaceIndex.get(ctx)
        val dao = db.faceDao()
        val son = dao.insertPerson(PersonEntity(name = "아들", createdAt = 1))
        val dad = dao.insertPerson(PersonEntity(name = "아빠", createdAt = 1))
        // son confirmed at [0.10,0.20]; dad unconfirmed right next to him, centres 0.12 apart, boxes do not overlap
        val sonId = dao.insertFace(FaceEntity(photoUri = "g", boxLeft = 0.10f, boxTop = 0.30f, boxRight = 0.20f, boxBottom = 0.45f, embedding = FaceClustering.toBytes(vec(1f, 0f)), personId = son, createdAt = 1, confirmed = 1))
        val dadId = dao.insertFace(FaceEntity(photoUri = "g", boxLeft = 0.22f, boxTop = 0.30f, boxRight = 0.32f, boxBottom = 0.45f, embedding = FaceClustering.toBytes(vec(0f, 1f)), personId = dad, createdAt = 1, confirmed = 0))
        // reindex detects only the dad (slightly shifted)
        fi.assignFaces("g", listOf(DetectedFace(0.225f, 0.30f, 0.325f, 0.45f, vec(0f, 1f), aligned = true)))
        val faces = dao.getFacesForPhoto("g").associateBy { it.id }
        val sonAfter = faces[sonId]!!
        assertEquals(son, sonAfter.personId)
        assertEquals(1, sonAfter.confirmed)
        assertEquals(1, sonAfter.orphaned)
        assertEquals(0.10f, sonAfter.boxLeft, 1e-6f)
        val dadAfter = faces[dadId]!!
        assertEquals(dad, dadAfter.personId)
        assertEquals(0.225f, dadAfter.boxLeft, 1e-6f)
    }

    @Test
    fun allFacesMatchedTogetherSoConfirmedDoesNotStealBetterOverlappingUnconfirmed() = runBlocking {
        val dao = db.faceDao()
        val fi = FaceIndex.get(ctx)
        val a = dao.insertPerson(PersonEntity(name = "A", createdAt = 1))
        val b = dao.insertPerson(PersonEntity(createdAt = 1))
        // confirmed box and unconfirmed box overlap; detection equals the unconfirmed box exactly
        val confId = dao.insertFace(FaceEntity(photoUri = "m", boxLeft = 0.10f, boxTop = 0.10f, boxRight = 0.30f, boxBottom = 0.30f, embedding = FaceClustering.toBytes(vec(1f, 0f)), personId = a, createdAt = 1, confirmed = 1))
        val uncId = dao.insertFace(FaceEntity(photoUri = "m", boxLeft = 0.16f, boxTop = 0.10f, boxRight = 0.36f, boxBottom = 0.30f, embedding = FaceClustering.toBytes(vec(0f, 1f)), personId = b, createdAt = 1, confirmed = 0))
        fi.assignFaces("m", listOf(DetectedFace(0.16f, 0.10f, 0.36f, 0.30f, vec(0f, 1f), aligned = true)))
        val faces = dao.getFacesForPhoto("m").associateBy { it.id }
        assertEquals(0.16f, faces[uncId]!!.boxLeft, 1e-6f)
        assertEquals(b, faces[uncId]!!.personId)
        assertEquals(1, faces[confId]!!.orphaned)
        assertEquals(a, faces[confId]!!.personId)
    }

    @Test
    fun orphanReusedWhenRedetectedAndExcludedFromAnchorsWhileOrphaned() = runBlocking {
        val dao = db.faceDao()
        val fi = FaceIndex.get(ctx)
        val a = dao.insertPerson(PersonEntity(name = "A", createdAt = 1))
        val id = dao.insertFace(FaceEntity(photoUri = "o", boxLeft = 0.1f, boxTop = 0.1f, boxRight = 0.3f, boxBottom = 0.3f, embedding = FaceClustering.toBytes(vec(1f, 0f)), personId = a, createdAt = 1, confirmed = 1))
        fi.assignFaces("o", emptyList())
        assertEquals(1, dao.getFace(id)!!.orphaned)
        var plan = fi.planReclassify()
        assertEquals(0, plan.confirmedAnchorsCount)
        // same face detected again at the same place -> reuse the orphan row, no duplicate
        fi.assignFaces("o", listOf(DetectedFace(0.1f, 0.1f, 0.3f, 0.3f, vec(0.9f, 0.1f), aligned = true)))
        val faces = dao.getFacesForPhoto("o")
        assertEquals(1, faces.size)
        assertEquals(id, faces[0].id)
        assertEquals(0, faces[0].orphaned)
        assertEquals("ORPHAN_REUSED", dao.getLatestAssignmentForFace(id)?.path)
        plan = fi.planReclassify()
        assertEquals(1, plan.confirmedAnchorsCount)
    }

    @Test
    fun inPlaceUpdateRefreshesEmbedding() = runBlocking {
        val dao = db.faceDao()
        val fi = FaceIndex.get(ctx)
        val a = dao.insertPerson(PersonEntity(name = "A", createdAt = 1))
        val id = dao.insertFace(FaceEntity(photoUri = "e", boxLeft = 0.1f, boxTop = 0.1f, boxRight = 0.3f, boxBottom = 0.3f, embedding = FaceClustering.toBytes(vec(1f, 0f)), personId = a, createdAt = 1, confirmed = 1))
        val newE = vec(0f, 1f)
        fi.assignFaces("e", listOf(DetectedFace(0.11f, 0.1f, 0.31f, 0.3f, newE, aligned = true)))
        val stored = FaceClustering.fromBytes(dao.getFace(id)!!.embedding)
        assertTrue(FaceClustering.cosine(stored, newE) > 0.999f)
    }

    // ---- MEDIUM: move-excluded confirmed faces are not anchors ----

    @Test
    fun moveExcludedConfirmedFaceIsNotAnchorUnlessConfirmedLater() = runBlocking {
        val dao = db.faceDao()
        val fi = FaceIndex.get(ctx)
        val a = dao.insertPerson(PersonEntity(name = "A", createdAt = 1))
        val f1 = dao.insertFace(FaceEntity(photoUri = "x1", boxLeft = 0f, boxTop = 0f, boxRight = 0.2f, boxBottom = 0.2f, embedding = FaceClustering.toBytes(vec(1f, 0f)), personId = a, createdAt = 1, confirmed = 1))
        val f2 = dao.insertFace(FaceEntity(photoUri = "x2", boxLeft = 0f, boxTop = 0f, boxRight = 0.2f, boxBottom = 0.2f, embedding = FaceClustering.toBytes(vec(1f, 0f)), personId = a, createdAt = 1, confirmed = 1))
        dao.insertAssignment(FaceAssignmentEntity(faceId = f1, personId = a, source = "manual", path = "MOVE_EXCLUDED_CONFIRMED", createdAt = 1))
        dao.insertAssignment(FaceAssignmentEntity(faceId = f2, personId = a, source = "manual", path = "MOVE_EXCLUDED_CONFIRMED", createdAt = 1))
        dao.insertAssignment(FaceAssignmentEntity(faceId = f2, personId = a, source = "manual", path = "MANUAL_CONFIRM", createdAt = 2))
        assertEquals(listOf(f1), dao.getMoveExcludedConfirmedFaceIds())
        assertEquals(1, fi.planReclassify().confirmedAnchorsCount)
    }

    // ---- LOW: deferred moves count only the latest decision ----

    @Test
    fun deferredMovesUseLatestDecisionOnly() = runBlocking {
        val dao = db.faceDao()
        val a = dao.insertPerson(PersonEntity(createdAt = 1))
        val f1 = dao.insertFace(FaceEntity(photoUri = "d1", boxLeft = 0f, boxTop = 0f, boxRight = 0.2f, boxBottom = 0.2f, embedding = FaceClustering.toBytes(vec(1f, 0f)), personId = a, createdAt = 1))
        val f2 = dao.insertFace(FaceEntity(photoUri = "d2", boxLeft = 0f, boxTop = 0f, boxRight = 0.2f, boxBottom = 0.2f, embedding = FaceClustering.toBytes(vec(1f, 0f)), personId = a, createdAt = 1))
        dao.insertAssignment(FaceAssignmentEntity(faceId = f1, personId = a, source = "reindex", path = "REINDEX_MOVE_DEFERRED", createdAt = 1))
        dao.insertAssignment(FaceAssignmentEntity(faceId = f1, personId = a, source = "reindex", path = "REINDEX_KEPT", createdAt = 2))
        dao.insertAssignment(FaceAssignmentEntity(faceId = f2, personId = a, source = "reindex", path = "REINDEX_KEPT", createdAt = 1))
        dao.insertAssignment(FaceAssignmentEntity(faceId = f2, personId = a, source = "reindex", path = "REINDEX_MOVE_DEFERRED", createdAt = 2))
        assertEquals(listOf(f2), dao.getDeferredMoveFaceIds())
    }

    // ---- MEDIUM: Latin attached to Hangul / digits ----

    @Test
    fun scriptBoundarySplitAndSearch() = runBlocking {
        assertEquals("LG전자", TextNormalizer.normalize("LG전자")) // v1.0.20: stored/display text keeps the original
        assertEquals("LG 전자", TextNormalizer.splitScriptBoundaries("LG전자"))
        assertEquals("iPhone으로", TextNormalizer.normalize("iPhone으로"))
        assertEquals("iPhone 으로", TextNormalizer.splitScriptBoundaries("iPhone으로"))
        assertEquals("2024년", TextNormalizer.normalize("2024년")) // v1.0.20: digit-Hangul is not split
        assertEquals("LG 전자", TextNormalizer.normalize("LG 전자"))
        assertEquals("credit card", TextNormalizer.normalize("credit card"))
        val pDao = db.photoDao()
        // simulate rows indexed by an older version (unsplit), then backfill without ML
        pDao.insertPhoto(photo("lg", "LG전자 서비스센터"))
        pDao.insertPhoto(photo("ip", "iPhone으로 찍음"))
        pDao.insertPhoto(photo("yr", "", date = "2024년"))
        pDao.insertPhoto(photo("cc", "VISA credit card"))
        pDao.insertPhoto(photo("car", "red car"))
        pDao.insertPhoto(photo("sb", "starbucks"))
        ctx.getSharedPreferences("indexing", Context.MODE_PRIVATE).edit().putInt("text_norm_backfill_version", 1).commit()
        TextNormalizer.applyToExisting(ctx, db)
        assertEquals("LG전자 서비스센터", pDao.getPhotoByUri("lg")!!.ocrText) // v1.0.20: original kept for display
        suspend fun uris(q: String) = repo.searchPhotosOnce(q).map { it.contentUri }.toSet()
        assertEquals(setOf("lg"), uris("LG"))
        assertEquals(setOf("lg"), uris("lg"))
        assertEquals(setOf("ip"), uris("iphone"))
        assertEquals(setOf("yr"), uris("2024"))
        assertEquals(setOf("car"), uris("car"))
        assertEquals(setOf("sb"), uris("starbucks"))
        // newly indexed text is split at index time too
        photo("kt", TextNormalizer.normalize("KT에서 온 문자")).let { pDao.insertPhoto(it.copy(searchText = TextNormalizer.buildSearchText(it.ocrText, it.locationTags, it.landmarkTags, it.personNames, it.dateTags))) }
        assertEquals(setOf("kt"), uris("kt"))
    }

    // ---- MEDIUM: repository follows the DB instance after restore ----

    @Test
    fun repositoryUsesNewDbInstanceAfterRestore() = runBlocking {
        val pDao = db.photoDao()
        pDao.insertPhoto(photo("keep", "백업시점"))
        val backup = (DbBackup.createManualBackup(ctx) as DbBackup.BackupResult.Success).file
        pDao.insertPhoto(photo("later", "백업이후"))
        assertEquals(2, repo.getIndexedCount().first())
        val epochBefore = PhotoDatabase.dbEpoch.value
        assertTrue(DbBackup.restoreBackup(ctx, backup))
        assertTrue(PhotoDatabase.dbEpoch.value > epochBefore)
        // same repository object now reads the restored DB
        assertEquals(1, repo.getIndexedCount().first())
        assertEquals(setOf("keep"), repo.searchPhotosOnce("백업시점").map { it.contentUri }.toSet())
    }

    // ---- MEDIUM: import external backup with integrity check ----

    @Test
    fun importExternalBackupChecksIntegrity() = runBlocking {
        db.photoDao().insertPhoto(photo("k", "x"))
        val backup = (DbBackup.createManualBackup(ctx) as DbBackup.BackupResult.Success).file
        val imported = DbBackup.importBackupFromUri(ctx, Uri.fromFile(backup))
        assertNotNull(imported)
        assertTrue(imported!!.name.startsWith("imported_"))
        assertTrue(DbBackup.listBackups(ctx).any { it.name == imported.name })

        val junk = File(ctx.cacheDir, "junk.db").apply { writeText("this is not a database at all, just text".repeat(10)) }
        assertNull(DbBackup.importBackupFromUri(ctx, Uri.fromFile(junk)))

        val newer = File(ctx.cacheDir, "newer.db")
        backup.copyTo(newer, overwrite = true)
        android.database.sqlite.SQLiteDatabase.openDatabase(newer.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READWRITE).use { it.version = 11 }
        assertNotNull(DbBackup.checkImportable(newer))
        assertNull(DbBackup.importBackupFromUri(ctx, Uri.fromFile(newer)))
        assertFalse(DbBackup.restoreBackup(ctx, newer))
    }

    // ---- LOW: backup version check targets v9 ----

    @Test
    fun backupBeforeMigrationTargetsCurrentVersion9() {
        assertEquals(10, DbBackup.CURRENT_DB_VERSION)
        val src = File("src/main/java/com/photosearch/data/PhotoDatabase.kt").readText()
        assertTrue(src.contains("backupBeforeMigrationIfNeeded(context.applicationContext, 10)"))
    }

    // ---- LOW: unfinished full reindex held after update ----

    @Test
    fun unfinishedFullReindexHeldAfterUpdateUntilUserContinues() = runBlocking {
        db.photoDao().insertPhoto(photo("old", "x").copy(indexGen = 0))
        com.photosearch.utils.IndexPrefs.requestFullReindex(ctx, 0)
        val prefs = ctx.getSharedPreferences("indexing", Context.MODE_PRIVATE)
        prefs.edit().putInt("last_seen_version_code", 19).commit()
        UpdateGuard.onAppStart(ctx)
        assertTrue(UpdateGuard.isFullReindexHeld(ctx))
        UpdateGuard.decide(ctx, resume = false)
        assertTrue(UpdateGuard.isFullReindexHeld(ctx))
        UpdateGuard.decide(ctx, resume = true)
        assertFalse(UpdateGuard.isFullReindexHeld(ctx))
        // same version again: no new hold
        UpdateGuard.onAppStart(ctx)
        assertFalse(UpdateGuard.isFullReindexHeld(ctx))
    }
}
