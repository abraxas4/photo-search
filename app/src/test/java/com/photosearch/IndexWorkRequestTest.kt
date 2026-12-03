package com.photosearch

import androidx.work.Constraints
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import com.photosearch.worker.IndexingWorker
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IndexWorkRequestTest {
    private val constraints = Constraints.Builder().setRequiresBatteryNotLow(true).build()

    @Test
    fun v105_expedited_plus_batteryNotLow_throws() {
        try {
            OneTimeWorkRequestBuilder<IndexingWorker>().setConstraints(constraints)
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST).build()
            throw AssertionError("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("Expedited jobs only support"))
        }
    }

    @Test
    fun v106_request_builds() {
        assertNotNull(OneTimeWorkRequestBuilder<IndexingWorker>().setConstraints(constraints).build())
    }
}
