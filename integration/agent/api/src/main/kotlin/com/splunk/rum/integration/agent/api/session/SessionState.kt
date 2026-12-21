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

import com.splunk.rum.integration.agent.internal.session.ISplunkSessionManager
import com.splunk.rum.integration.agent.internal.session.SessionAvailability
import com.splunk.rum.integration.agent.internal.session.SplunkSessionManager

/**
 * Exposes immutable accessors for the current RUM session state.
 */
class SessionState internal constructor(
    private val sessionConfiguration: SessionConfiguration,
    private val sessionManager: ISplunkSessionManager
) {
    /**
     * Current session availability. Reading this property never creates, ends, or rotates a session.
     *
     * When a session reaches its maximum length, status can report [SessionStatus.WAITING_FOR_NEXT_SESSION]
     * until the SDK creates a replacement, with [SessionConfiguration.allowBackgroundSessionCreation]
     * set to either `true` or `false`. Reading [id] can create the replacement if the app is still
     * in the foreground or background session creation is enabled.
     *
     * To check whether a stored session has expired, the SDK reads its preferences. If they are
     * still loading, the status read can block until they are ready.
     */
    val status: SessionStatus
        get() = when ((sessionManager as? SplunkSessionManager)?.checkSessionStatus()) {
            SessionAvailability.ACTIVE -> SessionStatus.ACTIVE
            SessionAvailability.WAITING_FOR_FIRST_SESSION -> SessionStatus.WAITING_FOR_FIRST_SESSION
            SessionAvailability.WAITING_FOR_NEXT_SESSION -> SessionStatus.WAITING_FOR_NEXT_SESSION
            SessionAvailability.UNAVAILABLE, null -> SessionStatus.UNAVAILABLE
        }

    /**
     * Unique identifier of the current session, or null before the first foreground session or
     * after a session expires without a replacement.
     */
    val id: String?
        get() = sessionManager.sessionId

    /**
     * Session start time as a Unix timestamp in milliseconds, or null without a session.
     */
    val start: Long?
        get() = sessionManager.sessionStart

    /**
     * Time of the last recorded session activity as a Unix timestamp in milliseconds, or null
     * without a session.
     */
    val lastActivity: Long?
        get() = sessionManager.sessionLastActivity

    /**
     * Sampling rate configured for this SDK installation.
     */
    val samplingRate: Double
        get() = sessionConfiguration.samplingRate

    /**
     * Listeners notified when the active session changes.
     */
    val listeners: List<SessionListener>
        get() = sessionConfiguration.listeners
}
