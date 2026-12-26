# DayLog

A minimal, ad-free Android video journal built with **Kotlin**, **CameraX**, **WorkManager**, and **Google Drive REST API v3** — designed for phones with tight internal storage.

## How It Works

1. **Smart Day Counter (`SharedPreferences`):** Tracks `current_day` starting at `Day 1`. It only advances to `Day X + 1` **after** a recording finishes finalizing successfully. Skip a day and the counter stays put. Tap the pencil icon next to **Day X** to adjust it manually.
2. **Max-Quality Private Recording (`CameraX`):** Defaults to each lens's highest supported resolution (**4K UHD / 1080p FHD / 720p HD / 480p SD**) on both front and rear cameras. Saves directly into `cacheDir/pending_uploads/Day_<X>.mp4`. Nothing is ever written to the public gallery or `MediaStore`.
3. **Essential Camera Controls & Mid-Recording Flip:** Hardware **flashlight/torch** (rear) + soft **screen flash** (front), **pinch-to-zoom**, **tap-to-focus & exposure**, **mic mute toggle**, and a **Flip Camera** button that stays active while recording (`asPersistentRecording()` + shared `ViewPort` into one unbroken `.mp4`).
4. **Automatic Video Color Grading (`OpenGL ES` + `CameraEffect`):** Tap the **filters** button to switch between **Original, Cinema, Warm, Cool, Vivid, Vintage, Moody, and B&W** in real time, baked directly into the saved `.mp4`.
5. **Direct Google Drive OAuth Upload & Folder Selection:**
   - Automatically triggers **Google Sign-In** (`https://www.googleapis.com/auth/drive.file` scope) on first launch.
   - Displays your signed-in email and live upload status (`Idle`, `Uploading Day_3.mp4…`, `All synced`, `Pending (N)`).
   - Tap **Select Drive Folder** to pick an existing folder or create a new folder directly in Google Drive (persisted in `SharedPreferences`; auto-creates `"VideoJournal"` in root if none is selected).
6. **Reliable Background Upload & Verified Auto-Deletion (`DriveUploadWorker`):**
   - Immediately enqueues a `WorkManager` `CoroutineWorker` (`NetworkType.CONNECTED`) the moment recording stops — zero extra tap needed.
   - Uploads in 1 MB resumable chunks via Google Drive REST API v3.
   - **Strict verification:** deletes the local file from `cacheDir/pending_uploads/` **only after** Drive returns a non-null file `id` **and** `uploadedFile.size == localFile.length()`. On any failure or offline state, the file stays safely cached and retries automatically.
   - Tap the **cache size pill** (top-right) to **Retry Pending Uploads** or manually clear cache (with an un-uploaded warning).

## Building Signed Release APKs via GitHub Actions

Push to `main` (or run **Actions → Build DayLog APK → Run workflow**). The workflow decodes `KEYSTORE_BASE64` into `app/release.jks`, runs `./gradlew assembleRelease --no-daemon`, uploads `app/build/outputs/apk/release/app-release.apk` as artifact **`DayLog-APK`**, and removes `app/release.jks` afterward.

### Required GitHub Secrets
- `KEYSTORE_BASE64`
- `KEYSTORE_PASSWORD`
- `KEY_ALIAS`
- `KEY_PASSWORD`

### Google Cloud OAuth Setup
- Enable **Google Drive API** in Google Cloud Console.
- Create an **Android** OAuth 2.0 Client ID matching:
  - Package name: `com.daylog.app`
  - SHA-1 fingerprint: your permanent release keystore SHA-1
- Configure OAuth consent screen with scope `https://www.googleapis.com/auth/drive.file` (and add your Google account as a test user if in Testing mode).
