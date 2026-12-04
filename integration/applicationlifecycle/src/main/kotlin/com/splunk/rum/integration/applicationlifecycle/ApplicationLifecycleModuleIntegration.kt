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

package com.splunk.rum.integration.applicationlifecycle

import android.app.Application
import android.content.Context
import com.splunk.rum.agent.common.otel.SplunkOpenTelemetrySdk
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.PREVIOUS_SESSION_ID_KEY
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.SESSION_ID_KEY
import com.splunk.rum.agent.common.otel.internal.SdkAssignedSession
import com.splunk.rum.common.logger.Logger
import com.splunk.rum.common.utils.AppStateObserver
import com.splunk.rum.common.utils.extensions.forEachFast
import com.splunk.rum.integration.agent.common.module.ModuleConfiguration
import com.splunk.rum.integration.agent.internal.module.ModuleIntegration
import com.splunk.rum.integration.applicationlifecycle.model.AppState
import com.splunk.rum.integration.applicationlifecycle.model.ApplicationLifecycleData
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.sdk.logs.SdkLoggerProvider
import java.util.concurrent.TimeUnit

/**
 * Reports app lifecycle events as logs. Events that happen before SDK install are cached.
 * With background session creation on, the first ten are reported at install. With it off,
 * the current foreground attempt's CREATED and FOREGROUND events wait for the first session
 * and keep their original timestamps.
 */
internal object ApplicationLifecycleModuleIntegration : ModuleIntegration<ApplicationLifecycleModuleConfiguration>(
    defaultModuleConfiguration = ApplicationLifecycleModuleConfiguration()
) {

    private const val TAG = "ApplicationLifecycleModuleIntegration"
    override val observesSessionChanges = true

    private val installLock = Any()

    // Null while waiting for install. False means the module won't report events.
    @Volatile
    private var canReport: Boolean? = null

    // Holds CREATED and FOREGROUND for the current foreground attempt, before and after install.
    // Shared with the pre-install cache so there is only one copy.
    private val pendingEvents = StartupLifecycleContext()

    // The ten event history (max cache size) is only reported when background session creation is allowed.
    private val preInstallEvents = PreInstallLifecycleCache(pendingEvents)

    override fun onAttach(context: Context) {
        Logger.d(TAG, "onAttach() called")
        registerAppStateListener()
        AppStateObserver.attach(context as Application)
    }

    override fun onInstall(
        application: Application,
        openTelemetry: OpenTelemetry,
        moduleConfigurations: List<ModuleConfiguration>
    ) {
        Logger.d(TAG, "onInstall()")

        if (!moduleConfiguration.isEnabled) {
            disableAndRemoveListener()
            return
        }

        val allowBackgroundSessionCreation = sessionManager.allowBackgroundSessionCreation
        val earlyEvents = synchronized(installLock) {
            // Keep the pending foreground events across install when waiting for a session.
            val events = if (allowBackgroundSessionCreation) {
                pendingEvents.clear()
                preInstallEvents.takeHistory()
            } else {
                preInstallEvents.clearHistory()
                emptyList()
            }
            canReport = true
            events
        }
        registerAppStateListener()
        earlyEvents.forEachFast(::reportEvent)
        if (!allowBackgroundSessionCreation) {
            sessionManager.currentStartupSession()?.let(::emitPendingEvents)
        }
    }

    private fun registerAppStateListener() {
        if (appStateListener !in AppStateObserver.listeners) {
            AppStateObserver.listeners += appStateListener
        }
    }

    public override fun onInstallSkipped() {
        Logger.d(TAG, "Install skipped. Removing AppState listener.")
        removeListenerAndClearCache()
    }

    internal fun disableAndRemoveListener() {
        Logger.w(TAG, "Module is disabled. Removing AppState listener.")
        removeListenerAndClearCache()
    }

    private fun removeListenerAndClearCache() {
        AppStateObserver.listeners.removeAll { it === appStateListener }
        synchronized(installLock) {
            canReport = false
            preInstallEvents.clearHistory()
            pendingEvents.clear()
        }
    }

    internal val appStateListenerReference: AppStateObserver.Listener get() = appStateListener

    override fun onSessionChange(session: SdkAssignedSession) {
        // Only foreground-aware mode holds events for a new session.
        if (canReport == true && !sessionManager.allowBackgroundSessionCreation) emitPendingEvents(session)
    }

    private val appStateListener = object : AppStateObserver.Listener {

        override fun onAppStarted() {
            reportEvent(ApplicationLifecycleData(System.currentTimeMillis(), AppState.CREATED))
        }

        override fun onAppForegrounded() {
            reportEvent(ApplicationLifecycleData(System.currentTimeMillis(), AppState.FOREGROUND))
        }

        override fun onAppBackgrounded() {
            reportEvent(ApplicationLifecycleData(System.currentTimeMillis(), AppState.BACKGROUND))
        }

        override fun onAppClosed() {
            pendingEvents.clear()
        }
    }

    internal fun reportEvent(applicationLifecycleData: ApplicationLifecycleData) {
        val logger = synchronized(installLock) {
            if (canReport == false) return
            val provider = SplunkOpenTelemetrySdk.instance?.sdkLoggerProvider
            if (provider == null || canReport == null) {
                preInstallEvents.add(applicationLifecycleData)
                return
            }
            provider
        }

        if (sessionManager.allowBackgroundSessionCreation) {
            emitEvent(applicationLifecycleData, logger, null)
            return
        }

        val session = sessionManager.currentStartupSession()
        // No session yet: hold the event and emit it once a session is created.
        if (session == null) {
            pendingEvents.hold(applicationLifecycleData)
            // The session manager may have created a session between our read and this write.
            sessionManager.currentStartupSession()?.let(::emitPendingEvents)
            return
        }

        emitPendingEvents(session)
        emitEvent(applicationLifecycleData, logger, session)
    }

    private fun emitPendingEvents(session: SdkAssignedSession) {
        val logger = SplunkOpenTelemetrySdk.instance?.sdkLoggerProvider ?: return
        pendingEvents.take().forEachFast { emitEvent(it, logger, session) }
    }

    private fun emitEvent(
        applicationLifecycleData: ApplicationLifecycleData,
        logger: SdkLoggerProvider,
        session: SdkAssignedSession?
    ) {
        Logger.d(TAG) { "Creating log for app lifecycle event: $applicationLifecycleData" }
        val builder = logger.get(GlobalRumConstants.RUM_TRACER_NAME)
            .logRecordBuilder()
            .setTimestamp(applicationLifecycleData.timestamp, TimeUnit.MILLISECONDS)
            .setAttribute(GlobalRumConstants.LOG_EVENT_NAME_KEY, RumConstants.APP_LIFECYCLE_LOG_NAME)
            .setAttribute(GlobalRumConstants.COMPONENT_KEY, RumConstants.COMPONENT_APP_LIFECYCLE)
            .setAttribute(GlobalRumConstants.APP_STATE_KEY, applicationLifecycleData.appState.attributeValue)
        // Mark the log so the exporter keeps this session instead of the current one.
        session?.let {
            builder.setAttribute(SdkAssignedSession.LIFECYCLE_LOG_KEY, true)
            builder.setAttribute(SESSION_ID_KEY, it.id)
            it.previousId?.let { previousId -> builder.setAttribute(PREVIOUS_SESSION_ID_KEY, previousId) }
        }
        builder.emit()
    }

    private val AppState.attributeValue: String
        get() = when (this) {
            AppState.CREATED -> GlobalRumConstants.APP_STATE_CREATED
            AppState.FOREGROUND -> GlobalRumConstants.APP_STATE_FOREGROUND
            AppState.BACKGROUND -> GlobalRumConstants.APP_STATE_BACKGROUND
        }
}
