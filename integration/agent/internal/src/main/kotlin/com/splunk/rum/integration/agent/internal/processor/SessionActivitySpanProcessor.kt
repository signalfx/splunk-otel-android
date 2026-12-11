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

package com.splunk.rum.integration.agent.internal.processor

import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.APP_START_INSTALL_SPAN_NAME
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.APP_START_SPAN_NAME
import com.splunk.rum.agent.common.otel.internal.SdkAssignedSession
import com.splunk.rum.integration.agent.internal.RumConstants
import com.splunk.rum.integration.agent.internal.session.ISplunkSessionManager
import io.opentelemetry.context.Context
import io.opentelemetry.sdk.trace.ReadWriteSpan
import io.opentelemetry.sdk.trace.ReadableSpan
import io.opentelemetry.sdk.trace.SpanProcessor

class SessionActivitySpanProcessor(private val sessionManager: ISplunkSessionManager) : SpanProcessor {
    override fun onStart(parentContext: Context, span: ReadWriteSpan) {
        // session.start records when the session began, but may be processed later after the first
        // real signal. That signal already updated lastActivity, so session.start should not move
        // it forward based on its later processing time.
        if (span.name == RumConstants.SESSION_START_EVENT_NAME ||
            parentContext.get(SdkAssignedSession.NO_SESSION_CONTEXT_KEY) == true
        ) {
            return
        }

        val assigned = parentContext.get(SdkAssignedSession.CONTEXT_KEY)
        if (assigned != null) {
            // A span made from a log was already counted as activity when the log was recorded.
            if (span.name == APP_START_SPAN_NAME || span.name == APP_START_INSTALL_SPAN_NAME) {
                sessionManager.trackSessionActivity(assigned.id)
            }
            return
        }

        if (sessionManager.allowBackgroundSessionCreation) {
            sessionManager.trackSessionActivity()
        } else {
            span.attributes.get(SdkAssignedSession.CAPTURED_SPAN_ID_KEY)
                ?.takeIf(String::isNotEmpty)
                ?.let(sessionManager::trackSessionActivity)
        }
    }

    override fun isStartRequired(): Boolean = true

    override fun onEnd(span: ReadableSpan) = Unit

    override fun isEndRequired(): Boolean = false
}
