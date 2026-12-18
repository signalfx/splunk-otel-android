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
import io.opentelemetry.api.common.AttributeKey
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
            Executor { runOnBackgroundThread(name = "SplunkStoredAppAttributes", block = it::run) }
    ): OpenTelemetry {
        // Sampling.
        val shouldBeRunning = when (val samplingRate = agentConfiguration.session.samplingRate.coerceIn(0.0, 1.0)) {
            0.0 -> false
            1.0 -> true
            else -> Math.random() < samplingRate
        }

        if (!shouldBeRunning) {
            // Record the app version even when sampled out. Otherwise a version that only ran in sampled-out
            // launches would be skipped, and the next sampled-in launch would report an older app.previous_version.
            // The version is resolved on the storage thread, so this adds no main-thread work.
            storageExecutor.execute {
                storage.readOrUpdateAppPreviousVersion(AgentResource.appVersion(application, agentConfiguration))
            }
            AgentIntegration.notifyInstallSkipped()
            return OpenTelemetry.noop()
        }

        // Configure the OTel Context API only once we are committed to running RUM, so no-op
        // install paths do not mutate this process-wide JVM property for unrelated host-app code.
        configureContextStorageProvider()

        Logger.d(TAG, "install(agentConfiguration: $agentConfiguration, moduleConfigurations: $moduleConfigurations)")

        sessionManager.reset()

        val finalConfiguration =
            ConfigurationManager.obtainInstance(storage).preProcessConfiguration(application, agentConfiguration)

        val agentResource = AgentResource.allResource(
            application,
            IAgentStorage.PENDING_APP_INSTALLATION_ID,
            IAgentStorage.PENDING_APP_PREVIOUS_VERSION,
            finalConfiguration
        )
        // Track the exact value reported as app.version, including a customer-configured version or the fallback.
        val appVersion = agentResource.getAttribute(APP_VERSION_KEY).orEmpty()

        val appInstallationId = AtomicReference<String>()
        val appPreviousVersion = AtomicReference<StoredAppPreviousVersion>()
        storageExecutor.execute {
            appInstallationId.set(storage.readOrCreateAppInstallationId())
            appPreviousVersion.set(StoredAppPreviousVersion(storage.readOrUpdateAppPreviousVersion(appVersion)))
        }
        val storedIdentity = StoredIdentityAttributes(appInstallationId, appPreviousVersion, userManager)

        val agentIntegration = AgentIntegration.obtainInstance(application)

        // Every span passes through here on its way to storage. In order:
        // 1. If background session creation is disabled, drop a span that was not assigned a session, or whose
        //    assignment the SDK cannot verify. This happens before the customer interceptor, so the interceptor
        //    only sees spans that passed this check.
        // 2. Fill in the user ID and remove the internal session attributes (see SdkAssignedSession).
        // 3. Run the customer interceptor.
        // 4. If background session creation is disabled, drop a span whose session.id the interceptor changed or
        //    removed.
        // 5. If background session creation is enabled, send session.start after the first span that is kept.
        val userIdAndSessionStartInterceptor: (SpanData) -> SpanData? = interceptor@{ exportedSpan ->
            val attributes = exportedSpan.attributes
            val assignedId = attributes.get(SdkAssignedSession.CAPTURED_SPAN_ID_KEY)
            val session = if (sessionManager.allowBackgroundSessionCreation) {
                null
            } else {
                val assignedPreviousId = attributes.get(SdkAssignedSession.CAPTURED_SPAN_PREVIOUS_ID_KEY)
                SdkAssignedSession.resolveSessionAssignment(assignedId, assignedPreviousId) ?: run {
                    if (SdkAssignedSession.isSessionAssignmentMissing(assignedId, assignedPreviousId)) {
                        SdkAssignedSession.warnUnverifiedAssignmentDropped(
                            kind = "span",
                            name = exportedSpan.name,
                            exceededAttributeLimit = exportedSpan.totalAttributeCount > attributes.size()
                        )
                    }
                    return@interceptor null
                }
            }

            val resolvedSpan = storedIdentity.withResolvedUserId(exportedSpan)
            val spanData = if (assignedId == null) {
                resolvedSpan
            } else {
                MutableSpanData(resolvedSpan).apply {
                    setAttributes(SdkAssignedSession.prepareSessionAttributesForExport(resolvedSpan.attributes))
                }
            }
            val interceptor = agentConfiguration.spanInterceptor
            val candidate = if (interceptor == null) spanData else interceptor(spanData)
            val acceptedSpan = candidate?.takeIf {
                session == null || it.attributes.get(SESSION_ID_KEY) == session.id
            }
            acceptedSpan?.attributes?.get(SESSION_ID_KEY)?.let(agentIntegration::emitSessionStartIfPending)
            acceptedSpan
        }

        val initializer = OpenTelemetryInitializer(
            application,
            storage,
            userIdAndSessionStartInterceptor,
            dropTelemetryWithoutSession = !sessionManager.allowBackgroundSessionCreation
        )
            // The GlobalAttributeSpanProcessor must be registered first to ensure that global attributes
            // do not override internal agent attributes required by the backend.
            .addSpanProcessor(GlobalAttributeSpanProcessor(globalAttributes))
            .addSpanProcessor(LastScreenNameSpanProcessor(ScreenNameTracker))
            .joinResources(agentResource)
            .addSpanProcessor(UserIdSpanProcessor(userManager))
            .addSpanProcessor(ErrorIdentifierAttributesSpanProcessor(application))
            .addSpanProcessor(SessionIdSpanProcessor(sessionManager))
            .addSpanProcessor(SessionActivitySpanProcessor(sessionManager))
            .addSpanProcessor(SplunkInternalGlobalAttributeSpanProcessor())
            .addLogRecordProcessor(ScreenNameLogRecordProcessor(ScreenNameTracker))
            .addLogRecordProcessor(SessionActivityLogProcessor(sessionManager))
            // Session Replay module is special case of Log Records that are NOT converted to Spans.
            .addLogRecordProcessor(
                SessionReplaySessionIdLogProcessor { sessionId ->
                    sessionManager.trackSessionActivity(sessionId)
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
    private val APP_VERSION_KEY: AttributeKey<String> = AttributeKey.stringKey(AgentResource.KEY_APP_VERSION)
}
