package com.hadafmand.app.core.work

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.hadafmand.app.HadafmandApplication
import kotlinx.coroutines.CancellationException

/**
 * Background worker executing [com.hadafmand.app.core.storage.AttachmentStorageManager.runIdempotentGarbageCollection].
 */
class AttachmentCleanupWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? HadafmandApplication ?: return Result.success()
        return try {
            app.container.attachmentStorageManager.runIdempotentGarbageCollection()
            Result.success()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            Result.retry()
        }
    }

    companion object {
        const val UNIQUE_WORK_NAME: String = "hadafmand_attachment_gc_work"

        fun enqueueOneTimeCleanup(context: Context) {
            val request = OneTimeWorkRequestBuilder<AttachmentCleanupWorker>()
                .addTag(UNIQUE_WORK_NAME)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                UNIQUE_WORK_NAME,
                ExistingWorkPolicy.KEEP,
                request
            )
        }
    }
}
