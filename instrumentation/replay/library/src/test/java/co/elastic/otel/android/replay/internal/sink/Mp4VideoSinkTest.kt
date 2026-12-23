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
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Handler
import android.os.Looper
import android.util.Base64
import co.elastic.otel.android.replay.ReplayConfiguration
import co.elastic.otel.android.replay.internal.capture.CapturedFrame
import co.elastic.otel.android.replay.internal.export.ReplayLogEmitter
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.logs.SdkLoggerProvider
import io.opentelemetry.sdk.logs.export.SimpleLogRecordProcessor
import io.opentelemetry.sdk.testing.exporter.InMemoryLogRecordExporter
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.assertj.core.api.Assertions.assertThat
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class Mp4VideoSinkTest {

    private class FakeVideoSegmentEncoder(
        override val outputFile: File,
        override val width: Int,
        override val height: Int,
    ) : VideoSegmentEncoder {
        override var frameCount: Int = 0
            private set
        var closed: Boolean = false
            private set
        val recordedPtsUs = mutableListOf<Long>()

        override fun encodeFrame(bitmap: Bitmap, presentationTimeUs: Long) {
            recordedPtsUs.add(presentationTimeUs)
            frameCount++
        }

        override fun finish(): Boolean {
            outputFile.writeBytes("FAKE_MP4_BYTES_$frameCount".toByteArray())
            closed = true
            return true
        }

        override fun close() {
            closed = true
        }
    }

    @Test
    fun `OEM workarounds pick software AVC over Exynos and software canvas on affected devices`() {
        assertThat(
            CleanRoomH264Encoder.pickEncoderFromNames(
                listOf("c2.exynos.h264.encoder", "c2.android.avc.encoder"),
            ),
        ).isEqualTo("c2.android.avc.encoder")

        assertThat(
            CleanRoomH264Encoder.pickEncoderFromNames(
                listOf("c2.exynos.h264.encoder", "OMX.google.h264.encoder"),
            ),
        ).isEqualTo("OMX.google.h264.encoder")

        assertThat(
            CleanRoomH264Encoder.pickEncoderFromNames(
                listOf("c2.qti.avc.encoder", "c2.android.avc.encoder"),
            ),
        ).isNull()

        assertThat(CleanRoomH264Encoder.shouldUseSoftwareCanvas(manufacturer = "Xiaomi")).isTrue()
        assertThat(CleanRoomH264Encoder.shouldUseSoftwareCanvas(manufacturer = "motorola")).isTrue()
        assertThat(CleanRoomH264Encoder.shouldUseSoftwareCanvas(hardware = "ums9230")).isTrue()
        assertThat(CleanRoomH264Encoder.shouldUseSoftwareCanvas(hardware = "ranchu")).isTrue()
        assertThat(
            CleanRoomH264Encoder.shouldUseSoftwareCanvas(
                manufacturer = "Google",
                brand = "google",
                model = "Pixel 8",
                hardware = "shiba",
                fingerprint = "google/shiba/shiba:15",
            ),
        ).isFalse()
    }

    @Test
    fun `encodes MP4 segments, rotates on duration, emits base64 envelope, and deletes temp files`() {
        val exporter = InMemoryLogRecordExporter.create()
        val otel = OpenTelemetrySdk.builder()
            .setLoggerProvider(
                SdkLoggerProvider.builder()
                    .addLogRecordProcessor(SimpleLogRecordProcessor.create(exporter))
                    .build(),
            )
            .build()
        val emitter = ReplayLogEmitter.create(otel, maxChunkBytes = 262_144)
        val createdFiles = mutableListOf<File>()
        val cacheDir = File(RuntimeEnvironment.getApplication().cacheDir, "mp4-sink-test")

        val sink = Mp4VideoSink(
            cacheDir = cacheDir,
            emitter = emitter,
            config = ReplayConfiguration(
                enabled = true,
                segmentDurationMs = 5_000L,
            ),
            encoderFactory = { file, w, h, _, _ ->
                createdFiles.add(file)
                FakeVideoSegmentEncoder(file, w, h)
            },
            apiLevelProvider = { 33 },
        )

        sink.startSegment(sessionId = "sess-mp4", segmentId = "seg-mp4-1")
        sink.onFrame(
            CapturedFrame(
                bitmap = Bitmap.createBitmap(180, 320, Bitmap.Config.ARGB_8888),
                timestampMs = 1_000L,
                sourceWidth = 360,
                sourceHeight = 640,
                screenName = "FeedActivity",
            ),
        )
        // Still under 5s -> not emitted yet.
        assertThat(exporter.finishedLogRecordItems).isEmpty()

        // Cross 5s boundary -> segment 1 finalized and emitted.
        sink.onFrame(
            CapturedFrame(
                bitmap = Bitmap.createBitmap(180, 320, Bitmap.Config.ARGB_8888),
                timestampMs = 6_000L,
                sourceWidth = 360,
                sourceHeight = 640,
                screenName = "FeedActivity",
            ),
        )
        assertThat(exporter.finishedLogRecordItems).hasSize(1)
        val record = exporter.finishedLogRecordItems.first()
        assertThat(record.attributes.get(ReplayLogEmitter.ATTR_FORMAT)).isEqualTo("mp4/h264")
        assertThat(record.attributes.get(ReplayLogEmitter.ATTR_EVENT_TYPE)).isEqualTo(5L)
        assertThat(record.attributes.get(ReplayLogEmitter.ATTR_SEQUENCE)).isEqualTo(0L)

        val json = JSONObject(record.bodyValue!!.asString())
        val payload = json.getJSONObject("data").getJSONObject("payload")
        assertThat(payload.getString("mime")).isEqualTo("video/mp4")
        // 2 captured frames + 1 short tail closer to bound MediaMuxer final sample duration.
        assertThat(payload.getInt("frameCount")).isEqualTo(3)
        val decoded = String(Base64.decode(payload.getString("data"), Base64.NO_WRAP))
        assertThat(decoded).isEqualTo("FAKE_MP4_BYTES_3")

        // Temp file was cleaned up immediately.
        assertThat(createdFiles).hasSize(1)
        assertThat(createdFiles.first().exists()).isFalse()

        sink.close()
    }

    @Test
    fun `no-ops cleanly below API 26`() {
        val exporter = InMemoryLogRecordExporter.create()
        val otel = OpenTelemetrySdk.builder()
            .setLoggerProvider(
                SdkLoggerProvider.builder()
                    .addLogRecordProcessor(SimpleLogRecordProcessor.create(exporter))
                    .build(),
            )
            .build()
        val emitter = ReplayLogEmitter.create(otel, maxChunkBytes = 262_144)
        var factoryCalled = false
        val sink = Mp4VideoSink(
            cacheDir = RuntimeEnvironment.getApplication().cacheDir,
            emitter = emitter,
            config = ReplayConfiguration(enabled = true),
            encoderFactory = { file, w, h, _, _ ->
                factoryCalled = true
                FakeVideoSegmentEncoder(file, w, h)
            },
            apiLevelProvider = { 25 },
        )

        sink.startSegment("sess-25", "seg-25")
        sink.onFrame(
            CapturedFrame(
                bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888),
                timestampMs = 1_000L,
                sourceWidth = 128,
                sourceHeight = 128,
                screenName = "LegacyActivity",
            ),
        )
        sink.flush()

        assertThat(factoryCalled).isFalse()
        assertThat(exporter.finishedLogRecordItems).isEmpty()
    }

    @Test
    fun `applies bounded QP tuning on API 31+ and defaults to 15s segments`() {
        assertThat(ReplayConfiguration().segmentDurationMs).isEqualTo(15_000L)

        val api26Format = MediaFormat.createVideoFormat(CleanRoomH264Encoder.MIME_TYPE_AVC, 540, 1200)
        CleanRoomH264Encoder.applyQualityTuning(api26Format, apiLevel = 26, vbrSupported = true)
        assertThat(api26Format.getInteger(MediaFormat.KEY_BITRATE_MODE))
            .isEqualTo(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
        assertThat(api26Format.containsKey(CleanRoomH264Encoder.KEY_VIDEO_QP_I_MAX)).isFalse()

        val api34Format = MediaFormat.createVideoFormat(CleanRoomH264Encoder.MIME_TYPE_AVC, 540, 1200)
        CleanRoomH264Encoder.applyQualityTuning(api34Format, apiLevel = 34, vbrSupported = false)
        assertThat(api34Format.containsKey(MediaFormat.KEY_BITRATE_MODE)).isFalse()
        assertThat(api34Format.getInteger(CleanRoomH264Encoder.KEY_VIDEO_QP_I_MIN))
            .isEqualTo(CleanRoomH264Encoder.DEFAULT_QP_I_MIN)
        assertThat(api34Format.getInteger(CleanRoomH264Encoder.KEY_VIDEO_QP_I_MAX))
            .isEqualTo(CleanRoomH264Encoder.DEFAULT_QP_I_MAX)
        assertThat(api34Format.getInteger(CleanRoomH264Encoder.KEY_VIDEO_QP_P_MIN))
            .isEqualTo(CleanRoomH264Encoder.DEFAULT_QP_P_MIN)
        assertThat(api34Format.getInteger(CleanRoomH264Encoder.KEY_VIDEO_QP_P_MAX))
            .isEqualTo(CleanRoomH264Encoder.DEFAULT_QP_P_MAX)
    }

    @Test
    fun `PresentationTimeMapper preserves capture-relative timestamps monotonically`() {
        val mapper = CleanRoomH264Encoder.PresentationTimeMapper()
        mapper.enqueue(0L)
        mapper.enqueue(2_500_000L)
        mapper.enqueue(2_500_000L) // duplicate input pts must still be monotonic

        // Surface fallback timestamps (e.g. delayed wall-clock post times) are ignored in favor of capture PTS.
        assertThat(mapper.nextOutputPtsUs(fallbackPtsUs = 9_999_000L)).isEqualTo(0L)
        assertThat(mapper.nextOutputPtsUs(fallbackPtsUs = 9_999_500L)).isEqualTo(2_500_000L)
        assertThat(mapper.nextOutputPtsUs(fallbackPtsUs = 9_999_900L)).isEqualTo(2_500_001L)
    }

    @Test
    fun `finalizes static-screen segment on schedule and repeats last frame`() {
        val exporter = InMemoryLogRecordExporter.create()
        val otel = OpenTelemetrySdk.builder()
            .setLoggerProvider(
                SdkLoggerProvider.builder()
                    .addLogRecordProcessor(SimpleLogRecordProcessor.create(exporter))
                    .build(),
            )
            .build()
        val emitter = ReplayLogEmitter.create(otel, maxChunkBytes = 262_144)
        val nowMs = AtomicLong(1_000L)
        val encoders = mutableListOf<FakeVideoSegmentEncoder>()
        val cacheDir = File(RuntimeEnvironment.getApplication().cacheDir, "mp4-static-timer-test")

        val sink = Mp4VideoSink(
            cacheDir = cacheDir,
            emitter = emitter,
            config = ReplayConfiguration(
                enabled = true,
                segmentDurationMs = 5_000L,
            ),
            encoderFactory = { file, w, h, _, _ ->
                FakeVideoSegmentEncoder(file, w, h).also { encoders.add(it) }
            },
            apiLevelProvider = { 33 },
            scheduler = Handler(Looper.getMainLooper()),
            clockMs = { nowMs.get() },
        )

        sink.startSegment(sessionId = "sess-static", segmentId = "seg-static-1")
        sink.onFrame(
            CapturedFrame(
                bitmap = Bitmap.createBitmap(180, 320, Bitmap.Config.ARGB_8888),
                timestampMs = 1_000L,
                sourceWidth = 360,
                sourceHeight = 640,
                screenName = "StaticScreen",
            ),
        )
        assertThat(exporter.finishedLogRecordItems).isEmpty()

        // No further frames arrive, but 5s elapses -> timer finalizes segment 1 and reseeds segment 2.
        nowMs.set(6_000L)
        shadowOf(Looper.getMainLooper()).idleFor(5, TimeUnit.SECONDS)

        assertThat(exporter.finishedLogRecordItems).hasSize(1)
        val payload1 = JSONObject(exporter.finishedLogRecordItems[0].bodyValue!!.asString())
            .getJSONObject("data")
            .getJSONObject("payload")
        assertThat(payload1.getLong("startTimestamp")).isEqualTo(1_000L)
        assertThat(payload1.getLong("endTimestamp")).isEqualTo(6_000L)
        assertThat(payload1.getInt("frameCount")).isEqualTo(3)
        assertThat(encoders[0].recordedPtsUs).containsExactly(
            0L,
            5_000_000L,
            5_000_000L + Mp4VideoSink.TAIL_CLOSER_DELTA_US,
        )

        // Another 5s static interval elapses -> timer finalizes segment 2 and reseeds segment 3.
        nowMs.set(11_000L)
        shadowOf(Looper.getMainLooper()).idleFor(5, TimeUnit.SECONDS)

        assertThat(exporter.finishedLogRecordItems).hasSize(2)
        val payload2 = JSONObject(exporter.finishedLogRecordItems[1].bodyValue!!.asString())
            .getJSONObject("data")
            .getJSONObject("payload")
        assertThat(payload2.getLong("startTimestamp")).isEqualTo(6_000L)
        assertThat(payload2.getLong("endTimestamp")).isEqualTo(11_000L)
        assertThat(payload2.getInt("frameCount")).isEqualTo(3)
        assertThat(encoders[1].recordedPtsUs).containsExactly(
            0L,
            5_000_000L,
            5_000_000L + Mp4VideoSink.TAIL_CLOSER_DELTA_US,
        )

        // Partial 3s static interval before close -> flushes segment 3 without leaving a trailing stub.
        nowMs.set(14_000L)
        sink.close()

        assertThat(exporter.finishedLogRecordItems).hasSize(3)
        val payload3 = JSONObject(exporter.finishedLogRecordItems[2].bodyValue!!.asString())
            .getJSONObject("data")
            .getJSONObject("payload")
        assertThat(payload3.getLong("startTimestamp")).isEqualTo(11_000L)
        assertThat(payload3.getLong("endTimestamp")).isEqualTo(14_000L)
        assertThat(payload3.getInt("frameCount")).isEqualTo(3)
        assertThat(encoders[2].recordedPtsUs).containsExactly(
            0L,
            3_000_000L,
            3_000_000L + Mp4VideoSink.TAIL_CLOSER_DELTA_US,
        )
    }

    @Test
    fun `flush repeats retained frame to preserve static duration before rotation timer fires`() {
        val exporter = InMemoryLogRecordExporter.create()
        val otel = OpenTelemetrySdk.builder()
            .setLoggerProvider(
                SdkLoggerProvider.builder()
                    .addLogRecordProcessor(SimpleLogRecordProcessor.create(exporter))
                    .build(),
            )
            .build()
        val emitter = ReplayLogEmitter.create(otel, maxChunkBytes = 262_144)
        val nowMs = AtomicLong(1_000L)
        val encoders = mutableListOf<FakeVideoSegmentEncoder>()
        val cacheDir = File(RuntimeEnvironment.getApplication().cacheDir, "mp4-static-flush-test")

        val sink = Mp4VideoSink(
            cacheDir = cacheDir,
            emitter = emitter,
            config = ReplayConfiguration(
                enabled = true,
                segmentDurationMs = 15_000L,
            ),
            encoderFactory = { file, w, h, _, _ ->
                FakeVideoSegmentEncoder(file, w, h).also { encoders.add(it) }
            },
            apiLevelProvider = { 33 },
            scheduler = Handler(Looper.getMainLooper()),
            clockMs = { nowMs.get() },
        )

        sink.startSegment(sessionId = "sess-flush", segmentId = "seg-flush-1")
        sink.onFrame(
            CapturedFrame(
                bitmap = Bitmap.createBitmap(180, 320, Bitmap.Config.ARGB_8888),
                timestampMs = 1_000L,
                sourceWidth = 360,
                sourceHeight = 640,
                screenName = "PausedScreen",
            ),
        )

        // Screen remains static for 10s, then pauses/flushes before the 15s timer fires.
        nowMs.set(11_000L)
        sink.flush()

        assertThat(exporter.finishedLogRecordItems).hasSize(1)
        val payload = JSONObject(exporter.finishedLogRecordItems.first().bodyValue!!.asString())
            .getJSONObject("data")
            .getJSONObject("payload")
        assertThat(payload.getLong("startTimestamp")).isEqualTo(1_000L)
        assertThat(payload.getLong("endTimestamp")).isEqualTo(11_000L)
        assertThat(payload.getInt("frameCount")).isEqualTo(3)
        assertThat(encoders.single().recordedPtsUs).containsExactly(
            0L,
            10_000_000L,
            10_000_000L + Mp4VideoSink.TAIL_CLOSER_DELTA_US,
        )
        sink.close()
    }

    @Test
    fun `bounds final sample PTS delta on sparse 15s segments without inflating dense segments`() {
        val exporter = InMemoryLogRecordExporter.create()
        val otel = OpenTelemetrySdk.builder()
            .setLoggerProvider(
                SdkLoggerProvider.builder()
                    .addLogRecordProcessor(SimpleLogRecordProcessor.create(exporter))
                    .build(),
            )
            .build()
        val emitter = ReplayLogEmitter.create(otel, maxChunkBytes = 262_144)
        val nowMs = AtomicLong(1_000L)
        val encoders = mutableListOf<FakeVideoSegmentEncoder>()
        val cacheDir = File(RuntimeEnvironment.getApplication().cacheDir, "mp4-sparse-tail-test")

        val sink = Mp4VideoSink(
            cacheDir = cacheDir,
            emitter = emitter,
            config = ReplayConfiguration(
                enabled = true,
                frameRate = 1,
                segmentDurationMs = 15_000L,
            ),
            encoderFactory = { file, w, h, _, _ ->
                FakeVideoSegmentEncoder(file, w, h).also { encoders.add(it) }
            },
            apiLevelProvider = { 33 },
            scheduler = Handler(Looper.getMainLooper()),
            clockMs = { nowMs.get() },
        )

        // Segment 1: sparse 15 s static segment (frames at 0 s, 0.8 s, 1.7 s, then static until 15.0 s).
        sink.startSegment(sessionId = "sess-sparse", segmentId = "seg-sparse-1")
        for (offsetMs in listOf(0L, 800L, 1_700L)) {
            nowMs.set(1_000L + offsetMs)
            sink.onFrame(
                CapturedFrame(
                    bitmap = Bitmap.createBitmap(180, 320, Bitmap.Config.ARGB_8888),
                    timestampMs = 1_000L + offsetMs,
                    sourceWidth = 360,
                    sourceHeight = 640,
                    screenName = "SparseScreen",
                ),
            )
        }
        nowMs.set(16_000L)
        shadowOf(Looper.getMainLooper()).idleFor(15, TimeUnit.SECONDS)

        // Penultimate delta must be bounded to TAIL_CLOSER_DELTA_US instead of 13.3 s,
        // keeping MPEG4Writer's total container duration (~15.02 s) instead of 28.3 s.
        val sparsePts = encoders[0].recordedPtsUs
        assertThat(sparsePts).containsExactly(
            0L,
            800_000L,
            1_700_000L,
            15_000_000L,
            15_000_000L + Mp4VideoSink.TAIL_CLOSER_DELTA_US,
        )
        val estimatedMuxerDurationUs = sparsePts.last() + (sparsePts.last() - sparsePts[sparsePts.size - 2])
        assertThat(estimatedMuxerDurationUs).isEqualTo(15_000_000L + 2 * Mp4VideoSink.TAIL_CLOSER_DELTA_US)

        // Segment 2: dense 1 fps segment (1 frame every 1 s) must NOT append an extra closer frame.
        sink.startSegment(sessionId = "sess-dense", segmentId = "seg-dense-1")
        val denseStart = 30_000L
        for (sec in 0..15) {
            val ts = denseStart + sec * 1_000L
            nowMs.set(ts)
            sink.onFrame(
                CapturedFrame(
                    bitmap = Bitmap.createBitmap(180, 320, Bitmap.Config.ARGB_8888),
                    timestampMs = ts,
                    sourceWidth = 360,
                    sourceHeight = 640,
                    screenName = "DenseScreen",
                ),
            )
        }
        val denseEncoder = encoders.last()
        assertThat(denseEncoder.recordedPtsUs).hasSize(16)
        assertThat(denseEncoder.recordedPtsUs.last()).isEqualTo(15_000_000L)

        sink.close()
    }

    @Test
    fun `CleanRoomH264Encoder drainOutputLoop returns true only when EOS is observed`() {
        // Stalled EOS drain without BUFFER_FLAG_END_OF_STREAM must return false.
        val stalled = CleanRoomH264Encoder.drainOutputLoop(
            endOfStream = true,
            dequeueNext = { android.media.MediaCodec.INFO_TRY_AGAIN_LATER },
            onFormatChanged = {},
            onOutputBuffer = { false },
        )
        assertThat(stalled).isFalse()

        // Active drain producing format change, output frames, then EOS must return true.
        val sequence = ArrayDeque(
            listOf(
                android.media.MediaCodec.INFO_OUTPUT_FORMAT_CHANGED,
                0,
                android.media.MediaCodec.INFO_TRY_AGAIN_LATER,
                1,
            ),
        )
        var formatChanges = 0
        val drainedIndices = mutableListOf<Int>()
        val reachedEos = CleanRoomH264Encoder.drainOutputLoop(
            endOfStream = true,
            dequeueNext = { sequence.removeFirst() },
            onFormatChanged = { formatChanges++ },
            onOutputBuffer = { idx ->
                drainedIndices.add(idx)
                idx == 1
            },
        )
        assertThat(reachedEos).isTrue()
        assertThat(formatChanges).isEqualTo(1)
        assertThat(drainedIndices).containsExactly(0, 1)
    }

    @Test
    fun `CleanRoomH264Encoder releasePartialResources releases surface and stops started codec on partial init failure`() {
        val events = mutableListOf<String>()
        CleanRoomH264Encoder.releasePartialResources(
            releaseSurface = {
                events.add("surface.release")
                throw IllegalStateException("simulated surface failure")
            },
            codecStarted = true,
            stopCodec = {
                events.add("codec.stop")
                throw IllegalStateException("simulated stop failure")
            },
            releaseCodec = { events.add("codec.release") },
        )
        assertThat(events).containsExactly("surface.release", "codec.stop", "codec.release")

        val notStartedEvents = mutableListOf<String>()
        CleanRoomH264Encoder.releasePartialResources(
            releaseSurface = { notStartedEvents.add("surface.release") },
            codecStarted = false,
            stopCodec = { notStartedEvents.add("codec.stop") },
            releaseCodec = { notStartedEvents.add("codec.release") },
        )
        assertThat(notStartedEvents).containsExactly("surface.release", "codec.release")
    }
}
