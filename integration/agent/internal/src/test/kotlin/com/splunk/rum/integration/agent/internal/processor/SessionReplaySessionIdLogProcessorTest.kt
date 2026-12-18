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
import com.splunk.rum.agent.common.otel.internal.SessionReplayLogSession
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
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoMoreInteractions
import org.mockito.Mockito.`when`

class SessionReplaySessionIdLogProcessorTest {

    @Test
    fun `only signals the session validated when the chunk was captured`() {
        val signaled = mutableListOf<String>()
        val processor = SessionReplaySessionIdLogProcessor { signaled += it }

        processor.onEmit(Context.root(), mockLog("session-a", null))
        processor.onEmit(Context.root(), mockLog("session-b", "session-a"))
        processor.onEmit(Context.root(), mockLog("session-a", "session-a"))

        assertEquals(listOf("session-a"), signaled)
    }

    @Test
    fun `failed session start does not interrupt session replay log processing`() {
        val logger = mock(Logger::class.java)
        `when`(logger.logRecordBuilder()).thenThrow(IllegalStateException("simulated failure"))
        val emitter = SessionStartEmitter()
        emitter.attach(logger)
        emitter.onSessionCreated("session-a", previousSessionId = null, timestamp = 1_000L)

        SessionReplaySessionIdLogProcessor(emitter::emitIfPending)
            .onEmit(Context.root(), mockLog("session-a", "session-a"))

        verify(logger).logRecordBuilder()
    }

    private fun mockLog(sessionId: String, validatedId: String?): ReadWriteLogRecord {
        val record = mock(ReadWriteLogRecord::class.java)
        val data = mock(LogRecordData::class.java)
        val attributes = Attributes.builder()
            .put(GlobalRumConstants.SESSION_ID_KEY, sessionId)
            .apply { validatedId?.let { put(SessionReplayLogSession.VALIDATED_ID, it) } }
            .build()
        `when`(data.attributes).thenReturn(attributes)
        `when`(data.instrumentationScopeInfo)
            .thenReturn(InstrumentationScopeInfo.create(GlobalRumConstants.SESSION_REPLAY_INSTRUMENTATION_SCOPE_NAME))
        `when`(record.toLogRecordData()).thenReturn(data)
        return record
    }

    @Test
    fun `leaves a record without a validated session untouched`() {
        val logRecord = mockLog("unvalidated-session", validatedId = null)
        var signaledSessionId: String? = null
        val processor = SessionReplaySessionIdLogProcessor { signaledSessionId = it }

        processor.onEmit(Context.root(), logRecord)

        verify(logRecord).toLogRecordData()
        verifyNoMoreInteractions(logRecord)
        assertNull(signaledSessionId)
    }
}
