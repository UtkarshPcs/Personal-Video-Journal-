package com.daylog.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import android.util.Rational
import android.view.Surface
import androidx.annotation.OptIn
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.DynamicRange
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.ViewPort
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.ExperimentalPersistentRecording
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
 * Encapsulates CameraX preview, front/rear lens switching (including seamless mid-recording
 * lens flip via `asPersistentRecording()` with a shared `ViewPort` — no dual-camera streaming),
 * per-lens max resolution selection (4K / 1080p / 720p / 480p), hardware torch / front
 * screen-flash, pinch-to-zoom, tap-to-focus, mic mute toggle, and real-time OpenGL
 * color-grading filters baked directly into `.mp4` output.
 */
class CameraManager(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val previewView: PreviewView,
    private val dayPrefs: DayTrackerPrefs,
    private val listener: Listener
) {

    data class QualityOption(
        val key: String,
        val quality: Quality,
        val shortLabel: String,
        val detailLabel: String
    )

    interface Listener {
        fun onRecordingStarted()
        fun onRecordingDurationUpdated(elapsedSeconds: Long)
        fun onRecordingFinalizing()
        fun onRecordingSaved(videoFile: File, dayNumber: Int)
        fun onRecordingError(message: String)
        fun onCameraError(message: String)
        fun onLensChanged(isFrontCamera: Boolean, activeQuality: QualityOption, supported: List<QualityOption>)
        fun onCameraFlipStateChanged(isFlipping: Boolean)
        fun onTorchStateChanged(isEnabled: Boolean, isScreenFlash: Boolean)
        fun onZoomChanged(zoomRatio: Float)
        fun onFiltersAvailabilityChanged(available: Boolean)
    }

    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var preview: Preview? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var sharedViewPort: ViewPort? = null
    private var activeRecording: Recording? = null
    private var isFinalizing: Boolean = false
    private var isFlipping: Boolean = false
    private var boundWithColorEffect: Boolean = false
    private var currentSelector: CameraSelector = CameraSelector.DEFAULT_FRONT_CAMERA

    private val colorGradeProcessor = ColorGradeProcessor(dayPrefs.getActiveFilter())
    private val colorGradeEffect = ColorGradeCameraEffect(colorGradeProcessor) { error ->
        Log.e(TAG, "CameraEffect error: ${error.message}", error)
    }

    private var isTorchOn: Boolean = false
    private var isScreenFlashOn: Boolean = false
    private var audioEnabled: Boolean = dayPrefs.isAudioEnabled()

    var supportedQualities: List<QualityOption> = emptyList()
        private set

    var activeQualityOption: QualityOption = DEFAULT_HD_OPTION
        private set

    var filtersAvailable: Boolean = true
        private set

    val isRecording: Boolean
        get() = activeRecording != null

    val isBusy: Boolean
        get() = activeRecording != null || isFinalizing

    val isFrontCamera: Boolean
        get() = currentSelector == CameraSelector.DEFAULT_FRONT_CAMERA

    val isAudioEnabled: Boolean
        get() = audioEnabled

    fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(context)
        providerFuture.addListener(
            {
                try {
                    val provider = providerFuture.get()
                    cameraProvider = provider
                    currentSelector = resolveInitialSelector(provider, currentSelector)
                    bindCurrentLens(provider)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to initialize CameraX", e)
                    listener.onCameraError(e.localizedMessage ?: "Failed to start camera")
                }
            },
            ContextCompat.getMainExecutor(context)
        )
    }

    /**
     * Switches between front and rear cameras.
     *
     * While a persistent recording is active, this performs an unbroken single-file lens flip:
     * `recording.pause()` → `cameraProvider.unbindAll()` → toggle `CameraSelector` →
     * rebind the existing `Preview` & `VideoCapture` with a shared `ViewPort` →
     * `recording.resume()`.
     */
    fun switchCamera() {
        if (isFinalizing || isFlipping) return
        val provider = cameraProvider ?: return
        val previousSelector = currentSelector
        val targetSelector = if (currentSelector == CameraSelector.DEFAULT_FRONT_CAMERA) {
            CameraSelector.DEFAULT_BACK_CAMERA
        } else {
            CameraSelector.DEFAULT_FRONT_CAMERA
        }

        if (!provider.hasCamera(targetSelector)) {
            Log.w(TAG, "Requested camera lens is not available on this device.")
            return
        }

        disableAllFlash()

        val ongoingRecording = activeRecording
        if (ongoingRecording != null) {
            flipCameraDuringRecording(provider, ongoingRecording, previousSelector, targetSelector)
            return
        }

        currentSelector = targetSelector
        try {
            bindCurrentLens(provider)
        } catch (e: Exception) {
            currentSelector = previousSelector
            Log.e(TAG, "Failed to switch camera", e)
            listener.onCameraError(e.localizedMessage ?: "Failed to switch camera")
        }
    }

    private fun flipCameraDuringRecording(
        provider: ProcessCameraProvider,
        recording: Recording,
        previousSelector: CameraSelector,
        targetSelector: CameraSelector
    ) {
        val existingPreview = preview ?: return
        val existingVideoCapture = videoCapture ?: return
        val flipViewPort = sharedViewPort ?: buildSharedViewPort()
        sharedViewPort = flipViewPort

        isFlipping = true
        listener.onCameraFlipStateChanged(true)

        try {
            recording.pause()
            provider.unbindAll()
            currentSelector = targetSelector

            val reboundWithEffect = rebindExistingUseCases(
                provider = provider,
                selector = currentSelector,
                previewUseCase = existingPreview,
                videoCaptureUseCase = existingVideoCapture,
                viewPort = flipViewPort,
                attachColorEffect = boundWithColorEffect
            )
            boundWithColorEffect = reboundWithEffect
            filtersAvailable = reboundWithEffect
            listener.onFiltersAvailabilityChanged(reboundWithEffect)

            recording.resume()

            val supported = querySupportedQualities(provider, currentSelector)
            supportedQualities = supported
            listener.onLensChanged(isFrontCamera, activeQualityOption, supported)
            Log.d(
                TAG,
                "Flipped mid-recording to ${if (isFrontCamera) "FRONT" else "BACK"} camera"
            )
        } catch (e: Exception) {
            Log.e(TAG, "Mid-recording camera flip failed; attempting recovery", e)
            try {
                currentSelector = previousSelector
                provider.unbindAll()
                val recoveredWithEffect = rebindExistingUseCases(
                    provider = provider,
                    selector = currentSelector,
                    previewUseCase = existingPreview,
                    videoCaptureUseCase = existingVideoCapture,
                    viewPort = flipViewPort,
                    attachColorEffect = boundWithColorEffect
                )
                boundWithColorEffect = recoveredWithEffect
                filtersAvailable = recoveredWithEffect
                listener.onFiltersAvailabilityChanged(recoveredWithEffect)
                recording.resume()
            } catch (recoverError: Exception) {
                Log.e(TAG, "Failed to recover camera after mid-recording flip error", recoverError)
            }
            listener.onCameraError(e.localizedMessage ?: "Failed to flip camera")
        } finally {
            isFlipping = false
            listener.onCameraFlipStateChanged(false)
        }
    }

    fun selectQuality(qualityKey: String) {
        if (isBusy) return
        val provider = cameraProvider ?: return
        dayPrefs.setPreferredQualityKey(isFrontCamera, qualityKey)
        try {
            bindCurrentLens(provider)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to switch video quality", e)
            listener.onCameraError(e.localizedMessage ?: "Failed to change resolution")
        }
    }

    fun setFilter(filter: VideoFilter) {
        dayPrefs.setActiveFilter(filter)
        colorGradeProcessor.activeFilterId = filter.shaderId
    }

    fun toggleAudio(): Boolean {
        audioEnabled = !audioEnabled
        dayPrefs.setAudioEnabled(audioEnabled)
        return audioEnabled
    }

    fun toggleTorch() {
        val cam = camera ?: return
        if (cam.cameraInfo.hasFlashUnit()) {
            val next = !isTorchOn
            isTorchOn = next
            isScreenFlashOn = false
            cam.cameraControl.enableTorch(next)
            listener.onTorchStateChanged(isEnabled = next, isScreenFlash = false)
        } else {
            // Front camera typically lacks hardware flash — use soft screen flash instead.
            val next = !isScreenFlashOn
            isScreenFlashOn = next
            isTorchOn = false
            listener.onTorchStateChanged(isEnabled = next, isScreenFlash = true)
        }
    }

    fun disableAllFlash() {
        if (isTorchOn) {
            camera?.cameraControl?.enableTorch(false)
            isTorchOn = false
        }
        if (isScreenFlashOn) {
            isScreenFlashOn = false
        }
        listener.onTorchStateChanged(isEnabled = false, isScreenFlash = false)
    }

    fun setZoomByScaleFactor(scaleFactor: Float) {
        val cam = camera ?: return
        val zoomState = cam.cameraInfo.zoomState.value ?: return
        val targetRatio = (zoomState.zoomRatio * scaleFactor)
            .coerceIn(zoomState.minZoomRatio, zoomState.maxZoomRatio)
        cam.cameraControl.setZoomRatio(targetRatio)
        listener.onZoomChanged(targetRatio)
    }

    fun focusAt(x: Float, y: Float) {
        val cam = camera ?: return
        val factory = previewView.meteringPointFactory
        val point = factory.createPoint(x, y)
        val action = FocusMeteringAction.Builder(
            point,
            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
        )
            .setAutoCancelDuration(3, TimeUnit.SECONDS)
            .build()
        cam.cameraControl.startFocusAndMetering(action)
    }

    @OptIn(ExperimentalPersistentRecording::class)
    @SuppressLint("MissingPermission")
    fun startRecording(dayNumber: Int) {
        if (isBusy) return
        val capture = videoCapture ?: run {
            listener.onCameraError("Camera is not ready yet")
            return
        }

        // Snapshot shared ViewPort when recording starts so mid-recording flips keep identical framing.
        sharedViewPort = buildSharedViewPort() ?: sharedViewPort

        val outputFile = DayTrackerPrefs.getVideoFileForDay(context, dayNumber)
        if (outputFile.exists()) {
            outputFile.delete()
        }

        val fileOutputOptions = FileOutputOptions.Builder(outputFile).build()
        val hasAudioPermission = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        var pendingRecording = capture.output
            .prepareRecording(context, fileOutputOptions)
            .asPersistentRecording()
        if (hasAudioPermission && audioEnabled) {
            pendingRecording = pendingRecording.withAudioEnabled()
        }

        val mainExecutor = ContextCompat.getMainExecutor(context)
        activeRecording = pendingRecording.start(mainExecutor) { event ->
            when (event) {
                is VideoRecordEvent.Start -> {
                    listener.onRecordingStarted()
                }

                is VideoRecordEvent.Pause -> {
                    Log.d(TAG, "Persistent recording paused for lens flip")
                }

                is VideoRecordEvent.Resume -> {
                    Log.d(TAG, "Persistent recording resumed on new lens")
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
                    isFlipping = false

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
        disableAllFlash()
        try {
            // Persistent recordings must be explicitly stopped or closed on teardown.
            activeRecording?.stop()
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping recording on release", e)
        } finally {
            activeRecording = null
            isFinalizing = false
            isFlipping = false
        }
        cameraProvider?.unbindAll()
        colorGradeProcessor.release()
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

    private fun bindCurrentLens(provider: ProcessCameraProvider) {
        val supported = querySupportedQualities(provider, currentSelector)
        supportedQualities = supported

        val preferredKey = dayPrefs.getPreferredQualityKey(isFrontCamera)
        val chosenOption = resolveQualityOption(supported, preferredKey)
        activeQualityOption = chosenOption

        val newPreview = Preview.Builder()
            .build()
            .also { it.setSurfaceProvider(previewView.surfaceProvider) }

        val qualitySelector = QualitySelector.from(
            chosenOption.quality,
            FallbackStrategy.lowerQualityOrHigherThan(chosenOption.quality)
        )

        val recorder = Recorder.Builder()
            .setQualitySelector(qualitySelector)
            .build()

        val newVideoCapture = VideoCapture.withOutput(recorder)
        val viewPort = buildSharedViewPort()

        preview = newPreview
        videoCapture = newVideoCapture
        sharedViewPort = viewPort

        val attachedEffect = rebindExistingUseCases(
            provider = provider,
            selector = currentSelector,
            previewUseCase = newPreview,
            videoCaptureUseCase = newVideoCapture,
            viewPort = viewPort,
            attachColorEffect = true
        )
        boundWithColorEffect = attachedEffect
        filtersAvailable = attachedEffect
        listener.onFiltersAvailabilityChanged(attachedEffect)
        listener.onLensChanged(isFrontCamera, chosenOption, supported)
    }

    private fun rebindExistingUseCases(
        provider: ProcessCameraProvider,
        selector: CameraSelector,
        previewUseCase: Preview,
        videoCaptureUseCase: VideoCapture<Recorder>,
        viewPort: ViewPort?,
        attachColorEffect: Boolean
    ): Boolean {
        provider.unbindAll()

        if (attachColorEffect) {
            try {
                val useCaseGroup = UseCaseGroup.Builder()
                    .addUseCase(previewUseCase)
                    .addUseCase(videoCaptureUseCase)
                    .addEffect(colorGradeEffect)
                    .apply {
                        if (viewPort != null) setViewPort(viewPort)
                    }
                    .build()
                camera = provider.bindToLifecycle(lifecycleOwner, selector, useCaseGroup)
                return true
            } catch (e: Exception) {
                Log.w(
                    TAG,
                    "Binding with ColorGradeCameraEffect failed at ${activeQualityOption.shortLabel}; falling back without effect.",
                    e
                )
                provider.unbindAll()
            }
        }

        if (viewPort != null) {
            val useCaseGroup = UseCaseGroup.Builder()
                .addUseCase(previewUseCase)
                .addUseCase(videoCaptureUseCase)
                .setViewPort(viewPort)
                .build()
            camera = provider.bindToLifecycle(lifecycleOwner, selector, useCaseGroup)
        } else {
            camera = provider.bindToLifecycle(
                lifecycleOwner,
                selector,
                previewUseCase,
                videoCaptureUseCase
            )
        }
        return false
    }

    private fun buildSharedViewPort(): ViewPort? {
        previewView.viewPort?.let { return it }
        val width = previewView.width
        val height = previewView.height
        val rotation = previewView.display?.rotation ?: Surface.ROTATION_0
        return if (width > 0 && height > 0) {
            ViewPort.Builder(Rational(width, height), rotation)
                .setScaleType(ViewPort.FILL_CENTER)
                .build()
        } else {
            null
        }
    }

    private fun querySupportedQualities(
        provider: ProcessCameraProvider,
        selector: CameraSelector
    ): List<QualityOption> {
        val cameraInfo = selector.filter(provider.availableCameraInfos).firstOrNull()
            ?: return listOf(DEFAULT_HD_OPTION)
        val capabilities = Recorder.getVideoCapabilities(cameraInfo)
        val raw = capabilities.getSupportedQualities(DynamicRange.SDR)
        val mapped = ALL_QUALITY_OPTIONS.filter { option -> raw.contains(option.quality) }
        return if (mapped.isNotEmpty()) mapped else listOf(DEFAULT_HD_OPTION)
    }

    private fun resolveQualityOption(
        supported: List<QualityOption>,
        preferredKey: String
    ): QualityOption {
        if (preferredKey == DayTrackerPrefs.QUALITY_MAX) {
            return supported.firstOrNull() ?: DEFAULT_HD_OPTION
        }
        return supported.firstOrNull { it.key == preferredKey }
            ?: supported.firstOrNull()
            ?: DEFAULT_HD_OPTION
    }

    companion object {
        private const val TAG = "CameraManager"

        private val DEFAULT_HD_OPTION = QualityOption(
            key = "HD",
            quality = Quality.HD,
            shortLabel = "720p",
            detailLabel = "720p HD • Compact & fast upload"
        )

        // Ordered highest → lowest so first() is always the lens's maximum supported resolution.
        val ALL_QUALITY_OPTIONS = listOf(
            QualityOption(
                key = "UHD",
                quality = Quality.UHD,
                shortLabel = "4K",
                detailLabel = "4K UHD • Maximum detail"
            ),
            QualityOption(
                key = "FHD",
                quality = Quality.FHD,
                shortLabel = "1080p",
                detailLabel = "1080p FHD • Sharp & balanced"
            ),
            DEFAULT_HD_OPTION,
            QualityOption(
                key = "SD",
                quality = Quality.SD,
                shortLabel = "480p",
                detailLabel = "480p SD • Smallest file size"
            )
        )
    }
}
