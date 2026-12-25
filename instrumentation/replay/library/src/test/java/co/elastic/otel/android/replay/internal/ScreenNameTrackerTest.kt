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
import android.os.Bundle
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import org.assertj.core.api.Assertions.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class ScreenNameTrackerTest {

    class SampleActivity : Activity()
    class HostFragmentActivity : FragmentActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
        }
    }
    class CheckoutFragment : Fragment()
    class CartFragment : Fragment()

    @Test
    fun `tracks Activity screen name, foreground transitions, and manual override`() {
        val foregroundEvents = mutableListOf<Boolean>()
        val tracker = ScreenNameTracker(
            application = RuntimeEnvironment.getApplication(),
            onForegroundChanged = { foregroundEvents.add(it) },
        )
        tracker.start()

        val controller = Robolectric.buildActivity(SampleActivity::class.java).create().start().resume()
        assertThat(tracker.getScreenName()).isEqualTo("SampleActivity")
        assertThat(tracker.isInForeground()).isTrue()
        assertThat(foregroundEvents).containsExactly(true)

        tracker.setManualScreenName("CustomCheckoutFlow")
        assertThat(tracker.getScreenName()).isEqualTo("CustomCheckoutFlow")

        tracker.setManualScreenName(null)
        assertThat(tracker.getScreenName()).isEqualTo("SampleActivity")

        controller.pause().stop()
        assertThat(tracker.isInForeground()).isFalse()
        assertThat(foregroundEvents).containsExactly(true, false)

        controller.destroy()
        tracker.close()
    }

    @Test
    fun `tracks resumed AndroidX Fragment screen name`() {
        val tracker = ScreenNameTracker(application = RuntimeEnvironment.getApplication())
        tracker.start()

        val controller = Robolectric.buildActivity(HostFragmentActivity::class.java)
            .create()
            .start()
            .resume()
        assertThat(tracker.getScreenName()).isEqualTo("HostFragmentActivity")

        val activity = controller.get()
        val checkout = CheckoutFragment()
        activity.supportFragmentManager.beginTransaction()
            .add(checkout, "checkout")
            .commitNow()

        assertThat(tracker.getScreenName()).isEqualTo("CheckoutFragment")

        // Removing the fragment while the host Activity stays resumed must fall back to the Activity name.
        activity.supportFragmentManager.beginTransaction()
            .remove(checkout)
            .commitNow()

        assertThat(tracker.getScreenName()).isEqualTo("HostFragmentActivity")

        controller.pause().stop().destroy()
        tracker.close()
    }

    @Test
    fun `falls back to remaining resumed fragment and does not clobber newly resumed activity`() {
        val tracker = ScreenNameTracker(application = RuntimeEnvironment.getApplication())
        tracker.start()

        val hostController = Robolectric.buildActivity(HostFragmentActivity::class.java)
            .create()
            .start()
            .resume()
        val hostActivity = hostController.get()

        val cart = CartFragment()
        val checkout = CheckoutFragment()
        hostActivity.supportFragmentManager.beginTransaction()
            .add(cart, "cart")
            .commitNow()
        assertThat(tracker.getScreenName()).isEqualTo("CartFragment")

        hostActivity.supportFragmentManager.beginTransaction()
            .add(checkout, "checkout")
            .commitNow()
        assertThat(tracker.getScreenName()).isEqualTo("CheckoutFragment")

        // Removing the top fragment restores the earlier resumed fragment.
        hostActivity.supportFragmentManager.beginTransaction()
            .remove(checkout)
            .commitNow()
        assertThat(tracker.getScreenName()).isEqualTo("CartFragment")

        // Launching a second Activity and pausing the first must keep the second Activity's screen name.
        val secondController = Robolectric.buildActivity(SecondActivity::class.java)
            .create()
            .start()
            .resume()
        assertThat(tracker.getScreenName()).isEqualTo("SecondActivity")

        hostController.pause().stop()
        assertThat(tracker.getScreenName()).isEqualTo("SecondActivity")

        secondController.pause().stop().destroy()
        hostController.destroy()
        tracker.close()
    }

    class SecondActivity : Activity()

    @Test
    fun `unmatched stop from pre-existing activity does not background a newly started activity`() {
        val foregroundEvents = mutableListOf<Boolean>()
        // Activity A is already resumed before replay (and ScreenNameTracker) starts.
        val activityA = Robolectric.buildActivity(SampleActivity::class.java).create().start().resume()

        val tracker = ScreenNameTracker(
            application = RuntimeEnvironment.getApplication(),
            onForegroundChanged = { foregroundEvents.add(it) },
        )
        tracker.start()

        // Activity A launches Activity B -> B starts & resumes, then A stops.
        val activityB = Robolectric.buildActivity(SecondActivity::class.java).create().start().resume()
        activityA.pause().stop()

        assertThat(tracker.isInForeground()).isTrue()
        assertThat(foregroundEvents).containsExactly(true)

        // Only when B stops does the app enter background.
        activityB.pause().stop()
        assertThat(tracker.isInForeground()).isFalse()
        assertThat(foregroundEvents).containsExactly(true, false)

        activityA.destroy()
        activityB.destroy()
        tracker.close()
    }

    @Test
    fun `invokes onActivityWindowDestroyed on destroy so fallback window registrations are released`() {
        val resumedWindows = mutableListOf<Pair<android.view.View, android.view.Window>>()
        val destroyedWindows = mutableListOf<Pair<android.view.View?, android.view.Window?>>()
        val tracker = ScreenNameTracker(
            application = RuntimeEnvironment.getApplication(),
            onActivityWindowResumed = { view, window -> resumedWindows.add(view to window) },
            onActivityWindowDestroyed = { view, window -> destroyedWindows.add(view to window) },
        )
        tracker.start()

        val controller = Robolectric.buildActivity(SampleActivity::class.java).create().start().resume()
        val activity = controller.get()
        assertThat(resumedWindows).hasSize(1)
        assertThat(tracker.getResumedActivityWindow()?.second).isSameAs(activity.window)

        controller.pause().stop().destroy()
        assertThat(destroyedWindows).hasSize(1)
        assertThat(destroyedWindows.single().second).isSameAs(activity.window)
        assertThat(tracker.getResumedActivityWindow()).isNull()

        tracker.close()
    }
}
