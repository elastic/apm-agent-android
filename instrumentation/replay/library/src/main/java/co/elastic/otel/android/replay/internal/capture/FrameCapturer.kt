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

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.PixelCopy
import android.view.View
import android.view.Window
import android.view.WindowManager
import androidx.annotation.RequiresApi
import co.elastic.otel.android.common.internal.logging.Elog
import co.elastic.otel.android.replay.ReplayConfiguration
import co.elastic.otel.android.replay.internal.masking.BitmapMasker
import co.elastic.otel.android.replay.internal.masking.ViewMaskCollector
import java.io.Closeable
import java.util.Arrays
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * This class is internal and is hence not for public use. Its APIs are unstable and can change at
 * any time.
 */
internal data class CapturedFrame(
    val bitmap: Bitmap,
    val timestampMs: Long,
    val sourceWidth: Int,
    val sourceHeight: Int,
    val screenName: String?,
    val captureGeneration: Long = 0L,
    val monotonicTimestampMs: Long = timestampMs,
)

/**
 * This class is internal and is hence not for public use. Its APIs are unstable and can change at
 * any time.
 */
internal class FrameCapturer(
    private val mainHandler: Handler = Handler(Looper.getMainLooper()),
    private val workerHandler: Handler,
    private val rootWindowProvider: () -> Pair<View, Window>?,
    private val screenNameProvider: () -> String?,
    private val onFrameCaptured: (CapturedFrame) -> Unit,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val monotonicClockMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val recordingGenerationProvider: () -> Long = { 0L },
    private val pixelCopyRequester: ((Window, Bitmap, (Int) -> Unit, Handler) -> Unit)? = null,
) : Closeable {

    private val logger = Elog.getLogger()
    private val running = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)
    private val dirty = AtomicBoolean(true)
    private val captureGeneration = AtomicLong(0L)
    private val nextCaptureId = AtomicLong(0L)
    private val inFlightCaptureId = AtomicLong(0L)

    private val dedupLock = Any()
    private var lastFrameHash: Long = Long.MIN_VALUE
    private var lastFrameWidth: Int = 0
    private var lastFrameHeight: Int = 0
    private var lastFramePixels: IntArray? = null
    private var scratchPixels: IntArray? = null

    private data class PendingFrameCallback(
        val generation: Long,
        val captureId: Long,
        val callback: Choreographer.FrameCallback,
    )

    private var pendingFrameCallback: PendingFrameCallback? = null

    @Volatile
    private var config: ReplayConfiguration = ReplayConfiguration.disabled()

    private val captureRunnable = object : Runnable {
        override fun run() {
            if (!running.get() || paused.get()) {
                return
            }
            if (dirty.compareAndSet(true, false)) {
                captureOnceOnMainThread()
            }
            scheduleNextTick()
        }
    }

    fun start(configuration: ReplayConfiguration) {
        config = configuration
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            logger.debug("Session replay frame capture requires API 24+; no-op on API {}", Build.VERSION.SDK_INT)
            return
        }
        if (running.compareAndSet(false, true)) {
            paused.set(false)
            captureGeneration.incrementAndGet()
            resetDedupState()
            scheduleNextTick(immediate = true)
        }
    }

    fun updateConfiguration(configuration: ReplayConfiguration) {
        val previous = config
        config = configuration
        if (previous != configuration) {
            // Invalidate any in-flight capture holding the previous privacy/masking configuration.
            invalidateInFlightAndDedup()
        } else {
            dirty.set(true)
        }
    }

    fun markDirty() {
        dirty.set(true)
    }

    internal fun isDirty(): Boolean = dirty.get()

    internal fun isCaptureInFlightForTest(): Boolean = inFlightCaptureId.get() != 0L

    internal fun getCaptureGeneration(): Long = captureGeneration.get()

    internal fun rearmDirtyIfValid(generation: Long) {
        if (isCaptureValid(generation)) {
            dirty.set(true)
        }
    }

    fun resetDedupState() {
        invalidateInFlightAndDedup()
    }

    private fun invalidateInFlightAndDedup() {
        val newGeneration = captureGeneration.incrementAndGet()
        inFlightCaptureId.set(0L)
        cancelPendingFrameCallback(invalidatedBeforeGeneration = newGeneration)
        dirty.set(true)
        synchronized(dedupLock) {
            lastFrameHash = Long.MIN_VALUE
            lastFrameWidth = 0
            lastFrameHeight = 0
            lastFramePixels = null
            scratchPixels = null
        }
    }

    fun pause() {
        paused.set(true)
        mainHandler.removeCallbacks(captureRunnable)
        invalidateInFlightAndDedup()
    }

    fun resume() {
        if (!running.get()) {
            return
        }
        if (paused.compareAndSet(true, false)) {
            invalidateInFlightAndDedup()
            scheduleNextTick(immediate = true)
        }
    }

    override fun close() {
        running.set(false)
        paused.set(true)
        mainHandler.removeCallbacks(captureRunnable)
        invalidateInFlightAndDedup()
    }

    internal fun cancelPendingFrameCallback(invalidatedBeforeGeneration: Long) {
        val cancelAction = Runnable {
            val pending = pendingFrameCallback ?: return@Runnable
            if (pending.generation >= invalidatedBeforeGeneration) {
                return@Runnable
            }
            try {
                Choreographer.getInstance().removeFrameCallback(pending.callback)
            } catch (_: Throwable) {
                // Best-effort cleanup if called without a Looper.
            }
            pendingFrameCallback = null
            inFlightCaptureId.compareAndSet(pending.captureId, 0L)
        }
        if (Looper.myLooper() == mainHandler.looper) {
            cancelAction.run()
        } else {
            mainHandler.post(cancelAction)
        }
    }

    private fun scheduleNextTick(immediate: Boolean = false) {
        if (!running.get() || paused.get()) {
            return
        }
        val delayMs = if (immediate) 0L else (1000L / config.frameRate.coerceAtLeast(1))
        mainHandler.removeCallbacks(captureRunnable)
        mainHandler.postDelayed(captureRunnable, delayMs)
    }

    private fun isCaptureValid(generation: Long): Boolean {
        return running.get() && !paused.get() && captureGeneration.get() == generation
    }

    private fun captureOnceOnMainThread() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            return
        }
        val captureId = nextCaptureId.incrementAndGet()
        if (!inFlightCaptureId.compareAndSet(0L, captureId)) {
            // Preserve the redraw signal so the latest UI state is captured on a subsequent tick.
            dirty.set(true)
            return
        }
        val generation = captureGeneration.get()
        val recordingGeneration = recordingGenerationProvider()
        val target = rootWindowProvider()
        if (target == null) {
            inFlightCaptureId.compareAndSet(captureId, 0L)
            return
        }
        val (rootView, window) = target
        val sourceWidth = rootView.width
        val sourceHeight = rootView.height
        if (sourceWidth <= 0 || sourceHeight <= 0 || !rootView.isAttachedToWindow) {
            inFlightCaptureId.compareAndSet(captureId, 0L)
            return
        }

        val activeConfig = config
        val scaledWidth = alignEven((sourceWidth * activeConfig.scale).toInt().coerceAtLeast(16))
        val scaledHeight = alignEven((sourceHeight * activeConfig.scale).toInt().coerceAtLeast(16))

        if (isWindowSecure(window)) {
            val timestampMs = clockMs()
            val monotonicTimestampMs = monotonicClockMs()
            val screenName = screenNameProvider()
            if (!workerHandler.post {
                    try {
                        if (!isCaptureValid(generation)) {
                            return@post
                        }
                        val secureBitmap = BitmapMasker.createSecurePlaceholder(scaledWidth, scaledHeight)
                        deliverIfChanged(
                            bitmap = secureBitmap,
                            timestampMs = timestampMs,
                            monotonicTimestampMs = monotonicTimestampMs,
                            sourceWidth = sourceWidth,
                            sourceHeight = sourceHeight,
                            screenName = screenName,
                            captureGeneration = recordingGeneration,
                            expectedCapturerGeneration = generation,
                        )
                    } finally {
                        inFlightCaptureId.compareAndSet(captureId, 0L)
                    }
                }
            ) {
                inFlightCaptureId.compareAndSet(captureId, 0L)
            }
            return
        }

        // Wait one vsync frame before PixelCopy and verify mask geometry is identical before
        // render sync, at copy request, and after copy completion so scrolling/layout changes
        // cannot leak sensitive pixels outside stale mask rectangles.
        val masksBefore = ViewMaskCollector.collect(rootView, activeConfig)
        val frameCallback = Choreographer.FrameCallback {
            if (pendingFrameCallback?.captureId == captureId) {
                pendingFrameCallback = null
            }
            if (!mainHandler.post {
                    executeSynchronizedPixelCopy(
                        rootView = rootView,
                        window = window,
                        activeConfig = activeConfig,
                        masksBefore = masksBefore,
                        scaledWidth = scaledWidth,
                        scaledHeight = scaledHeight,
                        sourceWidth = sourceWidth,
                        sourceHeight = sourceHeight,
                        captureId = captureId,
                        generation = generation,
                        recordingGeneration = recordingGeneration,
                    )
                }
            ) {
                rearmDirtyIfValid(generation)
                inFlightCaptureId.compareAndSet(captureId, 0L)
            }
        }
        pendingFrameCallback = PendingFrameCallback(
            generation = generation,
            captureId = captureId,
            callback = frameCallback,
        )
        try {
            Choreographer.getInstance().postFrameCallback(frameCallback)
        } catch (t: Throwable) {
            if (pendingFrameCallback?.captureId == captureId) {
                pendingFrameCallback = null
            }
            rearmDirtyIfValid(generation)
            inFlightCaptureId.compareAndSet(captureId, 0L)
            logger.debug("Failed to schedule frame-synced capture", t)
        }
    }

    @RequiresApi(Build.VERSION_CODES.N)
    private fun executeSynchronizedPixelCopy(
        rootView: View,
        window: Window,
        activeConfig: ReplayConfiguration,
        masksBefore: List<Rect>,
        scaledWidth: Int,
        scaledHeight: Int,
        sourceWidth: Int,
        sourceHeight: Int,
        captureId: Long,
        generation: Long,
        recordingGeneration: Long,
    ) {
        if (!isCaptureValid(generation) ||
            !rootView.isAttachedToWindow ||
            rootView.width != sourceWidth ||
            rootView.height != sourceHeight ||
            isWindowSecure(window)
        ) {
            rearmDirtyIfValid(generation)
            inFlightCaptureId.compareAndSet(captureId, 0L)
            return
        }

        val masksAtCopy = ViewMaskCollector.collect(rootView, activeConfig)
        if (!areMaskSnapshotsConsistent(masksBefore, masksAtCopy)) {
            rearmDirtyIfValid(generation)
            inFlightCaptureId.compareAndSet(captureId, 0L)
            return
        }

        val bitmap = try {
            Bitmap.createBitmap(scaledWidth, scaledHeight, Bitmap.Config.ARGB_8888)
        } catch (t: Throwable) {
            logger.debug("Failed to allocate replay capture bitmap", t)
            rearmDirtyIfValid(generation)
            inFlightCaptureId.compareAndSet(captureId, 0L)
            return
        }

        val timestampMs = clockMs()
        val monotonicTimestampMs = monotonicClockMs()
        val screenName = screenNameProvider()

        val onCopyFinished: (Int) -> Unit = onCopyFinished@{ result ->
            if (result != PixelCopy.SUCCESS ||
                !isCaptureValid(generation) ||
                !rootView.isAttachedToWindow ||
                rootView.width != sourceWidth ||
                rootView.height != sourceHeight ||
                isWindowSecure(window)
            ) {
                bitmap.recycle()
                rearmDirtyIfValid(generation)
                inFlightCaptureId.compareAndSet(captureId, 0L)
                return@onCopyFinished
            }

            val masksAfter = ViewMaskCollector.collect(rootView, activeConfig)
            if (!areMaskSnapshotsConsistent(masksAtCopy, masksAfter)) {
                bitmap.recycle()
                rearmDirtyIfValid(generation)
                inFlightCaptureId.compareAndSet(captureId, 0L)
                return@onCopyFinished
            }

            if (!workerHandler.post {
                    try {
                        if (!isCaptureValid(generation)) {
                            bitmap.recycle()
                            return@post
                        }
                        BitmapMasker.applyMasks(bitmap, masksAfter, sourceWidth, sourceHeight)
                        deliverIfChanged(
                            bitmap = bitmap,
                            timestampMs = timestampMs,
                            monotonicTimestampMs = monotonicTimestampMs,
                            sourceWidth = sourceWidth,
                            sourceHeight = sourceHeight,
                            screenName = screenName,
                            captureGeneration = recordingGeneration,
                            expectedCapturerGeneration = generation,
                        )
                    } finally {
                        inFlightCaptureId.compareAndSet(captureId, 0L)
                    }
                }
            ) {
                bitmap.recycle()
                rearmDirtyIfValid(generation)
                inFlightCaptureId.compareAndSet(captureId, 0L)
            }
        }

        try {
            val requester = pixelCopyRequester
            if (requester != null) {
                requester(window, bitmap, onCopyFinished, mainHandler)
            } else {
                PixelCopy.request(window, bitmap, onCopyFinished, mainHandler)
            }
        } catch (t: Throwable) {
            bitmap.recycle()
            rearmDirtyIfValid(generation)
            inFlightCaptureId.compareAndSet(captureId, 0L)
            logger.debug("PixelCopy capture failed", t)
        }
    }

    internal fun deliverIfChanged(
        bitmap: Bitmap,
        timestampMs: Long,
        sourceWidth: Int,
        sourceHeight: Int,
        screenName: String?,
        captureGeneration: Long = 0L,
        expectedCapturerGeneration: Long? = null,
        monotonicTimestampMs: Long = timestampMs,
    ): Boolean {
        val width = bitmap.width
        val height = bitmap.height
        val pixelCount = width * height
        if (width <= 0 || height <= 0 || pixelCount <= 0) {
            bitmap.recycle()
            return false
        }

        val hash = computeFastBitmapHash(bitmap)
        val shouldDrop = synchronized(dedupLock) {
            if (expectedCapturerGeneration != null && !isCaptureValid(expectedCapturerGeneration)) {
                return@synchronized true
            }
            val currentBuffer = scratchPixels?.takeIf { it.size == pixelCount } ?: IntArray(pixelCount)
            bitmap.getPixels(currentBuffer, 0, width, 0, 0, width, height)
            val matchesPrevious = hash == lastFrameHash &&
                width == lastFrameWidth &&
                height == lastFrameHeight &&
                lastFramePixels != null &&
                Arrays.equals(currentBuffer, lastFramePixels)
            if (matchesPrevious) {
                scratchPixels = currentBuffer
                true
            } else {
                val previousBuffer = lastFramePixels
                lastFramePixels = currentBuffer
                scratchPixels = previousBuffer
                lastFrameHash = hash
                lastFrameWidth = width
                lastFrameHeight = height
                false
            }
        }
        if (shouldDrop) {
            bitmap.recycle()
            return false
        }
        onFrameCaptured(
            CapturedFrame(
                bitmap = bitmap,
                timestampMs = timestampMs,
                sourceWidth = sourceWidth,
                sourceHeight = sourceHeight,
                screenName = screenName,
                captureGeneration = captureGeneration,
                monotonicTimestampMs = monotonicTimestampMs,
            ),
        )
        return true
    }

    companion object {
        internal fun areMaskSnapshotsConsistent(before: List<Rect>, after: List<Rect>): Boolean {
            return before == after
        }

        internal fun isWindowSecure(window: Window): Boolean {
            val flags = window.attributes?.flags ?: 0
            return (flags and WindowManager.LayoutParams.FLAG_SECURE) != 0
        }

        internal fun alignEven(dimension: Int): Int {
            val clamped = dimension.coerceAtLeast(16)
            return if (clamped % 2 == 0) clamped else clamped + 1
        }

        /**
         * Fast sampled FNV-1a hash over a 16x16 grid of pixels used as a pre-check before
         * full-frame pixel equality verification.
         */
        internal fun computeFastBitmapHash(bitmap: Bitmap): Long {
            val width = bitmap.width
            val height = bitmap.height
            if (width <= 0 || height <= 0) {
                return 0L
            }
            var hash = -3750763034362895579L // FNV-1a 64-bit offset basis
            hash = (hash xor width.toLong()) * 1099511628211L
            hash = (hash xor height.toLong()) * 1099511628211L
            val stepX = (width / 16).coerceAtLeast(1)
            val stepY = (height / 16).coerceAtLeast(1)
            var y = 0
            while (y < height) {
                var x = 0
                while (x < width) {
                    val pixel = bitmap.getPixel(x, y)
                    hash = (hash xor pixel.toLong()) * 1099511628211L
                    x += stepX
                }
                y += stepY
            }
            return hash
        }
    }
}
