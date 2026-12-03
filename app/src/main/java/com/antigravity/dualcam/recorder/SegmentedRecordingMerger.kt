package com.antigravity.dualcam.recorder

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer

/**
 * High-speed lossless MP4 segment stitcher.
 * Merges video segments created during camera flip while recording into a single continuous file.
 */
object SegmentedRecordingMerger {
    private const val TAG = "SegmentedMerger"

    fun moveOrCopyFile(source: File, dest: File): Boolean {
        if (!source.exists() || source.length() == 0L) return false
        if (source.absolutePath == dest.absolutePath) return true
        if (dest.exists()) dest.delete()
        if (source.renameTo(dest)) return true
        return try {
            source.copyTo(dest, overwrite = true)
            source.delete()
            true
        } catch (e: Exception) {
            Log.e(TAG, "moveOrCopyFile failed: ${e.message}", e)
            false
        }
    }

    /**
     * Normalizes per-segment presentation timestamps relative to segment start so
     * sequential MediaMuxer writes stay strictly monotonic across stitched segments.
     */
    fun computeNormalizedPtsUs(rawPtsUs: Long, segmentBasePtsUs: Long, offsetUs: Long, lastWrittenPtsUs: Long): Long {
        val shifted = maxOf(0L, rawPtsUs - segmentBasePtsUs) + offsetUs
        return if (lastWrittenPtsUs >= 0L && shifted <= lastWrittenPtsUs) lastWrittenPtsUs + 1L else shifted
    }

    suspend fun mergeSegments(
        segmentFiles: List<File>,
        outputFile: File
    ): Boolean = withContext(Dispatchers.IO) {
        val validSegments = segmentFiles.filter { it.exists() && it.length() > 0L }
        if (validSegments.isEmpty()) return@withContext false
        if (validSegments.size == 1) {
            return@withContext moveOrCopyFile(validSegments[0], outputFile)
        }

        var muxer: MediaMuxer? = null
        try {
            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            // 1. Identify primary video & audio tracks from first segment
            val firstExtractor = MediaExtractor().apply { setDataSource(validSegments[0].absolutePath) }
            var videoTrackIndexInSource = -1
            var audioTrackIndexInSource = -1
            var videoFormat: MediaFormat? = null
            var audioFormat: MediaFormat? = null

            for (i in 0 until firstExtractor.trackCount) {
                val format = firstExtractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("video/") && videoTrackIndexInSource == -1) {
                    videoTrackIndexInSource = i
                    videoFormat = format
                } else if (mime.startsWith("audio/") && audioTrackIndexInSource == -1) {
                    audioTrackIndexInSource = i
                    audioFormat = format
                }
            }
            firstExtractor.release()

            if (videoFormat == null) {
                Log.e(TAG, "No video track found in first segment")
                return@withContext false
            }

            if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                muxer.setOrientationHint(videoFormat.getInteger(MediaFormat.KEY_ROTATION))
            }

            val muxerVideoTrack = muxer.addTrack(videoFormat)
            val muxerAudioTrack = if (audioFormat != null) muxer.addTrack(audioFormat) else -1

            muxer.start()

            val buffer = ByteBuffer.allocate(2 * 1024 * 1024) // 2MB buffer
            val bufferInfo = MediaCodec.BufferInfo()

            var videoPtsOffsetUs = 0L
            var audioPtsOffsetUs = 0L
            var lastWrittenVideoPts = -1L
            var lastWrittenAudioPts = -1L

            for (segment in validSegments) {
                val extractor = MediaExtractor().apply { setDataSource(segment.absolutePath) }
                var segVideoIndex = -1
                var segAudioIndex = -1

                for (i in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(i)
                    val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
                    if (mime.startsWith("video/") && segVideoIndex == -1) segVideoIndex = i
                    if (mime.startsWith("audio/") && segAudioIndex == -1) segAudioIndex = i
                }

                // Append Video Track with 0-based normalized monotonic timestamps
                var segVideoBasePts = -1L
                var maxSegVideoDurationUs = 0L
                if (segVideoIndex != -1) {
                    extractor.selectTrack(segVideoIndex)
                    while (true) {
                        val sampleSize = extractor.readSampleData(buffer, 0)
                        if (sampleSize < 0) break

                        val rawPts = extractor.sampleTime
                        if (rawPts < 0) {
                            extractor.advance()
                            continue
                        }
                        if (segVideoBasePts < 0) segVideoBasePts = rawPts
                        val relPts = maxOf(0L, rawPts - segVideoBasePts)
                        maxSegVideoDurationUs = maxOf(maxSegVideoDurationUs, relPts)

                        val writePts = computeNormalizedPtsUs(rawPts, segVideoBasePts, videoPtsOffsetUs, lastWrittenVideoPts)
                        lastWrittenVideoPts = writePts

                        bufferInfo.offset = 0
                        bufferInfo.size = sampleSize
                        bufferInfo.presentationTimeUs = writePts
                        bufferInfo.flags = extractor.sampleFlags

                        muxer.writeSampleData(muxerVideoTrack, buffer, bufferInfo)
                        extractor.advance()
                    }
                    extractor.unselectTrack(segVideoIndex)
                }

                // Append Audio Track with 0-based normalized monotonic timestamps
                var segAudioBasePts = -1L
                var maxSegAudioDurationUs = 0L
                if (segAudioIndex != -1 && muxerAudioTrack != -1) {
                    extractor.selectTrack(segAudioIndex)
                    while (true) {
                        val sampleSize = extractor.readSampleData(buffer, 0)
                        if (sampleSize < 0) break

                        val rawPts = extractor.sampleTime
                        if (rawPts < 0) {
                            extractor.advance()
                            continue
                        }
                        if (segAudioBasePts < 0) segAudioBasePts = rawPts
                        val relPts = maxOf(0L, rawPts - segAudioBasePts)
                        maxSegAudioDurationUs = maxOf(maxSegAudioDurationUs, relPts)

                        val writePts = computeNormalizedPtsUs(rawPts, segAudioBasePts, audioPtsOffsetUs, lastWrittenAudioPts)
                        lastWrittenAudioPts = writePts

                        bufferInfo.offset = 0
                        bufferInfo.size = sampleSize
                        bufferInfo.presentationTimeUs = writePts
                        bufferInfo.flags = extractor.sampleFlags

                        muxer.writeSampleData(muxerAudioTrack, buffer, bufferInfo)
                        extractor.advance()
                    }
                    extractor.unselectTrack(segAudioIndex)
                }

                extractor.release()

                videoPtsOffsetUs = maxOf(videoPtsOffsetUs + maxSegVideoDurationUs + 33_333L, lastWrittenVideoPts + 33_333L)
                audioPtsOffsetUs = maxOf(audioPtsOffsetUs + maxSegAudioDurationUs + 20_000L, lastWrittenAudioPts + 20_000L)
            }

            muxer.stop()
            muxer.release()

            // Delete temporary segments on successful merge
            validSegments.forEach { it.delete() }
            Log.i(TAG, "Successfully merged ${validSegments.size} segments into ${outputFile.name}")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to merge video segments: ${e.message}", e)
            try { muxer?.release() } catch (_: Exception) {}
            false
        }
    }
}
