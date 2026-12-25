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

import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.data.Offset
import org.junit.jupiter.api.Test

class ReplaySamplerTest {

    @Test
    fun `boundary sample rates behave deterministically`() {
        val sessionId = "550e8400-e29b-41d4-a716-446655440000"
        assertThat(ReplaySampler.shouldSample(sessionId, 0.0)).isFalse()
        assertThat(ReplaySampler.shouldSample(sessionId, 1.0)).isTrue()
        assertThat(ReplaySampler.shouldSample(null, 1.0)).isFalse()
        assertThat(ReplaySampler.shouldSample("", 1.0)).isFalse()
    }

    @Test
    fun `uses last 8 hex digits of session id ignoring hyphens`() {
        val zeroTail = "ffffffff-ffff-ffff-ffff-ffff00000000"
        val halfMinusOne = "00000000-0000-0000-0000-00007fffffff"
        val exactHalf = "00000000-0000-0000-0000-000080000000"
        val maxTail = "00000000-0000-0000-0000-0000ffffffff"

        assertThat(ReplaySampler.sessionUnitValue(zeroTail)).isEqualTo(0.0)
        assertThat(ReplaySampler.sessionUnitValue(exactHalf)).isEqualTo(0.5)
        assertThat(ReplaySampler.shouldSample(zeroTail, 0.0001)).isTrue()
        assertThat(ReplaySampler.shouldSample(halfMinusOne, 0.5)).isTrue()
        assertThat(ReplaySampler.shouldSample(exactHalf, 0.5)).isFalse()
        assertThat(ReplaySampler.shouldSample(maxTail, 0.999999)).isFalse()
    }

    @Test
    fun `non-hex or short session ids are not sampled for fractional rates`() {
        assertThat(ReplaySampler.sessionUnitValue("short")).isNull()
        assertThat(ReplaySampler.shouldSample("not-hex-xyz", 0.5)).isFalse()
        assertThat(ReplaySampler.shouldSample("not-hex-xyz", 1.0)).isTrue()
    }

    @Test
    fun `sampling distribution across random UUIDs approximates sampleRate`() {
        var sampled = 0
        val total = 2_000
        repeat(total) {
            if (ReplaySampler.shouldSample(UUID.randomUUID().toString(), 0.25)) {
                sampled++
            }
        }
        val ratio = sampled.toDouble() / total
        assertThat(ratio).isCloseTo(0.25, Offset.offset(0.06))
    }
}
