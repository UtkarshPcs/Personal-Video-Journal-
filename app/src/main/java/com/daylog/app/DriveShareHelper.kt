package com.daylog.app

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.FileProvider
import java.io.File

/**
 * Shares a cached video file directly to the official Google Drive app using FileProvider
 * and an explicit `ACTION_SEND` intent, falling back to the system share sheet if Drive
 * is not installed.
 */
object DriveShareHelper {

    const val GOOGLE_DRIVE_PACKAGE = "com.google.android.apps.docs"
    private const val VIDEO_MIME_TYPE = "video/mp4"

    fun shareVideoToDrive(context: Context, videoFile: File, dayNumber: Int): Boolean {
        val fileName = videoFile.name
        val authority = "${context.packageName}.fileprovider"
        val contentUri = FileProvider.getUriForFile(context, authority, videoFile)

        val baseIntent = Intent(Intent.ACTION_SEND).apply {
            type = VIDEO_MIME_TYPE
            putExtra(Intent.EXTRA_STREAM, contentUri)
            putExtra(Intent.EXTRA_SUBJECT, fileName)
            putExtra(Intent.EXTRA_TITLE, fileName)
            putExtra(Intent.EXTRA_TEXT, context.getString(R.string.day_label, dayNumber))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            // ClipData ensures read permission propagates reliably across Android versions and choosers.
            clipData = ClipData.newRawUri(fileName, contentUri)
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

        val driveIntent = Intent(baseIntent).apply {
            setPackage(GOOGLE_DRIVE_PACKAGE)
        }

        val packageManager = context.packageManager
        val canOpenDriveDirectly =
            packageManager.resolveActivity(driveIntent, PackageManager.MATCH_DEFAULT_ONLY) != null

        if (canOpenDriveDirectly) {
            try {
                context.startActivity(driveIntent)
                return true
            } catch (_: ActivityNotFoundException) {
                // Fall through to generic chooser below.
            }
        }

        val chooserTitle = context.getString(R.string.drive_chooser_title, fileName)
        val chooserIntent = Intent.createChooser(baseIntent, chooserTitle).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

        return try {
            context.startActivity(chooserIntent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        }
    }
}
