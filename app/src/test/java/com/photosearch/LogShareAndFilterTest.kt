package com.photosearch

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.photosearch.utils.AppLogger
import com.photosearch.utils.LogFilter
import com.photosearch.utils.LogShare
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LogShareAndFilterTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun shareSendsTheFullLogFileAsAttachment() {
        AppLogger.initialize(ctx)
        val log = File(File(ctx.filesDir, "logs"), "app_log.txt")
        log.writeText("")
        repeat(4000) { AppLogger.i("PhotoRepository", "LANDMARK_FOUND: photo $it " + "x".repeat(60)) }  // ~400 KB: too big for EXTRA_TEXT
        AppLogger.i("FaceIndex", "FACE_REASSIGN: face 7 marker-line")
        val size = log.length()
        assertTrue(size > 300_000)

        assertTrue(LogShare.share(ctx))
        val chooser = shadowOf(ctx as android.app.Application).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val send = chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)!!
        assertTrue(send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        val uri = send.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)!!
        assertEquals("content", uri.scheme)
        assertEquals(ctx.packageName + ".logs", uri.authority)
        assertTrue((send.getStringExtra(Intent.EXTRA_TEXT) ?: "").length < 1000)       // small text only
        val shared = ctx.contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() }
        assertTrue(shared.contains("LANDMARK_FOUND: photo 0 "))                        // first line of the file
        assertTrue(shared.contains("FACE_REASSIGN: face 7 marker-line"))               // last line
        assertTrue(shared.contains("=== CRASH LOG ==="))
        assertTrue(shared.length >= size)
    }

    @Test
    fun failureIsLoggedNotSilent() {
        AppLogger.initialize(ctx)
        val log = File(File(ctx.filesDir, "logs"), "app_log.txt")
        shadowOf(ctx as android.app.Application).checkActivities(true)          // no activity can handle ACTION_CHOOSER -> throws
        val ok = LogShare.share(ctx)
        shadowOf(ctx).checkActivities(false)
        assertEquals(false, ok)
        assertTrue(log.readText().contains("LOG_SHARE_FAILED"))
    }

    private val sample = """
12-04 13:00:00.000 I/PhotoRepository: LANDMARK_FOUND: Big Ben
12-04 13:00:01.000 I/FaceIndex: FACE_REASSIGN: face 1 person 2 -> 3 sim_source=0.512 sim_target=0.701
12-04 13:00:02.000 I/IndexingWorker: FULL_REINDEX_PROGRESS: 25/100
12-04 13:00:03.000 E/PhotoRepository: FACE_ERROR: face indexing failed
java.lang.IllegalStateException: boom
	at a.b.c(X.kt:1)
12-04 13:00:04.000 I/People: PERSON_ASSIGN_PICK: cluster 5 -> 동휘
12-04 13:00:05.000 E/LogShare: LOG_SHARE_FAILED: ActivityNotFoundException
12-04 13:00:06.000 W/CountryAliases: COUNTRY_ALIAS_UNKNOWN: 1 photos
""".trimStart()

    @Test
    fun filterChips() {
        val faces = LogFilter.filter(sample, LogFilter.Category.FACES)
        assertEquals(3, faces.size)
        assertTrue(faces[0].contains("FACE_REASSIGN") && faces[1].contains("FACE_ERROR") && faces[2].contains("PERSON_ASSIGN_PICK"))
        assertTrue(faces[1].contains("at a.b.c(X.kt:1)"))                    // stack trace stays with its entry
        val idx = LogFilter.filter(sample, LogFilter.Category.INDEXING)
        assertEquals(listOf("LANDMARK_FOUND", "FULL_REINDEX_PROGRESS", "COUNTRY_ALIAS_UNKNOWN"), idx.map { it.substringAfter(": ").substringBefore(":") })
        val err = LogFilter.filter(sample, LogFilter.Category.ERRORS)
        assertEquals(2, err.size)
        assertEquals(7, LogFilter.filter(sample, LogFilter.Category.ALL).size)
    }
}
