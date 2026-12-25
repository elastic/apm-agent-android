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
package co.elastic.otel.android.replay.internal.capture

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import co.elastic.otel.android.replay.ReplayConfiguration
import java.util.ArrayDeque
import org.assertj.core.api.Assertions.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FrameCapturerTest {

    private data class PendingCopy(
        val bitmap: Bitmap,
        val onFinished: (Int) -> Unit,
    )

    private class CaptureHarness {
        val activityController = Robolectric.buildActivity(Activity::class.java).setup()
        val activity: Activity = activityController.get()
        val root = FrameLayout(activity)
        val secretText = TextView(activity).apply { text = "SECRET" }
        val pendingCopies = ArrayDeque<PendingCopy>()
        val capturedFrames = mutableListOf<CapturedFrame>()
        var throwOnRequest: Throwable? = null
        var nextFillColor: Int = Color.RED

        init {
            root.addView(secretText)
            activity.setContentView(root)
            layoutAt(0, 0, 120, 40)
        }

        fun layoutAt(left: Int, top: Int, right: Int, bottom: Int) {
            val decor = activity.window.decorView
            decor.measure(
                View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY),
            )
            decor.layout(0, 0, 200, 200)
            root.measure(
                View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY),
            )
            root.layout(0, 0, 200, 200)
            secretText.layout(left, top, right, bottom)
            shadowOf(Looper.getMainLooper()).idle()
        }

        fun createCapturer(): FrameCapturer {
            val mainHandler = Handler(Looper.getMainLooper())
            return FrameCapturer(
                mainHandler = mainHandler,
                workerHandler = mainHandler,
                rootWindowProvider = { activity.window.decorView to activity.window },
                screenNameProvider = { "TestScreen" },
                onFrameCaptured = { capturedFrames.add(it) },
                clockMs = { 1_000L },
                monotonicClockMs = { 1_000L },
                pixelCopyRequester = { _, bitmap, onFinished, _ ->
                    throwOnRequest?.let { throw it }
                    bitmap.eraseColor(nextFillColor)
                    pendingCopies.addLast(PendingCopy(bitmap, onFinished))
                },
            )
        }

        fun drainMainLooper() {
            shadowOf(Looper.getMainLooper()).idle()
        }

        fun tearDown(capturer: FrameCapturer) {
            capturer.close()
            capturedFrames.forEach { if (!it.bitmap.isRecycled) it.bitmap.recycle() }
            activityController.pause().stop().destroy()
        }
    }

    private fun defaultConfig(maskAllText: Boolean = true): ReplayConfiguration =
        ReplayConfiguration.builder()
            .setEnabled(true)
            .setMaskAllText(maskAllText)
            .setScale(1.0f)
            .setFrameRate(1)
            .build()

    @Test
    fun `rejects capture and recycles bitmap when mask bounds shift between request and completion`() {
        val harness = CaptureHarness()
        val capturer = harness.createCapturer()
        try {
            capturer.start(defaultConfig())
            harness.drainMainLooper()

            assertThat(harness.pendingCopies).hasSize(1)
            assertThat(capturer.isCaptureInFlightForTest()).isTrue()

            // Shift masked TextView while PixelCopy is still in flight.
            val firstCopy = harness.pendingCopies.removeFirst()
            harness.layoutAt(0, 80, 120, 120)
            firstCopy.onFinished(PixelCopy.SUCCESS)
            harness.drainMainLooper()

            assertThat(harness.capturedFrames).isEmpty()
            assertThat(firstCopy.bitmap.isRecycled).isTrue()
            assertThat(capturer.isCaptureInFlightForTest()).isFalse()
            assertThat(capturer.isDirty()).isTrue()

            // Subsequent capture with stable layout succeeds and emits a masked frame.
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
            assertThat(harness.pendingCopies).hasSize(1)
            val secondCopy = harness.pendingCopies.removeFirst()
            secondCopy.onFinished(PixelCopy.SUCCESS)
            harness.drainMainLooper()

            assertThat(harness.capturedFrames).hasSize(1)
            assertThat(capturer.isCaptureInFlightForTest()).isFalse()
        } finally {
            harness.tearDown(capturer)
        }
    }

    @Test
    fun `rejects capture when FLAG_SECURE is added between request and completion`() {
        val harness = CaptureHarness()
        val capturer = harness.createCapturer()
        try {
            capturer.start(defaultConfig())
            harness.drainMainLooper()

            assertThat(harness.pendingCopies).hasSize(1)
            val firstCopy = harness.pendingCopies.removeFirst()

            // Window becomes secure before PixelCopy callback arrives.
            harness.activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            firstCopy.onFinished(PixelCopy.SUCCESS)
            harness.drainMainLooper()

            assertThat(harness.capturedFrames).isEmpty()
            assertThat(firstCopy.bitmap.isRecycled).isTrue()
            assertThat(capturer.isCaptureInFlightForTest()).isFalse()
            assertThat(capturer.isDirty()).isTrue()

            // Subsequent tick delivers the secure placeholder without invoking PixelCopy.
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
            assertThat(harness.pendingCopies).isEmpty()
            assertThat(harness.capturedFrames).hasSize(1)
            assertThat(capturer.isCaptureInFlightForTest()).isFalse()
        } finally {
            harness.tearDown(capturer)
        }
    }

    @Test
    fun `failed PixelCopy result and thrown request release in-flight slot and permit recovery`() {
        val harness = CaptureHarness()
        val capturer = harness.createCapturer()
        try {
            capturer.start(defaultConfig())
            harness.drainMainLooper()

            // 1. PixelCopy returns an error code.
            assertThat(harness.pendingCopies).hasSize(1)
            val failedCopy = harness.pendingCopies.removeFirst()
            failedCopy.onFinished(PixelCopy.ERROR_UNKNOWN)
            harness.drainMainLooper()

            assertThat(harness.capturedFrames).isEmpty()
            assertThat(failedCopy.bitmap.isRecycled).isTrue()
            assertThat(capturer.isCaptureInFlightForTest()).isFalse()
            assertThat(capturer.isDirty()).isTrue()

            // 2. PixelCopy.request throws synchronously.
            harness.throwOnRequest = IllegalArgumentException("Window surface unavailable")
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
            assertThat(harness.pendingCopies).isEmpty()
            assertThat(harness.capturedFrames).isEmpty()
            assertThat(capturer.isCaptureInFlightForTest()).isFalse()
            assertThat(capturer.isDirty()).isTrue()

            // 3. Subsequent healthy capture succeeds.
            harness.throwOnRequest = null
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
            assertThat(harness.pendingCopies).hasSize(1)
            val recoveredCopy = harness.pendingCopies.removeFirst()
            recoveredCopy.onFinished(PixelCopy.SUCCESS)
            harness.drainMainLooper()

            assertThat(harness.capturedFrames).hasSize(1)
            assertThat(capturer.isCaptureInFlightForTest()).isFalse()
        } finally {
            harness.tearDown(capturer)
        }
    }

    @Test
    fun `pause invalidates in-flight PixelCopy and resume permits subsequent capture`() {
        val harness = CaptureHarness()
        val capturer = harness.createCapturer()
        try {
            capturer.start(defaultConfig())
            harness.drainMainLooper()

            assertThat(harness.pendingCopies).hasSize(1)
            val staleCopy = harness.pendingCopies.removeFirst()

            capturer.pause()
            assertThat(capturer.isCaptureInFlightForTest()).isFalse()

            // Stale completion after pause must emit nothing and recycle its bitmap.
            staleCopy.onFinished(PixelCopy.SUCCESS)
            harness.drainMainLooper()

            assertThat(harness.capturedFrames).isEmpty()
            assertThat(staleCopy.bitmap.isRecycled).isTrue()
            assertThat(capturer.isCaptureInFlightForTest()).isFalse()

            // Resuming permits a fresh capture.
            capturer.resume()
            harness.drainMainLooper()
            assertThat(harness.pendingCopies).hasSize(1)
            val resumedCopy = harness.pendingCopies.removeFirst()
            resumedCopy.onFinished(PixelCopy.SUCCESS)
            harness.drainMainLooper()

            assertThat(harness.capturedFrames).hasSize(1)
            assertThat(capturer.isCaptureInFlightForTest()).isFalse()
        } finally {
            harness.tearDown(capturer)
        }
    }

    @Test
    fun `configuration update invalidates in-flight PixelCopy and allows fresh capture under new config`() {
        val harness = CaptureHarness()
        val capturer = harness.createCapturer()
        try {
            capturer.start(defaultConfig(maskAllText = false))
            harness.drainMainLooper()

            assertThat(harness.pendingCopies).hasSize(1)
            val oldConfigCopy = harness.pendingCopies.removeFirst()

            // Tighten masking while old unmasked copy is in flight.
            capturer.updateConfiguration(defaultConfig(maskAllText = true))
            oldConfigCopy.onFinished(PixelCopy.SUCCESS)
            harness.drainMainLooper()

            assertThat(harness.capturedFrames).isEmpty()
            assertThat(oldConfigCopy.bitmap.isRecycled).isTrue()
            assertThat(capturer.isCaptureInFlightForTest()).isFalse()
            assertThat(capturer.isDirty()).isTrue()

            // Next capture uses the updated config (maskAllText = true) and masks the secret TextView.
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
            assertThat(harness.pendingCopies).hasSize(1)
            val newConfigCopy = harness.pendingCopies.removeFirst()
            newConfigCopy.onFinished(PixelCopy.SUCCESS)
            harness.drainMainLooper()

            assertThat(harness.capturedFrames).hasSize(1)
            val frame = harness.capturedFrames.single()
            assertThat(frame.bitmap.isRecycled).isFalse()
            val location = IntArray(2)
            harness.secretText.getLocationInWindow(location)
            val maskedPixel = frame.bitmap.getPixel(location[0] + 10, location[1] + 10)
            assertThat(maskedPixel).isNotEqualTo(Color.RED)
            assertThat(capturer.isCaptureInFlightForTest()).isFalse()
        } finally {
            harness.tearDown(capturer)
        }
    }
}
