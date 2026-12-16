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

package com.splunk.rum.integration.sessionreplay

import android.app.Application
import com.splunk.android.instrumentation.recording.core.api.Metadata
import com.splunk.android.instrumentation.recording.core.api.SessionReplay
import com.splunk.rum.agent.common.otel.SplunkOpenTelemetrySdk
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants
import com.splunk.rum.integration.agent.internal.AgentIntegration
import com.splunk.rum.integration.agent.internal.processor.SessionReplaySessionIdLogProcessor
import com.splunk.rum.integration.agent.internal.session.ISplunkSessionManager
import com.splunk.rum.integration.agent.internal.session.SessionSnapshot
import com.splunk.rum.integration.agent.internal.session.SplunkSessionManager
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.context.Context
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.logs.LogRecordProcessor
import io.opentelemetry.sdk.logs.ReadWriteLogRecord
import io.opentelemetry.sdk.logs.SdkLoggerProvider
import io.opentelemetry.sdk.logs.data.LogRecordData
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class SessionReplayModuleIntegrationTest {

    private val application: Application = RuntimeEnvironment.getApplication()
    private val emittedRecords = CopyOnWriteArrayList<LogRecordData>()
    private val sessionManager = FakeSessionManager(sessionId = "current-session")
    private lateinit var openTelemetry: OpenTelemetrySdk

    @Before
    fun setUp() {
        openTelemetry = OpenTelemetrySdk.builder()
            .setLoggerProvider(
                SdkLoggerProvider.builder()
                    .addLogRecordProcessor(SessionReplaySessionIdLogProcessor())
                    .addLogRecordProcessor(RecordingLogRecordProcessor(emittedRecords))
                    .build()
            )
            .build()
        SplunkOpenTelemetrySdk.instance = openTelemetry

        SessionReplayModuleIntegration.attach(application)
        AgentIntegration.modules.clear()
        AgentIntegration.obtainInstance(application).install(
            application = application,
            openTelemetry = openTelemetry,
            sessionManager = sessionManager,
            moduleConfigurations = listOf(SessionReplayModuleConfiguration(samplingRate = 1f)),
            globalAttributes = Attributes.empty()
        )
    }

    @After
    fun tearDown() {
        SessionReplay.instance.tag = null
        SplunkOpenTelemetrySdk.instance = null
        openTelemetry.shutdown()
    }

    @Test
    fun `install tags new recordings with the current session`() {
        assertEquals("current-session", SessionReplay.instance.tag)
    }

    @Test
    fun `session change tags new recordings with the new session`() {
        sessionManager.changeSession("next-session")

        assertEquals("next-session", SessionReplay.instance.tag)
    }

    @Test
    fun `data is emitted with the session it was recorded in`() {
        sessionManager.changeSession("session-after-recording")
        sessionManager.legacySessionIds = { "legacy-session" }

        val accepted = deliver(Metadata(startUnixMs = 1_000L, endUnixMs = 2_000L, userActivity = null, tag = "tagged"))

        assertTrue(accepted)
        val record = sessionReplayRecords().single()
        assertEquals("tagged", record.attributes.get(GlobalRumConstants.SESSION_ID_KEY))
        assertEquals("tagged", record.attributes.get(SESSION_RUM_ID_KEY))
        assertEquals("tagged", record.attributes.get(SCRIPT_INSTANCE_KEY))
        assertEquals(1_000L, TimeUnit.NANOSECONDS.toMillis(record.timestampEpochNanos))
        assertEquals("tagged", isRecordingEvents().single().attributes.get(GlobalRumConstants.SESSION_ID_KEY))
    }

    @Test
    fun `data recorded by SDK 2_4_0 and older gets its session from the legacy session history`() {
        sessionManager.legacySessionIds = { timestamp -> if (timestamp == 1_500L) "legacy-session" else null }

        val accepted = deliver(Metadata(startUnixMs = 1_500L, endUnixMs = 2_000L, userActivity = null, tag = null))

        assertTrue(accepted)
        val record = sessionReplayRecords().single()
        assertEquals("legacy-session", record.attributes.get(GlobalRumConstants.SESSION_ID_KEY))
        assertEquals("legacy-session", record.attributes.get(SESSION_RUM_ID_KEY))
        assertEquals("legacy-session", isRecordingEvents().single().attributes.get(GlobalRumConstants.SESSION_ID_KEY))
    }

    @Test
    fun `data without a known session is dropped`() {
        sessionManager.legacySessionIds = { null }

        val accepted = deliver(Metadata(startUnixMs = 1_500L, endUnixMs = 2_000L, userActivity = null, tag = null))

        assertFalse(accepted)
        assertTrue("nothing is emitted for the data", emittedRecords.isEmpty())
    }

    private fun deliver(metadata: Metadata): Boolean =
        SessionReplay.instance.dataListeners.single().onData(byteArrayOf(1, 2, 3), metadata)

    private fun sessionReplayRecords(): List<LogRecordData> = emittedRecords.filter {
        it.instrumentationScopeInfo.name == GlobalRumConstants.SESSION_REPLAY_INSTRUMENTATION_SCOPE_NAME
    }

    private fun isRecordingEvents(): List<LogRecordData> = emittedRecords.filter {
        it.attributes.get(GlobalRumConstants.LOG_EVENT_NAME_KEY) == RumConstants.SESSION_REPLAY_IS_RECORDING_EVENT_NAME
    }

    private companion object {
        val SESSION_RUM_ID_KEY: AttributeKey<String> = AttributeKey.stringKey("splunk.rumSessionId")
        val SCRIPT_INSTANCE_KEY: AttributeKey<String> = AttributeKey.stringKey("splunk.scriptInstance")
    }

    private class RecordingLogRecordProcessor(private val records: MutableList<LogRecordData>) : LogRecordProcessor {
        override fun onEmit(context: Context, logRecord: ReadWriteLogRecord) {
            records += logRecord.toLogRecordData()
        }
    }

    private class FakeSessionManager(override var sessionId: String) : ISplunkSessionManager {
        var legacySessionIds: (Long) -> String? = { null }

        override val sessionStart: Long = 0L
        override val sessionLastActivity: Long = 0L
        override val sessionSnapshot: SessionSnapshot
            get() = SessionSnapshot(sessionId, sessionStart, sessionLastActivity)
        override val previousSessionId: String? = null
        override val sessionListeners: MutableSet<SplunkSessionManager.SessionListener> = HashSet()

        override fun install(application: Application) = Unit
        override fun trackSessionActivity() = Unit
        override fun reset() = Unit
        override fun legacySessionId(timestamp: Long): String? = legacySessionIds(timestamp)

        fun changeSession(newSessionId: String) {
            sessionId = newSessionId
            sessionListeners.toList().forEach { it.onSessionChanged(newSessionId, System.currentTimeMillis()) }
        }
    }
}
