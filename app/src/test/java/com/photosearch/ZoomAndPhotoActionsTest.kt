package com.photosearch

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.photosearch.data.FaceEntity
import com.photosearch.data.PersonEntity
import com.photosearch.data.PhotoDatabase
import com.photosearch.data.PhotoEntity
import com.photosearch.faces.FaceClustering
import com.photosearch.faces.FaceIndex
import com.photosearch.media.PhotoActions
import com.photosearch.ui.ZoomMath
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ZoomAndPhotoActionsTest {
    private lateinit var ctx: Context
    private lateinit var db: PhotoDatabase

    @Before
    fun setUp() {
        for ((cls, field) in listOf(PhotoDatabase::class.java to "INSTANCE", FaceIndex::class.java to "instance")) {
            val f = cls.getDeclaredField(field); f.isAccessible = true
            (f.get(null) as? PhotoDatabase)?.close(); f.set(null, null)
        }
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getDatabasePath("photo_search.db").delete()
        db = PhotoDatabase.getInstance(ctx)
    }

    // ---- zoom math ----
    private val box = 1080f to 2340f

    @Test
    fun doubleTapZoomsTo2_5AndBack() {
        val z = ZoomMath.doubleTap(ZoomMath.State(), 0f, 0f, 4000f, 3000f, box.first, box.second)
        assertEquals(2.5f, z.scale, 0.001f)
        assertFalse(ZoomMath.doubleTap(z, 0f, 0f, 4000f, 3000f, box.first, box.second).isZoomed)
    }

    @Test
    fun panIsClampedToImageEdgesAndPinchKeepsPointUnderFingers() {
        // landscape image fitted in portrait screen: 1080 x 810
        val s = ZoomMath.transform(ZoomMath.State(), 2f, 0f, 0f, 0f, 0f, 4000f, 3000f, box.first, box.second)
        assertEquals(2f, s.scale, 0.001f)
        val far = ZoomMath.transform(s, 1f, 5000f, 5000f, 0f, 0f, 4000f, 3000f, box.first, box.second)
        assertEquals((1080f * 2 - 1080f) / 2, far.offsetX, 0.01f)       // horizontal: image wider than screen
        assertEquals(0f, far.offsetY, 0.01f)  // vertical: still letterboxed -> no pan
        // zoom around a point off-centre: the content point under it stays put
        val cx = 300f
        val z = ZoomMath.transform(ZoomMath.State(), 2f, 0f, 0f, cx, 0f, 4000f, 3000f, box.first, box.second)
        val contentBefore = cx / 1f
        val contentAfter = (cx - z.offsetX) / z.scale
        assertEquals(contentBefore, contentAfter, 0.01f)
        // pinching back to 1x recentres
        val back = ZoomMath.transform(z, 0.1f, 50f, 50f, 0f, 0f, 4000f, 3000f, box.first, box.second)
        assertEquals(1f, back.scale, 0.001f); assertEquals(0f, back.offsetX, 0.001f)
    }

    @Test
    fun zoomDecodeUsesFullResolutionUnlessOverBudget() {
        val budget = ZoomMath.zoomBudgetBytes(512L shl 20, 200L shl 20)      // free 312 MB / 4 = 78 MB
        assertEquals(78L shl 20, budget)
        assertEquals(1, ZoomMath.decodeSample(4000, 3000, budget))            // 48 MB
        assertEquals(4, ZoomMath.decodeSample(12000, 9000, budget))           // 432 MB -> 1/2 = 108 MB -> 1/4 = 27 MB
        assertEquals(16L shl 20, ZoomMath.zoomBudgetBytes(256L shl 20, 250L shl 20))
    }

    // ---- share / delete index removal ----
    private suspend fun photo(uri: String, ocr: String = "") = db.photoDao().insertPhoto(
        PhotoEntity(contentUri = uri, dateModified = 1, size = 1, ocrText = ocr, phoneNumbers = "[]", tags = "[]",
            isBusinessCard = false, indexedAt = 1))

    @Test
    fun shareSendsContentUrisWithReadPermission() {
        val app = ctx as android.app.Application
        assertTrue(PhotoActions.share(ctx, listOf("content://media/external/images/media/1")))
        var chooser = shadowOf(app).nextStartedActivity
        var send = chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)!!
        assertEquals(Intent.ACTION_SEND, send.action)
        assertTrue(send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)

        assertTrue(PhotoActions.share(ctx, listOf("content://media/external/images/media/1", "content://media/external/images/media/2")))
        chooser = shadowOf(app).nextStartedActivity
        send = chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)!!
        assertEquals(Intent.ACTION_SEND_MULTIPLE, send.action)
        assertEquals(2, send.getParcelableArrayListExtra(Intent.EXTRA_STREAM, android.net.Uri::class.java)!!.size)
        assertEquals(2, send.clipData!!.itemCount)
    }

    @Test
    fun deletedPhotosLeaveIndexFacesAndSearch() = runBlocking {
        val gone = "content://media/external/images/media/11"
        val keep = "content://media/external/images/media/12"
        photo(gone, "receipt"); photo(keep, "receipt")
        val pid = db.faceDao().insertPerson(PersonEntity(name = "동휘", createdAt = 1))
        val e = FaceClustering.toBytes(FloatArray(128) { if (it == 0) 1f else 0f })
        db.faceDao().insertFace(FaceEntity(photoUri = gone, boxLeft = .1f, boxTop = .1f, boxRight = .4f, boxBottom = .4f, embedding = e, personId = pid, createdAt = 1))
        db.faceDao().insertFace(FaceEntity(photoUri = keep, boxLeft = .1f, boxTop = .1f, boxRight = .4f, boxBottom = .4f, embedding = e, personId = pid, createdAt = 1))

        assertEquals(1, PhotoActions.removeFromIndex(ctx, listOf(gone)))
        assertEquals(null, db.photoDao().getPhotoByUri(gone))
        assertEquals(0, db.faceDao().getFacesForPhoto(gone).size)
        assertEquals(1, db.faceDao().getFacesForPhoto(keep).size)
        assertEquals(listOf(keep), db.photoDao().searchPhotos("receipt").first().map { it.contentUri })   // FTS updated
        assertEquals(0, PhotoActions.removeFromIndex(ctx, listOf(gone)))  // already gone
    }
}
