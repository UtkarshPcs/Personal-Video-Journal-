package com.daylog.app

import android.accounts.Account
import android.content.Context
import android.content.Intent
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInAccount
import com.google.android.gms.auth.api.signin.GoogleSignInClient
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.Scope
import com.google.api.client.googleapis.extensions.android.gms.auth.GoogleAccountCredential
import com.google.api.client.http.javanet.NetHttpTransport
import com.google.api.client.json.gson.GsonFactory
import com.google.api.services.drive.Drive
import com.google.api.services.drive.DriveScopes
import com.google.api.services.drive.model.File as DriveFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * Manages Google Sign-In (`DRIVE_FILE` scope), Drive REST API v3 client creation,
 * folder listing/creation, and live upload status updates.
 */
object DriveManager {

    private const val FOLDER_MIME_TYPE = "application/vnd.google-apps.folder"
    private const val APPLICATION_NAME = "DayLog Video Journal"
    private const val GOOGLE_ACCOUNT_TYPE = "com.google"

    data class DriveFolder(
        val id: String,
        val name: String
    )

    private val _syncStatus = MutableStateFlow<String?>(null)
    val syncStatus: StateFlow<String?> = _syncStatus.asStateFlow()

    fun updateStatus(context: Context, message: String) {
        _syncStatus.value = message
        DayTrackerPrefs(context).setLastSyncStatus(message)
    }

    fun getDriveScope(): Scope = Scope(DriveScopes.DRIVE_FILE)

    fun getSignInClient(context: Context): GoogleSignInClient {
        val gso = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestEmail()
            .requestScopes(getDriveScope())
            .build()
        return GoogleSignIn.getClient(context.applicationContext, gso)
    }

    fun getSignInIntent(context: Context): Intent = getSignInClient(context).signInIntent

    /**
     * Returns the signed-in Google account only if the `DRIVE_FILE` scope is granted.
     */
    fun getSignedInAccountWithDriveScope(context: Context): GoogleSignInAccount? {
        val account = GoogleSignIn.getLastSignedInAccount(context.applicationContext) ?: return null
        return if (GoogleSignIn.hasPermissions(account, getDriveScope())) {
            account
        } else {
            null
        }
    }

    fun hasDrivePermission(account: GoogleSignInAccount?): Boolean {
        return account != null && GoogleSignIn.hasPermissions(account, getDriveScope())
    }

    fun buildDriveService(context: Context, account: GoogleSignInAccount): Drive {
        val resolvedAccount: Account = account.account
            ?: Account(
                account.email ?: throw IllegalStateException("Google account email is unavailable"),
                GOOGLE_ACCOUNT_TYPE
            )

        val credential = GoogleAccountCredential.usingOAuth2(
            context.applicationContext,
            listOf(DriveScopes.DRIVE_FILE)
        ).apply {
            selectedAccount = resolvedAccount
        }

        return Drive.Builder(
            NetHttpTransport(),
            GsonFactory.getDefaultInstance(),
            credential
        )
            .setApplicationName(APPLICATION_NAME)
            .build()
    }

    /**
     * Lists non-trashed folders visible to the app on Google Drive.
     */
    suspend fun listFolders(drive: Drive): List<DriveFolder> = withContext(Dispatchers.IO) {
        val result = mutableListOf<DriveFolder>()
        var pageToken: String? = null
        do {
            val response = drive.files().list()
                .setQ("mimeType = '$FOLDER_MIME_TYPE' and trashed = false")
                .setSpaces("drive")
                .setFields("nextPageToken, files(id, name)")
                .setOrderBy("name")
                .setPageSize(100)
                .setPageToken(pageToken)
                .execute()

            response.files?.forEach { file ->
                if (!file.id.isNullOrBlank() && !file.name.isNullOrBlank()) {
                    result.add(DriveFolder(id = file.id, name = file.name))
                }
            }
            pageToken = response.nextPageToken
        } while (!pageToken.isNullOrBlank())

        result
    }

    /**
     * Creates a new folder in Google Drive root and returns its id and name.
     */
    suspend fun createFolder(drive: Drive, folderName: String): DriveFolder =
        withContext(Dispatchers.IO) {
            val cleanName = folderName.trim().ifEmpty { DayTrackerPrefs.DEFAULT_DRIVE_FOLDER_NAME }
            val metadata = DriveFile().apply {
                name = cleanName
                mimeType = FOLDER_MIME_TYPE
            }
            val created = drive.files().create(metadata)
                .setFields("id, name")
                .execute()

            val id = created.id
                ?: throw IllegalStateException("Google Drive did not return a folder ID.")
            DriveFolder(id = id, name = created.name ?: cleanName)
        }

    /**
     * Returns the saved Drive folder ID if present, otherwise finds or creates
     * the default `"VideoJournal"` folder in Drive root and saves it persistently.
     */
    suspend fun resolveOrCreateTargetFolder(
        context: Context,
        drive: Drive,
        prefs: DayTrackerPrefs
    ): DriveFolder = withContext(Dispatchers.IO) {
        val savedId = prefs.getDriveFolderId()
        val savedName = prefs.getDriveFolderName()
        if (!savedId.isNullOrBlank()) {
            return@withContext DriveFolder(
                id = savedId,
                name = savedName ?: DayTrackerPrefs.DEFAULT_DRIVE_FOLDER_NAME
            )
        }

        val defaultName = DayTrackerPrefs.DEFAULT_DRIVE_FOLDER_NAME
        val escapedName = defaultName.replace("'", "\\'")
        val existing = drive.files().list()
            .setQ(
                "mimeType = '$FOLDER_MIME_TYPE' and name = '$escapedName' and 'root' in parents and trashed = false"
            )
            .setSpaces("drive")
            .setFields("files(id, name)")
            .setPageSize(1)
            .execute()
            .files
            ?.firstOrNull()

        val target = if (existing != null && !existing.id.isNullOrBlank()) {
            DriveFolder(id = existing.id, name = existing.name ?: defaultName)
        } else {
            createFolder(drive, defaultName)
        }

        prefs.setDriveFolder(target.id, target.name)
        target
    }
}
