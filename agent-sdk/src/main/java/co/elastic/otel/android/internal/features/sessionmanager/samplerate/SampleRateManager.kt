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
package co.elastic.otel.android.internal.features.sessionmanager.samplerate

import co.elastic.otel.android.internal.features.centralconfig.CentralConfiguration
import co.elastic.otel.android.internal.features.exportergate.ExporterGateManager
import co.elastic.otel.android.internal.features.sessionmanager.SessionManager
import co.elastic.otel.android.internal.provider.Provider
import co.elastic.otel.android.internal.services.ServiceManager
import co.elastic.otel.android.internal.services.backgroundwork.BackgroundWorkService
import co.elastic.otel.android.internal.utilities.NumberTools
import co.elastic.otel.android.internal.utilities.cache.CacheHandler
import co.elastic.otel.android.internal.utilities.cache.PreferencesIntegerCacheHandler
import java.util.concurrent.atomic.AtomicBoolean

/**
 * This class is internal and is hence not for public use. Its APIs are unstable and can change at
 * any time.
 */
internal class SampleRateManager private constructor(
    private val sampleRateProvider: Provider<Double>,
    private val enabledExportingCache: CacheHandler<Int>,
    private val backgroundWorkService: BackgroundWorkService,
    private val numberTools: NumberTools,
    private val gateManager: ExporterGateManager,
    private val currentSessionIdProvider: () -> String? = { null }
) : SessionManager.Listener {
    private val allowSignalExporting = AtomicBoolean(false)
    private val sessionDecisionsLock = Any()
    private var rotationObserved = false
    private val sessionDecisions = object : LinkedHashMap<String, Boolean>(
        MAX_TRACKED_SESSION_DECISIONS,
        0.75f,
        true
    ) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean {
            return size > MAX_TRACKED_SESSION_DECISIONS
        }
    }

    fun initialize() {
        backgroundWorkService.submit {
            setUpInitialPolicy()
            gateManager.openLatches(SampleRateManager::class.java)
        }
    }

    private fun setUpInitialPolicy() {
        // Peek current session outside sessionDecisionsLock to preserve lock order
        // (SessionManager invokes inline listeners while holding sessionLock).
        val initialSessionId = currentSessionIdProvider()
        synchronized(sessionDecisionsLock) {
            // An inline rotation already evaluated and persisted the current session's policy.
            if (rotationObserved) {
                return
            }
            if (!initialSessionId.isNullOrBlank() && sessionDecisions.containsKey(initialSessionId)) {
                return
            }
            val enabledFlag = enabledExportingCache.retrieve()
            if (enabledFlag == FLAG_UNSET) {
                evaluateSampleRateLocked(initialSessionId)
            } else {
                val enabled = enabledFlag == FLAG_ENABLED
                allowSignalExporting.set(enabled)
                recordSessionDecisionLocked(initialSessionId, enabled)
            }
        }
    }

    override fun onSessionChanged() {
        synchronized(sessionDecisionsLock) {
            rotationObserved = true
            evaluateSampleRateLocked(null)
        }
    }

    override fun onSessionChanged(sessionId: String?) {
        synchronized(sessionDecisionsLock) {
            rotationObserved = true
            evaluateSampleRateLocked(sessionId)
        }
    }

    fun allowSignalExporting(): Boolean {
        return allowSignalExporting.get()
    }

    fun allowSignalExporting(sessionId: String?): Boolean {
        if (!sessionId.isNullOrBlank()) {
            synchronized(sessionDecisionsLock) {
                sessionDecisions[sessionId]?.let { return it }
            }
        }
        return allowSignalExporting.get()
    }

    private fun evaluateSampleRateLocked(sessionId: String?) {
        val enable = shouldEnableSignalExporting()
        enabledExportingCache.store(if (enable) FLAG_ENABLED else FLAG_DISABLED)
        allowSignalExporting.set(enable)
        recordSessionDecisionLocked(sessionId, enable)
    }

    private fun recordSessionDecisionLocked(sessionId: String?, enabled: Boolean) {
        if (sessionId.isNullOrBlank()) {
            return
        }
        sessionDecisions[sessionId] = enabled
    }

    private fun shouldEnableSignalExporting(): Boolean {
        val sampleRate = sampleRateProvider.get()
        if (sampleRate == 0.0) {
            return false
        } else if (sampleRate == 1.0) {
            return true
        }
        return numberTools.random() <= sampleRate
    }

    companion object {
        private const val KEY_ENABLE_SIGNAL_EXPORTING = "sample_rate_export_enabled"
        private const val FLAG_UNSET = -1
        private const val FLAG_ENABLED = 1
        private const val FLAG_DISABLED = 0
        private const val MAX_TRACKED_SESSION_DECISIONS = 64

        internal fun create(
            serviceManager: ServiceManager,
            gateManager: ExporterGateManager,
            centralConfiguration: CentralConfiguration?,
            configuredSampleRate: Double,
            currentSessionIdProvider: () -> String? = { null }
        ): SampleRateManager {
            val latchName = "Sample rate manager"
            gateManager.createSpanGateLatch(SampleRateManager::class.java, latchName)
            gateManager.createLogRecordLatch(SampleRateManager::class.java, latchName)
            gateManager.createMetricGateLatch(SampleRateManager::class.java, latchName)
            return SampleRateManager(
                {
                    if (centralConfiguration != null && centralConfiguration.getSessionSampleRate().isPresent) {
                        centralConfiguration.getSessionSampleRate().get()
                    } else {
                        configuredSampleRate
                    }
                },
                PreferencesIntegerCacheHandler(
                    KEY_ENABLE_SIGNAL_EXPORTING,
                    serviceManager.getPreferencesService(),
                    FLAG_UNSET
                ),
                serviceManager.getBackgroundWorkService(),
                NumberTools(),
                gateManager,
                currentSessionIdProvider
            )
        }
    }
}