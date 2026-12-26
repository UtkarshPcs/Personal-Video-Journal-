# DayLog

A minimal, ad-free, offline-first Android video journal built with **Kotlin**, **CameraX**, and **WorkManager** — designed for phones with tight internal storage.

## How It Works

1. **Smart Day Counter (`SharedPreferences`):** Tracks `current_day` starting at `Day 1`. It only advances to `Day X + 1` **after** a recording finishes finalizing successfully. Skip a day and the counter stays put. Tap the pencil icon next to **Day X** to adjust it manually.
2. **Max-Quality Private Recording (`CameraX`):** Defaults to each lens's highest supported resolution (**4K UHD / 1080p FHD / 720p HD / 480p SD**) on both front and rear cameras. Tap the resolution pill (bottom-left) to switch resolutions per lens anytime, saving directly into `cacheDir/recordings/Day_<X>.mp4`. Nothing is ever written to the public gallery or `MediaStore`.
3. **Essential Camera Controls & Mid-Recording Flip:** Hardware **flashlight/torch** on the rear lens (plus soft **screen flash** on the front lens), **pinch-to-zoom** with live zoom badge, **tap-to-focus & exposure**, **mic mute toggle**, and a **Flip Camera** button that stays active while recording (`asPersistentRecording()` + `pause()` → `unbindAll()` → rebind with shared `ViewPort` → `resume()` into one unbroken `.mp4` with continuous audio).
4. **Automatic Video Color Grading (`OpenGL ES` + `CameraEffect`):** Tap the **palette/filters** button to switch between **Original, Cinema, Warm, Cool, Vivid, Vintage, Moody, and B&W** in real time. Grades are rendered on the GPU and baked directly into the saved `.mp4` with zero extra storage or post-processing delay.
5. **1-Tap Google Drive Upload (`FileProvider` + `ACTION_SEND`):** As soon as you tap stop and `Day_<X>.mp4` finalizes, DayLog shares the file directly to the official Google Drive app (`com.google.android.apps.docs`) with the filename `Day_<X>.mp4`. If Drive isn't installed, it falls back to the system share sheet.
6. **Automatic + Manual Storage Cleanup (`WorkManager`):** Schedules `DeleteCachedVideoWorker` with a **2-hour initial delay** and `NetworkType.CONNECTED` constraint to remove `Day_<X>.mp4` safely in the background. You can also tap the **cache size pill** (top-right) to wipe `cacheDir/recordings/` manually at any time.

## Building & Downloading the APK via GitHub Actions

No Android Studio or local SDK is required.

1. **Push this repository to GitHub** (`main` branch):
   ```bash
   git add .
   git commit -m "Initial DayLog Android app"
   git push -u origin main
   ```
2. Open your repository on GitHub and click the **Actions** tab.
3. Wait for the **Build DayLog APK** workflow to finish (or trigger it manually via **Run workflow**).
4. Click into the completed workflow run, scroll to **Artifacts**, and download **`DayLog-APK`**.
5. Unzip the downloaded file on your phone and tap the `.apk` to install (allow *Install unknown apps* if prompted).

Without any secrets configured, GitHub Actions automatically builds and uploads **`DayLog-debug.apk`** so your first build works out of the box.

## Optional: Persistent Release Signing (Smooth In-Place Updates)

To install future updates over your existing app without uninstalling or losing your `Day X` counter, configure a persistent release keystore in GitHub Secrets.

1. **Generate a keystore once** on any computer with Java installed:
   ```bash
   keytool -genkeypair -v \
     -keystore daylog-release.jks \
     -keyalg RSA -keysize 2048 -validity 10000 \
     -alias daylog
   ```
2. **Base64-encode the keystore**:
   - macOS / Linux:
     ```bash
     base64 -w 0 daylog-release.jks   # Linux
     base64 -i daylog-release.jks | tr -d '\n'   # macOS
     ```
   - Windows (PowerShell):
     ```powershell
     [Convert]::ToBase64String([IO.File]::ReadAllBytes("daylog-release.jks"))
     ```
3. In GitHub, go to **Settings → Secrets and variables → Actions → New repository secret** and add all four secrets:
   - `KEYSTORE_BASE64`: the base64 string from step 2
   - `KEYSTORE_PASSWORD`: your keystore password
   - `KEY_ALIAS`: `daylog` (or the alias you chose)
   - `KEY_PASSWORD`: your key password

Once all four secrets are set, the workflow automatically switches to `./gradlew assembleRelease` and uploads a minified, signed **`DayLog-release.apk`**.

> Keep a safe offline backup of `daylog-release.jks` and its passwords — never commit `.jks` or `.keystore` files to Git (they are already ignored in `.gitignore`).

## Project Structure

- `app/src/main/java/com/daylog/app/MainActivity.kt` — Edge-to-edge UI, runtime permissions, day editor, cache cleaner, recording timer, and Drive share orchestration
- `app/src/main/java/com/daylog/app/CameraManager.kt` — CameraX preview, front/rear switching, and 720p cached `.mp4` recording
- `app/src/main/java/com/daylog/app/DayTrackerPrefs.kt` — `SharedPreferences` day counter and private `cacheDir/recordings/` utilities
- `app/src/main/java/com/daylog/app/DriveShareHelper.kt` — `FileProvider` URI creation and explicit Google Drive `ACTION_SEND` intent with chooser fallback
- `app/src/main/java/com/daylog/app/DeleteCachedVideoWorker.kt` — Delayed background cleanup worker (`2h` + `CONNECTED`)
- `app/src/main/res/xml/file_paths.xml` — Exposes `cacheDir/recordings/` safely to `FileProvider`
- `.github/workflows/build-apk.yml` — Cloud APK build & artifact upload workflow
