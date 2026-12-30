/*
 * Licensed to Elasticsearch B.V. under one or more contributor
 * license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright
 * ownership. Elasticsearch B.V. licenses this file to you under
 * the Apache License, Version 2.0 (the "License"); you may
 * not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *	http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package co.elastic.otel.android.replay.internal.sink

import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.util.Base64
import co.elastic.otel.android.common.internal.logging.Elog
import co.elastic.otel.android.replay.ReplayConfiguration
import co.elastic.otel.android.replay.internal.capture.CapturedFrame
import co.elastic.otel.android.replay.internal.export.ReplayLogEmitter
import java.io.File
import java.util.UUID

/**
 * This class is internal and is hence not for public use. Its APIs are unstable and can change at
 * any time.
 *
 * Encodes masked frames into H.264 MP4 video segments using [CleanRoomH264Encoder] and emits
 * them as base64-encoded JSON envelopes over OTLP logs (`elastic.replay.format = "mp4/h264"`).
 * Requires API 26+; safely no-ops on API 23-25.
 */
internal class Mp4VideoSink(
    private val cacheDir: File,
    private val emitter: ReplayLogEmitter,
    private val config: ReplayConfiguration,
    private val encoderFactory: EncoderFactory = DefaultEncoderFactory,
    private val apiLevelProvider: () -> Int = { Build.VERSION.SDK_INT },
    private val scheduler: Handler? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val monotonicClockMs: () -> Long = clockMs,
) : ReplaySink {

    internal fun interface EncoderFactory {
        fun create(
            outputFile: File,
            width: Int,
            height: Int,
            frameRate: Int,
            bitRate: Int,
        ): VideoSegmentEncoder
    }

    override val format: String = ReplayLogEmitter.FORMAT_MP4_H264

    private val logger = Elog.getLogger()
    private var sessionId: String? = null
    private var segmentId: String = ""
    private var sequence: Long = 0L

    private var activeEncoder: VideoSegmentEncoder? = null
    private var activeInputWidth: Int = 0
    private var activeInputHeight: Int = 0
    private var videoStartMs: Long = 0L
    private var videoStartMonotonicMs: Long = 0L
    private var videoOpenMonotonicMs: Long = 0L
    private var lastFrameMonotonicMs: Long = 0L
    private var previousFramePtsUs: Long = -1L
    private var lastFramePtsUs: Long = -1L
    private var lastScreenName: String? = null
    private var lastFrameBitmap: Bitmap? = null
    private var encoderSeededFromStaticRotation: Boolean = false
    private var encoderRetryAttempts: Int = 0
    private var warnedApiFloor: Boolean = false

    private val rotationRunnable = Runnable { onSegmentTimerFired() }
    private val encoderRetryRunnable = Runnable { onEncoderRetryFired() }

    override fun startSegment(sessionId: String?, segmentId: String) {
        flush()
        this.sessionId = sessionId
        this.segmentId = segmentId
        this.sequence = 0L
    }

    override fun onFrame(frame: CapturedFrame) {
        try {
            if (apiLevelProvider() < Build.VERSION_CODES.O) {
                if (!warnedApiFloor) {
                    warnedApiFloor = true
                    logger.debug("MP4_VIDEO replay mode requires API 26+; no-op on API {}", apiLevelProvider())
                }
                return
            }
            if (segmentId.isEmpty()) {
                return
            }

            val width = frame.bitmap.width
            val height = frame.bitmap.height
            val frameMonotonicMs = frame.monotonicTimestampMs
            val current = activeEncoder
            if (current != null && (activeInputWidth != width || activeInputHeight != height)) {
                val retained = lastFrameBitmap
                if (retained != null && !retained.isRecycled && frameMonotonicMs > lastFrameMonotonicMs) {
                    val tailPtsUs = ((frameMonotonicMs - videoStartMonotonicMs).coerceAtLeast(0L)) * 1000L
                    encodeFrameTracked(current, retained, tailPtsUs)
                    encoderSeededFromStaticRotation = false
                    lastFrameMonotonicMs = frameMonotonicMs
                    finalizeActiveVideo()
                } else if (encoderSeededFromStaticRotation) {
                    discardActiveVideo()
                } else {
                    finalizeActiveVideo()
                }
            }

            val encoder = activeEncoder
                ?: openEncoder(width, height, frame.timestampMs, frameMonotonicMs)
                ?: run {
                    lastScreenName = frame.screenName
                    retainLastFrameBitmap(frame.bitmap)
                    scheduleEncoderRetry()
                    return
                }
            val ptsUs = ((frameMonotonicMs - videoStartMonotonicMs).coerceAtLeast(0L)) * 1000L
            encodeFrameTracked(encoder, frame.bitmap, ptsUs)
            encoderSeededFromStaticRotation = false
            lastFrameMonotonicMs = frameMonotonicMs
            lastScreenName = frame.screenName
            retainLastFrameBitmap(frame.bitmap)

            if (frameMonotonicMs - videoStartMonotonicMs >= config.segmentDurationMs) {
                val retained = lastFrameBitmap
                val canReseed = retained != null && !retained.isRecycled
                val nextStartEpochMs = videoStartMs + (frameMonotonicMs - videoStartMonotonicMs).coerceAtLeast(0L)
                finalizeActiveVideo(releaseRetainedBitmap = !canReseed)
                if (canReseed) {
                    reseedFromRetainedFrame(nextStartEpochMs, frameMonotonicMs)
                }
            }
        } catch (t: Throwable) {
            logger.debug("Failed to encode MP4 replay frame", t)
            discardActiveVideo(releaseRetainedBitmap = false, resetRetryState = false)
            lastScreenName = frame.screenName
            retainLastFrameBitmap(frame.bitmap)
            if (!scheduleEncoderRetry()) {
                releaseLastFrameBitmap()
            }
        } finally {
            frame.bitmap.recycle()
        }
    }

    override fun flush() {
        cancelPendingEncoderRetry(releaseRetained = activeEncoder == null)
        finalizeWithStaticTail(minimumDurationMs = null)
    }

    override fun close() {
        cancelPendingEncoderRetry(releaseRetained = activeEncoder == null)
        finalizeWithStaticTail(minimumDurationMs = null)
    }

    private fun onSegmentTimerFired() {
        finalizeWithStaticTail(
            minimumDurationMs = config.segmentDurationMs,
            reseedNextSegment = true,
        )
    }

    private fun finalizeWithStaticTail(
        minimumDurationMs: Long?,
        reseedNextSegment: Boolean = false,
    ) {
        val encoder = activeEncoder ?: return
        if (segmentId.isEmpty()) {
            discardActiveVideo()
            return
        }
        try {
            val elapsedMs = (monotonicClockMs() - videoOpenMonotonicMs).coerceAtLeast(0L)
            val targetDurationMs = if (minimumDurationMs != null) maxOf(elapsedMs, minimumDurationMs) else elapsedMs
            val targetMonotonicMs = videoStartMonotonicMs + targetDurationMs
            val retained = lastFrameBitmap
            val minDeltaMs = if (minimumDurationMs != null) 1L else MIN_STATIC_FLUSH_REPEAT_MS
            if (retained != null && !retained.isRecycled && targetMonotonicMs - lastFrameMonotonicMs >= minDeltaMs) {
                val ptsUs = targetDurationMs * 1000L
                encodeFrameTracked(encoder, retained, ptsUs)
                encoderSeededFromStaticRotation = false
                lastFrameMonotonicMs = targetMonotonicMs
            } else if (encoderSeededFromStaticRotation) {
                discardActiveVideo()
                return
            }
            val canReseed = reseedNextSegment && retained != null && !retained.isRecycled
            val nextStartEpochMs = videoStartMs + (lastFrameMonotonicMs - videoStartMonotonicMs).coerceAtLeast(0L)
            val nextStartMonotonicMs = lastFrameMonotonicMs
            finalizeActiveVideo(releaseRetainedBitmap = !canReseed)
            if (canReseed) {
                reseedFromRetainedFrame(nextStartEpochMs, nextStartMonotonicMs)
            }
        } catch (t: Throwable) {
            logger.debug("Failed to finalize static MP4 replay segment", t)
            if (reseedNextSegment && lastFrameBitmap?.isRecycled == false) {
                discardActiveVideo(releaseRetainedBitmap = false, resetRetryState = false)
                if (!scheduleEncoderRetry()) {
                    releaseLastFrameBitmap()
                }
            } else {
                discardActiveVideo()
            }
        }
    }

    private fun reseedFromRetainedFrame(startTimestampMs: Long, startMonotonicMs: Long) {
        val retained = lastFrameBitmap ?: return
        if (retained.isRecycled) {
            releaseLastFrameBitmap()
            return
        }
        val nextEncoder = openEncoder(retained.width, retained.height, startTimestampMs, startMonotonicMs)
        if (nextEncoder != null) {
            encodeFrameTracked(nextEncoder, retained, 0L)
            encoderSeededFromStaticRotation = true
        } else if (!scheduleEncoderRetry()) {
            releaseLastFrameBitmap()
        }
    }

    private fun scheduleEncoderRetry(): Boolean {
        val handler = scheduler ?: return false
        if (segmentId.isEmpty() || encoderRetryAttempts >= MAX_ENCODER_OPEN_RETRIES) {
            releaseLastFrameBitmap()
            return false
        }
        val delayMs = ENCODER_RETRY_BASE_DELAY_MS shl encoderRetryAttempts
        encoderRetryAttempts++
        handler.removeCallbacks(encoderRetryRunnable)
        if (!handler.postDelayed(encoderRetryRunnable, delayMs)) {
            releaseLastFrameBitmap()
            return false
        }
        return true
    }

    private fun cancelPendingEncoderRetry(releaseRetained: Boolean) {
        scheduler?.removeCallbacks(encoderRetryRunnable)
        encoderRetryAttempts = 0
        if (releaseRetained) {
            releaseLastFrameBitmap()
        }
    }

    private fun onEncoderRetryFired() {
        if (activeEncoder != null || segmentId.isEmpty()) {
            return
        }
        val retained = lastFrameBitmap
        if (retained == null || retained.isRecycled) {
            releaseLastFrameBitmap()
            return
        }
        val nextEncoder = openEncoder(retained.width, retained.height, clockMs(), monotonicClockMs())
        if (nextEncoder != null) {
            try {
                encodeFrameTracked(nextEncoder, retained, 0L)
                encoderSeededFromStaticRotation = true
            } catch (t: Throwable) {
                logger.debug("Failed to seed retried H.264 encoder", t)
                discardActiveVideo(releaseRetainedBitmap = false, resetRetryState = false)
                if (!scheduleEncoderRetry()) {
                    releaseLastFrameBitmap()
                }
            }
        } else {
            scheduleEncoderRetry()
        }
    }

    private fun retainLastFrameBitmap(source: Bitmap) {
        releaseLastFrameBitmap()
        lastFrameBitmap = try {
            source.copy(source.config ?: Bitmap.Config.ARGB_8888, false)
        } catch (_: Throwable) {
            null
        }
    }

    private fun releaseLastFrameBitmap() {
        lastFrameBitmap?.let { bmp ->
            if (!bmp.isRecycled) {
                bmp.recycle()
            }
        }
        lastFrameBitmap = null
    }

    private fun openEncoder(
        width: Int,
        height: Int,
        startTimestampMs: Long,
        startMonotonicMs: Long,
    ): VideoSegmentEncoder? {
        val dir = File(cacheDir, REPLAY_CACHE_SUBDIR)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        val outputFile = File(dir, "seg-${UUID.randomUUID()}.mp4")
        return try {
            val encoder = encoderFactory.create(
                outputFile = outputFile,
                width = width,
                height = height,
                frameRate = config.frameRate,
                bitRate = config.videoBitRate,
            )
            activeEncoder = encoder
            activeInputWidth = width
            activeInputHeight = height
            scheduler?.removeCallbacks(encoderRetryRunnable)
            videoStartMs = startTimestampMs
            videoStartMonotonicMs = startMonotonicMs
            videoOpenMonotonicMs = monotonicClockMs()
            lastFrameMonotonicMs = startMonotonicMs
            previousFramePtsUs = -1L
            lastFramePtsUs = -1L
            scheduler?.removeCallbacks(rotationRunnable)
            scheduler?.postDelayed(rotationRunnable, config.segmentDurationMs)
            encoder
        } catch (t: Throwable) {
            outputFile.delete()
            logger.debug("Unable to open H.264 encoder", t)
            null
        }
    }

    private fun encodeFrameTracked(
        encoder: VideoSegmentEncoder,
        bitmap: Bitmap,
        ptsUs: Long,
    ) {
        encoder.encodeFrame(bitmap, ptsUs)
        encoderRetryAttempts = 0
        previousFramePtsUs = lastFramePtsUs
        lastFramePtsUs = ptsUs
    }

    /**
     * AOSP MediaMuxer (MPEG4Writer) derives the final sample's stts duration by repeating the
     * penultimate inter-frame delta. On sparse segments (e.g. a 15 s static gap before the tail
     * frame), that doubles the container duration (~30 s). Appending a short closing repeat frame
     * bounds the final sample duration to [TAIL_CLOSER_DELTA_US].
     */
    private fun appendTailCloserIfSparse(encoder: VideoSegmentEncoder) {
        if (previousFramePtsUs < 0L || lastFramePtsUs < 0L) {
            return
        }
        val maxFinalSampleDeltaUs = 1_000_000L / config.frameRate.coerceAtLeast(1)
        if (lastFramePtsUs - previousFramePtsUs <= maxFinalSampleDeltaUs) {
            return
        }
        val retained = lastFrameBitmap
        if (retained != null && !retained.isRecycled) {
            encodeFrameTracked(encoder, retained, lastFramePtsUs + TAIL_CLOSER_DELTA_US)
        }
    }

    private fun finalizeActiveVideo(releaseRetainedBitmap: Boolean = true) {
        scheduler?.removeCallbacks(rotationRunnable)
        encoderSeededFromStaticRotation = false
        val encoder = activeEncoder
        if (encoder == null) {
            previousFramePtsUs = -1L
            lastFramePtsUs = -1L
            if (releaseRetainedBitmap) {
                releaseLastFrameBitmap()
            }
            return
        }
        activeEncoder = null
        activeInputWidth = 0
        activeInputHeight = 0
        val outputFile = encoder.outputFile
        val startMs = videoStartMs
        val endMs = startMs + (lastFrameMonotonicMs - videoStartMonotonicMs).coerceAtLeast(0L)
        val screenName = lastScreenName
        val currentSegmentId = segmentId
        try {
            appendTailCloserIfSparse(encoder)
            val finished = encoder.finish()
            if (!finished || currentSegmentId.isEmpty() || !outputFile.exists()) {
                return
            }
            val bytes = outputFile.readBytes()
            if (bytes.isEmpty()) {
                return
            }
            val base64Mp4 = Base64.encodeToString(bytes, Base64.NO_WRAP)
            val body = buildVideoEnvelopeJson(
                startTimestampMs = startMs,
                endTimestampMs = endMs,
                width = encoder.width,
                height = encoder.height,
                frameCount = encoder.frameCount,
                base64Data = base64Mp4,
                codecs = encoder.codecString,
            )
            emitter.emitEvent(
                sessionId = sessionId,
                segmentId = currentSegmentId,
                sequence = sequence++,
                eventType = VIDEO_EVENT_TYPE,
                format = format,
                screenName = screenName,
                body = body,
                timestampMs = startMs,
            )
        } catch (t: Throwable) {
            logger.debug("Failed to emit MP4 replay segment", t)
        } finally {
            try {
                encoder.close()
            } catch (_: Throwable) {
                // Best-effort cleanup if appendTailCloserIfSparse threw before finish().
            }
            previousFramePtsUs = -1L
            lastFramePtsUs = -1L
            if (releaseRetainedBitmap) {
                releaseLastFrameBitmap()
            }
            outputFile.delete()
        }
    }

    private fun discardActiveVideo(
        releaseRetainedBitmap: Boolean = true,
        resetRetryState: Boolean = true,
    ) {
        scheduler?.removeCallbacks(rotationRunnable)
        if (resetRetryState) {
            scheduler?.removeCallbacks(encoderRetryRunnable)
            encoderRetryAttempts = 0
        }
        encoderSeededFromStaticRotation = false
        activeInputWidth = 0
        activeInputHeight = 0
        previousFramePtsUs = -1L
        lastFramePtsUs = -1L
        if (releaseRetainedBitmap) {
            releaseLastFrameBitmap()
        }
        val encoder = activeEncoder ?: return
        activeEncoder = null
        try {
            encoder.close()
        } catch (_: Throwable) {
            // Best-effort cleanup.
        } finally {
            encoder.outputFile.delete()
        }
    }

    private object DefaultEncoderFactory : EncoderFactory {
        override fun create(
            outputFile: File,
            width: Int,
            height: Int,
            frameRate: Int,
            bitRate: Int,
        ): VideoSegmentEncoder {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                throw UnsupportedOperationException("MP4_VIDEO requires API 26+")
            }
            return CleanRoomH264Encoder(
                outputFile = outputFile,
                requestedWidth = width,
                requestedHeight = height,
                frameRate = frameRate,
                requestedBitRate = bitRate,
            )
        }
    }

    companion object {
        const val VIDEO_EVENT_TYPE = 5L
        private const val REPLAY_CACHE_SUBDIR = "elastic-replay"
        private const val MIN_STATIC_FLUSH_REPEAT_MS = 250L
        internal const val TAIL_CLOSER_DELTA_US = 10_000L
        internal const val MAX_ENCODER_OPEN_RETRIES = 3
        internal const val ENCODER_RETRY_BASE_DELAY_MS = 1_000L

        internal fun buildVideoEnvelopeJson(
            startTimestampMs: Long,
            endTimestampMs: Long,
            width: Int,
            height: Int,
            frameCount: Int,
            base64Data: String,
            codecs: String = CleanRoomH264Encoder.DEFAULT_AVC_CODEC,
        ): String {
            return "{\"type\":$VIDEO_EVENT_TYPE,\"timestamp\":$startTimestampMs," +
                "\"data\":{\"tag\":\"video\",\"payload\":{" +
                "\"mime\":\"video/mp4\",\"codecs\":\"$codecs\"," +
                "\"width\":$width,\"height\":$height," +
                "\"startTimestamp\":$startTimestampMs,\"endTimestamp\":$endTimestampMs," +
                "\"frameCount\":$frameCount,\"data\":\"$base64Data\"}}}"
        }
    }
}
