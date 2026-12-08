/*
 * Copyright 2025 Splunk Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.splunk.rum.integration.agent.api.session

import com.splunk.rum.common.logger.Logger

data class SessionConfiguration @JvmOverloads constructor(
    val samplingRate: Double = 1.0,
    val listeners: List<SessionListener> = emptyList(),
    /**
     * Whether the SDK may create a session while no Activity is started. Defaults to `true`.
     *
     * When `true`, the SDK creates or restores a session at install and replaces an expired session with a new
     * one, even in the background.
     *
     * When `false`, a session is created only after an Activity starts. After the app goes to the background,
     * the session can stay active for up to 15 minutes. If it expires before the app returns, it ends without a
     * replacement. The next foreground starts a new session, and [SessionListener.onSessionChanged] reports a
     * null previous session ID.
     */
    val allowBackgroundSessionCreation: Boolean = true
) {
    init {
        if (samplingRate !in 0.0..1.0) {
            Logger.e(
                "SessionConfiguration",
                "samplingRate = $samplingRate is not in allowed range 0.0 <= sampling rate <= 1.0"
            )
        }
    }
}
