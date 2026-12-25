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

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.view.View
import android.view.Window
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import java.io.Closeable
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * This class is internal and is hence not for public use. Its APIs are unstable and can change at
 * any time.
 */
internal class ScreenNameTracker(
    private val application: Application,
    private val onForegroundChanged: (Boolean) -> Unit = {},
    private val onActivityWindowResumed: (View, Window) -> Unit = { _, _ -> },
    private val onActivityWindowDestroyed: (View?, Window?) -> Unit = { _, _ -> },
) : Application.ActivityLifecycleCallbacks, Closeable {

    private data class ResumedFragmentEntry(
        val fragmentRef: WeakReference<Any>,
        val screenName: String,
    )

    private val lifecycleLock = Any()
    private val manualOverride = AtomicReference<String?>(null)
    private val currentAutoScreen = AtomicReference<String?>(null)
    private val activeActivityRef = AtomicReference<WeakReference<Activity>?>(null)
    private val startedActivities = WeakHashMap<Activity, Boolean>()
    private val resumedFragments = WeakHashMap<Activity, MutableList<ResumedFragmentEntry>>()
    private val fragmentCallbacks = WeakHashMap<Activity, Any>()
    private var registered = false

    fun start() {
        if (!registered) {
            application.registerActivityLifecycleCallbacks(this)
            registered = true
        }
    }

    fun getScreenName(): String? {
        return manualOverride.get() ?: currentAutoScreen.get()
    }

    fun setManualScreenName(screenName: String?) {
        manualOverride.set(screenName?.takeIf { it.isNotBlank() })
    }

    fun isInForeground(): Boolean = synchronized(lifecycleLock) {
        startedActivities.isNotEmpty()
    }

    fun getResumedActivityWindow(): Pair<View, Window>? {
        val activity = activeActivityRef.get()?.get() ?: return null
        if (activity.isFinishing || activity.isDestroyed) {
            return null
        }
        val window = activity.window ?: return null
        val decorView = window.decorView ?: return null
        return decorView to window
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
        registerFragmentCallbacksIfAvailable(activity)
    }

    override fun onActivityStarted(activity: Activity) {
        val becameForeground = synchronized(lifecycleLock) {
            val wasEmpty = startedActivities.isEmpty()
            startedActivities[activity] = true
            wasEmpty
        }
        if (becameForeground) {
            onForegroundChanged(true)
        }
    }

    override fun onActivityResumed(activity: Activity) {
        val becameForeground = synchronized(lifecycleLock) {
            val wasEmpty = startedActivities.isEmpty()
            startedActivities[activity] = true
            wasEmpty
        }
        if (becameForeground) {
            onForegroundChanged(true)
        }
        registerFragmentCallbacksIfAvailable(activity)
        synchronized(lifecycleLock) {
            activeActivityRef.set(WeakReference(activity))
            recomputeAutoScreenLocked(activity)
        }
        val window = activity.window
        val decorView = window?.decorView
        if (window != null && decorView != null) {
            onActivityWindowResumed(decorView, window)
        }
    }

    override fun onActivityPaused(activity: Activity) = Unit

    override fun onActivityStopped(activity: Activity) {
        // Track started activities by identity so an unmatched stop from an activity resumed
        // before replay was enabled cannot decrement another visible activity's count.
        val becameBackground = synchronized(lifecycleLock) {
            startedActivities.remove(activity)
            startedActivities.isEmpty()
        }
        if (becameBackground) {
            onForegroundChanged(false)
        }
    }

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    override fun onActivityDestroyed(activity: Activity) {
        synchronized(lifecycleLock) {
            startedActivities.remove(activity)
            resumedFragments.remove(activity)
            val activeRef = activeActivityRef.get()
            if (activeRef?.get() === activity) {
                activeActivityRef.compareAndSet(activeRef, null)
            }
        }
        unregisterFragmentCallbacksIfAvailable(activity)
        val window = activity.window
        onActivityWindowDestroyed(window?.peekDecorView(), window)
    }

    override fun close() {
        if (registered) {
            application.unregisterActivityLifecycleCallbacks(this)
            registered = false
        }
        synchronized(lifecycleLock) {
            startedActivities.clear()
            resumedFragments.clear()
        }
        synchronized(fragmentCallbacks) {
            val entries = fragmentCallbacks.entries.toList()
            fragmentCallbacks.clear()
            for ((activity, callback) in entries) {
                unregisterFragmentCallback(activity, callback)
            }
        }
    }

    private fun registerFragmentCallbacksIfAvailable(activity: Activity) {
        synchronized(fragmentCallbacks) {
            if (fragmentCallbacks.containsKey(activity)) {
                return
            }
        }
        try {
            if (activity is FragmentActivity) {
                val callback = object : FragmentManager.FragmentLifecycleCallbacks() {
                    override fun onFragmentResumed(fm: FragmentManager, f: Fragment) {
                        val name = f.javaClass.simpleName
                        if (name.isNotBlank() && !IGNORED_FRAGMENT_NAMES.contains(name)) {
                            onFragmentScreenResumed(activity, f, name)
                        }
                    }

                    override fun onFragmentPaused(fm: FragmentManager, f: Fragment) {
                        onFragmentScreenInactive(activity, f)
                    }

                    override fun onFragmentStopped(fm: FragmentManager, f: Fragment) {
                        onFragmentScreenInactive(activity, f)
                    }

                    override fun onFragmentDestroyed(fm: FragmentManager, f: Fragment) {
                        onFragmentScreenInactive(activity, f)
                    }
                }
                activity.supportFragmentManager.registerFragmentLifecycleCallbacks(callback, true)
                synchronized(fragmentCallbacks) {
                    fragmentCallbacks[activity] = callback
                }
            }
        } catch (_: Throwable) {
            // AndroidX Fragment is compileOnly and optional at runtime.
        }
    }

    private fun onFragmentScreenResumed(activity: Activity, fragment: Any, screenName: String) {
        synchronized(lifecycleLock) {
            val entries = resumedFragments.getOrPut(activity) { mutableListOf() }
            entries.removeAll { entry ->
                val ref = entry.fragmentRef.get()
                ref == null || ref === fragment
            }
            entries.add(ResumedFragmentEntry(WeakReference(fragment), screenName))
            if (activeActivityRef.get()?.get() === activity) {
                recomputeAutoScreenLocked(activity)
            }
        }
    }

    private fun onFragmentScreenInactive(activity: Activity, fragment: Any) {
        synchronized(lifecycleLock) {
            val entries = resumedFragments[activity] ?: return
            val removed = entries.removeAll { entry ->
                val ref = entry.fragmentRef.get()
                ref == null || ref === fragment
            }
            if (entries.isEmpty()) {
                resumedFragments.remove(activity)
            }
            if (removed && activeActivityRef.get()?.get() === activity) {
                recomputeAutoScreenLocked(activity)
            }
        }
    }

    private fun recomputeAutoScreenLocked(activity: Activity) {
        val entries = resumedFragments[activity]
        if (entries != null) {
            entries.removeAll { it.fragmentRef.get() == null }
            if (entries.isEmpty()) {
                resumedFragments.remove(activity)
            }
        }
        val activeFragmentName = resumedFragments[activity]?.lastOrNull()?.screenName
        currentAutoScreen.set(activeFragmentName ?: activity.javaClass.simpleName)
    }

    private fun unregisterFragmentCallbacksIfAvailable(activity: Activity) {
        val callback = synchronized(fragmentCallbacks) {
            fragmentCallbacks.remove(activity)
        } ?: return
        unregisterFragmentCallback(activity, callback)
    }

    private fun unregisterFragmentCallback(activity: Activity, callback: Any) {
        try {
            if (activity is FragmentActivity && callback is FragmentManager.FragmentLifecycleCallbacks) {
                activity.supportFragmentManager.unregisterFragmentLifecycleCallbacks(callback)
            }
        } catch (_: Throwable) {
            // Ignore when AndroidX Fragment is absent or already torn down.
        }
    }

    companion object {
        private val IGNORED_FRAGMENT_NAMES = setOf(
            "NavHostFragment",
            "SupportRequestManagerFragment",
            "ReportFragment",
        )
    }
}
