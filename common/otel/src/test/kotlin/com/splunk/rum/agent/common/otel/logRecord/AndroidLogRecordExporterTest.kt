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

package com.splunk.rum.agent.common.otel.logRecord

import com.splunk.rum.agent.common.otel.RumConstants
import com.splunk.rum.agent.common.otel.SplunkOpenTelemetrySdk
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants
import com.splunk.rum.agent.common.otel.internal.SessionReplayLogSession
import com.splunk.rum.agent.common.otel.span.CrashSpanGate
import com.splunk.rum.agent.common.storage.IAgentStorage
import com.splunk.rum.common.job.IJobManager
import com.splunk.rum.common.job.JobIdStorage
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.common.Value
import io.opentelemetry.api.logs.Severity
import io.opentelemetry.exporter.internal.otlp.logs.LogsRequestMarshaler
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.logs.SdkLoggerProvider
import io.opentelemetry.sdk.logs.data.LogRecordData
import io.opentelemetry.sdk.logs.export.LogRecordExporter
import io.opentelemetry.sdk.logs.export.SimpleLogRecordProcessor
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.data.DelegatingSpanData
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor
import io.opentelemetry.sdk.trace.export.SpanExporter
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify

class AndroidLogRecordExporterTest {

    private val batchExported = CopyOnWriteArrayList<SpanData>()
    private lateinit var crashSpanGate: CrashSpanGate
    private lateinit var sdk: OpenTelemetrySdk
    private var previousSdk: OpenTelemetrySdk? = null

    @Before
    fun setUp() {
        previousSdk = SplunkOpenTelemetrySdk.instance
        // Same shape as production: the gate wraps the batch span processor. With the long delay, spans are
        // exported only when the tracer provider is flushed.
        crashSpanGate = CrashSpanGate(
            BatchSpanProcessor.builder(RecordingSpanExporter(batchExported))
                .setScheduleDelay(1, TimeUnit.HOURS)
                .build()
        )
        sdk = OpenTelemetrySdk.builder()
            .setTracerProvider(SdkTracerProvider.builder().addSpanProcessor(crashSpanGate).build())
            .build()
        SplunkOpenTelemetrySdk.instance = sdk
    }

    @After
    fun tearDown() {
        SplunkOpenTelemetrySdk.instance = previousSdk
        sdk.shutdown()
    }

    @Test
    fun `only validated session replay data reaches disk and the marker is removed`() {
        var storedPayload = ByteArray(0)
        val storage = mock(IAgentStorage::class.java)
        doAnswer { invocation ->
            storedPayload = invocation.getArgument(1)
            true
        }.`when`(storage).writeOtelSessionReplayData(anyString(), anyByteArray())
        val exporter = AndroidLogRecordExporter(storage, mock(IJobManager::class.java), mock(JobIdStorage::class.java))
        val log = sessionReplayLog("session-a", "session-a")

        exporter.export(mutableListOf(sessionReplayLog("session-a"), sessionReplayLog("session-b", "session-a")))
        assertArrayEquals(ByteArray(0), storedPayload)

        exporter.export(mutableListOf(log, sessionReplayLog("session-b", "session-a")))

        val expectedPayload = ByteArrayOutputStream().use {
            LogsRequestMarshaler.create(listOf(sessionReplayLog("session-a"))).writeBinaryTo(it)
            it.toByteArray()
        }
        assertArrayEquals(expectedPayload, storedPayload)
    }

    @Test
    fun `session replay bytes body is stored as bytes after the marker is removed`() {
        var storedPayload = ByteArray(0)
        val storage = mock(IAgentStorage::class.java)
        doAnswer { invocation ->
            storedPayload = invocation.getArgument(1)
            true
        }.`when`(storage).writeOtelSessionReplayData(anyString(), anyByteArray())
        val exporter = AndroidLogRecordExporter(storage, mock(IJobManager::class.java), mock(JobIdStorage::class.java))
        val recording = byteArrayOf(0x2d, 0x2d, 0x00, 0x7f, 0xff.toByte())

        exporter.export(mutableListOf(sessionReplayLog("session-a", "session-a", Value.of(recording))))

        val expectedPayload = ByteArrayOutputStream().use {
            LogsRequestMarshaler.create(listOf(sessionReplayLog("session-a", body = Value.of(recording))))
                .writeBinaryTo(it)
            it.toByteArray()
        }
        assertArrayEquals(expectedPayload, storedPayload)
    }

    @Test
    fun `crash payload contains attributes added by the span interceptor`() {
        val storage = mock(IAgentStorage::class.java)
        var storedPayload: ByteArray? = null
        var interceptedSpan: SpanData? = null
        doAnswer { invocation ->
            storedPayload = invocation.getArgument(1)
            true
        }.`when`(storage).writeOtelSpanData(anyString(), anyByteArray())
        val interceptor: (SpanData) -> SpanData = { span ->
            interceptedSpan = span
            object : DelegatingSpanData(span) {
                override fun getAttributes(): Attributes = span.attributes.toBuilder()
                    .put(AttributeKey.stringKey("crash.interceptor.test"), "interceptor-applied")
                    .build()
            }
        }
        val exporter = exporterWithGate(storage, interceptor)

        exporter.export(mutableListOf(crashLog()))

        val completedSpan = checkNotNull(interceptedSpan)
        assertTrue(completedSpan.hasEnded())
        assertEquals(completedSpan.startEpochNanos, completedSpan.endEpochNanos)
        val serialized = String(checkNotNull(storedPayload), Charsets.ISO_8859_1)
        assertTrue(serialized.contains("crash.interceptor.test"))
        assertTrue(serialized.contains("interceptor-applied"))
    }

    @Test
    fun `crash span rejected by the span interceptor is neither stored nor exported`() {
        val storage = mock(IAgentStorage::class.java)
        var interceptedCount = 0
        val exporter = exporterWithGate(storage) {
            interceptedCount++
            null
        }

        exporter.export(mutableListOf(crashLog()))
        endProbeSpan()
        flushSpans()

        assertEquals(1, interceptedCount)
        verify(storage, never()).writeOtelSpanData(anyString(), anyByteArray())
        verify(storage, never()).addBufferedSpanId(anyString())
        assertEquals(listOf(PROBE_SPAN_NAME), batchExportedNames())
    }

    @Test
    fun `crash span is dropped when the span interceptor throws`() {
        for (failure in listOf(IllegalStateException("interceptor failed"), AssertionError("interceptor failed"))) {
            val storage = mock(IAgentStorage::class.java)
            val exporter = exporterWithGate(storage) { throw failure }

            exporter.export(mutableListOf(crashLog()))

            verify(storage, never()).writeOtelSpanData(anyString(), anyByteArray())
            verify(storage, never()).addBufferedSpanId(anyString())
        }
        endProbeSpan()
        flushSpans()

        // Neither crash span reached the batch span processor.
        assertEquals(listOf(PROBE_SPAN_NAME), batchExportedNames())
    }

    @Test
    fun `crash interceptor failure does not prevent storing the next crash record`() {
        val storage = mock(IAgentStorage::class.java)
        doAnswer { true }.`when`(storage).writeOtelSpanData(anyString(), anyByteArray())
        var interceptedCount = 0
        val exporter = exporterWithGate(storage) { span ->
            interceptedCount++
            if (interceptedCount == 1) throw AssertionError("interceptor failed")
            span
        }

        exporter.export(mutableListOf(crashLog(), crashLog()))

        assertEquals(2, interceptedCount)
        verify(storage, times(1)).writeOtelSpanData(anyString(), anyByteArray())
        verify(storage, times(1)).addBufferedSpanId(anyString())
    }

    @Test
    fun `crash span is stored once and not exported again by the batch span processor`() {
        val storage = mock(IAgentStorage::class.java)
        var writtenId: String? = null
        doAnswer { invocation ->
            writtenId = invocation.getArgument(0)
            true
        }.`when`(storage).writeOtelSpanData(anyString(), anyByteArray())

        exporterWithGate(storage).export(mutableListOf(crashLog()))
        endProbeSpan()
        // Stands in for the batch span processor's scheduled export running before the process dies.
        flushSpans()

        verify(storage, times(1)).writeOtelSpanData(anyString(), anyByteArray())
        verify(storage).addBufferedSpanId(checkNotNull(writtenId))
        assertEquals(listOf(PROBE_SPAN_NAME), batchExportedNames())
    }

    @Test
    fun `crash span that storage does not write is exported by the batch span processor`() {
        val storage = mock(IAgentStorage::class.java)
        doAnswer { false }.`when`(storage).writeOtelSpanData(anyString(), anyByteArray())

        exporterWithGate(storage).export(mutableListOf(crashLog()))

        // Exported without a flush from the test: the process is about to die, so the exporter flushes it.
        assertEquals(listOf(CRASH_SPAN_NAME), batchExportedNames())
        verify(storage, never()).addBufferedSpanId(anyString())
    }

    @Test
    fun `crash span whose write throws is exported by the batch span processor`() {
        val storage = mock(IAgentStorage::class.java)
        doThrow(IllegalStateException("disk failure")).`when`(storage).writeOtelSpanData(anyString(), anyByteArray())

        val result = exporterWithGate(storage).export(mutableListOf(crashLog()))

        assertTrue(result.isSuccess)
        assertEquals(listOf(CRASH_SPAN_NAME), batchExportedNames())
        verify(storage, never()).addBufferedSpanId(anyString())
    }

    @Test
    fun `crash span is not handed to the batch span processor once its payload is written`() {
        val storage = mock(IAgentStorage::class.java)
        doAnswer { true }.`when`(storage).writeOtelSpanData(anyString(), anyByteArray())
        doThrow(IllegalStateException("buffering failed")).`when`(storage).addBufferedSpanId(anyString())

        // Only the export path matters here, not whether the buffering failure reaches the caller.
        runCatching { exporterWithGate(storage).export(mutableListOf(crashLog())) }
        endProbeSpan()
        flushSpans()

        // The written payload is uploaded on the next app start, so a batch copy would be a duplicate.
        assertEquals(listOf(PROBE_SPAN_NAME), batchExportedNames())
    }

    @Test
    fun `spans for other logs are still exported by the batch span processor`() {
        val storage = mock(IAgentStorage::class.java)

        exporterWithGate(storage).export(mutableListOf(customEventLog()))
        flushSpans()

        assertEquals(listOf(CUSTOM_EVENT_NAME), batchExportedNames())
        verify(storage, never()).writeOtelSpanData(anyString(), anyByteArray())
    }

    private fun exporterWithGate(
        storage: IAgentStorage,
        spanInterceptor: ((SpanData) -> SpanData?)? = null
    ): AndroidLogRecordExporter = AndroidLogRecordExporter(
        storage,
        mock(IJobManager::class.java),
        mock(JobIdStorage::class.java),
        crashSpanGate,
        spanInterceptor
    )

    private fun endProbeSpan() {
        sdk.getTracer("test").spanBuilder(PROBE_SPAN_NAME).startSpan().end()
    }

    private fun flushSpans() {
        sdk.sdkTracerProvider.forceFlush().join(5, TimeUnit.SECONDS)
    }

    private fun batchExportedNames(): List<String> = batchExported.map { it.name }

    private fun sessionReplayLog(
        sessionId: String,
        validatedId: String? = null,
        body: Value<*> = Value.of("recording")
    ): LogRecordData = captureLog { provider ->
        provider.get(GlobalRumConstants.SESSION_REPLAY_INSTRUMENTATION_SCOPE_NAME)
            .logRecordBuilder()
            .setBody(body)
            .setSeverity(Severity.INFO)
            .setSeverityText("INFO")
            .setTimestamp(123L, TimeUnit.MILLISECONDS)
            .setObservedTimestamp(125L, TimeUnit.MILLISECONDS)
            .setAttribute(AttributeKey.stringKey("event.name"), "session_replay_data")
            .setAttribute(GlobalRumConstants.SESSION_ID_KEY, sessionId)
            .apply { validatedId?.let { setAttribute(SessionReplayLogSession.VALIDATED_ID, it) } }
            .emit()
    }

    private fun crashLog(): LogRecordData = captureLog { provider ->
        provider.get(RumConstants.CRASH_INSTRUMENTATION_SCOPE_NAME)
            .logRecordBuilder()
            .setAttribute(AttributeKey.stringKey("event.name"), CRASH_SPAN_NAME)
            .emit()
    }

    private fun customEventLog(): LogRecordData = captureLog { provider ->
        provider.get("com.splunk.rum.test")
            .logRecordBuilder()
            .setAttribute(AttributeKey.stringKey("event.name"), CUSTOM_EVENT_NAME)
            .emit()
    }

    private fun captureLog(emit: (SdkLoggerProvider) -> Unit): LogRecordData {
        val captured = mutableListOf<LogRecordData>()
        val captureExporter = object : LogRecordExporter {
            override fun export(logs: MutableCollection<LogRecordData>): CompletableResultCode {
                captured.addAll(logs)
                return CompletableResultCode.ofSuccess()
            }

            override fun flush(): CompletableResultCode = CompletableResultCode.ofSuccess()

            override fun shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()
        }
        val provider = SdkLoggerProvider.builder()
            .addLogRecordProcessor(SimpleLogRecordProcessor.create(captureExporter))
            .build()
        emit(provider)
        provider.shutdown()
        return captured.single()
    }

    private fun anyByteArray(): ByteArray {
        any(ByteArray::class.java)
        return ByteArray(0)
    }

    private class RecordingSpanExporter(private val spans: MutableList<SpanData>) : SpanExporter {

        override fun export(spans: MutableCollection<SpanData>): CompletableResultCode {
            this.spans += spans
            return CompletableResultCode.ofSuccess()
        }

        override fun flush(): CompletableResultCode = CompletableResultCode.ofSuccess()

        override fun shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()
    }

    private companion object {
        const val CRASH_SPAN_NAME = "device.crash"
        const val CUSTOM_EVENT_NAME = "custom.event"
        const val PROBE_SPAN_NAME = "probe"
    }
}
