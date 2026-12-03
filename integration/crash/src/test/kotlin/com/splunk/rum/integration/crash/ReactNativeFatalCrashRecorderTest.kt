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

package com.splunk.rum.integration.crash

import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import io.opentelemetry.sdk.trace.export.SpanExporter
import java.util.concurrent.Executor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReactNativeFatalCrashRecorderTest {

    @Test
    fun `unconfirmed persistence returns false and leaves suppression unarmed`() {
        val provider = SdkTracerProvider.builder().build()
        val marker = ReactNativeFatalCrashMarker { 100L }
        var persistenceAttempted = false
        try {
            val recorder = ReactNativeFatalCrashRecorder(
                tracer = { provider.get("test") },
                sessionId = { "current-session" },
                persistence = FatalCrashPersistence { span, _ ->
                    persistenceAttempted = true
                    span.end()
                    false
                },
                marker = marker,
                isActive = { true },
                elapsedRealtime = { 100L },
                worker = Executor(Runnable::run)
            )

            assertFalse(recorder.record("TypeError", "boom", "at App", Attributes.empty(), 2_100L))
            assertTrue(persistenceAttempted)
            assertNotNull(marker.begin())
        } finally {
            provider.close()
        }
    }

    @Test
    fun `records the exact JS span and succeeds without a marker when native capture is off`() {
        val exported = mutableListOf<SpanData>()
        val exporter = object : SpanExporter {
            override fun export(spans: MutableCollection<SpanData>): CompletableResultCode {
                exported.addAll(spans)
                return CompletableResultCode.ofSuccess()
            }

            override fun flush() = CompletableResultCode.ofSuccess()
            override fun shutdown() = CompletableResultCode.ofSuccess()
        }
        val provider = SdkTracerProvider.builder()
            .addSpanProcessor(SimpleSpanProcessor.create(exporter))
            .build()
        try {
            val recorder = ReactNativeFatalCrashRecorder(
                tracer = { provider.get("test") },
                sessionId = { "current-session" },
                persistence = FatalCrashPersistence { span, _ ->
                    val identity = span.spanContext
                    span.end()
                    exported.single().spanContext == identity
                },
                marker = null,
                isActive = { true },
                elapsedRealtime = { 100L },
                worker = Executor(Runnable::run)
            )
            val callerAttributes = Attributes.builder()
                .put("error", false)
                .put("component", "caller-component")
                .put("error.source", "globalHandler")
                .put("exception.stacktrace", "wrong stack")
                .put("session.id", "caller-session")
                .put("crash.rumSessionId", "caller-session")
                .build()
            val rawStack = "TypeError: boom\n    at App (index.android.bundle:1:42)"

            assertTrue(recorder.record("TypeError", "boom", rawStack, callerAttributes, 2_100L))

            val span = exported.single()
            val attributes = span.attributes
            assertEquals("SplunkCrashReport", span.name)
            assertEquals("crash", attributes.get(AttributeKey.stringKey("component")))
            assertEquals("true", attributes.get(AttributeKey.stringKey("error")))
            assertNull(attributes.get(AttributeKey.booleanKey("error")))
            assertEquals("TypeError", attributes.get(AttributeKey.stringKey("exception.type")))
            assertEquals("boom", attributes.get(AttributeKey.stringKey("exception.message")))
            assertEquals(rawStack, attributes.get(AttributeKey.stringKey("exception.stacktrace")))
            assertEquals("globalHandler", attributes.get(AttributeKey.stringKey("error.source")))
            assertEquals("current-session", attributes.get(AttributeKey.stringKey("session.id")))
            assertEquals("current-session", attributes.get(AttributeKey.stringKey("crash.rumSessionId")))
        } finally {
            provider.close()
        }
    }
}
