package com.daylog.app

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.daylog.app.databinding.ActivityMainBinding
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.common.api.ApiException
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.api.client.googleapis.extensions.android.gms.auth.UserRecoverableAuthIOException
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity(), CameraManager.Listener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var dayPrefs: DayTrackerPrefs
    private lateinit var cameraManager: CameraManager
    private lateinit var scaleGestureDetector: ScaleGestureDetector
    private lateinit var tapGestureDetector: GestureDetector

    private val uiHandler = Handler(Looper.getMainLooper())
    private var pulseAnimator: ObjectAnimator? = null
    private var requestedPermissionsOnce = false
    private var cameraStarted = false
    private var isFilterStripVisible = false
    private var hasAutoPromptedSignIn = false
    private var pendingOpenFolderPickerAfterSignIn = false
    private var defaultScreenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE

    private val hideZoomBadgeRunnable = Runnable {
        binding.zoomBadgeText.animate()
            .alpha(0f)
            .setDuration(250L)
            .withEndAction { binding.zoomBadgeText.visibility = View.GONE }
            .start()
    }

    private val filterChipViews = mutableMapOf<VideoFilter, LinearLayout>()

    private val requiredPermissions = arrayOf(
        Manifest.permission.CAMERA,
        Manifest.permission.RECORD_AUDIO
    )

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val allGranted = results.values.all { it }
        if (allGranted || hasAllPermissions()) {
            showPermissionOverlay(visible = false)
            ensureCameraStarted()
            maybeAutoPromptGoogleSignIn()
        } else {
            showPermissionOverlay(visible = true)
        }
    }

    private val googleSignInLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val task = GoogleSignIn.getSignedInAccountFromIntent(result.data)
        try {
            val account = task.getResult(ApiException::class.java)
            if (DriveManager.hasDrivePermission(account)) {
                refreshDriveUi()
                val queued = DriveUploadWorker.retryAllPending(this)
                if (queued > 0) {
                    Toast.makeText(
                        this,
                        getString(R.string.retries_queued, queued),
                        Toast.LENGTH_SHORT
                    ).show()
                }
                if (pendingOpenFolderPickerAfterSignIn) {
                    pendingOpenFolderPickerAfterSignIn = false
                    openDriveFolderPicker()
                }
            } else {
                pendingOpenFolderPickerAfterSignIn = false
                DriveManager.updateStatus(this, "Drive permission needed")
                refreshDriveUi()
            }
        } catch (e: ApiException) {
            pendingOpenFolderPickerAfterSignIn = false
            if (e.statusCode == 12501) { // SIGN_IN_CANCELLED
                Toast.makeText(this, R.string.drive_sign_in_cancelled, Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(
                    this,
                    getString(R.string.drive_sign_in_failed, e.statusCode),
                    Toast.LENGTH_LONG
                ).show()
            }
            refreshDriveUi()
        }
    }

    private val recoverAuthLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (DriveManager.getSignedInAccountWithDriveScope(this) != null) {
            openDriveFolderPicker()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        defaultScreenBrightness = window.attributes.screenBrightness
        dayPrefs = DayTrackerPrefs(this)
        cameraManager = CameraManager(
            context = this,
            lifecycleOwner = this,
            previewView = binding.previewView,
            dayPrefs = dayPrefs,
            listener = this
        )

        applyWindowInsets()
        setupFilterStrip()
        setupCameraGestures()
        setupClickListeners()
        observeDriveUploads()
        refreshDayAndCacheUi()
        refreshDriveUi()
        refreshMicUi()
        refreshFilterIndicator()

        if (hasAllPermissions()) {
            showPermissionOverlay(visible = false)
            ensureCameraStarted()
            maybeAutoPromptGoogleSignIn()
        } else {
            showPermissionOverlay(visible = true)
            requestRequiredPermissions()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshDayAndCacheUi()
        refreshDriveUi()
        if (hasAllPermissions() && binding.permissionOverlay.visibility == View.VISIBLE) {
            showPermissionOverlay(visible = false)
            ensureCameraStarted()
        }
    }

    override fun onPause() {
        cameraManager.disableAllFlash()
        super.onPause()
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(hideZoomBadgeRunnable)
        stopPulseAnimation()
        cameraManager.release()
        super.onDestroy()
    }

    private fun applyWindowInsets() {
        val initialLeft = binding.controlsOverlay.paddingLeft
        val initialTop = binding.controlsOverlay.paddingTop
        val initialRight = binding.controlsOverlay.paddingRight
        val initialBottom = binding.controlsOverlay.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(binding.controlsOverlay) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.updatePadding(
                left = initialLeft + bars.left,
                top = initialTop + bars.top,
                right = initialRight + bars.right,
                bottom = initialBottom + bars.bottom
            )
            insets
        }
    }

    private fun observeDriveUploads() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                DriveManager.syncStatus.collect { status ->
                    if (!status.isNullOrBlank()) {
                        refreshDriveUi(overrideStatus = status)
                    }
                }
            }
        }

        WorkManager.getInstance(this)
            .getWorkInfosByTagLiveData(DriveUploadWorker.TAG_UPLOAD)
            .observe(this) { infos ->
                val runningCount = infos.count { it.state == WorkInfo.State.RUNNING }
                val enqueuedCount = infos.count { it.state == WorkInfo.State.ENQUEUED }
                val pendingFiles = DayTrackerPrefs.getPendingVideoFiles(this).size

                refreshDayAndCacheUi()
                if (runningCount == 0 && enqueuedCount == 0 && pendingFiles == 0) {
                    refreshDriveUi(overrideStatus = getString(R.string.drive_status_all_synced))
                } else if (runningCount == 0 && enqueuedCount > 0) {
                    refreshDriveUi(
                        overrideStatus = getString(R.string.drive_status_pending, pendingFiles)
                    )
                } else {
                    refreshDriveUi()
                }
            }
    }

    private fun maybeAutoPromptGoogleSignIn() {
        if (hasAutoPromptedSignIn) return
        val account = DriveManager.getSignedInAccountWithDriveScope(this)
        if (account == null) {
            hasAutoPromptedSignIn = true
            launchGoogleSignIn()
        } else {
            val pending = DayTrackerPrefs.getPendingVideoFiles(this)
            if (pending.isNotEmpty()) {
                DriveUploadWorker.retryAllPending(this)
            }
        }
    }

    private fun launchGoogleSignIn() {
        hasAutoPromptedSignIn = true
        googleSignInLauncher.launch(DriveManager.getSignInIntent(this))
    }

    private fun refreshDriveUi(overrideStatus: String? = null) {
        val account = DriveManager.getSignedInAccountWithDriveScope(this)
        val pendingCount = DayTrackerPrefs.getPendingVideoFiles(this).size

        if (account == null) {
            binding.driveAccountText.text = getString(R.string.drive_not_signed_in)
            binding.driveSyncStatusText.text = if (pendingCount > 0) {
                getString(R.string.drive_status_pending, pendingCount)
            } else {
                getString(R.string.drive_status_idle)
            }
        } else {
            binding.driveAccountText.text = account.email ?: account.displayName ?: "Signed in"
            val liveStatus = overrideStatus
                ?: DriveManager.syncStatus.value
                ?: dayPrefs.getLastSyncStatus()
                ?: if (pendingCount > 0) {
                    getString(R.string.drive_status_pending, pendingCount)
                } else {
                    getString(R.string.drive_status_all_synced)
                }
            binding.driveSyncStatusText.text = liveStatus
        }

        binding.driveFolderText.text =
            dayPrefs.getDriveFolderName() ?: getString(R.string.drive_select_folder)
    }

    private fun handleDriveStatusTapped() {
        val account = DriveManager.getSignedInAccountWithDriveScope(this)
        if (account == null) {
            launchGoogleSignIn()
            return
        }

        val options = arrayOf(
            getString(R.string.drive_retry_uploads),
            getString(R.string.drive_select_folder),
            getString(R.string.drive_switch_account)
        )
        MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_DayLog_Dialog)
            .setTitle(account.email ?: getString(R.string.drive_account_dialog_title))
            .setItems(options) { _, which ->
                when (which) {
                    0 -> triggerRetryPendingUploads()
                    1 -> openDriveFolderPicker()
                    2 -> {
                        DriveManager.getSignInClient(this).signOut().addOnCompleteListener {
                            refreshDriveUi()
                            launchGoogleSignIn()
                        }
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun triggerRetryPendingUploads() {
        if (DriveManager.getSignedInAccountWithDriveScope(this) == null) {
            launchGoogleSignIn()
            return
        }
        val queued = DriveUploadWorker.retryAllPending(this)
        if (queued == 0) {
            Toast.makeText(this, R.string.cache_already_empty, Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, getString(R.string.retries_queued, queued), Toast.LENGTH_SHORT)
                .show()
        }
        refreshDriveUi()
    }

    private fun openDriveFolderPicker() {
        val account = DriveManager.getSignedInAccountWithDriveScope(this)
        if (account == null) {
            pendingOpenFolderPickerAfterSignIn = true
            launchGoogleSignIn()
            return
        }

        val loadingDialog = MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_DayLog_Dialog)
            .setTitle(R.string.drive_folder_dialog_title)
            .setMessage(R.string.drive_folder_loading)
            .setCancelable(false)
            .create()
        loadingDialog.show()

        lifecycleScope.launch {
            try {
                val drive = DriveManager.buildDriveService(this@MainActivity, account)
                val folders = DriveManager.listFolders(drive)
                loadingDialog.dismiss()
                showFolderSelectionDialog(folders)
            } catch (authEx: UserRecoverableAuthIOException) {
                loadingDialog.dismiss()
                recoverAuthLauncher.launch(authEx.intent)
            } catch (e: Exception) {
                loadingDialog.dismiss()
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.drive_folder_error, e.localizedMessage ?: "Unknown error"),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun showFolderSelectionDialog(folders: List<DriveManager.DriveFolder>) {
        val currentFolderId = dayPrefs.getDriveFolderId()
        val builder = MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_DayLog_Dialog)
            .setTitle(R.string.drive_folder_dialog_title)
            .setNeutralButton(R.string.drive_folder_new) { _, _ ->
                showCreateFolderDialog()
            }
            .setNegativeButton(R.string.cancel, null)

        if (folders.isEmpty()) {
            builder.setMessage(R.string.drive_folder_empty)
        } else {
            val names = folders.map { it.name }.toTypedArray()
            val checkedIndex = folders.indexOfFirst { it.id == currentFolderId }
            builder.setSingleChoiceItems(names, checkedIndex) { dialog, which ->
                val chosen = folders[which]
                dayPrefs.setDriveFolder(chosen.id, chosen.name)
                refreshDriveUi()
                Toast.makeText(
                    this,
                    getString(R.string.drive_folder_selected, chosen.name),
                    Toast.LENGTH_SHORT
                ).show()
                dialog.dismiss()
            }
        }
        builder.show()
    }

    private fun showCreateFolderDialog() {
        val account = DriveManager.getSignedInAccountWithDriveScope(this) ?: run {
            pendingOpenFolderPickerAfterSignIn = true
            launchGoogleSignIn()
            return
        }

        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            hint = getString(R.string.drive_folder_create_hint)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.white))
            setHintTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
        }

        val container = FrameLayout(this).apply {
            val horizontal = (resources.displayMetrics.density * 24).toInt()
            val top = (resources.displayMetrics.density * 12).toInt()
            setPadding(horizontal, top, horizontal, 0)
            addView(
                input,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }

        MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_DayLog_Dialog)
            .setTitle(R.string.drive_folder_create_title)
            .setView(container)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.save) { _, _ ->
                val desiredName = input.text?.toString()?.trim().orEmpty()
                    .ifEmpty { getString(R.string.drive_folder_create_hint) }
                lifecycleScope.launch {
                    try {
                        val drive = DriveManager.buildDriveService(this@MainActivity, account)
                        val created = DriveManager.createFolder(drive, desiredName)
                        dayPrefs.setDriveFolder(created.id, created.name)
                        refreshDriveUi()
                        Toast.makeText(
                            this@MainActivity,
                            getString(R.string.drive_folder_created, created.name),
                            Toast.LENGTH_SHORT
                        ).show()
                    } catch (authEx: UserRecoverableAuthIOException) {
                        recoverAuthLauncher.launch(authEx.intent)
                    } catch (e: Exception) {
                        Toast.makeText(
                            this@MainActivity,
                            getString(
                                R.string.drive_folder_error,
                                e.localizedMessage ?: "Unknown error"
                            ),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            .show()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupCameraGestures() {
        scaleGestureDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    cameraManager.setZoomByScaleFactor(detector.scaleFactor)
                    return true
                }
            }
        )

        tapGestureDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    cameraManager.focusAt(e.x, e.y)
                    showFocusRing(e.x, e.y)
                    return true
                }
            }
        )

        binding.previewView.setOnTouchListener { _, event ->
            scaleGestureDetector.onTouchEvent(event)
            if (!scaleGestureDetector.isInProgress) {
                tapGestureDetector.onTouchEvent(event)
            }
            true
        }
    }

    private fun setupFilterStrip() {
        val container = binding.filterStripContainer
        container.removeAllViews()
        filterChipViews.clear()

        val density = resources.displayMetrics.density
        val activeFilter = dayPrefs.getActiveFilter()

        VideoFilter.entries.forEach { filter ->
            val chip = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = true
                isFocusable = true
                val horizPad = (12 * density).toInt()
                val vertPad = (8 * density).toInt()
                setPadding(horizPad, vertPad, horizPad, vertPad)

                val params = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    (36 * density).toInt()
                ).apply {
                    marginEnd = (8 * density).toInt()
                }
                layoutParams = params

                val swatchSize = (10 * density).toInt()
                val swatchView = View(this@MainActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(swatchSize, swatchSize).apply {
                        marginEnd = (6 * density).toInt()
                    }
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.parseColor(filter.swatchColorHex))
                    }
                }

                val labelView = TextView(this@MainActivity).apply {
                    text = filter.displayName
                    textSize = 12f
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.white))
                }

                addView(swatchView)
                addView(labelView)

                setOnClickListener {
                    if (!cameraManager.filtersAvailable) {
                        Toast.makeText(
                            this@MainActivity,
                            R.string.filters_unavailable_toast,
                            Toast.LENGTH_SHORT
                        ).show()
                        return@setOnClickListener
                    }
                    cameraManager.setFilter(filter)
                    updateFilterChipSelection(filter)
                    refreshFilterIndicator()
                }
            }
            filterChipViews[filter] = chip
            container.addView(chip)
        }

        updateFilterChipSelection(activeFilter)
    }

    private fun updateFilterChipSelection(selected: VideoFilter) {
        filterChipViews.forEach { (filter, chip) ->
            val isSelected = filter == selected
            chip.setBackgroundResource(
                if (isSelected) R.drawable.bg_filter_chip_selected else R.drawable.bg_filter_chip
            )
            chip.alpha = if (isSelected) 1f else 0.85f
        }
    }

    private fun refreshFilterIndicator() {
        val activeFilter = dayPrefs.getActiveFilter()
        binding.activeFilterDot.visibility =
            if (activeFilter != VideoFilter.ORIGINAL && cameraManager.filtersAvailable) {
                View.VISIBLE
            } else {
                View.GONE
            }
    }

    private fun setupClickListeners() {
        binding.recordButton.setOnClickListener {
            if (cameraManager.isRecording) {
                cameraManager.stopRecording()
            } else if (!cameraManager.isBusy) {
                if (hasAllPermissions()) {
                    cameraManager.startRecording(dayPrefs.getCurrentDay())
                } else {
                    requestRequiredPermissions()
                }
            }
        }

        binding.switchCameraButton.setOnClickListener {
            binding.switchCameraButton.animate()
                .rotationBy(180f)
                .setDuration(260L)
                .start()
            cameraManager.switchCamera()
        }

        binding.torchButton.setOnClickListener {
            cameraManager.toggleTorch()
        }

        binding.micButton.setOnClickListener {
            val enabled = cameraManager.toggleAudio()
            refreshMicUi()
            Toast.makeText(
                this,
                if (enabled) R.string.mic_unmuted_toast else R.string.mic_muted_toast,
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.qualityBadge.setOnClickListener {
            if (!cameraManager.isBusy) {
                showQualityPickerDialog()
            }
        }

        binding.filtersButton.setOnClickListener {
            if (!cameraManager.filtersAvailable) {
                Toast.makeText(this, R.string.filters_unavailable_toast, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            isFilterStripVisible = !isFilterStripVisible
            binding.filterStripScroll.visibility =
                if (isFilterStripVisible) View.VISIBLE else View.GONE
            binding.filtersButton.setBackgroundResource(
                if (isFilterStripVisible) R.drawable.bg_filter_chip_selected
                else R.drawable.bg_circle_button
            )
        }

        binding.driveStatusButton.setOnClickListener {
            if (!cameraManager.isBusy) {
                handleDriveStatusTapped()
            }
        }

        binding.driveFolderButton.setOnClickListener {
            if (!cameraManager.isBusy) {
                openDriveFolderPicker()
            }
        }

        binding.editDayButton.setOnClickListener {
            if (!cameraManager.isBusy) {
                showEditDayDialog()
            }
        }

        binding.clearCacheButton.setOnClickListener {
            if (!cameraManager.isBusy) {
                handleCacheButtonTapped()
            }
        }

        binding.grantPermissionButton.setOnClickListener {
            if (shouldOpenAppSettings()) {
                val intent = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null)
                )
                startActivity(intent)
            } else {
                requestRequiredPermissions()
            }
        }
    }

    private fun refreshMicUi() {
        val enabled = cameraManager.isAudioEnabled
        binding.micButton.setImageResource(
            if (enabled) R.drawable.ic_mic_on else R.drawable.ic_mic_off
        )
    }

    private fun showQualityPickerDialog() {
        val supported = cameraManager.supportedQualities
        if (supported.isEmpty()) return

        val topOption = supported.first()
        val labels = mutableListOf(getString(R.string.quality_max_label, topOption.shortLabel))
        val keys = mutableListOf(DayTrackerPrefs.QUALITY_MAX)

        supported.forEach { option ->
            labels.add(option.detailLabel)
            keys.add(option.key)
        }

        val currentKey = dayPrefs.getPreferredQualityKey(cameraManager.isFrontCamera)
        val checkedIndex = keys.indexOf(currentKey).coerceAtLeast(0)

        val titleRes = if (cameraManager.isFrontCamera) {
            R.string.quality_dialog_title_front
        } else {
            R.string.quality_dialog_title_back
        }

        MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_DayLog_Dialog)
            .setTitle(titleRes)
            .setSingleChoiceItems(labels.toTypedArray(), checkedIndex) { dialog, which ->
                cameraManager.selectQuality(keys[which])
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showFocusRing(x: Float, y: Float) {
        val ring = binding.focusRing
        ring.animate().cancel()
        val halfSize = ring.layoutParams.width / 2f
        ring.x = x - halfSize
        ring.y = y - halfSize
        ring.scaleX = 1.25f
        ring.scaleY = 1.25f
        ring.alpha = 1f
        ring.visibility = View.VISIBLE

        ring.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(180L)
            .withEndAction {
                ring.animate()
                    .alpha(0f)
                    .setStartDelay(550L)
                    .setDuration(300L)
                    .withEndAction { ring.visibility = View.GONE }
                    .start()
            }
            .start()
    }

    private fun hasAllPermissions(): Boolean {
        return requiredPermissions.all { permission ->
            ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun shouldOpenAppSettings(): Boolean {
        if (!requestedPermissionsOnce) return false
        return requiredPermissions.any { permission ->
            ContextCompat.checkSelfPermission(this, permission) != PackageManager.PERMISSION_GRANTED &&
                !shouldShowRequestPermissionRationale(permission)
        }
    }

    private fun requestRequiredPermissions() {
        requestedPermissionsOnce = true
        permissionLauncher.launch(requiredPermissions)
    }

    private fun ensureCameraStarted() {
        if (!cameraStarted) {
            cameraStarted = true
            cameraManager.startCamera()
        }
    }

    private fun showPermissionOverlay(visible: Boolean) {
        binding.permissionOverlay.visibility = if (visible) View.VISIBLE else View.GONE
        binding.grantPermissionButton.setText(
            if (shouldOpenAppSettings()) R.string.permission_settings else R.string.permission_grant
        )
    }

    private fun refreshDayAndCacheUi() {
        val currentDay = dayPrefs.getCurrentDay()
        binding.dayCounterText.text = getString(R.string.day_label, currentDay)

        val stats = DayTrackerPrefs.getCacheStats(this)
        binding.cacheSizeText.text = getString(R.string.clear_cache_label, stats.sizeMb)
    }

    private fun showEditDayDialog() {
        val currentDay = dayPrefs.getCurrentDay()
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(currentDay.toString())
            setSelection(text.length)
            hint = getString(R.string.edit_day_hint)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.white))
            setHintTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
        }

        val container = FrameLayout(this).apply {
            val horizontal = (resources.displayMetrics.density * 24).toInt()
            val top = (resources.displayMetrics.density * 12).toInt()
            setPadding(horizontal, top, horizontal, 0)
            addView(
                input,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }

        MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_DayLog_Dialog)
            .setTitle(R.string.edit_day_title)
            .setView(container)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.save) { _, _ ->
                val parsed = input.text?.toString()?.trim()?.toIntOrNull()
                if (parsed == null || parsed < 1) {
                    Toast.makeText(this, R.string.edit_day_invalid, Toast.LENGTH_SHORT).show()
                } else {
                    dayPrefs.setCurrentDay(parsed)
                    refreshDayAndCacheUi()
                }
            }
            .show()
    }

    private fun handleCacheButtonTapped() {
        val stats = DayTrackerPrefs.getCacheStats(this)
        if (stats.fileCount == 0 && stats.sizeBytes == 0L) {
            Toast.makeText(this, R.string.cache_already_empty, Toast.LENGTH_SHORT).show()
            return
        }

        MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_DayLog_Dialog)
            .setTitle(R.string.cache_dialog_title)
            .setMessage(getString(R.string.cache_dialog_message, stats.sizeMb, stats.fileCount))
            .setPositiveButton(R.string.drive_retry_uploads) { _, _ ->
                triggerRetryPendingUploads()
            }
            .setNeutralButton(R.string.clear) { _, _ ->
                confirmForceClearCache(stats)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmForceClearCache(stats: DayTrackerPrefs.CacheStats) {
        MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_DayLog_Dialog)
            .setTitle(R.string.clear_cache_warning_title)
            .setMessage(
                getString(R.string.clear_cache_warning_message, stats.fileCount, stats.sizeMb)
            )
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete_anyway) { _, _ ->
                DriveUploadWorker.cancelAllPending(this)
                val freedBytes = DayTrackerPrefs.clearCache(this)
                val freedMb = freedBytes / (1024.0 * 1024.0)
                DriveManager.updateStatus(this, getString(R.string.drive_status_idle))
                refreshDayAndCacheUi()
                refreshDriveUi()
                Toast.makeText(
                    this,
                    getString(R.string.cache_cleared, freedMb),
                    Toast.LENGTH_SHORT
                ).show()
            }
            .show()
    }

    // --- CameraManager.Listener ---

    override fun onRecordingStarted() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setControlsEnabledForIdle(enabled = false)
        binding.switchCameraButton.isEnabled = true
        binding.switchCameraButton.alpha = 1f
        binding.flipCameraLabel.visibility = View.VISIBLE
        binding.finalizingText.visibility = View.GONE
        binding.recordingTimerText.text = getString(R.string.initial_timer)
        binding.recordingStatusContainer.visibility = View.VISIBLE
        morphRecordButton(isRecording = true)
        startPulseAnimation()
    }

    override fun onRecordingDurationUpdated(elapsedSeconds: Long) {
        val hours = elapsedSeconds / 3600
        val minutes = (elapsedSeconds % 3600) / 60
        val seconds = elapsedSeconds % 60
        binding.recordingTimerText.text = if (hours > 0) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    override fun onRecordingFinalizing() {
        binding.recordButton.isEnabled = false
        binding.recordButton.alpha = 0.6f
        binding.switchCameraButton.isEnabled = false
        binding.switchCameraButton.alpha = 0.4f
        binding.flipCameraLabel.visibility = View.GONE
        binding.finalizingText.visibility = View.VISIBLE
        stopPulseAnimation()
    }

    override fun onRecordingSaved(videoFile: File, dayNumber: Int) {
        resetRecordingUi()

        // Advance day counter strictly after finalization succeeds.
        dayPrefs.incrementDay()
        refreshDayAndCacheUi()

        // Automatically enqueue background Google Drive upload with zero extra tap.
        DriveUploadWorker.enqueueUpload(this, videoFile)

        val signedIn = DriveManager.getSignedInAccountWithDriveScope(this) != null
        if (signedIn) {
            DriveManager.updateStatus(this, "Uploading ${videoFile.name}…")
            Toast.makeText(
                this,
                getString(R.string.recording_saved_toast, videoFile.name),
                Toast.LENGTH_SHORT
            ).show()
        } else {
            DriveManager.updateStatus(this, "Sign in required")
            Toast.makeText(
                this,
                getString(R.string.recording_saved_sign_in_toast, videoFile.name),
                Toast.LENGTH_LONG
            ).show()
        }
        refreshDriveUi()
    }

    override fun onRecordingError(message: String) {
        resetRecordingUi()
        refreshDayAndCacheUi()
        Toast.makeText(
            this,
            getString(R.string.recording_error_toast, message),
            Toast.LENGTH_LONG
        ).show()
    }

    override fun onCameraError(message: String) {
        cameraStarted = false
        Toast.makeText(
            this,
            getString(R.string.camera_error_toast, message),
            Toast.LENGTH_LONG
        ).show()
    }

    override fun onLensChanged(
        isFrontCamera: Boolean,
        activeQuality: CameraManager.QualityOption,
        supported: List<CameraManager.QualityOption>
    ) {
        binding.qualityBadge.text = activeQuality.shortLabel
        binding.zoomBadgeText.visibility = View.GONE
    }

    override fun onCameraFlipStateChanged(isFlipping: Boolean) {
        binding.switchCameraButton.isEnabled = !isFlipping
        binding.switchCameraButton.alpha = if (isFlipping) 0.5f else 1f
        binding.recordButton.isEnabled = !isFlipping
    }

    override fun onTorchStateChanged(isEnabled: Boolean, isScreenFlash: Boolean) {
        binding.torchButton.setImageResource(
            if (isEnabled) R.drawable.ic_flash_on else R.drawable.ic_flash_off
        )
        binding.torchButton.setBackgroundResource(
            if (isEnabled) R.drawable.bg_circle_button_active else R.drawable.bg_circle_button
        )

        val showScreenFlash = isEnabled && isScreenFlash
        binding.screenFlashOverlay.visibility = if (showScreenFlash) View.VISIBLE else View.GONE

        val lp = window.attributes
        lp.screenBrightness = if (showScreenFlash) 1.0f else defaultScreenBrightness
        window.attributes = lp

        if (showScreenFlash) {
            Toast.makeText(this, R.string.screen_flash_on_toast, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onZoomChanged(zoomRatio: Float) {
        uiHandler.removeCallbacks(hideZoomBadgeRunnable)
        binding.zoomBadgeText.text = getString(R.string.zoom_format, zoomRatio)
        binding.zoomBadgeText.alpha = 1f
        binding.zoomBadgeText.visibility = View.VISIBLE
        uiHandler.postDelayed(hideZoomBadgeRunnable, 1400L)
    }

    override fun onFiltersAvailabilityChanged(available: Boolean) {
        binding.filtersButton.alpha = if (available) 1f else 0.4f
        if (!available && isFilterStripVisible) {
            isFilterStripVisible = false
            binding.filterStripScroll.visibility = View.GONE
            binding.filtersButton.setBackgroundResource(R.drawable.bg_circle_button)
        }
        refreshFilterIndicator()
    }

    private fun resetRecordingUi() {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        stopPulseAnimation()
        binding.recordingStatusContainer.visibility = View.GONE
        binding.flipCameraLabel.visibility = View.GONE
        binding.finalizingText.visibility = View.GONE
        binding.recordButton.isEnabled = true
        binding.recordButton.alpha = 1f
        binding.switchCameraButton.isEnabled = true
        binding.switchCameraButton.alpha = 1f
        morphRecordButton(isRecording = false)
        setControlsEnabledForIdle(enabled = true)
    }

    private fun setControlsEnabledForIdle(enabled: Boolean) {
        val alpha = if (enabled) 1f else 0.4f
        binding.qualityBadge.isEnabled = enabled
        binding.qualityBadge.alpha = alpha
        binding.micButton.isEnabled = enabled
        binding.micButton.alpha = alpha
        binding.editDayButton.isEnabled = enabled
        binding.editDayButton.alpha = alpha
        binding.clearCacheButton.isEnabled = enabled
        binding.clearCacheButton.alpha = alpha
        binding.driveStatusButton.isEnabled = enabled
        binding.driveStatusButton.alpha = alpha
        binding.driveFolderButton.isEnabled = enabled
        binding.driveFolderButton.alpha = alpha
    }

    private fun morphRecordButton(isRecording: Boolean) {
        val density = resources.displayMetrics.density
        val sizePx = ((if (isRecording) 30 else 60) * density).toInt()
        binding.recordButtonInner.layoutParams = FrameLayout.LayoutParams(
            sizePx,
            sizePx,
            Gravity.CENTER
        )
        binding.recordButtonInner.setBackgroundResource(
            if (isRecording) R.drawable.bg_record_inner_recording else R.drawable.bg_record_inner_idle
        )
    }

    private fun startPulseAnimation() {
        stopPulseAnimation()
        pulseAnimator = ObjectAnimator.ofFloat(binding.recordingDot, View.ALPHA, 1f, 0.25f).apply {
            duration = 650L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
    }

    private fun stopPulseAnimation() {
        pulseAnimator?.cancel()
        pulseAnimator = null
        binding.recordingDot.alpha = 1f
    }
}
