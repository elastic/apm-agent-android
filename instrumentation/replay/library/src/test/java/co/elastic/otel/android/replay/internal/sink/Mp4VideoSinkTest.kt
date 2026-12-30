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
        override val codecString: String = CleanRoomH264Encoder.DEFAULT_AVC_CODEC,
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
            config = ReplayConfiguration.builder()
                .setEnabled(true)
                .setSegmentDurationMs(5_000L)
                .build(),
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

        // Segment 1 temp file was cleaned up immediately; reseeded encoder's temp file is cleaned up on close.
        assertThat(createdFiles).hasSize(2)
        assertThat(createdFiles.first().exists()).isFalse()

        sink.close()
        assertThat(createdFiles.all { !it.exists() }).isTrue()
        assertThat(exporter.finishedLogRecordItems).hasSize(1)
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
            config = ReplayConfiguration.builder().setEnabled(true).build(),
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
        assertThat(ReplayConfiguration.builder().build().segmentDurationMs).isEqualTo(15_000L)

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
            config = ReplayConfiguration.builder()
                .setEnabled(true)
                .setSegmentDurationMs(5_000L)
                .build(),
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
            config = ReplayConfiguration.builder()
                .setEnabled(true)
                .setSegmentDurationMs(15_000L)
                .build(),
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
            config = ReplayConfiguration.builder()
                .setEnabled(true)
                .setFrameRate(1)
                .setSegmentDurationMs(15_000L)
                .build(),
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
        val denseEncoder = encoders.last { it.closed }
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

    @Test
    fun `size change extends prior video through resize timestamp before closing`() {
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

        val sink = Mp4VideoSink(
            cacheDir = File(RuntimeEnvironment.getApplication().cacheDir, "mp4-resize-extend-test"),
            emitter = emitter,
            config = ReplayConfiguration.builder().setEnabled(true).setSegmentDurationMs(15_000L).build(),
            encoderFactory = { file, w, h, _, _ ->
                FakeVideoSegmentEncoder(file, w, h).also { encoders.add(it) }
            },
            apiLevelProvider = { 33 },
            clockMs = { nowMs.get() },
        )

        sink.startSegment(sessionId = "sess-resize", segmentId = "seg-resize")
        sink.onFrame(
            CapturedFrame(
                bitmap = Bitmap.createBitmap(180, 320, Bitmap.Config.ARGB_8888),
                timestampMs = 1_000L,
                sourceWidth = 360,
                sourceHeight = 640,
                screenName = "PortraitScreen",
            ),
        )

        // Screen stays static for 10s, then rotates to landscape at 11s.
        nowMs.set(11_000L)
        sink.onFrame(
            CapturedFrame(
                bitmap = Bitmap.createBitmap(320, 180, Bitmap.Config.ARGB_8888),
                timestampMs = 11_000L,
                sourceWidth = 640,
                sourceHeight = 360,
                screenName = "LandscapeScreen",
            ),
        )

        assertThat(exporter.finishedLogRecordItems).hasSize(1)
        val firstPayload = JSONObject(exporter.finishedLogRecordItems[0].bodyValue!!.asString())
            .getJSONObject("data").getJSONObject("payload")
        assertThat(firstPayload.getLong("startTimestamp")).isEqualTo(1_000L)
        assertThat(firstPayload.getLong("endTimestamp")).isEqualTo(11_000L)
        assertThat(firstPayload.getInt("width")).isEqualTo(180)
        assertThat(firstPayload.getInt("height")).isEqualTo(320)
        // Initial frame at 0 us + extended static tail at 10_000_000 us + short tail closer.
        assertThat(encoders[0].recordedPtsUs).containsExactly(
            0L,
            10_000_000L,
            10_000_000L + Mp4VideoSink.TAIL_CLOSER_DELTA_US,
        )

        nowMs.set(12_000L)
        sink.flush()
        assertThat(exporter.finishedLogRecordItems).hasSize(2)
        val secondPayload = JSONObject(exporter.finishedLogRecordItems[1].bodyValue!!.asString())
            .getJSONObject("data").getJSONObject("payload")
        assertThat(secondPayload.getLong("startTimestamp")).isEqualTo(11_000L)
        assertThat(secondPayload.getLong("endTimestamp")).isEqualTo(12_000L)
        assertThat(secondPayload.getInt("width")).isEqualTo(320)
        assertThat(secondPayload.getInt("height")).isEqualTo(180)
    }

    @Test
    fun `frame-triggered rotation reseeds encoder so subsequent static interval continues recording`() {
        val exporter = InMemoryLogRecordExporter.create()
        val otel = OpenTelemetrySdk.builder()
            .setLoggerProvider(
                SdkLoggerProvider.builder()
                    .addLogRecordProcessor(SimpleLogRecordProcessor.create(exporter))
                    .build(),
            )
            .build()
        val emitter = ReplayLogEmitter.create(otel, maxChunkBytes = 262_144)
        val scheduler = Handler(Looper.getMainLooper())
        val nowMs = AtomicLong(1_000L)
        val encoders = mutableListOf<FakeVideoSegmentEncoder>()

        val sink = Mp4VideoSink(
            cacheDir = File(RuntimeEnvironment.getApplication().cacheDir, "mp4-frame-reseed-test"),
            emitter = emitter,
            config = ReplayConfiguration.builder().setEnabled(true).setSegmentDurationMs(5_000L).build(),
            encoderFactory = { file, w, h, _, _ ->
                FakeVideoSegmentEncoder(file, w, h).also { encoders.add(it) }
            },
            apiLevelProvider = { 33 },
            scheduler = scheduler,
            clockMs = { nowMs.get() },
        )

        sink.startSegment(sessionId = "sess-reseed", segmentId = "seg-reseed")
        sink.onFrame(
            CapturedFrame(
                bitmap = Bitmap.createBitmap(180, 320, Bitmap.Config.ARGB_8888),
                timestampMs = 1_000L,
                sourceWidth = 360,
                sourceHeight = 640,
                screenName = "StaticAfterChange",
            ),
        )

        // A changed frame crosses the 5s boundary before the timer fires -> emits segment 1 AND reseeds segment 2.
        nowMs.set(6_000L)
        sink.onFrame(
            CapturedFrame(
                bitmap = Bitmap.createBitmap(180, 320, Bitmap.Config.ARGB_8888),
                timestampMs = 6_000L,
                sourceWidth = 360,
                sourceHeight = 640,
                screenName = "StaticAfterChange",
            ),
        )
        assertThat(exporter.finishedLogRecordItems).hasSize(1)
        assertThat(encoders).hasSize(2)
        assertThat(encoders[1].recordedPtsUs).containsExactly(0L)

        // Screen stays completely static for the next 5s -> timer fires and emits segment 2 [6s..11s].
        nowMs.set(11_000L)
        shadowOf(Looper.getMainLooper()).idleFor(5_000L, TimeUnit.MILLISECONDS)

        assertThat(exporter.finishedLogRecordItems).hasSize(2)
        val seg2 = JSONObject(exporter.finishedLogRecordItems[1].bodyValue!!.asString())
            .getJSONObject("data").getJSONObject("payload")
        assertThat(seg2.getLong("startTimestamp")).isEqualTo(6_000L)
        assertThat(seg2.getLong("endTimestamp")).isEqualTo(11_000L)
        sink.close()
    }

    @Test
    fun `parses AVC codec string from SPS and propagates encoder codecString into MP4 envelope`() {
        // Annex-B 4-byte start code + SPS NAL (0x67) + High Profile (0x64) + constraints (0x00) + Level 3.2 (0x20).
        val annexB4 = java.nio.ByteBuffer.wrap(byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x64, 0x00, 0x20, 0xAC.toByte()))
        val posBefore = annexB4.position()
        assertThat(CleanRoomH264Encoder.parseAvcCodecString(annexB4)).isEqualTo("avc1.640020")
        assertThat(annexB4.position()).isEqualTo(posBefore)

        // Annex-B 3-byte start code with leading AUD NAL (type 9) before SPS NAL (type 7): Main Profile Level 3.1.
        val annexB3 = java.nio.ByteBuffer.wrap(
            byteArrayOf(0x00, 0x00, 0x01, 0x09, 0x10, 0x00, 0x00, 0x01, 0x67, 0x4D, 0x40, 0x1F, 0x99.toByte()),
        )
        assertThat(CleanRoomH264Encoder.parseAvcCodecString(annexB3)).isEqualTo("avc1.4D401F")

        // ISO/IEC 14496-15 avcC record: version=1, profile=0x42, compat=0xC0, level=0x28, lengthSizeMinusOne=0xFF.
        val avcC = java.nio.ByteBuffer.wrap(byteArrayOf(0x01, 0x42, 0xC0.toByte(), 0x28, 0xFF.toByte()))
        assertThat(CleanRoomH264Encoder.parseAvcCodecString(avcC)).isEqualTo("avc1.42C028")

        // MediaFormat csd-0 extraction.
        val format = MediaFormat.createVideoFormat(CleanRoomH264Encoder.MIME_TYPE_AVC, 540, 1200)
        format.setByteBuffer("csd-0", annexB4)
        assertThat(CleanRoomH264Encoder.parseAvcCodecString(format)).isEqualTo("avc1.640020")
        assertThat(CleanRoomH264Encoder.parseAvcCodecString(null as MediaFormat?)).isNull()

        // Envelope propagates the encoder's derived codecString.
        val exporter = InMemoryLogRecordExporter.create()
        val otel = OpenTelemetrySdk.builder()
            .setLoggerProvider(
                SdkLoggerProvider.builder()
                    .addLogRecordProcessor(SimpleLogRecordProcessor.create(exporter))
                    .build(),
            )
            .build()
        val emitter = ReplayLogEmitter.create(otel, maxChunkBytes = 262_144)
        val sink = Mp4VideoSink(
            cacheDir = File(RuntimeEnvironment.getApplication().cacheDir, "mp4-codec-test"),
            emitter = emitter,
            config = ReplayConfiguration.builder().setEnabled(true).setSegmentDurationMs(5_000L).build(),
            encoderFactory = { file, w, h, _, _ ->
                FakeVideoSegmentEncoder(file, w, h, codecString = "avc1.640020")
            },
            apiLevelProvider = { 33 },
        )
        sink.startSegment(sessionId = "sess-codec", segmentId = "seg-codec")
        sink.onFrame(
            CapturedFrame(
                bitmap = Bitmap.createBitmap(540, 1200, Bitmap.Config.ARGB_8888),
                timestampMs = 1_000L,
                sourceWidth = 1080,
                sourceHeight = 2400,
                screenName = "MainActivity",
            ),
        )
        sink.flush()

        assertThat(exporter.finishedLogRecordItems).hasSize(1)
        val payload = JSONObject(exporter.finishedLogRecordItems.first().bodyValue!!.asString())
            .getJSONObject("data").getJSONObject("payload")
        assertThat(payload.getString("codecs")).isEqualTo("avc1.640020")
    }

    @Test
    fun `finalizeMuxerOutput stops muxer before validating output file and propagates stop failures`() {
        val events = mutableListOf<String>()
        var fileWritten = false
        val succeeded = CleanRoomH264Encoder.finalizeMuxerOutput(
            reachedEos = true,
            muxerStarted = true,
            stopMuxer = {
                events.add("stopMuxer")
                fileWritten = true
            },
            isOutputFileValid = {
                events.add("checkFile")
                fileWritten
            },
        )
        assertThat(succeeded).isTrue()
        assertThat(events).containsExactly("stopMuxer", "checkFile")

        // When MediaMuxer.stop() fails (e.g. corrupt/empty moov), exception propagates so finish()
        // returns false instead of uploading a truncated MP4.
        var fileCheckedAfterFailure = false
        var threw = false
        try {
            CleanRoomH264Encoder.finalizeMuxerOutput(
                reachedEos = true,
                muxerStarted = true,
                stopMuxer = { throw IllegalStateException("muxer stop failed") },
                isOutputFileValid = {
                    fileCheckedAfterFailure = true
                    true
                },
            )
        } catch (e: IllegalStateException) {
            threw = e.message == "muxer stop failed"
        }
        assertThat(threw).isTrue()
        assertThat(fileCheckedAfterFailure).isFalse()

        // Returns false without stopping muxer when EOS was not reached or muxer never started.
        var stopCalled = false
        assertThat(
            CleanRoomH264Encoder.finalizeMuxerOutput(
                reachedEos = false,
                muxerStarted = true,
                stopMuxer = { stopCalled = true },
                isOutputFileValid = { true },
            ),
        ).isFalse()
        assertThat(
            CleanRoomH264Encoder.finalizeMuxerOutput(
                reachedEos = true,
                muxerStarted = false,
                stopMuxer = { stopCalled = true },
                isOutputFileValid = { true },
            ),
        ).isFalse()
        assertThat(stopCalled).isFalse()
    }

    @Test
    fun `negotiateDimensions satisfies codec alignment and Mp4VideoSink avoids false resize loops`() {
        // 540x1200 with 16-pixel codec alignment negotiates to 544x1200.
        assertThat(
            CleanRoomH264Encoder.negotiateDimensions(
                requestedWidth = 540,
                requestedHeight = 1200,
                widthAlignment = 16,
                heightAlignment = 16,
                minWidth = 64,
                maxWidth = 1920,
                minHeight = 64,
                maxHeight = 1920,
                isSizeSupported = { w, h -> w % 16 == 0 && h % 16 == 0 },
            ),
        ).isEqualTo(544 to 1200)

        // When requested size exceeds codec pixel budget, negotiates down while preserving alignment.
        val (scaledW, scaledH) = CleanRoomH264Encoder.negotiateDimensions(
            requestedWidth = 1080,
            requestedHeight = 2400,
            widthAlignment = 16,
            heightAlignment = 16,
            minWidth = 64,
            maxWidth = 1920,
            minHeight = 64,
            maxHeight = 2400,
            isSizeSupported = { w, h -> w % 16 == 0 && h % 16 == 0 && w * h <= 600_000 },
        )
        assertThat(scaledW % 16).isEqualTo(0)
        assertThat(scaledH % 16).isEqualTo(0)
        assertThat(scaledW * scaledH).isLessThanOrEqualTo(600_000)

        // Mp4VideoSink must not finalize/reopen on every frame when encoder negotiates 540 -> 544.
        val exporter = InMemoryLogRecordExporter.create()
        val otel = OpenTelemetrySdk.builder()
            .setLoggerProvider(
                SdkLoggerProvider.builder()
                    .addLogRecordProcessor(SimpleLogRecordProcessor.create(exporter))
                    .build(),
            )
            .build()
        val emitter = ReplayLogEmitter.create(otel, maxChunkBytes = 262_144)
        val createdEncoders = mutableListOf<FakeVideoSegmentEncoder>()
        val sink = Mp4VideoSink(
            cacheDir = File(RuntimeEnvironment.getApplication().cacheDir, "mp4-negotiated-size-test"),
            emitter = emitter,
            config = ReplayConfiguration.builder().setEnabled(true).setSegmentDurationMs(15_000L).build(),
            encoderFactory = { file, _, h, _, _ ->
                // Simulate 16-pixel aligned codec negotiating 540 -> 544.
                FakeVideoSegmentEncoder(file, width = 544, height = h).also { createdEncoders.add(it) }
            },
            apiLevelProvider = { 33 },
        )

        sink.startSegment("sess-align", "seg-align")
        sink.onFrame(
            CapturedFrame(
                bitmap = Bitmap.createBitmap(540, 1200, Bitmap.Config.ARGB_8888),
                timestampMs = 1_000L,
                sourceWidth = 1080,
                sourceHeight = 2400,
                screenName = "Main",
            ),
        )
        sink.onFrame(
            CapturedFrame(
                bitmap = Bitmap.createBitmap(540, 1200, Bitmap.Config.ARGB_8888),
                timestampMs = 2_000L,
                sourceWidth = 1080,
                sourceHeight = 2400,
                screenName = "Main",
            ),
        )
        assertThat(createdEncoders).hasSize(1)
        assertThat(exporter.finishedLogRecordItems).isEmpty()

        sink.flush()
        assertThat(exporter.finishedLogRecordItems).hasSize(1)
        val payload = JSONObject(exporter.finishedLogRecordItems.first().bodyValue!!.asString())
            .getJSONObject("data").getJSONObject("payload")
        assertThat(payload.getInt("width")).isEqualTo(544)
        assertThat(payload.getInt("height")).isEqualTo(1200)
        sink.close()
    }

    @Test
    fun `retries transient encoder open failures with bounded backoff so static screens recover`() {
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
        var openAttempts = 0
        val sink = Mp4VideoSink(
            cacheDir = File(RuntimeEnvironment.getApplication().cacheDir, "mp4-retry-test"),
            emitter = emitter,
            config = ReplayConfiguration.builder().setEnabled(true).setSegmentDurationMs(5_000L).build(),
            encoderFactory = { file, w, h, _, _ ->
                openAttempts++
                if (openAttempts <= 2) {
                    throw IllegalStateException("Transient codec busy #$openAttempts")
                }
                FakeVideoSegmentEncoder(file, w, h)
            },
            apiLevelProvider = { 33 },
            scheduler = Handler(Looper.getMainLooper()),
            clockMs = { nowMs.get() },
        )

        sink.startSegment("sess-retry", "seg-retry")
        // Attempt 1 fails transiently during onFrame().
        sink.onFrame(
            CapturedFrame(
                bitmap = Bitmap.createBitmap(180, 320, Bitmap.Config.ARGB_8888),
                timestampMs = 1_000L,
                sourceWidth = 360,
                sourceHeight = 640,
                screenName = "StaticScreen",
            ),
        )
        assertThat(openAttempts).isEqualTo(1)

        // Retry #1 after 1s also fails (attempt 2).
        nowMs.set(2_000L)
        shadowOf(Looper.getMainLooper()).idleFor(1_000L, TimeUnit.MILLISECONDS)
        assertThat(openAttempts).isEqualTo(2)

        // Retry #2 after 2s succeeds (attempt 3) and seeds the static screen encoder.
        nowMs.set(4_000L)
        shadowOf(Looper.getMainLooper()).idleFor(2_000L, TimeUnit.MILLISECONDS)
        assertThat(openAttempts).isEqualTo(3)

        // Static screen remains unchanged for 5s -> segment timer emits recovered video segment.
        nowMs.set(9_000L)
        shadowOf(Looper.getMainLooper()).idleFor(5_000L, TimeUnit.MILLISECONDS)
        assertThat(exporter.finishedLogRecordItems).hasSize(1)
        sink.close()
    }

    @Test
    fun `retries transient encodeFrame failure with bounded backoff so static screens recover`() {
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
        var encodeAttempts = 0
        val sink = Mp4VideoSink(
            cacheDir = File(RuntimeEnvironment.getApplication().cacheDir, "mp4-encode-retry-test"),
            emitter = emitter,
            config = ReplayConfiguration.builder().setEnabled(true).setSegmentDurationMs(5_000L).build(),
            encoderFactory = { file, w, h, _, _ ->
                val delegate = FakeVideoSegmentEncoder(file, w, h)
                object : VideoSegmentEncoder by delegate {
                    override fun encodeFrame(bitmap: Bitmap, presentationTimeUs: Long) {
                        encodeAttempts++
                        if (encodeAttempts == 1) {
                            throw IllegalStateException("Transient MediaCodec failure")
                        }
                        delegate.encodeFrame(bitmap, presentationTimeUs)
                    }
                }
            },
            apiLevelProvider = { 33 },
            scheduler = Handler(Looper.getMainLooper()),
            clockMs = { nowMs.get() },
        )

        sink.startSegment("sess-encode-retry", "seg-encode-retry")
        sink.onFrame(
            CapturedFrame(
                bitmap = Bitmap.createBitmap(180, 320, Bitmap.Config.ARGB_8888),
                timestampMs = 1_000L,
                sourceWidth = 360,
                sourceHeight = 640,
                screenName = "StaticScreen",
            ),
        )
        assertThat(encodeAttempts).isEqualTo(1)

        // Retry #1 after 1s reopens and encodes the retained frame.
        nowMs.set(2_000L)
        shadowOf(Looper.getMainLooper()).idleFor(1_000L, TimeUnit.MILLISECONDS)
        assertThat(encodeAttempts).isEqualTo(2)

        // Static screen remains unchanged for 5s -> segment timer emits recovered video segment.
        nowMs.set(7_000L)
        shadowOf(Looper.getMainLooper()).idleFor(5_000L, TimeUnit.MILLISECONDS)
        assertThat(exporter.finishedLogRecordItems).hasSize(1)
        sink.close()
    }

    @Test
    fun `stops retrying after MAX_ENCODER_OPEN_RETRIES consecutive encodeFrame failures`() {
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
        var encodeAttempts = 0
        val sink = Mp4VideoSink(
            cacheDir = File(RuntimeEnvironment.getApplication().cacheDir, "mp4-encode-bounded-test"),
            emitter = emitter,
            config = ReplayConfiguration.builder().setEnabled(true).setSegmentDurationMs(5_000L).build(),
            encoderFactory = { file, w, h, _, _ ->
                val delegate = FakeVideoSegmentEncoder(file, w, h)
                object : VideoSegmentEncoder by delegate {
                    override fun encodeFrame(bitmap: Bitmap, presentationTimeUs: Long) {
                        encodeAttempts++
                        throw IllegalStateException("Persistent MediaCodec failure #$encodeAttempts")
                    }
                }
            },
            apiLevelProvider = { 33 },
            scheduler = Handler(Looper.getMainLooper()),
            clockMs = { nowMs.get() },
        )

        sink.startSegment("sess-encode-bounded", "seg-encode-bounded")
        sink.onFrame(
            CapturedFrame(
                bitmap = Bitmap.createBitmap(180, 320, Bitmap.Config.ARGB_8888),
                timestampMs = 1_000L,
                sourceWidth = 360,
                sourceHeight = 640,
                screenName = "StaticScreen",
            ),
        )
        assertThat(encodeAttempts).isEqualTo(1)

        // Advance well past all exponential backoff delays (1s + 2s + 4s = 7s).
        nowMs.set(61_000L)
        shadowOf(Looper.getMainLooper()).idleFor(60_000L, TimeUnit.MILLISECONDS)
        assertThat(encodeAttempts).isEqualTo(1 + Mp4VideoSink.MAX_ENCODER_OPEN_RETRIES)
        assertThat(exporter.finishedLogRecordItems).isEmpty()
        sink.close()
    }

    @Test
    fun `segment durations and PTS offsets use monotonic clock unaffected by wall-clock jumps`() {
        val exporter = InMemoryLogRecordExporter.create()
        val otel = OpenTelemetrySdk.builder()
            .setLoggerProvider(
                SdkLoggerProvider.builder()
                    .addLogRecordProcessor(SimpleLogRecordProcessor.create(exporter))
                    .build(),
            )
            .build()
        val emitter = ReplayLogEmitter.create(otel, maxChunkBytes = 262_144)
        val wallMs = AtomicLong(1_700_000_000_000L)
        val monoMs = AtomicLong(10_000L)
        val encoders = mutableListOf<FakeVideoSegmentEncoder>()

        val sink = Mp4VideoSink(
            cacheDir = File(RuntimeEnvironment.getApplication().cacheDir, "mp4-monotonic-test"),
            emitter = emitter,
            config = ReplayConfiguration.builder().setEnabled(true).setSegmentDurationMs(15_000L).build(),
            encoderFactory = { file, w, h, _, _ ->
                FakeVideoSegmentEncoder(file, w, h).also { encoders.add(it) }
            },
            apiLevelProvider = { 33 },
            scheduler = Handler(Looper.getMainLooper()),
            clockMs = { wallMs.get() },
            monotonicClockMs = { monoMs.get() },
        )

        sink.startSegment("sess-mono", "seg-mono")
        sink.onFrame(
            CapturedFrame(
                bitmap = Bitmap.createBitmap(180, 320, Bitmap.Config.ARGB_8888),
                timestampMs = wallMs.get(),
                monotonicTimestampMs = monoMs.get(),
                sourceWidth = 360,
                sourceHeight = 640,
                screenName = "Main",
            ),
        )

        // Device wall clock jumps forward by 1 hour while only 3s of monotonic time elapsed.
        wallMs.addAndGet(3_600_000L)
        monoMs.addAndGet(3_000L)
        sink.flush()

        assertThat(exporter.finishedLogRecordItems).hasSize(1)
        val payload = JSONObject(exporter.finishedLogRecordItems.first().bodyValue!!.asString())
            .getJSONObject("data").getJSONObject("payload")
        assertThat(payload.getLong("startTimestamp")).isEqualTo(1_700_000_000_000L)
        assertThat(payload.getLong("endTimestamp")).isEqualTo(1_700_000_003_000L)
        assertThat(encoders.single().recordedPtsUs).containsExactly(
            0L,
            3_000_000L,
            3_000_000L + Mp4VideoSink.TAIL_CLOSER_DELTA_US,
        )
        sink.close()
    }
}
