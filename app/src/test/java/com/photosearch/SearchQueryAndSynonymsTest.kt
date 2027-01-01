package com.photosearch

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.photosearch.data.PhotoDatabase
import com.photosearch.data.PhotoEntity
import com.photosearch.ml.ObjectDetector
import com.photosearch.ml.TextRecognizer
import com.photosearch.repository.PhotoRepository
import com.photosearch.utils.KoreanTagSynonyms
import com.photosearch.utils.SearchQueryBuilder
import com.photosearch.utils.TextNormalizer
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
import java.text.Normalizer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SearchQueryAndSynonymsTest {
    private lateinit var ctx: Context
    private lateinit var db: PhotoDatabase
    private lateinit var repo: PhotoRepository

    @Before
    fun setUp() {
        val f = PhotoDatabase::class.java.getDeclaredField("INSTANCE")
        f.isAccessible = true
        (f.get(null) as? PhotoDatabase)?.close()
        f.set(null, null)
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getDatabasePath("photo_search.db").delete()
        db = PhotoDatabase.getInstance(ctx)
        repo = PhotoRepository(db.photoDao(), ctx.contentResolver, TextRecognizer(), ObjectDetector(ctx), ctx)
    }

    @Test
    fun synonymsPreserveCollisionsAndExpandBidirectionally() {
        assertEquals(listOf("bench", "chair"), KoreanTagSynonyms.getEnglishLabels("의자"))
        assertTrue(KoreanTagSynonyms.expandTerm("강아지").contains("dog"))
        assertTrue(KoreanTagSynonyms.expandTerm("dogs").contains("dog"))
        assertTrue(KoreanTagSynonyms.expandTerm("dogs").contains("강아지"))
    }

    @Test
    fun particleStrippingHandlesCommonParticlesWithoutBreakingKnownWords() {
        assertEquals("강아지", SearchQueryBuilder.stripParticle("강아지와"))
        assertEquals("일본", SearchQueryBuilder.stripParticle("일본에서"))
        assertEquals("회의", SearchQueryBuilder.stripParticle("회의를"))
        assertEquals("개", SearchQueryBuilder.stripParticle("개와"))
        // Known synonyms must not be stripped
        assertNull(SearchQueryBuilder.stripParticle("사과"))
        assertNull(SearchQueryBuilder.stripParticle("소파"))
        assertNull(SearchQueryBuilder.stripParticle("의자"))
    }

    @Test
    fun textNormalizerNormalizesNfdAndFullWidthPunctuation() {
        val nfd = Normalizer.normalize("홍길동", Normalizer.Form.NFD)
        assertEquals("홍길동", TextNormalizer.normalize(nfd))
        assertEquals("(서울, 도쿄)", TextNormalizer.normalizeQuery("（서울，　도쿄）"))
    }

    @Test
    fun searchQueryBuilderHandlesUnsafeFtsCharsAndBusinessCard() {
        val q1 = SearchQueryBuilder.build("\"홍길동")
        assertNotNull(q1.ftsQuery)
        assertFalse(q1.ftsQuery!!.contains("\"\""))
        val q2 = SearchQueryBuilder.build("명함 홍길동")
        assertTrue(q2.isBusinessCardQuery)
        assertNotNull(q2.businessCardRemainingFts)
        assertTrue(q2.businessCardRemainingFts!!.contains("홍길동*"))
    }

    @Test
    fun endToEndSearchFindsSynonymsParticlesCompoundsBusinessCardsAndLegacyPlaces() = runBlocking {
        val dao = db.photoDao()
        dao.insertPhoto(PhotoEntity(contentUri = "p_dog", dateModified = 1, size = 1, ocrText = "", phoneNumbers = "[]", tags = """[{"label":"dog","confidence":0.9}]""", isBusinessCard = false, indexedAt = 10))
        dao.insertPhoto(PhotoEntity(contentUri = "p_ocr", dateModified = 1, size = 1, ocrText = "오늘 강아지와 함께 회의실에서", phoneNumbers = "[]", tags = "[]", isBusinessCard = false, indexedAt = 20))
        dao.insertPhoto(PhotoEntity(contentUri = "p_beach", dateModified = 1, size = 1, ocrText = "", phoneNumbers = "[]", tags = "[]", isBusinessCard = false, indexedAt = 30, landmarkTags = "Haeundae Beach/해운대해수욕장"))
        dao.insertPhoto(PhotoEntity(contentUri = "p_card", dateModified = 1, size = 1, ocrText = "홍길동 010-1234-5678", phoneNumbers = """[{"normalized":"01012345678","formatted":"010-1234-5678"}]""", tags = "[]", isBusinessCard = true, indexedAt = 40))
        dao.insertPhoto(PhotoEntity(contentUri = "p_seoul", dateModified = 1, size = 1, ocrText = "", phoneNumbers = "[]", tags = "[]", isBusinessCard = false, indexedAt = 50, locationTags = "Seoul/한성, South Korea/한국; KR KOR"))

        // Korean YOLO synonym -> finds dog photo AND OCR photo
        val dogs = repo.searchPhotos("강아지").first().map { it.contentUri }.toSet()
        assertEquals(setOf("p_dog", "p_ocr"), dogs)

        // Particle stripped query
        val dogsWithParticle = repo.searchPhotos("강아지와").first().map { it.contentUri }.toSet()
        assertTrue("p_dog" in dogsWithParticle)
        assertTrue("p_ocr" in dogsWithParticle)

        // Compound word LIKE fallback
        val beach = repo.searchPhotos("해수욕장").first().map { it.contentUri }
        assertEquals(listOf("p_beach"), beach)

        // Business card alone and with name
        assertEquals(listOf("p_card"), repo.searchPhotos("명함").first().map { it.contentUri })
        assertEquals(listOf("p_card"), repo.searchPhotos("명함 홍길동").first().map { it.contentUri })

        // Legacy place name query expansion (서울 finds 한성)
        assertEquals(listOf("p_seoul"), repo.searchPhotos("서울").first().map { it.contentUri })

        // NFD query matches NFC stored text
        val nfdQuery = Normalizer.normalize("홍길동", Normalizer.Form.NFD)
        assertEquals(listOf("p_card"), repo.searchPhotos(nfdQuery).first().map { it.contentUri })

        // Malformed quote does not crash
        assertEquals(listOf("p_card"), repo.searchPhotos("\"홍길동").first().map { it.contentUri })
    }
}
