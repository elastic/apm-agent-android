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
package co.elastic.otel.android.internal.features.sessionmanager

import androidx.annotation.GuardedBy
import co.elastic.otel.android.features.session.Session
import co.elastic.otel.android.features.session.SessionIdGenerator
import co.elastic.otel.android.features.session.SessionProvider
import co.elastic.otel.android.internal.services.ServiceManager
import co.elastic.otel.android.internal.session.DefaultSession
import co.elastic.otel.android.internal.time.SystemTimeProvider
import co.elastic.otel.android.internal.utilities.cache.CacheHandler
import co.elastic.otel.android.internal.utilities.cache.PreferencesLongCacheHandler
import co.elastic.otel.android.internal.utilities.cache.PreferencesStringCacheHandler
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.logs.Logger
import io.opentelemetry.semconv.incubating.SessionIncubatingAttributes
import io.opentelemetry.semconv.incubating.SessionIncubatingEvents
import java.util.LinkedList
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * This class is internal and is hence not for public use. Its APIs are unstable and can change at
 * any time.
 */
internal class SessionManager private constructor(
    private val cachedSessionId: CacheHandler<String>,
    private val cachedPreviousSessionId: CacheHandler<String>,
    private val cachedSessionIdExpireTime: CacheHandler<Long>,
    private val cachedSessionIdIdleTime: CacheHandler<Long>,
    private val idGenerator: SessionIdGenerator,
    private val systemTimeProvider: SystemTimeProvider
) : SessionProvider {
    @GuardedBy("sessionLock")
    private var session: InnerSession? = null
    @GuardedBy("sessionLock")
    private var sessionRevision: Long = 0L
    @GuardedBy("sessionLock")
    private val pendingNotifications = LinkedList<SessionNotification>()
    @GuardedBy("sessionLock")
    private var drainingNotifications = false
    private val sessionLock = Any()
    private lateinit var logger: Logger
    private val inlineListeners = CopyOnWriteArrayList<Listener>()
    private val listeners = CopyOnWriteArrayList<Listener>()

    companion object {
        private val IDLE_TIME_LIMIT = TimeUnit.MINUTES.toMillis(30)
        private val MAX_SESSION_TIME = TimeUnit.HOURS.toMillis(4)

        internal fun create(
            serviceManager: ServiceManager,
            idGenerator: SessionIdGenerator,
            systemTimeProvider: SystemTimeProvider
        ): SessionManager {
            return SessionManager(
                PreferencesStringCacheHandler(
                    "session_id",
                    serviceManager.getPreferencesService()
                ),
                PreferencesStringCacheHandler(
                    "session_previous_id",
                    serviceManager.getPreferencesService()
                ),
                PreferencesLongCacheHandler(
                    "session_id_expire_time",
                    serviceManager.getPreferencesService()
                ),
                PreferencesLongCacheHandler(
                    "session_id_idle_time",
                    serviceManager.getPreferencesService()
                ),
                idGenerator,
                systemTimeProvider
            )
        }
    }

    internal fun initialize(openTelemetry: OpenTelemetry) {
        logger = openTelemetry.logsBridge.get("co.elastic.otel.android.session")
        cachedSessionId.retrieve()?.let { sessionId ->
            synchronized(sessionLock) {
                session = InnerSession(
                    sessionId,
                    cachedSessionIdExpireTime.retrieve() ?: 0,
                    cachedSessionIdIdleTime.retrieve() ?: 0,
                    cachedPreviousSessionId.retrieve()
                )
                sessionRevision++
            }
        }
    }

    override fun getSession(): Session? {
        return resolveSessionWithRevision().first
    }

    internal fun getSessionWithRevision(): Pair<String?, Long> {
        val (resolved, revision) = resolveSessionWithRevision()
        return resolved?.getId() to revision
    }

    private fun resolveSessionWithRevision(): Pair<DefaultSession?, Long> {
        var created = false
        val revision: Long
        val rotated: Boolean
        val result = synchronized(sessionLock) {
            var currentSession = session
            if (currentSession == null || !isValid(currentSession)) {
                currentSession = generateSession()
                rotated = setSessionLocked(currentSession)
                created = rotated && currentSession != null
            } else {
                rotated = false
            }
            revision = sessionRevision
            currentSession?.let {
                it.idleTime = getNextIdleTime()
                cachedSessionIdIdleTime.store(it.idleTime)
                DefaultSession(it.id, it.previousId)
            }
        }
        if (created && result != null) {
            val event = logger.logRecordBuilder()
                .setEventName(SessionIncubatingEvents.SESSION_START)
                .setAttribute(SessionIncubatingAttributes.SESSION_ID, result.getId())
            result.previousId?.let {
                event.setAttribute(SessionIncubatingAttributes.SESSION_PREVIOUS_ID, it)
            }
            event.emit()
        }
        if (rotated) {
            drainSessionChangeNotifications()
        }
        return result to revision
    }

    internal fun peekSessionId(): String? = synchronized(sessionLock) {
        session?.id
    }

    internal fun clearSession() {
        val rotated = synchronized(sessionLock) {
            setSessionLocked(null)
        }
        if (rotated) {
            drainSessionChangeNotifications()
        }
    }

    /**
     * Registers a lightweight internal listener invoked under [sessionLock] atomically with
     * session publication (e.g. sampling policy updates). Must not call back into external
     * locks that may call [getSession].
     */
    internal fun addInlineListener(listener: Listener) {
        inlineListeners.addIfAbsent(listener)
    }

    internal fun addListener(listener: Listener) {
        listeners.addIfAbsent(listener)
    }

    internal fun removeListener(listener: Listener) {
        inlineListeners.remove(listener)
        listeners.remove(listener)
    }

    private fun setSessionLocked(value: InnerSession?): Boolean {
        if (session?.id == value?.id) {
            return false
        }
        session = value
        sessionRevision++
        val revision = sessionRevision
        if (value != null) {
            cachedSessionId.store(value.id)
            value.previousId?.let(cachedPreviousSessionId::store) ?: cachedPreviousSessionId.clear()
            cachedSessionIdExpireTime.store(value.expireTime)
            cachedSessionIdIdleTime.store(value.idleTime)
        } else {
            cachedSessionId.clear()
            cachedPreviousSessionId.clear()
            cachedSessionIdExpireTime.clear()
            cachedSessionIdIdleTime.clear()
        }
        inlineListeners.forEach {
            it.onSessionChanged(value?.id, revision)
        }
        pendingNotifications.addLast(SessionNotification(value?.id, revision))
        return true
    }

    private fun drainSessionChangeNotifications() {
        var nextNotification: SessionNotification
        synchronized(sessionLock) {
            if (drainingNotifications || pendingNotifications.isEmpty()) {
                return
            }
            drainingNotifications = true
            nextNotification = pendingNotifications.removeFirst()
        }
        var stillDraining = true
        try {
            while (true) {
                listeners.forEach {
                    it.onSessionChanged(nextNotification.sessionId, nextNotification.revision)
                }
                synchronized(sessionLock) {
                    if (pendingNotifications.isEmpty()) {
                        drainingNotifications = false
                        stillDraining = false
                        return
                    }
                    nextNotification = pendingNotifications.removeFirst()
                }
            }
        } finally {
            if (stillDraining) {
                synchronized(sessionLock) {
                    drainingNotifications = false
                }
            }
        }
    }

    private fun generateSession(): InnerSession? {
        val generatedId = idGenerator.generate()
        if (generatedId != null) {
            return InnerSession(generatedId, getSessionIdExpireTime(), getNextIdleTime(), session?.id)
        }
        return null
    }

    private fun isValid(session: InnerSession): Boolean {
        val currentTime = systemTimeProvider.getCurrentTimeMillis()
        return currentTime < session.idleTime && currentTime < session.expireTime
    }

    private fun getSessionIdExpireTime(): Long {
        return systemTimeProvider.getCurrentTimeMillis() + MAX_SESSION_TIME
    }

    private fun getNextIdleTime(): Long {
        return systemTimeProvider.getCurrentTimeMillis() + IDLE_TIME_LIMIT
    }

    interface Listener {
        fun onSessionChanged()

        fun onSessionChanged(sessionId: String?) {
            onSessionChanged()
        }

        fun onSessionChanged(sessionId: String?, revision: Long) {
            onSessionChanged(sessionId)
        }
    }

    private data class SessionNotification(val sessionId: String?, val revision: Long)

    private data class InnerSession(
        val id: String,
        val expireTime: Long,
        var idleTime: Long,
        val previousId: String?
    )
}
