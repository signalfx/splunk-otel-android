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

package com.splunk.rum.integration.applicationlifecycle

import android.app.Application
import com.splunk.rum.agent.common.otel.SplunkOpenTelemetrySdk
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.APP_STATE_KEY
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.PREVIOUS_SESSION_ID_KEY
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.SESSION_ID_KEY
import com.splunk.rum.agent.common.otel.internal.SdkAssignedSession
import com.splunk.rum.common.utils.AppStateObserver
import com.splunk.rum.integration.agent.internal.AgentIntegration
import com.splunk.rum.integration.agent.internal.session.ISplunkSessionManager
import com.splunk.rum.integration.agent.internal.session.SessionSnapshot
import com.splunk.rum.integration.agent.internal.session.SplunkSessionManager
import com.splunk.rum.integration.applicationlifecycle.model.AppState
import com.splunk.rum.integration.applicationlifecycle.model.ApplicationLifecycleData
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.logs.SdkLoggerProvider
import io.opentelemetry.sdk.logs.data.LogRecordData
import io.opentelemetry.sdk.logs.export.LogRecordExporter
import io.opentelemetry.sdk.logs.export.SimpleLogRecordProcessor
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class ForegroundLifecycleTelemetryTest {
    private val exported = CopyOnWriteArrayList<LogRecordData>()

    private val manager = object : ISplunkSessionManager {
        override val allowBackgroundSessionCreation = false
        var currentId: String? = null
        var predecessorId: String? = null
        var beforeStartupSessionRead: (() -> Unit)? = null

        override fun currentStartupSession(): SdkAssignedSession? {
            val callback = beforeStartupSessionRead
            beforeStartupSessionRead = null
            callback?.invoke()
            return super.currentStartupSession()
        }
        override val sessionId: String? get() = currentId
        override val sessionStart: Long? get() = null
        override val sessionLastActivity: Long? get() = null
        override val sessionSnapshot: SessionSnapshot? get() = null
        override val previousSessionId: String? get() = predecessorId
        override val sessionListeners = mutableSetOf<SplunkSessionManager.SessionListener>()
        override fun install(application: Application) = Unit
        override fun trackSessionActivity() = Unit
        override fun reset() = Unit
        override fun sessionId(timestamp: Long): String? = currentId
    }

    @After
    fun tearDown() {
        SplunkOpenTelemetrySdk.instance?.sdkLoggerProvider?.shutdown()
            ?.join(5, TimeUnit.SECONDS)
        SplunkOpenTelemetrySdk.instance = null
        AgentIntegration.modules.clear()
        AppStateObserver.detach()
        AppStateObserver.listeners.clear()
        ApplicationLifecycleModuleIntegration.disableAndRemoveListener()
    }

    private fun installWithEarlyEvents() {
        val exporter = object : LogRecordExporter {
            override fun export(logs: MutableCollection<LogRecordData>): CompletableResultCode {
                exported.addAll(logs)
                return CompletableResultCode.ofSuccess()
            }

            override fun flush() = CompletableResultCode.ofSuccess()
            override fun shutdown() = CompletableResultCode.ofSuccess()
        }
        val provider = SdkLoggerProvider.builder()
            .addLogRecordProcessor(SimpleLogRecordProcessor.create(exporter))
            .build()
        val sdk = OpenTelemetrySdk.builder().setLoggerProvider(provider).build()
        SplunkOpenTelemetrySdk.instance = sdk

        val application: Application = RuntimeEnvironment.getApplication()
        // Other tests can leave the singleton disabled. Start before SDK install.
        val module = ApplicationLifecycleModuleIntegration
        module.javaClass.getDeclaredField("canReport").apply { isAccessible = true }.set(module, null)
        ApplicationLifecycleModuleIntegration.attach(application)
        ApplicationLifecycleModuleIntegration.reportEvent(ApplicationLifecycleData(1_000L, AppState.CREATED))
        ApplicationLifecycleModuleIntegration.reportEvent(ApplicationLifecycleData(2_000L, AppState.FOREGROUND))
        AgentIntegration.obtainInstance(application).install(
            application,
            sdk,
            manager,
            listOf(ApplicationLifecycleModuleConfiguration()),
            Attributes.empty()
        )
    }

    @Test
    fun `install and session callback only report early events once`() {
        manager.beforeStartupSessionRead = {
            manager.currentId = "A"
            manager.sessionListeners.forEach { it.onSessionStarted(SdkAssignedSession("A", null), 3_000L) }
        }

        installWithEarlyEvents()

        assertEquals(listOf("A", "A"), exported.map { it.attributes.get(SESSION_ID_KEY) })
        assertEquals(listOf(1_000L, 2_000L), exported.map { TimeUnit.NANOSECONDS.toMillis(it.timestampEpochNanos) })
        assertEquals(listOf("created", "foreground"), exported.map { it.attributes.get(APP_STATE_KEY) })
    }

    @Test
    fun `early lifecycle events keep their timestamps and foreground session`() {
        installWithEarlyEvents()
        assertTrue(exported.isEmpty())

        manager.currentId = "A"
        manager.predecessorId = "newer-manager-state"
        manager.sessionListeners.forEach { it.onSessionStarted(SdkAssignedSession("A", null), 3_000L) }

        assertEquals(listOf("A", "A"), exported.map { it.attributes.get(SESSION_ID_KEY) })
        assertEquals(listOf(1_000L, 2_000L), exported.map { TimeUnit.NANOSECONDS.toMillis(it.timestampEpochNanos) })
        assertEquals(listOf("created", "foreground"), exported.map { it.attributes.get(APP_STATE_KEY) })
        exported.forEach { assertNull(it.attributes.get(PREVIOUS_SESSION_ID_KEY)) }

        manager.predecessorId = "A"
        manager.currentId = "B"
        ApplicationLifecycleModuleIntegration.reportEvent(ApplicationLifecycleData(3_500L, AppState.BACKGROUND))
        assertEquals("B", exported.last().attributes.get(SESSION_ID_KEY))
        assertEquals("A", exported.last().attributes.get(PREVIOUS_SESSION_ID_KEY))

        manager.currentId = null
        ApplicationLifecycleModuleIntegration.reportEvent(ApplicationLifecycleData(4_000L, AppState.CREATED))
        ApplicationLifecycleModuleIntegration.appStateListenerReference.onAppClosed()
        manager.currentId = "B"
        manager.sessionListeners.forEach { it.onSessionStarted(SdkAssignedSession("B", null), 5_000L) }
        assertEquals(3, exported.size)

        manager.currentId = null
        ApplicationLifecycleModuleIntegration.reportEvent(ApplicationLifecycleData(6_000L, AppState.CREATED))
        ApplicationLifecycleModuleIntegration.reportEvent(ApplicationLifecycleData(7_000L, AppState.FOREGROUND))
        ApplicationLifecycleModuleIntegration.reportEvent(ApplicationLifecycleData(8_000L, AppState.BACKGROUND))
        manager.currentId = "C"
        manager.predecessorId = null
        manager.sessionListeners.forEach { it.onSessionStarted(SdkAssignedSession("C", null), 9_000L) }
        assertEquals(3, exported.size)

        ApplicationLifecycleModuleIntegration.reportEvent(ApplicationLifecycleData(10_000L, AppState.FOREGROUND))
        assertEquals(4, exported.size)
        assertEquals("C", exported.last().attributes.get(SESSION_ID_KEY))
        assertEquals("foreground", exported.last().attributes.get(APP_STATE_KEY))
        assertEquals(10_000L, TimeUnit.NANOSECONDS.toMillis(exported.last().timestampEpochNanos))
    }
}
