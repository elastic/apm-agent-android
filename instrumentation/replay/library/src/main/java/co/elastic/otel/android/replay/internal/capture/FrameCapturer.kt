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
) : Closeable {

    private val logger = Elog.getLogger()
    private val running = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)
    private val dirty = AtomicBoolean(true)
    private val captureInFlight = AtomicBoolean(false)
    private val lastFrameHash = AtomicLong(Long.MIN_VALUE)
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
            dirty.set(true)
            lastFrameHash.set(Long.MIN_VALUE)
            scheduleNextTick(immediate = true)
        }
    }

    fun updateConfiguration(configuration: ReplayConfiguration) {
        config = configuration
        dirty.set(true)
    }

    fun markDirty() {
        dirty.set(true)
    }

    fun resetDedupState() {
        dirty.set(true)
        lastFrameHash.set(Long.MIN_VALUE)
    }

    fun pause() {
        paused.set(true)
        mainHandler.removeCallbacks(captureRunnable)
    }

    fun resume() {
        if (!running.get()) {
            return
        }
        if (paused.compareAndSet(true, false)) {
            dirty.set(true)
            scheduleNextTick(immediate = true)
        }
    }

    override fun close() {
        running.set(false)
        paused.set(true)
        mainHandler.removeCallbacks(captureRunnable)
    }

    private fun scheduleNextTick(immediate: Boolean = false) {
        if (!running.get() || paused.get()) {
            return
        }
        val delayMs = if (immediate) 0L else (1000L / config.frameRate.coerceAtLeast(1))
        mainHandler.removeCallbacks(captureRunnable)
        mainHandler.postDelayed(captureRunnable, delayMs)
    }

    private fun captureOnceOnMainThread() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            return
        }
        if (!captureInFlight.compareAndSet(false, true)) {
            return
        }
        val target = rootWindowProvider()
        if (target == null) {
            captureInFlight.set(false)
            return
        }
        val (rootView, window) = target
        val sourceWidth = rootView.width
        val sourceHeight = rootView.height
        if (sourceWidth <= 0 || sourceHeight <= 0 || !rootView.isAttachedToWindow) {
            captureInFlight.set(false)
            return
        }

        val scaledWidth = alignEven((sourceWidth * config.scale).toInt().coerceAtLeast(16))
        val scaledHeight = alignEven((sourceHeight * config.scale).toInt().coerceAtLeast(16))
        val timestampMs = clockMs()
        val screenName = screenNameProvider()

        if (isWindowSecure(window)) {
            workerHandler.post {
                try {
                    val secureBitmap = BitmapMasker.createSecurePlaceholder(scaledWidth, scaledHeight)
                    deliverIfChanged(secureBitmap, timestampMs, sourceWidth, sourceHeight, screenName)
                } finally {
                    captureInFlight.set(false)
                }
            }
            return
        }

        val maskRects = ViewMaskCollector.collect(rootView, config)
        requestPixelCopy(
            window = window,
            scaledWidth = scaledWidth,
            scaledHeight = scaledHeight,
            sourceWidth = sourceWidth,
            sourceHeight = sourceHeight,
            maskRects = maskRects,
            timestampMs = timestampMs,
            screenName = screenName,
        )
    }

    @RequiresApi(Build.VERSION_CODES.N)
    private fun requestPixelCopy(
        window: Window,
        scaledWidth: Int,
        scaledHeight: Int,
        sourceWidth: Int,
        sourceHeight: Int,
        maskRects: List<Rect>,
        timestampMs: Long,
        screenName: String?,
    ) {
        val bitmap = try {
            Bitmap.createBitmap(scaledWidth, scaledHeight, Bitmap.Config.ARGB_8888)
        } catch (t: Throwable) {
            logger.debug("Failed to allocate replay capture bitmap", t)
            captureInFlight.set(false)
            return
        }

        try {
            PixelCopy.request(
                window,
                bitmap,
                { result ->
                    try {
                        if (result == PixelCopy.SUCCESS) {
                            BitmapMasker.applyMasks(bitmap, maskRects, sourceWidth, sourceHeight)
                            deliverIfChanged(bitmap, timestampMs, sourceWidth, sourceHeight, screenName)
                        } else {
                            bitmap.recycle()
                        }
                    } finally {
                        captureInFlight.set(false)
                    }
                },
                workerHandler,
            )
        } catch (t: Throwable) {
            bitmap.recycle()
            captureInFlight.set(false)
            logger.debug("PixelCopy capture failed", t)
        }
    }

    internal fun deliverIfChanged(
        bitmap: Bitmap,
        timestampMs: Long,
        sourceWidth: Int,
        sourceHeight: Int,
        screenName: String?,
    ): Boolean {
        val hash = computeFastBitmapHash(bitmap)
        val previous = lastFrameHash.getAndSet(hash)
        if (hash == previous) {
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
            ),
        )
        return true
    }

    companion object {
        internal fun isWindowSecure(window: Window): Boolean {
            val flags = window.attributes?.flags ?: 0
            return (flags and WindowManager.LayoutParams.FLAG_SECURE) != 0
        }

        internal fun alignEven(dimension: Int): Int {
            val clamped = dimension.coerceAtLeast(16)
            return if (clamped % 2 == 0) clamped else clamped + 1
        }

        /**
         * Fast sampled FNV-1a hash over a 16x16 grid of pixels to detect unchanged frames
         * without allocating a full pixel array.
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
