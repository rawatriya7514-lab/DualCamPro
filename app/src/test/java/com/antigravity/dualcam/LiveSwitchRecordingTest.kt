package com.antigravity.dualcam

import android.hardware.camera2.CaptureRequest
import androidx.camera.video.Quality
import com.antigravity.dualcam.camera.SingleCameraController
import com.antigravity.dualcam.model.CameraState
import com.antigravity.dualcam.recorder.SegmentedRecordingMerger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LiveSwitchRecordingTest {

    @Test
    fun commonQualityMatchesExactWhenBothCamerasSupportIt() {
        val back = listOf(Quality.UHD, Quality.FHD, Quality.HD, Quality.SD)
        val front = listOf(Quality.FHD, Quality.HD, Quality.SD)
        val picked = SingleCameraController.selectCommonQuality(Quality.FHD, listOf(back, front))
        assertEquals(Quality.FHD, picked)
    }

    @Test
    fun commonQualityDropsToHighestSharedWhenFrontLacksUhd() {
        val back = listOf(Quality.UHD, Quality.FHD, Quality.HD, Quality.SD)
        val front = listOf(Quality.HD, Quality.SD)
        val picked = SingleCameraController.selectCommonQuality(Quality.UHD, listOf(back, front))
        assertEquals(Quality.HD, picked)
    }

    @Test
    fun normalizedPtsRemainsStrictlyMonotonicAcrossMultipleSwitches() {
        val seg1Raw = listOf(100_000L, 133_333L, 166_666L)
        val seg2Raw = listOf(500_000L, 533_333L, 566_666L)

        var lastPts = -1L
        var offsetUs = 0L
        val written = mutableListOf<Long>()

        val base1 = seg1Raw.first()
        for (raw in seg1Raw) {
            lastPts = SegmentedRecordingMerger.computeNormalizedPtsUs(raw, base1, offsetUs, lastPts)
            written.add(lastPts)
        }
        offsetUs = lastPts + 33_333L

        val base2 = seg2Raw.first()
        for (raw in seg2Raw) {
            lastPts = SegmentedRecordingMerger.computeNormalizedPtsUs(raw, base2, offsetUs, lastPts)
            written.add(lastPts)
        }

        assertEquals(6, written.size)
        for (i in 1 until written.size) {
            assertTrue("PTS must increase at $i: ${written[i - 1]} -> ${written[i]}", written[i] > written[i - 1])
        }
    }

    @Test
    fun singleSegmentMoveOrCopyHandlesNonEmptyFile() {
        val src = File.createTempFile("seg_test_src", ".mp4")
        val dest = File.createTempFile("seg_test_dest", ".mp4")
        try {
            src.writeBytes(byteArrayOf(1, 2, 3, 4, 5))
            dest.delete()
            assertTrue(SegmentedRecordingMerger.moveOrCopyFile(src, dest))
            assertTrue(dest.exists())
            assertEquals(5L, dest.length())
        } finally {
            src.delete()
            dest.delete()
        }
    }

    @Test
    fun whiteBalanceModesMapToDistinctCamera2AwbConstants() {
        assertEquals(CaptureRequest.CONTROL_AWB_MODE_AUTO, SingleCameraController.mapWhiteBalanceToAwbMode(CameraState.WhiteBalanceMode.AUTO))
        assertEquals(CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT, SingleCameraController.mapWhiteBalanceToAwbMode(CameraState.WhiteBalanceMode.DAYLIGHT))
        assertEquals(CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT, SingleCameraController.mapWhiteBalanceToAwbMode(CameraState.WhiteBalanceMode.CLOUDY))
        assertEquals(CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT, SingleCameraController.mapWhiteBalanceToAwbMode(CameraState.WhiteBalanceMode.INCANDESCENT))
        assertEquals(CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT, SingleCameraController.mapWhiteBalanceToAwbMode(CameraState.WhiteBalanceMode.FLUORESCENT))
    }

    @Test
    fun fpsSelectorPrefersFixedTargetRangeAndFallsBackSafely() {
        val ranges = listOf(15 to 30, 30 to 30, 30 to 60, 60 to 60)
        assertEquals(30 to 30, SingleCameraController.selectBestFpsPair(30, ranges))
        assertEquals(60 to 60, SingleCameraController.selectBestFpsPair(60, ranges))
        assertEquals(15 to 30, SingleCameraController.selectBestFpsPair(24, listOf(15 to 30, 30 to 60)))
    }
}
