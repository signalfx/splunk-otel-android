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

package com.splunk.rum.integration.agent.api.internal

import android.app.Application
import com.splunk.rum.agent.common.otel.OpenTelemetryInitializer
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.SESSION_ID_KEY
import com.splunk.rum.agent.common.otel.internal.OfflineOtelDataProcessor
import com.splunk.rum.agent.common.otel.internal.SdkAssignedSession
import com.splunk.rum.agent.common.storage.IAgentStorage
import com.splunk.rum.common.logger.Logger
import com.splunk.rum.common.utils.extensions.forEachFast
import com.splunk.rum.common.utils.runOnBackgroundThread
import com.splunk.rum.integration.agent.api.AgentConfiguration
import com.splunk.rum.integration.agent.api.configuration.ConfigurationManager
import com.splunk.rum.integration.agent.api.exporter.LoggerLogRecordExporter
import com.splunk.rum.integration.agent.api.exporter.LoggerSpanExporter
import com.splunk.rum.integration.agent.api.resource.AgentResource
import com.splunk.rum.integration.agent.api.session.SessionListener
import com.splunk.rum.integration.agent.api.spaninterceptor.MutableSpanData
import com.splunk.rum.integration.agent.common.attributes.MutableAttributes
import com.splunk.rum.integration.agent.common.module.ModuleConfiguration
import com.splunk.rum.integration.agent.internal.AgentIntegration
import com.splunk.rum.integration.agent.internal.attributes.ScreenNameTracker
import com.splunk.rum.integration.agent.internal.processor.ErrorIdentifierAttributesSpanProcessor
import com.splunk.rum.integration.agent.internal.processor.GlobalAttributeSpanProcessor
import com.splunk.rum.integration.agent.internal.processor.LastScreenNameSpanProcessor
import com.splunk.rum.integration.agent.internal.processor.ScreenNameLogRecordProcessor
import com.splunk.rum.integration.agent.internal.processor.SessionActivityLogProcessor
import com.splunk.rum.integration.agent.internal.processor.SessionActivitySpanProcessor
import com.splunk.rum.integration.agent.internal.processor.SessionIdSpanProcessor
import com.splunk.rum.integration.agent.internal.processor.SessionReplaySessionIdLogProcessor
import com.splunk.rum.integration.agent.internal.processor.SplunkInternalGlobalAttributeSpanProcessor
import com.splunk.rum.integration.agent.internal.processor.UserIdSpanProcessor
import com.splunk.rum.integration.agent.internal.session.ISplunkSessionManager
import com.splunk.rum.integration.agent.internal.session.SplunkSessionManager
import com.splunk.rum.integration.agent.internal.user.IUserManager
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.sdk.logs.export.SimpleLogRecordProcessor
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicReference

internal object SplunkRumAgentCore {

    private const val TAG = "SplunkRumAgentCore"
    var isRunning: Boolean = false
    var installTimestamp: Long = 0L

    fun install(
        application: Application,
        agentConfiguration: AgentConfiguration,
        userManager: IUserManager,
        sessionManager: ISplunkSessionManager,
        storage: IAgentStorage,
        moduleConfigurations: List<ModuleConfiguration>,
        globalAttributes: MutableAttributes,
        offlineOtelDataProcessor: OfflineOtelDataProcessor,
        storageExecutor: Executor =
            Executor { runOnBackgroundThread(name = "SplunkAppInstallationId", block = it::run) }
    ): OpenTelemetry {
        // Sampling.
        val shouldBeRunning = when (val samplingRate = agentConfiguration.session.samplingRate.coerceIn(0.0, 1.0)) {
            0.0 -> false
            1.0 -> true
            else -> Math.random() < samplingRate
        }

        if (!shouldBeRunning) {
            AgentIntegration.notifyInstallSkipped()
            return OpenTelemetry.noop()
        }

        // Configure the OTel Context API only once we are committed to running RUM, so no-op
        // install paths do not mutate this process-wide JVM property for unrelated host-app code.
        configureContextStorageProvider()

        Logger.d(TAG, "install(agentConfiguration: $agentConfiguration, moduleConfigurations: $moduleConfigurations)")

        sessionManager.reset()

        val appInstallationId = AtomicReference<String>()
        storageExecutor.execute { appInstallationId.set(storage.readOrCreateAppInstallationId()) }
        val storedIdentity = StoredIdentityAttributes(appInstallationId, userManager)

        val finalConfiguration =
            ConfigurationManager.obtainInstance(storage).preProcessConfiguration(application, agentConfiguration)

        val agentIntegration = AgentIntegration.obtainInstance(application)

        // Resolve the pending user ID before the customer interceptor sees the span.
        // With background session creation enabled, release session.start after the first accepted span.
        val userIdAndSessionStartInterceptor: (SpanData) -> SpanData? = { exportedSpan ->
            val assignment = exportedSpan.attributes.get(SdkAssignedSession.CAPTURED_SPAN_ID_KEY)
            val resolvedSpan = storedIdentity.withResolvedUserId(exportedSpan)
            val spanData = if (assignment == null) {
                resolvedSpan
            } else {
                MutableSpanData(resolvedSpan).apply {
                    setAttributes(SdkAssignedSession.withoutCaptureAttributes(resolvedSpan.attributes))
                }
            }
            val interceptor = agentConfiguration.spanInterceptor
            val candidate = if (interceptor == null) spanData else interceptor(spanData)
            val acceptedSpan = candidate?.takeIf {
                sessionManager.allowBackgroundSessionCreation ||
                    (!assignment.isNullOrEmpty() && it.attributes.get(SESSION_ID_KEY) == assignment)
            }
            if (candidate != null && acceptedSpan == null && assignment == null &&
                exportedSpan.totalAttributeCount > exportedSpan.attributes.size()
            ) {
                Logger.d(TAG, "Dropped span '${exportedSpan.name}': the attribute limit removed its session capture")
            }
            acceptedSpan?.attributes?.get(SESSION_ID_KEY)?.let(agentIntegration::emitSessionStartIfPending)
            acceptedSpan
        }

        val initializer = OpenTelemetryInitializer(
            application,
            storage,
            userIdAndSessionStartInterceptor,
            requireCapturedLogSession = !sessionManager.allowBackgroundSessionCreation
        )
            // The GlobalAttributeSpanProcessor must be registered first to ensure that global attributes
            // do not override internal agent attributes required by the backend.
            .addSpanProcessor(GlobalAttributeSpanProcessor(globalAttributes))
            .addSpanProcessor(LastScreenNameSpanProcessor(ScreenNameTracker))
            .joinResources(
                AgentResource.allResource(application, IAgentStorage.PENDING_APP_INSTALLATION_ID, finalConfiguration)
            )
            .addSpanProcessor(UserIdSpanProcessor(userManager))
            .addSpanProcessor(ErrorIdentifierAttributesSpanProcessor(application))
            .addSpanProcessor(SessionIdSpanProcessor(sessionManager))
            .addSpanProcessor(SessionActivitySpanProcessor(sessionManager))
            .addSpanProcessor(SplunkInternalGlobalAttributeSpanProcessor())
            .addLogRecordProcessor(ScreenNameLogRecordProcessor(ScreenNameTracker))
            .addLogRecordProcessor(SessionActivityLogProcessor(sessionManager))
            // Session Replay module is special case of Log Records that are NOT converted to Spans.
            .addLogRecordProcessor(
                SessionReplaySessionIdLogProcessor(sessionManager) { sessionId ->
                    agentIntegration.emitSessionStartIfPending(sessionId)
                }
            )

        if (agentConfiguration.enableDebugLogging) {
            initializer.addSpanProcessor(SimpleSpanProcessor.builder(LoggerSpanExporter(storedIdentity)).build())
                .addLogRecordProcessor(SimpleLogRecordProcessor.create(LoggerLogRecordExporter(storedIdentity)))
        }

        val openTelemetry = initializer.build()

        isRunning = true

        sessionManager.sessionListeners += object : SplunkSessionManager.SessionListener {
            override fun onSessionStarted(sessionId: String, timestamp: Long) {
                notifySessionListeners(
                    agentConfiguration.session.listeners,
                    sessionId,
                    sessionManager.previousSessionId
                )
            }

            override fun onSessionEnded(sessionId: String, timestamp: Long) {
                notifySessionListeners(agentConfiguration.session.listeners, null, sessionId)
            }
        }

        agentIntegration.install(application, openTelemetry, sessionManager, moduleConfigurations, globalAttributes)

        installTimestamp = System.currentTimeMillis()
        if (agentConfiguration.endpoint != null) {
            offlineOtelDataProcessor.start(installTimestamp)
        }

        return openTelemetry
    }

    private fun notifySessionListeners(
        listeners: List<SessionListener>,
        newSessionId: String?,
        previousSessionId: String?
    ) {
        listeners.forEachFast { listener ->
            runCatching { listener.onSessionChanged(newSessionId, previousSessionId) }
                .onFailure { Logger.e(TAG, "Session listener failed", it) }
        }
    }

    /**
     * Configures the OTel Context API to use its built-in default ThreadLocal ContextStorage and skip the
     * ServiceLoader-based ContextStorageProvider SPI lookup, which performs a classpath/disk
     * read at first context use and trips Android StrictMode.
     */
    internal fun configureContextStorageProvider() {
        when (val existing = System.getProperty(CONTEXT_STORAGE_PROVIDER_PROPERTY)) {
            null -> System.setProperty(CONTEXT_STORAGE_PROVIDER_PROPERTY, DEFAULT_CONTEXT_STORAGE_VALUE)
            DEFAULT_CONTEXT_STORAGE_VALUE -> Unit
            else -> Logger.w(
                TAG,
                "Preserving existing OTel contextStorageProvider '$existing'; " +
                    "skipping default override (StrictMode SPI walk may still occur)"
            )
        }
    }

    private const val CONTEXT_STORAGE_PROVIDER_PROPERTY = "io.opentelemetry.context.contextStorageProvider"
    private const val DEFAULT_CONTEXT_STORAGE_VALUE = "default"
}
