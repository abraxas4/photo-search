package com.photosearch.utils

/**
 * v1.0.12: App Logs filter chips. Works on whole log entries (an entry is a timestamped line plus any
 * following lines such as a stack trace). Only the view is filtered; the log file is never changed.
 */
object LogFilter {
    enum class Category(val label: String) { ALL("All"), FACES("Faces"), INDEXING("Indexing"), ERRORS("Errors") }

    data class Entry(val level: String, val tag: String, val text: String)

    private val head = Regex("""^\d\d-\d\d \d\d:\d\d:\d\d\.\d{3} (\w+)/([^:]+): (.*)$""")
    private val faceTags = setOf("FaceIndex", "FaceEngine", "FaceAligner", "FaceClustering", "People")
    private val faceWords = Regex("""\b(FACE_\w*|PERSON_\w*)""")
    private val indexingTags = setOf("IndexingWorker", "PhotoRepository", "LandmarkFinder", "VisionLandmarkClassifier",
        "OfflineGeocoder", "ObjectDetector", "TextRecognizer", "ExifExtractor", "CountryAliases", "MediaScanner", "MainViewModel")
    private val indexingWords = Regex("""\b(INDEX\w*|FULL_REINDEX\w*|RESCAN\w*|LANDMARK\w*|GEOCOD\w*|VISION\w*|COUNTRY_ALIAS\w*|SKIP|BATTERY\w*|LIMITS)\b""")
    private val errorWords = Regex("""\b\w*(_FAILED|_ERROR)\b""")

    fun parse(log: String): List<Entry> {
        val out = ArrayList<Entry>()
        val sb = StringBuilder(); var level = ""; var tag = ""
        fun flush() { if (sb.isNotEmpty()) out.add(Entry(level, tag, sb.toString().trimEnd('\n'))); sb.setLength(0) }
        for (line in log.split('\n')) {
            val m = head.find(line)
            if (m != null) { flush(); level = m.groupValues[1]; tag = m.groupValues[2] }
            else if (sb.isEmpty() && line.isEmpty()) continue
            sb.append(line).append('\n')
        }
        flush()
        return out
    }

    fun isFace(e: Entry) = e.tag in faceTags || faceWords.containsMatchIn(e.text.substringBefore('\n'))
    fun isError(e: Entry) = e.level == "E" || e.level == "FATAL" || errorWords.containsMatchIn(e.text.substringBefore('\n'))
    fun isIndexing(e: Entry) = !isFace(e) && (e.tag in indexingTags || indexingWords.containsMatchIn(e.text.substringBefore('\n')))

    fun matches(e: Entry, c: Category) = when (c) {
        Category.ALL -> true
        Category.FACES -> isFace(e)
        Category.INDEXING -> isIndexing(e)
        Category.ERRORS -> isError(e)
    }

    /** Entries of [c], in file order, joined back as text (what Copy copies). */
    fun filter(log: String, c: Category): List<String> =
        if (c == Category.ALL) parse(log).map { it.text } else parse(log).filter { matches(it, c) }.map { it.text }
}
