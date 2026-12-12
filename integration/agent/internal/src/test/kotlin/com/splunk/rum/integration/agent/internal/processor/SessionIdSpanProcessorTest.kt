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
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.PREVIOUS_SESSION_ID_KEY
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.SESSION_ID_KEY
import com.splunk.rum.agent.common.otel.internal.SdkAssignedSession
import com.splunk.rum.integration.agent.internal.RumConstants
import com.splunk.rum.integration.agent.internal.session.ISplunkSessionManager
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.context.Context
import io.opentelemetry.sdk.trace.ReadWriteSpan
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

class SessionIdSpanProcessorTest {

    private val sessionManager = mock(ISplunkSessionManager::class.java)
    private val processor = SessionIdSpanProcessor(sessionManager)

    @Before
    fun setUp() {
        `when`(sessionManager.allowBackgroundSessionCreation).thenReturn(true)
    }

    @Test
    fun `does not assign a session ID when none exists`() {
        val span = mockSpan(Attributes.empty())

        processor.onStart(Context.root(), span)

        verify(span, never()).setAttribute(eq(SESSION_ID_KEY), anyString())
    }

    @Test
    fun `preserves the captured previous session id when the session is current`() {
        val span = mockSpan(
            Attributes.of(
                SESSION_ID_KEY,
                "session-a",
                PREVIOUS_SESSION_ID_KEY,
                "session-before"
            )
        )
        `when`(span.name).thenReturn(RumConstants.SESSION_START_EVENT_NAME)
        `when`(sessionManager.currentStartupSession()).thenReturn(SdkAssignedSession("session-a", "session-a"))

        processor.onStart(Context.root(), span)

        verify(span, never()).setAttribute(PREVIOUS_SESSION_ID_KEY, "session-a")
    }

    @Test
    fun `adds the current previous session id when the span has none`() {
        val span = mockSpan(Attributes.of(SESSION_ID_KEY, "session-a"))
        `when`(sessionManager.currentStartupSession()).thenReturn(SdkAssignedSession("session-a", "session-before"))

        processor.onStart(Context.root(), span)

        verify(span).setAttribute(PREVIOUS_SESSION_ID_KEY, "session-before")
    }

    @Test
    fun `overwrites a customer previous session id on ordinary spans`() {
        val span = mockSpan(
            Attributes.of(
                SESSION_ID_KEY,
                "session-a",
                PREVIOUS_SESSION_ID_KEY,
                "customer-value"
            )
        )
        `when`(sessionManager.currentStartupSession()).thenReturn(SdkAssignedSession("session-a", "session-before"))

        processor.onStart(Context.root(), span)

        verify(span).setAttribute(PREVIOUS_SESSION_ID_KEY, "session-before")
    }

    @Test
    fun `keeps a startup span's captured ancestry after its session rotates`() {
        `when`(sessionManager.currentStartupSession()).thenReturn(SdkAssignedSession("session-b", "session-a"))

        val span = mockSpan(Attributes.empty())

        val session = SdkAssignedSession("a", "before-a")
        processor.onStart(Context.root().with(SdkAssignedSession.CONTEXT_KEY, session), span)

        verify(span).setAttribute(SESSION_ID_KEY, "a")
        verify(span).setAttribute(PREVIOUS_SESSION_ID_KEY, "before-a")
        verify(sessionManager, never()).currentStartupSession()
    }

    @Test
    fun `does not invent a predecessor for the first startup session`() {
        `when`(sessionManager.currentStartupSession()).thenReturn(SdkAssignedSession("session-b", "session-a"))

        val span = mockSpan(Attributes.empty())

        processor.onStart(Context.root().with(SdkAssignedSession.CONTEXT_KEY, SdkAssignedSession("a", null)), span)

        verify(span).setAttribute(SESSION_ID_KEY, "a")
        verify(span, never()).setAttribute(eq(PREVIOUS_SESSION_ID_KEY), anyString())
    }

    @Test
    fun `startup name and customer ID do not count as an SDK assignment`() {
        `when`(sessionManager.currentStartupSession()).thenReturn(SdkAssignedSession("session-a", "session-a"))
        for (name in listOf(APP_START_SPAN_NAME, APP_START_INSTALL_SPAN_NAME)) {
            val span = mockSpan(Attributes.of(SESSION_ID_KEY, "custom-session"))
            `when`(span.name).thenReturn(name)
            processor.onStart(Context.root(), span)
            verify(span).setAttribute(PREVIOUS_SESSION_ID_KEY, "session-a")
        }
    }

    private fun mockSpan(attributes: Attributes): ReadWriteSpan {
        val span = mock(ReadWriteSpan::class.java)
        `when`(span.attributes).thenReturn(attributes)
        return span
    }
}
