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

import android.app.ActivityManager
import android.app.Application
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.Window
import co.elastic.otel.android.common.internal.logging.Elog
import co.elastic.otel.android.instrumentation.internal.SessionObserver
import co.elastic.otel.android.replay.ReplayConfiguration
import co.elastic.otel.android.replay.internal.capture.CapturedFrame
import co.elastic.otel.android.replay.internal.capture.FrameCapturer
import co.elastic.otel.android.replay.internal.export.ReplayLogEmitter
import co.elastic.otel.android.replay.internal.sink.Mp4VideoSink
import co.elastic.otel.android.replay.internal.sink.ReplaySink
import co.elastic.otel.android.replay.internal.window.WindowWatcher
import io.opentelemetry.api.OpenTelemetry
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * This class is internal and is hence not for public use. Its APIs are unstable and can change at
 * any time.
 */
internal class ReplayController(
    private val application: Application,
    private val openTelemetry: OpenTelemetry,
    private val sessionObserver: SessionObserver?,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val monotonicClockMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val segmentIdGenerator: () -> String = { UUID.randomUUID().toString() },
    private val sinkFactory: ((ReplayConfiguration, ReplayLogEmitter) -> ReplaySink)? = null,
    private val apiLevelProvider: () -> Int = { Build.VERSION.SDK_INT },
    private val isMainThread: () -> Boolean = { Looper.myLooper() == Looper.getMainLooper() },
    private val sessionRefreshIntervalMs: Long = DEFAULT_SESSION_REFRESH_INTERVAL_MS,
) : Closeable {

    private val logger = Elog.getLogger()
    private val lock = Any()
    private val closed = AtomicBoolean(false)
    private val lastSessionRefreshMs = AtomicLong(Long.MIN_VALUE)

    private var config: ReplayConfiguration = ReplayConfiguration.disabled()
    private var manuallyPaused: Boolean = false
    private var inForeground: Boolean = true
    private var active: Boolean = false
    private var recordingGeneration: Long = 1L

    private var currentSessionId: String? = null
    private var currentSessionRevision: Long = SessionObserver.UNVERSIONED_REVISION
    private var currentSegmentId: String? = null
    private var sessionSampled: Boolean = false

    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null
    private var emitter: ReplayLogEmitter? = null
    private var sink: ReplaySink? = null
    private var screenNameTracker: ScreenNameTracker? = null
    private var windowWatcher: WindowWatcher? = null
    private var frameCapturer: FrameCapturer? = null
    private var sessionSubscription: Closeable? = null

    private var inFlightTeardown: TeardownHandle? = null
    private var pendingStartAfterTeardown: Boolean = false
    private var pendingObservedSession: SessionObserver.SessionSnapshot? = null
    private var lastAppliedConfigVersion: Long = 0L

    fun updateConfiguration(newConfig: ReplayConfiguration, version: Long = 0L) {
        if (closed.get()) {
            return
        }
        // Query sessionObserver outside controller lock to prevent lock-order inversion with SessionManager.
        val observedSession = if (newConfig.enabled && isApiSupported()) {
            sessionObserver?.getCurrentSessionSnapshot()
        } else {
            null
        }

        var startedNow = false
        var newTeardown: TeardownHandle? = null
        var existingTeardownToAwait: TeardownHandle? = null
        synchronized(lock) {
            if (closed.get()) {
                return
            }
            if (version > 0L) {
                if (version < lastAppliedConfigVersion) {
                    return
                }
                lastAppliedConfigVersion = version
            }
            val previousConfig = config
            val sinkConfigChanged = config.maxChunkBytes != newConfig.maxChunkBytes ||
                config.videoBitRate != newConfig.videoBitRate ||
                config.segmentDurationMs != newConfig.segmentDurationMs ||
                config.frameRate != newConfig.frameRate
            config = newConfig

            val currentInFlight = inFlightTeardown
            if (currentInFlight != null) {
                pendingStartAfterTeardown = newConfig.enabled && isApiSupported()
                pendingObservedSession = pickNewerSnapshot(pendingObservedSession, observedSession)
                existingTeardownToAwait = currentInFlight
            } else if (!newConfig.enabled) {
                if (active) {
                    newTeardown = teardownLocked(
                        startAfterTeardown = false,
                        observedSession = null,
                    )
                }
            } else if (!isApiSupported()) {
                logger.debug(
                    "Session replay requires API 26+; staying inactive on API {}",
                    apiLevelProvider(),
                )
                if (active) {
                    newTeardown = teardownLocked(
                        startAfterTeardown = false,
                        observedSession = null,
                    )
                }
            } else if (!active) {
                startLocked(newConfig, observedSession)
                startedNow = true
            } else if (sinkConfigChanged) {
                newTeardown = teardownLocked(
                    startAfterTeardown = true,
                    observedSession = observedSession,
                )
            } else {
                val maskingChanged = previousConfig.maskAllText != newConfig.maskAllText ||
                    previousConfig.maskAllImages != newConfig.maskAllImages ||
                    previousConfig.maskAllInputs != newConfig.maskAllInputs ||
                    previousConfig.maskViewClasses != newConfig.maskViewClasses ||
                    previousConfig.unmaskViewClasses != newConfig.unmaskViewClasses
                if (previousConfig != newConfig || maskingChanged) {
                    recordingGeneration++
                }
                frameCapturer?.updateConfiguration(newConfig)
                val effectiveSnapshot = if (observedSession != null && !isStaleRevisionLocked(observedSession.revision) &&
                    observedSession.sessionId != null &&
                    (currentSessionId == null ||
                        (observedSession.revision != SessionObserver.UNVERSIONED_REVISION &&
                            observedSession.revision > currentSessionRevision))
                ) {
                    observedSession
                } else {
                    SessionObserver.SessionSnapshot(currentSessionId, currentSessionRevision)
                }
                val sessionId = effectiveSnapshot.sessionId
                val shouldSampleNow = ReplaySampler.shouldSample(sessionId, newConfig.sampleRate)
                if (shouldSampleNow != sessionSampled || (sessionId != null && sessionId != currentSessionId)) {
                    beginSessionSegmentLocked(sessionId, effectiveSnapshot.revision, force = true)
                } else if (maskingChanged) {
                    val activeSink = sink
                    postToWorkerLocked { activeSink?.flush() }
                }
            }
        }

        if (newTeardown != null) {
            if (isMainThread()) {
                scheduleAsyncTeardown(newTeardown)
            } else {
                runSyncTeardown(newTeardown)
            }
        } else if (existingTeardownToAwait != null && !isMainThread()) {
            awaitTeardownCompletion(existingTeardownToAwait)
        }

        if (startedNow && !closed.get()) {
            reconcileSessionRotation(observedSession)
        }
    }

    fun setManualScreenName(screenName: String?) {
        synchronized(lock) {
            screenNameTracker?.setManualScreenName(screenName)
        }
    }

    fun pause() {
        synchronized(lock) {
            manuallyPaused = true
            recordingGeneration++
            frameCapturer?.pause()
            val activeSink = sink
            postToWorkerLocked { activeSink?.flush() }
        }
    }

    internal fun notifyMaskTagChanged(shouldFlush: Boolean = true) {
        synchronized(lock) {
            if (!active) {
                return
            }
            recordingGeneration++
            frameCapturer?.resetDedupState()
            if (shouldFlush) {
                val activeSink = sink
                postToWorkerLocked { activeSink?.flush() }
            }
        }
    }

    fun resume() {
        if (synchronized(lock) { manuallyPaused && active && inForeground }) {
            refreshSessionOutsideLock()
        }
        synchronized(lock) {
            if (!manuallyPaused) {
                return
            }
            manuallyPaused = false
            if (active && sessionSampled && inForeground) {
                recordingGeneration++
                frameCapturer?.resume()
            }
        }
    }

    fun flush() {
        val handler: Handler?
        val currentSink: ReplaySink?
        synchronized(lock) {
            handler = workerHandler
            currentSink = sink
        }
        if (handler == null || currentSink == null) {
            return
        }
        val flushAction = {
            currentSink.flush()
            synchronized(lock) {
                // Re-seed capture after an explicit flush while still recording so a static
                // screen starts a new segment instead of stalling on stale dedup state.
                if (active && sessionSampled && !manuallyPaused && inForeground && sink === currentSink) {
                    frameCapturer?.resetDedupState()
                }
            }
        }
        if (Looper.myLooper() == handler.looper) {
            flushAction()
            return
        }
        val latch = CountDownLatch(1)
        if (handler.post {
                try {
                    flushAction()
                } finally {
                    latch.countDown()
                }
            }
        ) {
            try {
                latch.await(FLUSH_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    fun isRecording(): Boolean {
        synchronized(lock) {
            return active && sessionSampled && !manuallyPaused && inForeground
        }
    }

    internal fun getCurrentSegmentId(): String? = synchronized(lock) { currentSegmentId }

    internal fun getRecordingGeneration(): Long = synchronized(lock) { recordingGeneration }

    internal fun getFrameCapturerForTest(): FrameCapturer? = synchronized(lock) { frameCapturer }

    internal fun getScreenNameTrackerForTest(): ScreenNameTracker? = synchronized(lock) { screenNameTracker }

    internal fun getWindowWatcherForTest(): WindowWatcher? = synchronized(lock) { windowWatcher }

    internal fun awaitPendingTeardownForTest(timeoutMs: Long = FLUSH_TIMEOUT_MS): Boolean {
        val handle = synchronized(lock) { inFlightTeardown } ?: return true
        return awaitTeardownCompletion(handle, timeoutMs)
    }

    internal fun handleFrame(frame: CapturedFrame) {
        val rotated = refreshSessionIfDueOutsideLock()
        var runInlineSink: ReplaySink? = null
        var shouldRecycle = false
        synchronized(lock) {
            val targetSink = sink
            val handler = workerHandler
            if (!active || !sessionSampled || manuallyPaused || !inForeground ||
                (frame.captureGeneration != 0L && frame.captureGeneration != recordingGeneration) ||
                targetSink == null || handler == null
            ) {
                shouldRecycle = true
            } else if (!rotated && Looper.myLooper() == handler.looper) {
                runInlineSink = targetSink
            } else if (!handler.post { targetSink.onFrame(frame) }) {
                shouldRecycle = true
            }
        }
        if (shouldRecycle) {
            frame.bitmap.recycle()
        } else {
            runInlineSink?.onFrame(frame)
        }
    }

    internal fun onSessionRotated(newSessionId: String?) {
        onSessionRotated(SessionObserver.SessionSnapshot(newSessionId, SessionObserver.UNVERSIONED_REVISION))
    }

    internal fun onSessionRotated(snapshot: SessionObserver.SessionSnapshot) {
        synchronized(lock) {
            if (!active) {
                return
            }
            beginSessionSegmentLocked(snapshot.sessionId, snapshot.revision)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) {
            return
        }
        var newTeardown: TeardownHandle? = null
        var existingTeardown: TeardownHandle? = null
        synchronized(lock) {
            pendingStartAfterTeardown = false
            pendingObservedSession = null
            if (active) {
                newTeardown = teardownLocked(
                    startAfterTeardown = false,
                    observedSession = null,
                )
            } else {
                screenNameTracker?.close()
                screenNameTracker = null
                existingTeardown = inFlightTeardown
            }
        }
        if (newTeardown != null) {
            runSyncTeardown(newTeardown)
        } else if (existingTeardown != null) {
            awaitTeardownCompletion(existingTeardown)
        }
    }

    private fun startLocked(
        activeConfig: ReplayConfiguration,
        initialSession: SessionObserver.SessionSnapshot?,
    ) {
        val thread = HandlerThread("elastic-replay-worker").apply { start() }
        val handler = Handler(thread.looper)
        val logEmitter = ReplayLogEmitter.create(openTelemetry, activeConfig.maxChunkBytes)
        val activeSink = sinkFactory?.invoke(activeConfig, logEmitter)
            ?: createDefaultSink(activeConfig, logEmitter, handler)

        val watcher = WindowWatcher(
            onDraw = {
                frameCapturer?.markDirty()
                scheduleSessionRefreshIfDue()
            },
            onRootRemoved = { frameCapturer?.markDirty() },
        )
        val tracker = screenNameTracker ?: ScreenNameTracker(
            application = application,
            onForegroundChanged = { foreground -> onForegroundChanged(foreground) },
            onActivityWindowResumed = { decorView, _ ->
                val (activeWatcher, activeCapturer) = synchronized(lock) {
                    windowWatcher to frameCapturer
                }
                activeWatcher?.watchRootView(decorView)
                activeCapturer?.markDirty()
            },
            onActivityWindowDestroyed = { decorView, _ ->
                if (decorView != null) {
                    val activeWatcher = synchronized(lock) { windowWatcher }
                    activeWatcher?.unwatchRootView(decorView)
                }
            },
        )
        val capturer = FrameCapturer(
            workerHandler = handler,
            rootWindowProvider = { resolveCaptureTarget(watcher, tracker) },
            screenNameProvider = { tracker.getScreenName() },
            onFrameCaptured = { frame -> handleFrame(frame) },
            clockMs = clockMs,
            monotonicClockMs = monotonicClockMs,
            recordingGenerationProvider = { getRecordingGeneration() },
        )

        workerThread = thread
        workerHandler = handler
        emitter = logEmitter
        sink = activeSink
        windowWatcher = watcher
        screenNameTracker = tracker
        frameCapturer = capturer
        active = true

        tracker.start()
        watcher.start()
        tracker.getResumedActivityWindow()?.let { (decorView, _) ->
            watcher.watchRootView(decorView)
        }
        inForeground = detectCurrentForegroundState(watcher, tracker)

        sessionSubscription = sessionObserver?.addSessionSnapshotRotationListener { snapshot ->
            onSessionRotated(snapshot)
        }

        lastSessionRefreshMs.set(monotonicClockMs())
        beginSessionSegmentLocked(
            sessionId = initialSession?.sessionId,
            revision = initialSession?.revision ?: SessionObserver.UNVERSIONED_REVISION,
        )
        capturer.start(activeConfig)
        if (!sessionSampled || manuallyPaused || !inForeground) {
            capturer.pause()
        }
    }

    private fun isStaleRevisionLocked(revision: Long): Boolean {
        return revision != SessionObserver.UNVERSIONED_REVISION &&
            currentSessionRevision != SessionObserver.UNVERSIONED_REVISION &&
            revision < currentSessionRevision
    }

    private fun pickNewerSnapshot(
        existing: SessionObserver.SessionSnapshot?,
        candidate: SessionObserver.SessionSnapshot?,
    ): SessionObserver.SessionSnapshot? {
        if (candidate == null) return existing
        if (existing == null) return candidate
        if (existing.revision != SessionObserver.UNVERSIONED_REVISION &&
            candidate.revision != SessionObserver.UNVERSIONED_REVISION &&
            candidate.revision < existing.revision
        ) {
            return existing
        }
        return candidate
    }

    private fun beginSessionSegmentLocked(
        sessionId: String?,
        revision: Long = SessionObserver.UNVERSIONED_REVISION,
        force: Boolean = false,
    ) {
        if (isStaleRevisionLocked(revision)) {
            return
        }
        if (revision != SessionObserver.UNVERSIONED_REVISION) {
            currentSessionRevision = revision
        }
        val activeSink = sink
        val activeEmitter = emitter
        val effectiveSessionId = sessionId ?: segmentIdGenerator()
        if (!force && effectiveSessionId == currentSessionId) {
            return
        }
        recordingGeneration++
        currentSessionId = effectiveSessionId
        sessionSampled = ReplaySampler.shouldSample(effectiveSessionId, config.sampleRate)
        frameCapturer?.resetDedupState()

        if (!sessionSampled) {
            currentSegmentId = null
            frameCapturer?.pause()
            postToWorkerLocked { activeSink?.flush() }
            return
        }

        val newSegmentId = segmentIdGenerator()
        currentSegmentId = newSegmentId
        val screenName = screenNameTracker?.getScreenName()
        val timestampMs = clockMs()

        postToWorkerLocked {
            activeSink?.flush()
            activeSink?.startSegment(effectiveSessionId, newSegmentId)
            if (activeSink != null && activeEmitter != null) {
                activeEmitter.emitStart(
                    sessionId = effectiveSessionId,
                    segmentId = newSegmentId,
                    format = activeSink.format,
                    trigger = ReplayLogEmitter.TRIGGER_SAMPLED,
                    screenName = screenName,
                    timestampMs = timestampMs,
                )
            }
        }

        if (!manuallyPaused && inForeground) {
            frameCapturer?.resume()
        }
    }

    private fun onForegroundChanged(foreground: Boolean) {
        if (foreground && synchronized(lock) { active && !inForeground }) {
            refreshSessionOutsideLock()
        }
        synchronized(lock) {
            if (inForeground == foreground) {
                return
            }
            inForeground = foreground
            if (!active) {
                return
            }
            if (!foreground) {
                recordingGeneration++
                frameCapturer?.pause()
                val activeSink = sink
                postToWorkerLocked { activeSink?.flush() }
            } else if (sessionSampled && !manuallyPaused) {
                recordingGeneration++
                frameCapturer?.resume()
            }
        }
    }

    private fun resolveCaptureTarget(
        watcher: WindowWatcher,
        tracker: ScreenNameTracker,
    ): Pair<View, Window>? {
        val roots = watcher.getActiveRootViews()
        for (i in roots.size - 1 downTo 0) {
            val root = roots[i]
            if (root.visibility == View.VISIBLE && root.isAttachedToWindow && root.width > 0 && root.height > 0) {
                val window = watcher.getWindow(root)
                if (window != null) {
                    return root to window
                }
            }
        }
        return tracker.getResumedActivityWindow()
    }

    private fun createDefaultSink(
        activeConfig: ReplayConfiguration,
        logEmitter: ReplayLogEmitter,
        scheduler: Handler,
    ): ReplaySink {
        return Mp4VideoSink(
            cacheDir = application.cacheDir,
            emitter = logEmitter,
            config = activeConfig,
            apiLevelProvider = apiLevelProvider,
            scheduler = scheduler,
            clockMs = clockMs,
            monotonicClockMs = monotonicClockMs,
        )
    }

    private fun detectCurrentForegroundState(
        watcher: WindowWatcher,
        tracker: ScreenNameTracker,
    ): Boolean {
        if (tracker.isInForeground()) {
            return true
        }
        if (watcher.getActiveRootViews().any { it.visibility == View.VISIBLE && it.isAttachedToWindow }) {
            return true
        }
        return try {
            val processInfo = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(processInfo)
            processInfo.importance == 0 ||
                processInfo.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        } catch (_: Throwable) {
            true
        }
    }

    private fun isApiSupported(): Boolean = apiLevelProvider() >= Build.VERSION_CODES.O

    private fun postToWorkerLocked(action: () -> Unit) {
        workerHandler?.post(action)
    }

    private class TeardownHandle(
        val closingSink: ReplaySink?,
        val handler: Handler?,
        val thread: HandlerThread?,
        val completed: CountDownLatch = CountDownLatch(1),
    )

    private fun teardownLocked(
        startAfterTeardown: Boolean,
        observedSession: SessionObserver.SessionSnapshot?,
    ): TeardownHandle {
        active = false
        sessionSampled = false
        recordingGeneration++
        currentSegmentId = null
        currentSessionId = null

        sessionSubscription?.close()
        sessionSubscription = null

        frameCapturer?.close()
        frameCapturer = null

        windowWatcher?.close()
        windowWatcher = null

        // Keep activity/window tracking alive across sink-only restarts because re-registering
        // ActivityLifecycleCallbacks does not replay already-resumed activities.
        if (!startAfterTeardown) {
            screenNameTracker?.close()
            screenNameTracker = null
        }

        val handle = TeardownHandle(
            closingSink = sink,
            handler = workerHandler,
            thread = workerThread,
        )
        sink = null
        emitter = null
        workerHandler = null
        workerThread = null
        inFlightTeardown = handle
        pendingStartAfterTeardown = startAfterTeardown
        pendingObservedSession = observedSession
        return handle
    }

    private fun scheduleAsyncTeardown(handle: TeardownHandle) {
        val closingSink = handle.closingSink
        val handler = handle.handler
        val action = Runnable {
            try {
                closingSink?.close()
            } catch (t: Throwable) {
                logger.debug("Replay sink close failed during teardown", t)
            } finally {
                handle.thread?.quitSafely()
                completeTeardown(handle)
            }
        }
        if (handler == null || Looper.myLooper() == handler.looper) {
            action.run()
        } else if (!handler.post(action)) {
            handle.thread?.quitSafely()
            completeTeardown(handle)
        }
    }

    private fun runSyncTeardown(handle: TeardownHandle) {
        // Always complete teardown from the worker close action's finally block so a slow close
        // timeout only bounds the caller's wait and never starts a replacement encoder early.
        scheduleAsyncTeardown(handle)
        awaitTeardownCompletion(handle)
    }

    private fun completeTeardown(handle: TeardownHandle) {
        var startedNow = false
        var initialSession: SessionObserver.SessionSnapshot? = null
        try {
            synchronized(lock) {
                if (inFlightTeardown === handle) {
                    inFlightTeardown = null
                    val shouldStart = pendingStartAfterTeardown && !closed.get() && config.enabled && isApiSupported()
                    initialSession = pendingObservedSession
                    pendingStartAfterTeardown = false
                    pendingObservedSession = null
                    if (shouldStart && !active) {
                        startLocked(config, initialSession)
                        startedNow = true
                    } else if (!active) {
                        screenNameTracker?.close()
                        screenNameTracker = null
                    }
                }
            }
        } finally {
            handle.completed.countDown()
        }
        if (startedNow && !closed.get()) {
            reconcileSessionRotation(initialSession)
        }
    }

    private fun awaitTeardownCompletion(
        handle: TeardownHandle,
        timeoutMs: Long = FLUSH_TIMEOUT_MS,
    ): Boolean {
        if (handle.handler != null && Looper.myLooper() == handle.handler.looper) {
            return handle.completed.count == 0L
        }
        return try {
            handle.completed.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private fun scheduleSessionRefreshIfDue() {
        val observer = sessionObserver ?: return
        if (!claimSessionRefreshWindow()) {
            return
        }
        val handler = synchronized(lock) {
            if (active && inForeground) workerHandler else null
        } ?: return
        handler.post {
            refreshSessionOutsideLock(observer)
        }
    }

    private fun refreshSessionIfDueOutsideLock(): Boolean {
        val observer = sessionObserver ?: return false
        if (!claimSessionRefreshWindow()) {
            return false
        }
        return refreshSessionOutsideLock(observer)
    }

    private fun claimSessionRefreshWindow(): Boolean {
        val now = monotonicClockMs()
        val last = lastSessionRefreshMs.get()
        if (last != Long.MIN_VALUE && now - last < sessionRefreshIntervalMs) {
            return false
        }
        return lastSessionRefreshMs.compareAndSet(last, now)
    }

    private fun refreshSessionOutsideLock(
        observer: SessionObserver? = sessionObserver,
    ): Boolean {
        if (observer == null || closed.get()) {
            return false
        }
        lastSessionRefreshMs.set(monotonicClockMs())
        val previousSessionId = synchronized(lock) { currentSessionId }
        val latest = observer.getCurrentSessionSnapshot()
        if (latest.sessionId != null) {
            onSessionRotated(latest)
        }
        return synchronized(lock) { currentSessionId != previousSessionId }
    }

    private fun reconcileSessionRotation(observedSession: SessionObserver.SessionSnapshot?) {
        val latest = sessionObserver?.getCurrentSessionSnapshot() ?: return
        if (latest.sessionId != null &&
            (latest.sessionId != observedSession?.sessionId || latest.revision != observedSession?.revision)
        ) {
            onSessionRotated(latest)
        }
    }

    companion object {
        private const val FLUSH_TIMEOUT_MS = 2_000L
        internal const val DEFAULT_SESSION_REFRESH_INTERVAL_MS = 60_000L
    }
}
