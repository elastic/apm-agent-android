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
import java.util.concurrent.atomic.AtomicReference

/**
 * Public entry point for configuring and controlling Android session replay.
 */
object ElasticSessionReplay {

    const val MASK_VIEW_TAG: String = "elastic-replay-mask"
    const val UNMASK_VIEW_TAG: String = "elastic-replay-unmask"

    private val configurationRef = AtomicReference(ReplayConfiguration.disabled())
    private val controllerRef = AtomicReference<ReplayController?>(null)

    @JvmStatic
    fun configure(configuration: ReplayConfiguration) {
        configurationRef.set(configuration)
        controllerRef.get()?.updateConfiguration(configuration)
    }

    @JvmStatic
    fun getConfiguration(): ReplayConfiguration = configurationRef.get()

    @JvmStatic
    fun setScreenName(screenName: String?) {
        controllerRef.get()?.setManualScreenName(screenName)
    }

    @JvmStatic
    fun maskView(view: View) {
        view.tag = MASK_VIEW_TAG
    }

    @JvmStatic
    fun unmaskView(view: View) {
        view.tag = UNMASK_VIEW_TAG
    }

    @JvmStatic
    fun pause() {
        controllerRef.get()?.pause()
    }

    @JvmStatic
    fun resume() {
        controllerRef.get()?.resume()
    }

    @JvmStatic
    fun flush() {
        controllerRef.get()?.flush()
    }

    @JvmStatic
    fun isRecording(): Boolean = controllerRef.get()?.isRecording() == true

    internal fun attachController(controller: ReplayController) {
        controllerRef.set(controller)
        val config = configurationRef.get()
        if (config.enabled) {
            controller.updateConfiguration(config)
        }
    }

    internal fun detachController(controller: ReplayController) {
        controllerRef.compareAndSet(controller, null)
    }
}
