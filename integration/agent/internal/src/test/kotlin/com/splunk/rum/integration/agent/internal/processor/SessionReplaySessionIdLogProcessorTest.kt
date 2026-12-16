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
import com.splunk.rum.integration.agent.internal.RumConstants
import com.splunk.rum.integration.agent.internal.session.SessionStartEmitter
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.logs.Logger
import io.opentelemetry.context.Context
import io.opentelemetry.sdk.common.InstrumentationScopeInfo
import io.opentelemetry.sdk.logs.ReadWriteLogRecord
import io.opentelemetry.sdk.logs.data.LogRecordData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.mockito.Answers.RETURNS_SELF
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoMoreInteractions
import org.mockito.Mockito.`when`

class SessionReplaySessionIdLogProcessorTest {

    @Test
    fun `completes the session attributes of the record and signals its session`() {
        val logRecord = sessionReplayRecord(sessionId = "session-a")
        var signaledSessionId: String? = null
        val processor = SessionReplaySessionIdLogProcessor { signaledSessionId = it }

        processor.onEmit(Context.root(), logRecord)

        verify(logRecord).setAttribute(RumConstants.SESSION_RUM_ID_KEY, "session-a")
        verify(logRecord).setAttribute(RumConstants.SCRIPT_INSTANCE_KEY, "session-a".take(16))
        assertEquals("session-a", signaledSessionId)
    }

    @Test
    fun `failed session start does not interrupt replay log processing`() {
        val logRecord = sessionReplayRecord(sessionId = "session-a")
        val failingLogger = mock(Logger::class.java)
        `when`(failingLogger.logRecordBuilder()).thenThrow(IllegalStateException("simulated failure"))
        val emitter = SessionStartEmitter()
        emitter.attach(failingLogger)
        emitter.onSessionCreated("session-a", previousSessionId = null, timestamp = 1_000L)
        val processor = SessionReplaySessionIdLogProcessor(emitter::emitIfPending)

        processor.onEmit(Context.root(), logRecord)

        verify(logRecord).setAttribute(RumConstants.SESSION_RUM_ID_KEY, "session-a")
        verify(logRecord).setAttribute(RumConstants.SCRIPT_INSTANCE_KEY, "session-a".take(16))
    }

    @Test
    fun `leaves a record without a session untouched`() {
        val logRecord = sessionReplayRecord(sessionId = null)
        var signaledSessionId: String? = null
        val processor = SessionReplaySessionIdLogProcessor { signaledSessionId = it }

        processor.onEmit(Context.root(), logRecord)

        verify(logRecord).toLogRecordData()
        verifyNoMoreInteractions(logRecord)
        assertNull(signaledSessionId)
    }

    private fun sessionReplayRecord(sessionId: String?): ReadWriteLogRecord {
        val logRecord = mock(ReadWriteLogRecord::class.java, RETURNS_SELF)
        val logRecordData = mock(LogRecordData::class.java)
        `when`(logRecordData.instrumentationScopeInfo).thenReturn(
            InstrumentationScopeInfo.builder(GlobalRumConstants.SESSION_REPLAY_INSTRUMENTATION_SCOPE_NAME).build()
        )
        val attributes = sessionId?.let { Attributes.of(GlobalRumConstants.SESSION_ID_KEY, it) } ?: Attributes.empty()
        `when`(logRecordData.attributes).thenReturn(attributes)
        `when`(logRecord.toLogRecordData()).thenReturn(logRecordData)
        return logRecord
    }
}
