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
package co.elastic.otel.android.internal.features.conditionaldrop

import co.elastic.otel.android.internal.opentelemetry.SignalType
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.logs.data.LogRecordData
import io.opentelemetry.sdk.logs.export.LogRecordExporter

/**
 * This class is internal and is hence not for public use. Its APIs are unstable and can change at
 * any time.
 */
internal class ConditionalDropLogRecordExporter(
    private val delegate: LogRecordExporter,
    private val drop: ((SignalType) -> Boolean)?,
    private val dropRecord: ((LogRecordData) -> Boolean)? = null
) : LogRecordExporter {

    override fun export(logs: MutableCollection<LogRecordData>): CompletableResultCode {
        if (drop?.invoke(SignalType.LOG) == true) {
            return CompletableResultCode.ofSuccess()
        }
        val recordDrop = dropRecord ?: return delegate.export(logs)
        val retained = ArrayList<LogRecordData>(logs.size)
        for (record in logs) {
            if (!recordDrop(record)) {
                retained.add(record)
            }
        }
        if (retained.isEmpty()) {
            return CompletableResultCode.ofSuccess()
        }
        return delegate.export(retained)
    }

    override fun flush(): CompletableResultCode {
        return delegate.flush()
    }

    override fun shutdown(): CompletableResultCode {
        return delegate.shutdown()
    }
}