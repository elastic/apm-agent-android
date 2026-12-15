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
import io.opentelemetry.api.common.AttributeKey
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
    private val screenName = AttributeKey.stringKey("app.screen.name")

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

        val spans = exporters.getFinishedSpans().associateBy { it.name }
        assertThat(spans.getValue("before").attributes.get(screenName)).isNull()
        assertThat(spans.getValue("earlier").attributes.get(screenName)).isEqualTo("Home")
        assertThat(spans.getValue("later").attributes.get(screenName)).isEqualTo("Details")
        assertThat(exporters.getFinishedLogRecords().map { it.attributes.get(screenName) })
            .containsExactly(null, "Home", "Details")
    }
}
