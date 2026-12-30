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

/**
 * This class is internal and is hence not for public use. Its APIs are unstable and can change at
 * any time.
 */
internal object ReplaySampler {

    private const val UINT32_RANGE = 4294967296.0 // 2^32

    /**
     * Deterministic per-session sampling matching EDOT Browser's replay design:
     * derives a uniform value `u in [0, 1)` from the last 8 hex digits of [sessionId]
     * so replay sampling stays uncorrelated with prefix-based session samplers.
     */
    fun shouldSample(sessionId: String?, sampleRate: Double): Boolean {
        if (sampleRate <= 0.0 || sessionId.isNullOrBlank()) {
            return false
        }
        if (sampleRate >= 1.0) {
            return true
        }
        val u = sessionUnitValue(sessionId) ?: return false
        return u < sampleRate
    }

    internal fun sessionUnitValue(sessionId: String): Double? {
        val hexDigits = StringBuilder(8)
        for (i in sessionId.length - 1 downTo 0) {
            val c = sessionId[i]
            if (isHexDigit(c)) {
                hexDigits.append(c)
                if (hexDigits.length == 8) {
                    break
                }
            }
        }
        if (hexDigits.length < 8) {
            return null
        }
        val value = hexDigits.reverse().toString().toLong(16)
        return value.toDouble() / UINT32_RANGE
    }

    private fun isHexDigit(c: Char): Boolean {
        return c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'
    }
}
