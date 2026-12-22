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

package com.splunk.rum.integration.agent.internal.processor

import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.PREVIOUS_SESSION_ID_KEY
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.SESSION_ID_KEY
import com.splunk.rum.agent.common.otel.internal.SdkAssignedSession
import com.splunk.rum.integration.agent.internal.RumConstants
import com.splunk.rum.integration.agent.internal.session.SESSION_START_APP_STATE_KEY
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.context.Context
import io.opentelemetry.sdk.trace.ReadWriteSpan
import io.opentelemetry.sdk.trace.ReadableSpan
import io.opentelemetry.sdk.trace.SpanProcessor

class GlobalAttributeSpanProcessor(private val globalAttributes: Attributes) : SpanProcessor {

    override fun onStart(parentContext: Context, span: ReadWriteSpan) {
        if (globalAttributes.isEmpty) return

        globalAttributes.forEach { key, value ->
            if (key.key.startsWith(INTERNAL_ATTRIBUTE_PREFIX)) {
                return@forEach
            }
            if ((key == SESSION_ID_KEY || key == PREVIOUS_SESSION_ID_KEY) &&
                parentContext.get(SdkAssignedSession.CONTEXT_KEY) != null
            ) {
                return@forEach
            }
            if (key.key == SESSION_START_APP_STATE_KEY.key &&
                span.name == RumConstants.SESSION_START_EVENT_NAME &&
                parentContext.get(SdkAssignedSession.CONTEXT_KEY) != null &&
                span.getAttribute(SESSION_START_APP_STATE_KEY) != null
            ) {
                return@forEach
            }

            @Suppress("UNCHECKED_CAST")
            span.setAttribute(key as AttributeKey<Any>, value)
        }
    }

    override fun isStartRequired(): Boolean = true

    override fun onEnd(span: ReadableSpan) {
    }

    override fun isEndRequired(): Boolean = false

    private companion object {
        const val INTERNAL_ATTRIBUTE_PREFIX = "splunk.agent.internal."
    }
}
