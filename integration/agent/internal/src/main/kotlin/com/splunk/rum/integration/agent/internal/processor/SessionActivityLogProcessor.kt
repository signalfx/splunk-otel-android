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

import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.LOG_EVENT_NAME_KEY
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.PREVIOUS_SESSION_ID_KEY
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.SESSION_ID_KEY
import com.splunk.rum.agent.common.otel.internal.SdkAssignedSession
import com.splunk.rum.integration.agent.internal.RumConstants
import com.splunk.rum.integration.agent.internal.session.ISplunkSessionManager
import io.opentelemetry.context.Context
import io.opentelemetry.sdk.logs.LogRecordProcessor
import io.opentelemetry.sdk.logs.ReadWriteLogRecord

class SessionActivityLogProcessor(private val sessionManager: ISplunkSessionManager) : LogRecordProcessor {
    override fun onEmit(context: Context, logRecord: ReadWriteLogRecord) {
        val data = logRecord.toLogRecordData()
        if (data.instrumentationScopeInfo.name == GlobalRumConstants.SESSION_REPLAY_INSTRUMENTATION_SCOPE_NAME) {
            if (sessionManager.allowBackgroundSessionCreation) sessionManager.trackSessionActivity()
            return
        }

        val attributes = data.attributes
        val isRumLog = data.instrumentationScopeInfo.name == GlobalRumConstants.RUM_TRACER_NAME
        val eventName = attributes.get(LOG_EVENT_NAME_KEY)
        val isSessionStart = isRumLog && eventName == RumConstants.SESSION_START_EVENT_NAME
        val isAssignedLifecycle = isRumLog && eventName == GlobalRumConstants.APP_LIFECYCLE_EVENT_NAME &&
            attributes.get(SdkAssignedSession.LIFECYCLE_LOG_KEY) == true
        val captured = context.get(SdkAssignedSession.CONTEXT_KEY) ?: if (isAssignedLifecycle) {
            attributes.get(SESSION_ID_KEY)?.let { SdkAssignedSession(it, attributes.get(PREVIOUS_SESSION_ID_KEY)) }
        } else {
            null
        }
        val assigned = when {
            captured != null -> captured
            isSessionStart -> sessionManager.currentStartupSession()
            else -> sessionManager.captureSessionAndTrackActivity()
        }
        if (!isSessionStart) captured?.id?.let(sessionManager::trackSessionActivity)
        // An empty ID lets conversion distinguish a sessionless log from one without a capture marker.
        logRecord.setAttribute(SdkAssignedSession.CAPTURED_LOG_ID_KEY, assigned?.id.orEmpty())
        logRecord.setAttribute(SdkAssignedSession.CAPTURED_LOG_PREVIOUS_ID_KEY, assigned?.previousId.orEmpty())
    }
}
