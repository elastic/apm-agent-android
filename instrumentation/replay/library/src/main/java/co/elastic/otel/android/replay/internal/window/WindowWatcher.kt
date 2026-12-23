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
package co.elastic.otel.android.replay.internal.window

import android.annotation.SuppressLint
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.Window
import co.elastic.otel.android.common.internal.logging.Elog
import java.io.Closeable
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * This class is internal and is hence not for public use. Its APIs are unstable and can change at
 * any time.
 */
internal data class TouchPoint(
    val x: Float,
    val y: Float,
    val action: Int,
    val timestampMs: Long,
)

/**
 * This class is internal and is hence not for public use. Its APIs are unstable and can change at
 * any time.
 */
internal class WindowWatcher(
    private val onDraw: (View) -> Unit,
    private val onTouch: (TouchPoint) -> Unit,
    private val mainHandler: Handler = Handler(Looper.getMainLooper()),
) : Closeable {

    private val logger = Elog.getLogger()
    private val drawListeners = WeakHashMap<View, ViewTreeObserver.OnDrawListener>()
    private val detachListeners = WeakHashMap<View, View.OnAttachStateChangeListener>()
    private val wrappedWindows = WeakHashMap<Window, WeakReference<TouchInterceptCallback>>()
    @Volatile
    private var spyList: RootViewsSpyList? = null
    private val started = AtomicBoolean(false)

    fun start() {
        if (!started.compareAndSet(false, true)) {
            return
        }
        runOnMainThread {
            if (started.get()) {
                installWindowManagerSpy()
            }
        }
    }

    fun watchRootView(rootView: View, explicitWindow: Window? = null) {
        runOnMainThread {
            val window = explicitWindow ?: extractWindow(rootView)
            attachDrawListener(rootView, window)
            if (window != null) {
                wrapWindowCallback(window)
            }
        }
    }

    fun unwatchRootView(rootView: View, explicitWindow: Window? = null) {
        runOnMainThread {
            detachDrawListener(rootView)
            val extractedWindow = extractWindow(rootView)
            if (explicitWindow != null) {
                unwrapWindowCallback(explicitWindow)
            }
            if (extractedWindow != null && extractedWindow !== explicitWindow) {
                unwrapWindowCallback(extractedWindow)
            }
        }
    }

    fun unwatchWindow(window: Window) {
        runOnMainThread {
            unwrapWindowCallback(window)
        }
    }

    internal fun trackedDrawListenerCount(): Int = synchronized(drawListeners) { drawListeners.size }

    internal fun trackedDetachListenerCount(): Int = synchronized(detachListeners) { detachListeners.size }

    internal fun trackedWrappedWindowCount(): Int = synchronized(wrappedWindows) { wrappedWindows.size }

    fun getActiveRootViews(): List<View> {
        val current = spyList
        if (current != null) {
            val wmg = windowManagerGlobalInstance
            val wmgLock = getWindowManagerLock(wmg)
            return if (wmgLock != null) {
                synchronized(wmgLock) { current.toList() }
            } else {
                current.toList()
            }
        }
        return readRawWindowManagerViews()
    }

    fun getWindow(rootView: View): Window? = extractWindow(rootView)

    override fun close() {
        if (!started.compareAndSet(true, false)) {
            return
        }
        runOnMainThread {
            uninstallWindowManagerSpy()
            synchronized(drawListeners) {
                for ((view, listener) in drawListeners.entries.toList()) {
                    val observer = view.viewTreeObserver
                    if (observer.isAlive) {
                        observer.removeOnDrawListener(listener)
                    }
                }
                drawListeners.clear()
            }
            synchronized(detachListeners) {
                for ((view, listener) in detachListeners.entries.toList()) {
                    view.removeOnAttachStateChangeListener(listener)
                }
                detachListeners.clear()
            }
            synchronized(wrappedWindows) {
                for (window in wrappedWindows.keys.toList()) {
                    unwrapWindowCallback(window)
                }
                wrappedWindows.clear()
            }
        }
    }

    private fun runOnMainThread(action: () -> Unit) {
        if (Looper.myLooper() == mainHandler.looper) {
            action()
        } else {
            mainHandler.post(action)
        }
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun installWindowManagerSpy() {
        try {
            val wmg = windowManagerGlobalInstance ?: return
            val field = viewsField ?: return
            val wmgLock = getWindowManagerLock(wmg) ?: wmg
            val snapshot: List<View> = synchronized(wmgLock) {
                if (!started.get() || spyList != null) {
                    return
                }
                @Suppress("UNCHECKED_CAST")
                val existing = field.get(wmg) as? ArrayList<View> ?: return
                val spy = RootViewsSpyList(
                    onAdded = { view -> watchRootView(view) },
                    onRemoved = { view -> unwatchRootView(view) },
                )
                spy.addAllInitial(existing)
                field.set(wmg, spy)
                spyList = spy
                existing.toList()
            }
            for (view in snapshot) {
                watchRootView(view)
            }
        } catch (t: Throwable) {
            logger.debug("Unable to hook WindowManagerGlobal.mViews; using activity window fallback", t)
        }
    }

    private fun uninstallWindowManagerSpy() {
        try {
            val wmg = windowManagerGlobalInstance ?: run {
                spyList = null
                return
            }
            val field = viewsField ?: run {
                spyList = null
                return
            }
            val wmgLock = getWindowManagerLock(wmg) ?: wmg
            synchronized(wmgLock) {
                val spy = spyList ?: return
                spyList = null
                if (field.get(wmg) === spy) {
                    field.set(wmg, ArrayList<View>(spy))
                }
            }
        } catch (_: Throwable) {
            spyList = null
            // Best-effort restore on close.
        }
    }

    private fun readRawWindowManagerViews(): List<View> {
        return try {
            val wmg = windowManagerGlobalInstance ?: return emptyList()
            val field = viewsField ?: return emptyList()
            val wmgLock = getWindowManagerLock(wmg) ?: wmg
            synchronized(wmgLock) {
                @Suppress("UNCHECKED_CAST")
                val list = field.get(wmg) as? List<View> ?: return emptyList()
                list.toList()
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun attachDrawListener(rootView: View, explicitWindow: Window?) {
        synchronized(drawListeners) {
            if (!drawListeners.containsKey(rootView)) {
                val observer = rootView.viewTreeObserver
                if (observer.isAlive) {
                    val viewRef = WeakReference(rootView)
                    val listener = ViewTreeObserver.OnDrawListener {
                        val view = viewRef.get()
                        if (view != null) {
                            onDraw(view)
                        }
                    }
                    observer.addOnDrawListener(listener)
                    drawListeners[rootView] = listener
                }
            }
        }
        synchronized(detachListeners) {
            if (!detachListeners.containsKey(rootView)) {
                val windowRef = explicitWindow?.let { WeakReference(it) }
                val detachListener = object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) = Unit

                    override fun onViewDetachedFromWindow(v: View) {
                        unwatchRootView(v, windowRef?.get())
                    }
                }
                rootView.addOnAttachStateChangeListener(detachListener)
                detachListeners[rootView] = detachListener
            }
        }
    }

    private fun detachDrawListener(rootView: View) {
        val listener = synchronized(drawListeners) {
            drawListeners.remove(rootView)
        }
        if (listener != null) {
            val observer = rootView.viewTreeObserver
            if (observer.isAlive) {
                observer.removeOnDrawListener(listener)
            }
        }
        val detachListener = synchronized(detachListeners) {
            detachListeners.remove(rootView)
        }
        if (detachListener != null) {
            rootView.removeOnAttachStateChangeListener(detachListener)
        }
    }

    private fun wrapWindowCallback(window: Window) {
        synchronized(wrappedWindows) {
            if (wrappedWindows[window]?.get() != null) {
                return
            }
            val existing = window.callback ?: return
            if (existing is TouchInterceptCallback) {
                wrappedWindows[window] = WeakReference(existing)
                return
            }
            val wrapper = TouchInterceptCallback(existing, onTouch)
            window.callback = wrapper
            wrappedWindows[window] = WeakReference(wrapper)
        }
    }

    private fun unwrapWindowCallback(window: Window) {
        val wrapper = synchronized(wrappedWindows) {
            wrappedWindows.remove(window)?.get()
        } ?: (window.callback as? TouchInterceptCallback) ?: return
        if (window.callback === wrapper) {
            window.callback = wrapper.delegate
        }
    }

    private class TouchInterceptCallback(
        delegate: Window.Callback,
        private val onTouch: (TouchPoint) -> Unit,
    ) : FixedWindowCallback(delegate) {
        override fun dispatchTouchEvent(event: MotionEvent?): Boolean {
            if (event != null) {
                val action = event.actionMasked
                if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_UP) {
                    onTouch(
                        TouchPoint(
                            x = event.rawX,
                            y = event.rawY,
                            action = action,
                            timestampMs = System.currentTimeMillis(),
                        ),
                    )
                }
            }
            return super.dispatchTouchEvent(event)
        }
    }

    private class RootViewsSpyList(
        private val onAdded: (View) -> Unit,
        private val onRemoved: (View) -> Unit,
    ) : ArrayList<View>() {
        fun addAllInitial(initial: List<View>) {
            super.addAll(initial)
        }

        override fun add(element: View): Boolean {
            val added = super.add(element)
            if (added) {
                onAdded(element)
            }
            return added
        }

        override fun removeAt(index: Int): View {
            val removed = super.removeAt(index)
            onRemoved(removed)
            return removed
        }

        override fun remove(element: View): Boolean {
            val removed = super.remove(element)
            if (removed) {
                onRemoved(element)
            }
            return removed
        }
    }

    companion object {
        private val windowManagerGlobalClass: Class<*>? by lazy {
            try {
                Class.forName("android.view.WindowManagerGlobal")
            } catch (_: Throwable) {
                null
            }
        }

        private val windowManagerGlobalInstance: Any? by lazy {
            try {
                windowManagerGlobalClass?.getMethod("getInstance")?.invoke(null)
            } catch (_: Throwable) {
                null
            }
        }

        private val viewsField: Field? by lazy {
            try {
                windowManagerGlobalClass?.getDeclaredField("mViews")?.apply {
                    isAccessible = true
                }
            } catch (_: Throwable) {
                null
            }
        }

        private val lockField: Field? by lazy {
            try {
                windowManagerGlobalClass?.getDeclaredField("mLock")?.apply {
                    isAccessible = true
                }
            } catch (_: Throwable) {
                null
            }
        }

        private fun getWindowManagerLock(wmg: Any?): Any? {
            if (wmg == null) {
                return null
            }
            return try {
                lockField?.get(wmg)
            } catch (_: Throwable) {
                null
            }
        }

        private val decorViewClass: Class<*>? by lazy {
            val name = if (Build.VERSION.SDK_INT >= 24) {
                "com.android.internal.policy.DecorView"
            } else {
                "com.android.internal.policy.PhoneWindow\$DecorView"
            }
            try {
                Class.forName(name)
            } catch (_: Throwable) {
                null
            }
        }

        private val decorWindowField: Field? by lazy {
            try {
                val fieldName = if (Build.VERSION.SDK_INT >= 24) "mWindow" else "this$0"
                decorViewClass?.getDeclaredField(fieldName)?.apply {
                    isAccessible = true
                }
            } catch (_: Throwable) {
                null
            }
        }

        internal fun extractWindow(rootView: View): Window? {
            val cls = decorViewClass ?: return null
            if (!cls.isInstance(rootView)) {
                return null
            }
            return try {
                decorWindowField?.get(rootView) as? Window
            } catch (_: Throwable) {
                null
            }
        }
    }
}
