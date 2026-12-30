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
package co.elastic.otel.android.replay.internal

import android.app.Application
import co.elastic.otel.android.api.ElasticOtelAgent
import co.elastic.otel.android.instrumentation.internal.AgentClock
import co.elastic.otel.android.instrumentation.internal.Instrumentation
import co.elastic.otel.android.instrumentation.internal.SessionObserver
import co.elastic.otel.android.instrumentation.replay.BuildConfig
import co.elastic.otel.android.replay.ElasticSessionReplay
import com.google.auto.service.AutoService

/**
 * This class is internal and is hence not for public use. Its APIs are unstable and can change at
 * any time.
 */
@AutoService(Instrumentation::class)
class ReplayInstrumentation : Instrumentation {

    override fun install(
        application: Application,
        agent: ElasticOtelAgent,
    ): Instrumentation.Installation {
        val agentClock = agent as? AgentClock
        val controller = ReplayController(
            application = application,
            openTelemetry = agent.getOpenTelemetry(),
            sessionObserver = agent as? SessionObserver,
            clockMs = { agentClock?.currentTimeMillis() ?: System.currentTimeMillis() },
        )
        ElasticSessionReplay.attachController(controller)

        return Instrumentation.Installation {
            ElasticSessionReplay.detachController(controller)
            controller.close()
        }
    }

    override fun getId(): String = BuildConfig.INSTRUMENTATION_ID

    override fun getVersion(): String = BuildConfig.INSTRUMENTATION_VERSION
}
