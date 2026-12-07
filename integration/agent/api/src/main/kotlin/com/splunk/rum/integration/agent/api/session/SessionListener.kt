/*
 * Copyright 2026 Splunk Inc.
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

interface SessionListener {
    /**
     * Called when a session starts, rotates, or ends without a replacement.
     *
     * With the default [SessionConfiguration.allowBackgroundSessionCreation] = `true`, [newSessionId] is never null.
     * [previousSessionId] is null only when there was no earlier session.
     *
     * With `allowBackgroundSessionCreation = false`, there can be periods with no session:
     * - `(null, A)`: session A ended without a replacement, for example after the background timeout.
     * - `(B, null)`: session B started after a period with no session.
     * - `(B, A)`: session A reached its maximum length in the foreground and rotated to B.
     *
     * Can be called on any thread, including the main thread. Return quickly and move slow work elsewhere,
     * since session updates wait for listeners to finish.
     */
    fun onSessionChanged(newSessionId: String?, previousSessionId: String?)
}
