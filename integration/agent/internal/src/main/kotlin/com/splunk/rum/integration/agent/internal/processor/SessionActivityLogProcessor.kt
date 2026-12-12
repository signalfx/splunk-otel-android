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

/**
 * Gives each log its session at the moment it is recorded, and counts the log as activity in that session.
 *
 * Most logs are turned into spans later, in batches, and by then the session may have changed or ended. So the
 * session is decided here and stored on the log in internal session attributes (see [SdkAssignedSession]). The log
 * exporter reads them when it turns the log into a span. A log recorded while no session was active gets empty
 * values, and with background session creation disabled it is never uploaded.
 *
 * How the session is chosen:
 * 1. If the SDK already decided the log's session, for example for an app lifecycle log, that session is used.
 * 2. `session.start` uses the current session but does not count as activity, because it is not something the
 *    user did.
 * 3. Any other log uses the current session. Reading it and recording the activity happen in one step, so the
 *    activity cannot land on a session that ended in between.
 *
 * In case 1, activity is recorded only if that session is still the current one, so a log that arrives late cannot
 * keep a newer session alive. Session replay logs handle their session elsewhere. Here they only count as activity,
 * and only when background session creation is enabled.
 */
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
        val alreadyAssigned = context.get(SdkAssignedSession.CONTEXT_KEY) ?: if (isAssignedLifecycle) {
            attributes.get(SESSION_ID_KEY)?.let { SdkAssignedSession(it, attributes.get(PREVIOUS_SESSION_ID_KEY)) }
        } else {
            null
        }
        val session = when {
            alreadyAssigned != null -> alreadyAssigned
            isSessionStart -> sessionManager.currentStartupSession()
            else -> sessionManager.captureSessionAndTrackActivity()
        }
        if (!isSessionStart) alreadyAssigned?.id?.let(sessionManager::trackSessionActivity)
        // Always write both values. An empty value means "no session". A missing value means the SDK can't verify
        // the assignment (see SdkAssignedSession.resolveSessionAssignment).
        logRecord.setAttribute(SdkAssignedSession.CAPTURED_LOG_ID_KEY, session?.id.orEmpty())
        logRecord.setAttribute(SdkAssignedSession.CAPTURED_LOG_PREVIOUS_ID_KEY, session?.previousId.orEmpty())
    }
}
