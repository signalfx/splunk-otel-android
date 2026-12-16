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

import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants
import com.splunk.rum.common.logger.Logger
import com.splunk.rum.integration.agent.internal.RumConstants
import com.splunk.rum.integration.agent.internal.session.ISplunkSessionManager
import io.opentelemetry.context.Context
import io.opentelemetry.sdk.logs.LogRecordProcessor
import io.opentelemetry.sdk.logs.ReadWriteLogRecord

class SessionReplaySessionIdLogProcessor(
    private val sessionManager: ISplunkSessionManager,
    private val onSessionSignal: (String) -> Unit = { _ -> }
) : LogRecordProcessor {
    override fun onEmit(context: Context, logRecord: ReadWriteLogRecord) {
        val logRecordData = logRecord.toLogRecordData()
        if (logRecordData.instrumentationScopeInfo.name ==
            GlobalRumConstants.SESSION_REPLAY_INSTRUMENTATION_SCOPE_NAME
        ) {
            val timestamp = logRecordData.timestampEpochNanos / 1_000_000
            val id = sessionManager.sessionId(timestamp)

            if (id == null) {
                Logger.w(TAG, "onEmit() - No session found for session replay record at $timestamp")
                return
            }

            logRecord.setAttribute(GlobalRumConstants.SESSION_ID_KEY, id)
                .setAttribute(RumConstants.SESSION_RUM_ID_KEY, id)
                .setAttribute(RumConstants.SCRIPT_INSTANCE_KEY, id.take(SCRIPT_ID_LENGTH))
            onSessionSignal(id)
        }
    }

    private companion object {
        const val TAG = "SessionReplaySessionIdLogProcessor"
        const val SCRIPT_ID_LENGTH = 16
    }
}
