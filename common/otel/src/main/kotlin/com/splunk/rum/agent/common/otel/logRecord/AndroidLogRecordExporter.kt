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

package com.splunk.rum.agent.common.otel.logRecord

import com.splunk.rum.agent.common.otel.RumConstants
import com.splunk.rum.agent.common.otel.SplunkOpenTelemetrySdk
import com.splunk.rum.agent.common.otel.extensions.createZeroLengthSpan
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants
import com.splunk.rum.agent.common.otel.internal.SdkAssignedSession
import com.splunk.rum.agent.common.otel.internal.SessionReplayLogSession
import com.splunk.rum.agent.common.otel.internal.withAppInstallationId
import com.splunk.rum.agent.common.otel.span.CrashSpanGate
import com.splunk.rum.agent.common.storage.IAgentStorage
import com.splunk.rum.common.job.IJobManager
import com.splunk.rum.common.job.JobIdStorage
import com.splunk.rum.common.job.JobResult
import com.splunk.rum.common.logger.Logger
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.common.Value
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanBuilder
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.context.Context
import io.opentelemetry.exporter.internal.otlp.logs.LogsRequestMarshaler
import io.opentelemetry.exporter.internal.otlp.traces.TraceRequestMarshaler
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.logs.data.LogRecordData
import io.opentelemetry.sdk.logs.data.internal.ExtendedLogRecordData
import io.opentelemetry.sdk.logs.export.LogRecordExporter
import io.opentelemetry.sdk.trace.ReadableSpan
import io.opentelemetry.sdk.trace.data.SpanData
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * This Exporter is added to Otel by default, it handles the offline/persistance.
 *
 * @param crashSpanGate keeps crash spans, which this exporter writes to storage itself, out of the batch span
 * processor. Without it, the batch span processor can export a second copy of a crash span.
 * @param dropTelemetryWithoutSession true when background session creation is disabled. A log that was not assigned
 * a session is then skipped here, instead of being turned into a span that would be dropped later. That includes a
 * log whose session assignment the SDK can't verify (see [SdkAssignedSession]).
 */
internal class AndroidLogRecordExporter(
    private val agentStorage: IAgentStorage,
    private val jobManager: IJobManager,
    private val jobIdStorage: JobIdStorage,
    private val crashSpanGate: CrashSpanGate? = null,
    private val spanInterceptor: ((SpanData) -> SpanData?)? = null,
    private val dropTelemetryWithoutSession: Boolean = false
) : LogRecordExporter {

    override fun export(logs: MutableCollection<LogRecordData>): CompletableResultCode {
        val sessionReplayLogs = logs.mapNotNull { log ->
            if (log.instrumentationScopeInfo.name != GlobalRumConstants.SESSION_REPLAY_INSTRUMENTATION_SCOPE_NAME) {
                return@mapNotNull null
            }
            val id = log.attributes.get(SessionReplayLogSession.VALIDATED_ID)
            if (id.isNullOrEmpty() || log.attributes.get(GlobalRumConstants.SESSION_ID_KEY) != id) {
                return@mapNotNull null
            }
            val attributes = log.attributes.toBuilder().remove(SessionReplayLogSession.VALIDATED_ID).build()
            val extended = log as? ExtendedLogRecordData
            // Kotlin delegation does not forward Java default methods, so getBodyValue() must be overridden.
            // The default converts the body to a string, which turns the recording bytes into base64 text.
            if (extended == null) {
                object : LogRecordData by log {
                    override fun getAttributes(): Attributes = attributes
                    override fun getTotalAttributeCount(): Int = log.totalAttributeCount - 1
                    override fun getBodyValue(): Value<*>? = log.bodyValue
                }
            } else {
                object : ExtendedLogRecordData by extended {
                    override fun getAttributes(): Attributes = attributes
                    override fun getTotalAttributeCount(): Int = log.totalAttributeCount - 1
                    override fun getBodyValue(): Value<*>? = log.bodyValue
                }
            }
        }
        val generalLogs =
            logs.filter {
                it.instrumentationScopeInfo.name !=
                    GlobalRumConstants.SESSION_REPLAY_INSTRUMENTATION_SCOPE_NAME
            }

        // We need special handling of Session Replay data because of the current state of the backend implementation.
        if (sessionReplayLogs.isNotEmpty()) {
            val exportRequest = LogsRequestMarshaler.create(sessionReplayLogs)
            val id = UUID.randomUUID().toString()

            // Save data to our storage.
            ByteArrayOutputStream().use {
                exportRequest.writeBinaryTo(it)
                agentStorage.writeOtelSessionReplayData(id, it.toByteArray())
            }

            val config = agentStorage.readEndpointConfig()

            if (config?.sessionReplayBaseUrl == null) {
                agentStorage.addBufferedSessionReplayId(id)
            } else {
                // Schedule immediate upload and flush any buffered session replay
                jobManager.scheduleJob(UploadSessionReplayData(id, jobIdStorage))
                flushBufferedSessionReplayIds()
            }
        }

        generalLogs.forEach { log ->
            /**
             * Determines the name of the span to be created from the log record.
             *
             * The resolution order is as follows:
             * 1. Use the `eventName` property from `ExtendedLogRecordData` if available.
             * 2. Otherwise, fall back to the [GlobalRumConstants.LOG_EVENT_NAME_KEY] attribute in the log's attributes.
             * 3. If neither is present, default to the name [GlobalRumConstants.DEFAULT_LOG_EVENT_NAME].
             *
             * This ensures that the span always has a meaningful or fallback name, even when
             * the source log record lacks explicit naming metadata.
             */
            val spanName = (log as ExtendedLogRecordData).eventName
                ?: log.attributes.get(GlobalRumConstants.LOG_EVENT_NAME_KEY)
                ?: RumConstants.DEFAULT_LOG_EVENT_NAME
            // LIFECYCLE_LOG_KEY marks a lifecycle log whose session the SDK assigned. Pass that
            // session to the span instead of the current one. The key is internal and dropped below.
            val startupSession = if (spanName == GlobalRumConstants.APP_LIFECYCLE_EVENT_NAME &&
                log.instrumentationScopeInfo.name == GlobalRumConstants.RUM_TRACER_NAME &&
                log.attributes.get(SdkAssignedSession.LIFECYCLE_LOG_KEY) == true
            ) {
                log.attributes.get(GlobalRumConstants.SESSION_ID_KEY)?.let {
                    SdkAssignedSession(it, log.attributes.get(GlobalRumConstants.PREVIOUS_SESSION_ID_KEY))
                }
            } else {
                null
            }
            // The session the SDK assigned when the log was recorded, from the internal session attributes.
            val assignedId = log.attributes.get(SdkAssignedSession.CAPTURED_LOG_ID_KEY)
            val assignedPreviousId = log.attributes.get(SdkAssignedSession.CAPTURED_LOG_PREVIOUS_ID_KEY)
            val assignment = startupSession ?: if (dropTelemetryWithoutSession) {
                SdkAssignedSession.resolveSessionAssignment(assignedId, assignedPreviousId)
            } else {
                assignedId?.takeIf { it.isNotEmpty() }?.let {
                    SdkAssignedSession(it, assignedPreviousId?.takeIf(String::isNotEmpty))
                }
            }
            // With background session creation disabled, a log without a session would only be dropped after it
            // becomes a span, so skip it now. Crash logs take this path too.
            if (dropTelemetryWithoutSession && assignment == null) {
                if (SdkAssignedSession.isSessionAssignmentMissing(assignedId, assignedPreviousId)) {
                    SdkAssignedSession.warnUnverifiedAssignmentDropped(
                        kind = "log",
                        name = spanName,
                        exceededAttributeLimit = log.totalAttributeCount > log.attributes.size()
                    )
                }
                return@forEach
            }

            // Tell the new span which session to use. SessionIdSpanProcessor reads this when the span starts.
            val parentContext = Context.current().let { context ->
                when {
                    // Use the log's session, even if that session ended before this export.
                    assignment != null -> context.with(SdkAssignedSession.CONTEXT_KEY, assignment)
                    // The log was recorded while no session was active, so the span must not get the current
                    // session either. Only possible with background session creation enabled.
                    assignedId != null -> context.with(SdkAssignedSession.NO_SESSION_CONTEXT_KEY, true)
                    // The log has no internal session attributes, so the span gets the current session as usual.
                    else -> context
                }
            }
            val activeSpan = Span.fromContextOrNull(parentContext)

            // traceId and spanId should be inside the context already from global OTel instance
            val spanBuilder = SplunkOpenTelemetrySdk.instance!!.sdkTracerProvider.get(
                GlobalRumConstants.RUM_TRACER_NAME
            )
                .spanBuilder(spanName)
                .setSpanKind(SpanKind.INTERNAL)
                .setParent(parentContext)
                .setStartTimestamp(log.timestampEpochNanos, TimeUnit.NANOSECONDS)

            if (activeSpan != null && activeSpan.spanContext.isValid) {
                spanBuilder.setParent(parentContext)
            }

            try {
                if (log.bodyValue != null) {
                    spanBuilder.setAttribute(RumConstants.LOG_BODY_ATTRIBUTE, log.bodyValue.toString())
                }

                log.attributes.asMap().forEach attrs@{ (key, value) ->
                    if (key.key == GlobalRumConstants.LOG_EVENT_NAME_KEY.key ||
                        key == SdkAssignedSession.LIFECYCLE_LOG_KEY ||
                        key == SdkAssignedSession.CAPTURED_LOG_ID_KEY ||
                        key == SdkAssignedSession.CAPTURED_LOG_PREVIOUS_ID_KEY ||
                        (
                            assignment != null &&
                                (
                                    key == GlobalRumConstants.SESSION_ID_KEY ||
                                        key == GlobalRumConstants.PREVIOUS_SESSION_ID_KEY
                                    )
                            )
                    ) {
                        return@attrs
                    }

                    when (value) {
                        is String -> spanBuilder.setAttribute(key.key, value)
                        is Long -> spanBuilder.setAttribute(key.key, value)
                        is Double -> spanBuilder.setAttribute(key.key, value)
                        is Boolean -> spanBuilder.setAttribute(key.key, value)
                        is List<*> -> {
                            val listValue = value.joinToString(",") { it.toString() }
                            spanBuilder.setAttribute(key.key, listValue)
                        }
                        else -> spanBuilder.setAttribute(key.key, value.toString())
                    }
                }
            } finally {
                val effectiveTimestamp = log.timestampEpochNanos.takeIf { it != 0L }
                    ?: log.observedTimestampEpochNanos

                if (log.instrumentationScopeInfo.name == RumConstants.CRASH_INSTRUMENTATION_SCOPE_NAME) {
                    exportCrashSpan(spanBuilder, effectiveTimestamp)
                } else {
                    spanBuilder.createZeroLengthSpan(effectiveTimestamp, TimeUnit.NANOSECONDS)
                }
            }
        }

        return CompletableResultCode.ofSuccess()
    }

    override fun flush(): CompletableResultCode {
        val config = agentStorage.readEndpointConfig()
        if (config?.sessionReplayBaseUrl != null) {
            flushBufferedSessionReplayIds()
        }
        return CompletableResultCode.ofSuccess()
    }

    override fun shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()

    /**
     * Ends the crash span and writes it straight to storage, because the process is about to die.
     *
     * The span is claimed while it ends, so the batch span processor does not export a second copy if the process
     * lives until the processor's next scheduled export.
     */
    private fun exportCrashSpan(spanBuilder: SpanBuilder, timestamp: Long) {
        val span = spanBuilder.setStartTimestamp(timestamp, TimeUnit.NANOSECONDS).startSpan()
        val crashSpan = span as? ReadableSpan

        crashSpan?.let { crashSpanGate?.claim(it) }
        try {
            span.end(timestamp, TimeUnit.NANOSECONDS)
        } finally {
            crashSpan?.let { crashSpanGate?.release(it) }
        }

        if (crashSpan != null) {
            storeCrashSpan(crashSpan)
        }
    }

    /**
     * Writes the ended crash span to storage, for upload on the next app start. A span the interceptor rejects is
     * dropped. A span that cannot be written goes to the batch span processor instead, which is flushed right away.
     */
    private fun storeCrashSpan(span: ReadableSpan) {
        val crashSpanId = UUID.randomUUID().toString()
        val written = try {
            val acceptedSpan = interceptCrashSpan(span.toSpanData().withAppInstallationId(agentStorage)) ?: return
            val payload = ByteArrayOutputStream().use {
                TraceRequestMarshaler.create(listOf(acceptedSpan)).writeBinaryTo(it)
                it.toByteArray()
            }
            agentStorage.writeOtelSpanData(crashSpanId, payload)
        } catch (e: Exception) {
            Logger.e(TAG, "Failed to write crash span", e)
            false
        }

        if (written) {
            // The payload is on disk and is uploaded on the next app start even if buffering its id fails, so a
            // failure from here on must not hand the span back to the batch span processor.
            agentStorage.addBufferedSpanId(crashSpanId)
        } else {
            Logger.w(TAG, "Crash span not written; exporting it through the batch span processor")
            crashSpanGate?.handBack(span)
            SplunkOpenTelemetrySdk.instance?.sdkTracerProvider?.forceFlush()?.join(5, TimeUnit.SECONDS)
        }
    }

    private fun interceptCrashSpan(span: SpanData): SpanData? = try {
        if (spanInterceptor == null) span else spanInterceptor.invoke(span)
    } catch (e: Throwable) {
        Logger.e(TAG, "Crash span interceptor failed; dropping the crash span", e)
        null
    }

    private fun flushBufferedSessionReplayIds() {
        val bufferedIds = agentStorage.getBufferedSessionReplayIds()
        val failedIds = bufferedIds.filter { id ->
            val result = jobManager.scheduleJob(UploadSessionReplayData(id, jobIdStorage))
            when (result) {
                is JobResult.Failure -> true
                JobResult.Success -> false
            }
        }
        agentStorage.setBufferedSessionReplayIds(failedIds)
    }

    private companion object {
        private const val TAG = "AndroidLogRecordExporter"
    }
}
