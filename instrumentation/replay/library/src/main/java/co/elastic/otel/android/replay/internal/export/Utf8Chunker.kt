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

/**
 * This class is internal and is hence not for public use. Its APIs are unstable and can change at
 * any time.
 */
internal object Utf8Chunker {

    const val MAX_CHUNKS: Int = 256

    /**
     * Splits [input] into UTF-8-safe substrings whose UTF-8 byte length never exceeds [maxChunkBytes].
     * Never splits a UTF-16 surrogate pair or multi-byte UTF-8 sequence.
     * Returns `null` if [input] would require more than [MAX_CHUNKS] chunks.
     */
    fun chunk(input: String, maxChunkBytes: Int): List<String>? {
        require(maxChunkBytes >= 4) { "maxChunkBytes must be at least 4 to fit any UTF-8 code point" }
        if (input.isEmpty()) {
            return listOf("")
        }
        val estimatedMaxBytes = input.length.toLong() * 3L
        if (estimatedMaxBytes <= maxChunkBytes) {
            return listOf(input)
        }

        val chunks = ArrayList<String>()
        var chunkStart = 0
        var chunkBytes = 0
        var i = 0
        val len = input.length

        while (i < len) {
            val codePoint = input.codePointAt(i)
            val charCount = Character.charCount(codePoint)
            val utf8Bytes = utf8ByteLength(codePoint)

            if (chunkBytes + utf8Bytes > maxChunkBytes) {
                chunks.add(input.substring(chunkStart, i))
                if (chunks.size >= MAX_CHUNKS) {
                    return null
                }
                chunkStart = i
                chunkBytes = 0
            }
            chunkBytes += utf8Bytes
            i += charCount
        }

        if (chunkStart < len) {
            chunks.add(input.substring(chunkStart, len))
            if (chunks.size > MAX_CHUNKS) {
                return null
            }
        }
        return chunks
    }

    private fun utf8ByteLength(codePoint: Int): Int {
        return when {
            codePoint <= 0x7F -> 1
            codePoint <= 0x7FF -> 2
            codePoint <= 0xFFFF -> 3
            else -> 4
        }
    }
}
