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
package co.elastic.otel.android.functional

import android.app.Activity
import android.graphics.Canvas
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.Window
import co.elastic.otel.android.ElasticApmAgent
import co.elastic.otel.android.features.diskbuffering.DiskBufferingConfiguration
import co.elastic.otel.android.test.exporter.InMemoryExporterProvider
import co.elastic.otel.android.test.processor.SimpleProcessorFactory
import co.elastic.otel.android.testutils.DummySntpClient
import io.opentelemetry.api.common.AttributeKey
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24])
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class ActivityWindowScreenTrackingTest {
    private lateinit var agent: ElasticApmAgent
    private val exporters = InMemoryExporterProvider()

    @Before
    fun setUp() {
        agent = ElasticApmAgent.builder(RuntimeEnvironment.getApplication())
            .setExportUrl("http://localhost:4318")
            .setDiskBufferingConfiguration(DiskBufferingConfiguration.disabled())
            .setProcessorFactory(SimpleProcessorFactory())
            .apply {
                internalExporterProviderInterceptor = co.elastic.otel.android.interceptor.Interceptor { exporters }
                internalSntpClient = DummySntpClient()
            }.build()
        await().atMost(5, TimeUnit.SECONDS).until {
            agent.getExporterGateManager().allGatesAreOpen()
        }
    }

    @After
    fun tearDown() { agent.close() }

    class WindowFeatureActivity : Activity() {
        var decorWasAbsent = false
        var featureAccepted = false
        var draws = 0
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(android.R.style.Theme)
            super.onCreate(savedInstanceState)
            decorWasAbsent = window.peekDecorView() == null
            featureAccepted = requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(object : View(this) {
                override fun onDraw(canvas: Canvas) {
                    draws++
                    super.onDraw(canvas)
                }
            })
        }
    }

    @Test
    fun `API 24 default tracking preserves window features and ends at first draw after attachment`() {
        assertThat(RuntimeEnvironment.getApiLevel()).isEqualTo(24)
        val activity = Robolectric.buildActivity(WindowFeatureActivity::class.java).create()
        assertThat(activity.get().decorWasAbsent).isTrue()
        assertThat(activity.get().featureAccepted).isTrue()
        assertThat(activity.get().window.hasFeature(Window.FEATURE_NO_TITLE)).isTrue()
        assertThat(activity.get().findViewById<View>(android.R.id.title))
            .describedAs("the inflated window honors FEATURE_NO_TITLE")
            .isNull()
        assertThat(exporters.getFinishedSpans()).isEmpty()
        val decor = activity.get().window.peekDecorView()!!
        assertThat(decor.isAttachedToWindow).isFalse()
        activity.start().resume()
        assertThat(exporters.getFinishedSpans()).isEmpty()
        activity.visible()
        assertThat(decor.isAttachedToWindow).isTrue()
        // Legacy graphics skips draw traversal. Dispatch on the attached platform observer,
        // after its API 24 merge, then draw before draining the after-draw work.
        decor.viewTreeObserver.dispatchOnDraw()
        decor.draw(Canvas())
        assertThat(exporters.getFinishedSpans()).isEmpty()
        shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
        assertThat(activity.get().draws).isGreaterThan(0)
        val screenName = AttributeKey.stringKey("app.screen.name")
        val load = exporters.getFinishedSpans().single()
        assertThat(load.name).isEqualTo("elastic.app.screen.load")
        assertThat(load.attributes.get(screenName)).isEqualTo("WindowFeatureActivity")
        agent.getOpenTelemetry().logsBridge.get("screen-test").logRecordBuilder().setBody("screen").emit()
        assertThat(exporters.getFinishedLogRecords().single().attributes.get(screenName)).isEqualTo("WindowFeatureActivity")
        agent.getOpenTelemetry().getTracer("screen-test").spanBuilder("after-draw").startSpan().end()
        assertThat(exporters.getFinishedSpans().last().parentSpanContext.isValid).isFalse()
        activity.pause().stop().destroy()
        assertThat(exporters.getFinishedSpans()).hasSize(2)
    }
}
