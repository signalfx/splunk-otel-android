/*
 * Copyright 2024 Splunk Inc.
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

import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.APP_START_SPAN_NAME
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.PREVIOUS_SESSION_ID_KEY
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.RUM_TRACER_NAME
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.SESSION_ID_KEY
import com.splunk.rum.integration.agent.internal.RumConstants
import com.splunk.rum.integration.agent.internal.session.ISplunkSessionManager
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.trace.Span
import io.opentelemetry.context.Context
import io.opentelemetry.sdk.trace.ReadWriteSpan
import io.opentelemetry.sdk.trace.ReadableSpan
import io.opentelemetry.sdk.trace.SpanProcessor

class SessionIdSpanProcessor(private val sessionManager: ISplunkSessionManager) : SpanProcessor {
    override fun onStart(parentContext: Context, span: ReadWriteSpan) {
        val installationAttributes = installationParentAttributes(parentContext, span)
        val parentSessionId = installationAttributes?.get(SESSION_ID_KEY)
        if (parentSessionId != null) {
            // A fresh lookup can rotate the session after AppStart, especially when its installation
            // diagnostic is deferred. Keep the parent's ancestry instead.
            span.setAttribute(SESSION_ID_KEY, parentSessionId)
            installationAttributes.get(PREVIOUS_SESSION_ID_KEY)?.let { span.setAttribute(PREVIOUS_SESSION_ID_KEY, it) }
            return
        }

        if (span.attributes.get(SESSION_ID_KEY) == null) {
            span.setAttribute(SESSION_ID_KEY, sessionManager.sessionId)
        }
        // session.start keeps the previous session ID from when that session was created.
        // Other spans should always use the SDK's current value so customer attributes
        // cannot change which previous session the span is associated with.
        if (span.name != RumConstants.SESSION_START_EVENT_NAME ||
            span.attributes.get(PREVIOUS_SESSION_ID_KEY) == null
        ) {
            span.setAttribute(PREVIOUS_SESSION_ID_KEY, sessionManager.previousSessionId)
        }
    }

    override fun isStartRequired(): Boolean = true

    override fun onEnd(span: ReadableSpan) = Unit

    override fun isEndRequired(): Boolean = false
}

internal fun installationParentAttributes(parentContext: Context, span: ReadableSpan): Attributes? {
    if (span.name != "SplunkRum.install" || span.instrumentationScopeInfo.name != RUM_TRACER_NAME) return null

    val parent = Span.fromContext(parentContext) as? ReadableSpan ?: return null
    if (parent.name != APP_START_SPAN_NAME || parent.instrumentationScopeInfo.name != RUM_TRACER_NAME) return null

    return parent.attributes.takeIf { it.get(SESSION_ID_KEY) != null }
}
