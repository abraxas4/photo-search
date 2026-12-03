package com.photosearch.utils

import com.photosearch.data.PhoneNumber

object PhoneNumberExtractor {
    
    private val mobilePatterns = listOf(
        // 010/011/016/017/018/019 mobile patterns
        Regex("""(?:\+82[-\s]?)?0?(10|11|16|17|18|19)[-\s]?(\d{3,4})[-\s]?(\d{4})"""),
    )
    
    private val landlinePatterns = listOf(
        // Seoul: 02-xxx-xxxx or 02-xxxx-xxxx
        Regex("""(?:\+82[-\s]?)?0?2[-\s]?(\d{3,4})[-\s]?(\d{4})"""),
        // Other cities: 0xx-xxx-xxxx or 0xx-xxxx-xxxx
        Regex("""(?:\+82[-\s]?)?0?([3-6][0-9])[-\s]?(\d{3,4})[-\s]?(\d{4})"""),
    )
    
    fun extractPhoneNumbers(text: String): List<PhoneNumber> {
        val phoneNumbers = mutableSetOf<PhoneNumber>()
        
        // Extract mobile numbers
        for (pattern in mobilePatterns) {
            pattern.findAll(text).forEach { match ->
                val areaCode = match.groupValues[1]
                val middle = match.groupValues[2]
                val last = match.groupValues[3]
                
                val normalized = "0$areaCode$middle$last"
                val formatted = "0$areaCode-$middle-$last"
                
                phoneNumbers.add(PhoneNumber(normalized, formatted))
            }
        }
        
        // Extract landline numbers
        for (pattern in landlinePatterns) {
            pattern.findAll(text).forEach { match ->
                val areaCode = if (match.groupValues.size > 1 && match.groupValues[1].length == 2) {
                    match.groupValues[1]
                } else {
                    "2" // Seoul
                }
                
                val middle = if (areaCode == "2") {
                    match.groupValues[1]
                } else {
                    match.groupValues[2]
                }
                
                val last = if (areaCode == "2") {
                    match.groupValues[2]
                } else {
                    match.groupValues[3]
                }
                
                val normalized = "0$areaCode$middle$last"
                val formatted = "0$areaCode-$middle-$last"
                
                phoneNumbers.add(PhoneNumber(normalized, formatted))
            }
        }
        
        return phoneNumbers.toList()
    }
    
    fun containsEmail(text: String): Boolean {
        val emailPattern = Regex("""[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\.[a-zA-Z]{2,}""")
        return emailPattern.containsMatchIn(text)
    }
}
