package com.antigravity.dualcam.camera

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import androidx.camera.core.CameraSelector
import androidx.camera.view.PreviewView
import com.antigravity.dualcam.model.LayoutMode

/**
 * Controller orchestrating simultaneous Dual-Camera operations.
 * Drives both primary and secondary lenses via CameraX ConcurrentCamera on supported
 * devices, with clean per-lens snapshot caching fallback on single-HAL hardware.
 */
class DualCameraController(
    private val context: Context,
    private val singleCameraController: SingleCameraController,
    private val pipPreviewView: PreviewView,
    private val splitPreviewView: PreviewView,
    private val capabilities: CameraCapabilities,
    private val onSecondarySnapshotReady: ((Bitmap?) -> Unit)? = null,
    private val onHardwareDualStateChanged: ((Boolean) -> Unit)? = null
) {
    var activeLayoutMode: LayoutMode = LayoutMode.SINGLE_REAR
        private set

    var isHardwareDualStreamingActive = false
        private set

    private val perLensSnapshots = mutableMapOf<Int, Bitmap>()

    fun cacheSnapshotForLens(lensFacing: Int, bitmap: Bitmap?) {
        if (bitmap != null && !bitmap.isRecycled) {
            perLensSnapshots[lensFacing] = bitmap
        }
    }

    fun getCachedSnapshotForLens(lensFacing: Int): Bitmap? {
        return perLensSnapshots[lensFacing]?.takeIf { !it.isRecycled }
    }

    fun setLayoutMode(mode: LayoutMode, onModeChanged: (LayoutMode) -> Unit) {
        activeLayoutMode = mode
        Log.i(TAG, "Setting LayoutMode to: $mode")

        // Notify UI immediately so PreviewView containers are visible when attaching surfaces
        onModeChanged(mode)

        if (mode == LayoutMode.SINGLE_REAR) {
            stopDualStreaming()
            singleCameraController.switchToLens(CameraSelector.LENS_FACING_BACK) {
                onModeChanged(mode)
            }
            return
        }

        if (mode == LayoutMode.SINGLE_FRONT) {
            stopDualStreaming()
            singleCameraController.switchToLens(CameraSelector.LENS_FACING_FRONT) {
                onModeChanged(mode)
            }
            return
        }

        // Dual Camera Modes (PiP or Split)
        val primaryLens = if (mode == LayoutMode.PIP_REAR_ON_FRONT) {
            CameraSelector.LENS_FACING_FRONT
        } else {
            CameraSelector.LENS_FACING_BACK
        }
        val targetPreview = if (mode.isPiP) pipPreviewView else splitPreviewView

        // Cache current lens frame before binding if we're about to change primary lens
        if (singleCameraController.currentLensFacing != primaryLens) {
            cacheSnapshotForLens(
                singleCameraController.currentLensFacing,
                singleCameraController.captureCurrentBitmap()
            )
        }

        singleCameraController.setSecondaryPreviewView(targetPreview) { concurrentActive ->
            isHardwareDualStreamingActive = concurrentActive
            onHardwareDualStateChanged?.invoke(concurrentActive)
            if (!concurrentActive) {
                val oppositeLens = oppositeOf(singleCameraController.currentLensFacing)
                onSecondarySnapshotReady?.invoke(getCachedSnapshotForLens(oppositeLens))
            }
        }

        singleCameraController.bindCamera(primaryLens) {
            onModeChanged(mode)
        }
    }

    /**
     * Re-syncs UI snapshot/label state after primary camera flip in Dual Mode.
     * Note: SingleCameraController already re-bound ConcurrentCamera symmetrically during flip!
     */
    fun syncSecondaryAfterPrimarySwitch(mode: LayoutMode, primaryLensFacing: Int) {
        activeLayoutMode = mode
        if (!mode.isDual) return

        val targetPreview = if (mode.isPiP) pipPreviewView else splitPreviewView
        singleCameraController.setSecondaryPreviewView(targetPreview) { concurrentActive ->
            isHardwareDualStreamingActive = concurrentActive
            onHardwareDualStateChanged?.invoke(concurrentActive)
        }

        if (!isHardwareDualStreamingActive) {
            val oppositeLens = oppositeOf(primaryLensFacing)
            onSecondarySnapshotReady?.invoke(getCachedSnapshotForLens(oppositeLens))
        }
    }

    fun stopDualStreaming() {
        isHardwareDualStreamingActive = false
        singleCameraController.setSecondaryPreviewView(null, null)
        onHardwareDualStateChanged?.invoke(false)
    }

    private fun oppositeOf(lensFacing: Int): Int {
        return if (lensFacing == CameraSelector.LENS_FACING_BACK) {
            CameraSelector.LENS_FACING_FRONT
        } else {
            CameraSelector.LENS_FACING_BACK
        }
    }

    companion object {
        private const val TAG = "DualCameraController"
    }
}
