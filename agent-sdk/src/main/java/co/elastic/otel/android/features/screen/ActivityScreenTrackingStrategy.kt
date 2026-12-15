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
import android.view.View
import android.view.ViewTreeObserver
import java.io.Closeable
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Records each created Activity as a screen, resolving its name once on the main thread. */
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
            val name = resolver.resolve(activity) ?: return
            val entry = Entry(name, recorder.startScreenLoad(name), activity.window.decorView)
            entries[activity] = entry
            entry.view.viewTreeObserver.addOnDrawListener(entry)
        }

        override fun onActivityResumed(activity: Activity) {
            if (closed.get()) return
            entries[activity]?.let { recorder.setCurrentScreen(it.name) }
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
            private val load: ScreenLoad,
            val view: View
        ) : ViewTreeObserver.OnDrawListener {
            private var drawn = false
            private val afterDraw = Runnable { finish() }

            override fun onDraw() {
                if (drawn || closed.get()) return
                drawn = true
                // Run after traversal; listeners cannot be removed during onDraw dispatch.
                main.post(afterDraw)
            }

            fun finish() {
                main.removeCallbacks(afterDraw)
                if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnDrawListener(this)
                load.end()
            }
        }

        override fun onActivityStarted(activity: Activity) {}
        override fun onActivityPaused(activity: Activity) {}
        override fun onActivityStopped(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
    }
}
