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

import co.elastic.otel.android.features.screen.ScreenLoad
import co.elastic.otel.android.features.screen.ScreenRecorder
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.trace.Span
import io.opentelemetry.context.Context
import io.opentelemetry.sdk.common.Clock
import io.opentelemetry.semconv.incubating.AppIncubatingAttributes.APP_SCREEN_NAME
import java.io.Closeable
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * This class is internal and is hence not for public use. Its APIs are unstable and can change at
 * any time.
 */
internal object CurrentScreen {
    private val lock = Any()
    private data class State(val name: String?, val load: Load?, val owner: DefaultScreenRecorder?)
    private class PendingLoad(val startedAtNano: Long, val startedAt: Long) {
        var supersededAt: Long? = null
        var nameChanged = false
    }
    private var pending: PendingLoad? = null
    @Volatile private var state = State(null, null, null)
    val name: String? get() = state.name

    fun set(name: String, owner: DefaultScreenRecorder) {
        synchronized(lock) {
            if (owner.closed.get()) return
            pending?.nameChanged = true
            state = state.copy(name = name, owner = owner)
        }
    }

    fun start(name: String, owner: DefaultScreenRecorder, clock: Clock): ScreenLoad? {
        // While startSpan runs, a newer start supersedes this load at its own start time.
        // A name change alone wins the name but still lets this load become the parent.
        val start = synchronized(lock) {
            if (owner.closed.get()) return null
            val next = PendingLoad(clock.nanoTime(), clock.now())
            pending?.supersededAt = next.startedAtNano
            pending = next
            next
        }
        val span = owner.startSpan(name, start.startedAt)
        val load = Load(owner, span, clock, start.startedAt, start.startedAtNano)
        // Publish the name and parent together. Span callbacks and export stay outside the lock.
        val toFinish = synchronized(lock) {
            if (pending === start) pending = null
            if (start.supersededAt != null || owner.closed.get()) {
                load
            } else {
                val previous = state.load
                state = if (start.nameChanged) state.copy(load = load) else State(name, load, owner)
                previous
            }
        }
        toFinish?.finish(start.supersededAt ?: start.startedAtNano)
        return load
    }

    fun parent(context: Context): Context {
        if (Span.fromContext(context).spanContext.isValid) return context
        return state.load?.span?.let { context.with(it) } ?: context
    }

    fun close(owner: DefaultScreenRecorder) {
        val load = synchronized(lock) {
            if (!owner.closed.compareAndSet(false, true)) return
            val ownedLoad = state.load?.takeIf { it.owner === owner }
            state = State(
                if (state.owner === owner) null else state.name,
                if (ownedLoad != null) null else state.load,
                if (state.owner === owner) null else state.owner
            )
            ownedLoad
        }
        load?.finish()
    }

    private class Load(
        val owner: DefaultScreenRecorder,
        val span: Span,
        private val clock: Clock,
        private val startedAt: Long,
        private val startedAtNano: Long
    ) : ScreenLoad {
        fun finish(nanoTime: Long = clock.nanoTime()) {
            span.end(startedAt + maxOf(0L, nanoTime - startedAtNano), TimeUnit.NANOSECONDS)
        }

        override fun end() {
            val endedAt = synchronized(lock) {
                if (state.load !== this) return
                val now = clock.nanoTime()
                state = state.copy(load = null)
                now
            }
            finish(endedAt)
        }
    }
}

internal class DefaultScreenRecorder(
    private val openTelemetry: OpenTelemetry,
    private val clock: Clock
) : ScreenRecorder, Closeable {
    internal val closed = AtomicBoolean(false)

    override fun setCurrentScreen(name: String) { CurrentScreen.set(name, this) }

    override fun startScreenLoad(name: String): ScreenLoad =
        CurrentScreen.start(name, this, clock) ?: NOOP_LOAD

    internal fun startSpan(name: String, startedAt: Long): Span {
        val span = openTelemetry.getTracer("co.elastic.otel.android.screen")
            .spanBuilder("elastic.app.screen.load")
            .setAttribute(APP_SCREEN_NAME, name)
            .setStartTimestamp(startedAt, TimeUnit.NANOSECONDS)
            .startSpan()
        // The common attributes processor can stamp the previous screen during startSpan().
        span.setAttribute(APP_SCREEN_NAME, name)
        return span
    }

    override fun close() { CurrentScreen.close(this) }

    private companion object {
        val NOOP_LOAD = object : ScreenLoad { override fun end() {} }
    }
}
