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
package co.elastic.otel.android.replay.internal.export

import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.logs.SdkLoggerProvider
import io.opentelemetry.sdk.logs.export.SimpleLogRecordProcessor
import io.opentelemetry.sdk.testing.exporter.InMemoryLogRecordExporter
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class ReplayLogEmitterTest {

    @Test
    fun `emits replay start and single-chunk event without chunk attributes`() {
        val exporter = InMemoryLogRecordExporter.create()
        val loggerProvider = SdkLoggerProvider.builder()
            .addLogRecordProcessor(SimpleLogRecordProcessor.create(exporter))
            .build()
        val otel = OpenTelemetrySdk.builder().setLoggerProvider(loggerProvider).build()

        val emitter = ReplayLogEmitter.create(otel, maxChunkBytes = 1024)
        emitter.emitStart(
            sessionId = "sess-1",
            segmentId = "seg-1",
            format = ReplayLogEmitter.FORMAT_MP4_H264,
            trigger = ReplayLogEmitter.TRIGGER_SAMPLED,
            screenName = "CheckoutActivity",
            timestampMs = 1_700_000_000_000L,
        )
        val ok = emitter.emitEvent(
            sessionId = "sess-1",
            segmentId = "seg-1",
            sequence = 0L,
            eventType = 5L,
            format = ReplayLogEmitter.FORMAT_MP4_H264,
            screenName = "CheckoutActivity",
            body = "{\"type\":5}",
            timestampMs = 1_700_000_000_100L,
        )

        assertThat(ok).isTrue()
        val records = exporter.finishedLogRecordItems
        assertThat(records).hasSize(2)

        val start = records[0]
        assertThat(start.eventName).isEqualTo("elastic.replay.start")
        assertThat(start.attributes.get(ReplayLogEmitter.ATTR_SESSION_ID)).isEqualTo("sess-1")
        assertThat(start.attributes.get(ReplayLogEmitter.ATTR_SEGMENT_ID)).isEqualTo("seg-1")
        assertThat(start.attributes.get(ReplayLogEmitter.ATTR_FORMAT)).isEqualTo("mp4/h264")
        assertThat(start.attributes.get(ReplayLogEmitter.ATTR_TRIGGER)).isEqualTo("sampled")
        assertThat(start.attributes.get(ReplayLogEmitter.ATTR_SCREEN_NAME)).isEqualTo("CheckoutActivity")

        val event = records[1]
        assertThat(event.eventName).isEqualTo("elastic.replay.event")
        assertThat(event.bodyValue?.asString()).isEqualTo("{\"type\":5}")
        assertThat(event.attributes.get(ReplayLogEmitter.ATTR_SEQUENCE)).isEqualTo(0L)
        assertThat(event.attributes.get(ReplayLogEmitter.ATTR_EVENT_TYPE)).isEqualTo(5L)
        assertThat(event.attributes.get(ReplayLogEmitter.ATTR_CHUNK_INDEX)).isNull()
        assertThat(event.attributes.get(ReplayLogEmitter.ATTR_CHUNK_COUNT)).isNull()
    }

    @Test
    fun `emits chunked events with chunk index and count and drops oversized payloads`() {
        val exporter = InMemoryLogRecordExporter.create()
        val loggerProvider = SdkLoggerProvider.builder()
            .addLogRecordProcessor(SimpleLogRecordProcessor.create(exporter))
            .build()
        val otel = OpenTelemetrySdk.builder().setLoggerProvider(loggerProvider).build()

        val emitter = ReplayLogEmitter.create(otel, maxChunkBytes = 16)
        val payload = "0123456789abcdef".repeat(3)
        val ok = emitter.emitEvent(
            sessionId = "sess-2",
            segmentId = "seg-2",
            sequence = 7L,
            eventType = 5L,
            format = ReplayLogEmitter.FORMAT_MP4_H264,
            screenName = "CartFragment",
            body = payload,
            timestampMs = 1_700_000_000_200L,
        )

        assertThat(ok).isTrue()
        val records = exporter.finishedLogRecordItems
        assertThat(records).hasSize(3)
        records.forEachIndexed { idx, record ->
            assertThat(record.attributes.get(ReplayLogEmitter.ATTR_SEQUENCE)).isEqualTo(7L)
            assertThat(record.attributes.get(ReplayLogEmitter.ATTR_CHUNK_INDEX)).isEqualTo(idx.toLong())
            assertThat(record.attributes.get(ReplayLogEmitter.ATTR_CHUNK_COUNT)).isEqualTo(3L)
        }
        val reassembled = records.joinToString("") { it.bodyValue?.asString().orEmpty() }
        assertThat(reassembled).isEqualTo(payload)

        // Oversized event (> 256 chunks) is dropped without emitting.
        exporter.reset()
        val dropped = emitter.emitEvent(
            sessionId = "sess-2",
            segmentId = "seg-2",
            sequence = 8L,
            eventType = 5L,
            format = ReplayLogEmitter.FORMAT_MP4_H264,
            screenName = "CartFragment",
            body = "x".repeat(16 * (Utf8Chunker.MAX_CHUNKS + 2)),
            timestampMs = 1_700_000_000_300L,
        )
        assertThat(dropped).isFalse()
        assertThat(exporter.finishedLogRecordItems).isEmpty()
    }
}
