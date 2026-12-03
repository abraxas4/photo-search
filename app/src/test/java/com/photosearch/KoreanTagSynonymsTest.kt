package com.photosearch

import com.photosearch.utils.KoreanTagSynonyms
import org.junit.Assert.*
import org.junit.Test

class KoreanTagSynonymsTest {
    
    @Test
    fun getKoreanSynonyms_dog() {
        val synonyms = KoreanTagSynonyms.getKoreanSynonyms("dog")
        
        assertTrue(synonyms.contains("개"))
        assertTrue(synonyms.contains("강아지"))
    }
    
    @Test
    fun getKoreanSynonyms_cat() {
        val synonyms = KoreanTagSynonyms.getKoreanSynonyms("cat")
        
        assertTrue(synonyms.contains("고양이"))
    }
    
    @Test
    fun getKoreanSynonyms_car() {
        val synonyms = KoreanTagSynonyms.getKoreanSynonyms("car")
        
        assertTrue(synonyms.contains("자동차"))
        assertTrue(synonyms.contains("차량"))
        assertTrue(synonyms.contains("승용차"))
    }
    
    @Test
    fun getKoreanSynonyms_person() {
        val synonyms = KoreanTagSynonyms.getKoreanSynonyms("person")
        
        assertTrue(synonyms.contains("사람"))
        assertTrue(synonyms.contains("인물"))
    }
    
    @Test
    fun getKoreanSynonyms_nonExistent() {
        val synonyms = KoreanTagSynonyms.getKoreanSynonyms("xyz")
        
        assertTrue(synonyms.isEmpty())
    }
    
    @Test
    fun getEnglishLabel_korean() {
        assertEquals("dog", KoreanTagSynonyms.getEnglishLabel("개"))
        assertEquals("dog", KoreanTagSynonyms.getEnglishLabel("강아지"))
        assertEquals("cat", KoreanTagSynonyms.getEnglishLabel("고양이"))
        assertEquals("person", KoreanTagSynonyms.getEnglishLabel("사람"))
    }
    
    @Test
    fun getEnglishLabel_nonExistent() {
        assertNull(KoreanTagSynonyms.getEnglishLabel("존재하지않음"))
    }
    
    @Test
    fun matchesTag_exactMatch() {
        assertTrue(KoreanTagSynonyms.matchesTag("dog", "dog"))
        assertTrue(KoreanTagSynonyms.matchesTag("cat", "cat"))
    }
    
    @Test
    fun matchesTag_koreanToEnglish() {
        assertTrue(KoreanTagSynonyms.matchesTag("개", "dog"))
        assertTrue(KoreanTagSynonyms.matchesTag("고양이", "cat"))
        assertTrue(KoreanTagSynonyms.matchesTag("자동차", "car"))
    }
    
    @Test
    fun matchesTag_partialMatch() {
        assertTrue(KoreanTagSynonyms.matchesTag("do", "dog"))
        assertTrue(KoreanTagSynonyms.matchesTag("ca", "car"))
    }
    
    @Test
    fun matchesTag_caseInsensitive() {
        assertTrue(KoreanTagSynonyms.matchesTag("DOG", "dog"))
        assertTrue(KoreanTagSynonyms.matchesTag("Dog", "DOG"))
    }
    
    @Test
    fun matchesTag_noMatch() {
        assertFalse(KoreanTagSynonyms.matchesTag("xyz", "dog"))
        assertFalse(KoreanTagSynonyms.matchesTag("존재안함", "cat"))
    }
    
    @Test
    fun allCocoClasses_haveSynonyms() {
        val cocoClasses = listOf(
            "person", "bicycle", "car", "motorcycle", "airplane", "bus", "train", "truck", "boat",
            "traffic light", "fire hydrant", "stop sign", "parking meter", "bench", "bird", "cat",
            "dog", "horse", "sheep", "cow", "elephant", "bear", "zebra", "giraffe", "backpack",
            "umbrella", "handbag", "tie", "suitcase", "frisbee", "skis", "snowboard", "sports ball",
            "kite", "baseball bat", "baseball glove", "skateboard", "surfboard", "tennis racket",
            "bottle", "wine glass", "cup", "fork", "knife", "spoon", "bowl", "banana", "apple",
            "sandwich", "orange", "broccoli", "carrot", "hot dog", "pizza", "donut", "cake",
            "chair", "couch", "potted plant", "bed", "dining table", "toilet", "tv", "laptop",
            "mouse", "remote", "keyboard", "cell phone", "microwave", "oven", "toaster", "sink",
            "refrigerator", "book", "clock", "vase", "scissors", "teddy bear", "hair drier",
            "toothbrush"
        )
        
        cocoClasses.forEach { cocoClass ->
            val synonyms = KoreanTagSynonyms.getKoreanSynonyms(cocoClass)
            assertTrue("$cocoClass should have Korean synonyms", synonyms.isNotEmpty())
        }
    }
    
    @Test
    fun reverseMapping_isConsistent() {
        val testCases = mapOf(
            "개" to "dog",
            "고양이" to "cat",
            "사람" to "person",
            "자동차" to "car"
        )
        
        testCases.forEach { (korean, english) ->
            val retrievedEnglish = KoreanTagSynonyms.getEnglishLabel(korean)
            assertEquals("Korean '$korean' should map to English '$english'", english, retrievedEnglish)
            
            val synonyms = KoreanTagSynonyms.getKoreanSynonyms(english)
            assertTrue("English '$english' should include Korean '$korean'", synonyms.contains(korean))
        }
    }
}
