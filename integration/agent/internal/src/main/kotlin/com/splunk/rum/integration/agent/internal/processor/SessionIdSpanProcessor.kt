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

import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.PREVIOUS_SESSION_ID_KEY
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.SESSION_ID_KEY
import com.splunk.rum.agent.common.otel.internal.SdkAssignedSession
import com.splunk.rum.integration.agent.internal.RumConstants
import com.splunk.rum.integration.agent.internal.session.ISplunkSessionManager
import io.opentelemetry.context.Context
import io.opentelemetry.sdk.trace.ReadWriteSpan
import io.opentelemetry.sdk.trace.ReadableSpan
import io.opentelemetry.sdk.trace.SpanProcessor

/**
 * Sets `session.id` and `session.previous_id` on each span when it starts.
 *
 * With background session creation disabled, it also stores the assignment in the span's internal session
 * attributes (see [SdkAssignedSession]), so the export step can keep the span with this session, or drop it if it
 * has none.
 */
class SessionIdSpanProcessor(private val sessionManager: ISplunkSessionManager) : SpanProcessor {
    override fun onStart(parentContext: Context, span: ReadWriteSpan) {
        if (parentContext.get(SdkAssignedSession.NO_SESSION_CONTEXT_KEY) == true) {
            if (!sessionManager.allowBackgroundSessionCreation) writeSessionAssignment(span, null)
            return
        }
        val assigned = parentContext.get(SdkAssignedSession.CONTEXT_KEY)
        if (assigned != null) {
            assignSpanSession(span, assigned)
            return
        }

        val currentSession = sessionManager.currentStartupSession()
        if (!sessionManager.allowBackgroundSessionCreation) {
            if (currentSession == null) writeSessionAssignment(span, null) else assignSpanSession(span, currentSession)
            return
        }

        val capturedSessionId = span.attributes.get(SESSION_ID_KEY)
        val currentSessionId = currentSession?.id
        if (capturedSessionId == null) {
            currentSessionId?.let { span.setAttribute(SESSION_ID_KEY, it) }
        }
        val preserveSessionStartAncestry = span.name == RumConstants.SESSION_START_EVENT_NAME &&
            capturedSessionId != null &&
            (span.attributes.get(PREVIOUS_SESSION_ID_KEY) != null || capturedSessionId != currentSessionId)
        if (!preserveSessionStartAncestry) {
            span.setAttribute(PREVIOUS_SESSION_ID_KEY, currentSession?.previousId)
        }
    }

    private fun assignSpanSession(span: ReadWriteSpan, session: SdkAssignedSession) {
        span.setAttribute(SESSION_ID_KEY, session.id)
        span.setAttribute(PREVIOUS_SESSION_ID_KEY, session.previousId)
        if (!sessionManager.allowBackgroundSessionCreation) {
            writeSessionAssignment(span, session)
        }
    }

    /** Stores the assigned session in the internal session attributes. Empty values mean the span has no session. */
    private fun writeSessionAssignment(span: ReadWriteSpan, session: SdkAssignedSession?) {
        span.setAttribute(SdkAssignedSession.CAPTURED_SPAN_ID_KEY, session?.id.orEmpty())
        span.setAttribute(SdkAssignedSession.CAPTURED_SPAN_PREVIOUS_ID_KEY, session?.previousId.orEmpty())
    }

    override fun isStartRequired(): Boolean = true

    override fun onEnd(span: ReadableSpan) = Unit

    override fun isEndRequired(): Boolean = false
}
