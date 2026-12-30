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
import co.elastic.otel.android.instrumentation.internal.AgentClock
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
import io.opentelemetry.api.common.AttributeKey
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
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

    @Test
    fun `explicit capture session id is preserved across session rotation`() {
        val idleLimitMs = TimeUnit.MINUTES.toMillis(30)
        val nowMs = AtomicLong(idleLimitMs)
        val timeProvider = spyk(SystemTimeProvider())
        every { timeProvider.getCurrentTimeMillis() }.answers { nowMs.get() }

        val idGenerator = mockk<SessionIdGenerator>()
        every { idGenerator.generate() }.returnsMany("session-A", "session-B")

        val created = initialize(
            sessionIdGenerator = idGenerator,
            systemTimeProvider = timeProvider,
        )
        agent = created

        await.atMost(Duration.ofSeconds(2)).until {
            created.getExporterGateManager().allGatesAreOpen()
        }

        assertThat(created.getCurrentSessionId()).isEqualTo("session-A")
        // Rotate to session-B before emitting a flushed replay event belonging to session-A.
        nowMs.addAndGet(idleLimitMs + 1_000L)
        assertThat(created.getCurrentSessionId()).isEqualTo("session-B")

        val sessionIdKey = AttributeKey.stringKey("session.id")
        val logger = created.getOpenTelemetry().logsBridge.get("test.replay")
        logger.logRecordBuilder()
            .setEventName("elastic.replay.event")
            .setAttribute(sessionIdKey, "session-A")
            .setBody("{\"type\":5}")
            .emit()
        logger.logRecordBuilder()
            .setBody("log without explicit session id")
            .emit()

        await.atMost(Duration.ofSeconds(2)).until {
            inMemoryExporters.getApplicationLogs().size == 2
        }

        val previousSessionIdKey = AttributeKey.stringKey("session.previous_id")
        val records = inMemoryExporters.getApplicationLogs()
        val replayRecord = records.first { it.eventName == "elastic.replay.event" }
        val defaultRecord = records.first { it.eventName != "elastic.replay.event" }
        assertThat(replayRecord.attributes.get(sessionIdKey)).isEqualTo("session-A")
        assertThat(replayRecord.attributes.get(previousSessionIdKey)).isNull()
        assertThat(defaultRecord.attributes.get(sessionIdKey)).isEqualTo("session-B")
        assertThat(defaultRecord.attributes.get(previousSessionIdKey)).isEqualTo("session-A")
    }

    @Test
    fun `session rotation callback does not deadlock with concurrent getCurrentSessionId`() {
        val idleLimitMs = TimeUnit.MINUTES.toMillis(30)
        val nowMs = AtomicLong(idleLimitMs)
        val timeProvider = spyk(SystemTimeProvider())
        every { timeProvider.getCurrentTimeMillis() }.answers { nowMs.get() }

        val idGenerator = mockk<SessionIdGenerator>()
        var seq = 0
        every { idGenerator.generate() }.answers { "session-${++seq}" }

        val created = initialize(
            sessionIdGenerator = idGenerator,
            systemTimeProvider = timeProvider,
        )
        agent = created

        val listenerLock = Any()
        val observed = CopyOnWriteArrayList<String?>()
        val subscription = created.addSessionRotationListener { rotated ->
            synchronized(listenerLock) {
                observed.add(rotated)
            }
        }

        val executor = Executors.newFixedThreadPool(2)
        val done = CountDownLatch(2)
        executor.submit {
            try {
                repeat(50) {
                    nowMs.addAndGet(idleLimitMs + 1_000L)
                    created.getCurrentSessionId()
                }
            } finally {
                done.countDown()
            }
        }
        executor.submit {
            try {
                repeat(50) {
                    val id = created.getCurrentSessionId()
                    synchronized(listenerLock) {
                        assertThat(id).isNotNull()
                    }
                }
            } finally {
                done.countDown()
            }
        }
        try {
            assertThat(done.await(5, TimeUnit.SECONDS)).isTrue()
            assertThat(observed).isNotEmpty()
        } finally {
            subscription.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun `inline session listeners run atomically before concurrent getSession observes new session id`() {
        val idleLimitMs = TimeUnit.MINUTES.toMillis(30)
        val nowMs = AtomicLong(idleLimitMs)
        val timeProvider = spyk(SystemTimeProvider())
        every { timeProvider.getCurrentTimeMillis() }.answers { nowMs.get() }

        val idGenerator = mockk<SessionIdGenerator>()
        every { idGenerator.generate() }.returnsMany("session-inline-1", "session-inline-2")

        val created = initialize(
            sessionIdGenerator = idGenerator,
            systemTimeProvider = timeProvider,
        )
        agent = created

        val events = CopyOnWriteArrayList<String>()
        val inlineListener = object : co.elastic.otel.android.internal.features.sessionmanager.SessionManager.Listener {
            override fun onSessionChanged() = Unit
            override fun onSessionChanged(sessionId: String?) {
                events.add("inline:$sessionId")
            }
        }
        val asyncListener = object : co.elastic.otel.android.internal.features.sessionmanager.SessionManager.Listener {
            override fun onSessionChanged() = Unit
            override fun onSessionChanged(sessionId: String?) {
                events.add("async:$sessionId")
            }
        }
        created.features.sessionManager.addInlineListener(inlineListener)
        created.features.sessionManager.addListener(asyncListener)

        assertThat(created.getCurrentSessionId()).isEqualTo("session-inline-1")
        nowMs.addAndGet(idleLimitMs + 1_000L)
        assertThat(created.getCurrentSessionId()).isEqualTo("session-inline-2")

        assertThat(events).containsExactly(
            "inline:session-inline-1",
            "async:session-inline-1",
            "inline:session-inline-2",
            "async:session-inline-2",
        )
    }

    @Test
    fun `session rotation listener runs without holding notification lock during concurrent rotation`() {
        val idleLimitMs = TimeUnit.MINUTES.toMillis(30)
        val nowMs = AtomicLong(idleLimitMs)
        val timeProvider = spyk(SystemTimeProvider())
        every { timeProvider.getCurrentTimeMillis() }.answers { nowMs.get() }

        val idGenerator = mockk<SessionIdGenerator>()
        every { idGenerator.generate() }.returnsMany("session-1", "session-2")

        val created = initialize(
            sessionIdGenerator = idGenerator,
            systemTimeProvider = timeProvider,
        )
        agent = created

        val externalLock = Any()
        val listenerEntered = CountDownLatch(1)
        val bothDelivered = CountDownLatch(2)
        val delivered = CopyOnWriteArrayList<String?>()

        val subscription = created.addSessionRotationListener { rotated ->
            if (rotated == "session-1") {
                listenerEntered.countDown()
            }
            synchronized(externalLock) {
                delivered.add(rotated)
            }
            bothDelivered.countDown()
        }

        val executor = Executors.newSingleThreadExecutor()
        try {
            synchronized(externalLock) {
                // Thread 1 triggers rotation to session-1 and blocks on externalLock inside the callback.
                val firstLookup = executor.submit<String?> { created.getCurrentSessionId() }
                assertThat(listenerEntered.await(2, TimeUnit.SECONDS)).isTrue()

                // While holding externalLock, trigger a second rotation on this thread.
                // Must NOT deadlock waiting on any notification lock held by Thread 1.
                nowMs.addAndGet(idleLimitMs + 1_000L)
                assertThat(created.getCurrentSessionId()).isEqualTo("session-2")
                assertThat(firstLookup.isDone).isFalse()
            }

            assertThat(bothDelivered.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(delivered).containsExactly("session-1", "session-2")
        } finally {
            subscription.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun `replay export eligibility follows capture session across sampling rotation`() {
        val idleLimitMs = TimeUnit.MINUTES.toMillis(30)
        val nowMs = AtomicLong(idleLimitMs)
        val timeProvider = spyk(SystemTimeProvider())
        every { timeProvider.getCurrentTimeMillis() }.answers { nowMs.get() }

        val idGenerator = mockk<SessionIdGenerator>()
        every { idGenerator.generate() }.returnsMany(
            "session-sampled-A",
            "session-unsampled-B",
            "session-sampled-C",
        )

        var currentSampleRate = 1.0
        val centralConfig = mockk<co.elastic.otel.android.internal.features.centralconfig.CentralConfiguration>()
        every { centralConfig.getSessionSampleRate() }.answers { java.util.Optional.of(currentSampleRate) }

        val app = RuntimeEnvironment.getApplication()
        val serviceManager = ServiceManager.create(app)
        val features = ManagedElasticOtelAgent.ManagedFeatures.Builder(app)
            .setSntpClient(DummySntpClient())
            .setDiskBufferingConfiguration(DiskBufferingConfiguration.disabled())
            .setSessionIdGenerator(idGenerator)
            .build(serviceManager, timeProvider)

        val sampleRateManager =
            co.elastic.otel.android.internal.features.sessionmanager.samplerate.SampleRateManager.create(
                serviceManager,
                features.exporterGateManager,
                centralConfig,
                1.0,
                features.sessionManager::peekSessionId,
            )
        features.sessionManager.addInlineListener(sampleRateManager)
        features.conditionalDropManager.dropWhen { signalType ->
            signalType != co.elastic.otel.android.internal.opentelemetry.SignalType.LOG &&
                !sampleRateManager.allowSignalExporting()
        }
        val sessionIdKey = AttributeKey.stringKey("session.id")
        features.conditionalDropManager.dropLogRecordWhen { record ->
            !sampleRateManager.allowSignalExporting(record.attributes.get(sessionIdKey))
        }

        val created = ManagedElasticOtelAgent.Builder()
            .setProcessorFactory(SimpleProcessorFactory())
            .setExporterProvider(inMemoryExporters)
            .build(serviceManager, features)
        agent = created
        sampleRateManager.initialize()

        await.atMost(Duration.ofSeconds(2)).until {
            created.getExporterGateManager().allGatesAreOpen()
        }

        // Session A is sampled (1.0).
        assertThat(created.getCurrentSessionId()).isEqualTo("session-sampled-A")
        assertThat(sampleRateManager.allowSignalExporting()).isTrue()

        // Rotate to unsampled Session B (0.0); inline listener flips current sampling policy to false.
        currentSampleRate = 0.0
        nowMs.addAndGet(idleLimitMs + 1_000L)
        assertThat(created.getCurrentSessionId()).isEqualTo("session-unsampled-B")
        assertThat(sampleRateManager.allowSignalExporting()).isFalse()

        val logger = created.getOpenTelemetry().logsBridge.get("test.replay")
        // Final flushed replay segment from Session A must still export despite Session B being unsampled.
        logger.logRecordBuilder()
            .setEventName("elastic.replay.event")
            .setAttribute(sessionIdKey, "session-sampled-A")
            .setBody("{\"type\":5,\"from\":\"A\"}")
            .emit()
        // Record from unsampled Session B must be dropped.
        logger.logRecordBuilder()
            .setEventName("elastic.replay.event")
            .setAttribute(sessionIdKey, "session-unsampled-B")
            .setBody("{\"type\":5,\"from\":\"B\"}")
            .emit()

        // Rotate to sampled Session C (1.0); a late record from unsampled Session B must still be dropped.
        currentSampleRate = 1.0
        nowMs.addAndGet(idleLimitMs + 1_000L)
        assertThat(created.getCurrentSessionId()).isEqualTo("session-sampled-C")
        assertThat(sampleRateManager.allowSignalExporting()).isTrue()

        logger.logRecordBuilder()
            .setEventName("elastic.replay.event")
            .setAttribute(sessionIdKey, "session-unsampled-B")
            .setBody("{\"type\":5,\"from\":\"B-late\"}")
            .emit()
        logger.logRecordBuilder()
            .setEventName("elastic.replay.event")
            .setAttribute(sessionIdKey, "session-sampled-C")
            .setBody("{\"type\":5,\"from\":\"C\"}")
            .emit()

        val finishedLogs = inMemoryExporters.getFinishedLogRecords()
        val exportedReplaySessionIds = finishedLogs
            .filter { it.eventName == "elastic.replay.event" }
            .map { it.attributes.get(sessionIdKey) }
        assertThat(exportedReplaySessionIds).containsExactly("session-sampled-A", "session-sampled-C")

        val exportedSessionStartIds = finishedLogs
            .filter { it.eventName == "session.start" }
            .map { it.attributes.get(sessionIdKey) }
        assertThat(exportedSessionStartIds).containsExactly("session-sampled-A", "session-sampled-C")
    }

    @Test
    fun `SampleRateManager initialization does not overwrite an intervening inline session rotation`() {
        val app = RuntimeEnvironment.getApplication()
        val serviceManager = ServiceManager.create(app)
        // Simulate a stale cached enabled flag left over from a previous session A.
        val sampleRateCache =
            co.elastic.otel.android.internal.utilities.cache.PreferencesIntegerCacheHandler(
                "sample_rate_export_enabled",
                serviceManager.getPreferencesService(),
                -1,
            )
        sampleRateCache.store(1)

        val idGenerator = mockk<SessionIdGenerator>()
        every { idGenerator.generate() }.returnsMany("session-B")

        val features = ManagedElasticOtelAgent.ManagedFeatures.Builder(app)
            .setSntpClient(DummySntpClient())
            .setDiskBufferingConfiguration(DiskBufferingConfiguration.disabled())
            .setSessionIdGenerator(idGenerator)
            .build(serviceManager, SystemTimeProvider())

        val sampleRateManager =
            co.elastic.otel.android.internal.features.sessionmanager.samplerate.SampleRateManager.create(
                serviceManager,
                features.exporterGateManager,
                null,
                0.0,
                features.sessionManager::peekSessionId,
            )
        features.sessionManager.addInlineListener(sampleRateManager)

        val created = ManagedElasticOtelAgent.Builder()
            .setProcessorFactory(SimpleProcessorFactory())
            .setExporterProvider(inMemoryExporters)
            .build(serviceManager, features)
        agent = created

        // Inline rotation to session B evaluates 0.0 (unsampled) before initialize() runs.
        assertThat(created.getCurrentSessionId()).isEqualTo("session-B")
        assertThat(sampleRateManager.allowSignalExporting("session-B")).isFalse()

        // Restore stale cache value as if setUpInitialPolicy read before the rotation; initialize() must not overwrite B.
        sampleRateCache.store(1)
        sampleRateManager.initialize()

        await.atMost(Duration.ofSeconds(2)).until {
            created.getExporterGateManager().allGatesAreOpen()
        }

        assertThat(sampleRateManager.allowSignalExporting()).isFalse()
        assertThat(sampleRateManager.allowSignalExporting("session-B")).isFalse()
    }

    @Test
    fun `ManagedElasticOtelAgent exposes effective SNTP-adjusted AgentClock`() {
        val created = initialize()
        agent = created
        val agentClock: AgentClock = created

        val expectedMs = created.features.elasticClockManager.getClock().now() / 1_000_000L
        assertThat(kotlin.math.abs(agentClock.currentTimeMillis() - expectedMs)).isLessThan(1_000L)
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
