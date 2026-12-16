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
import co.elastic.otel.android.features.screen.ActivityScreenTrackingStrategy
import co.elastic.otel.android.features.screen.ScreenLoad
import co.elastic.otel.android.features.screen.ScreenTrackingStrategy
import co.elastic.otel.android.processors.ProcessorFactory
import co.elastic.otel.android.test.exporter.InMemoryExporterProvider
import co.elastic.otel.android.test.processor.SimpleProcessorFactory
import co.elastic.otel.android.testutils.DummySntpClient
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.context.Context
import io.opentelemetry.context.ContextKey
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.ReadWriteSpan
import io.opentelemetry.sdk.trace.ReadableSpan
import io.opentelemetry.sdk.trace.SpanProcessor
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import io.opentelemetry.sdk.trace.export.SpanExporter
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.awaitility.Awaitility.await
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode
import java.io.Closeable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScreenTrackingTest {
    private lateinit var agent: ElasticApmAgent
    private val exporters = InMemoryExporterProvider()
    private val exportedSpans = CopyOnWriteArrayList<SpanData>()
    private var onSpanStart: (ReadWriteSpan) -> Unit = {}
    private var onSpanEnd: (ReadableSpan) -> Unit = {}
    private val contextKey = ContextKey.named<String>("screen-test-context")
    private val screenName = AttributeKey.stringKey("app.screen.name")

    @Before
    fun setUp() {
        // Load the context provider in Robolectric's sandbox before the metrics worker can initialize it.
        Context.current()
        buildAgent()
    }

    private fun buildAgent(strategy: ScreenTrackingStrategy?) {
        buildAgent { setScreenTrackingStrategy(strategy) }
    }

    private fun buildAgent(configure: ElasticApmAgent.Builder.() -> Unit = {}) {
        exporters.reset()
        agent = ElasticApmAgent.builder(RuntimeEnvironment.getApplication())
            .setExportUrl("http://localhost:4318")
            .setDiskBufferingConfiguration(DiskBufferingConfiguration.disabled())
            .addSpanExporterInterceptor { exporter ->
                object : SpanExporter by exporter {
                    override fun export(spans: Collection<SpanData>): CompletableResultCode {
                        exportedSpans.addAll(spans)
                        return exporter.export(spans)
                    }
                }
            }
            .setProcessorFactory(object : ProcessorFactory by SimpleProcessorFactory() {
                override fun createSpanProcessor(exporter: SpanExporter?): SpanProcessor =
                    SpanProcessor.composite(object : SpanProcessor {
                        override fun onStart(parentContext: Context, span: ReadWriteSpan) {
                            parentContext.get(contextKey)?.let { span.setAttribute("test.context", it) }
                            onSpanStart(span)
                        }
                        override fun isStartRequired() = true
                        override fun onEnd(span: ReadableSpan) = onSpanEnd(span)
                        override fun isEndRequired() = true
                    }, SimpleSpanProcessor.create(exporter))
            })
            .apply {
                internalExporterProviderInterceptor = co.elastic.otel.android.interceptor.Interceptor { exporters }
                internalSntpClient = DummySntpClient()
            }.apply(configure).build()
        await().atMost(5, TimeUnit.SECONDS).until {
            agent.getExporterGateManager().allGatesAreOpen()
        }
    }

    @After
    fun tearDown() {
        agent.close()
    }

    @Test
    fun `records snapshot the current screen when created on any thread`() {
        val tracer = agent.getOpenTelemetry().getTracer("screen-test")
        val logger = agent.getOpenTelemetry().logsBridge.get("screen-test")
        tracer.spanBuilder("before").startSpan().end()
        logger.logRecordBuilder().setBody("before").emit()
        agent.getScreenRecorder().setCurrentScreen("Home")
        val earlier = tracer.spanBuilder("earlier").startSpan()
        logger.logRecordBuilder().setBody("home").emit()
        Thread {
            agent.getScreenRecorder().setCurrentScreen("Details")
        }.apply { start(); join() }
        tracer.spanBuilder("later").startSpan().end()
        logger.logRecordBuilder().setBody("details").emit()
        earlier.end()

        val spans = exportedSpans.associateBy { it.name }
        assertThat(spans.getValue("before").attributes.get(screenName)).isNull()
        assertThat(spans.getValue("earlier").attributes.get(screenName)).isEqualTo("Home")
        assertThat(spans.getValue("later").attributes.get(screenName)).isEqualTo("Details")
        assertThat(exporters.getFinishedLogRecords().map { it.attributes.get(screenName) })
            .containsExactly(null, "Home", "Details")
    }
    @Test
    fun `load handles end once and old handles cannot end a newer load`() {
        val first = agent.getScreenRecorder().startScreenLoad("Home")
        val second = agent.getScreenRecorder().startScreenLoad("Details")
        first.end()
        first.end()
        assertThat(exportedSpans).hasSize(1)
        second.end()
        second.end()
        val spans = exportedSpans
        assertThat(spans).hasSize(2)
        assertThat(spans.map { it.name }).containsOnly("elastic.app.screen.load")
        assertThat(spans.map { it.attributes.get(screenName) }).containsExactly("Home", "Details")
    }

    @Test
    fun `a load started by a span processor supersedes the load that triggered it`() {
        val recorder = agent.getScreenRecorder()
        lateinit var details: ScreenLoad
        onSpanStart = {
            onSpanStart = {}
            details = recorder.startScreenLoad("Details")
        }
        val home = recorder.startScreenLoad("Home")
        home.end()
        agent.getOpenTelemetry().getTracer("screen-test").spanBuilder("request").startSpan().end()
        details.end()
        assertRequestBelongsToDetails()
    }

    @Test
    fun `requests see the new load while the previous load is being exported`() {
        val recorder = agent.getScreenRecorder()
        val home = recorder.startScreenLoad("Home")
        val endingHome = CountDownLatch(1)
        val resumeExport = CountDownLatch(1)
        onSpanEnd = { span ->
            if (span.getAttribute(screenName) == "Home") {
                endingHome.countDown()
                check(resumeExport.await(5, TimeUnit.SECONDS))
            }
        }
        val replacement = FutureTask { recorder.startScreenLoad("Details") }
        Thread(replacement).start()
        try {
            assertThat(endingHome.await(5, TimeUnit.SECONDS)).isTrue()
            agent.getOpenTelemetry().getTracer("screen-test").spanBuilder("request").startSpan().end()
        } finally {
            resumeExport.countDown()
            replacement.get(5, TimeUnit.SECONDS).end()
            home.end()
        }
        assertRequestBelongsToDetails()
    }

    private fun assertRequestBelongsToDetails() {
        val request = exportedSpans.single { it.name == "request" }
        val details = exportedSpans.single {
            it.name == "elastic.app.screen.load" && it.attributes.get(screenName) == "Details"
        }
        assertThat(request.attributes.get(screenName)).isEqualTo("Details")
        assertThat(request.parentSpanId).isEqualTo(details.spanId)
    }

    @Test
    fun `closing the agent exports an open load and setting a name exports none`() {
        agent.getScreenRecorder().setCurrentScreen("Home")
        assertThat(exportedSpans).isEmpty()
        val load = agent.getScreenRecorder().startScreenLoad("Details")
        agent.close()
        load.end()
        assertThat(exportedSpans).hasSize(1)
        assertThat(exportedSpans.single().name).isEqualTo("elastic.app.screen.load")
    }

    @Test
    fun `open loads parent orphan spans across threads and retain context entries`() {
        val otel = agent.getOpenTelemetry()
        val tracer = otel.tracerBuilder("screen-test").setInstrumentationVersion("1").setSchemaUrl("https://example.test/schema").build()
        val explicitParent = tracer.spanBuilder("explicit-parent").startSpan()
        val load = agent.getScreenRecorder().startScreenLoad("Home")
        Thread {
            tracer.spanBuilder("background").setAttribute("test.fluent", true).startSpan().end()
        }.apply { start(); join() }
        tracer.spanBuilder("with-key").setParent(Context.root().with(contextKey, "kept"))
            .setAllAttributes(io.opentelemetry.api.common.Attributes.empty()).startSpan().end()
        tracer.spanBuilder("explicit-child").setParent(Context.root().with(explicitParent)).startSpan().end()
        otel.tracerProvider.get("versioned", "1").spanBuilder("no-parent").setNoParent().startSpan().end()
        load.end()
        tracer.spanBuilder("after").startSpan().end()
        explicitParent.end()

        val spans = exportedSpans.associateBy { it.name }
        val loadSpan = spans.getValue("elastic.app.screen.load")
        for (name in listOf("background", "with-key")) {
            assertThat(spans.getValue(name).parentSpanId).isEqualTo(loadSpan.spanId)
            assertThat(spans.getValue(name).traceId).isEqualTo(loadSpan.traceId)
        }
        assertThat(spans.getValue("with-key").attributes.get(AttributeKey.stringKey("test.context"))).isEqualTo("kept")
        assertThat(spans.getValue("explicit-child").parentSpanId).isEqualTo(explicitParent.spanContext.spanId)
        assertThat(spans.getValue("after").parentSpanContext.isValid).isFalse()
        assertThat(spans.getValue("no-parent").parentSpanContext.isValid).isFalse()
        assertThat(spans.getValue("no-parent").traceId).isNotEqualTo(loadSpan.traceId)
    }

    private fun emitLog() {
        agent.getOpenTelemetry().logsBridge.get("screen-test").logRecordBuilder().setBody("screen").emit()
    }

    private fun drawFrames() {
        shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
    }

    open class HomeActivity : Activity() {
        var draws = 0
        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            configureWindow()
            setContentView(object : View(this) {
                override fun onDraw(canvas: Canvas) {
                    draws++
                    super.onDraw(canvas)
                }
            })
        }
        protected open fun configureWindow() {}
    }
    class WindowFeatureActivity : HomeActivity() {
        var decorWasAbsent = false
        var featureAccepted = false
        override fun configureWindow() {
            decorWasAbsent = window.peekDecorView() == null
            featureAccepted = requestWindowFeature(Window.FEATURE_NO_TITLE)
        }
    }
    class DetailsActivity : HomeActivity()
    class EmptyActivity : Activity()
    class FinishingActivity : Activity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            finish()
        }
    }

    @Test
    fun `Activity load ends after its first real window draw`() {
        val activity = Robolectric.buildActivity(HomeActivity::class.java).create()
        assertThat(exportedSpans).isEmpty()
        assertThat(activity.get().draws).isZero()
        activity.start().resume()
        assertThat(activity.get().draws).isZero()
        assertThat(exportedSpans).isEmpty()
        activity.visible()
        drawFrames()
        assertThat(activity.get().draws).isGreaterThan(0)
        assertThat(exportedSpans).hasSize(1)
        assertThat(exportedSpans.single().name).isEqualTo("elastic.app.screen.load")
        assertThat(exportedSpans.single().attributes.get(screenName)).isEqualTo("HomeActivity")
        activity.get().window.decorView.invalidate()
        drawFrames()
        assertThat(exportedSpans).hasSize(1)
        activity.pause().stop().destroy()
    }

    @Test
    fun `Activity without content ends its load after its first real window draw`() {
        val activity = Robolectric.buildActivity(EmptyActivity::class.java).create().start().resume()
        assertThat(exportedSpans).isEmpty()
        val decor = requireNotNull(activity.get().window.peekDecorView())
        var draws = 0
        decor.viewTreeObserver.addOnDrawListener { draws++ }
        assertThat(draws).isZero()
        assertThat(exportedSpans).isEmpty()
        activity.visible()
        drawFrames()
        assertThat(draws).isGreaterThan(0)
        assertThat(exportedSpans).hasSize(1)
        assertThat(exportedSpans.single().name).isEqualTo("elastic.app.screen.load")
        assertThat(exportedSpans.single().attributes.get(screenName)).isEqualTo("EmptyActivity")
        decor.invalidate()
        drawFrames()
        activity.pause().stop().destroy()
        assertThat(exportedSpans).hasSize(1)
    }

    @Test
    fun `Activities return to the current screen without loads and recreation creates a load`() {
        val home = Robolectric.buildActivity(HomeActivity::class.java).setup().visible()
        drawFrames()
        home.pause().stop()
        val details = Robolectric.buildActivity(DetailsActivity::class.java).setup().visible()
        drawFrames()
        emitLog()
        details.pause().stop().destroy()
        home.restart().start().resume().visible()
        drawFrames()
        emitLog()
        assertThat(exportedSpans.map { it.attributes.get(screenName) }).containsExactly("HomeActivity", "DetailsActivity")
        assertThat(exporters.getFinishedLogRecords().map { it.attributes.get(screenName) }).containsExactly("DetailsActivity", "HomeActivity")
        home.recreate().visible()
        drawFrames()
        assertThat(exportedSpans.map { it.attributes.get(screenName) }).containsExactly("HomeActivity", "DetailsActivity", "HomeActivity")
        home.pause().stop().destroy()
    }

    @Test
    fun `an Activity finishing in onCreate exports its load without drawing`() {
        val activity = Robolectric.buildActivity(FinishingActivity::class.java).create()
        assertThat(activity.get().isFinishing).isTrue()
        assertThat(exportedSpans).isEmpty()
        activity.destroy()
        assertThat(exportedSpans).hasSize(1)
        assertThat(exportedSpans.single().attributes.get(screenName)).isEqualTo("FinishingActivity")
    }

    @Test
    fun `resolvers rename or exclude Activities and resolve each only once`() {
        agent.close()
        val resolved = mutableListOf<Activity>()
        buildAgent(ActivityScreenTrackingStrategy(RuntimeEnvironment.getApplication()) {
            resolved.add(it)
            if (it is DetailsActivity) null else "Home"
        })
        val home = Robolectric.buildActivity(HomeActivity::class.java).setup().visible()
        drawFrames()
        home.pause().stop()
        val excluded = Robolectric.buildActivity(DetailsActivity::class.java).setup().visible()
        drawFrames()
        emitLog()
        assertThat(exportedSpans.map { it.attributes.get(screenName) }).containsExactly("Home")
        assertThat(exporters.getFinishedLogRecords().single().attributes.get(screenName)).isEqualTo("Home")
        excluded.pause().stop().destroy()
        home.restart().start().resume().visible()
        drawFrames()
        assertThat(resolved).containsExactly(home.get(), excluded.get())
        home.pause().stop().destroy()
    }

    @Test
    fun `a resolver exception skips only the failing Activity and preserves the open load`() {
        agent.close()
        buildAgent(ActivityScreenTrackingStrategy(RuntimeEnvironment.getApplication()) {
            if (it is DetailsActivity) error("Cannot resolve Details")
            "Home"
        })
        val previous = agent.getScreenRecorder().startScreenLoad("Previous")
        val skipped = Robolectric.buildActivity(DetailsActivity::class.java).setup().visible()
        drawFrames()
        emitLog()
        skipped.pause().stop().destroy()
        assertThat(exporters.getFinishedLogRecords().single().attributes.get(screenName)).isEqualTo("Previous")
        assertThat(exportedSpans).isEmpty()
        previous.end()

        val home = Robolectric.buildActivity(HomeActivity::class.java).setup().visible()
        drawFrames()
        assertThat(exportedSpans.map { it.attributes.get(screenName) }).containsExactly("Previous", "Home")
        home.pause().stop().destroy()
    }

    @Test
    fun `null strategy disables detection and keeps manual recording available`() {
        agent.close()
        buildAgent(null)
        val activity = Robolectric.buildActivity(HomeActivity::class.java).setup().visible()
        drawFrames()
        emitLog()
        assertThat(exportedSpans).isEmpty()
        assertThat(exporters.getFinishedLogRecords().single().attributes.get(screenName)).isNull()
        val load = agent.getScreenRecorder().startScreenLoad("Compose destination")
        emitLog()
        load.end()
        assertThat(exportedSpans.single().attributes.get(screenName)).isEqualTo("Compose destination")
        assertThat(exporters.getFinishedLogRecords().last().attributes.get(screenName)).isEqualTo("Compose destination")
        activity.pause().stop().destroy()
    }

    @Test
    fun `custom strategy receives the recorder and closes once with the agent`() {
        agent.close()
        var closes = 0
        buildAgent(ScreenTrackingStrategy { recorder ->
            val load = recorder.startScreenLoad("Custom")
            load.end()
            Closeable { closes++ }
        })
        emitLog()
        assertThat(exportedSpans.single().attributes.get(screenName)).isEqualTo("Custom")
        assertThat(exporters.getFinishedLogRecords().single().attributes.get(screenName)).isEqualTo("Custom")
        agent.close()
        agent.close()
        assertThat(closes).isEqualTo(1)
    }

    @Test
    fun `agent still closes an open load when strategy cleanup throws`() {
        agent.close()
        val failure = IllegalStateException("Strategy cleanup failed")
        buildAgent(ScreenTrackingStrategy { Closeable { throw failure } })
        val load = agent.getScreenRecorder().startScreenLoad("Home")

        assertThatThrownBy { agent.close() }.isSameAs(failure)
        assertThat(exportedSpans.single().attributes.get(screenName)).isEqualTo("Home")
        load.end()
        agent.close()
        assertThat(exportedSpans).hasSize(1)
    }

    @Test
    fun `explicit root and parent selections obey the last nonnull selection`() {
        val tracer = agent.getOpenTelemetry().getTracer("screen-test")
        val explicit = tracer.spanBuilder("explicit").startSpan()
        val load = agent.getScreenRecorder().startScreenLoad("Home")
        tracer.spanBuilder("root-after-parent").setParent(Context.root().with(explicit)).setNoParent().startSpan().end()
        tracer.spanBuilder("parent-after-root").setNoParent().setParent(Context.root().with(explicit)).startSpan().end()
        tracer.spanBuilder("orphan-after-root").setNoParent().setParent(Context.root().with(contextKey, "kept")).startSpan().end()
        tracer.spanBuilder("root-after-null").setNoParent().setParent(null).startSpan().end()
        tracer.spanBuilder("parent-after-null").setParent(Context.root().with(explicit)).setParent(null).startSpan().end()
        load.end()
        explicit.end()
        val spans = exportedSpans.associateBy { it.name }
        for (name in listOf("root-after-parent", "root-after-null")) {
            assertThat(spans.getValue(name).parentSpanContext.isValid).isFalse()
        }
        for (name in listOf("parent-after-root", "parent-after-null")) {
            assertThat(spans.getValue(name).parentSpanId).isEqualTo(explicit.spanContext.spanId)
        }
        assertThat(spans.getValue("orphan-after-root").parentSpanId).isEqualTo(spans.getValue("elastic.app.screen.load").spanId)
        assertThat(spans.getValue("orphan-after-root").attributes.get(AttributeKey.stringKey("test.context"))).isEqualTo("kept")
    }

    @Test
    fun `Java callers retain nullable SDK arguments through the wrapper`() {
        val load = agent.getScreenRecorder().startScreenLoad("Home")
        JavaScreenParentingCalls.emitWithNulls(agent.getOpenTelemetry())
        load.end()
        val spans = exportedSpans.associateBy { it.name }
        val span = spans.getValue("java-null-span")
        assertThat(span.parentSpanId).isEqualTo(spans.getValue("elastic.app.screen.load").spanId)
        assertThat(span.attributes.get(AttributeKey.stringKey("valid"))).isEqualTo("kept")
        assertThat(span.attributes.get(screenName)).isEqualTo("Home")
        assertThat(spans.getValue("java-null-root").parentSpanContext.isValid).isFalse()
    }

    @Test
    fun `closed recorder cannot change screens or loads across agent restart`() {
        val stale = agent.getScreenRecorder()
        agent.close()
        stale.setCurrentScreen("Stale")
        val ignoredBeforeRestart = stale.startScreenLoad("Stale load")
        ignoredBeforeRestart.end()
        buildAgent()
        emitLog()
        stale.setCurrentScreen("Still stale")
        val ignoredAfterRestart = stale.startScreenLoad("Still stale load")
        val tracer = agent.getOpenTelemetry().getTracer("screen-test")
        tracer.spanBuilder("fresh").startSpan().end()
        emitLog()
        agent.getScreenRecorder().setCurrentScreen("Fresh")
        stale.setCurrentScreen("Stale again")
        emitLog()
        ignoredAfterRestart.end()
        assertThat(exportedSpans.map { it.name }).containsExactly("fresh")
        assertThat(exportedSpans.single().attributes.get(screenName)).isNull()
        assertThat(exportedSpans.single().parentSpanContext.isValid).isFalse()
        assertThat(exporters.getFinishedLogRecords().map { it.attributes.get(screenName) }).containsExactly(null, null, "Fresh")
    }

    @Test
    fun `newest SDK window features survive onCreate and load ends on first draw`() {
        val activity = Robolectric.buildActivity(WindowFeatureActivity::class.java).create()
        assertThat(activity.get().decorWasAbsent).isTrue()
        assertThat(activity.get().featureAccepted).isTrue()
        assertThat(activity.get().window.hasFeature(Window.FEATURE_NO_TITLE)).isTrue()
        assertThat(exportedSpans).isEmpty()
        val decor = activity.get().window.peekDecorView()!!
        assertThat(decor.isAttachedToWindow).isFalse()
        activity.start().resume()
        assertThat(exportedSpans).isEmpty()
        activity.visible()
        assertThat(decor.isAttachedToWindow).isTrue()
        drawFrames()
        assertThat(activity.get().draws).isGreaterThan(0)
        assertThat(exportedSpans).hasSize(1)
        assertThat(exportedSpans.single().name).isEqualTo("elastic.app.screen.load")
        assertThat(exportedSpans.single().attributes.get(screenName)).isEqualTo("WindowFeatureActivity")
        emitLog()
        assertThat(exporters.getFinishedLogRecords().last().attributes.get(screenName)).isEqualTo("WindowFeatureActivity")
        agent.getOpenTelemetry().getTracer("screen-test").spanBuilder("after-draw").startSpan().end()
        assertThat(exportedSpans.last().parentSpanContext.isValid).isFalse()
        activity.pause().stop().destroy()
        assertThat(exportedSpans).hasSize(2)
    }

}
