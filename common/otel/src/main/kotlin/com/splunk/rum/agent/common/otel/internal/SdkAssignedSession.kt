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
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.context.ContextKey

/** The current and previous IDs captured by the SDK when it assigns a session. For SDK use only. */
data class SdkAssignedSession(val id: String, val previousId: String?) {
    companion object {
        val CAPTURED_SPAN_PREVIOUS_ID_KEY = AttributeKey.stringKey("splunk.agent.internal.span.previous_session_id")
        val CONTEXT_KEY: ContextKey<SdkAssignedSession> = ContextKey.named("splunk-startup-session")
        val NO_SESSION_CONTEXT_KEY: ContextKey<Boolean> = ContextKey.named("splunk-no-session-at-capture")
        val CAPTURED_LOG_ID_KEY = AttributeKey.stringKey("splunk.agent.internal.log.session_id")
        val CAPTURED_LOG_PREVIOUS_ID_KEY = AttributeKey.stringKey("splunk.agent.internal.log.previous_session_id")
        val CAPTURED_SPAN_ID_KEY = AttributeKey.stringKey("splunk.agent.internal.span.session_id")
        val LIFECYCLE_LOG_KEY: AttributeKey<Boolean> =
            AttributeKey.booleanKey("splunk.agent.internal.lifecycle.session_assigned")

        fun withoutCaptureAttributes(attributes: Attributes): Attributes {
            if (attributes.get(CAPTURED_SPAN_ID_KEY) == null) return attributes
            val previousId = attributes.get(CAPTURED_SPAN_PREVIOUS_ID_KEY)?.takeIf(String::isNotEmpty)
            return attributes.toBuilder()
                .remove(CAPTURED_SPAN_ID_KEY)
                .remove(CAPTURED_SPAN_PREVIOUS_ID_KEY)
                .remove(GlobalRumConstants.PREVIOUS_SESSION_ID_KEY)
                .apply { previousId?.let { put(GlobalRumConstants.PREVIOUS_SESSION_ID_KEY, it) } }
                .build()
        }
    }
}
