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
import co.elastic.otel.android.replay.internal.ReplayController

/**
 * Public entry point for configuring and controlling Android session replay.
 *
 * Session replay requires no additional Android manifest permissions (`PixelCopy` and `View.draw`
 * only capture the app's own windows). Use [maskView] or [MASK_VIEW_TAG] (and in Compose,
 * `Modifier.testTag(ElasticSessionReplay.MASK_VIEW_TAG)`) to explicitly mask custom `View.onDraw`
 * views or Compose `Canvas` elements that are not covered by the default `maskAll*` rules.
 */
object ElasticSessionReplay {

    const val MASK_VIEW_TAG: String = "elastic-replay-mask"
    const val UNMASK_VIEW_TAG: String = "elastic-replay-unmask"

    private val stateLock = Any()

    @Volatile
    private var configuration: ReplayConfiguration = ReplayConfiguration.disabled()

    @Volatile
    private var controller: ReplayController? = null

    @JvmStatic
    fun configure(configuration: ReplayConfiguration) {
        val snapshot = configuration.withImmutableClassSets()
        synchronized(stateLock) {
            this.configuration = snapshot
            controller?.updateConfiguration(snapshot)
        }
    }

    @JvmStatic
    fun getConfiguration(): ReplayConfiguration = configuration

    @JvmStatic
    fun setScreenName(screenName: String?) {
        controller?.setManualScreenName(screenName)
    }

    @JvmStatic
    fun maskView(view: View) {
        view.tag = MASK_VIEW_TAG
        view.postInvalidate()
        controller?.notifyMaskTagChanged()
    }

    @JvmStatic
    fun unmaskView(view: View) {
        view.tag = UNMASK_VIEW_TAG
        view.postInvalidate()
        controller?.notifyMaskTagChanged()
    }

    @JvmStatic
    fun pause() {
        controller?.pause()
    }

    @JvmStatic
    fun resume() {
        controller?.resume()
    }

    @JvmStatic
    fun flush() {
        controller?.flush()
    }

    @JvmStatic
    fun isRecording(): Boolean = controller?.isRecording() == true

    internal fun attachController(controller: ReplayController) {
        synchronized(stateLock) {
            this.controller = controller
            val currentConfig = configuration
            if (currentConfig.enabled) {
                controller.updateConfiguration(currentConfig)
            }
        }
    }

    internal fun detachController(controller: ReplayController) {
        synchronized(stateLock) {
            if (this.controller === controller) {
                this.controller = null
            }
        }
    }
}
