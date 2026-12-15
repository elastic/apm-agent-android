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
package co.elastic.otel.android.functional;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.TracerProvider;
import java.time.Instant;

final class JavaScreenParentingCalls {
    static void emitWithNulls(OpenTelemetry otel) {
        TracerProvider provider = otel.getTracerProvider();
        provider.get(null);
        provider.get(null, null);
        provider.tracerBuilder(null).setInstrumentationVersion(null).setSchemaUrl(null).build();
        Tracer tracer = provider.get("java-null", null);
        tracer.spanBuilder(null);
        tracer = provider.tracerBuilder("java-null").setInstrumentationVersion(null).setSchemaUrl(null).build();
        tracer.spanBuilder("java-null-span")
            .setAttribute("valid", "kept")
            .setAttribute((String) null, "ignored")
            .setAttribute((String) null, 1L)
            .setAttribute((String) null, 1.0)
            .setAttribute((String) null, true)
            .setAttribute((AttributeKey<String>) null, "ignored")
            .setAttribute("nullable-value", (String) null)
            .setAllAttributes(null)
            .setSpanKind(null)
            .setStartTimestamp(1L, null)
            .setStartTimestamp((Instant) null)
            .addLink(null)
            .addLink(null, null)
            .addLink(SpanContext.getInvalid(), null)
            .setParent(null)
            .startSpan().end();
        tracer.spanBuilder("java-null-root").setNoParent().setParent(null).startSpan().end();
    }
}
