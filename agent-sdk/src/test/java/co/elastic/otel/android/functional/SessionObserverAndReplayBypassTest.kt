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

import co.elastic.otel.android.features.diskbuffering.DiskBufferingConfiguration
import co.elastic.otel.android.features.session.SessionIdGenerator
import co.elastic.otel.android.instrumentation.internal.SessionObserver
import co.elastic.otel.android.internal.api.ManagedElasticOtelAgent
import co.elastic.otel.android.internal.services.ServiceManager
import co.elastic.otel.android.internal.time.SystemTimeProvider
import co.elastic.otel.android.test.exporter.InMemoryExporterProvider
import co.elastic.otel.android.test.processor.SimpleProcessorFactory
import co.elastic.otel.android.testutils.DummySntpClient
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.kotlin.await
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class SessionObserverAndReplayBypassTest {

    private var agent: ManagedElasticOtelAgent? = null
    private val inMemoryExporters = InMemoryExporterProvider()

    @After
    fun tearDown() {
        agent?.close()
        inMemoryExporters.reset()
    }

    @Test
    fun `SessionObserver exposes current session id and notifies on rotation until closed`() {
        val idleLimitMs = TimeUnit.MINUTES.toMillis(30)
        val nowMs = AtomicLong(idleLimitMs)
        val timeProvider = spyk(SystemTimeProvider())
        every { timeProvider.getCurrentTimeMillis() }.answers { nowMs.get() }

        val idGenerator = mockk<SessionIdGenerator>()
        every { idGenerator.generate() }.returnsMany("session-aaa", "session-bbb", "session-ccc")

        val created = initialize(
            sessionIdGenerator = idGenerator,
            systemTimeProvider = timeProvider,
        )
        agent = created
        val observer: SessionObserver = created

        val rotatedIds = CopyOnWriteArrayList<String?>()
        val subscription = observer.addSessionRotationListener { rotatedIds.add(it) }

        assertThat(observer.getCurrentSessionId()).isEqualTo("session-aaa")

        // Advance past idle timeout and trigger session lookup.
        nowMs.addAndGet(idleLimitMs + 1_000L)
        assertThat(observer.getCurrentSessionId()).isEqualTo("session-bbb")
        assertThat(rotatedIds).containsExactly("session-aaa", "session-bbb")

        // After closing subscription, further rotations do not notify listener.
        subscription.close()
        nowMs.addAndGet(idleLimitMs + 1_000L)
        assertThat(observer.getCurrentSessionId()).isEqualTo("session-ccc")
        assertThat(rotatedIds).containsExactly("session-aaa", "session-bbb")
    }

    @Test
    fun `Replay logs bypass disk buffer while standard logs remain buffered on disk`() {
        val diskConfig = DiskBufferingConfiguration.Enabled(
            maxFileAgeForWrite = 60_000L,
            minFileAgeForRead = 60_001L,
        )
        val created = initialize(diskBufferingConfiguration = diskConfig)
        agent = created

        await.atMost(Duration.ofSeconds(2)).until {
            created.getExporterGateManager().allGatesAreOpen()
        }

        val logger = created.getOpenTelemetry().logsBridge.get("test.replay")
        logger.logRecordBuilder()
            .setBody("standard app log")
            .emit()
        logger.logRecordBuilder()
            .setEventName("elastic.replay.event")
            .setBody("{\"type\":4}")
            .emit()

        await.atMost(Duration.ofSeconds(2)).until {
            inMemoryExporters.getFinishedLogRecords().isNotEmpty()
        }

        val exported = inMemoryExporters.getFinishedLogRecords()
        assertThat(exported).hasSize(1)
        assertThat(exported.first().eventName).isEqualTo("elastic.replay.event")
    }

    private fun initialize(
        diskBufferingConfiguration: DiskBufferingConfiguration = DiskBufferingConfiguration.disabled(),
        systemTimeProvider: SystemTimeProvider = SystemTimeProvider(),
        sessionIdGenerator: SessionIdGenerator? = null,
    ): ManagedElasticOtelAgent {
        val app = RuntimeEnvironment.getApplication()
        val serviceManager = ServiceManager.create(app)
        val featuresBuilder = ManagedElasticOtelAgent.ManagedFeatures.Builder(app)
            .setSntpClient(DummySntpClient())
            .setDiskBufferingConfiguration(diskBufferingConfiguration)
        sessionIdGenerator?.let { featuresBuilder.setSessionIdGenerator(it) }
        return ManagedElasticOtelAgent.Builder()
            .setProcessorFactory(SimpleProcessorFactory())
            .setExporterProvider(inMemoryExporters)
            .build(serviceManager, featuresBuilder.build(serviceManager, systemTimeProvider))
    }
}
