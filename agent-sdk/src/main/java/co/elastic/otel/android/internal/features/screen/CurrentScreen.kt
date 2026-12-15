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
    @Volatile private var state = State(null, null, null)
    val name: String? get() = state.name

    fun set(name: String, owner: DefaultScreenRecorder) {
        synchronized(lock) {
            if (!owner.closed.get()) state = state.copy(name = name, owner = owner)
        }
    }

    fun start(name: String, owner: DefaultScreenRecorder, clock: Clock): Load? {
        val load: Load
        val completion: Completion?
        // Only memory transitions belong under this lock. Span callbacks and export run outside it.
        synchronized(lock) {
            if (owner.closed.get()) return null
            val nowNanos = clock.nanoTime()
            val now = maxOf(clock.now(), state.load?.timeAt(nowNanos) ?: Long.MIN_VALUE)
            load = Load(owner, clock, now, nowNanos)
            completion = state.load?.finish(nowNanos)
            state = State(name, load, owner)
        }
        completion?.complete()
        return load
    }

    fun parent(context: Context): Context {
        if (Span.fromContext(context).spanContext.isValid) return context
        return state.load?.span()?.let { context.with(it) } ?: context
    }

    fun close(owner: DefaultScreenRecorder) {
        val completion: Completion?
        synchronized(lock) {
            if (!owner.closed.compareAndSet(false, true)) return
            val load = state.load?.takeIf { it.owner === owner }
            completion = load?.finish(load.clock.nanoTime())
            state = State(
                if (state.owner === owner) null else state.name,
                if (load != null) null else state.load,
                if (state.owner === owner) null else state.owner
            )
        }
        completion?.complete()
    }

    internal data class Completion(val span: Span, val time: Long) {
        fun complete() { span.end(time, TimeUnit.NANOSECONDS) }
    }

    internal class Load(
        val owner: DefaultScreenRecorder,
        val clock: Clock,
        val startedAt: Long,
        private val startedAtNano: Long
    ) : ScreenLoad {
        private sealed interface Status {
            object Pending : Status
            class Recording(val span: Span) : Status
            class Ended(val time: Long) : Status
        }
        @Volatile private var status: Status = Status.Pending

        fun span(): Span? = (status as? Status.Recording)?.span

        fun bind(span: Span) {
            val completion = synchronized(lock) {
                val previous = status
                if (previous is Status.Ended) Completion(span, previous.time)
                else { status = Status.Recording(span); null }
            }
            completion?.complete()
        }

        fun timeAt(nanoTime: Long): Long = startedAt + maxOf(0L, nanoTime - startedAtNano)

        private fun finishLocked(nanoTime: Long): Completion? {
            val previous = status
            if (previous is Status.Ended) return null
            val end = timeAt(nanoTime)
            status = Status.Ended(end)
            return (previous as? Status.Recording)?.let { Completion(it.span, end) }
        }

        internal fun finish(time: Long): Completion? = finishLocked(time)

        override fun end() {
            val completion = synchronized(lock) {
                val result = finishLocked(clock.nanoTime())
                if (state.load === this) state = state.copy(load = null)
                result
            }
            completion?.complete()
        }
    }
}

internal class DefaultScreenRecorder(
    private val openTelemetry: OpenTelemetry,
    private val clock: Clock
) : ScreenRecorder, Closeable {
    internal val closed = AtomicBoolean(false)

    override fun setCurrentScreen(name: String) { CurrentScreen.set(name, this) }

    override fun startScreenLoad(name: String): ScreenLoad {
        val load = CurrentScreen.start(name, this, clock) ?: return NOOP_LOAD
        val span = openTelemetry.getTracer("co.elastic.otel.android.screen")
            .spanBuilder("elastic.app.screen.load")
            .setAttribute(APP_SCREEN_NAME, name)
            .setStartTimestamp(load.startedAt, TimeUnit.NANOSECONDS)
            .startSpan()
        span.setAttribute(APP_SCREEN_NAME, name)
        load.bind(span)
        return load
    }

    override fun close() { CurrentScreen.close(this) }

    private companion object {
        val NOOP_LOAD = object : ScreenLoad { override fun end() {} }
    }
}
