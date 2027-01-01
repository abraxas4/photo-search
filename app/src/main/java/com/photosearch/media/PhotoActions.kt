package com.photosearch.media

import android.app.Activity
import android.app.PendingIntent
import android.app.RecoverableSecurityException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import com.photosearch.data.PhotoDatabase
import com.photosearch.faces.FaceIndex
import com.photosearch.utils.AppLogger

/**
 * v1.0.14: actions of the long-press selection in the photo grid (삭제 / 공유 / 갤러리에서 열기).
 * Delete uses the system's trash (MediaStore.createTrashRequest, Android 11+) so photos stay recoverable;
 * createDeleteRequest is used only when trash is not supported; on Android 10 the direct delete with the
 * system's RecoverableSecurityException confirmation.
 */
object PhotoActions {
    enum class DeleteKind { TRASH, DELETE, LEGACY_Q }

    class DeleteRequest(val kind: DeleteKind, val sender: IntentSender?, val doneNow: List<Uri>)

    private fun ids(uris: Collection<String>) = uris.joinToString(", ") { it.substringAfterLast('/') }

    /** Prepares the system confirmation. Launch [DeleteRequest.sender] if not null; [DeleteRequest.doneNow] are already deleted. */
    fun requestDelete(context: Context, uriStrings: List<String>): DeleteRequest {
        val uris = uriStrings.map { Uri.parse(it) }
        AppLogger.i("PhotoActions", "PHOTO_DELETE_REQUEST: ${uris.size} photos (ids ${ids(uriStrings)})")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val pi: PendingIntent = MediaStore.createTrashRequest(context.contentResolver, uris, true)
                return DeleteRequest(DeleteKind.TRASH, pi.intentSender, emptyList())
            } catch (e: Exception) {
                AppLogger.w("PhotoActions", "PHOTO_DELETE_TRASH_UNSUPPORTED: createTrashRequest failed (${e.javaClass.simpleName}: ${e.message}); falling back to createDeleteRequest")
            }
            val pi = MediaStore.createDeleteRequest(context.contentResolver, uris)
            return DeleteRequest(DeleteKind.DELETE, pi.intentSender, emptyList())
        }
        // Android 10: delete directly; the system asks the user through RecoverableSecurityException.
        val done = ArrayList<Uri>()
        var sender: IntentSender? = null
        for (u in uris) {
            try {
                if (context.contentResolver.delete(u, null, null) > 0) done.add(u)
            } catch (e: RecoverableSecurityException) {
                sender = e.userAction.actionIntent.intentSender
            } catch (e: SecurityException) {
                AppLogger.e("PhotoActions", "PHOTO_DELETE_FAILED: $u ${e.javaClass.simpleName}: ${e.message}", e)
            }
        }
        return DeleteRequest(DeleteKind.LEGACY_Q, sender, done)
    }

    fun share(context: Context, uriStrings: List<String>): Boolean = try {
        val uris = ArrayList(uriStrings.map { Uri.parse(it) })
        val send = Intent(if (uris.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).apply {
            type = "image/*"
            if (uris.size == 1) putExtra(Intent.EXTRA_STREAM, uris[0]) else putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            clipData = ClipData.newUri(context.contentResolver, "photos", uris[0]).also { cd -> uris.drop(1).forEach { cd.addItem(ClipData.Item(it)) } }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(send, "사진 공유").apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
        AppLogger.i("PhotoActions", "PHOTO_SHARE: ${uris.size} photos (ids ${ids(uriStrings)})")
        true
    } catch (t: Throwable) {
        AppLogger.e("PhotoActions", "PHOTO_SHARE_FAILED: ${uriStrings.size} photos: ${t.javaClass.simpleName}: ${t.message}", t)
        false
    }

    fun openInGallery(context: Context, uriString: String): Boolean = try {
        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse(uriString), "image/*")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(view)
        AppLogger.i("PhotoActions", "PHOTO_OPEN_GALLERY: id ${uriString.substringAfterLast('/')}")
        true
    } catch (t: Throwable) {
        AppLogger.e("PhotoActions", "PHOTO_OPEN_GALLERY_FAILED: ${t.javaClass.simpleName}: ${t.message}", t)
        false
    }

    /**
     * After the user confirmed the system dialog: removes the photos from the app's index (photos row, its FTS
     * entry via the FTS sync trigger, faces + clustering cache). Returns how many photo rows were removed.
     */
    suspend fun removeFromIndex(context: Context, uriStrings: List<String>): Int = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val db = PhotoDatabase.getInstance(context)
        FaceIndex.get(context).forgetPhotos(uriStrings)
        var n = 0
        for (u in uriStrings) {
            if (db.photoDao().getPhotoByUri(u) != null) n++
            db.photoDao().deletePhoto(u)
        }
        AppLogger.i("PhotoActions", "PHOTO_DELETE_DONE: $n of ${uriStrings.size} photos removed from the index (photos, FTS, faces) (ids ${ids(uriStrings)})")
        n
    }
}
