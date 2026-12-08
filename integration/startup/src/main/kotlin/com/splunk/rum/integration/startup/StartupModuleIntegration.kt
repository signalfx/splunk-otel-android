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

package com.splunk.rum.integration.startup

import android.app.Application
import android.content.Context
import com.splunk.rum.agent.common.otel.SplunkOpenTelemetrySdk
import com.splunk.rum.agent.common.otel.extensions.toInstant
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.PREVIOUS_SESSION_ID_KEY
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.SESSION_ID_KEY
import com.splunk.rum.agent.common.otel.internal.SdkAssignedSession
import com.splunk.rum.common.logger.Logger
import com.splunk.rum.common.utils.AppStateObserver
import com.splunk.rum.integration.agent.common.module.ModuleConfiguration
import com.splunk.rum.integration.agent.common.module.toSplunkString
import com.splunk.rum.integration.agent.internal.AgentIntegration
import com.splunk.rum.integration.agent.internal.AgentIntegration.Companion.modules
import com.splunk.rum.integration.agent.internal.module.ModuleIntegration
import com.splunk.rum.integration.startup.model.StartupData
import com.splunk.rum.startup.ApplicationStartupTimekeeper
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.trace.Span
import io.opentelemetry.context.Context as OtelContext
import io.opentelemetry.sdk.trace.ReadableSpan
import io.opentelemetry.sdk.trace.SdkTracerProvider
import java.util.concurrent.TimeUnit

/**
 * Reports App Start spans. Starts that happen before SDK install are cached and reported in
 * [onPostInstall]. With background session creation off, each App Start uses the session of the
 * foreground attempt it happened in, and starts from earlier attempts are dropped.
 * The first reported App Start can include the install span if both share a session,
 * or if the install had no session and overlapped App Start.
 */
internal object StartupModuleIntegration : ModuleIntegration<StartupModuleConfiguration>(
    defaultModuleConfiguration = StartupModuleConfiguration()
) {

    private const val TAG = "StartupIntegration"

    override val observesSessionChanges = true

    private val lock = Any()

    // App Starts reported before install completes.
    private val cache: MutableList<CachedStart> = mutableListOf()

    // Keep the session from foreground entry until the first frame is reported.
    private val startupSession = StartupSessionContext()

    // Counts foreground attempts so cached starts can be matched to theirs. Counted in both
    // modes because the mode isn't known until install.
    private var foregroundAttempt = 0L

    // The effective setting is available in onInstall.
    @Volatile
    private var foregroundAwareMode = false

    // False until onInstall. Starts cached before then haven't captured a session, so the
    // latest one can take the session found at install.
    @Volatile
    private var sessionManagerReady = false

    private var configuredBackgroundCreation = false

    // Only the first reported App Start considers attaching install timing.
    private var isInitializationReported = false

    private var isInstallComplete = false

    override fun onAttach(context: Context) {
        Logger.d(TAG, "onAttach() - adding listener to ApplicationStartupTimekeeper")
        ApplicationStartupTimekeeper.listeners += applicationStartupTimekeeperListener
        if (appStateListener !in AppStateObserver.listeners) {
            AppStateObserver.listeners += appStateListener
        }
        (context.applicationContext as? Application)?.let(AppStateObserver::attach)
    }

    override fun onInstall(
        application: Application,
        openTelemetry: OpenTelemetry,
        moduleConfigurations: List<ModuleConfiguration>
    ) {
        Logger.d(TAG, "onInstall()")
        configuredBackgroundCreation = sessionManager.allowBackgroundSessionCreation
        foregroundAwareMode = !configuredBackgroundCreation
        sessionManagerReady = true
        if (foregroundAwareMode) sessionManager.currentStartupSession()?.let(startupSession::onForeground)
    }

    override fun onSessionChange(session: SdkAssignedSession) {
        if (foregroundAwareMode) {
            startupSession.onSessionCreated(session)
        }
    }

    private fun endForegroundAttempt() {
        synchronized(lock) {
            foregroundAttempt++
            startupSession.onBackground()
        }
    }

    private val appStateListener = object : AppStateObserver.Listener {
        override fun onAppForegrounded() {
            if (foregroundAwareMode) {
                startupSession.onForeground(sessionManager.currentStartupSession())
            }
        }

        override fun onAppBackgrounded() {
            endForegroundAttempt()
        }

        override fun onAppClosed() {
            endForegroundAttempt()
        }
    }

    override fun onPostInstall() {
        super.onPostInstall()
        Logger.d(TAG, "onPostInstall()")

        val cachedEvents: List<CachedStart>

        synchronized(lock) {
            cachedEvents = cache.toList()
            cache.clear()
            isInstallComplete = true
        }

        if (cachedEvents.isNotEmpty()) {
            Logger.d(TAG) { "Processing deferred cache (size: ${cachedEvents.size})" }
            val attempt = synchronized(lock) { foregroundAttempt }
            val pendingSession = if (foregroundAwareMode) startupSession.sessionForStart() else null
            val lastInAttempt = cachedEvents.indexOfLast { it.foregroundAttempt == attempt }
            cachedEvents.forEachIndexed { index, cached ->
                val event = cached.data
                Logger.d(TAG) { "Processing cached event: ${event.name}" }
                // A start from an earlier foreground attempt can't use the current session.
                if (foregroundAwareMode && synchronized(lock) { cached.foregroundAttempt != foregroundAttempt }) {
                    return@forEachIndexed
                }
                // Only the latest start in this attempt can use the session found at install.
                val session = cached.session ?: pendingSession.takeIf {
                    cached.beforeSessionManager && index == lastInAttempt
                }
                if (!foregroundAwareMode || session != null) {
                    reportEventInternal(event.startTimestamp, event.endTimestamp, event.name, session)
                }
            }
        }

        Logger.d(TAG, "onPostInstall() complete")
    }

    private val applicationStartupTimekeeperListener = object : ApplicationStartupTimekeeper.Listener {
        override fun onColdStarted(startTimestamp: Long, endTimestamp: Long, duration: Long) {
            Logger.d(TAG) {
                "onColdStarted(startTimestamp: $startTimestamp, endTimestamp: $endTimestamp, duration: $duration ms)"
            }
            reportEvent(startTimestamp, endTimestamp, RumConstants.APP_START_TYPE_COLD)
        }

        override fun onWarmStarted(startTimestamp: Long, endTimestamp: Long, duration: Long) {
            Logger.d(TAG) {
                "onWarmStarted(startTimestamp: $startTimestamp, endTimestamp: $endTimestamp, duration: $duration ms)"
            }
            reportEvent(startTimestamp, endTimestamp, RumConstants.APP_START_TYPE_WARM)
        }

        override fun onHotStarted(startTimestamp: Long, endTimestamp: Long, duration: Long) {
            Logger.d(TAG) {
                "onHotStarted(startTimestamp: $startTimestamp, endTimestamp: $endTimestamp, duration: $duration ms)"
            }
            reportEvent(startTimestamp, endTimestamp, RumConstants.APP_START_TYPE_HOT)
        }
    }

    private fun reportEvent(startTimestamp: Long, endTimestamp: Long, name: String) {
        synchronized(lock) {
            if (!isInstallComplete) {
                Logger.d(TAG) { "reportEvent() - install not complete, caching event: $name" }
                cache += CachedStart(
                    StartupData(startTimestamp, endTimestamp, name),
                    if (foregroundAwareMode) startupSession.sessionForStart() else null,
                    !sessionManagerReady,
                    foregroundAttempt
                )
                return
            }
        }

        // Install is complete, process the event immediately
        reportEventInternal(startTimestamp, endTimestamp, name)
    }

    private fun reportEventInternal(
        startTimestamp: Long,
        endTimestamp: Long,
        name: String,
        cachedSession: SdkAssignedSession? = null
    ) {
        val provider = SplunkOpenTelemetrySdk.instance?.sdkTracerProvider
        if (provider == null) {
            Logger.e(TAG, "reportEventInternal() - SDK not ready")
            return
        }

        val assignedSession = if (foregroundAwareMode) cachedSession ?: startupSession.sessionForStart() else null
        if (foregroundAwareMode && assignedSession == null) {
            Logger.d(TAG) { "Skipping App Start without a foreground session" }
            return
        }

        Logger.d(TAG) { "reportEventInternal() - SDK ready, creating span for: $name" }

        val shouldReportInitialization = synchronized(lock) {
            if (isInitializationReported) {
                false
            } else {
                isInitializationReported = true
                true
            }
        }

        val builder = provider.get(GlobalRumConstants.RUM_TRACER_NAME)
            .spanBuilder(RumConstants.APP_START_SPAN_NAME)
            .setStartTimestamp(startTimestamp, TimeUnit.MILLISECONDS)
        assignedSession?.let { builder.setParent(OtelContext.current().with(SdkAssignedSession.CONTEXT_KEY, it)) }
        val span = builder.startSpan()

        if (shouldReportInitialization) {
            val sdkSessionId = assignedSession?.id ?: sessionManager.peekSessionId()
            val installSessionId = sessionManager.sessionIdAtInstall
            // Include the install span only if the install had no session or shares App Start's session.
            if (sdkSessionId != null && (installSessionId == null || installSessionId == sdkSessionId)) {
                val attributes = (span as? ReadableSpan)?.attributes
                attributes?.get(SESSION_ID_KEY)?.takeIf { it.isNotEmpty() }?.let { id ->
                    val session = SdkAssignedSession(id, attributes.get(PREVIOUS_SESSION_ID_KEY))
                    reportInstallSpan(span, provider, session, startTimestamp, installSessionId != null)
                }
            }
        }

        // Actual screen.name as set by SplunkInternalGlobalAttributeSpanProcessor is overwritten here to set it to
        // "unknown" to ensure App Start event doesn't show up under a screen on UI
        span
            .setAttribute(GlobalRumConstants.COMPONENT_KEY, RumConstants.COMPONENT_APP_START)
            .setAttribute(GlobalRumConstants.SCREEN_NAME_KEY, GlobalRumConstants.DEFAULT_SCREEN_NAME)
            .setAttribute(RumConstants.APP_START_TYPE_KEY, name)
            .end(endTimestamp.toInstant())

        if (foregroundAwareMode) assignedSession?.let(startupSession::onStartReported)

        Logger.d(TAG) { "reportEventInternal() - span sent successfully for: $name" }
    }

    private fun reportInstallSpan(
        appStartSpan: Span,
        provider: SdkTracerProvider,
        session: SdkAssignedSession,
        appStartTimestamp: Long,
        hadInstallSession: Boolean
    ) {
        // Install timing is recorded when SplunkRum.install finishes. If App Start arrives first, wait for it.
        if (AgentIntegration.installEndElapsed == null) {
            AgentIntegration.onInstallTimingComplete = {
                emitInstallSpan(appStartSpan, provider, session, appStartTimestamp, hadInstallSession)
            }
            Logger.d(TAG) { "reportInstallSpan() - installEndElapsed not yet available, deferring" }
            return
        }
        emitInstallSpan(appStartSpan, provider, session, appStartTimestamp, hadInstallSession)
    }

    private fun emitInstallSpan(
        appStartSpan: Span,
        provider: SdkTracerProvider,
        session: SdkAssignedSession,
        appStartTimestamp: Long,
        hadInstallSession: Boolean
    ) {
        val modules = modules.values

        val firstInitialization =
            modules.minByOrNull { it.initialization?.startTimestamp ?: Long.MAX_VALUE }?.initialization
                ?: throw IllegalStateException("Module initialization did not started")
        val lastInitialization =
            modules.maxByOrNull { it.initialization?.endElapsed ?: Long.MIN_VALUE }?.initialization
                ?: throw IllegalStateException("Module initialization did not complete")

        val storedStart = AgentIntegration.installStartTimestamp
        val storedStartElapsed = AgentIntegration.installStartElapsed
        val storedEnd = AgentIntegration.installEndElapsed

        val installStartTimestamp: Long
        val installStartElapsed: Long
        val installEndElapsed: Long

        if (storedStart != null && storedStartElapsed != null && storedEnd != null) {
            installStartTimestamp = storedStart
            installStartElapsed = storedStartElapsed
            installEndElapsed = storedEnd
        } else {
            installStartTimestamp = firstInitialization.startTimestamp
            installStartElapsed = firstInitialization.startElapsed
            installEndElapsed = lastInitialization.endElapsed!!
        }

        val installEndTimestamp = installStartTimestamp + (installEndElapsed - installStartElapsed)

        // A sessionless install can only be reported if it overlapped App Start.
        if (!hadInstallSession && installEndTimestamp < appStartTimestamp) return

        Logger.d(TAG) {
            "reportInstallSpan() startTimestamp: $installStartTimestamp, " +
                "endTimestamp: $installEndTimestamp, duration: ${installEndTimestamp - installStartTimestamp}ms"
        }

        val installSpan = provider.get(GlobalRumConstants.RUM_TRACER_NAME)
            .spanBuilder(RumConstants.APP_START_INSTALL_SPAN_NAME)
            .setParent(OtelContext.current().with(appStartSpan).with(SdkAssignedSession.CONTEXT_KEY, session))
            .setStartTimestamp(installStartTimestamp, TimeUnit.MILLISECONDS)
            .startSpan()

        installSpan.setAttribute(GlobalRumConstants.COMPONENT_KEY, RumConstants.COMPONENT_APP_START)
            .setAttribute(GlobalRumConstants.SCREEN_NAME_KEY, GlobalRumConstants.DEFAULT_SCREEN_NAME)

        val moduleSettings = modules.map {
            it.configuration?.toSplunkString()
                ?: "${it.name}.enabled:true"
        }
        val resources = (moduleSettings + "session.allowBackgroundSessionCreation:$configuredBackgroundCreation")
            .joinToString(",", "[", "]")

        installSpan.setAttribute(RumConstants.APP_START_CONFIG_SETTINGS_KEY, resources)

        for (module in modules) {
            if (module.initialization == null) {
                throw IllegalStateException("Module '${module.name}' initialization has not been started")
            }

            if (module.initialization!!.endElapsed == null) {
                throw IllegalStateException("Module '${module.name}' is not initialized")
            }

            installSpan.addEvent(
                "${module.name}_initialized",
                module.initialization!!.run {
                    endElapsed!! - startElapsed
                },
                TimeUnit.MILLISECONDS
            )
        }

        installSpan.end(installEndTimestamp, TimeUnit.MILLISECONDS)
    }

    private data class CachedStart(
        val data: StartupData,
        val session: SdkAssignedSession?,
        val beforeSessionManager: Boolean,
        val foregroundAttempt: Long
    )
}
