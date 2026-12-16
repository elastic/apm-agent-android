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
package co.elastic.otel.android.features.screen

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import android.view.View
import android.view.Window
import android.view.ViewTreeObserver
import java.io.Closeable
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Resolves each created Activity once on the main thread. A null result or exception excludes it. */
class ActivityScreenTrackingStrategy @JvmOverloads constructor(
    private val application: Application,
    private val resolver: ScreenResolver<Activity> = ScreenResolver { it.javaClass.simpleName }
) : ScreenTrackingStrategy {
    override fun start(recorder: ScreenRecorder): Closeable {
        val installation = Installation(application, resolver, recorder)
        application.registerActivityLifecycleCallbacks(installation)
        return installation
    }

    private class Installation(
        private val application: Application,
        private val resolver: ScreenResolver<Activity>,
        private val recorder: ScreenRecorder
    ) : Application.ActivityLifecycleCallbacks, Closeable {
        private val main = Handler(Looper.getMainLooper())
        private val closed = AtomicBoolean(false)
        // Activity callbacks and entry cleanup run only on the main thread.
        private val entries = IdentityHashMap<Activity, Entry>()

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            if (closed.get()) return
            val name = try {
                resolver.resolve(activity)
            } catch (_: Exception) {
                null
            } ?: return
            entries[activity] = Entry(name, recorder.startScreenLoad(name))
        }

        override fun onActivityResumed(activity: Activity) {
            if (closed.get()) return
            entries[activity]?.let {
                recorder.setCurrentScreen(it.name)
                it.observe(activity.window)
            }
        }

        override fun onActivityDestroyed(activity: Activity) {
            entries.remove(activity)?.finish()
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            application.unregisterActivityLifecycleCallbacks(this)
            val cleanup = Runnable {
                entries.values.forEach { it.finish() }
                entries.clear()
            }
            if (Looper.myLooper() == Looper.getMainLooper()) cleanup.run()
            else main.post(cleanup)
        }

        private inner class Entry(
            val name: String,
            private val load: ScreenLoad
        ) : ViewTreeObserver.OnDrawListener, View.OnAttachStateChangeListener {
            private var view: View? = null
            private var observer: ViewTreeObserver? = null
            private var frameCallback: Choreographer.FrameCallback? = null
            private var drawn = false
            private var finished = false
            private val afterDraw = Runnable { finish() }

            fun observe(window: Window) {
                if (finished || view != null) return
                // peekDecorView preserves the application's window-feature and theme setup.
                val decor = window.peekDecorView()
                if (decor != null) {
                    cancelFrameCallback()
                    view = decor
                    decor.addOnAttachStateChangeListener(this)
                    if (decor.isAttachedToWindow) onViewAttachedToWindow(decor)
                } else if (frameCallback == null) {
                    // The framework creates an empty Activity's decor when it adds its window.
                    // Frame callbacks run before traversal, so detection still precedes first draw.
                    frameCallback = Choreographer.FrameCallback {
                        frameCallback = null
                        if (!closed.get() && window.peekDecorView() != null) observe(window)
                    }.also { Choreographer.getInstance().postFrameCallback(it) }
                }
            }

            override fun onViewAttachedToWindow(view: View) {
                if (finished || closed.get()) return
                observer = view.viewTreeObserver.also { it.addOnDrawListener(this) }
            }

            override fun onViewDetachedFromWindow(view: View) {
                removeDrawListener()
            }

            private fun removeDrawListener() {
                observer?.takeIf { it.isAlive }?.removeOnDrawListener(this)
                observer = null
            }

            private fun cancelFrameCallback() {
                frameCallback?.let { Choreographer.getInstance().removeFrameCallback(it) }
                frameCallback = null
            }

            override fun onDraw() {
                if (finished || drawn || closed.get()) return
                drawn = true
                // Run after traversal; listeners cannot be removed during onDraw dispatch.
                main.post(afterDraw)
            }

            fun finish() {
                if (finished) return
                finished = true
                main.removeCallbacks(afterDraw)
                cancelFrameCallback()
                view?.removeOnAttachStateChangeListener(this)
                view = null
                removeDrawListener()
                load.end()
            }
        }

        override fun onActivityStarted(activity: Activity) {
            if (!closed.get()) entries[activity]?.observe(activity.window)
        }
        override fun onActivityPaused(activity: Activity) {}
        override fun onActivityStopped(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
    }
}
