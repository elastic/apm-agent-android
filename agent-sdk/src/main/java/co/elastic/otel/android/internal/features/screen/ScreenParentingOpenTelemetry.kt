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

import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.trace.*
import io.opentelemetry.context.Context
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * This class is internal and is hence not for public use. Its APIs are unstable and can change at
 * any time.
 */
internal class ScreenParentingOpenTelemetry(private val delegate: OpenTelemetry) : OpenTelemetry {
    private val provider = object : TracerProvider {
        override fun get(name: String?): Tracer = wrap(delegate.tracerProvider.get(name))
        override fun get(name: String?, version: String?): Tracer = wrap(delegate.tracerProvider.get(name, version))
        override fun tracerBuilder(name: String?): TracerBuilder {
            val builder = delegate.tracerProvider.tracerBuilder(name)
            return object : TracerBuilder {
                override fun setSchemaUrl(url: String?): TracerBuilder = apply { builder.setSchemaUrl(url) }
                override fun setInstrumentationVersion(version: String?): TracerBuilder = apply { builder.setInstrumentationVersion(version) }
                override fun build(): Tracer = wrap(builder.build())
            }
        }
    }
    override fun getTracerProvider(): TracerProvider = provider
    override fun getMeterProvider() = delegate.meterProvider
    override fun getLogsBridge() = delegate.logsBridge
    override fun getPropagators() = delegate.propagators

    private fun wrap(tracer: Tracer): Tracer = object : Tracer {
        override fun isEnabled(): Boolean = tracer.isEnabled
        override fun spanBuilder(name: String?): SpanBuilder = ParentingSpanBuilder(tracer.spanBuilder(name))
    }

    private class ParentingSpanBuilder(private val delegate: SpanBuilder) : SpanBuilder {
        private var parent: Context? = null
        private var noParent = false
        override fun setParent(context: Context?): SpanBuilder = apply {
            if (context != null) {
                parent = context
                noParent = false
            }
        }
        override fun setNoParent(): SpanBuilder = apply { noParent = true }
        override fun startSpan(): Span = if (noParent) delegate.setNoParent().startSpan()
            else delegate.setParent(CurrentScreen.parent(parent ?: Context.current())).startSpan()
        override fun addLink(context: SpanContext?): SpanBuilder = apply { delegate.addLink(context) }
        override fun addLink(context: SpanContext?, attributes: Attributes?): SpanBuilder = apply { delegate.addLink(context, attributes) }
        override fun setAttribute(key: String?, value: String?): SpanBuilder = apply { delegate.setAttribute(key, value) }
        override fun setAttribute(key: String?, value: Long): SpanBuilder = apply { delegate.setAttribute(key, value) }
        override fun setAttribute(key: String?, value: Double): SpanBuilder = apply { delegate.setAttribute(key, value) }
        override fun setAttribute(key: String?, value: Boolean): SpanBuilder = apply { delegate.setAttribute(key, value) }
        override fun <T : Any> setAttribute(key: AttributeKey<T>?, value: T?): SpanBuilder = apply { delegate.setAttribute(key, value) }
        override fun setAllAttributes(attributes: Attributes?): SpanBuilder = apply { delegate.setAllAttributes(attributes) }
        override fun setSpanKind(kind: SpanKind?): SpanBuilder = apply { delegate.setSpanKind(kind) }
        override fun setStartTimestamp(time: Long, unit: TimeUnit?): SpanBuilder = apply { delegate.setStartTimestamp(time, unit) }
        override fun setStartTimestamp(time: Instant?): SpanBuilder = apply { delegate.setStartTimestamp(time) }
    }
}
