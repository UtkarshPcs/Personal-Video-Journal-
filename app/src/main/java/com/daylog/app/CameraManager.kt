package com.daylog.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Encapsulates CameraX preview, front/rear lens switching, and 720p HD audio+video recording
 * directly to the app's private cache directory.
 */
class CameraManager(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val previewView: PreviewView,
    private val listener: Listener
) {

    interface Listener {
        fun onRecordingStarted()
        fun onRecordingDurationUpdated(elapsedSeconds: Long)
        fun onRecordingFinalizing()
        fun onRecordingSaved(videoFile: File, dayNumber: Int)
        fun onRecordingError(message: String)
        fun onCameraError(message: String)
        fun onLensChanged(isFrontCamera: Boolean)
    }

    private var cameraProvider: ProcessCameraProvider? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null
    private var isFinalizing: Boolean = false
    private var currentSelector: CameraSelector = CameraSelector.DEFAULT_FRONT_CAMERA

    val isRecording: Boolean
        get() = activeRecording != null

    val isBusy: Boolean
        get() = activeRecording != null || isFinalizing

    fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(context)
        providerFuture.addListener(
            {
                try {
                    val provider = providerFuture.get()
                    cameraProvider = provider
                    currentSelector = resolveInitialSelector(provider, currentSelector)
                    bindUseCases(provider, currentSelector)
                    listener.onLensChanged(currentSelector == CameraSelector.DEFAULT_FRONT_CAMERA)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to initialize CameraX", e)
                    listener.onCameraError(e.localizedMessage ?: "Failed to start camera")
                }
            },
            ContextCompat.getMainExecutor(context)
        )
    }

    fun switchCamera() {
        if (isBusy) return
        val provider = cameraProvider ?: return
        val targetSelector = if (currentSelector == CameraSelector.DEFAULT_FRONT_CAMERA) {
            CameraSelector.DEFAULT_BACK_CAMERA
        } else {
            CameraSelector.DEFAULT_FRONT_CAMERA
        }

        if (!provider.hasCamera(targetSelector)) {
            Log.w(TAG, "Requested camera lens is not available on this device.")
            return
        }

        currentSelector = targetSelector
        try {
            bindUseCases(provider, currentSelector)
            listener.onLensChanged(currentSelector == CameraSelector.DEFAULT_FRONT_CAMERA)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to switch camera", e)
            listener.onCameraError(e.localizedMessage ?: "Failed to switch camera")
        }
    }

    @SuppressLint("MissingPermission")
    fun startRecording(dayNumber: Int) {
        if (isBusy) return
        val capture = videoCapture ?: run {
            listener.onCameraError("Camera is not ready yet")
            return
        }

        val outputFile = DayTrackerPrefs.getVideoFileForDay(context, dayNumber)
        if (outputFile.exists()) {
            outputFile.delete()
        }

        val fileOutputOptions = FileOutputOptions.Builder(outputFile).build()
        val hasAudioPermission = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        var pendingRecording = capture.output.prepareRecording(context, fileOutputOptions)
        if (hasAudioPermission) {
            pendingRecording = pendingRecording.withAudioEnabled()
        }

        val mainExecutor = ContextCompat.getMainExecutor(context)
        activeRecording = pendingRecording.start(mainExecutor) { event ->
            when (event) {
                is VideoRecordEvent.Start -> {
                    listener.onRecordingStarted()
                }

                is VideoRecordEvent.Status -> {
                    val elapsedSeconds = TimeUnit.NANOSECONDS.toSeconds(
                        event.recordingStats.recordedDurationNanos
                    )
                    listener.onRecordingDurationUpdated(elapsedSeconds)
                }

                is VideoRecordEvent.Finalize -> {
                    activeRecording = null
                    isFinalizing = false

                    val savedSuccessfully = !event.hasError() &&
                        outputFile.exists() &&
                        outputFile.length() > 0L

                    if (savedSuccessfully) {
                        listener.onRecordingSaved(outputFile, dayNumber)
                    } else {
                        if (outputFile.exists()) {
                            outputFile.delete()
                        }
                        val causeMessage = event.cause?.localizedMessage
                            ?: "Error code ${event.error}"
                        Log.e(TAG, "Recording failed: $causeMessage", event.cause)
                        listener.onRecordingError(causeMessage)
                    }
                }
            }
        }
    }

    fun stopRecording() {
        val recording = activeRecording ?: return
        if (isFinalizing) return
        isFinalizing = true
        listener.onRecordingFinalizing()
        recording.stop()
    }

    fun release() {
        try {
            activeRecording?.stop()
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping recording on release", e)
        } finally {
            activeRecording = null
            isFinalizing = false
        }
        cameraProvider?.unbindAll()
    }

    private fun resolveInitialSelector(
        provider: ProcessCameraProvider,
        preferred: CameraSelector
    ): CameraSelector {
        return when {
            provider.hasCamera(preferred) -> preferred
            provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) -> CameraSelector.DEFAULT_BACK_CAMERA
            provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) -> CameraSelector.DEFAULT_FRONT_CAMERA
            else -> throw IllegalStateException("No camera available on this device")
        }
    }

    private fun bindUseCases(provider: ProcessCameraProvider, selector: CameraSelector) {
        val preview = Preview.Builder()
            .build()
            .also { it.setSurfaceProvider(previewView.surfaceProvider) }

        val qualitySelector = QualitySelector.from(
            Quality.HD,
            FallbackStrategy.lowerQualityOrHigherThan(Quality.HD)
        )

        val recorder = Recorder.Builder()
            .setQualitySelector(qualitySelector)
            .build()

        val capture = VideoCapture.withOutput(recorder)
        videoCapture = capture

        provider.unbindAll()
        provider.bindToLifecycle(lifecycleOwner, selector, preview, capture)
    }

    companion object {
        private const val TAG = "CameraManager"
    }
}
