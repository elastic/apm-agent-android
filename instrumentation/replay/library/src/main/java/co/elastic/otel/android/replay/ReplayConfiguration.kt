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

import android.view.View
import java.util.Collections

/**
 * Feature-flagged configuration for Android session replay (`mp4/h264`).
 * Disabled by default ([enabled] = false) so adding the instrumentation has zero runtime cost
 * until explicitly enabled. Use [builder] (or [toBuilder]) to construct instances.
 *
 * **Permissions:** Session replay adds no Android manifest permissions — `PixelCopy` and
 * `View.draw` only capture windows belonging to the host application.
 *
 * **Masking scope:** [maskAllText], [maskAllImages], and [maskAllInputs] mask standard Android
 * Views (`TextView`, `EditText`, `ImageView`, image-bearing drawables, `WebView`, `SurfaceView`,
 * `TextureView`) and Compose text/input/image nodes automatically. Custom `View.onDraw` subclasses
 * and Compose `Canvas` / `Modifier.drawBehind` drawing are not masked automatically:
 * - For Android Views, add custom view types to [maskViewClasses] (or selectively allow specific
 *   view types via [unmaskViewClasses]), or tag instances with [ElasticSessionReplay.maskView] /
 *   [ElasticSessionReplay.MASK_VIEW_TAG]. Class rules match via [Class.isInstance] (so subclasses
 *   match too) and are R8-safe because class literals are rewritten with the view class.
 * - For Jetpack Compose `Canvas` / custom drawing, tag the composable with
 *   `Modifier.testTag(ElasticSessionReplay.MASK_VIEW_TAG)` (`maskViewClasses` applies only to
 *   Android `View` subclasses).
 *
 * **Precedence (fail-closed):**
 * 1. [ElasticSessionReplay.MASK_VIEW_TAG] (direct or inherited) always masks.
 * 2. Password `TextView` / `EditText` views are always masked and ignore [unmaskViewClasses] and tags.
 * 3. [maskViewClasses] masks matched views unless directly tagged [ElasticSessionReplay.UNMASK_VIEW_TAG],
 *    and takes precedence over [unmaskViewClasses].
 * 4. Opaque surfaces (`WebView`, `SurfaceView`, `TextureView`) require a direct
 *    [ElasticSessionReplay.UNMASK_VIEW_TAG] and ignore [unmaskViewClasses].
 * 5. [unmaskViewClasses] suppresses default `maskAll*` rules on the matched view itself without
 *    propagating to children.
 */
class ReplayConfiguration internal constructor(builder: Builder) {

    val enabled: Boolean = builder.enabled
    val frameRate: Int = builder.frameRate
    val scale: Float = builder.scale
    val videoBitRate: Int = builder.videoBitRate
    val segmentDurationMs: Long = builder.segmentDurationMs
    val maskAllText: Boolean = builder.maskAllText
    val maskAllImages: Boolean = builder.maskAllImages
    val maskAllInputs: Boolean = builder.maskAllInputs
    val sampleRate: Double = builder.sampleRate
    val maxChunkBytes: Int = builder.maxChunkBytes
    val maskViewClasses: Set<Class<out View>> = copyImmutableSet(builder.maskViewClasses)

    /**
     * View classes whose default `maskAll*` masking is suppressed on the matched view itself.
     * Matching uses [Class.isInstance], so subclasses also match (for example,
     * `TextView::class.java` also unmasks non-password `EditText`). Password inputs, opaque
     * surfaces, [maskViewClasses], and `MASK` tags still take precedence.
     */
    val unmaskViewClasses: Set<Class<out View>> = copyImmutableSet(builder.unmaskViewClasses)

    fun toBuilder(): Builder = Builder(this)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ReplayConfiguration) return false
        return enabled == other.enabled &&
            frameRate == other.frameRate &&
            scale == other.scale &&
            videoBitRate == other.videoBitRate &&
            segmentDurationMs == other.segmentDurationMs &&
            maskAllText == other.maskAllText &&
            maskAllImages == other.maskAllImages &&
            maskAllInputs == other.maskAllInputs &&
            sampleRate == other.sampleRate &&
            maxChunkBytes == other.maxChunkBytes &&
            maskViewClasses == other.maskViewClasses &&
            unmaskViewClasses == other.unmaskViewClasses
    }

    override fun hashCode(): Int {
        var result = enabled.hashCode()
        result = 31 * result + frameRate
        result = 31 * result + scale.hashCode()
        result = 31 * result + videoBitRate
        result = 31 * result + segmentDurationMs.hashCode()
        result = 31 * result + maskAllText.hashCode()
        result = 31 * result + maskAllImages.hashCode()
        result = 31 * result + maskAllInputs.hashCode()
        result = 31 * result + sampleRate.hashCode()
        result = 31 * result + maxChunkBytes
        result = 31 * result + maskViewClasses.hashCode()
        result = 31 * result + unmaskViewClasses.hashCode()
        return result
    }

    override fun toString(): String {
        return "ReplayConfiguration(" +
            "enabled=$enabled, " +
            "frameRate=$frameRate, " +
            "scale=$scale, " +
            "videoBitRate=$videoBitRate, " +
            "segmentDurationMs=$segmentDurationMs, " +
            "maskAllText=$maskAllText, " +
            "maskAllImages=$maskAllImages, " +
            "maskAllInputs=$maskAllInputs, " +
            "sampleRate=$sampleRate, " +
            "maxChunkBytes=$maxChunkBytes, " +
            "maskViewClasses=$maskViewClasses, " +
            "unmaskViewClasses=$unmaskViewClasses)"
    }

    class Builder {
        internal var enabled: Boolean = false
        internal var frameRate: Int = DEFAULT_FRAME_RATE
        internal var scale: Float = DEFAULT_SCALE
        internal var videoBitRate: Int = DEFAULT_VIDEO_BIT_RATE
        internal var segmentDurationMs: Long = DEFAULT_SEGMENT_DURATION_MS
        internal var maskAllText: Boolean = true
        internal var maskAllImages: Boolean = true
        internal var maskAllInputs: Boolean = true
        internal var sampleRate: Double = DEFAULT_SAMPLE_RATE
        internal var maxChunkBytes: Int = DEFAULT_MAX_CHUNK_BYTES
        internal var maskViewClasses: Set<Class<out View>> = emptySet()
        internal var unmaskViewClasses: Set<Class<out View>> = emptySet()

        constructor()

        internal constructor(source: ReplayConfiguration) {
            enabled = source.enabled
            frameRate = source.frameRate
            scale = source.scale
            videoBitRate = source.videoBitRate
            segmentDurationMs = source.segmentDurationMs
            maskAllText = source.maskAllText
            maskAllImages = source.maskAllImages
            maskAllInputs = source.maskAllInputs
            sampleRate = source.sampleRate
            maxChunkBytes = source.maxChunkBytes
            maskViewClasses = source.maskViewClasses
            unmaskViewClasses = source.unmaskViewClasses
        }

        fun setEnabled(enabled: Boolean): Builder = apply { this.enabled = enabled }

        fun setFrameRate(frameRate: Int): Builder = apply { this.frameRate = frameRate }

        fun setScale(scale: Float): Builder = apply { this.scale = scale }

        fun setVideoBitRate(videoBitRate: Int): Builder = apply { this.videoBitRate = videoBitRate }

        fun setSegmentDurationMs(segmentDurationMs: Long): Builder =
            apply { this.segmentDurationMs = segmentDurationMs }

        fun setMaskAllText(maskAllText: Boolean): Builder = apply { this.maskAllText = maskAllText }

        fun setMaskAllImages(maskAllImages: Boolean): Builder = apply { this.maskAllImages = maskAllImages }

        fun setMaskAllInputs(maskAllInputs: Boolean): Builder = apply { this.maskAllInputs = maskAllInputs }

        fun setSampleRate(sampleRate: Double): Builder = apply { this.sampleRate = sampleRate }

        fun setMaxChunkBytes(maxChunkBytes: Int): Builder = apply { this.maxChunkBytes = maxChunkBytes }

        fun setMaskViewClasses(maskViewClasses: Set<Class<out View>>): Builder = apply {
            this.maskViewClasses = copyImmutableSet(maskViewClasses)
        }

        /**
         * View classes whose default `maskAll*` masking is suppressed on the matched view itself.
         * Matching uses [Class.isInstance], so subclasses also match (for example,
         * `TextView::class.java` also unmasks non-password `EditText`). Password inputs, opaque
         * surfaces, [maskViewClasses], and `MASK` tags still take precedence.
         */
        fun setUnmaskViewClasses(unmaskViewClasses: Set<Class<out View>>): Builder = apply {
            this.unmaskViewClasses = copyImmutableSet(unmaskViewClasses)
        }

        fun build(): ReplayConfiguration {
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
            return ReplayConfiguration(this)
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
        fun builder(): Builder = Builder()

        @JvmStatic
        fun disabled(): ReplayConfiguration = Builder().setEnabled(false).build()

        private fun copyImmutableSet(classes: Set<Class<out View>>): Set<Class<out View>> {
            return if (classes.isEmpty()) {
                emptySet()
            } else {
                Collections.unmodifiableSet(LinkedHashSet(classes))
            }
        }
    }
}
