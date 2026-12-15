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

package com.splunk.rum.integration.sessionreplay

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import com.splunk.android.instrumentation.recording.core.api.DataListener
import com.splunk.android.instrumentation.recording.core.api.Metadata
import com.splunk.android.instrumentation.recording.core.api.SessionReplay
import com.splunk.android.instrumentation.recording.wireframe.canvas.compose.SessionReplayDrawModifier
import com.splunk.rum.agent.common.otel.SplunkOpenTelemetrySdk
import com.splunk.rum.agent.common.otel.extensions.containsAny
import com.splunk.rum.agent.common.otel.extensions.toInstant
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants
import com.splunk.rum.agent.common.otel.internal.SdkAssignedSession
import com.splunk.rum.agent.common.otel.internal.SessionReplayLogSession
import com.splunk.rum.common.logger.Logger
import com.splunk.rum.integration.agent.common.module.ModuleConfiguration
import com.splunk.rum.integration.agent.internal.identification.ComposeElementIdentification
import com.splunk.rum.integration.agent.internal.identification.ComposeElementIdentification.OrderPriority
import com.splunk.rum.integration.agent.internal.module.ModuleIntegration
import com.splunk.rum.integration.agent.internal.utils.runIfComposeUiExists
import com.splunk.rum.integration.sessionreplay.api.SessionReplay as SplunkSessionReplay
import com.splunk.rum.integration.sessionreplay.api.Status
import com.splunk.rum.integration.sessionreplay.index.TimeIndex
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.common.Value
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.context.Context as OtelContext
import java.util.concurrent.TimeUnit

internal object SessionReplayModuleIntegration : ModuleIntegration<SessionReplayModuleConfiguration>(
    defaultModuleConfiguration = SessionReplayModuleConfiguration()
) {
    private const val TAG = "SessionReplayIntegration"

    private val captureLock = Any()
    private val isRecordingForSessions = mutableSetOf<String>()
    private val timeIndex = TimeIndex<Long>()
    private val runtimeState = RuntimeState()
    private val recorderHandler = Handler(Looper.getMainLooper())
    private val recorder = SessionReplayRecordingController(
        { SessionReplay.instance.start() },
        { SessionReplay.instance.stop() },
        // newDataChunk() starts a chunk only when none is open. It does not split the open chunk.
        { SessionReplay.instance.newDataChunk() },
        ::updateSamplingStatus
    )

    override val observesSessionChanges: Boolean = true

    override fun onAttach(context: Context) {
        Logger.d(TAG, "onAttach()")

        setupComposeIdentification()
    }

    override fun onInstall(
        application: Application,
        openTelemetry: OpenTelemetry,
        moduleConfigurations: List<ModuleConfiguration>
    ) {
        Logger.d(TAG, "onInstall()")
        runtimeState.moduleConfiguration = moduleConfiguration
        SplunkSessionReplay.createInstance(runtimeState, recorder::start, recorder::stop)

        with(SessionReplay.instance) {
            dataListeners += sessionReplayDataListener

            // For Splunk agents, the WebView must not be sensitive by default.
            sensitivity.setViewClassSensitivity(WebView::class.java, null)
        }

        val restoredId = if (sessionManager.allowBackgroundSessionCreation) sessionManager.sessionIdAtInstall else null
        val samplingRate = moduleConfiguration.samplingRate
        recorderHandler.post { recorder.install(restoredId) { samplingRate > Math.random() } }
    }

    override fun onSessionStart(session: SdkAssignedSession, timestamp: Long) {
        synchronized(captureLock) { timeIndex.putAt(timestamp.toInstant(), 1) }
        // Session manager callbacks can run under its lock. Run recorder work after the callback.
        recorderHandler.post { recorder.sessionStarted(session.id) }
    }

    override fun onSessionEnd(sessionId: String, timestamp: Long) {
        recorderHandler.post { recorder.sessionEnded(sessionId) }
    }

    private fun updateSamplingStatus(disabled: Boolean) {
        val existing = runtimeState.statusOverride as? Status.NotRecording
        if (disabled) {
            runtimeState.statusOverride = Status.NotRecording(Status.NotRecording.Cause.DISABLED_BY_SAMPLING)
        } else if (existing?.cause == Status.NotRecording.Cause.DISABLED_BY_SAMPLING) {
            runtimeState.statusOverride = null
        }
    }

    private fun setupComposeIdentification() {
        runIfComposeUiExists {
            ComposeElementIdentification.insertModifierIfNeeded(
                SessionReplayDrawModifier::class,
                OrderPriority.HIGH
            ) { id, isSensitive, _ ->
                SessionReplayDrawModifier(id, isSensitive)
            }
        }
    }

    private val sessionReplayDataListener = object : DataListener {
        override fun onData(data: ByteArray, metadata: Metadata): Boolean {
            Logger.d(TAG, "onData()")

            val instance = SplunkOpenTelemetrySdk.instance ?: return false

            val sessionId = sessionManager.sessionIdForReplay(metadata.startUnixMs, metadata.endUnixMs)
                ?: return false

            val (index, reportRecording) = synchronized(captureLock) {
                val chunkIndex = timeIndex.getAt(metadata.startUnixMs.toInstant()) ?: 1
                timeIndex.putAt((metadata.endUnixMs - 1).toInstant(), chunkIndex + 1)
                chunkIndex to isRecordingForSessions.add(sessionId)
            }

            val metadataJson = metadata.toJSONObject()
            metadataJson.put("displayWireframe", shouldDisplayWireframe(globalAttributes))

            val attributes = Attributes.of(
                GlobalRumConstants.LOG_EVENT_NAME_KEY, RumConstants.SESSION_REPLAY_DATA_EVENT_NAME,
                RumConstants.SESSION_REPLAY_TOTAL_CHUNKS_KEY, 1.0,
                RumConstants.SESSION_REPLAY_CHUNK_KEY, 1.0,
                RumConstants.SESSION_REPLAY_EVENT_INDEX_KEY, index,
                RumConstants.SESSION_REPLAY_OFFSET_KEY, index.toDouble(),
                RumConstants.SESSION_REPLAY_SEGMENT_METADATA_KEY, metadataJson.toString()
            )

            val sessionReplayDataBuilder = instance.sdkLoggerProvider
                .loggerBuilder(GlobalRumConstants.SESSION_REPLAY_INSTRUMENTATION_SCOPE_NAME)
                .build()
                .logRecordBuilder()

            sessionReplayDataBuilder.setBody(Value.of(data))
                .setTimestamp(metadata.startUnixMs, TimeUnit.MILLISECONDS)
                .setAllAttributes(attributes)
                .setAttribute(SessionReplayLogSession.VALIDATED_ID, sessionId)
                .setAttribute(GlobalRumConstants.SESSION_ID_KEY, sessionId)
                .setAttribute(SessionReplayLogSession.RUM_ID, sessionId)
                .setAttribute(SessionReplayLogSession.SCRIPT_INSTANCE, sessionId.take(16))
                .emit()

            if (reportRecording) {
                emitSessionReplayRecordingMarker(
                    instance.getTracer(GlobalRumConstants.RUM_TRACER_NAME),
                    sessionId,
                    metadata.startUnixMs
                )
            }

            return true
        }

        private fun shouldDisplayWireframe(attributes: Attributes): Boolean = !attributes.containsAny(
            "splunk.agent.internal.sessionReplay.hideWireframe"
        )
    }

    internal class RuntimeState {
        @Volatile
        var moduleConfiguration: SessionReplayModuleConfiguration? = null

        @Volatile
        var statusOverride: Status? = null
    }
}

internal fun emitSessionReplayRecordingMarker(tracer: Tracer, sessionId: String, timestampMs: Long) {
    val context = OtelContext.current().with(SdkAssignedSession.CONTEXT_KEY, SdkAssignedSession(sessionId, null))
    tracer.spanBuilder(RumConstants.SESSION_REPLAY_IS_RECORDING_EVENT_NAME)
        .setParent(context)
        .setStartTimestamp(timestampMs, TimeUnit.MILLISECONDS)
        .setAttribute(GlobalRumConstants.COMPONENT_KEY, RumConstants.COMPONENT_SESSION_REPLAY)
        .setAttribute(RumConstants.SESSION_REPLAY_KEY, RumConstants.SESSION_REPLAY_PROVIDER)
        .startSpan()
        .end(timestampMs, TimeUnit.MILLISECONDS)
}
