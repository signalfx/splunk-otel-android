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

package com.splunk.rum.integration.agent.internal

import android.app.Application
import android.content.Context
import android.os.SystemClock
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.RUM_TRACER_NAME
import com.splunk.rum.agent.common.storage.IAgentStorage
import com.splunk.rum.common.logger.Logger
import com.splunk.rum.common.utils.extensions.forEachFast
import com.splunk.rum.integration.agent.common.module.ModuleConfiguration
import com.splunk.rum.integration.agent.internal.attributes.ScreenNameTracker
import com.splunk.rum.integration.agent.internal.model.Module
import com.splunk.rum.integration.agent.internal.session.ISplunkSessionManager
import com.splunk.rum.integration.agent.internal.session.SessionStartEmitter
import com.splunk.rum.integration.agent.internal.session.SplunkSessionManager
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.sdk.OpenTelemetrySdk

class AgentIntegration private constructor(@Suppress("UNUSED_PARAMETER") context: Context) {
    internal val sessionStartEmitter = SessionStartEmitter()
    internal val listeners: MutableSet<Listener> = HashSet()
    var globalAttributes: Attributes = Attributes.empty()
        private set

    fun install(
        application: Application,
        openTelemetry: OpenTelemetrySdk,
        sessionManager: ISplunkSessionManager,
        moduleConfigurations: List<ModuleConfiguration>,
        globalAttributes: Attributes
    ) {
        this.globalAttributes = globalAttributes

        registerModuleInitializationStart(MODULE_NAME)

        sessionStartEmitter.attach(openTelemetry.sdkLoggerProvider.get(RUM_TRACER_NAME))

        listeners.forEachFast { it.onSessionManagerReady(sessionManager) }
        sessionManager.install(application)

        val seenConfigurationNames = mutableSetOf<String>()

        for (config in moduleConfigurations) {
            if (!seenConfigurationNames.add(config.name)) {
                Logger.w(TAG) { "Duplicate module configuration: ${config.javaClass.name} was ignored." }
                continue
            }
            val module = modules[config.name] ?: Module(config.name)
            modules[config.name] = module.copy(configuration = config)
        }
        listeners.forEachFast { it.onInstall(application, openTelemetry, moduleConfigurations) }

        registerModuleInitializationEnd(MODULE_NAME)

        listeners.forEachFast { it.onPostInstall() }
    }

    /**
     * Lets every module store the session of its data recorded by SDK 2.4.0 and older with the data, see
     * [ISplunkSessionManager.migrateLegacySessionIds]. Modules read and write their storage, so do not call it on the
     * main thread. Returns false if a module could not finish.
     *
     * Call it only in the app's main process. Modules attach from ContentProviders, which run only there, so in another
     * process no module migrates its data and the result would let the legacy session history be deleted too early.
     *
     * TODO: Migration (DEMRUM-7196). Remove together with ISplunkSessionManager.migrateLegacySessionIds().
     */
    fun migrateLegacySessionIds(legacySessionId: (timestamp: Long) -> String?): Boolean =
        listeners.toList().map { it.migrateLegacySessionIds(legacySessionId) }.all { it }

    /** Emits the pending session.start after application telemetry has been accepted. */
    fun emitSessionStartIfPending(sessionId: String? = null) {
        sessionStartEmitter.emitIfPending(sessionId)
    }

    fun createSessionManager(agentStorage: IAgentStorage): ISplunkSessionManager =
        SplunkSessionManager(agentStorage) { sessionId, previousSessionId, timestamp ->
            sessionStartEmitter.onSessionCreated(
                sessionId,
                previousSessionId,
                timestamp,
                ScreenNameTracker.screenName
            )
        }

    internal interface Listener {
        fun onSessionManagerReady(sessionManager: ISplunkSessionManager)

        fun onInstall(
            application: Application,
            openTelemetry: OpenTelemetry,
            moduleConfigurations: List<ModuleConfiguration>
        )

        fun onPostInstall()

        fun onInstallSkipped() {}

        fun migrateLegacySessionIds(legacySessionId: (timestamp: Long) -> String?): Boolean = true
    }

    companion object {

        private const val TAG = "AgentIntegration"

        private const val MODULE_NAME = "agent"

        private var instanceInternal: AgentIntegration? = null

        val modules = HashMap<String, Module>()

        var lowestApiLevel: Int = Constants.LOWEST_RUNTIME_API_LEVEL

        @Volatile
        var installStartTimestamp: Long? = null

        @Volatile
        var installStartElapsed: Long? = null

        @Volatile
        var installEndElapsed: Long? = null

        @Volatile
        var onInstallTimingComplete: (() -> Unit)? = null

        val instance: AgentIntegration
            get() = instanceInternal
                ?: throw IllegalStateException("Instance is not created, call createInstance() first")

        fun obtainInstance(context: Context): AgentIntegration {
            if (instanceInternal == null) {
                instanceInternal = AgentIntegration(context)
            }

            return instanceInternal!!
        }

        /** No-ops when no module has attached, so the instance is not created on a no-op install path. */
        fun notifyInstallSkipped() {
            val instance = instanceInternal ?: return

            Logger.d(TAG, "notifyInstallSkipped()")
            instance.listeners.forEachFast { it.onInstallSkipped() }
        }

        fun registerModuleInitializationStart(name: String) {
            val module = modules[name] ?: Module(name)

            if (module.initialization != null) {
                throw IllegalStateException()
            }

            modules[name] = module.copy(
                initialization = Module.Initialization(
                    startTimestamp = System.currentTimeMillis(),
                    startElapsed = SystemClock.elapsedRealtime(),
                    endElapsed = null
                )
            )

            Logger.d(TAG) {
                "registerModuleInitializationStart() module: $name,  startTimestamp:${modules[name]?.initialization?.startTimestamp}, startElapsed:${modules[name]?.initialization?.startElapsed}"
            }
        }

        fun registerModuleInitializationEnd(name: String) {
            val module =
                modules[name] ?: throw IllegalStateException("Initialization start for module '$name' was not called")

            if (module.initialization == null) {
                throw IllegalStateException(
                    "Function registerModuleInitializationStart() for module '$name' was not called"
                )
            }

            modules[name] = module.copy(
                initialization = module.initialization.copy(
                    endElapsed = SystemClock.elapsedRealtime()
                )
            )

            Logger.d(TAG) {
                "registerModuleInitializationEnd() module: $name,  startTimestamp:${modules[name]?.initialization?.startTimestamp}, startElapsed:${modules[name]?.initialization?.startElapsed}, endElapsed:${modules[name]?.initialization?.endElapsed}"
            }
        }
    }
}
