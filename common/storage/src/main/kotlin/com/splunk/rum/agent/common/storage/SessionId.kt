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

package com.splunk.rum.agent.common.storage

import org.json.JSONObject

/**
 * An entry of the session history that SDK 2.4.0 and older wrote, see [IAgentStorage.readLegacySessionIds].
 *
 * TODO: Migration (DEMRUM-7196). Remove together with [IAgentStorage.readLegacySessionIds].
 */
data class SessionId(val id: String, val validFrom: Long) {
    companion object {
        fun fromJSONObject(jsonObject: JSONObject): SessionId = SessionId(
            id = jsonObject.getString(ID),
            validFrom = jsonObject.getLong(VALID_FROM)
        )
    }
}

private const val ID = "id"
private const val VALID_FROM = "validFrom"
