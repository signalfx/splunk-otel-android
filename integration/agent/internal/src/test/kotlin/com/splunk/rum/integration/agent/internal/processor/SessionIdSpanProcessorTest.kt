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

import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.APP_START_SPAN_NAME
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.PREVIOUS_SESSION_ID_KEY
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.RUM_TRACER_NAME
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.SESSION_ID_KEY
import com.splunk.rum.integration.agent.common.attributes.MutableAttributes
import com.splunk.rum.integration.agent.internal.RumConstants
import com.splunk.rum.integration.agent.internal.session.ISplunkSessionManager
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.context.Context
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.ReadWriteSpan
import io.opentelemetry.sdk.trace.ReadableSpan
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import io.opentelemetry.sdk.trace.export.SpanExporter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.mockito.Mockito.clearInvocations
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`

class SessionIdSpanProcessorTest {

    private val sessionManager = mock(ISplunkSessionManager::class.java)
    private val processor = SessionIdSpanProcessor(sessionManager)

    @Test
    fun `preserves the captured previous session id on session start`() {
        val span = mockSpan(
            Attributes.of(
                SESSION_ID_KEY,
                "session-a",
                PREVIOUS_SESSION_ID_KEY,
                "session-before"
            )
        )
        `when`(span.name).thenReturn(RumConstants.SESSION_START_EVENT_NAME)
        `when`(sessionManager.previousSessionId).thenReturn("session-a")

        processor.onStart(Context.root(), span)

        verify(span, never()).setAttribute(PREVIOUS_SESSION_ID_KEY, "session-a")
    }

    @Test
    fun `adds the current previous session id when the span has none`() {
        val span = mockSpan(Attributes.of(SESSION_ID_KEY, "session-a"))
        `when`(sessionManager.previousSessionId).thenReturn("session-before")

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
        `when`(sessionManager.previousSessionId).thenReturn("session-before")

        processor.onStart(Context.root(), span)

        verify(span).setAttribute(PREVIOUS_SESSION_ID_KEY, "session-before")
    }

    @Test
    fun `installation retains its AppStart session when the manager has rotated`() {
        `when`(sessionManager.sessionId).thenReturn("session-a")
        `when`(sessionManager.previousSessionId).thenReturn("session-before")

        withSdk { provider, exported ->
            val tracer = provider.get(RUM_TRACER_NAME)
            val parent = tracer.spanBuilder(APP_START_SPAN_NAME).setNoParent().startSpan()
            `when`(sessionManager.sessionId).thenReturn("session-b")
            `when`(sessionManager.previousSessionId).thenReturn("session-a")
            clearInvocations(sessionManager)

            val child = tracer.spanBuilder(INSTALL_SPAN_NAME)
                .setParent(Context.root().with(parent))
                .startSpan()
            child.end()
            parent.end()

            val installation = exported.single { it.name == INSTALL_SPAN_NAME }
            assertEquals("session-a", installation.attributes.get(SESSION_ID_KEY))
            assertEquals("session-before", installation.attributes.get(PREVIOUS_SESSION_ID_KEY))
            assertEquals(parent.spanContext.spanId, installation.parentSpanId)
            assertEquals(parent.spanContext.traceId, installation.traceId)
            verifyNoInteractions(sessionManager)
        }
    }

    @Test
    fun `installation preserves absent parent ancestry when global attributes change`() {
        `when`(sessionManager.sessionId).thenReturn("session-a")
        val globalAttributes = MutableAttributes()
        val customKey = AttributeKey.stringKey("custom.attribute")

        withSdk(globalAttributes) { provider, exported ->
            val tracer = provider.get(RUM_TRACER_NAME)
            val parent = tracer.spanBuilder(APP_START_SPAN_NAME).setNoParent().startSpan()
            assertNull((parent as ReadableSpan).attributes.get(PREVIOUS_SESSION_ID_KEY))
            globalAttributes[SESSION_ID_KEY] = "global-session"
            globalAttributes[PREVIOUS_SESSION_ID_KEY] = "global-previous"
            globalAttributes[customKey] = "preserved"
            `when`(sessionManager.sessionId).thenReturn("session-b")
            `when`(sessionManager.previousSessionId).thenReturn("session-a")
            clearInvocations(sessionManager)

            val child = tracer.spanBuilder(INSTALL_SPAN_NAME)
                .setParent(Context.root().with(parent))
                .setAttribute(SESSION_ID_KEY, "customer-session")
                .startSpan()
            child.end()
            parent.end()

            val installation = exported.single { it.name == INSTALL_SPAN_NAME }
            val exportedParent = exported.single { it.name == APP_START_SPAN_NAME }
            assertNull(exportedParent.attributes.get(PREVIOUS_SESSION_ID_KEY))
            assertEquals("session-a", installation.attributes.get(SESSION_ID_KEY))
            assertNull(installation.attributes.get(PREVIOUS_SESSION_ID_KEY))
            assertEquals("preserved", installation.attributes.get(customKey))
            verifyNoInteractions(sessionManager)
        }
    }

    @Test
    fun `deferred installation retains the context of an ended AppStart`() {
        `when`(sessionManager.sessionId).thenReturn("session-a")
        `when`(sessionManager.previousSessionId).thenReturn("session-before")

        withSdk { provider, exported ->
            val tracer = provider.get(RUM_TRACER_NAME)
            val parent = tracer.spanBuilder(APP_START_SPAN_NAME).setNoParent().startSpan()
            parent.end()
            `when`(sessionManager.sessionId).thenReturn("session-b")
            `when`(sessionManager.previousSessionId).thenReturn("session-a")
            clearInvocations(sessionManager)

            tracer.spanBuilder(INSTALL_SPAN_NAME)
                .setParent(Context.root().with(parent))
                .startSpan()
                .end()

            val installation = exported.single { it.name == INSTALL_SPAN_NAME }
            assertEquals("session-a", installation.attributes.get(SESSION_ID_KEY))
            assertEquals("session-before", installation.attributes.get(PREVIOUS_SESSION_ID_KEY))
            assertEquals(parent.spanContext.spanId, installation.parentSpanId)
            assertEquals(parent.spanContext.traceId, installation.traceId)
            verifyNoInteractions(sessionManager)
        }
    }

    @Test
    fun `other span names and instrumentation scopes keep current session attribution`() {
        val cases = listOf(
            listOf(RUM_TRACER_NAME, APP_START_SPAN_NAME, RUM_TRACER_NAME, "custom.operation"),
            listOf(RUM_TRACER_NAME, "custom.parent", RUM_TRACER_NAME, INSTALL_SPAN_NAME),
            listOf("custom-scope", APP_START_SPAN_NAME, RUM_TRACER_NAME, INSTALL_SPAN_NAME),
            listOf(RUM_TRACER_NAME, APP_START_SPAN_NAME, "custom-scope", INSTALL_SPAN_NAME)
        )

        cases.forEach { (parentScope, parentName, childScope, childName) ->
            `when`(sessionManager.sessionId).thenReturn("session-a")
            `when`(sessionManager.previousSessionId).thenReturn("session-before")

            withSdk { provider, exported ->
                val parent = provider.get(parentScope).spanBuilder(parentName).setNoParent().startSpan()
                `when`(sessionManager.sessionId).thenReturn("session-b")
                `when`(sessionManager.previousSessionId).thenReturn("session-a")
                clearInvocations(sessionManager)

                val child = provider.get(childScope).spanBuilder(childName)
                    .setParent(Context.root().with(parent))
                    .startSpan()
                child.end()
                parent.end()

                val exportedChild = exported.single { it.spanId == child.spanContext.spanId }
                val description = "$parentScope/$parentName -> $childScope/$childName"
                assertEquals(description, "session-b", exportedChild.attributes.get(SESSION_ID_KEY))
                assertEquals(description, "session-a", exportedChild.attributes.get(PREVIOUS_SESSION_ID_KEY))
                verify(sessionManager).sessionId
                verify(sessionManager).previousSessionId
            }
        }
    }

    private fun withSdk(
        globalAttributes: Attributes = Attributes.empty(),
        test: (SdkTracerProvider, List<SpanData>) -> Unit
    ) {
        val exported = mutableListOf<SpanData>()
        val exporter = object : SpanExporter {
            override fun export(spans: MutableCollection<SpanData>): CompletableResultCode {
                exported.addAll(spans)
                return CompletableResultCode.ofSuccess()
            }

            override fun flush(): CompletableResultCode = CompletableResultCode.ofSuccess()
            override fun shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()
        }
        val provider = SdkTracerProvider.builder()
            .addSpanProcessor(GlobalAttributeSpanProcessor(globalAttributes))
            .addSpanProcessor(processor)
            .addSpanProcessor(SimpleSpanProcessor.create(exporter))
            .build()
        try {
            test(provider, exported)
        } finally {
            provider.close()
        }
    }

    private fun mockSpan(attributes: Attributes): ReadWriteSpan {
        val span = mock(ReadWriteSpan::class.java)
        `when`(span.attributes).thenReturn(attributes)
        return span
    }

    private companion object {
        const val INSTALL_SPAN_NAME = "SplunkRum.install"
    }
}
