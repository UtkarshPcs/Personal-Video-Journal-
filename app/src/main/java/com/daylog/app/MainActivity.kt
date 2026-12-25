package com.daylog.app

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.daylog.app.databinding.ActivityMainBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity(), CameraManager.Listener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var dayPrefs: DayTrackerPrefs
    private lateinit var cameraManager: CameraManager

    private var pulseAnimator: ObjectAnimator? = null
    private var requestedPermissionsOnce = false
    private var cameraStarted = false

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
        } else {
            showPermissionOverlay(visible = true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        dayPrefs = DayTrackerPrefs(this)
        cameraManager = CameraManager(
            context = this,
            lifecycleOwner = this,
            previewView = binding.previewView,
            listener = this
        )

        applyWindowInsets()
        setupClickListeners()
        refreshDayAndCacheUi()

        if (hasAllPermissions()) {
            showPermissionOverlay(visible = false)
            ensureCameraStarted()
        } else {
            showPermissionOverlay(visible = true)
            requestRequiredPermissions()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshDayAndCacheUi()
        if (hasAllPermissions() && binding.permissionOverlay.visibility == View.VISIBLE) {
            showPermissionOverlay(visible = false)
            ensureCameraStarted()
        }
    }

    override fun onDestroy() {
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
            cameraManager.switchCamera()
        }

        binding.editDayButton.setOnClickListener {
            if (!cameraManager.isBusy) {
                showEditDayDialog()
            }
        }

        binding.clearCacheButton.setOnClickListener {
            if (!cameraManager.isBusy) {
                handleClearCacheTapped()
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
            val horizontal = resources.displayMetrics.density.let { (24 * it).toInt() }
            val top = resources.displayMetrics.density.let { (12 * it).toInt() }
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

    private fun handleClearCacheTapped() {
        val stats = DayTrackerPrefs.getCacheStats(this)
        if (stats.fileCount == 0 && stats.sizeBytes == 0L) {
            Toast.makeText(this, R.string.cache_already_empty, Toast.LENGTH_SHORT).show()
            return
        }

        MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_DayLog_Dialog)
            .setTitle(R.string.clear_cache_title)
            .setMessage(getString(R.string.clear_cache_message, stats.sizeMb, stats.fileCount))
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.clear) { _, _ ->
                DeleteCachedVideoWorker.cancelAllPending(this)
                val freedBytes = DayTrackerPrefs.clearCache(this)
                val freedMb = freedBytes / (1024.0 * 1024.0)
                refreshDayAndCacheUi()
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
        binding.finalizingText.visibility = View.VISIBLE
        stopPulseAnimation()
    }

    override fun onRecordingSaved(videoFile: File, dayNumber: Int) {
        resetRecordingUi()

        // Advance day counter strictly after finalization succeeds.
        dayPrefs.incrementDay()
        refreshDayAndCacheUi()

        // Schedule delayed background deletion after Drive upload window.
        DeleteCachedVideoWorker.schedule(this, videoFile)

        Toast.makeText(
            this,
            getString(R.string.recording_saved_toast, videoFile.name),
            Toast.LENGTH_SHORT
        ).show()

        // Immediately trigger Google Drive upload share intent.
        val launched = DriveShareHelper.shareVideoToDrive(this, videoFile, dayNumber)
        if (!launched) {
            Toast.makeText(this, R.string.drive_share_failed, Toast.LENGTH_LONG).show()
        }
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

    override fun onLensChanged(isFrontCamera: Boolean) {
        binding.previewView.scaleX = 1f
    }

    private fun resetRecordingUi() {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        stopPulseAnimation()
        binding.recordingStatusContainer.visibility = View.GONE
        binding.finalizingText.visibility = View.GONE
        binding.recordButton.isEnabled = true
        binding.recordButton.alpha = 1f
        morphRecordButton(isRecording = false)
        setControlsEnabledForIdle(enabled = true)
    }

    private fun setControlsEnabledForIdle(enabled: Boolean) {
        val alpha = if (enabled) 1f else 0.4f
        binding.switchCameraButton.isEnabled = enabled
        binding.switchCameraButton.alpha = alpha
        binding.editDayButton.isEnabled = enabled
        binding.editDayButton.alpha = alpha
        binding.clearCacheButton.isEnabled = enabled
        binding.clearCacheButton.alpha = alpha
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
