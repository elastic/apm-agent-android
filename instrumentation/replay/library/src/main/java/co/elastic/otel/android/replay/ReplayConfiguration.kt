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
package co.elastic.otel.android.replay

/**
 * Feature-flagged configuration for Android session replay (`mp4/h264`).
 * Disabled by default ([enabled] = false) so adding the instrumentation has zero runtime cost
 * until explicitly enabled.
 *
 * **Permissions:** Session replay adds no Android manifest permissions — `PixelCopy` and
 * `View.draw` only capture windows belonging to the host application.
 *
 * **Masking scope:** [maskAllText], [maskAllImages], and [maskAllInputs] mask standard Android
 * Views (`TextView`, `EditText`, `ImageView`, image-bearing drawables, `WebView`, `SurfaceView`,
 * `TextureView`) and Compose text/input/image nodes automatically. Custom `View.onDraw` subclasses
 * and Compose `Canvas` / `Modifier.drawBehind` drawing are not masked automatically and require
 * explicit tagging via [ElasticSessionReplay.maskView] or [ElasticSessionReplay.MASK_VIEW_TAG]
 * (for Compose, `Modifier.testTag(ElasticSessionReplay.MASK_VIEW_TAG)`).
 */
data class ReplayConfiguration(
    val enabled: Boolean = false,
    val frameRate: Int = DEFAULT_FRAME_RATE,
    val scale: Float = DEFAULT_SCALE,
    val videoBitRate: Int = DEFAULT_VIDEO_BIT_RATE,
    val segmentDurationMs: Long = DEFAULT_SEGMENT_DURATION_MS,
    val maskAllText: Boolean = true,
    val maskAllImages: Boolean = true,
    val maskAllInputs: Boolean = true,
    val sampleRate: Double = DEFAULT_SAMPLE_RATE,
    val maxChunkBytes: Int = DEFAULT_MAX_CHUNK_BYTES,
) {
    init {
        require(frameRate in MIN_FRAME_RATE..MAX_FRAME_RATE) {
            "frameRate must be between $MIN_FRAME_RATE and $MAX_FRAME_RATE, got $frameRate"
        }
        require(scale in MIN_SCALE..MAX_SCALE) {
            "scale must be between $MIN_SCALE and $MAX_SCALE, got $scale"
        }
        require(videoBitRate > 0) {
            "videoBitRate must be positive, got $videoBitRate"
        }
        require(segmentDurationMs >= MIN_SEGMENT_DURATION_MS) {
            "segmentDurationMs must be at least $MIN_SEGMENT_DURATION_MS, got $segmentDurationMs"
        }
        require(sampleRate in 0.0..1.0) {
            "sampleRate must be between 0.0 and 1.0, got $sampleRate"
        }
        require(maxChunkBytes >= MIN_CHUNK_BYTES) {
            "maxChunkBytes must be at least $MIN_CHUNK_BYTES, got $maxChunkBytes"
        }
    }

    companion object {
        const val DEFAULT_FRAME_RATE: Int = 1
        const val MIN_FRAME_RATE: Int = 1
        const val MAX_FRAME_RATE: Int = 5
        const val DEFAULT_SCALE: Float = 0.5f
        const val MIN_SCALE: Float = 0.1f
        const val MAX_SCALE: Float = 1.0f
        const val DEFAULT_VIDEO_BIT_RATE: Int = 75_000
        const val DEFAULT_SEGMENT_DURATION_MS: Long = 15_000L
        const val MIN_SEGMENT_DURATION_MS: Long = 1_000L
        const val DEFAULT_SAMPLE_RATE: Double = 1.0
        const val DEFAULT_MAX_CHUNK_BYTES: Int = 262_144
        const val MIN_CHUNK_BYTES: Int = 1_024

        @JvmStatic
        fun disabled(): ReplayConfiguration = ReplayConfiguration(enabled = false)
    }
}
