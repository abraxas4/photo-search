package com.photosearch.utils

object KoreanTagSynonyms {

    // Map of COCO class labels to Korean synonyms
    private val synonymMap = mapOf(
        "person" to listOf("사람", "인물"),
        "bicycle" to listOf("자전거"),
        "car" to listOf("자동차", "차량", "승용차"),
        "motorcycle" to listOf("오토바이", "모터사이클"),
        "airplane" to listOf("비행기", "항공기"),
        "bus" to listOf("버스"),
        "train" to listOf("기차", "열차"),
        "truck" to listOf("트럭", "화물차"),
        "boat" to listOf("보트", "배"),
        "traffic light" to listOf("신호등", "교통신호등"),
        "fire hydrant" to listOf("소화전"),
        "stop sign" to listOf("정지표지판", "정지신호"),
        "parking meter" to listOf("주차미터기"),
        "bench" to listOf("벤치", "의자"),
        "bird" to listOf("새"),
        "cat" to listOf("고양이"),
        "dog" to listOf("개", "강아지"),
        "horse" to listOf("말"),
        "sheep" to listOf("양"),
        "cow" to listOf("소"),
        "elephant" to listOf("코끼리"),
        "bear" to listOf("곰"),
        "zebra" to listOf("얼룩말"),
        "giraffe" to listOf("기린"),
        "backpack" to listOf("배낭", "백팩"),
        "umbrella" to listOf("우산"),
        "handbag" to listOf("핸드백", "가방"),
        "tie" to listOf("넥타이"),
        "suitcase" to listOf("여행가방", "캐리어"),
        "frisbee" to listOf("프리스비"),
        "skis" to listOf("스키"),
        "snowboard" to listOf("스노보드"),
        "sports ball" to listOf("공"),
        "kite" to listOf("연"),
        "baseball bat" to listOf("야구방망이"),
        "baseball glove" to listOf("야구글러브"),
        "skateboard" to listOf("스케이트보드"),
        "surfboard" to listOf("서핑보드"),
        "tennis racket" to listOf("테니스라켓"),
        "bottle" to listOf("병"),
        "wine glass" to listOf("와인잔"),
        "cup" to listOf("컵", "잔"),
        "fork" to listOf("포크"),
        "knife" to listOf("나이프", "칼"),
        "spoon" to listOf("숟가락"),
        "bowl" to listOf("그릇", "볼"),
        "banana" to listOf("바나나"),
        "apple" to listOf("사과"),
        "sandwich" to listOf("샌드위치"),
        "orange" to listOf("오렌지"),
        "broccoli" to listOf("브로콜리"),
        "carrot" to listOf("당근"),
        "hot dog" to listOf("핫도그"),
        "pizza" to listOf("피자"),
        "donut" to listOf("도넛"),
        "cake" to listOf("케이크"),
        "chair" to listOf("의자"),
        "couch" to listOf("소파"),
        "potted plant" to listOf("화분", "식물"),
        "bed" to listOf("침대"),
        "dining table" to listOf("식탁", "테이블"),
        "toilet" to listOf("변기", "화장실"),
        "tv" to listOf("텔레비전", "티비"),
        "laptop" to listOf("노트북"),
        "mouse" to listOf("마우스"),
        "remote" to listOf("리모컨"),
        "keyboard" to listOf("키보드"),
        "cell phone" to listOf("휴대폰", "핸드폰"),
        "microwave" to listOf("전자레인지"),
        "oven" to listOf("오븐"),
        "toaster" to listOf("토스터"),
        "sink" to listOf("싱크대", "세면대"),
        "refrigerator" to listOf("냉장고"),
        "book" to listOf("책"),
        "clock" to listOf("시계"),
        "vase" to listOf("꽃병", "화병"),
        "scissors" to listOf("가위"),
        "teddy bear" to listOf("곰인형", "테디베어"),
        "hair drier" to listOf("헤어드라이어", "드라이어"),
        "toothbrush" to listOf("칫솔")
    )

    // Reverse map for Korean -> English lookup (multi-valued so collisions like "의자" -> bench, chair are preserved)
    private val reverseMultiMap: Map<String, List<String>> by lazy {
        val map = LinkedHashMap<String, MutableList<String>>()
        synonymMap.forEach { (english, koreans) ->
            koreans.forEach { korean ->
                map.getOrPut(korean.lowercase()) { mutableListOf() }.add(english)
            }
        }
        map
    }

    fun getKoreanSynonyms(englishLabel: String): List<String> {
        return synonymMap[englishLabel.lowercase()] ?: emptyList()
    }

    /** Returns all matching English COCO labels for a Korean synonym (preserves collisions like "의자"). */
    fun getEnglishLabels(koreanWord: String): List<String> {
        return reverseMultiMap[koreanWord.lowercase()] ?: emptyList()
    }

    fun getEnglishLabel(koreanWord: String): String? {
        return reverseMultiMap[koreanWord.lowercase()]?.lastOrNull()
    }

    fun isKnownKoreanSynonym(word: String): Boolean = reverseMultiMap.containsKey(word.lowercase())

    /**
     * Expands a single normalized term into itself plus bidirectional YOLO synonyms (and basic English singular).
     */
    fun expandTerm(term: String): List<String> {
        val lower = term.lowercase()
        val out = LinkedHashSet<String>()
        out.add(term)
        // Korean -> English
        reverseMultiMap[lower]?.forEach { out.add(it) }
        // English -> Korean
        synonymMap[lower]?.forEach { out.add(it) }
        // Simple English plural -> singular (e.g. "dogs" -> "dog", "cats" -> "cat")
        if (lower.length > 3 && lower.endsWith("s") && !synonymMap.containsKey(lower)) {
            val singular = lower.dropLast(1)
            if (synonymMap.containsKey(singular)) {
                out.add(singular)
                synonymMap[singular]?.forEach { out.add(it) }
            }
        }
        return out.toList()
    }

    fun matchesTag(query: String, tag: String): Boolean {
        val queryLower = query.lowercase()
        val tagLower = tag.lowercase()

        if (tagLower.contains(queryLower)) return true

        getEnglishLabels(queryLower).forEach { englishLabel ->
            if (tagLower.contains(englishLabel)) return true
        }

        getKoreanSynonyms(queryLower).forEach { korean ->
            if (korean.contains(queryLower)) return true
        }

        return false
    }
}
