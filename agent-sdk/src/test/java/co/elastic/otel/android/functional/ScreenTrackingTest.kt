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

import co.elastic.otel.android.ElasticApmAgent
import co.elastic.otel.android.features.diskbuffering.DiskBufferingConfiguration
import co.elastic.otel.android.test.exporter.InMemoryExporterProvider
import co.elastic.otel.android.test.processor.SimpleProcessorFactory
import co.elastic.otel.android.testutils.DummySntpClient
import co.elastic.otel.android.processors.ProcessorFactory
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.trace.Span
import io.opentelemetry.context.Context
import io.opentelemetry.context.ContextKey
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.data.SpanData
import java.util.concurrent.CopyOnWriteArrayList
import io.opentelemetry.sdk.trace.SpanProcessor
import io.opentelemetry.sdk.trace.ReadWriteSpan
import io.opentelemetry.sdk.trace.ReadableSpan
import io.opentelemetry.sdk.trace.export.SpanExporter
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class ScreenTrackingTest {
    private lateinit var agent: ElasticApmAgent
    private val exporters = InMemoryExporterProvider()
    private val exportedSpans = CopyOnWriteArrayList<SpanData>()
    private val contextKey = ContextKey.named<String>("screen-test-context")
    private val screenName = AttributeKey.stringKey("app.screen.name")

    @Before
    fun setUp() {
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
                        }
                        override fun isStartRequired() = true
                        override fun onEnd(span: ReadableSpan) {}
                        override fun isEndRequired() = false
                    }, SimpleSpanProcessor.create(exporter))
            })
            .apply {
                internalExporterProviderInterceptor = co.elastic.otel.android.interceptor.Interceptor { exporters }
                internalSntpClient = DummySntpClient()
            }.build()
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
        assertThat(spans[0].endEpochNanos).isLessThanOrEqualTo(spans[1].startEpochNanos)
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
        for (name in listOf("background", "with-key", "no-parent")) {
            assertThat(spans.getValue(name).parentSpanId).isEqualTo(loadSpan.spanId)
            assertThat(spans.getValue(name).traceId).isEqualTo(loadSpan.traceId)
        }
        assertThat(spans.getValue("with-key").attributes.get(AttributeKey.stringKey("test.context"))).isEqualTo("kept")
        assertThat(spans.getValue("explicit-child").parentSpanId).isEqualTo(explicitParent.spanContext.spanId)
        assertThat(spans.getValue("after").parentSpanContext.isValid).isFalse()
    }

}
