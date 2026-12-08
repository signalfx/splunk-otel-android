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

package com.splunk.rum.agent.common.otel.span

import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.ReadableSpan
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor
import io.opentelemetry.sdk.trace.export.SpanExporter
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CrashSpanGateTest {

    private val exported = CopyOnWriteArrayList<SpanData>()

    // With the long delay, the batch span processor exports only when flushed or shut down.
    private val gate = CrashSpanGate(
        BatchSpanProcessor.builder(RecordingSpanExporter(exported))
            .setScheduleDelay(1, TimeUnit.HOURS)
            .build()
    )
    private val tracerProvider = SdkTracerProvider.builder().addSpanProcessor(gate).build()
    private val tracer = tracerProvider.get("test")

    @After
    fun tearDown() {
        tracerProvider.shutdown().join(5, TimeUnit.SECONDS)
    }

    @Test
    fun `spans that are not claimed are exported`() {
        tracer.spanBuilder("regular").startSpan().end()

        flush()

        assertEquals(listOf("regular"), exportedNames())
    }

    @Test
    fun `a claimed span is not exported while other spans still are`() {
        val crash = tracer.spanBuilder("crash").startSpan()
        gate.claim(crash as ReadableSpan)

        tracer.spanBuilder("regular").startSpan().end()
        crash.end()
        flush()

        assertEquals(listOf("regular"), exportedNames())
    }

    @Test
    fun `a claimed span that is handed back is exported once`() {
        val crash = tracer.spanBuilder("crash").startSpan()
        gate.claim(crash as ReadableSpan)
        crash.end()
        gate.release(crash)

        gate.handBack(crash)
        flush()

        val exportedSpan = exported.single()
        assertEquals("crash", exportedSpan.name)
        assertTrue(exportedSpan.hasEnded())
    }

    @Test
    fun `a released claim no longer keeps the span out of the batch`() {
        val span = tracer.spanBuilder("released").startSpan()
        gate.claim(span as ReadableSpan)
        gate.release(span)

        span.end()
        flush()

        assertEquals(listOf("released"), exportedNames())
    }

    @Test
    fun `shutting down exports spans still waiting in the batch`() {
        tracer.spanBuilder("pending").startSpan().end()

        tracerProvider.shutdown().join(5, TimeUnit.SECONDS)

        assertEquals(listOf("pending"), exportedNames())
    }

    private fun flush() {
        tracerProvider.forceFlush().join(5, TimeUnit.SECONDS)
    }

    private fun exportedNames(): List<String> = exported.map { it.name }

    private class RecordingSpanExporter(private val spans: MutableList<SpanData>) : SpanExporter {

        override fun export(spans: MutableCollection<SpanData>): CompletableResultCode {
            this.spans += spans
            return CompletableResultCode.ofSuccess()
        }

        override fun flush(): CompletableResultCode = CompletableResultCode.ofSuccess()

        override fun shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()
    }
}
