package com.antigravity.dualcam.camera

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Range
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraControl
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.ConcurrentCamera
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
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
import com.antigravity.dualcam.model.CameraState
import com.antigravity.dualcam.model.CameraState.VideoResolution
import com.antigravity.dualcam.model.RecordingState
import com.antigravity.dualcam.recorder.MediaStoreHelper
import com.antigravity.dualcam.recorder.SegmentedRecordingMerger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File

class SingleCameraController(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val previewView: PreviewView,
    private val onRecordingStateChanged: (RecordingState, Long) -> Unit,
    private val onVideoSaved: (File) -> Unit,
    private val onError: (String) -> Unit
) {
    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null
    private var secondaryPreviewView: PreviewView? = null
    private var onConcurrentDualStateChanged: ((Boolean) -> Unit)? = null

    fun setSecondaryPreviewView(
        view: PreviewView?,
        onConcurrentState: ((Boolean) -> Unit)? = null
    ) {
        secondaryPreviewView = view
        onConcurrentDualStateChanged = onConcurrentState
    }

    var currentLensFacing: Int = CameraSelector.LENS_FACING_BACK
        private set

    var activeResolution: VideoResolution = VideoResolution.FHD_1080P
    var activeFps: Int = 30
        private set
    var activeIso: Int = 0 // 0 = Auto
        private set
    var manualFocusPercent: Int = 0 // 0 = Continuous Video AF
        private set
    var whiteBalanceMode: CameraState.WhiteBalanceMode = CameraState.WhiteBalanceMode.AUTO
        private set
    var isAeAfLocked: Boolean = false
        private set
    var isStabilizationEnabled: Boolean = false
        private set
    var activeZoomRatio: Float = 1.0f
        private set
    var isMicEnabled: Boolean = true
    var isTorchEnabled: Boolean = false

    private val segmentFiles = mutableListOf<File>()
    private var currentSegmentFile: File? = null
    private var isUserStopRequested = false
    private var isResumingFallbackSegment = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private var accumulatedDurationMs: Long = 0L
    private var currentSegmentDurationMs: Long = 0L
    private var recordedDurationMs: Long = 0L

    val isRecording: Boolean
        get() = activeRecording != null || isResumingFallbackSegment || (segmentFiles.isNotEmpty() && !isUserStopRequested)

    fun initialize(onInitialized: () -> Unit) {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(context)
        cameraProviderFuture.addListener({
            try {
                cameraProvider = cameraProviderFuture.get()
                bindCamera(currentLensFacing) {
                    onInitialized()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to initialize CameraX: ${e.message}", e)
                onError("Failed to bind camera: ${e.message}")
            }
        }, ContextCompat.getMainExecutor(context))
    }

    fun bindCamera(
        lensFacing: Int,
        forceNewRecorder: Boolean = false,
        onComplete: (() -> Unit)? = null
    ) {
        val provider = cameraProvider ?: run {
            onComplete?.invoke()
            return
        }
        currentLensFacing = lensFacing

        try {
            provider.unbindAll()

            val cameraSelector = CameraSelector.Builder()
                .requireLensFacing(lensFacing)
                .build()

            // Preview Use Case aligned cleanly to 16:9 FOV matching VideoCapture without edge crop
            val previewResolutionSelector = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                .build()
            val preview = Preview.Builder()
                .setResolutionSelector(previewResolutionSelector)
                .build()
                .also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }

            // Keep existing VideoCapture<Recorder> alive while recording so persistent
            // recording never cuts or splits the active MP4 file across front/back flips.
            val captureToBind = if (!forceNewRecorder && isRecording && videoCapture != null) {
                videoCapture!!
            } else {
                val targetQuality = when (activeResolution) {
                    VideoResolution.UHD_4K, VideoResolution.QHD_2K -> Quality.UHD
                    VideoResolution.FHD_1080P -> Quality.FHD
                    VideoResolution.HD_720P -> Quality.HD
                }
                val supportedLists = provider.availableCameraInfos.map {
                    QualitySelector.getSupportedQualities(it)
                }
                val commonQuality = selectCommonQuality(targetQuality, supportedLists)
                val qualitySelector = QualitySelector.from(
                    commonQuality,
                    FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)
                )
                val recorder = Recorder.Builder()
                    .setQualitySelector(qualitySelector)
                    .build()
                VideoCapture.withOutput(recorder).also { videoCapture = it }
            }

            val secView = secondaryPreviewView
            var boundConcurrently = false
            if (secView != null) {
                val oppositeLens = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
                    CameraSelector.LENS_FACING_FRONT
                } else {
                    CameraSelector.LENS_FACING_BACK
                }
                val oppositeSelector = CameraSelector.Builder()
                    .requireLensFacing(oppositeLens)
                    .build()
                val concurrentPair = provider.availableConcurrentCameraInfos.firstOrNull { infos ->
                    cameraSelector.filter(infos).isNotEmpty() && oppositeSelector.filter(infos).isNotEmpty()
                }
                if (concurrentPair != null) {
                    try {
                        val secondaryPreview = Preview.Builder()
                            .setResolutionSelector(previewResolutionSelector)
                            .build()
                            .also { it.setSurfaceProvider(secView.surfaceProvider) }

                        val primaryGroup = UseCaseGroup.Builder()
                            .addUseCase(preview)
                            .addUseCase(captureToBind)
                            .build()
                        val secondaryGroup = UseCaseGroup.Builder()
                            .addUseCase(secondaryPreview)
                            .build()
                        val configs = listOf(
                            ConcurrentCamera.SingleCameraConfig(cameraSelector, primaryGroup, lifecycleOwner),
                            ConcurrentCamera.SingleCameraConfig(oppositeSelector, secondaryGroup, lifecycleOwner)
                        )
                        val concurrentCamera = provider.bindToLifecycle(configs)
                        camera = concurrentCamera.cameras.firstOrNull()
                        boundConcurrently = true
                        onConcurrentDualStateChanged?.invoke(true)
                        Log.i(TAG, "Concurrent Dual Camera bound cleanly (primary=$lensFacing, secondary=$oppositeLens)")
                    } catch (t: Throwable) {
                        Log.w(TAG, "Concurrent Dual bind unsupported with current stream config, falling back to single bind: ${t.message}")
                        provider.unbindAll()
                    }
                }
            }

            if (!boundConcurrently) {
                camera = provider.bindToLifecycle(
                    lifecycleOwner,
                    cameraSelector,
                    preview,
                    captureToBind
                )
                onConcurrentDualStateChanged?.invoke(false)
            }

            // Re-apply torch if needed (back lens only)
            if (isTorchEnabled && lensFacing == CameraSelector.LENS_FACING_BACK) {
                camera?.cameraControl?.enableTorch(true)
            }

            // Ensure zoom ratio starts/stays clamped cleanly at normal 1.0x FOV unless user zoomed
            setZoom(activeZoomRatio)

            // Re-apply Pro Camera2 controls (FPS, WB, Stabilization, ISO, Focus, AE Lock)
            applyCamera2ProSettings()

            Log.i(TAG, "Camera bound to lens $lensFacing (recording=$isRecording, reusedCapture=${captureToBind == videoCapture})")
            onComplete?.invoke()
        } catch (e: Exception) {
            Log.e(TAG, "Error binding camera: ${e.message}", e)
            onError("Camera error: ${e.message}")
            onComplete?.invoke()
        }
    }

    fun startRecording() {
        val capture = videoCapture ?: run {
            onError("Camera not ready for recording")
            return
        }

        segmentFiles.clear()
        accumulatedDurationMs = 0L
        currentSegmentDurationMs = 0L
        recordedDurationMs = 0L
        isUserStopRequested = false
        isResumingFallbackSegment = false

        startSegmentRecording(capture)
    }

    @OptIn(ExperimentalPersistentRecording::class)
    private fun startSegmentRecording(capture: VideoCapture<Recorder>) {
        val segmentFile = MediaStoreHelper.createTempSegmentFile(context)
        currentSegmentFile = segmentFile
        val outputOptions = FileOutputOptions.Builder(segmentFile).build()

        try {
            val pending = capture.output
                .prepareRecording(context, outputOptions)
                .asPersistentRecording()
            if (isMicEnabled) {
                try {
                    pending.withAudioEnabled()
                } catch (e: SecurityException) {
                    Log.w(TAG, "Audio permission missing, recording without audio: ${e.message}")
                }
            }

            activeRecording = pending.start(ContextCompat.getMainExecutor(context)) { event ->
                when (event) {
                    is VideoRecordEvent.Start -> {
                        isResumingFallbackSegment = false
                        onRecordingStateChanged(RecordingState.RECORDING, accumulatedDurationMs)
                    }
                    is VideoRecordEvent.Status -> {
                        val segmentDuration = event.recordingStats.recordedDurationNanos / 1_000_000L
                        currentSegmentDurationMs = segmentDuration
                        val totalDuration = accumulatedDurationMs + segmentDuration
                        recordedDurationMs = totalDuration
                        onRecordingStateChanged(RecordingState.RECORDING, totalDuration)
                    }
                    is VideoRecordEvent.Pause -> {
                        onRecordingStateChanged(RecordingState.PAUSED, recordedDurationMs)
                    }
                    is VideoRecordEvent.Resume -> {
                        onRecordingStateChanged(RecordingState.RECORDING, recordedDurationMs)
                    }
                    is VideoRecordEvent.Finalize -> {
                        currentSegmentFile?.let { file ->
                            if (file.exists() && file.length() > 0L) {
                                segmentFiles.add(file)
                            }
                        }
                        if (!event.hasError()) {
                            Log.i(TAG, "Segment finalized cleanly (${currentSegmentFile?.length()} bytes)")
                        } else {
                            Log.w(TAG, "Segment finalized with event error=${event.error} (${event.cause?.message})")
                        }
                        accumulatedDurationMs += currentSegmentDurationMs
                        currentSegmentDurationMs = 0L
                        currentSegmentFile = null
                        activeRecording = null

                        if (isUserStopRequested) {
                            isResumingFallbackSegment = false
                            finalizeRecordingOutput()
                        } else {
                            // Device HAL closed stream during switch instead of keeping persistent surface:
                            // seamlessly continue into next segment without interrupting user recording.
                            isResumingFallbackSegment = true
                            mainHandler.postDelayed({
                                if (isUserStopRequested) {
                                    isResumingFallbackSegment = false
                                    finalizeRecordingOutput()
                                } else {
                                    bindCamera(currentLensFacing, forceNewRecorder = true) {
                                        val nextCap = videoCapture
                                        if (!isUserStopRequested && nextCap != null) {
                                            startSegmentRecording(nextCap)
                                        } else {
                                            isResumingFallbackSegment = false
                                            finalizeRecordingOutput()
                                        }
                                    }
                                }
                            }, 120L)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start recording segment: ${e.message}", e)
            isResumingFallbackSegment = false
            activeRecording = null
            onError("Recording failed: ${e.message}")
            onRecordingStateChanged(RecordingState.IDLE, 0L)
        }
    }

    fun pauseRecording() {
        activeRecording?.pause()
    }

    fun resumeRecording() {
        activeRecording?.resume()
    }

    fun stopRecording() {
        isUserStopRequested = true
        onRecordingStateChanged(RecordingState.FINALIZING, recordedDurationMs)
        val current = activeRecording
        if (current != null) {
            current.stop()
        } else if (!isResumingFallbackSegment && segmentFiles.isNotEmpty()) {
            finalizeRecordingOutput()
        } else if (!isResumingFallbackSegment) {
            onRecordingStateChanged(RecordingState.IDLE, 0L)
        }
    }

    fun switchToLens(targetLens: Int, onComplete: (() -> Unit)? = null) {
        if (currentLensFacing == targetLens) {
            onComplete?.invoke()
            return
        }
        // Reset to true uncropped 1.0x FOV when switching between Front and Back lenses
        activeZoomRatio = 1.0f
        // Reuse persistent VideoCapture<Recorder> when activeRecording != null so
        // recording continues into the same MP4 file across any number of switches.
        bindCamera(targetLens, forceNewRecorder = false) {
            onComplete?.invoke()
        }
    }

    fun switchCamera(onComplete: (() -> Unit)? = null) {
        val newLens = if (currentLensFacing == CameraSelector.LENS_FACING_BACK) {
            CameraSelector.LENS_FACING_FRONT
        } else {
            CameraSelector.LENS_FACING_BACK
        }
        switchToLens(newLens, onComplete)
    }

    private fun finalizeRecordingOutput() {
        val segmentsToSave = segmentFiles.toList()
        segmentFiles.clear()
        CoroutineScope(Dispatchers.IO).launch {
            val finalOutputFile = MediaStoreHelper.createOutputVideoFile(context)

            val success = when {
                segmentsToSave.size > 1 -> {
                    Log.i(TAG, "Merging ${segmentsToSave.size} segments into ${finalOutputFile.name}...")
                    SegmentedRecordingMerger.mergeSegments(segmentsToSave, finalOutputFile)
                }
                segmentsToSave.size == 1 -> {
                    SegmentedRecordingMerger.moveOrCopyFile(segmentsToSave[0], finalOutputFile)
                }
                else -> false
            }

            if (success && finalOutputFile.exists() && finalOutputFile.length() > 0L) {
                MediaStoreHelper.saveVideoToMediaStore(context, finalOutputFile)
                ContextCompat.getMainExecutor(context).execute {
                    onRecordingStateChanged(RecordingState.IDLE, 0L)
                    onVideoSaved(finalOutputFile)
                }
            } else {
                ContextCompat.getMainExecutor(context).execute {
                    onError("Failed to finalize video")
                    onRecordingStateChanged(RecordingState.IDLE, 0L)
                }
            }
        }
    }

    fun setZoom(ratio: Float) {
        val zoomState = camera?.cameraInfo?.zoomState?.value
        val minZ = zoomState?.minZoomRatio ?: 1.0f
        val maxZ = zoomState?.maxZoomRatio ?: 10.0f
        val clamped = ratio.coerceIn(minZ, maxZ)
        activeZoomRatio = clamped
        camera?.cameraControl?.setZoomRatio(clamped)
    }

    fun setExposure(evIndex: Int) {
        camera?.cameraControl?.setExposureCompensationIndex(evIndex)
    }

    fun setTargetFps(fps: Int) {
        activeFps = fps
        applyCamera2ProSettings()
    }

    fun setIso(iso: Int) {
        activeIso = iso
        applyCamera2ProSettings()
    }

    fun setManualFocus(percent: Int) {
        manualFocusPercent = percent.coerceIn(0, 100)
        applyCamera2ProSettings()
    }

    fun setWhiteBalance(mode: CameraState.WhiteBalanceMode) {
        whiteBalanceMode = mode
        applyCamera2ProSettings()
    }

    fun setAeAfLocked(locked: Boolean) {
        isAeAfLocked = locked
        applyCamera2ProSettings()
    }

    fun setStabilization(enabled: Boolean) {
        isStabilizationEnabled = enabled
        applyCamera2ProSettings()
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun applyCamera2ProSettings() {
        val cam = camera ?: return
        try {
            val c2Control = Camera2CameraControl.from(cam.cameraControl)
            val c2Info = Camera2CameraInfo.from(cam.cameraInfo)
            val builder = CaptureRequestOptions.Builder()

            // White Balance
            val awbMode = mapWhiteBalanceToAwbMode(whiteBalanceMode)
            builder.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, awbMode)

            // Video Stabilization (EIS)
            val stabMode = if (isStabilizationEnabled) {
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
            } else {
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            }
            builder.setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, stabMode)

            // Target FPS range (clamp safely to device advertised AE FPS ranges if available)
            val fpsRanges = c2Info.getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            val targetRange = selectBestFpsRange(activeFps, fpsRanges?.toList().orEmpty())
            if (targetRange != null) {
                builder.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, targetRange)
            }

            // AE Lock & Manual ISO
            builder.setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, isAeAfLocked)
            val isoRange = c2Info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            val expRange = c2Info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            if (activeIso > 0 && isoRange != null && expRange != null) {
                val clampedIso = activeIso.coerceIn(isoRange.lower, isoRange.upper)
                val targetExpNs = (1_000_000_000L / activeFps.coerceAtLeast(24)).coerceIn(expRange.lower, expRange.upper)
                builder.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                builder.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, clampedIso)
                builder.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, targetExpNs)
            } else {
                builder.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                builder.clearCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY)
                builder.clearCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME)
            }

            // Manual Focus vs Continuous Video AF
            val minFocusDist = c2Info.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
            if (manualFocusPercent > 0 && minFocusDist > 0f) {
                val focusDist = (manualFocusPercent / 100f) * minFocusDist
                builder.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                builder.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, focusDist)
            } else if (isAeAfLocked) {
                builder.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                builder.clearCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE)
            } else {
                builder.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                builder.clearCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE)
            }

            c2Control.setCaptureRequestOptions(builder.build())
        } catch (t: Throwable) {
            Log.w(TAG, "Camera2 Pro options skipped: ${t.message}")
        }
    }

    fun toggleTorch(enable: Boolean) {
        isTorchEnabled = enable
        if (currentLensFacing == CameraSelector.LENS_FACING_BACK) {
            camera?.cameraControl?.enableTorch(enable)
        }
    }

    fun tapToFocus(x: Float, y: Float) {
        val factory = SurfaceOrientedMeteringPointFactory(
            previewView.width.toFloat(),
            previewView.height.toFloat()
        )
        val point = factory.createPoint(x, y)
        val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
            .setAutoCancelDuration(4, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        camera?.cameraControl?.startFocusAndMetering(action)
    }

    fun captureCurrentBitmap(): android.graphics.Bitmap? {
        return previewView.bitmap
    }

    companion object {
        private const val TAG = "SingleCameraController"

        private val QUALITY_LADDER = listOf(Quality.UHD, Quality.FHD, Quality.HD, Quality.SD)

        /**
         * Selects the best quality supported across ALL available cameras (back + front)
         * at or below [desired], falling back gracefully if lenses are asymmetric.
         */
        fun selectCommonQuality(desired: Quality, cameraSupportedLists: List<List<Quality>>): Quality {
            val nonEmpty = cameraSupportedLists.filter { it.isNotEmpty() }
            if (nonEmpty.isEmpty()) return desired
            var intersection = nonEmpty.first().toSet()
            for (list in nonEmpty.drop(1)) {
                val common = intersection.intersect(list.toSet())
                if (common.isNotEmpty()) intersection = common
            }
            if (desired in intersection) return desired
            val desiredRank = QUALITY_LADDER.indexOf(desired).let { if (it == -1) 1 else it }
            for (i in desiredRank until QUALITY_LADDER.size) {
                if (QUALITY_LADDER[i] in intersection) return QUALITY_LADDER[i]
            }
            return QUALITY_LADDER.firstOrNull { it in intersection } ?: desired
        }

        fun mapWhiteBalanceToAwbMode(mode: CameraState.WhiteBalanceMode): Int {
            return when (mode) {
                CameraState.WhiteBalanceMode.AUTO -> CaptureRequest.CONTROL_AWB_MODE_AUTO
                CameraState.WhiteBalanceMode.DAYLIGHT -> CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT
                CameraState.WhiteBalanceMode.CLOUDY -> CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT
                CameraState.WhiteBalanceMode.INCANDESCENT -> CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT
                CameraState.WhiteBalanceMode.FLUORESCENT -> CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT
            }
        }

        fun selectBestFpsPair(desiredFps: Int, availableRanges: List<Pair<Int, Int>>): Pair<Int, Int>? {
            if (availableRanges.isEmpty()) return null
            return availableRanges.firstOrNull { it.first == desiredFps && it.second == desiredFps }
                ?: availableRanges.filter { it.second == desiredFps }.maxByOrNull { it.first }
                ?: availableRanges.filter { it.second <= desiredFps }.maxByOrNull { it.second }
                ?: availableRanges.minByOrNull { kotlin.math.abs(it.second - desiredFps) }
        }

        fun selectBestFpsRange(desiredFps: Int, availableRanges: List<Range<Int>>): Range<Int>? {
            val pair = selectBestFpsPair(desiredFps, availableRanges.map { it.lower to it.upper }) ?: return null
            return Range(pair.first, pair.second)
        }
    }
}
