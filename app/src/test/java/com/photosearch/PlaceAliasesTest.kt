package com.photosearch

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.photosearch.data.PhotoDatabase
import com.photosearch.data.PhotoEntity
import com.photosearch.location.PlaceAliases
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlaceAliasesTest {

    @Test
    fun modernizesOldKoreanCityNames() {
        assertEquals("서울", PlaceAliases.modernizeCityKo("Seoul", "한성"))
        assertEquals("도쿄", PlaceAliases.modernizeCityKo("Tokyo", "동경"))
        assertEquals("베이징", PlaceAliases.modernizeCityKo("Beijing", "북경"))
        assertEquals("상하이", PlaceAliases.modernizeCityKo("Shanghai", "상해"))
        assertEquals("부산", PlaceAliases.modernizeCityKo("Busan", "부산시"))
        assertEquals("오사카", PlaceAliases.modernizeCityKo("Osaka", "오사카 시"))
        assertEquals("천안", PlaceAliases.modernizeCityKo("Cheonan", "天安市"))
    }

    @Test
    fun addsDistrictAndMetroAliasesForHaeundaeGangnamAndShinjuku() {
        val haeundae = PlaceAliases.normalizeLocationTags("Gijang/기장, South Korea/한국; KR KOR", 35.1587, 129.1604)
        assertTrue(haeundae.contains("해운대구"))
        assertTrue(haeundae.contains("해운대"))
        assertTrue(haeundae.contains("부산"))

        val gangnam = PlaceAliases.normalizeLocationTags("Seoul/한성, South Korea/한국; KR KOR", 37.4979, 127.0276)
        assertTrue(gangnam.startsWith("Seoul/서울,"))
        assertTrue(gangnam.contains("강남구"))
        assertTrue(gangnam.contains("강남"))

        val shinjuku = PlaceAliases.normalizeLocationTags("Shinjuku/Shinjuku, Japan/일본; JP JPN", 35.6938, 139.7034)
        assertTrue(shinjuku.contains("신주쿠"))
        assertTrue(shinjuku.contains("도쿄"))
    }

    @Test
    fun applyToExistingUpdatesLegacyRowsInDatabase() = runBlocking {
        val f = PhotoDatabase::class.java.getDeclaredField("INSTANCE")
        f.isAccessible = true
        (f.get(null) as? PhotoDatabase)?.close()
        f.set(null, null)
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ctx.getDatabasePath("photo_search.db").delete()
        ctx.getSharedPreferences("indexing", Context.MODE_PRIVATE).edit().clear().commit()
        val db = PhotoDatabase.getInstance(ctx)
        db.photoDao().insertPhoto(
            PhotoEntity(
                contentUri = "u_tokyo", dateModified = 1, size = 1, ocrText = "", phoneNumbers = "[]", tags = "[]",
                isBusinessCard = false, indexedAt = 1,
                locationTags = "Tokyo/동경, Japan/일본; JP JPN", latitude = 35.6895, longitude = 139.6917
            )
        )
        val changed = PlaceAliases.applyToExisting(ctx, db, force = true)
        assertEquals(1, changed)
        val updated = db.photoDao().getPhotoByUri("u_tokyo")!!.locationTags
        assertTrue(updated.startsWith("Tokyo/도쿄,"))
    }
}
