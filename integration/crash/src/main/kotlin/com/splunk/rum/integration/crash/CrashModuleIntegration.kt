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

package com.splunk.rum.integration.crash

import android.app.Application
import com.splunk.rum.agent.common.otel.SplunkOpenTelemetrySdk
import com.splunk.rum.common.logger.Logger
import com.splunk.rum.instrumentation.crash.internal.CrashReporterInstrumentation
import com.splunk.rum.instrumentation.crash.internal.extractor.RumCrashAttributesExtractor
import com.splunk.rum.integration.agent.common.module.ModuleConfiguration
import com.splunk.rum.integration.agent.common.module.find
import com.splunk.rum.integration.agent.internal.legacy.LegacyCrashModuleConfiguration
import com.splunk.rum.integration.agent.internal.module.ModuleIntegration
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.sdk.OpenTelemetrySdk
import java.util.concurrent.TimeUnit

internal object CrashModuleIntegration : ModuleIntegration<CrashModuleConfiguration>(
    defaultModuleConfiguration = CrashModuleConfiguration()
) {

    private const val TAG = "CrashIntegration"

    private class FatalRuntime(val sdk: OpenTelemetrySdk, val recorder: ReactNativeFatalCrashRecorder)

    @Volatile
    private var fatalRuntime: FatalRuntime? = null

    val activeFatalRecorder: ReactNativeFatalCrashRecorder?
        get() = fatalRuntime?.takeIf { it.sdk === SplunkOpenTelemetrySdk.instance }?.recorder

    override fun onInstallSkipped() {
        fatalRuntime = null
    }

    override fun onInstall(
        application: Application,
        openTelemetry: OpenTelemetry,
        moduleConfigurations: List<ModuleConfiguration>
    ) {
        fatalRuntime = null
        Logger.d(TAG, "onInstall()")

        val isEnabled =
            moduleConfigurations.find<LegacyCrashModuleConfiguration>()?.isEnabled ?: moduleConfiguration.isEnabled

        val marker = if (isEnabled) ReactNativeFatalCrashMarker() else null
        val sdk = openTelemetry as? OpenTelemetrySdk
        val installation = sdk?.let { createFatalRuntime(it, marker) }

        if (marker != null) {
            Logger.d(TAG, "Installing crash reporter")
            val crashReporterInstrumentation = CrashReporterInstrumentation()
            crashReporterInstrumentation.addAttributesExtractor(RumCrashAttributesExtractor(application))
            crashReporterInstrumentation.install(application, openTelemetry) { throwable ->
                installation != null &&
                    activeFatalRecorder === installation.recorder &&
                    marker.consumeIfMatching(throwable)
            }
        } else {
            Logger.d(TAG, "Crash reporting is disabled")
        }
        fatalRuntime = installation
    }

    private fun createFatalRuntime(sdk: OpenTelemetrySdk, marker: ReactNativeFatalCrashMarker?): FatalRuntime {
        val sessions = sessionManager
        val provider = sdk.sdkTracerProvider
        val recorder = ReactNativeFatalCrashRecorder(
            tracer = { provider.get("splunk-crash-report") },
            sessionId = { sessions.sessionId },
            persistence = FatalCrashPersistence { span, remainingMillis ->
                span.end()
                val remaining = remainingMillis()
                if (remaining > 0) {
                    // Give the normal local exporter a chance to save the span before process exit.
                    provider.forceFlush().join(remaining, TimeUnit.MILLISECONDS)
                }
                // The current exporter cannot confirm that this exact span was saved.
                false
            },
            marker = marker,
            isActive = { fatalRuntime?.sdk === sdk && SplunkOpenTelemetrySdk.instance === sdk }
        )
        return FatalRuntime(sdk, recorder)
    }
}
