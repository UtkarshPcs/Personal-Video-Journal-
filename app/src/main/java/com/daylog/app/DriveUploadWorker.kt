package com.daylog.app

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.google.api.client.googleapis.extensions.android.gms.auth.UserRecoverableAuthIOException
import com.google.api.client.googleapis.json.GoogleJsonResponseException
import com.google.api.client.googleapis.media.MediaHttpUploader
import com.google.api.client.http.FileContent
import com.google.api.services.drive.model.File as DriveFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Reliable background [CoroutineWorker] that uploads a single cached `Day_<X>.mp4` file from
 * `cacheDir/pending_uploads/` to the selected Google Drive folder via Drive REST API v3.
 *
 * Strict safety rule: the local file is ONLY deleted after Drive returns a non-null file `id`
 * AND `uploadedFile.size == localFile.length()`. On any failure or mismatch, the local file is
 * kept intact and WorkManager retries automatically when connectivity returns.
 */
class DriveUploadWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val filePath = inputData.getString(KEY_FILE_PATH)
        if (filePath.isNullOrBlank()) {
            Log.w(TAG, "Missing file path in DriveUploadWorker input data.")
            return@withContext Result.failure()
        }

        val pendingDir = DayTrackerPrefs.getRecordingsDir(applicationContext).canonicalFile
        val localFile = File(filePath).canonicalFile

        // Safety check: only ever read/delete files inside cacheDir/pending_uploads/
        if (!localFile.path.startsWith(pendingDir.path + File.separator)) {
            Log.w(TAG, "Refusing to upload file outside pending_uploads: ${localFile.path}")
            return@withContext Result.failure()
        }

        if (!localFile.exists() || localFile.length() == 0L) {
            Log.d(TAG, "Pending file already removed or empty: ${localFile.name}")
            updateRemainingStatus()
            return@withContext Result.success()
        }

        val account = DriveManager.getSignedInAccountWithDriveScope(applicationContext)
        if (account == null) {
            DriveManager.updateStatus(applicationContext, "Sign in required")
            return@withContext Result.failure()
        }

        val prefs = DayTrackerPrefs(applicationContext)
        val localSize = localFile.length()

        return@withContext try {
            val drive = DriveManager.buildDriveService(applicationContext, account)
            val targetFolder = DriveManager.resolveOrCreateTargetFolder(
                context = applicationContext,
                drive = drive,
                prefs = prefs
            )

            DriveManager.updateStatus(applicationContext, "Uploading ${localFile.name}…")

            val metadata = DriveFile().apply {
                name = localFile.name
                parents = listOf(targetFolder.id)
                mimeType = VIDEO_MIME_TYPE
            }

            val mediaContent = FileContent(VIDEO_MIME_TYPE, localFile)
            val createRequest = drive.files()
                .create(metadata, mediaContent)
                .setFields("id, name, size")

            // Use chunked resumable upload (1 MB chunks) for reliability on mobile networks
            createRequest.mediaHttpUploader.apply {
                isDirectUploadEnabled = false
                chunkSize = MediaHttpUploader.MINIMUM_CHUNK_SIZE * 4
            }

            val uploadedFile = createRequest.execute()
            val remoteId = uploadedFile?.id
            val remoteSize: Long? = uploadedFile?.getSize()

            if (!remoteId.isNullOrBlank() && remoteSize != null && remoteSize == localSize) {
                val deleted = localFile.delete()
                Log.i(
                    TAG,
                    "Verified upload of ${localFile.name} (id=$remoteId, size=$remoteSize bytes). Local deleted=$deleted"
                )
                updateRemainingStatus()
                Result.success()
            } else {
                Log.w(
                    TAG,
                    "Upload verification failed for ${localFile.name}: " +
                        "id=$remoteId, remoteSize=$remoteSize, localSize=$localSize. Keeping local copy."
                )
                DriveManager.updateStatus(applicationContext, "Retrying ${localFile.name}…")
                Result.retry()
            }
        } catch (authEx: UserRecoverableAuthIOException) {
            Log.w(TAG, "User consent required for Drive upload", authEx)
            DriveManager.updateStatus(applicationContext, "Drive permission needed")
            Result.failure()
        } catch (jsonEx: GoogleJsonResponseException) {
            val code = jsonEx.statusCode
            Log.e(TAG, "Drive API error ($code) uploading ${localFile.name}", jsonEx)
            if (code == 404) {
                // Saved folder was deleted in Drive — clear it so next retry recreates VideoJournal
                prefs.clearDriveFolder()
                DriveManager.updateStatus(applicationContext, "Recreating folder…")
                Result.retry()
            } else if (code == 429 || code in 500..599) {
                DriveManager.updateStatus(applicationContext, "Waiting to retry ${localFile.name}…")
                Result.retry()
            } else {
                DriveManager.updateStatus(applicationContext, "Upload failed ($code)")
                Result.failure()
            }
        } catch (ioEx: IOException) {
            Log.w(TAG, "Network error uploading ${localFile.name}; keeping local copy and retrying", ioEx)
            DriveManager.updateStatus(applicationContext, "Waiting for network…")
            Result.retry()
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error uploading ${localFile.name}", e)
            DriveManager.updateStatus(applicationContext, "Retrying ${localFile.name}…")
            Result.retry()
        }
    }

    private fun updateRemainingStatus() {
        val remaining = DayTrackerPrefs.getPendingVideoFiles(applicationContext).size
        val status = if (remaining == 0) {
            "All synced"
        } else {
            "Pending: $remaining"
        }
        DriveManager.updateStatus(applicationContext, status)
    }

    companion object {
        private const val TAG = "DriveUploadWorker"
        private const val KEY_FILE_PATH = "file_path"
        private const val VIDEO_MIME_TYPE = "video/mp4"
        const val TAG_UPLOAD = "daylog_drive_upload"

        fun enqueueUpload(
            context: Context,
            videoFile: File,
            replaceExisting: Boolean = true
        ) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val request = OneTimeWorkRequestBuilder<DriveUploadWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30L, TimeUnit.SECONDS)
                .setInputData(workDataOf(KEY_FILE_PATH to videoFile.absolutePath))
                .addTag(TAG_UPLOAD)
                .build()

            val policy = if (replaceExisting) {
                ExistingWorkPolicy.REPLACE
            } else {
                ExistingWorkPolicy.KEEP
            }

            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                "drive_upload_${videoFile.name}",
                policy,
                request
            )
            Log.d(TAG, "Enqueued DriveUploadWorker for ${videoFile.name}")
        }

        /**
         * Scans `cacheDir/pending_uploads/` and enqueues uploads for every pending `.mp4`.
         * Returns the number of pending files queued.
         */
        fun retryAllPending(context: Context): Int {
            val pendingFiles = DayTrackerPrefs.getPendingVideoFiles(context)
            pendingFiles.forEach { file ->
                enqueueUpload(context, file, replaceExisting = true)
            }
            if (pendingFiles.isNotEmpty()) {
                DriveManager.updateStatus(context, "Queued ${pendingFiles.size} upload(s)…")
            } else {
                DriveManager.updateStatus(context, "All synced")
            }
            return pendingFiles.size
        }

        fun cancelAllPending(context: Context) {
            WorkManager.getInstance(context.applicationContext).cancelAllWorkByTag(TAG_UPLOAD)
        }
    }
}
