package com.daylog.app

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Deletes a single cached `Day_<X>.mp4` file from the app's private cache directory
 * after a 2-hour delay and while network connectivity is available, giving the official
 * Google Drive app ample time to finish uploading in the background.
 */
class DeleteCachedVideoWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : Worker(appContext, workerParams) {

    override fun doWork(): Result {
        val filePath = inputData.getString(KEY_FILE_PATH)
        if (filePath.isNullOrBlank()) {
            Log.w(TAG, "Missing file path in worker input data; skipping cleanup.")
            return Result.success()
        }

        return try {
            val recordingsDir = DayTrackerPrefs.getRecordingsDir(applicationContext).canonicalFile
            val targetFile = File(filePath).canonicalFile

            // Safety check: only ever delete files inside cacheDir/recordings/
            val isInsideRecordingsDir = targetFile.path.startsWith(recordingsDir.path + File.separator)
            if (!isInsideRecordingsDir) {
                Log.w(TAG, "Refusing to delete file outside recordings cache: ${targetFile.path}")
                return Result.failure()
            }

            if (!targetFile.exists()) {
                Log.d(TAG, "Cached video already removed: ${targetFile.name}")
                return Result.success()
            }

            if (targetFile.delete()) {
                Log.i(TAG, "Auto-deleted cached video: ${targetFile.name}")
                Result.success()
            } else {
                Log.w(TAG, "Failed to delete cached video: ${targetFile.name}; retrying.")
                Result.retry()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error deleting cached video at $filePath", e)
            Result.retry()
        }
    }

    companion object {
        private const val TAG = "DeleteCachedVideoWorker"
        private const val KEY_FILE_PATH = "file_path"
        private const val CLEANUP_DELAY_HOURS = 2L
        const val TAG_CLEANUP = "daylog_cache_cleanup"

        fun schedule(context: Context, videoFile: File) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val cleanupRequest = OneTimeWorkRequestBuilder<DeleteCachedVideoWorker>()
                .setInitialDelay(CLEANUP_DELAY_HOURS, TimeUnit.HOURS)
                .setConstraints(constraints)
                .setInputData(workDataOf(KEY_FILE_PATH to videoFile.absolutePath))
                .addTag(TAG_CLEANUP)
                .build()

            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                "cleanup_${videoFile.name}",
                ExistingWorkPolicy.REPLACE,
                cleanupRequest
            )
            Log.d(TAG, "Scheduled cleanup for ${videoFile.name} in ${CLEANUP_DELAY_HOURS}h")
        }

        fun cancelAllPending(context: Context) {
            WorkManager.getInstance(context.applicationContext).cancelAllWorkByTag(TAG_CLEANUP)
        }
    }
}
