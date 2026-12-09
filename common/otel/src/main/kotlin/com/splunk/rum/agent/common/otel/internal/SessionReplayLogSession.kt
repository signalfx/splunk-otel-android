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

package com.splunk.rum.agent.common.otel.internal

import io.opentelemetry.api.common.AttributeKey

/** Internal marker set by the recorder after validating the chunk's recording interval. */
object SessionReplayLogSession {
    val RUM_ID = AttributeKey.stringKey("splunk.rumSessionId")
    val SCRIPT_INSTANCE = AttributeKey.stringKey("splunk.scriptInstance")
    val VALIDATED_ID: AttributeKey<String> = AttributeKey.stringKey("splunk.agent.internal.replay.session_id")
}
