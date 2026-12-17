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
package co.elastic.otel.android.features.screen

import androidx.annotation.CheckResult

/**
 * Records the process-wide screen for spans and logs. Safe to call from any thread.
 * Calls after the owning agent closes have no effect.
 */
interface ScreenRecorder {
    /**
     * Makes [name] current and replaces any open load. Call [ScreenLoad.end] after drawing
     * to avoid attaching unrelated spans to this load.
     */
    @CheckResult(suggest = "#setCurrentScreen(String)")
    fun startScreenLoad(name: String): ScreenLoad

    /** Makes [name] current without starting or ending a load. */
    fun setCurrentScreen(name: String)
}
