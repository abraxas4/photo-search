package com.photosearch

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.sqlite.db.SupportSQLiteOpenHelper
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
import com.photosearch.utils.ImageOrientation
import com.photosearch.utils.IndexPrefs
import com.photosearch.utils.Limits
import com.photosearch.utils.SearchQueryBuilder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V1018FixesTest {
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
        ctx.getSharedPreferences("indexing", Context.MODE_PRIVATE).edit().clear().commit()
        db = PhotoDatabase.getInstance(ctx)
        repo = PhotoRepository(db.photoDao(), ctx.contentResolver, TextRecognizer(), ObjectDetector(ctx), ctx)
    }

    private fun vec(vararg v: Float): FloatArray {
        val a = FloatArray(128)
        for (i in v.indices) a[i] = v[i]
        return FaceClustering.l2normalize(a)
    }

    // ---- HIGH 1: Decode-time orientation for all formats (synthetic bitmaps) ----

    @Test
    fun orientationDecisionAndSyntheticBitmapRotation() {
        // 1. Raw landscape 400x300 with EXIF 90deg, decoded still 400x300 -> must rotate to 300x400
        val rawBmp = Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888)
        val rotated = ImageOrientation.rotateBitmapIfNeeded(
            src = rawBmp, exifDegrees = 90, exifFlipped = false,
            rawWidth = 400, rawHeight = 300, uriLabel = "test://heic_not_rotated"
        )
        assertEquals(300, rotated.width)
        assertEquals(400, rotated.height)
        rotated.recycle()

        // 2. Raw landscape 400x300 with EXIF 90deg, decoder ALREADY rotated to 300x400 -> must NOT double-rotate
        val alreadyBmp = Bitmap.createBitmap(300, 400, Bitmap.Config.ARGB_8888)
        val kept = ImageOrientation.rotateBitmapIfNeeded(
            src = alreadyBmp, exifDegrees = 90, exifFlipped = false,
            rawWidth = 400, rawHeight = 300, uriLabel = "test://heic_already_rotated"
        )
        assertSame(alreadyBmp, kept)
        assertEquals(300, kept.width)
        assertEquals(400, kept.height)
        kept.recycle()

        // 3. Oriented header dims (from ImageDecoder) work even when EXIF raw dims are absent
        assertEquals(
            ImageOrientation.Decision.ALREADY_APPLIED,
            ImageOrientation.decideOrientation(300, 400, 270, false, orientedWidth = 300, orientedHeight = 400)
        )
        assertEquals(
            ImageOrientation.Decision.APPLY_EXIF,
            ImageOrientation.decideOrientation(400, 300, 270, false, orientedWidth = 300, orientedHeight = 400)
        )

        // 4. EXIF 180deg applies rotation (preserves 400x300)
        val bmp180 = Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888)
        val rot180 = ImageOrientation.rotateBitmapIfNeeded(bmp180, 180, false, 400, 300, uriLabel = "test://180")
        assertEquals(400, rot180.width)
        assertEquals(300, rot180.height)
        rot180.recycle()

        // 5. EXIF 0deg -> NO_EXIF_ROTATION
        val bmp0 = Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888)
        val kept0 = ImageOrientation.rotateBitmapIfNeeded(bmp0, 0, false, 400, 300, uriLabel = "test://0")
        assertSame(bmp0, kept0)
        kept0.recycle()
    }

    // ---- HIGH 2 + LOW 1: Confirmed faces matched by IoU/center-dist, unmatched kept as orphaned, legacy_confirmed preserved ----

    @Test
    fun confirmedFaceShiftedBoxMatchedAndUnmatchedKeptOrphanedAndLegacySourcePreserved() = runBlocking {
        val fi = FaceIndex.get(ctx)
        val dao = db.faceDao()
        val eA = vec(1f, 0f, 0f)
        val eB = vec(0f, 1f, 0f)
        val pA = dao.insertPerson(PersonEntity(name = "철수", createdAt = 1))
        val pB = dao.insertPerson(PersonEntity(name = "영희", createdAt = 1))

        val f1Id = dao.insertFace(FaceEntity(photoUri = "p1", boxLeft = 0.10f, boxTop = 0.10f, boxRight = 0.40f, boxBottom = 0.40f, embedding = FaceClustering.toBytes(eA), personId = pA, createdAt = 1, confirmed = 1, aligned = 1))
        val f2Id = dao.insertFace(FaceEntity(photoUri = "p1", boxLeft = 0.60f, boxTop = 0.60f, boxRight = 0.90f, boxBottom = 0.90f, embedding = FaceClustering.toBytes(eB), personId = pB, createdAt = 1, confirmed = 1, aligned = 1))
        dao.insertAssignment(FaceAssignmentEntity(faceId = f1Id, personId = pA, source = "legacy_confirmed", path = "MIGRATED", createdAt = 1, photoUri = "p1"))
        dao.insertAssignment(FaceAssignmentEntity(faceId = f2Id, personId = pB, source = "manual", path = "MANUAL_CONFIRM", createdAt = 1, photoUri = "p1"))

        // Reindex p1: f1 box shifts slightly (still high IoU), f2 is NOT detected at all!
        fi.assignFaces("p1", listOf(DetectedFace(0.12f, 0.11f, 0.42f, 0.41f, eA, aligned = true)))

        val after = dao.getFacesForPhoto("p1").associateBy { it.id }
        // Both confirmed faces MUST still exist!
        assertEquals(2, after.size)
        val f1After = after[f1Id]!!
        assertEquals(pA, f1After.personId)
        assertEquals(1, f1After.confirmed)
        assertEquals(0, f1After.orphaned)
        // legacy_confirmed label MUST be preserved on reindex
        assertEquals("legacy_confirmed", dao.getLatestAssignmentForFace(f1Id)?.source)

        val f2After = after[f2Id]!!
        assertEquals(pB, f2After.personId)
        assertEquals(1, f2After.confirmed)
        assertEquals(1, f2After.orphaned)
        assertEquals("CONFIRMED_KEPT_UNMATCHED", dao.getLatestAssignmentForFace(f2Id)?.path)
    }

    @Test
    fun unconfirmedFaceShiftedBoxStillProtectedByNoSilentMove() = runBlocking {
        val fi = FaceIndex.get(ctx)
        val dao = db.faceDao()
        val eA = vec(1f, 0f, 0f)
        val eB = vec(0f, 1f, 0f)
        val eMid = vec(0.75f, 0.66f, 0f)
        val pA = dao.insertPerson(PersonEntity(name = "아빠", createdAt = 1))
        val pB = dao.insertPerson(PersonEntity(name = "아들", createdAt = 1))
        dao.insertFace(FaceEntity(photoUri = "a1", boxLeft = 0f, boxTop = 0f, boxRight = 0.2f, boxBottom = 0.2f, embedding = FaceClustering.toBytes(eA), personId = pA, createdAt = 1, confirmed = 1, aligned = 1))
        dao.insertFace(FaceEntity(photoUri = "b1", boxLeft = 0f, boxTop = 0f, boxRight = 0.2f, boxBottom = 0.2f, embedding = FaceClustering.toBytes(eB), personId = pB, createdAt = 1, confirmed = 1, aligned = 1))
        val uId = dao.insertFace(FaceEntity(photoUri = "u_shift", boxLeft = 0.10f, boxTop = 0.10f, boxRight = 0.40f, boxBottom = 0.40f, embedding = FaceClustering.toBytes(eMid), personId = pB, createdAt = 1, confirmed = 0, aligned = 1))

        // Box shifts slightly during reindex; #3 protection must still keep it on pB
        fi.assignFaces("u_shift", listOf(DetectedFace(0.13f, 0.12f, 0.43f, 0.42f, eMid, aligned = true)))
        val after = dao.getFacesForPhoto("u_shift")
        assertEquals(1, after.size)
        assertEquals(uId, after[0].id)
        assertEquals(pB, after[0].personId)
        assertEquals("REINDEX_MOVE_DEFERRED", dao.getLatestAssignmentForFace(uId)?.path)
    }

    // ---- HIGH 3: PhotoDatabase.getInstance() thread safety ----

    @Test
    fun getInstanceReturnsSingleInstanceUnderConcurrency() {
        PhotoDatabase.closeInstance()
        val pool = Executors.newFixedThreadPool(8)
        try {
            val tasks = (1..8).map { Callable { PhotoDatabase.getInstance(ctx) } }
            val instances = pool.invokeAll(tasks).map { it.get() }
            val first = instances.first()
            for (inst in instances) {
                assertSame(first, inst)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    // ---- MEDIUM 1, 2 + LOW 5, 6: Restore syncs prefs, rebuilds FTS, FaceIndex works after restore, SAF export ----

    @Test
    fun restoreSyncsPrefsRebuildsFtsKeepsFaceIndexAliveAndSupportsSafExport() = runBlocking {
        val pDao = db.photoDao()
        pDao.insertPhoto(PhotoEntity(contentUri = "p_gen1", dateModified = 1, size = 1, ocrText = "서울역 기차", phoneNumbers = "[]", tags = "[]", isBusinessCard = false, indexedAt = 1, indexGen = 1))
        val fi = FaceIndex.get(ctx)
        fi.assignFaces("p_gen1", listOf(DetectedFace(0.1f, 0.1f, 0.4f, 0.4f, vec(1f, 0f, 0f), aligned = true)))

        val backupRes = DbBackup.createManualBackup(ctx)
        assertTrue(backupRes is DbBackup.BackupResult.Success)
        val backupFile = (backupRes as DbBackup.BackupResult.Success).file

        // Test SAF export to a separate destination file URI
        val exportTarget = File(ctx.cacheDir, "exported_backup.db")
        exportTarget.delete()
        assertTrue(DbBackup.exportBackupToUri(ctx, backupFile, Uri.fromFile(exportTarget)))
        assertEquals(backupFile.length(), exportTarget.length())

        // Simulate user clicking Index Now AFTER backup (raises targetGen to 5)
        IndexPrefs.requestFullReindex(ctx, 4)
        assertEquals(5, IndexPrefs.targetGen(ctx))
        ctx.getSharedPreferences("indexing", Context.MODE_PRIVATE).edit().putInt("place_alias_version", 99).commit()

        // Restore backup
        assertTrue(DbBackup.restoreBackup(ctx, backupFile))

        // targetGen MUST sync back to restored DB's MAX(indexGen) = 1 (no auto full reindex!)
        assertEquals(1, IndexPrefs.targetGen(ctx))
        assertEquals(0, ctx.getSharedPreferences("indexing", Context.MODE_PRIVATE).getInt("place_alias_version", -1))

        // FaceIndex must NOT hold the closed DB after restore
        val peopleAfterRestore = fi.planReclassify()
        assertNotNull(peopleAfterRestore)

        // FTS search works immediately after restore
        val freshDb = PhotoDatabase.getInstance(ctx)
        val freshRepo = PhotoRepository(freshDb.photoDao(), ctx.contentResolver, TextRecognizer(), ObjectDetector(ctx), ctx)
        assertEquals(listOf("p_gen1"), freshRepo.searchPhotosOnce("서울역").map { it.contentUri })
    }

    // ---- MEDIUM 3: Previews NOT rejected during new-photo indexing ----

    @Test
    fun previewsNotRejectedWhenBrandNewPhotosAreIndexed() = runBlocking {
        val fi = FaceIndex.get(ctx)
        val dao = db.faceDao()
        val eA = vec(1f, 0f, 0f)
        val eA2 = vec(0.95f, 0.31f, 0f)
        val eC = vec(0f, 0f, 1f)

        val pNamed = dao.insertPerson(PersonEntity(name = "문준", createdAt = 1))
        val pUnnamed = dao.insertPerson(PersonEntity(name = null, createdAt = 1))
        dao.insertFace(FaceEntity(photoUri = "n1", boxLeft = 0f, boxTop = 0f, boxRight = 0.2f, boxBottom = 0.2f, embedding = FaceClustering.toBytes(eA), personId = pNamed, createdAt = 1, confirmed = 1, aligned = 1))
        val candId = dao.insertFace(FaceEntity(photoUri = "u1", boxLeft = 0f, boxTop = 0f, boxRight = 0.2f, boxBottom = 0.2f, embedding = FaceClustering.toBytes(eA2), personId = pUnnamed, createdAt = 1, confirmed = 0, aligned = 1))

        val mergePlan = fi.planMergePreview(pNamed)!!
        assertEquals(1, mergePlan.candidates.size)

        // Indexing a brand-new photo must NOT invalidate the merge preview!
        fi.assignFaces("brand_new_photo", listOf(DetectedFace(0.2f, 0.2f, 0.5f, 0.5f, eC, aligned = true)))

        val merged = fi.applyMergePreview(mergePlan, setOf(candId))
        assertEquals(1, merged)
    }

    // ---- MEDIUM 4: Excluded face from move must NOT become confirmed anchor ----

    @Test
    fun excludedFaceInMoveDoesNotBecomeConfirmedAnchor() = runBlocking {
        val fi = FaceIndex.get(ctx)
        val dao = db.faceDao()
        val eSrc = vec(1f, 0f, 0f)
        val eTgt = vec(0f, 1f, 0f)
        val eMoveAlong = vec(0.1f, 0.99f, 0f)

        val pSrc = dao.insertPerson(PersonEntity(name = "사람A", createdAt = 1))
        val pTgt = dao.insertPerson(PersonEntity(name = "사람B", createdAt = 1))
        dao.insertFace(FaceEntity(photoUri = "s1", boxLeft = 0f, boxTop = 0f, boxRight = 0.2f, boxBottom = 0.2f, embedding = FaceClustering.toBytes(eSrc), personId = pSrc, createdAt = 1, confirmed = 1, aligned = 1))
        val pickedId = dao.insertFace(FaceEntity(photoUri = "s2", boxLeft = 0f, boxTop = 0f, boxRight = 0.2f, boxBottom = 0.2f, embedding = FaceClustering.toBytes(eTgt), personId = pSrc, createdAt = 1, confirmed = 0, aligned = 1))
        val excludedId = dao.insertFace(FaceEntity(photoUri = "s3", boxLeft = 0f, boxTop = 0f, boxRight = 0.2f, boxBottom = 0.2f, embedding = FaceClustering.toBytes(eMoveAlong), personId = pSrc, createdAt = 1, confirmed = 0, aligned = 1))
        dao.insertFace(FaceEntity(photoUri = "t1", boxLeft = 0f, boxTop = 0f, boxRight = 0.2f, boxBottom = 0.2f, embedding = FaceClustering.toBytes(eTgt), personId = pTgt, createdAt = 1, confirmed = 1, aligned = 1))

        val plan = fi.planMove(pickedId, pTgt)!!
        assertTrue(plan.moves.any { it.faceId == excludedId })

        fi.applyMove(plan, excluded = setOf(excludedId))
        val excludedAfter = dao.getFace(excludedId)!!
        assertEquals(pSrc, excludedAfter.personId)
        assertEquals("excluded face must NOT be confirmed as anchor", 0, excludedAfter.confirmed)
        // v1.0.23: an unchecked move-along face is NOT learned as '아님' for the target (only the picked face is learned)
        assertTrue(dao.getRejectsForPerson(pTgt).none { it.faceId == excludedId })
    }

    // ---- MEDIUM 5: Deferred moves for persons without anchors still show in reclassify preview ----

    @Test
    fun deferredMovesForUnanchoredPersonsShowInReclassifyPreview() = runBlocking {
        val fi = FaceIndex.get(ctx)
        val dao = db.faceDao()
        val eA = vec(1f, 0f, 0f)
        val eB = vec(0f, 1f, 0f)

        val pAnchored = dao.insertPerson(PersonEntity(name = "엄마", createdAt = 1))
        val pNoAnchor = dao.insertPerson(PersonEntity(name = "이모", createdAt = 1))
        // pAnchored has a confirmed face; pNoAnchor has NO confirmed faces
        dao.insertFace(FaceEntity(photoUri = "m1", boxLeft = 0f, boxTop = 0f, boxRight = 0.2f, boxBottom = 0.2f, embedding = FaceClustering.toBytes(eA), personId = pAnchored, createdAt = 1, confirmed = 1, aligned = 1))
        val deferredFaceId = dao.insertFace(FaceEntity(photoUri = "d1", boxLeft = 0f, boxTop = 0f, boxRight = 0.2f, boxBottom = 0.2f, embedding = FaceClustering.toBytes(eA), personId = pNoAnchor, createdAt = 1, confirmed = 0, aligned = 1))
        dao.insertAssignment(FaceAssignmentEntity(faceId = deferredFaceId, personId = pNoAnchor, source = "reindex", path = "REINDEX_MOVE_DEFERRED", createdAt = 2, photoUri = "d1"))

        val plan = fi.planReclassify()
        assertEquals(1, plan.deferredMovesTotal)
        assertTrue(plan.changes.any { it.faceId == deferredFaceId && it.toPersonId == pAnchored && it.isDeferredMove })

        // Also test when NO person has anchors at all: deferredMovesNoAnchor is still reported
        val pOnlyUnanchored = dao.insertPerson(PersonEntity(name = "삼촌", createdAt = 1))
        val fUn = dao.insertFace(FaceEntity(photoUri = "d2", boxLeft = 0f, boxTop = 0f, boxRight = 0.2f, boxBottom = 0.2f, embedding = FaceClustering.toBytes(eB), personId = pOnlyUnanchored, createdAt = 1, confirmed = 0, aligned = 1))
        dao.insertAssignment(FaceAssignmentEntity(faceId = fUn, personId = pOnlyUnanchored, source = "reindex", path = "REINDEX_MOVE_DEFERRED", createdAt = 2, photoUri = "d2"))
        val plan2 = fi.planReclassify()
        assertTrue(plan2.deferredMovesNoAnchor >= 1)
        assertTrue(plan2.deferredNoAnchorNames.contains("삼촌"))
    }

    // ---- MEDIUM 6 & 9: English word-boundary search, no JSON key "label" match, #10 unregistered Korean name ----

    @Test
    fun englishWordBoundarySearchNoJsonKeyMatchAndUnregisteredKoreanName() = runBlocking {
        val dao = db.photoDao()
        dao.insertPhoto(PhotoEntity(contentUri = "p_credit_card", dateModified = 1, size = 1, ocrText = "VISA credit card statement", phoneNumbers = "[]", tags = "[]", isBusinessCard = false, indexedAt = 1))
        dao.insertPhoto(PhotoEntity(contentUri = "p_red_car", dateModified = 1, size = 1, ocrText = "red car parked", phoneNumbers = "[]", tags = "[]", isBusinessCard = false, indexedAt = 2))
        dao.insertPhoto(PhotoEntity(contentUri = "p_yolo_car", dateModified = 1, size = 1, ocrText = "", phoneNumbers = "[]", tags = """[{"label":"car","confidence":0.92}]""", isBusinessCard = false, indexedAt = 3))
        dao.insertPhoto(PhotoEntity(contentUri = "p_business", dateModified = 1, size = 1, ocrText = "annual business meeting", phoneNumbers = "[]", tags = "[]", isBusinessCard = false, indexedAt = 4))
        dao.insertPhoto(PhotoEntity(contentUri = "p_school_bus", dateModified = 1, size = 1, ocrText = "yellow school bus", phoneNumbers = "[]", tags = "[]", isBusinessCard = false, indexedAt = 5))
        dao.insertPhoto(PhotoEntity(contentUri = "p_yolo_bus", dateModified = 1, size = 1, ocrText = "", phoneNumbers = "[]", tags = """[{"label":"bus","confidence":0.88}]""", isBusinessCard = false, indexedAt = 6))
        dao.insertPhoto(PhotoEntity(contentUri = "p_shipping_label", dateModified = 1, size = 1, ocrText = "shipping label printed", phoneNumbers = "[]", tags = "[]", isBusinessCard = false, indexedAt = 7))
        dao.insertPhoto(PhotoEntity(contentUri = "p_unreg_name", dateModified = 1, size = 1, ocrText = "김민은 대표이사", phoneNumbers = "[]", tags = "[]", isBusinessCard = true, indexedAt = 8))

        // car MUST NOT hit credit card; MUST hit red car + yolo car
        val carHits = repo.searchPhotosOnce("car").map { it.contentUri }.toSet()
        assertFalse("car must not hit credit card", "p_credit_card" in carHits)
        assertTrue("p_red_car" in carHits)
        assertTrue("p_yolo_car" in carHits)

        // bus MUST NOT hit business; MUST hit school bus + yolo bus
        val busHits = repo.searchPhotosOnce("bus").map { it.contentUri }.toSet()
        assertFalse("bus must not hit business", "p_business" in busHits)
        assertTrue("p_school_bus" in busHits)
        assertTrue("p_yolo_bus" in busHits)

        // label MUST NOT hit JSON key "label" in tags; MUST hit OCR "shipping label"
        val labelHits = repo.searchPhotosOnce("label").map { it.contentUri }.toSet()
        assertEquals(setOf("p_shipping_label"), labelHits)

        // confidence MUST NOT hit JSON key "confidence" in tags
        assertTrue(repo.searchPhotosOnce("confidence").isEmpty())

        // #10: unregistered Korean name ending in particle ('은') still searches original verbatim
        val namePlan = SearchQueryBuilder.build("김민은", emptySet())
        assertTrue(namePlan.likeTerms.contains("김민은"))
        assertEquals(listOf("p_unreg_name"), repo.searchPhotosOnce("김민은").map { it.contentUri })
    }

    // ---- LOW 2 & MIGRATION_8_9 + Limits isolation + Rotated reindex prefs ----

    @Test
    fun migration7To8And8To9AndRotatedReindexPrefsAndLimits() {
        // Limits isolated in Limits.kt
        assertEquals(Limits.MIN_PARTICLE_STEM_LEN, SearchQueryBuilder.MIN_PARTICLE_STEM_LEN)
        assertEquals(Limits.MIN_PREFIX_TERM_LEN, SearchQueryBuilder.MIN_PREFIX_TERM_LEN)
        assertTrue(Limits.describe().contains("FACE_REINDEX_MATCH_MIN_IOU"))

        // Rotated-only reindex prefs
        assertFalse(IndexPrefs.isRotatedReindexPending(ctx))
        IndexPrefs.requestRotatedReindex(ctx)
        assertTrue(IndexPrefs.isRotatedReindexPending(ctx))
        IndexPrefs.clearRotatedReindex(ctx)
        assertFalse(IndexPrefs.isRotatedReindexPending(ctx))

        // Verify MIGRATION_7_8 only touches path='MIGRATED' and MIGRATION_8_9 adds orphaned=0
        val dbFile = File(ctx.cacheDir, "mig_7_9_test.db")
        dbFile.delete()
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(ctx)
                .name(dbFile.absolutePath)
                .callback(object : SupportSQLiteOpenHelper.Callback(7) {
                    override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE faces (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, photoUri TEXT NOT NULL, boxLeft REAL NOT NULL, boxTop REAL NOT NULL, boxRight REAL NOT NULL, boxBottom REAL NOT NULL, embedding BLOB NOT NULL, personId INTEGER NOT NULL, createdAt INTEGER NOT NULL, confirmed INTEGER NOT NULL, aligned INTEGER NOT NULL)")
                        db.execSQL("CREATE TABLE face_assignments (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, faceId INTEGER NOT NULL, personId INTEGER NOT NULL, source TEXT NOT NULL, path TEXT NOT NULL, bestSim REAL, secondBestSim REAL, secondBestPersonId INTEGER, createdAt INTEGER NOT NULL)")
                        db.execSQL("INSERT INTO faces (id, photoUri, boxLeft, boxTop, boxRight, boxBottom, embedding, personId, createdAt, confirmed, aligned) VALUES (1, 'u1', 0, 0, 1, 1, X'00', 1, 1, 1, 1)")
                        db.execSQL("INSERT INTO faces (id, photoUri, boxLeft, boxTop, boxRight, boxBottom, embedding, personId, createdAt, confirmed, aligned) VALUES (2, 'u2', 0, 0, 1, 1, X'00', 1, 1, 1, 1)")
                        db.execSQL("INSERT INTO face_assignments (id, faceId, personId, source, path, createdAt) VALUES (1, 1, 1, 'manual', 'MIGRATED', 1)")
                        db.execSQL("INSERT INTO face_assignments (id, faceId, personId, source, path, createdAt) VALUES (2, 2, 1, 'manual', 'MANUAL_CONFIRM', 2)")
                    }
                    override fun onUpgrade(db: androidx.sqlite.db.SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
                }).build()
        )
        val sdb = helper.writableDatabase
        PhotoDatabase.MIGRATION_7_8.migrate(sdb)
        PhotoDatabase.MIGRATION_8_9.migrate(sdb)

        sdb.query("SELECT id, source FROM face_assignments ORDER BY id").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("legacy_confirmed", c.getString(1))
            assertTrue(c.moveToNext())
            assertEquals("manual", c.getString(1))
        }
        sdb.query("SELECT orphaned FROM faces WHERE id = 1").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(0, c.getInt(0))
        }
        helper.close()
        dbFile.delete()
    }
}
