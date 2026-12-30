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

import co.elastic.otel.android.common.internal.logging.Elog
import co.elastic.otel.android.instrumentation.replay.BuildConfig
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.logs.Logger
import java.util.concurrent.TimeUnit

/**
 * This class is internal and is hence not for public use. Its APIs are unstable and can change at
 * any time.
 */
internal class ReplayLogEmitter(
    private val logger: Logger,
    private val maxChunkBytes: Int,
) {
    private val internalLogger = Elog.getLogger()

    fun emitStart(
        sessionId: String?,
        segmentId: String,
        format: String,
        trigger: String,
        screenName: String?,
        timestampMs: Long,
    ) {
        val attrsBuilder = Attributes.builder()
            .put(ATTR_SEGMENT_ID, segmentId)
            .put(ATTR_TRIGGER, trigger)
            .put(ATTR_FORMAT, format)
        if (!sessionId.isNullOrBlank()) {
            attrsBuilder.put(ATTR_SESSION_ID, sessionId)
        }
        if (!screenName.isNullOrBlank()) {
            attrsBuilder.put(ATTR_SCREEN_NAME, screenName)
        }
        logger.logRecordBuilder()
            .setEventName(EVENT_REPLAY_START)
            .setTimestamp(timestampMs, TimeUnit.MILLISECONDS)
            .setAllAttributes(attrsBuilder.build())
            .emit()
    }

    /**
     * Emits a single replay event, splitting [body] into UTF-8-safe chunks when it exceeds
     * [maxChunkBytes]. Follows EDOT Browser's `elastic.replay.event` wire contract.
     */
    fun emitEvent(
        sessionId: String?,
        segmentId: String,
        sequence: Long,
        eventType: Long,
        format: String,
        screenName: String?,
        body: String,
        timestampMs: Long,
        packed: Boolean = false,
    ): Boolean {
        val chunks = Utf8Chunker.chunk(body, maxChunkBytes)
        if (chunks == null) {
            internalLogger.warn(
                "Dropping replay event seq={} exceeding {} chunks",
                sequence,
                Utf8Chunker.MAX_CHUNKS,
            )
            return false
        }

        val chunkCount = chunks.size
        for (chunkIndex in 0 until chunkCount) {
            val attrsBuilder = Attributes.builder()
                .put(ATTR_SEGMENT_ID, segmentId)
                .put(ATTR_SEQUENCE, sequence)
                .put(ATTR_EVENT_TYPE, eventType)
                .put(ATTR_FORMAT, format)
            if (!sessionId.isNullOrBlank()) {
                attrsBuilder.put(ATTR_SESSION_ID, sessionId)
            }
            if (!screenName.isNullOrBlank()) {
                attrsBuilder.put(ATTR_SCREEN_NAME, screenName)
            }
            if (chunkCount > 1) {
                attrsBuilder.put(ATTR_CHUNK_INDEX, chunkIndex.toLong())
                attrsBuilder.put(ATTR_CHUNK_COUNT, chunkCount.toLong())
            }
            if (packed) {
                attrsBuilder.put(ATTR_PACKED, true)
            }

            logger.logRecordBuilder()
                .setEventName(EVENT_REPLAY_EVENT)
                .setTimestamp(timestampMs, TimeUnit.MILLISECONDS)
                .setBody(chunks[chunkIndex])
                .setAllAttributes(attrsBuilder.build())
                .emit()
        }
        return true
    }

    companion object {
        const val EVENT_REPLAY_START = "elastic.replay.start"
        const val EVENT_REPLAY_EVENT = "elastic.replay.event"

        const val FORMAT_MP4_H264 = "mp4/h264"

        const val TRIGGER_SAMPLED = "sampled"
        const val TRIGGER_ERROR = "error"

        val ATTR_SESSION_ID: AttributeKey<String> = AttributeKey.stringKey("session.id")
        val ATTR_SEGMENT_ID: AttributeKey<String> = AttributeKey.stringKey("elastic.replay.segment.id")
        val ATTR_SEQUENCE: AttributeKey<Long> = AttributeKey.longKey("elastic.replay.sequence")
        val ATTR_EVENT_TYPE: AttributeKey<Long> = AttributeKey.longKey("elastic.replay.event.type")
        val ATTR_FORMAT: AttributeKey<String> = AttributeKey.stringKey("elastic.replay.format")
        val ATTR_TRIGGER: AttributeKey<String> = AttributeKey.stringKey("elastic.replay.trigger")
        val ATTR_CHUNK_INDEX: AttributeKey<Long> = AttributeKey.longKey("elastic.replay.chunk.index")
        val ATTR_CHUNK_COUNT: AttributeKey<Long> = AttributeKey.longKey("elastic.replay.chunk.count")
        val ATTR_PACKED: AttributeKey<Boolean> = AttributeKey.booleanKey("elastic.replay.packed")
        val ATTR_SCREEN_NAME: AttributeKey<String> = AttributeKey.stringKey("screen.name")

        fun create(openTelemetry: OpenTelemetry, maxChunkBytes: Int): ReplayLogEmitter {
            val logger = openTelemetry.logsBridge
                .loggerBuilder(BuildConfig.INSTRUMENTATION_ID)
                .setInstrumentationVersion(BuildConfig.INSTRUMENTATION_VERSION)
                .build()
            return ReplayLogEmitter(logger, maxChunkBytes)
        }
    }
}
