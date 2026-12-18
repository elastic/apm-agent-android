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
package co.elastic.otel.android.replay.internal.export

import java.nio.charset.StandardCharsets
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class Utf8ChunkerTest {

    @Test
    fun `returns single chunk when payload fits within budget`() {
        val chunks = Utf8Chunker.chunk("hello replay", 64)
        assertThat(chunks).containsExactly("hello replay")
    }

    @Test
    fun `splits ASCII payload cleanly without exceeding maxChunkBytes`() {
        val payload = "a".repeat(100)
        val chunks = Utf8Chunker.chunk(payload, 32)
        assertThat(chunks).isNotNull()
        assertThat(chunks!!).hasSize(4)
        for (chunk in chunks) {
            assertThat(chunk.toByteArray(StandardCharsets.UTF_8).size).isLessThanOrEqualTo(32)
        }
        assertThat(chunks.joinToString("")).isEqualTo(payload)
    }

    @Test
    fun `never splits multi-byte UTF-8 characters or UTF-16 surrogate pairs`() {
        // Mix of 1-byte ASCII, 2-byte accented, 3-byte CJK, and 4-byte emoji surrogate pairs.
        val unit = "Aé漢🚀"
        val payload = unit.repeat(20)
        val chunks = Utf8Chunker.chunk(payload, 7)

        assertThat(chunks).isNotNull()
        for (chunk in chunks!!) {
            val bytes = chunk.toByteArray(StandardCharsets.UTF_8)
            assertThat(bytes.size).isLessThanOrEqualTo(7)
            assertThat(String(bytes, StandardCharsets.UTF_8)).isEqualTo(chunk)
        }
        assertThat(chunks.joinToString("")).isEqualTo(payload)
    }

    @Test
    fun `returns null when payload exceeds MAX_CHUNKS`() {
        val hugePayload = "x".repeat(Utf8Chunker.MAX_CHUNKS * 10 + 1)
        assertThat(Utf8Chunker.chunk(hugePayload, 10)).isNull()
    }
}
