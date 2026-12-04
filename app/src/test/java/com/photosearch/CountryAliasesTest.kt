package com.photosearch

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.photosearch.data.PhotoDatabase
import com.photosearch.data.PhotoEntity
import com.photosearch.location.CountryAliases
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CountryAliasesTest {
    private lateinit var ctx: Context
    private lateinit var db: PhotoDatabase

    @Before
    fun setUp() {
        val f = PhotoDatabase::class.java.getDeclaredField("INSTANCE"); f.isAccessible = true
        (f.get(null) as? PhotoDatabase)?.close(); f.set(null, null)
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getDatabasePath("photo_search.db").delete()
        ctx.getSharedPreferences("indexing", Context.MODE_PRIVATE).edit().clear().commit()
        db = PhotoDatabase.getInstance(ctx)
    }

    private fun words(code: String, lat: Double? = null, lon: Double? = null) =
        CountryAliases.aliasesFor(CountryAliases.table(ctx), code, lat, lon).lowercase().split(" ").toSet()

    @Test
    fun tableHasCodesEnglishAndKoreanNames() {
        assertTrue(words("GB").containsAll(listOf("gb", "gbr", "uk", "britain", "great", "영국")))
        assertTrue(words("US").containsAll(listOf("us", "usa", "america", "미국", "미합중국")))
        assertTrue(words("JP").containsAll(listOf("jp", "jpn", "japan", "일본")))
        assertTrue(words("KR").containsAll(listOf("kr", "kor", "korea", "대한민국", "한국")))
        assertTrue(words("AD").containsAll(listOf("and", "andorra")))        // geocoder only had "AD"
    }

    @Test
    fun ukConstituentCountryFromLocation() {
        assertTrue("england" in words("GB", 51.5074, -0.1278))
        assertTrue("scotland" in words("GB", 55.9533, -3.1883))
        assertTrue("wales" in words("GB", 51.4816, -3.1791))
        assertTrue(words("GB", 54.5973, -5.9301).containsAll(listOf("northern", "ireland", "북아일랜드")))
        assertTrue("scotland" !in words("GB", 51.5074, -0.1278))
    }

    private suspend fun photo(uri: String, loc: String, lat: Double?, lon: Double?) = db.photoDao().insertPhoto(
        PhotoEntity(contentUri = uri, dateModified = 1, size = 1, ocrText = "", phoneNumbers = "[]", tags = "[]",
            isBusinessCard = false, indexedAt = 1, locationTags = loc, latitude = lat, longitude = lon))

    private suspend fun find(q: String) = db.photoDao().searchPhotos(q).first().map { it.contentUri }.toSet()

    @Test
    fun existingPhotosGetAliasesWithoutReindex() = runBlocking {
        photo("london", "London/런던, United Kingdom/영국", 51.5074, -0.1278)
        photo("edinburgh", "Edinburgh/에든버러, United Kingdom/영국", 55.9533, -3.1883)
        photo("nogps", "London/런던, United Kingdom/영국", null, null)
        photo("ny", "New York City/뉴욕, United States/미국", 40.71, -74.0)
        photo("andorra", "Andorra la Vella/안도라라베야, AD/안도라", 42.5, 1.52)
        photo("atlantis", "Nowhere/어딘가, Atlantis/아틀란티스", 1.0, 1.0)
        photo("none", "", null, null)
        assertEquals(emptySet<String>(), find("uk"))

        assertEquals(5, CountryAliases.applyToExisting(ctx, db))

        assertEquals(setOf("london", "edinburgh", "nogps"), find("uk"))
        assertEquals(setOf("london", "edinburgh", "nogps"), find("gbr"))
        assertEquals(setOf("london", "edinburgh", "nogps"), find("britain"))
        assertEquals(setOf("london"), find("england"))
        assertEquals(setOf("edinburgh"), find("scotland"))
        assertEquals(setOf("london", "nogps"), find("London"))
        assertEquals(setOf("ny"), find("usa"))
        assertEquals(setOf("ny"), find("america"))
        assertEquals(setOf("ny"), find("미합중국"))
        assertEquals(setOf("andorra"), find("andorra"))
        val london = db.photoDao().getPhotoByUri("london")!!
        assertEquals("London/런던, United Kingdom/영국", CountryAliases.display(london.locationTags))
        assertEquals("Nowhere/어딘가, Atlantis/아틀란티스", db.photoDao().getPhotoByUri("atlantis")!!.locationTags)

        assertEquals(0, CountryAliases.applyToExisting(ctx, db))               // once per table version
        assertEquals(0, CountryAliases.applyToExisting(ctx, db, force = true))  // idempotent
    }

    @Test
    fun newPhotosGetAliasesToo() {
        val t = CountryAliases.withAliases(ctx, "London/런던, United Kingdom/영국", "GB", 51.5074, -0.1278)
        assertTrue(t.startsWith("London/런던, United Kingdom/영국; "))
        assertTrue(t.substringAfter("; ").lowercase().split(" ").containsAll(listOf("uk", "gb", "gbr", "england")))
        assertTrue(!t.substringAfter("; ").contains("영국"))                     // no duplicate of the stored name
        assertEquals("", CountryAliases.withAliases(ctx, "", "GB", null, null))
    }
}
