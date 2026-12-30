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
import android.widget.ImageView
import android.widget.TextView
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.Test

class ReplayConfigurationTest {

    @Test
    fun `builder defaults match disabled configuration`() {
        val defaultConfig = ReplayConfiguration.builder().build()
        val disabledConfig = ReplayConfiguration.disabled()

        assertThat(defaultConfig).isEqualTo(disabledConfig)
        assertThat(defaultConfig.hashCode()).isEqualTo(disabledConfig.hashCode())
        assertThat(defaultConfig.enabled).isFalse()
        assertThat(defaultConfig.frameRate).isEqualTo(ReplayConfiguration.DEFAULT_FRAME_RATE)
        assertThat(defaultConfig.scale).isEqualTo(ReplayConfiguration.DEFAULT_SCALE)
        assertThat(defaultConfig.videoBitRate).isEqualTo(ReplayConfiguration.DEFAULT_VIDEO_BIT_RATE)
        assertThat(defaultConfig.segmentDurationMs).isEqualTo(ReplayConfiguration.DEFAULT_SEGMENT_DURATION_MS)
        assertThat(defaultConfig.maskAllText).isTrue()
        assertThat(defaultConfig.maskAllImages).isTrue()
        assertThat(defaultConfig.maskAllInputs).isTrue()
        assertThat(defaultConfig.sampleRate).isEqualTo(ReplayConfiguration.DEFAULT_SAMPLE_RATE)
        assertThat(defaultConfig.maxChunkBytes).isEqualTo(ReplayConfiguration.DEFAULT_MAX_CHUNK_BYTES)
        assertThat(defaultConfig.maskViewClasses).isEmpty()
        assertThat(defaultConfig.unmaskViewClasses).isEmpty()
    }

    @Test
    fun `toBuilder copies all fields and supports selective overrides`() {
        val original = ReplayConfiguration.builder()
            .setEnabled(true)
            .setFrameRate(3)
            .setScale(0.75f)
            .setVideoBitRate(120_000)
            .setSegmentDurationMs(10_000L)
            .setMaskAllText(false)
            .setMaskAllImages(false)
            .setMaskAllInputs(false)
            .setSampleRate(0.25)
            .setMaxChunkBytes(65_536)
            .setMaskViewClasses(setOf(ImageView::class.java))
            .setUnmaskViewClasses(setOf(TextView::class.java))
            .build()

        assertThat(original.toBuilder().build()).isEqualTo(original)
        assertThat(original.toString()).contains("enabled=true", "frameRate=3", "videoBitRate=120000")

        val updated = original.toBuilder().setFrameRate(4).build()
        assertThat(updated.frameRate).isEqualTo(4)
        assertThat(updated.videoBitRate).isEqualTo(120_000)
        assertThat(updated.maskViewClasses).containsExactly(ImageView::class.java)
        assertThat(updated.unmaskViewClasses).containsExactly(TextView::class.java)
        assertThat(updated).isNotEqualTo(original)
    }

    @Test
    fun `defensively copies class sets so caller mutations cannot alter built configuration`() {
        val mutableMask = linkedSetOf<Class<out View>>(ImageView::class.java)
        val mutableUnmask = linkedSetOf<Class<out View>>(TextView::class.java)

        val builder = ReplayConfiguration.builder()
            .setMaskViewClasses(mutableMask)
            .setUnmaskViewClasses(mutableUnmask)

        mutableMask.add(View::class.java)
        mutableUnmask.clear()

        val config = builder.build()
        assertThat(config.maskViewClasses).containsExactly(ImageView::class.java)
        assertThat(config.unmaskViewClasses).containsExactly(TextView::class.java)

        @Suppress("UNCHECKED_CAST")
        assertThatThrownBy {
            (config.maskViewClasses as MutableSet<Class<out View>>).add(View::class.java)
        }.isInstanceOf(UnsupportedOperationException::class.java)

        @Suppress("UNCHECKED_CAST")
        assertThatThrownBy {
            (config.unmaskViewClasses as MutableSet<Class<out View>>).add(View::class.java)
        }.isInstanceOf(UnsupportedOperationException::class.java)
    }

    @Test
    fun `build validates parameter ranges`() {
        assertThatThrownBy {
            ReplayConfiguration.builder().setFrameRate(0).build()
        }.isInstanceOf(IllegalArgumentException::class.java)

        assertThatThrownBy {
            ReplayConfiguration.builder().setFrameRate(ReplayConfiguration.MAX_FRAME_RATE + 1).build()
        }.isInstanceOf(IllegalArgumentException::class.java)

        assertThatThrownBy {
            ReplayConfiguration.builder().setScale(0.05f).build()
        }.isInstanceOf(IllegalArgumentException::class.java)

        assertThatThrownBy {
            ReplayConfiguration.builder().setScale(1.5f).build()
        }.isInstanceOf(IllegalArgumentException::class.java)

        assertThatThrownBy {
            ReplayConfiguration.builder().setVideoBitRate(0).build()
        }.isInstanceOf(IllegalArgumentException::class.java)

        assertThatThrownBy {
            ReplayConfiguration.builder().setSegmentDurationMs(500L).build()
        }.isInstanceOf(IllegalArgumentException::class.java)

        assertThatThrownBy {
            ReplayConfiguration.builder().setSampleRate(-0.1).build()
        }.isInstanceOf(IllegalArgumentException::class.java)

        assertThatThrownBy {
            ReplayConfiguration.builder().setSampleRate(1.1).build()
        }.isInstanceOf(IllegalArgumentException::class.java)

        assertThatThrownBy {
            ReplayConfiguration.builder().setMaxChunkBytes(512).build()
        }.isInstanceOf(IllegalArgumentException::class.java)
    }
}
