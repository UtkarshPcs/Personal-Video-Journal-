package com.daylog.app

import android.content.Context
import android.content.SharedPreferences
import java.io.File

/**
 * Persists the sequential journal day counter, camera preferences, Google Drive target folder,
 * and manages DayLog's private `cacheDir/pending_uploads/` directory.
 *
 * Recordings are stored strictly inside `context.cacheDir/pending_uploads/` as `Day_<X>.mp4`
 * so nothing ever touches public MediaStore or the phone's gallery.
 */
class DayTrackerPrefs(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getCurrentDay(): Int = prefs.getInt(KEY_CURRENT_DAY, DEFAULT_DAY).coerceAtLeast(DEFAULT_DAY)

    fun setCurrentDay(day: Int): Int {
        val sanitized = day.coerceAtLeast(DEFAULT_DAY)
        prefs.edit().putInt(KEY_CURRENT_DAY, sanitized).apply()
        return sanitized
    }

    fun incrementDay(): Int {
        val next = getCurrentDay() + 1
        prefs.edit().putInt(KEY_CURRENT_DAY, next).apply()
        return next
    }

    /** Returns persisted quality label key (`MAX`, `UHD`, `FHD`, `HD`, `SD`) for the given lens. */
    fun getPreferredQualityKey(isFrontCamera: Boolean): String {
        val key = if (isFrontCamera) KEY_QUALITY_FRONT else KEY_QUALITY_BACK
        return prefs.getString(key, QUALITY_MAX) ?: QUALITY_MAX
    }

    fun setPreferredQualityKey(isFrontCamera: Boolean, qualityKey: String) {
        val key = if (isFrontCamera) KEY_QUALITY_FRONT else KEY_QUALITY_BACK
        prefs.edit().putString(key, qualityKey).apply()
    }

    fun getActiveFilter(): VideoFilter {
        return VideoFilter.fromKey(prefs.getString(KEY_FILTER, VideoFilter.ORIGINAL.key))
    }

    fun setActiveFilter(filter: VideoFilter) {
        prefs.edit().putString(KEY_FILTER, filter.key).apply()
    }

    fun isAudioEnabled(): Boolean = prefs.getBoolean(KEY_AUDIO_ENABLED, true)

    fun setAudioEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUDIO_ENABLED, enabled).apply()
    }

    // --- Google Drive Folder Persistence ---

    fun getDriveFolderId(): String? = prefs.getString(KEY_DRIVE_FOLDER_ID, null)?.takeIf { it.isNotBlank() }

    fun getDriveFolderName(): String? = prefs.getString(KEY_DRIVE_FOLDER_NAME, null)?.takeIf { it.isNotBlank() }

    fun setDriveFolder(folderId: String, folderName: String) {
        prefs.edit()
            .putString(KEY_DRIVE_FOLDER_ID, folderId)
            .putString(KEY_DRIVE_FOLDER_NAME, folderName)
            .apply()
    }

    fun clearDriveFolder() {
        prefs.edit()
            .remove(KEY_DRIVE_FOLDER_ID)
            .remove(KEY_DRIVE_FOLDER_NAME)
            .apply()
    }

    // --- Sync Status Persistence (for display across app restarts) ---

    fun getLastSyncStatus(): String? = prefs.getString(KEY_LAST_SYNC_STATUS, null)

    fun setLastSyncStatus(status: String) {
        prefs.edit().putString(KEY_LAST_SYNC_STATUS, status).apply()
    }

    data class CacheStats(
        val fileCount: Int,
        val sizeBytes: Long
    ) {
        val sizeMb: Double
            get() = sizeBytes / (1024.0 * 1024.0)
    }

    companion object {
        private const val PREFS_NAME = "daylog_prefs"
        private const val KEY_CURRENT_DAY = "current_day"
        private const val KEY_QUALITY_FRONT = "quality_front"
        private const val KEY_QUALITY_BACK = "quality_back"
        private const val KEY_FILTER = "active_filter"
        private const val KEY_AUDIO_ENABLED = "audio_enabled"
        private const val KEY_DRIVE_FOLDER_ID = "drive_folder_id"
        private const val KEY_DRIVE_FOLDER_NAME = "drive_folder_name"
        private const val KEY_LAST_SYNC_STATUS = "last_sync_status"
        private const val DEFAULT_DAY = 1
        const val QUALITY_MAX = "MAX"
        const val RECORDINGS_DIR_NAME = "pending_uploads"
        const val DEFAULT_DRIVE_FOLDER_NAME = "VideoJournal"

        fun getRecordingsDir(context: Context): File {
            val dir = File(context.applicationContext.cacheDir, RECORDINGS_DIR_NAME)
            if (!dir.exists()) {
                dir.mkdirs()
            }
            return dir
        }

        fun getVideoFileForDay(context: Context, day: Int): File {
            return File(getRecordingsDir(context), "Day_${day}.mp4")
        }

        fun getPendingVideoFiles(context: Context): List<File> {
            val dir = File(context.applicationContext.cacheDir, RECORDINGS_DIR_NAME)
            if (!dir.exists() || !dir.isDirectory) return emptyList()
            return dir.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".mp4", ignoreCase = true) && it.length() > 0L }
                ?.sortedBy { it.name }
                ?: emptyList()
        }

        fun getCacheStats(context: Context): CacheStats {
            val dir = File(context.applicationContext.cacheDir, RECORDINGS_DIR_NAME)
            if (!dir.exists() || !dir.isDirectory) {
                return CacheStats(fileCount = 0, sizeBytes = 0L)
            }
            val files = dir.listFiles()?.filter { it.isFile } ?: emptyList()
            val totalBytes = files.sumOf { it.length() }
            return CacheStats(fileCount = files.size, sizeBytes = totalBytes)
        }

        /**
         * Deletes every cached file inside `cacheDir/pending_uploads/`.
         * Returns the number of bytes freed.
         */
        fun clearCache(context: Context): Long {
            val dir = File(context.applicationContext.cacheDir, RECORDINGS_DIR_NAME)
            if (!dir.exists() || !dir.isDirectory) return 0L
            var freedBytes = 0L
            dir.listFiles()?.forEach { file ->
                if (file.isFile) {
                    val size = file.length()
                    if (file.delete()) {
                        freedBytes += size
                    }
                }
            }
            return freedBytes
        }
    }
}
