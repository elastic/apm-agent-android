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
import android.graphics.Color
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.view.Surface
import androidx.annotation.RequiresApi
import co.elastic.otel.android.common.internal.logging.Elog
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.util.LinkedList
import java.util.Locale

/**
 * This class is internal and is hence not for public use. Its APIs are unstable and can change at
 * any time.
 */
internal interface VideoSegmentEncoder : Closeable {
    val width: Int
    val height: Int
    val frameCount: Int
    val outputFile: File
    val codecString: String
        get() = CleanRoomH264Encoder.DEFAULT_AVC_CODEC

    fun encodeFrame(bitmap: Bitmap, presentationTimeUs: Long)

    fun finish(): Boolean
}

/**
 * This class is internal and is hence not for public use. Its APIs are unstable and can change at
 * any time.
 *
 * Clean-room AOSP `MediaCodec` + `MediaMuxer` H.264 MP4 encoder with defensive OEM workarounds:
 * - Prefers software AVC when `c2.exynos` is present (avoids Exynos native encoder crashes).
 * - Falls back to `Surface.lockCanvas` on Xiaomi/Motorola/Unisoc/Spreadtrum/emulator devices.
 * - Clamps bitrate to the codec's advertised `videoCapabilities.bitrateRange`.
 * - Bounds EOS drain iterations so `finish()` can never hang.
 */
@RequiresApi(Build.VERSION_CODES.O)
internal class CleanRoomH264Encoder(
    override val outputFile: File,
    requestedWidth: Int,
    requestedHeight: Int,
    private val frameRate: Int,
    requestedBitRate: Int,
) : VideoSegmentEncoder {

    private val logger = Elog.getLogger()

    override val width: Int
    override val height: Int
    override var frameCount: Int = 0
        private set
    override var codecString: String = DEFAULT_AVC_CODEC
        private set
    private var codecStringResolved: Boolean = false

    private val codec: MediaCodec
    private val inputSurface: Surface
    private val muxer: MediaMuxer
    private val bufferInfo = MediaCodec.BufferInfo()
    private val ptsMapper = PresentationTimeMapper()
    private val useSoftwareCanvas: Boolean = shouldUseSoftwareCanvas()
    private var muxerTrackIndex: Int = -1
    private var muxerStarted: Boolean = false
    private var muxerStopped: Boolean = false
    private var closed: Boolean = false

    init {
        val selectedCodecName = selectEncoderName()
        codec = if (selectedCodecName != null) {
            MediaCodec.createByCodecName(selectedCodecName)
        } else {
            MediaCodec.createEncoderByType(MIME_TYPE_AVC)
        }

        var createdSurface: Surface? = null
        var codecStarted = false
        try {
            val videoCaps = try {
                codec.codecInfo.getCapabilitiesForType(MIME_TYPE_AVC).videoCapabilities
            } catch (_: Throwable) {
                null
            }
            val (negotiatedWidth, negotiatedHeight) = negotiateDimensions(
                requestedWidth = requestedWidth,
                requestedHeight = requestedHeight,
                capabilities = videoCaps,
            )
            width = negotiatedWidth
            height = negotiatedHeight

            val clampedBitRate = clampBitRate(codec, requestedBitRate)
            val format = MediaFormat.createVideoFormat(MIME_TYPE_AVC, width, height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                )
                setInteger(MediaFormat.KEY_BIT_RATE, clampedBitRate)
                setInteger(MediaFormat.KEY_FRAME_RATE, frameRate.coerceAtLeast(1))
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL_SECONDS)
                applyQualityTuning(this, Build.VERSION.SDK_INT, supportsVbr(codec))
            }

            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            createdSurface = codec.createInputSurface()
            inputSurface = createdSurface
            codec.start()
            codecStarted = true
            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        } catch (t: Throwable) {
            safeReleasePartial(createdSurface, codecStarted)
            throw t
        }
    }

    override fun encodeFrame(bitmap: Bitmap, presentationTimeUs: Long) {
        if (closed) {
            return
        }
        val canvas = if (useSoftwareCanvas) {
            inputSurface.lockCanvas(null)
        } else {
            inputSurface.lockHardwareCanvas()
        }
        try {
            canvas.drawColor(Color.BLACK)
            val dst = Rect(0, 0, width, height)
            canvas.drawBitmap(bitmap, null, dst, null)
            ptsMapper.enqueue(presentationTimeUs)
        } finally {
            inputSurface.unlockCanvasAndPost(canvas)
        }
        frameCount++
        drainOutput(endOfStream = false)
    }

    override fun finish(): Boolean {
        if (closed) {
            return false
        }
        return try {
            if (frameCount == 0) {
                return false
            }
            codec.signalEndOfInputStream()
            val reachedEos = drainOutput(endOfStream = true)
            finalizeMuxerOutput(
                reachedEos = reachedEos,
                muxerStarted = muxerStarted,
                stopMuxer = {
                    muxerStopped = true
                    muxer.stop()
                },
                isOutputFileValid = { outputFile.exists() && outputFile.length() > 0L },
            )
        } catch (t: Throwable) {
            logger.debug("H.264 segment finish failed", t)
            false
        } finally {
            close()
        }
    }

    override fun close() {
        if (closed) {
            return
        }
        closed = true
        try {
            inputSurface.release()
        } catch (_: Throwable) {
            // Best-effort cleanup.
        }
        try {
            codec.stop()
        } catch (_: Throwable) {
            // Codec may already be stopped or errored.
        }
        try {
            codec.release()
        } catch (_: Throwable) {
            // Best-effort cleanup.
        }
        try {
            if (muxerStarted && !muxerStopped) {
                muxer.stop()
                muxerStopped = true
            }
        } catch (_: Throwable) {
            // Muxer may fail if no frames were muxed or stop already failed.
        }
        try {
            muxer.release()
        } catch (_: Throwable) {
            // Best-effort cleanup.
        }
    }

    private fun drainOutput(endOfStream: Boolean): Boolean {
        val timeoutUs = if (endOfStream) EOS_DRAIN_TIMEOUT_US else FRAME_DRAIN_TIMEOUT_US
        return drainOutputLoop(
            endOfStream = endOfStream,
            dequeueNext = { codec.dequeueOutputBuffer(bufferInfo, timeoutUs) },
            onFormatChanged = {
                if (!muxerStarted) {
                    val outputFormat = codec.outputFormat
                    parseAvcCodecString(outputFormat)?.let {
                        codecString = it
                        codecStringResolved = true
                    }
                    muxerTrackIndex = muxer.addTrack(outputFormat)
                    muxer.start()
                    muxerStarted = true
                }
            },
            onOutputBuffer = { outputIndex ->
                val encodedData = codec.getOutputBuffer(outputIndex)
                val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                if (isConfig && encodedData != null && bufferInfo.size > 0 && !codecStringResolved) {
                    val dup = encodedData.duplicate()
                    dup.position(bufferInfo.offset)
                    dup.limit(bufferInfo.offset + bufferInfo.size)
                    parseAvcCodecString(dup)?.let {
                        codecString = it
                        codecStringResolved = true
                    }
                }
                if (encodedData != null && bufferInfo.size > 0 && !isConfig && muxerStarted) {
                    encodedData.position(bufferInfo.offset)
                    encodedData.limit(bufferInfo.offset + bufferInfo.size)
                    bufferInfo.presentationTimeUs = ptsMapper.nextOutputPtsUs(bufferInfo.presentationTimeUs)
                    muxer.writeSampleData(muxerTrackIndex, encodedData, bufferInfo)
                }
                val sawEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                codec.releaseOutputBuffer(outputIndex, false)
                sawEos
            },
        )
    }

    private fun safeReleasePartial(surface: Surface?, codecStarted: Boolean) {
        releasePartialResources(
            releaseSurface = if (surface != null) ({ surface.release() }) else null,
            codecStarted = codecStarted,
            stopCodec = { codec.stop() },
            releaseCodec = { codec.release() },
        )
    }

    internal class PresentationTimeMapper {
        private val pendingPtsUs = LinkedList<Long>()
        private var lastMuxedPtsUs: Long = -1L

        fun enqueue(presentationTimeUs: Long) {
            pendingPtsUs.addLast(presentationTimeUs.coerceAtLeast(0L))
        }

        fun nextOutputPtsUs(fallbackPtsUs: Long): Long {
            val candidate = if (pendingPtsUs.isNotEmpty()) {
                pendingPtsUs.removeFirst()
            } else {
                fallbackPtsUs.coerceAtLeast(0L)
            }
            val monotonic = if (lastMuxedPtsUs >= 0L && candidate <= lastMuxedPtsUs) {
                lastMuxedPtsUs + 1L
            } else {
                candidate
            }
            lastMuxedPtsUs = monotonic
            return monotonic
        }
    }

    companion object {
        const val MIME_TYPE_AVC = MediaFormat.MIMETYPE_VIDEO_AVC
        internal const val DEFAULT_AVC_CODEC = "avc1.42E01E"
        private const val I_FRAME_INTERVAL_SECONDS = 5
        private const val FRAME_DRAIN_TIMEOUT_US = 10_000L
        private const val EOS_DRAIN_TIMEOUT_US = 100_000L
        private const val MAX_FRAME_DRAIN_ITERATIONS = 8
        private const val MAX_EOS_DRAIN_ITERATIONS = 10
        private const val MAX_EOS_TOTAL_ITERATIONS = 128

        internal fun parseAvcCodecString(format: MediaFormat?): String? {
            if (format == null) {
                return null
            }
            val csd0 = try {
                format.getByteBuffer("csd-0")
            } catch (_: Throwable) {
                null
            }
            return parseAvcCodecString(csd0)
        }

        internal fun parseAvcCodecString(buffer: ByteBuffer?): String? {
            if (buffer == null || !buffer.hasRemaining()) {
                return null
            }
            val dup = buffer.duplicate()
            val bytes = ByteArray(dup.remaining())
            dup.get(bytes)

            // Scan Annex-B NAL units for SPS (type 7): profile_idc, constraint_set_flags, level_idc.
            var i = 0
            while (i + 3 < bytes.size) {
                val nalStart = when {
                    bytes[i] == 0.toByte() && bytes[i + 1] == 0.toByte() && bytes[i + 2] == 1.toByte() -> i + 3
                    i + 4 < bytes.size &&
                        bytes[i] == 0.toByte() &&
                        bytes[i + 1] == 0.toByte() &&
                        bytes[i + 2] == 0.toByte() &&
                        bytes[i + 3] == 1.toByte() -> i + 4
                    else -> -1
                }
                if (nalStart >= 0) {
                    if (nalStart + 3 < bytes.size && (bytes[nalStart].toInt() and 0x1F) == 7) {
                        return formatAvcCodec(
                            bytes[nalStart + 1],
                            bytes[nalStart + 2],
                            bytes[nalStart + 3],
                        )
                    }
                    i = nalStart
                } else {
                    i++
                }
            }

            // Fallback: ISO/IEC 14496-15 AVCDecoderConfigurationRecord (avcC).
            if (bytes.size >= 5 && bytes[0] == 1.toByte() && (bytes[4].toInt() and 0xFC) == 0xFC) {
                return formatAvcCodec(bytes[1], bytes[2], bytes[3])
            }
            return null
        }

        private fun formatAvcCodec(profile: Byte, constraints: Byte, level: Byte): String {
            return String.format(
                Locale.US,
                "avc1.%02X%02X%02X",
                profile.toInt() and 0xFF,
                constraints.toInt() and 0xFF,
                level.toInt() and 0xFF,
            )
        }

        internal fun finalizeMuxerOutput(
            reachedEos: Boolean,
            muxerStarted: Boolean,
            stopMuxer: () -> Unit,
            isOutputFileValid: () -> Boolean,
        ): Boolean {
            if (!reachedEos || !muxerStarted) {
                return false
            }
            stopMuxer()
            return isOutputFileValid()
        }

        internal fun releasePartialResources(
            releaseSurface: (() -> Unit)?,
            codecStarted: Boolean,
            stopCodec: () -> Unit,
            releaseCodec: () -> Unit,
        ) {
            if (releaseSurface != null) {
                try {
                    releaseSurface()
                } catch (_: Throwable) {
                    // Ignore during init failure cleanup.
                }
            }
            if (codecStarted) {
                try {
                    stopCodec()
                } catch (_: Throwable) {
                    // Ignore during init failure cleanup.
                }
            }
            try {
                releaseCodec()
            } catch (_: Throwable) {
                // Ignore during init failure cleanup.
            }
        }

        internal fun drainOutputLoop(
            endOfStream: Boolean,
            dequeueNext: () -> Int,
            onFormatChanged: () -> Unit,
            onOutputBuffer: (Int) -> Boolean,
        ): Boolean {
            var stallIterations = 0
            var totalIterations = 0
            val maxStallIterations = if (endOfStream) MAX_EOS_DRAIN_ITERATIONS else MAX_FRAME_DRAIN_ITERATIONS
            val maxTotalIterations = if (endOfStream) MAX_EOS_TOTAL_ITERATIONS else MAX_FRAME_DRAIN_ITERATIONS

            while (stallIterations < maxStallIterations && totalIterations < maxTotalIterations) {
                totalIterations++
                val outputIndex = dequeueNext()
                when {
                    outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (!endOfStream) {
                            return false
                        }
                        stallIterations++
                    }
                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        onFormatChanged()
                    }
                    outputIndex >= 0 -> {
                        if (onOutputBuffer(outputIndex)) {
                            return true
                        }
                    }
                    else -> stallIterations++
                }
            }
            return false
        }

        // Bounded QP limits for API 31+ so Android 14's MediaCodec quality shaper respects
        // low-bitrate replay targets instead of overriding bitrate to ~1.5 Mbps.
        internal const val KEY_VIDEO_QP_I_MIN = "video-qp-i-min"
        internal const val KEY_VIDEO_QP_I_MAX = "video-qp-i-max"
        internal const val KEY_VIDEO_QP_P_MIN = "video-qp-p-min"
        internal const val KEY_VIDEO_QP_P_MAX = "video-qp-p-max"
        internal const val DEFAULT_QP_I_MIN = 28
        internal const val DEFAULT_QP_I_MAX = 45
        internal const val DEFAULT_QP_P_MIN = 30
        internal const val DEFAULT_QP_P_MAX = 48

        internal fun supportsVbr(codec: MediaCodec): Boolean {
            return try {
                codec.codecInfo
                    .getCapabilitiesForType(MIME_TYPE_AVC)
                    .encoderCapabilities
                    ?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR) == true
            } catch (_: Throwable) {
                false
            }
        }

        internal fun applyQualityTuning(
            format: MediaFormat,
            apiLevel: Int,
            vbrSupported: Boolean,
        ) {
            if (vbrSupported) {
                format.setInteger(
                    MediaFormat.KEY_BITRATE_MODE,
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
                )
            }
            if (apiLevel >= Build.VERSION_CODES.S) {
                format.setInteger(KEY_VIDEO_QP_I_MIN, DEFAULT_QP_I_MIN)
                format.setInteger(KEY_VIDEO_QP_I_MAX, DEFAULT_QP_I_MAX)
                format.setInteger(KEY_VIDEO_QP_P_MIN, DEFAULT_QP_P_MIN)
                format.setInteger(KEY_VIDEO_QP_P_MAX, DEFAULT_QP_P_MAX)
            }
        }

        internal fun alignEven(dimension: Int): Int {
            val clamped = dimension.coerceAtLeast(16)
            return if (clamped % 2 == 0) clamped else clamped + 1
        }

        internal fun negotiateDimensions(
            requestedWidth: Int,
            requestedHeight: Int,
            capabilities: MediaCodecInfo.VideoCapabilities?,
        ): Pair<Int, Int> {
            if (capabilities == null) {
                return alignEven(requestedWidth) to alignEven(requestedHeight)
            }
            return try {
                negotiateDimensions(
                    requestedWidth = requestedWidth,
                    requestedHeight = requestedHeight,
                    widthAlignment = capabilities.widthAlignment,
                    heightAlignment = capabilities.heightAlignment,
                    minWidth = capabilities.supportedWidths.lower,
                    maxWidth = capabilities.supportedWidths.upper,
                    minHeight = capabilities.supportedHeights.lower,
                    maxHeight = capabilities.supportedHeights.upper,
                    isSizeSupported = { w, h -> capabilities.isSizeSupported(w, h) },
                )
            } catch (_: Throwable) {
                alignEven(requestedWidth) to alignEven(requestedHeight)
            }
        }

        internal fun negotiateDimensions(
            requestedWidth: Int,
            requestedHeight: Int,
            widthAlignment: Int,
            heightAlignment: Int,
            minWidth: Int,
            maxWidth: Int,
            minHeight: Int,
            maxHeight: Int,
            isSizeSupported: (Int, Int) -> Boolean,
        ): Pair<Int, Int> {
            val wAlign = maxOf(2, widthAlignment)
            val hAlign = maxOf(2, heightAlignment)
            val alignedMinW = alignUp(minWidth.coerceAtLeast(16), wAlign)
            val alignedMaxW = alignDown(maxWidth.coerceAtLeast(alignedMinW), wAlign).coerceAtLeast(alignedMinW)
            val alignedMinH = alignUp(minHeight.coerceAtLeast(16), hAlign)
            val alignedMaxH = alignDown(maxHeight.coerceAtLeast(alignedMinH), hAlign).coerceAtLeast(alignedMinH)

            val targetW = alignNearestInRange(requestedWidth, wAlign, alignedMinW, alignedMaxW)
            val targetH = alignNearestInRange(requestedHeight, hAlign, alignedMinH, alignedMaxH)
            if (isSizeSupported(targetW, targetH)) {
                return targetW to targetH
            }

            val baseW = targetW.toDouble()
            val baseH = targetH.toDouble()
            var scale = 0.9
            while (scale >= 0.25) {
                val candidateW = alignDown((baseW * scale).toInt(), wAlign)
                    .coerceIn(alignedMinW, alignedMaxW)
                val candidateH = alignDown((baseH * scale).toInt(), hAlign)
                    .coerceIn(alignedMinH, alignedMaxH)
                if (isSizeSupported(candidateW, candidateH)) {
                    return candidateW to candidateH
                }
                scale -= 0.1
            }
            if (isSizeSupported(alignedMinW, alignedMinH)) {
                return alignedMinW to alignedMinH
            }
            return targetW to targetH
        }

        private fun alignUp(value: Int, alignment: Int): Int {
            val rem = value % alignment
            return if (rem == 0) value else value + (alignment - rem)
        }

        private fun alignDown(value: Int, alignment: Int): Int {
            val rem = value % alignment
            return if (rem == 0) value else value - rem
        }

        private fun alignNearestInRange(value: Int, alignment: Int, minAligned: Int, maxAligned: Int): Int {
            val clamped = value.coerceIn(minAligned, maxAligned)
            val down = alignDown(clamped, alignment).coerceAtLeast(minAligned)
            val up = alignUp(clamped, alignment).coerceAtMost(maxAligned)
            return if (clamped - down <= up - clamped) down else up
        }

        internal fun clampBitRate(codec: MediaCodec, requestedBitRate: Int): Int {
            return try {
                val range = codec.codecInfo
                    .getCapabilitiesForType(MIME_TYPE_AVC)
                    .videoCapabilities
                    ?.bitrateRange
                range?.clamp(requestedBitRate) ?: requestedBitRate.coerceAtLeast(32_000)
            } catch (_: Throwable) {
                requestedBitRate.coerceAtLeast(32_000)
            }
        }

        internal fun selectEncoderName(): String? {
            return try {
                val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                val avcEncoders = infos.filter { info ->
                    info.isEncoder && info.supportedTypes.any { it.equals(MIME_TYPE_AVC, ignoreCase = true) }
                }.map { it.name }
                pickEncoderFromNames(avcEncoders)
            } catch (_: Throwable) {
                null
            }
        }

        /**
         * Selects a software H.264 encoder when `c2.exynos` is present on the device to avoid
         * known Samsung Exynos hardware encoder SIGSEGV crashes. Returns `null` to use default.
         */
        internal fun pickEncoderFromNames(encoderNames: List<String>): String? {
            val hasExynos = encoderNames.any { it.lowercase(Locale.US).startsWith("c2.exynos") }
            if (!hasExynos) {
                return null
            }
            return encoderNames.firstOrNull {
                it.equals("c2.android.avc.encoder", ignoreCase = true)
            } ?: encoderNames.firstOrNull {
                it.equals("OMX.google.h264.encoder", ignoreCase = true)
            }
        }

        internal fun shouldUseSoftwareCanvas(
            manufacturer: String = Build.MANUFACTURER.orEmpty(),
            brand: String = Build.BRAND.orEmpty(),
            model: String = Build.MODEL.orEmpty(),
            hardware: String = Build.HARDWARE.orEmpty(),
            fingerprint: String = Build.FINGERPRINT.orEmpty(),
        ): Boolean {
            val mfg = manufacturer.lowercase(Locale.US)
            val br = brand.lowercase(Locale.US)
            val mdl = model.lowercase(Locale.US)
            val hw = hardware.lowercase(Locale.US)
            val fp = fingerprint.lowercase(Locale.US)

            if (mfg.contains("xiaomi") || br.contains("xiaomi") || br.contains("redmi") || br.contains("poco")) {
                return true
            }
            if (mfg.contains("motorola") || br.contains("motorola")) {
                return true
            }
            if (hw.contains("unisoc") || hw.contains("spreadtrum") || hw.startsWith("ums") || hw.startsWith("sp9")) {
                return true
            }
            if (hw.contains("goldfish") || hw.contains("ranchu") ||
                fp.contains("generic") || fp.contains("emulator") ||
                mdl.contains("emulator") || mdl.contains("sdk_gphone")
            ) {
                return true
            }
            return false
        }
    }
}
