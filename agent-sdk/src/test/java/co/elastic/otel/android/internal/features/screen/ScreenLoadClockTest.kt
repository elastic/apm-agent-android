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
package co.elastic.otel.android.internal.features.screen

import co.elastic.otel.android.internal.features.clock.MutableClock
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.common.Clock
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import org.assertj.core.api.Assertions.assertThat
import org.junit.Test

class ScreenLoadClockTest {
    @Test
    fun `all load endings preserve elapsed duration across forward and backward clock switches`() {
        for (offset in listOf(-60_000_000_000L, 60_000_000_000L)) {
            for (ending in listOf("handle", "replacement", "close")) {
                var monotonic = 100L
                fun fixedEpoch(epoch: Long) = object : Clock {
                    override fun now() = epoch
                    override fun nanoTime() = monotonic
                }
                val epoch = 1_000_000_000_000L
                val clock = MutableClock(fixedEpoch(epoch))
                val exporter = InMemorySpanExporter.create()
                val sdk = OpenTelemetrySdk.builder().setTracerProvider(
                    SdkTracerProvider.builder().setClock(clock)
                        .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()
                ).build()
                val recorder = DefaultScreenRecorder(sdk, clock)
                try {
                    val load = recorder.startScreenLoad("Home")
                    monotonic += 15_000_000L
                    clock.setDelegate(fixedEpoch(epoch + offset))
                    when (ending) {
                        "handle" -> load.end()
                        "replacement" -> recorder.startScreenLoad("Next").end()
                        "close" -> recorder.close()
                    }
                    load.end()
                    val first = exporter.finishedSpanItems.first()
                    assertThat(first.name).isEqualTo("elastic.app.screen.load")
                    assertThat(first.endEpochNanos - first.startEpochNanos)
                        .describedAs("duration for offset %s ended by %s", offset, ending)
                        .isEqualTo(15_000_000L)
                    if (ending == "replacement") {
                        assertThat(first.endEpochNanos).isLessThanOrEqualTo(exporter.finishedSpanItems.last().startEpochNanos)
                    }
                } finally {
                    recorder.close()
                    sdk.close()
                }
            }
        }
    }
}
