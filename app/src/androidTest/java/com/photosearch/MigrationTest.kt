package com.photosearch

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.photosearch.data.PhotoDatabase
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException

@RunWith(AndroidJUnit4::class)
class MigrationTest {
    private val TEST_DB = "migration-test"

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        PhotoDatabase::class.java,
        listOf(),
        FrameworkSQLiteOpenHelperFactory()
    )

    @Test
    @Throws(IOException::class)
    fun migrate1To2() {
        // Create DB with version 1 schema
        helper.createDatabase(TEST_DB, 1).apply {
            // Insert test data
            execSQL("""
                INSERT INTO photos (contentUri, dateModified, size, ocrText, phoneNumbers, tags, isBusinessCard, indexedAt)
                VALUES ('content://test1', 1234567890, 1000, 'Test OCR text', '[]', '[{"label":"person","confidence":0.9}]', 0, 1234567890)
            """)
            execSQL("""
                INSERT INTO photos (contentUri, dateModified, size, ocrText, phoneNumbers, tags, isBusinessCard, indexedAt)
                VALUES ('content://test2', 1234567891, 2000, 'Business card text', '[{"normalized":"01012345678","formatted":"010-1234-5678"}]', '[]', 1, 1234567891)
            """)
            close()
        }

        // Re-open the database with version 2 and provide MIGRATION_1_2
        helper.runMigrationsAndValidate(TEST_DB, 2, true, PhotoDatabase.MIGRATION_1_2).apply {
            // Verify data survived
            val cursor = query("SELECT contentUri, ocrText, phoneNumbers, tags, locationTags, dateTags, landmarkTags FROM photos ORDER BY contentUri")
            assert(cursor.count == 2)
            
            // Check first row
            cursor.moveToFirst()
            assert(cursor.getString(0) == "content://test1")
            assert(cursor.getString(1) == "Test OCR text")
            assert(cursor.getString(2) == "[]")
            assert(cursor.getString(3).contains("person"))
            assert(cursor.getString(4) == "") // locationTags default
            assert(cursor.getString(5) == "") // dateTags default
            assert(cursor.getString(6) == "") // landmarkTags default
            
            // Check second row
            cursor.moveToNext()
            assert(cursor.getString(0) == "content://test2")
            assert(cursor.getString(1) == "Business card text")
            assert(cursor.getString(2).contains("010-1234-5678"))
            assert(cursor.getString(3) == "[]")
            
            cursor.close()
            
            // Verify FTS table was rebuilt
            val ftsCursor = query("SELECT docid FROM photos_fts")
            assert(ftsCursor.count == 2)
            ftsCursor.close()
            
            close()
        }
    }
}
