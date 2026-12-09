/*
 * Copyright 2024 Splunk Inc.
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

package com.splunk.rum.agent.common.otel

import android.app.Application
import com.splunk.rum.agent.common.otel.internal.AppInstallationIdResource
import com.splunk.rum.agent.common.otel.logRecord.AndroidLogRecordExporter
import com.splunk.rum.agent.common.otel.span.AndroidSpanExporter
import com.splunk.rum.agent.common.otel.span.CrashSpanGate
import com.splunk.rum.agent.common.otel.span.SpanInterceptorExporter
import com.splunk.rum.agent.common.storage.IAgentStorage
import com.splunk.rum.common.job.JobIdStorage
import com.splunk.rum.common.job.JobManager
import io.opentelemetry.api.baggage.propagation.W3CBaggagePropagator
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator
import io.opentelemetry.context.propagation.ContextPropagators
import io.opentelemetry.context.propagation.TextMapPropagator
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.logs.LogLimits
import io.opentelemetry.sdk.logs.LogRecordProcessor
import io.opentelemetry.sdk.logs.SdkLoggerProvider
import io.opentelemetry.sdk.logs.export.BatchLogRecordProcessor
import io.opentelemetry.sdk.resources.Resource
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.SpanLimits
import io.opentelemetry.sdk.trace.SpanProcessor
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor

class OpenTelemetryInitializer(
    application: Application,
    agentStorage: IAgentStorage,
    spanInterceptor: ((SpanData) -> SpanData?)? = null,
    private val requireCapturedLogSession: Boolean = false
) {
    private var resource: Resource

    private val spanProcessors: MutableList<SpanProcessor> = mutableListOf()
    private val logRecordProcessors: MutableList<LogRecordProcessor> = mutableListOf()
    private val batchLogRecordProcessor: LogRecordProcessor

    init {
        val jobManager = JobManager.attach(application)
        val jobIdStorage = JobIdStorage.init(application, isEncrypted = false)

        resource = Resource.empty()

        val spanExporter = SpanInterceptorExporter(
            AndroidSpanExporter(
                agentStorage = agentStorage,
                jobManager = jobManager,
                jobIdStorage = jobIdStorage
            ),
            spanInterceptor,
            agentStorage
        )

        // Crash spans are written to storage by AndroidLogRecordExporter, so the gate keeps them out of the batch.
        val crashSpanGate = CrashSpanGate(BatchSpanProcessor.builder(spanExporter).build())
        spanProcessors += crashSpanGate

        batchLogRecordProcessor = BatchLogRecordProcessor.builder(
            AndroidLogRecordExporter(
                agentStorage = agentStorage,
                jobManager = jobManager,
                jobIdStorage = jobIdStorage,
                crashSpanGate = crashSpanGate,
                spanInterceptor = spanInterceptor,
                requireCapturedLogSession = requireCapturedLogSession
            )
        ).build()
    }

    fun build(global: Boolean = false): OpenTelemetrySdk {
        val instance = OpenTelemetrySdk.builder()
            .setTracerProvider(createTracerProvider())
            .setLoggerProvider(createLoggerProvider())
            .setPropagators(createPropagators())

        val sdk = if (global) instance.buildAndRegisterGlobal() else instance.build()

        SplunkOpenTelemetrySdk.instance = sdk

        return sdk
    }

    fun addSpanProcessor(spanProcessor: SpanProcessor): OpenTelemetryInitializer {
        spanProcessors += spanProcessor
        return this
    }

    fun addLogRecordProcessor(logRecordProcessor: LogRecordProcessor): OpenTelemetryInitializer {
        logRecordProcessors += logRecordProcessor
        return this
    }

    fun joinResources(resource: Resource): OpenTelemetryInitializer {
        this.resource = this.resource.merge(resource)
        return this
    }

    private fun createTracerProvider(): SdkTracerProvider {
        val builder = SdkTracerProvider.builder()
            .setResource(resource)

        if (requireCapturedLogSession) {
            builder.setSpanLimits(
                SpanLimits.getDefault().toBuilder()
                    .setMaxNumberOfAttributes(SpanLimits.getDefault().maxNumberOfAttributes + SESSION_ATTRIBUTE_RESERVE)
                    .build()
            )
        }

        spanProcessors.forEach { builder.addSpanProcessor(it) }

        return builder.build()
    }

    private fun createLoggerProvider(): SdkLoggerProvider {
        val builder = SdkLoggerProvider.builder()
            .setResource(AppInstallationIdResource.remove(resource))

        if (requireCapturedLogSession) {
            val logLimits = LogLimits.getDefault().toBuilder()
                .setMaxNumberOfAttributes(LogLimits.getDefault().maxNumberOfAttributes + SESSION_ATTRIBUTE_RESERVE)
                .build()
            builder.setLogLimits { logLimits }
        }

        logRecordProcessors.forEach { builder.addLogRecordProcessor(it) }

        builder.addLogRecordProcessor(batchLogRecordProcessor)
        return builder.build()
    }

    private fun createPropagators(): ContextPropagators {
        val propagator = TextMapPropagator.composite(
            W3CTraceContextPropagator.getInstance(),
            W3CBaggagePropagator.getInstance()
        )
        return ContextPropagators.create(propagator)
    }

    private companion object {
        /**
         * Extra attribute room for the session ID, previous session ID, and two internal capture markers that the
         * SDK adds after the app's own attributes when background session creation is disabled. Without it, a
         * signal near the default limit keeps `session.id` but loses its capture marker and is discarded.
         */
        const val SESSION_ATTRIBUTE_RESERVE = 4
    }
}
