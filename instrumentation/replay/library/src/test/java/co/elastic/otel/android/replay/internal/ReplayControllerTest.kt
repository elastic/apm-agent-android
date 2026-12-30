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
package co.elastic.otel.android.replay.internal

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import co.elastic.otel.android.instrumentation.internal.SessionObserver
import co.elastic.otel.android.replay.ElasticSessionReplay
import co.elastic.otel.android.replay.ReplayConfiguration
import co.elastic.otel.android.replay.internal.capture.CapturedFrame
import co.elastic.otel.android.replay.internal.capture.FrameCapturer
import co.elastic.otel.android.replay.internal.export.ReplayLogEmitter
import co.elastic.otel.android.replay.internal.sink.Mp4VideoSink
import co.elastic.otel.android.replay.internal.sink.ReplaySink
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.logs.SdkLoggerProvider
import io.opentelemetry.sdk.logs.export.SimpleLogRecordProcessor
import io.opentelemetry.sdk.testing.exporter.InMemoryLogRecordExporter
import java.io.Closeable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import org.assertj.core.api.Assertions.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class ReplayControllerTest {

    private class FakeSessionObserver(
        @Volatile var sessionId: String?,
    ) : SessionObserver {
        private val listeners = CopyOnWriteArrayList<SessionObserver.SessionRotationListener>()

        override fun getCurrentSessionId(): String? = sessionId

        override fun addSessionRotationListener(
            listener: SessionObserver.SessionRotationListener,
        ): Closeable {
            listeners.add(listener)
            return Closeable { listeners.remove(listener) }
        }

        fun rotateTo(newId: String) {
            sessionId = newId
            listeners.forEach { it.onSessionRotated(newId) }
        }
    }

    private class FakeReplaySink(
        private val emitter: ReplayLogEmitter,
    ) : ReplaySink {
        override val format: String = ReplayLogEmitter.FORMAT_MP4_H264
        private var sessionId: String? = null
        private var segmentId: String = ""
        private var sequence: Long = 0L

        override fun startSegment(sessionId: String?, segmentId: String) {
            this.sessionId = sessionId
            this.segmentId = segmentId
            this.sequence = 0L
        }

        override fun onFrame(frame: CapturedFrame) {
            try {
                if (segmentId.isEmpty()) return
                emitter.emitEvent(
                    sessionId = sessionId,
                    segmentId = segmentId,
                    sequence = sequence++,
                    eventType = Mp4VideoSink.VIDEO_EVENT_TYPE,
                    format = format,
                    screenName = frame.screenName,
                    body = "{\"type\":5}",
                    timestampMs = frame.timestampMs,
                )
            } finally {
                frame.bitmap.recycle()
            }
        }

        override fun flush() = Unit

        override fun close() = Unit
    }

    @Test
    fun `disabled by default and emits start plus events with segment rotation on session change`() {
        val exporter = InMemoryLogRecordExporter.create()
        val otel = OpenTelemetrySdk.builder()
            .setLoggerProvider(
                SdkLoggerProvider.builder()
                    .addLogRecordProcessor(SimpleLogRecordProcessor.create(exporter))
                    .build(),
            )
            .build()
        val sessionObserver = FakeSessionObserver("00000000-0000-0000-0000-000000000001")
        val segCounter = AtomicInteger(0)

        val controller = ReplayController(
            application = RuntimeEnvironment.getApplication(),
            openTelemetry = otel,
            sessionObserver = sessionObserver,
            clockMs = { 1_700_000_000_000L },
            segmentIdGenerator = { "segment-${segCounter.incrementAndGet()}" },
            sinkFactory = { _, emitter -> FakeReplaySink(emitter) },
            apiLevelProvider = { 33 },
        )

        assertThat(controller.isRecording()).isFalse()
        assertThat(exporter.finishedLogRecordItems).isEmpty()

        // Enable with 50% sampleRate (session ...00000001 has u ~= 0.0 -> sampled).
        controller.updateConfiguration(
            ReplayConfiguration.builder().setEnabled(true).setSampleRate(0.5).build(),
        )
        assertThat(controller.isRecording()).isTrue()
        assertThat(controller.getCurrentSegmentId()).isEqualTo("segment-1")

        controller.handleFrame(
            CapturedFrame(
                bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888),
                timestampMs = 1_000L,
                sourceWidth = 128,
                sourceHeight = 128,
                screenName = "MainActivity",
            ),
        )
        controller.flush()

        // Rotate to an unsampled session (...ffffffff -> u ~= 1.0 >= 0.5).
        sessionObserver.rotateTo("00000000-0000-0000-0000-0000ffffffff")
        assertThat(controller.isRecording()).isFalse()
        assertThat(controller.getCurrentSegmentId()).isNull()

        // Rotate back to a sampled session (...00000002 -> u ~= 0.0 < 0.5) -> new segment, seq resets to 0.
        sessionObserver.rotateTo("00000000-0000-0000-0000-000000000002")
        assertThat(controller.isRecording()).isTrue()
        assertThat(controller.getCurrentSegmentId()).isEqualTo("segment-2")

        controller.handleFrame(
            CapturedFrame(
                bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888),
                timestampMs = 2_000L,
                sourceWidth = 128,
                sourceHeight = 128,
                screenName = "DetailActivity",
            ),
        )
        controller.flush()
        controller.close()

        val starts = exporter.finishedLogRecordItems.filter { it.eventName == "elastic.replay.start" }
        val events = exporter.finishedLogRecordItems.filter { it.eventName == "elastic.replay.event" }

        assertThat(starts).hasSize(2)
        assertThat(starts[0].attributes.get(ReplayLogEmitter.ATTR_SEGMENT_ID)).isEqualTo("segment-1")
        assertThat(starts[0].attributes.get(ReplayLogEmitter.ATTR_FORMAT)).isEqualTo("mp4/h264")
        assertThat(starts[1].attributes.get(ReplayLogEmitter.ATTR_SEGMENT_ID)).isEqualTo("segment-2")

        val seg1Events = events.filter {
            it.attributes.get(ReplayLogEmitter.ATTR_SEGMENT_ID) == "segment-1"
        }
        val seg2Events = events.filter {
            it.attributes.get(ReplayLogEmitter.ATTR_SEGMENT_ID) == "segment-2"
        }
        assertThat(seg1Events.map { it.attributes.get(ReplayLogEmitter.ATTR_SEQUENCE) })
            .containsExactly(0L)
        assertThat(seg2Events.map { it.attributes.get(ReplayLogEmitter.ATTR_SEQUENCE) })
            .containsExactly(0L)
    }

    @Test
    fun `stays inactive below API 26 and supports pause and resume`() {
        val exporter = InMemoryLogRecordExporter.create()
        val otel = OpenTelemetrySdk.builder()
            .setLoggerProvider(
                SdkLoggerProvider.builder()
                    .addLogRecordProcessor(SimpleLogRecordProcessor.create(exporter))
                    .build(),
            )
            .build()

        val api25Controller = ReplayController(
            application = RuntimeEnvironment.getApplication(),
            openTelemetry = otel,
            sessionObserver = FakeSessionObserver("00000000-0000-0000-0000-000000000001"),
            apiLevelProvider = { 25 },
        )
        api25Controller.updateConfiguration(ReplayConfiguration.builder().setEnabled(true).build())
        assertThat(api25Controller.isRecording()).isFalse()
        api25Controller.close()

        val activeController = ReplayController(
            application = RuntimeEnvironment.getApplication(),
            openTelemetry = otel,
            sessionObserver = FakeSessionObserver("00000000-0000-0000-0000-000000000001"),
            apiLevelProvider = { 33 },
        )
        activeController.updateConfiguration(ReplayConfiguration.builder().setEnabled(true).build())
        assertThat(activeController.isRecording()).isTrue()
        activeController.pause()
        assertThat(activeController.isRecording()).isFalse()
        activeController.resume()
        assertThat(activeController.isRecording()).isTrue()
        activeController.close()
    }

    @Test
    fun `FrameCapturer deduplicates identical static frames`() {
        val delivered = mutableListOf<CapturedFrame>()
        val capturer = FrameCapturer(
            mainHandler = Handler(Looper.getMainLooper()),
            workerHandler = Handler(Looper.getMainLooper()),
            rootWindowProvider = { null },
            screenNameProvider = { "TestScreen" },
            onFrameCaptured = { delivered.add(it) },
        )

        val frame1 = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        val frame2 = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        val frame3 = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }

        assertThat(capturer.deliverIfChanged(frame1, 100L, 64, 64, "TestScreen")).isTrue()
        assertThat(capturer.deliverIfChanged(frame2, 200L, 64, 64, "TestScreen")).isFalse()
        assertThat(capturer.deliverIfChanged(frame3, 300L, 64, 64, "TestScreen")).isTrue()
        assertThat(delivered).hasSize(2)
        delivered.forEach { it.bitmap.recycle() }
        capturer.close()
    }

    @Test
    fun `FrameCapturer detects pixel changes between sampled grid points and resets dedup on resume`() {
        val delivered = mutableListOf<CapturedFrame>()
        val capturer = FrameCapturer(
            mainHandler = Handler(Looper.getMainLooper()),
            workerHandler = Handler(Looper.getMainLooper()),
            rootWindowProvider = { null },
            screenNameProvider = { "TestScreen" },
            onFrameCaptured = { delivered.add(it) },
        )
        capturer.start(ReplayConfiguration.builder().setEnabled(true).build())

        // On 128x128, sampled grid step is 8 (0, 8, 16, 24...). Pixel (19, 19) is strictly between grid points.
        val base = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val interiorChange = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
            setPixel(19, 19, Color.RED)
        }
        assertThat(capturer.deliverIfChanged(base, 100L, 256, 256, "TestScreen")).isTrue()
        assertThat(capturer.deliverIfChanged(interiorChange, 200L, 256, 256, "TestScreen")).isTrue()

        // Pause and resume must clear dedup state so an identical frame is delivered for the new video.
        capturer.pause()
        capturer.resume()
        val afterResume = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
            setPixel(19, 19, Color.RED)
        }
        assertThat(capturer.deliverIfChanged(afterResume, 300L, 256, 256, "TestScreen")).isTrue()
        assertThat(delivered).hasSize(3)
        delivered.forEach { it.bitmap.recycle() }
        capturer.close()
    }

    @Test
    fun `rejects frames arriving while paused or with stale pre-pause captureGeneration`() {
        val exporter = InMemoryLogRecordExporter.create()
        val otel = OpenTelemetrySdk.builder()
            .setLoggerProvider(
                SdkLoggerProvider.builder()
                    .addLogRecordProcessor(SimpleLogRecordProcessor.create(exporter))
                    .build(),
            )
            .build()
        val controller = ReplayController(
            application = RuntimeEnvironment.getApplication(),
            openTelemetry = otel,
            sessionObserver = FakeSessionObserver("00000000-0000-0000-0000-000000000001"),
            sinkFactory = { _, emitter -> FakeReplaySink(emitter) },
            apiLevelProvider = { 33 },
        )
        controller.updateConfiguration(ReplayConfiguration.builder().setEnabled(true).build())
        val genBeforePause = controller.getRecordingGeneration()

        controller.pause()
        val pausedBitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        controller.handleFrame(
            CapturedFrame(
                bitmap = pausedBitmap,
                timestampMs = 1_000L,
                sourceWidth = 64,
                sourceHeight = 64,
                screenName = "MainActivity",
                captureGeneration = genBeforePause,
            ),
        )
        assertThat(pausedBitmap.isRecycled).isTrue()

        // After resume, a stale frame from genBeforePause must still be rejected.
        controller.resume()
        val staleBitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        controller.handleFrame(
            CapturedFrame(
                bitmap = staleBitmap,
                timestampMs = 1_100L,
                sourceWidth = 64,
                sourceHeight = 64,
                screenName = "MainActivity",
                captureGeneration = genBeforePause,
            ),
        )
        assertThat(staleBitmap.isRecycled).isTrue()

        // A fresh frame with the new generation is accepted.
        val freshBitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        controller.handleFrame(
            CapturedFrame(
                bitmap = freshBitmap,
                timestampMs = 1_200L,
                sourceWidth = 64,
                sourceHeight = 64,
                screenName = "MainActivity",
                captureGeneration = controller.getRecordingGeneration(),
            ),
        )
        controller.flush()
        controller.close()

        val events = exporter.finishedLogRecordItems.filter { it.eventName == "elastic.replay.event" }
        assertThat(events).hasSize(1)
    }

    @Test
    fun `invalidates in-flight captures on privacy config update and prevents stale dedup poisoning`() {
        val delivered = mutableListOf<CapturedFrame>()
        val capturer = FrameCapturer(
            mainHandler = Handler(Looper.getMainLooper()),
            workerHandler = Handler(Looper.getMainLooper()),
            rootWindowProvider = { null },
            screenNameProvider = { "TestScreen" },
            onFrameCaptured = { delivered.add(it) },
        )
        capturer.start(ReplayConfiguration.builder().setEnabled(true).setMaskAllText(false).build())

        // Privacy setting changes while an older capture (generation 1) is still in flight.
        capturer.updateConfiguration(ReplayConfiguration.builder().setEnabled(true).setMaskAllText(true).build())

        val staleFrame = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.CYAN) }
        assertThat(
            capturer.deliverIfChanged(
                bitmap = staleFrame,
                timestampMs = 100L,
                sourceWidth = 64,
                sourceHeight = 64,
                screenName = "TestScreen",
                expectedCapturerGeneration = 1L,
            ),
        ).isFalse()
        assertThat(staleFrame.isRecycled).isTrue()

        // The stale rejected frame must NOT have populated the dedup cache for an identical new frame.
        val freshFrame = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.CYAN) }
        assertThat(capturer.deliverIfChanged(freshFrame, 200L, 64, 64, "TestScreen")).isTrue()
        assertThat(delivered).hasSize(1)
        delivered.forEach { it.bitmap.recycle() }
        capturer.close()
    }

    @Test
    fun `privacy config update flushes sink at boundary and preserves rotated unsampled session`() {
        val otel = OpenTelemetrySdk.builder()
            .setLoggerProvider(SdkLoggerProvider.builder().build())
            .build()
        val flushes = mutableListOf<String>()
        val startedSessions = mutableListOf<String?>()
        val fakeSink = object : ReplaySink {
            override val format: String = ReplayLogEmitter.FORMAT_MP4_H264
            override fun startSegment(sessionId: String?, segmentId: String) {
                startedSessions.add(sessionId)
            }
            override fun onFrame(frame: CapturedFrame) {
                frame.bitmap.recycle()
            }
            override fun flush() {
                flushes.add("flush")
            }
            override fun close() = Unit
        }

        // Session A is sampled at 0.5; session B is unsampled at 0.5.
        val sampledSession = "00000000000000000000000000000001"
        val unsampledSession = "000000000000000000000000ffffffff"
        var observerSession = sampledSession
        var rotateOnRead = false
        lateinit var controller: ReplayController
        val observer = object : SessionObserver {
            override fun getCurrentSessionId(): String {
                val snapshot = observerSession
                if (rotateOnRead) {
                    rotateOnRead = false
                    observerSession = unsampledSession
                    controller.onSessionRotated(unsampledSession)
                }
                return snapshot
            }
            override fun addSessionRotationListener(
                listener: SessionObserver.SessionRotationListener,
            ): Closeable = Closeable {}
        }

        controller = ReplayController(
            application = RuntimeEnvironment.getApplication(),
            openTelemetry = otel,
            sessionObserver = observer,
            apiLevelProvider = { 33 },
            sinkFactory = { _, _ -> fakeSink },
        )

        controller.updateConfiguration(
            ReplayConfiguration.builder().setEnabled(true).setSampleRate(0.5).setMaskAllText(false).build(),
        )
        controller.flush()
        val flushesBeforePrivacyChange = flushes.size

        // Tightening masking config without changing sink params must flush the sink at the privacy boundary.
        controller.updateConfiguration(
            ReplayConfiguration.builder().setEnabled(true).setSampleRate(0.5).setMaskAllText(true).build(),
        )
        controller.flush()
        assertThat(flushes.size).isGreaterThan(flushesBeforePrivacyChange + 1)

        // Updating maskViewClasses or unmaskViewClasses must also flush the sink at the privacy boundary.
        val flushesBeforeMaskClasses = flushes.size
        controller.updateConfiguration(
            ReplayConfiguration.builder()
                .setEnabled(true)
                .setSampleRate(0.5)
                .setMaskAllText(true)
                .setMaskViewClasses(setOf(android.view.View::class.java))
                .build(),
        )
        controller.flush()
        assertThat(flushes.size).isGreaterThan(flushesBeforeMaskClasses + 1)

        val flushesBeforeUnmaskClasses = flushes.size
        controller.updateConfiguration(
            ReplayConfiguration.builder()
                .setEnabled(true)
                .setSampleRate(0.5)
                .setMaskAllText(true)
                .setMaskViewClasses(setOf(android.view.View::class.java))
                .setUnmaskViewClasses(setOf(android.widget.TextView::class.java))
                .build(),
        )
        controller.flush()
        assertThat(flushes.size).isGreaterThan(flushesBeforeUnmaskClasses + 1)

        // Simulate rotation from sampled A -> unsampled B right after observedSessionId snapshot.
        rotateOnRead = true
        controller.updateConfiguration(
            ReplayConfiguration.builder().setEnabled(true).setSampleRate(0.5).setMaskAllImages(false).build(),
        )
        controller.flush()
        assertThat(controller.isRecording()).isFalse()
        assertThat(startedSessions).containsExactly(sampledSession)
        controller.close()
    }

    @Test
    fun `WindowWatcher marshals background-thread start and close onto the main thread`() {
        val watcher = co.elastic.otel.android.replay.internal.window.WindowWatcher(
            onDraw = {},
        )
        val bgError = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val worker = Thread {
            try {
                watcher.start()
                watcher.close()
            } catch (t: Throwable) {
                bgError.set(t)
            }
        }
        worker.start()
        worker.join(5_000L)
        assertThat(bgError.get()).isNull()
        org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `updating frameRate while recording recreates video sink with new rate`() {
        val otel = OpenTelemetrySdk.builder()
            .setLoggerProvider(SdkLoggerProvider.builder().build())
            .build()
        val createdFrameRates = mutableListOf<Int>()
        val controller = ReplayController(
            application = RuntimeEnvironment.getApplication(),
            openTelemetry = otel,
            sessionObserver = FakeSessionObserver("00000000-0000-0000-0000-000000000001"),
            sinkFactory = { config, emitter ->
                createdFrameRates.add(config.frameRate)
                FakeReplaySink(emitter)
            },
            apiLevelProvider = { 33 },
        )

        controller.updateConfiguration(ReplayConfiguration.builder().setEnabled(true).setFrameRate(1).build())
        controller.updateConfiguration(ReplayConfiguration.builder().setEnabled(true).setFrameRate(2).build())
        assertThat(controller.awaitPendingTeardownForTest()).isTrue()
        assertThat(createdFrameRates).containsExactly(1, 2)
        controller.close()
    }

    @Test
    fun `explicit flush while recording resets FrameCapturer dedup state so static screens resume capture`() {
        val otel = OpenTelemetrySdk.builder()
            .setLoggerProvider(SdkLoggerProvider.builder().build())
            .build()
        val controller = ReplayController(
            application = RuntimeEnvironment.getApplication(),
            openTelemetry = otel,
            sessionObserver = FakeSessionObserver("00000000-0000-0000-0000-000000000001"),
            sinkFactory = { _, emitter -> FakeReplaySink(emitter) },
            apiLevelProvider = { 33 },
        )

        controller.updateConfiguration(ReplayConfiguration.builder().setEnabled(true).build())
        val capturer = controller.getFrameCapturerForTest()!!
        val initialFrame = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.MAGENTA) }
        assertThat(capturer.deliverIfChanged(initialFrame, 100L, 64, 64, "StaticScreen")).isTrue()

        // Before flush, an identical static frame is deduplicated.
        val duplicateFrame = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.MAGENTA) }
        assertThat(capturer.deliverIfChanged(duplicateFrame, 200L, 64, 64, "StaticScreen")).isFalse()

        // After an explicit flush while still recording, dedup state is cleared and dirty is re-armed.
        controller.flush()
        assertThat(capturer.isDirty()).isTrue()
        val reseededFrame = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.MAGENTA) }
        assertThat(capturer.deliverIfChanged(reseededFrame, 300L, 64, 64, "StaticScreen")).isTrue()

        controller.close()
    }

    @Test
    fun `FrameCapturer rearmDirtyIfValid restores dirty state only while capture generation is current`() {
        val capturer = FrameCapturer(
            mainHandler = Handler(Looper.getMainLooper()),
            workerHandler = Handler(Looper.getMainLooper()),
            rootWindowProvider = { null },
            screenNameProvider = { "TestScreen" },
            onFrameCaptured = { it.bitmap.recycle() },
        )
        capturer.start(ReplayConfiguration.builder().setEnabled(true).build())
        val gen = capturer.getCaptureGeneration()

        // Simulate a tick consuming dirty before a transient PixelCopy failure.
        val dirtyField = FrameCapturer::class.java.getDeclaredField("dirty").apply { isAccessible = true }
        val dirtyFlag = dirtyField.get(capturer) as java.util.concurrent.atomic.AtomicBoolean
        dirtyFlag.set(false)

        capturer.rearmDirtyIfValid(gen)
        assertThat(capturer.isDirty()).isTrue()

        // Once paused (generation bumped), a stale failure must NOT re-arm dirty.
        capturer.pause()
        dirtyFlag.set(false)
        capturer.rearmDirtyIfValid(gen)
        assertThat(capturer.isDirty()).isFalse()

        capturer.close()
    }

    @Test
    fun `FrameCapturer cancelPendingFrameCallback cancels only stale generations without stranding newer in-flight captures`() {
        val capturer = FrameCapturer(
            mainHandler = Handler(Looper.getMainLooper()),
            workerHandler = Handler(Looper.getMainLooper()),
            rootWindowProvider = { null },
            screenNameProvider = { "TestScreen" },
            onFrameCaptured = { it.bitmap.recycle() },
        )
        capturer.start(ReplayConfiguration.builder().setEnabled(true).build())

        val pendingField = FrameCapturer::class.java.getDeclaredField("pendingFrameCallback").apply { isAccessible = true }
        val inFlightField = FrameCapturer::class.java.getDeclaredField("inFlightCaptureId").apply { isAccessible = true }
        val pendingClass = Class.forName(
            "co.elastic.otel.android.replay.internal.capture.FrameCapturer\$PendingFrameCallback",
        )
        val pendingCtor = pendingClass.getDeclaredConstructor(
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            android.view.Choreographer.FrameCallback::class.java,
        ).apply { isAccessible = true }

        val inFlightId = inFlightField.get(capturer) as java.util.concurrent.atomic.AtomicLong
        val newGen = capturer.getCaptureGeneration() + 1L
        val newCallback = android.view.Choreographer.FrameCallback {}
        val newPending = pendingCtor.newInstance(newGen, 42L, newCallback)
        inFlightId.set(42L)
        pendingField.set(capturer, newPending)

        // A stale cancellation targeting generations < newGen must leave the newer callback and in-flight ID intact.
        capturer.cancelPendingFrameCallback(invalidatedBeforeGeneration = newGen)
        assertThat(pendingField.get(capturer)).isSameAs(newPending)
        assertThat(inFlightId.get()).isEqualTo(42L)

        // A cancellation targeting generations < newGen + 1 must clear both pending callback and its in-flight ID.
        capturer.cancelPendingFrameCallback(invalidatedBeforeGeneration = newGen + 1L)
        assertThat(pendingField.get(capturer)).isNull()
        assertThat(inFlightId.get()).isEqualTo(0L)

        capturer.close()
    }

    @Test
    fun `WindowWatcher unwatches fallback root view and notifies onRootRemoved on unwatch and detach`() {
        val removedRoots = mutableListOf<android.view.View>()
        val watcher = co.elastic.otel.android.replay.internal.window.WindowWatcher(
            onDraw = {},
            onRootRemoved = { removedRoots.add(it) },
        )
        watcher.start()
        val activityController = org.robolectric.Robolectric.buildActivity(ScreenNameTrackerTest.SampleActivity::class.java)
            .create()
            .start()
            .resume()
        val activity = activityController.get()
        val rootView = activity.window.decorView

        watcher.watchRootView(rootView)
        org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertThat(watcher.trackedDrawListenerCount()).isEqualTo(1)
        assertThat(watcher.trackedDetachListenerCount()).isEqualTo(1)

        // Explicit unwatchRootView removes draw and detach listeners and notifies onRootRemoved.
        watcher.unwatchRootView(rootView)
        org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertThat(watcher.trackedDrawListenerCount()).isEqualTo(0)
        assertThat(watcher.trackedDetachListenerCount()).isEqualTo(0)
        assertThat(removedRoots).hasSize(1)

        // Re-watching and detaching the root view also cleans up and invalidates capture.
        watcher.watchRootView(rootView)
        org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertThat(watcher.trackedDrawListenerCount()).isEqualTo(1)

        val detachListenersField = co.elastic.otel.android.replay.internal.window.WindowWatcher::class.java
            .getDeclaredField("detachListeners")
            .apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val detachListener = (detachListenersField.get(watcher) as java.util.WeakHashMap<android.view.View, android.view.View.OnAttachStateChangeListener>)[rootView]!!
        detachListener.onViewDetachedFromWindow(rootView)
        org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertThat(watcher.trackedDrawListenerCount()).isEqualTo(0)
        assertThat(watcher.trackedDetachListenerCount()).isEqualTo(0)
        assertThat(removedRoots).hasSize(2)

        activityController.pause().stop().destroy()
        watcher.close()
    }

    @Test
    fun `redundant resume while already recording does not advance recordingGeneration or drop in-flight frames`() {
        val exporter = InMemoryLogRecordExporter.create()
        val otel = OpenTelemetrySdk.builder()
            .setLoggerProvider(
                SdkLoggerProvider.builder()
                    .addLogRecordProcessor(SimpleLogRecordProcessor.create(exporter))
                    .build(),
            )
            .build()
        val controller = ReplayController(
            application = RuntimeEnvironment.getApplication(),
            openTelemetry = otel,
            sessionObserver = FakeSessionObserver("sess-redundant-resume"),
            clockMs = { 10_000L },
            sinkFactory = { _, emitter -> FakeReplaySink(emitter) },
            apiLevelProvider = { 33 },
        )

        controller.updateConfiguration(
            ReplayConfiguration.builder().setEnabled(true).setSampleRate(1.0).build(),
        )
        assertThat(controller.isRecording()).isTrue()

        val genBeforeResume = controller.getRecordingGeneration()
        controller.resume()
        assertThat(controller.getRecordingGeneration()).isEqualTo(genBeforeResume)

        // An in-flight frame captured before the redundant resume() must still be accepted.
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        controller.handleFrame(
            CapturedFrame(
                bitmap = bitmap,
                timestampMs = 10_500L,
                sourceWidth = 16,
                sourceHeight = 16,
                screenName = "MainActivity",
                captureGeneration = genBeforeResume,
            ),
        )
        controller.flush()
        val videoEvents = exporter.finishedLogRecordItems.filter {
            it.attributes.get(ReplayLogEmitter.ATTR_EVENT_TYPE) == Mp4VideoSink.VIDEO_EVENT_TYPE
        }
        assertThat(videoEvents).hasSize(1)

        controller.close()
    }

    @Test
    fun `sinkConfigChanged finishes closing old sink before creating new sink and does not block main thread`() {
        val otel = OpenTelemetrySdk.builder()
            .setLoggerProvider(SdkLoggerProvider.builder().build())
            .build()
        val lifecycleEvents = CopyOnWriteArrayList<String>()
        val closeEntered = java.util.concurrent.CountDownLatch(1)
        val allowCloseFinish = java.util.concurrent.CountDownLatch(1)
        val sinkNumber = AtomicInteger(0)

        val controller = ReplayController(
            application = RuntimeEnvironment.getApplication(),
            openTelemetry = otel,
            sessionObserver = FakeSessionObserver("00000000-0000-0000-0000-000000000001"),
            sinkFactory = { _, _ ->
                val id = sinkNumber.incrementAndGet()
                lifecycleEvents.add("create-$id")
                object : ReplaySink {
                    override val format: String = ReplayLogEmitter.FORMAT_MP4_H264
                    override fun startSegment(sessionId: String?, segmentId: String) = Unit
                    override fun onFrame(frame: CapturedFrame) {
                        frame.bitmap.recycle()
                    }
                    override fun flush() = Unit
                    override fun close() {
                        lifecycleEvents.add("close-start-$id")
                        if (id == 1) {
                            closeEntered.countDown()
                            allowCloseFinish.await(5, java.util.concurrent.TimeUnit.SECONDS)
                        }
                        lifecycleEvents.add("close-end-$id")
                    }
                }
            },
            apiLevelProvider = { 33 },
            isMainThread = { true },
        )

        controller.updateConfiguration(ReplayConfiguration.builder().setEnabled(true).setFrameRate(1).build())
        // Reconfiguring sink parameters on the main thread must return immediately while sink-1 is still closing.
        controller.updateConfiguration(ReplayConfiguration.builder().setEnabled(true).setFrameRate(2).build())

        assertThat(closeEntered.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue()
        // New sink must NOT be created while the old sink is still tearing down.
        assertThat(lifecycleEvents).containsExactly("create-1", "close-start-1")

        allowCloseFinish.countDown()
        assertThat(controller.awaitPendingTeardownForTest(5_000L)).isTrue()
        assertThat(lifecycleEvents).containsExactly("create-1", "close-start-1", "close-end-1", "create-2")
        assertThat(controller.isRecording()).isTrue()

        controller.close()
    }

    @Test
    fun `maskView and unmaskView preserve untyped view tag, skip no-ops, and avoid flushing on detached or unmask calls`() {
        val otel = OpenTelemetrySdk.builder()
            .setLoggerProvider(SdkLoggerProvider.builder().build())
            .build()
        val flushCount = AtomicInteger(0)
        val controller = ReplayController(
            application = RuntimeEnvironment.getApplication(),
            openTelemetry = otel,
            sessionObserver = FakeSessionObserver("00000000-0000-0000-0000-000000000001"),
            sinkFactory = { _, _ ->
                object : ReplaySink {
                    override val format: String = ReplayLogEmitter.FORMAT_MP4_H264
                    override fun startSegment(sessionId: String?, segmentId: String) = Unit
                    override fun onFrame(frame: CapturedFrame) {
                        frame.bitmap.recycle()
                    }
                    override fun flush() {
                        flushCount.incrementAndGet()
                    }
                    override fun close() = Unit
                }
            },
            apiLevelProvider = { 33 },
        )

        ElasticSessionReplay.attachController(controller)
        try {
            ElasticSessionReplay.configure(ReplayConfiguration.builder().setEnabled(true).build())
            controller.flush()
            val flushesAfterStart = flushCount.get()

            // Detached view (e.g. RecyclerView.onBindViewHolder before attach) does not flush the sink
            // and preserves the host app's untyped View.tag.
            val detachedView = android.widget.TextView(RuntimeEnvironment.getApplication()).apply {
                tag = "host-view-holder-tag"
            }
            val genBeforeDetached = controller.getRecordingGeneration()
            ElasticSessionReplay.maskView(detachedView)
            controller.flush()
            assertThat(detachedView.tag).isEqualTo("host-view-holder-tag")
            assertThat(controller.getRecordingGeneration()).isGreaterThan(genBeforeDetached)
            // Only the explicit controller.flush() ran — no extra flush from detached maskView.
            assertThat(flushCount.get()).isEqualTo(flushesAfterStart + 1)

            // Repeated maskView on the same view is a pure no-op (no generation bump, no flush).
            val genAfterFirstMask = controller.getRecordingGeneration()
            val flushesBeforeNoOp = flushCount.get()
            ElasticSessionReplay.maskView(detachedView)
            assertThat(controller.getRecordingGeneration()).isEqualTo(genAfterFirstMask)
            assertThat(flushCount.get()).isEqualTo(flushesBeforeNoOp)

            // Attached visible view transitioning to masked flushes the sink at the privacy boundary.
            val activityController = org.robolectric.Robolectric.buildActivity(ScreenNameTrackerTest.SampleActivity::class.java)
                .setup()
            val attachedView = android.widget.TextView(activityController.get()).apply {
                tag = "attached-holder"
            }
            activityController.get().setContentView(attachedView)
            assertThat(attachedView.isAttachedToWindow).isTrue()
            val flushesBeforeVisibleMask = flushCount.get()
            ElasticSessionReplay.maskView(attachedView)
            controller.flush()
            assertThat(attachedView.tag).isEqualTo("attached-holder")
            // 1 flush from maskView + 1 explicit controller.flush().
            assertThat(flushCount.get()).isEqualTo(flushesBeforeVisibleMask + 2)

            // unmaskView updates the tag and invalidates dedup without flushing MediaCodec.
            val flushesBeforeUnmask = flushCount.get()
            val genBeforeUnmask = controller.getRecordingGeneration()
            ElasticSessionReplay.unmaskView(attachedView)
            controller.flush()
            assertThat(attachedView.tag).isEqualTo("attached-holder")
            assertThat(controller.getRecordingGeneration()).isGreaterThan(genBeforeUnmask)
            assertThat(flushCount.get()).isEqualTo(flushesBeforeUnmask + 1)

            activityController.pause().stop().destroy()
        } finally {
            ElasticSessionReplay.configure(ReplayConfiguration.disabled())
            ElasticSessionReplay.detachController(controller)
            controller.close()
        }
    }

    @Test
    fun `handleFrame enqueues frames strictly before subsequent pause flush`() {
        val otel = OpenTelemetrySdk.builder()
            .setLoggerProvider(SdkLoggerProvider.builder().build())
            .build()
        val orderedEvents = CopyOnWriteArrayList<String>()
        val controller = ReplayController(
            application = RuntimeEnvironment.getApplication(),
            openTelemetry = otel,
            sessionObserver = FakeSessionObserver("00000000-0000-0000-0000-000000000001"),
            sinkFactory = { _, _ ->
                object : ReplaySink {
                    override val format: String = ReplayLogEmitter.FORMAT_MP4_H264
                    override fun startSegment(sessionId: String?, segmentId: String) = Unit
                    override fun onFrame(frame: CapturedFrame) {
                        orderedEvents.add("frame-${frame.timestampMs}")
                        frame.bitmap.recycle()
                    }
                    override fun flush() {
                        orderedEvents.add("flush")
                    }
                    override fun close() = Unit
                }
            },
            apiLevelProvider = { 33 },
        )

        controller.updateConfiguration(ReplayConfiguration.builder().setEnabled(true).build())
        val gen = controller.getRecordingGeneration()
        controller.handleFrame(
            CapturedFrame(
                bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888),
                timestampMs = 42L,
                sourceWidth = 32,
                sourceHeight = 32,
                screenName = "Main",
                captureGeneration = gen,
            ),
        )
        controller.pause()
        controller.flush()

        val frameIndex = orderedEvents.indexOf("frame-42")
        val pauseFlushIndex = orderedEvents.lastIndexOf("flush")
        assertThat(frameIndex).isGreaterThanOrEqualTo(0)
        assertThat(pauseFlushIndex).isGreaterThan(frameIndex)
        controller.close()
    }

    @Test
    fun `ignores stale configuration version so older enabled config cannot override newer opt-out`() {
        val otel = OpenTelemetrySdk.builder()
            .setLoggerProvider(SdkLoggerProvider.builder().build())
            .build()
        val controller = ReplayController(
            application = RuntimeEnvironment.getApplication(),
            openTelemetry = otel,
            sessionObserver = FakeSessionObserver("00000000-0000-0000-0000-000000000001"),
            sinkFactory = { _, emitter -> FakeReplaySink(emitter) },
            apiLevelProvider = { 33 },
        )

        // Newer opt-out (version 2) arrives before an older enabled snapshot (version 1).
        controller.updateConfiguration(ReplayConfiguration.disabled(), version = 2L)
        assertThat(controller.isRecording()).isFalse()

        controller.updateConfiguration(ReplayConfiguration.builder().setEnabled(true).build(), version = 1L)
        assertThat(controller.isRecording()).isFalse()

        // Newer version 3 applies normally.
        controller.updateConfiguration(ReplayConfiguration.builder().setEnabled(true).build(), version = 3L)
        assertThat(controller.isRecording()).isTrue()

        controller.close()
    }

    @Test
    fun `sync teardown waits for old sink close even if caller wait is interrupted`() {
        val otel = OpenTelemetrySdk.builder()
            .setLoggerProvider(SdkLoggerProvider.builder().build())
            .build()
        val lifecycleEvents = CopyOnWriteArrayList<String>()
        val closeEntered = java.util.concurrent.CountDownLatch(1)
        val allowCloseFinish = java.util.concurrent.CountDownLatch(1)
        val sinkNumber = AtomicInteger(0)

        val controller = ReplayController(
            application = RuntimeEnvironment.getApplication(),
            openTelemetry = otel,
            sessionObserver = FakeSessionObserver("00000000-0000-0000-0000-000000000001"),
            sinkFactory = { _, _ ->
                val id = sinkNumber.incrementAndGet()
                lifecycleEvents.add("create-$id")
                object : ReplaySink {
                    override val format: String = ReplayLogEmitter.FORMAT_MP4_H264
                    override fun startSegment(sessionId: String?, segmentId: String) = Unit
                    override fun onFrame(frame: CapturedFrame) {
                        frame.bitmap.recycle()
                    }
                    override fun flush() = Unit
                    override fun close() {
                        lifecycleEvents.add("close-start-$id")
                        if (id == 1) {
                            closeEntered.countDown()
                            allowCloseFinish.await(5, java.util.concurrent.TimeUnit.SECONDS)
                        }
                        lifecycleEvents.add("close-end-$id")
                    }
                }
            },
            apiLevelProvider = { 33 },
            isMainThread = { false },
        )

        controller.updateConfiguration(ReplayConfiguration.builder().setEnabled(true).setFrameRate(1).build())

        val callerDone = java.util.concurrent.CountDownLatch(1)
        val bgCaller = Thread {
            controller.updateConfiguration(ReplayConfiguration.builder().setEnabled(true).setFrameRate(2).build())
            callerDone.countDown()
        }
        bgCaller.start()
        assertThat(closeEntered.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue()

        // Interrupt the background caller while sink-1 is still closing.
        bgCaller.interrupt()
        assertThat(callerDone.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue()

        // Replacement sink-2 must STILL not have been created until sink-1 finishes closing.
        assertThat(lifecycleEvents).containsExactly("create-1", "close-start-1")

        allowCloseFinish.countDown()
        assertThat(controller.awaitPendingTeardownForTest(5_000L)).isTrue()
        assertThat(lifecycleEvents).containsExactly("create-1", "close-start-1", "close-end-1", "create-2")
        controller.close()
    }

    @Test
    fun `sink-only restart preserves resumed activity window tracking and re-attaches draw listener`() {
        val otel = OpenTelemetrySdk.builder()
            .setLoggerProvider(SdkLoggerProvider.builder().build())
            .build()
        val controller = ReplayController(
            application = RuntimeEnvironment.getApplication(),
            openTelemetry = otel,
            sessionObserver = FakeSessionObserver("00000000-0000-0000-0000-000000000001"),
            sinkFactory = { _, emitter -> FakeReplaySink(emitter) },
            apiLevelProvider = { 33 },
        )

        controller.updateConfiguration(
            ReplayConfiguration.builder().setEnabled(true).setFrameRate(1).setVideoBitRate(250_000).build(),
        )
        val activityController = org.robolectric.Robolectric.buildActivity(ScreenNameTrackerTest.SampleActivity::class.java)
            .setup()
        val activity = activityController.get()
        org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()

        val trackerBefore = controller.getScreenNameTrackerForTest()
        assertThat(trackerBefore?.getResumedActivityWindow()).isEqualTo(activity.window.decorView to activity.window)
        assertThat(trackerBefore?.getScreenName()).isEqualTo("SampleActivity")

        // Change frameRate and videoBitRate while the activity remains resumed.
        controller.updateConfiguration(
            ReplayConfiguration.builder().setEnabled(true).setFrameRate(2).setVideoBitRate(500_000).build(),
        )
        assertThat(controller.awaitPendingTeardownForTest()).isTrue()
        org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertThat(controller.isRecording()).isTrue()
        val trackerAfter = controller.getScreenNameTrackerForTest()
        assertThat(trackerAfter).isSameAs(trackerBefore)
        assertThat(trackerAfter?.getResumedActivityWindow()).isEqualTo(activity.window.decorView to activity.window)
        assertThat(trackerAfter?.getScreenName()).isEqualTo("SampleActivity")
        assertThat(trackerAfter?.isInForeground()).isTrue()
        assertThat(controller.getWindowWatcherForTest()?.trackedDrawListenerCount()).isGreaterThanOrEqualTo(1)

        // Disabling replay cleanly closes and clears the lifecycle tracker.
        controller.updateConfiguration(ReplayConfiguration.disabled())
        assertThat(controller.awaitPendingTeardownForTest()).isTrue()
        assertThat(controller.getScreenNameTrackerForTest()).isNull()

        activityController.pause().stop().destroy()
        controller.close()
    }

    @Test
    fun `foreground entry refreshes expired session before resuming and updates sampling decision`() {
        val exporter = InMemoryLogRecordExporter.create()
        val otel = OpenTelemetrySdk.builder()
            .setLoggerProvider(
                SdkLoggerProvider.builder()
                    .addLogRecordProcessor(SimpleLogRecordProcessor.create(exporter))
                    .build(),
            )
            .build()

        // Deterministic session IDs at 0.5 sample rate: low 32-bit hex is sampled, high is unsampled.
        val sampledId = "00000000-0000-0000-0000-000000000001"
        val unsampledId = "00000000-0000-0000-0000-0000ffffffff"
        assertThat(ReplaySampler.shouldSample(sampledId, 0.5)).isTrue()
        assertThat(ReplaySampler.shouldSample(unsampledId, 0.5)).isFalse()

        var nowMs = 1_000L
        var currentSession = sampledId
        var expired = false
        val sessionListeners = CopyOnWriteArrayList<SessionObserver.SessionRotationListener>()
        val expiringObserver = object : SessionObserver {
            override fun getCurrentSessionId(): String? {
                if (expired && currentSession == sampledId) {
                    currentSession = unsampledId
                    sessionListeners.forEach { it.onSessionRotated(unsampledId) }
                }
                return currentSession
            }

            override fun addSessionRotationListener(
                listener: SessionObserver.SessionRotationListener,
            ): Closeable {
                sessionListeners.add(listener)
                return Closeable { sessionListeners.remove(listener) }
            }
        }

        val controller = ReplayController(
            application = RuntimeEnvironment.getApplication(),
            openTelemetry = otel,
            sessionObserver = expiringObserver,
            monotonicClockMs = { nowMs },
            sinkFactory = { _, emitter -> FakeReplaySink(emitter) },
            apiLevelProvider = { 33 },
        )

        val activityController = org.robolectric.Robolectric.buildActivity(
            ScreenNameTrackerTest.SampleActivity::class.java,
        ).setup()

        controller.updateConfiguration(
            ReplayConfiguration.builder().setEnabled(true).setSampleRate(0.5).build(),
        )
        controller.flush()
        assertThat(controller.isRecording()).isTrue()

        // Move app to background, advance past idle timeout without any other telemetry calling getCurrentSessionId().
        activityController.pause().stop()
        assertThat(controller.isRecording()).isFalse()
        nowMs += 31 * 60_000L
        expired = true

        // Returning to foreground must refresh the session outside the lock and apply the new (unsampled) policy.
        activityController.start().resume()
        controller.flush()
        assertThat(controller.isRecording()).isFalse()

        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        controller.handleFrame(CapturedFrame(bitmap, nowMs, 16, 16, "SampleActivity"))
        controller.flush()
        assertThat(bitmap.isRecycled).isTrue()
        assertThat(exporter.finishedLogRecordItems.filter { it.eventName == ReplayLogEmitter.EVENT_REPLAY_EVENT }).isEmpty()

        activityController.pause().stop().destroy()
        controller.close()
    }

    @Test
    fun `active recording refreshes expired session without relying on other instrumentation`() {
        val exporter = InMemoryLogRecordExporter.create()
        val otel = OpenTelemetrySdk.builder()
            .setLoggerProvider(
                SdkLoggerProvider.builder()
                    .addLogRecordProcessor(SimpleLogRecordProcessor.create(exporter))
                    .build(),
            )
            .build()

        var nowMs = 1_000L
        var currentSession = "session-active-1"
        var expired = false
        val sessionListeners = CopyOnWriteArrayList<SessionObserver.SessionRotationListener>()
        val expiringObserver = object : SessionObserver {
            override fun getCurrentSessionId(): String? {
                if (expired && currentSession == "session-active-1") {
                    currentSession = "session-active-2"
                    sessionListeners.forEach { it.onSessionRotated(currentSession) }
                }
                return currentSession
            }

            override fun addSessionRotationListener(
                listener: SessionObserver.SessionRotationListener,
            ): Closeable {
                sessionListeners.add(listener)
                return Closeable { sessionListeners.remove(listener) }
            }
        }

        val controller = ReplayController(
            application = RuntimeEnvironment.getApplication(),
            openTelemetry = otel,
            sessionObserver = expiringObserver,
            monotonicClockMs = { nowMs },
            sinkFactory = { _, emitter -> FakeReplaySink(emitter) },
            apiLevelProvider = { 33 },
            sessionRefreshIntervalMs = 5_000L,
        )

        controller.updateConfiguration(
            ReplayConfiguration.builder().setEnabled(true).setSampleRate(1.0).build(),
        )
        controller.flush()

        val initialSegId = controller.getCurrentSegmentId()
        assertThat(initialSegId).isNotNull()

        // Advance past sessionRefreshIntervalMs and mark session expired.
        nowMs += 6_000L
        expired = true
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        controller.handleFrame(CapturedFrame(bitmap, nowMs, 16, 16, "MainActivity"))
        controller.flush()

        val rotatedSegId = controller.getCurrentSegmentId()
        assertThat(rotatedSegId).isNotNull()
        assertThat(rotatedSegId).isNotEqualTo(initialSegId)

        val sessionIdKey = io.opentelemetry.api.common.AttributeKey.stringKey("session.id")
        val startSessions = exporter.finishedLogRecordItems
            .filter { it.eventName == ReplayLogEmitter.EVENT_REPLAY_START }
            .map { it.attributes.get(sessionIdKey) }
        assertThat(startSessions).containsExactly("session-active-1", "session-active-2")

        val eventSessions = exporter.finishedLogRecordItems
            .filter { it.eventName == ReplayLogEmitter.EVENT_REPLAY_EVENT }
            .map { it.attributes.get(sessionIdKey) }
        assertThat(eventSessions).containsExactly("session-active-2")

        controller.close()
    }

    @Test
    fun `stale session snapshot with older revision cannot overwrite newer session state`() {
        val exporter = InMemoryLogRecordExporter.create()
        val otel = OpenTelemetrySdk.builder()
            .setLoggerProvider(
                SdkLoggerProvider.builder()
                    .addLogRecordProcessor(SimpleLogRecordProcessor.create(exporter))
                    .build(),
            )
            .build()

        var snapshot = SessionObserver.SessionSnapshot("00000000-0000-0000-0000-000000000001", revision = 1L)
        val snapshotListeners = CopyOnWriteArrayList<SessionObserver.SessionSnapshotRotationListener>()
        val versionedObserver = object : SessionObserver {
            override fun getCurrentSessionId(): String? = snapshot.sessionId
            override fun getCurrentSessionSnapshot(): SessionObserver.SessionSnapshot = snapshot
            override fun addSessionRotationListener(
                listener: SessionObserver.SessionRotationListener,
            ): Closeable = Closeable {}

            override fun addSessionSnapshotRotationListener(
                listener: SessionObserver.SessionSnapshotRotationListener,
            ): Closeable {
                snapshotListeners.add(listener)
                return Closeable { snapshotListeners.remove(listener) }
            }
        }

        val controller = ReplayController(
            application = RuntimeEnvironment.getApplication(),
            openTelemetry = otel,
            sessionObserver = versionedObserver,
            sinkFactory = { _, emitter -> FakeReplaySink(emitter) },
            apiLevelProvider = { 33 },
        )

        controller.updateConfiguration(
            ReplayConfiguration.builder().setEnabled(true).setSampleRate(1.0).build(),
        )
        controller.flush()

        // Advance to revision 2 (session B).
        val sessionB = SessionObserver.SessionSnapshot("00000000-0000-0000-0000-000000000002", revision = 2L)
        snapshot = sessionB
        snapshotListeners.forEach { it.onSessionRotated(sessionB) }
        controller.flush()
        val segmentB = controller.getCurrentSegmentId()

        // Deliver a delayed/stale callback for revision 1 (session A) after revision 2 is already active.
        val staleSessionA = SessionObserver.SessionSnapshot("00000000-0000-0000-0000-000000000001", revision = 1L)
        snapshotListeners.forEach { it.onSessionRotated(staleSessionA) }
        controller.flush()

        assertThat(controller.getCurrentSegmentId()).isEqualTo(segmentB)
        val sessionIdKey = io.opentelemetry.api.common.AttributeKey.stringKey("session.id")
        val startSessions = exporter.finishedLogRecordItems
            .filter { it.eventName == ReplayLogEmitter.EVENT_REPLAY_START }
            .map { it.attributes.get(sessionIdKey) }
        assertThat(startSessions).containsExactly(
            "00000000-0000-0000-0000-000000000001",
            "00000000-0000-0000-0000-000000000002",
        )

        controller.close()
    }
}
