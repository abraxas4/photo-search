package com.photosearch

import com.photosearch.utils.PhoneNumberExtractor
import org.junit.Assert.*
import org.junit.Test

class PhoneNumberExtractorTest {
    
    @Test
    fun extractMobileNumber_010WithHyphens() {
        val text = "Call me at 010-1234-5678"
        val numbers = PhoneNumberExtractor.extractPhoneNumbers(text)
        
        assertEquals(1, numbers.size)
        assertEquals("01012345678", numbers[0].normalized)
        assertEquals("010-1234-5678", numbers[0].formatted)
    }
    
    @Test
    fun extractMobileNumber_010WithoutHyphens() {
        val text = "My number is 01012345678"
        val numbers = PhoneNumberExtractor.extractPhoneNumbers(text)
        
        assertEquals(1, numbers.size)
        assertEquals("01012345678", numbers[0].normalized)
        assertEquals("010-1234-5678", numbers[0].formatted)
    }
    
    @Test
    fun extractMobileNumber_011() {
        val text = "Contact: 011-123-4567"
        val numbers = PhoneNumberExtractor.extractPhoneNumbers(text)
        
        assertEquals(1, numbers.size)
        assertEquals("0111234567", numbers[0].normalized)
        assertEquals("011-123-4567", numbers[0].formatted)
    }
    
    @Test
    fun extractMobileNumber_withPlus82() {
        val text = "International: +82 10-1234-5678"
        val numbers = PhoneNumberExtractor.extractPhoneNumbers(text)
        
        assertEquals(1, numbers.size)
        assertEquals("01012345678", numbers[0].normalized)
        assertEquals("010-1234-5678", numbers[0].formatted)
    }
    
    @Test
    fun extractLandline_Seoul() {
        val text = "Office: 02-1234-5678"
        val numbers = PhoneNumberExtractor.extractPhoneNumbers(text)
        
        assertEquals(1, numbers.size)
        assertEquals("0212345678", numbers[0].normalized)
        assertEquals("02-1234-5678", numbers[0].formatted)
    }
    
    @Test
    fun extractLandline_OtherCity() {
        val text = "Busan office: 051-123-4567"
        val numbers = PhoneNumberExtractor.extractPhoneNumbers(text)
        
        assertEquals(1, numbers.size)
        assertEquals("0511234567", numbers[0].normalized)
        assertEquals("051-123-4567", numbers[0].formatted)
    }
    
    @Test
    fun extractMultipleNumbers() {
        val text = """
            Mobile: 010-1234-5678
            Office: 02-9876-5432
            Fax: 031-555-6666
        """.trimIndent()
        
        val numbers = PhoneNumberExtractor.extractPhoneNumbers(text)
        
        assertEquals(3, numbers.size)
        assertTrue(numbers.any { it.normalized == "01012345678" })
        assertTrue(numbers.any { it.normalized == "0298765432" })
        assertTrue(numbers.any { it.normalized == "0315556666" })
    }
    
    @Test
    fun extractNoNumbers() {
        val text = "This text has no phone numbers"
        val numbers = PhoneNumberExtractor.extractPhoneNumbers(text)
        
        assertEquals(0, numbers.size)
    }
    
    @Test
    fun detectEmail() {
        val text = "Contact: john@example.com"
        assertTrue(PhoneNumberExtractor.containsEmail(text))
    }
    
    @Test
    fun detectNoEmail() {
        val text = "No email here, just 010-1234-5678"
        assertFalse(PhoneNumberExtractor.containsEmail(text))
    }
    
    @Test
    fun extractFromBusinessCard() {
        val text = """
            김철수
            Chief Executive Officer
            
            (주)테크컴퍼니
            서울시 강남구 테헤란로 123
            
            Tel: 02-1234-5678
            Mobile: 010-9876-5432
            Email: kim@techcompany.kr
        """.trimIndent()
        
        val numbers = PhoneNumberExtractor.extractPhoneNumbers(text)
        
        assertEquals(2, numbers.size)
        assertTrue(PhoneNumberExtractor.containsEmail(text))
    }
    
    @Test
    fun normalizePreservesDigitsOnly() {
        val text = "Call 010-1234-5678 or 010.1234.5678"
        val numbers = PhoneNumberExtractor.extractPhoneNumbers(text)
        
        assertTrue(numbers.all { it.normalized.matches(Regex("^[0-9]+$")) })
    }
}
