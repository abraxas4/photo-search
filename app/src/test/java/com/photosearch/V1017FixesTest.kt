package com.photosearch

import android.content.Context
import androidx.test.core.app.ApplicationProvider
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
import com.photosearch.utils.ImageOrientation
import com.photosearch.utils.KoreanTagSynonyms
import com.photosearch.utils.SearchQueryBuilder
import com.photosearch.utils.TextNormalizer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.text.Normalizer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class V1017FixesTest {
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
        db = PhotoDatabase.getInstance(ctx)
        repo = PhotoRepository(db.photoDao(), ctx.contentResolver, TextRecognizer(), ObjectDetector(ctx), ctx)
    }

    private fun vec(vararg v: Float): FloatArray {
        val a = FloatArray(128)
        for (i in v.indices) a[i] = v[i]
        return FaceClustering.l2normalize(a)
    }

    @Test
    fun noSynonymPrefixFalsePositives() = runBlocking {
        val dao = db.photoDao()
        dao.insertPhoto(PhotoEntity(contentUri = "p_privacy", dateModified = 1, size = 1, ocrText = "개인정보 처리방침 3개월", phoneNumbers = "[]", tags = "[]", isBusinessCard = false, indexedAt = 1))
        dao.insertPhoto(PhotoEntity(contentUri = "p_card", dateModified = 1, size = 1, ocrText = "신용 card 결제", phoneNumbers = "[]", tags = "[]", isBusinessCard = false, indexedAt = 2))
        dao.insertPhoto(PhotoEntity(contentUri = "p_biz", dateModified = 1, size = 1, ocrText = "business meeting", phoneNumbers = "[]", tags = "[]", isBusinessCard = false, indexedAt = 3))
        dao.insertPhoto(PhotoEntity(contentUri = "p_ship", dateModified = 1, size = 1, ocrText = "택배 배송 완료", phoneNumbers = "[]", tags = "[]", isBusinessCard = false, indexedAt = 4))
        dao.insertPhoto(PhotoEntity(contentUri = "p_bal", dateModified = 1, size = 1, ocrText = "계좌 잔액 조회", phoneNumbers = "[]", tags = "[]", isBusinessCard = false, indexedAt = 5))
        dao.insertPhoto(PhotoEntity(contentUri = "p_real_dog", dateModified = 1, size = 1, ocrText = "", phoneNumbers = "[]", tags = """[{"label":"dog","confidence":0.9}]""", isBusinessCard = false, indexedAt = 6))
        dao.insertPhoto(PhotoEntity(contentUri = "p_real_car", dateModified = 1, size = 1, ocrText = "", phoneNumbers = "[]", tags = """[{"label":"car","confidence":0.9}]""", isBusinessCard = false, indexedAt = 7))
        dao.insertPhoto(PhotoEntity(contentUri = "p_real_bus", dateModified = 1, size = 1, ocrText = "", phoneNumbers = "[]", tags = """[{"label":"bus","confidence":0.9}]""", isBusinessCard = false, indexedAt = 8))

        assertEquals(listOf("p_real_dog"), repo.searchPhotosOnce("강아지와").map { it.contentUri })
        assertEquals(listOf("p_real_car"), repo.searchPhotosOnce("자동차").map { it.contentUri })
        assertEquals(listOf("p_real_bus"), repo.searchPhotosOnce("버스").map { it.contentUri })
        assertTrue(repo.searchPhotosOnce("보트").none { it.contentUri == "p_ship" })
        assertTrue(repo.searchPhotosOnce("컵").none { it.contentUri == "p_bal" })
    }

    @Test
    fun likeAlwaysUnionedWithFtsPerTermAndIntersectedAcrossTerms() = runBlocking {
        val dao = db.photoDao()
        dao.insertPhoto(PhotoEntity(contentUri = "p_sign", dateModified = 1, size = 1, ocrText = "해수욕장 안내문", phoneNumbers = "[]", tags = "[]", isBusinessCard = false, indexedAt = 10))
        dao.insertPhoto(PhotoEntity(contentUri = "p_compound", dateModified = 1, size = 1, ocrText = "해운대해수욕장 방문", phoneNumbers = "[]", tags = "[]", isBusinessCard = false, indexedAt = 20))
        dao.insertPhoto(PhotoEntity(contentUri = "p_both", dateModified = 1, size = 1, ocrText = "해운대해수욕장 산책", phoneNumbers = "[]", tags = """[{"label":"dog","confidence":0.9}]""", isBusinessCard = false, indexedAt = 30))

        // Even though FTS matches p_sign, LIKE must ALSO find p_compound and p_both
        val beachHits = repo.searchPhotosOnce("해수욕장").map { it.contentUri }.toSet()
        assertEquals(setOf("p_sign", "p_compound", "p_both"), beachHits)

        // Multi-word AND across terms: 강아지 (tags:dog) AND 해수욕장 (compound LIKE)
        val mixedHits = repo.searchPhotosOnce("강아지 해수욕장").map { it.contentUri }
        assertEquals(listOf("p_both"), mixedHits)
    }

    @Test
    fun ftsQueriesHaveNoParenthesesOrExplicitAnd() {
        val plan = SearchQueryBuilder.build("강아지와 산책 자동차")
        for (tg in plan.termGroups) {
            val q = tg.ftsQuery ?: continue
            assertFalse("must not contain '(': $q", q.contains('('))
            assertFalse("must not contain ')': $q", q.contains(')'))
            assertFalse("must not contain explicit AND: $q", q.contains(" AND "))
        }
    }

    @Test
    fun particleStrippingProtectsNounsAndKnownPersonNames() = runBlocking {
        assertNull(SearchQueryBuilder.stripParticle("회의"))
        assertNull(SearchQueryBuilder.stripParticle("치과"))
        assertNull(SearchQueryBuilder.stripParticle("결과"))
        assertNull(SearchQueryBuilder.stripParticle("김지은", setOf("김지은")))

        val dao = db.photoDao()
        db.faceDao().insertPerson(PersonEntity(name = "김지은", createdAt = 1))
        dao.insertPhoto(PhotoEntity(contentUri = "p_jieun", dateModified = 1, size = 1, ocrText = "", phoneNumbers = "[]", tags = "[]", isBusinessCard = false, indexedAt = 10, personNames = "김지은"))
        dao.insertPhoto(PhotoEntity(contentUri = "p_jihun", dateModified = 1, size = 1, ocrText = "", phoneNumbers = "[]", tags = "[]", isBusinessCard = false, indexedAt = 20, personNames = "김지훈"))

        val hits = repo.searchPhotosOnce("김지은").map { it.contentUri }
        assertEquals(listOf("p_jieun"), hits)
    }

    @Test
    fun phoneNumbersMatchWithAndWithoutHyphens() = runBlocking {
        val dao = db.photoDao()
        dao.insertPhoto(PhotoEntity(contentUri = "p_hyph", dateModified = 1, size = 1, ocrText = "홍길동 010-1234-5678", phoneNumbers = "01012345678 010-1234-5678", tags = "[]", isBusinessCard = true, indexedAt = 10))
        dao.insertPhoto(PhotoEntity(contentUri = "p_plain", dateModified = 1, size = 1, ocrText = "연락처 01098765432", phoneNumbers = "[]", tags = "[]", isBusinessCard = false, indexedAt = 20))

        assertEquals(listOf("p_hyph"), repo.searchPhotosOnce("010-1234-5678").map { it.contentUri })
        assertEquals(listOf("p_hyph"), repo.searchPhotosOnce("01012345678").map { it.contentUri })
        assertEquals(listOf("p_plain"), repo.searchPhotosOnce("010-9876-5432").map { it.contentUri })
        assertEquals(listOf("p_plain"), repo.searchPhotosOnce("01098765432").map { it.contentUri })
    }

    @Test
    fun likeEscapingAndPluralSafetyAndHeicDetection() = runBlocking {
        val dao = db.photoDao()
        dao.insertPhoto(PhotoEntity(contentUri = "p_pct", dateModified = 1, size = 1, ocrText = "할인 50% 특가", phoneNumbers = "[]", tags = "[]", isBusinessCard = false, indexedAt = 10))
        dao.insertPhoto(PhotoEntity(contentUri = "p_other", dateModified = 1, size = 1, ocrText = "할인 5000원", phoneNumbers = "[]", tags = "[]", isBusinessCard = false, indexedAt = 20))
        assertEquals(listOf("p_pct"), repo.searchPhotosOnce("50%").map { it.contentUri })

        // bus must not become bu
        assertFalse(KoreanTagSynonyms.expandTerm("bus").contains("bu"))
        assertTrue(KoreanTagSynonyms.expandTerm("dogs").contains("dog"))

        // v1.0.18: Dimension-based orientation decision replaces format-based HEIC assumption
        assertEquals(
            ImageOrientation.Decision.ALREADY_APPLIED,
            ImageOrientation.decideOrientation(300, 400, 90, false, rawWidth = 400, rawHeight = 300)
        )
        assertEquals(
            ImageOrientation.Decision.APPLY_EXIF,
            ImageOrientation.decideOrientation(400, 300, 90, false, rawWidth = 400, rawHeight = 300)
        )
    }

    @Test
    fun textNormalizerBackfillsExistingRowsAndUpdatesFts() = runBlocking {
        val dao = db.photoDao()
        val nfd = Normalizer.normalize("홍길동", Normalizer.Form.NFD)
        dao.insertPhoto(PhotoEntity(contentUri = "p_nfd", dateModified = 1, size = 1, ocrText = "（$nfd）", phoneNumbers = "[]", tags = "[]", isBusinessCard = false, indexedAt = 10))

        val changed = TextNormalizer.applyToExisting(ctx, db, force = true)
        assertEquals(1, changed)
        val row = dao.getPhotoByUri("p_nfd")!!
        // v1.0.21: stored text is never rewritten by the backfill; the normalized form goes to searchText only.
        assertEquals("（" + nfd + "）", row.ocrText)
        assertTrue(row.searchText.contains("(홍길동)"))
        assertEquals(listOf("p_nfd"), repo.searchPhotosOnce("홍길동").map { it.contentUri })
    }

    @Test
    fun secondBestBookkeepingIsOrderIndependent() {
        val e = vec(0.8f, 0.6f, 0f)
        val clusters = listOf(
            1L to vec(0.9f, 0.43f, 0f),  // highest
            2L to vec(0.6f, 0.8f, 0f),   // second
            3L to vec(0.1f, 0.99f, 0f)   // third
        )
        val perms = listOf(
            listOf(0, 1, 2), listOf(0, 2, 1), listOf(1, 0, 2),
            listOf(1, 2, 0), listOf(2, 0, 1), listOf(2, 1, 0)
        )
        for (perm in perms) {
            val fc = FaceClustering()
            for (idx in perm) {
                val (id, v) = clusters[idx]
                fc.put(id, true, listOf(v))
            }
            val d = fc.decide(e)
            assertEquals(1L, d.bestClusterId)
            assertEquals(2L, d.secondBestClusterId)
            assertTrue(d.bestSim > d.secondBestSim)
        }
    }

    @Test
    fun reindexKeepsUnconfirmedFacesAndPreservesProvenanceAndRejectsStalePreviews() = runBlocking {
        val fi = FaceIndex.get(ctx)
        val dao = db.faceDao()
        val eA = vec(1f, 0f, 0f)
        val eB = vec(0f, 1f, 0f)
        val eMid = vec(0.75f, 0.66f, 0f)

        val pA = dao.insertPerson(PersonEntity(name = "아빠", createdAt = 1))
        val pB = dao.insertPerson(PersonEntity(name = "아들", createdAt = 1))
        dao.insertFace(FaceEntity(photoUri = "a1", boxLeft = 0f, boxTop = 0f, boxRight = 0.2f, boxBottom = 0.2f, embedding = FaceClustering.toBytes(eA), personId = pA, createdAt = 1, confirmed = 1, aligned = 1))
        dao.insertFace(FaceEntity(photoUri = "b1", boxLeft = 0f, boxTop = 0f, boxRight = 0.2f, boxBottom = 0.2f, embedding = FaceClustering.toBytes(eB), personId = pB, createdAt = 1, confirmed = 1, aligned = 1))
        // Unconfirmed face currently on pB, even though eMid is closer to pA
        dao.insertFace(FaceEntity(photoUri = "u_mix", boxLeft = 0.1f, boxTop = 0.1f, boxRight = 0.4f, boxBottom = 0.4f, embedding = FaceClustering.toBytes(eMid), personId = pB, createdAt = 1, confirmed = 0, aligned = 1))

        // Plan reclassify BEFORE reindex
        val reclassifyPlan = fi.planReclassify()
        assertTrue(reclassifyPlan.changes.any { it.photoUri == "u_mix" && it.toPersonId == pA })

        // Reindex u_mix: must keep unconfirmed face on pB (NOT silently move to pA)
        fi.assignFaces("u_mix", listOf(DetectedFace(0.1f, 0.1f, 0.4f, 0.4f, eMid, aligned = true)))
        val afterReindex = dao.getFacesForPhoto("u_mix")
        assertEquals(1, afterReindex.size)
        assertEquals(pB, afterReindex[0].personId)
        assertEquals(0, afterReindex[0].confirmed)

        // Provenance row is saved with photoUri + bbox and survives reindex
        val history = dao.getAssignmentsForPhoto("u_mix")
        assertTrue(history.isNotEmpty())
        assertEquals("REINDEX_MOVE_DEFERRED", history[0].path)

        // v1.0.18: In-place reindex that did NOT change existing assignments keeps preview valid
        val res = fi.applyReclassify(reclassifyPlan, reclassifyPlan.changes.map { it.faceId }.toSet())
        assertEquals(1, res)
    }

    @Test
    fun mergePreviewDoesNotSetConfirmedFlag() = runBlocking {
        val fi = FaceIndex.get(ctx)
        val dao = db.faceDao()
        val eA = vec(1f, 0f, 0f)
        val eA2 = vec(0.95f, 0.31f, 0f)

        val pNamed = dao.insertPerson(PersonEntity(name = "문준", createdAt = 1))
        val pUnnamed = dao.insertPerson(PersonEntity(name = null, createdAt = 1))
        dao.insertFace(FaceEntity(photoUri = "n1", boxLeft = 0f, boxTop = 0f, boxRight = 0.2f, boxBottom = 0.2f, embedding = FaceClustering.toBytes(eA), personId = pNamed, createdAt = 1, confirmed = 1, aligned = 1))
        val candId = dao.insertFace(FaceEntity(photoUri = "u1", boxLeft = 0f, boxTop = 0f, boxRight = 0.2f, boxBottom = 0.2f, embedding = FaceClustering.toBytes(eA2), personId = pUnnamed, createdAt = 1, confirmed = 0, aligned = 1))

        val plan = fi.planMergePreview(pNamed)!!
        assertEquals(1, plan.candidates.size)
        val merged = fi.applyMergePreview(plan, setOf(candId))
        assertEquals(1, merged)
        val movedFace = dao.getFace(candId)!!
        assertEquals(pNamed, movedFace.personId)
        assertEquals("merged face must NOT become confirmed=1", 0, movedFace.confirmed)
    }
}
