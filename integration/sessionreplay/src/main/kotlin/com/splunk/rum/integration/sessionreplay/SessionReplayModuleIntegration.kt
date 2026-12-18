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
import android.webkit.WebView
import com.splunk.android.instrumentation.recording.core.api.DataListener
import com.splunk.android.instrumentation.recording.core.api.Metadata
import com.splunk.android.instrumentation.recording.core.api.SessionReplay
import com.splunk.android.instrumentation.recording.wireframe.canvas.compose.SessionReplayDrawModifier
import com.splunk.rum.agent.common.otel.SplunkOpenTelemetrySdk
import com.splunk.rum.agent.common.otel.extensions.containsAny
import com.splunk.rum.agent.common.otel.extensions.toInstant
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants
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
import java.util.concurrent.TimeUnit

internal object SessionReplayModuleIntegration : ModuleIntegration<SessionReplayModuleConfiguration>(
    defaultModuleConfiguration = SessionReplayModuleConfiguration()
) {
    private const val TAG = "SessionReplayIntegration"

    private val isRecordingForSessions: MutableSet<String> = mutableSetOf()

    private var timeIndex: TimeIndex<Long> = TimeIndex()

    private var currentSessionId: String? = null
    private var isPendingSessionChange = false
    private var isInstalled = false
    private val runtimeState = RuntimeState()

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
        timeIndex.put(1)

        runtimeState.moduleConfiguration = moduleConfiguration
        SplunkSessionReplay.createInstance(runtimeState)

        with(SessionReplay.instance) {
            tag = sessionManager.sessionId
            dataListeners += sessionReplayDataListener

            // For Splunk agents, the WebView must not be sensitive by default.
            sensitivity.setViewClassSensitivity(WebView::class.java, null)

            if (moduleConfiguration.isEnabled) {
                processStoredData()
            }
        }

        isInstalled = true

        if (isPendingSessionChange) {
            isPendingSessionChange = false
            processSessionChange()
        }
    }

    override fun onSessionChange(sessionId: String) {
        super.onSessionChange(sessionId)

        Logger.d(TAG, "onSessionChange()")
        SessionReplay.instance.tag = sessionId
        currentSessionId = sessionId
        timeIndex.put(1)

        processSessionChange()
    }

    private fun processSessionChange() {
        if (!isInstalled) {
            isPendingSessionChange = true
            return
        }

        val sampledOut = moduleConfiguration.samplingRate <= Math.random()

        if (sampledOut) {
            Logger.d(TAG) {
                "onSessionChange() - Session replay for session '$currentSessionId' is disabled due to sampling rate"
            }

            if (runtimeState.isRecordingRequested && !runtimeState.isSessionDisabledBySampling) {
                SessionReplay.instance.stop()
            }

            runtimeState.isSessionDisabledBySampling = true
            runtimeState.statusOverride = Status.NotRecording(
                cause = Status.NotRecording.Cause.DISABLED_BY_SAMPLING
            )

            return
        }

        val wasSampledOut = runtimeState.isSessionDisabledBySampling
        runtimeState.isSessionDisabledBySampling = false

        if ((runtimeState.statusOverride as? Status.NotRecording)?.cause ==
            Status.NotRecording.Cause.DISABLED_BY_SAMPLING
        ) {
            runtimeState.statusOverride = null
        }

        when {
            wasSampledOut && runtimeState.isRecordingRequested ->
                SessionReplay.instance.start()
            runtimeState.isRecordingRequested ->
                SessionReplay.instance.newDataChunk()
            else -> Unit
        }
    }

    /**
     * Tags the stored data recorded by SDK 2.4.0 and older, which has no tag, see [SessionReplay.tagStoredData].
     *
     * TODO: Migration (DEMRUM-7196). Remove together with ModuleIntegration.migrateLegacySessionIds().
     */
    override fun migrateLegacySessionIds(legacySessionId: (timestamp: Long) -> String?): Boolean =
        SessionReplay.instance.tagStoredData(legacySessionId)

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

    /**
     * Emits the data with the session it was recorded in, see [Metadata.tag].
     *
     * TODO: Migration (DEMRUM-7196). Data recorded by SDK 2.4.0 and older has no tag until [migrateLegacySessionIds]
     *  adds one, so its session comes from ISplunkSessionManager.legacySessionId(). Once such data can no longer
     *  arrive, use only [Metadata.tag] and remove ISplunkSessionManager.legacySessionId().
     */
    private val sessionReplayDataListener = object : DataListener {
        override fun onData(data: ByteArray, metadata: Metadata): Boolean {
            Logger.d(TAG, "onData()")

            val instance = SplunkOpenTelemetrySdk.instance ?: return false

            val sessionId = metadata.tag ?: sessionManager.legacySessionId(metadata.startUnixMs)

            if (sessionId == null) {
                Logger.w(TAG, "onData() - No session found for data starting at ${metadata.startUnixMs}, dropping it")
                return false
            }

            val index = timeIndex.getAt(metadata.startUnixMs.toInstant()) ?: 1
            timeIndex.putAt((metadata.endUnixMs - 1).toInstant(), index + 1)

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
                .setAttribute(GlobalRumConstants.SESSION_ID_KEY, sessionId)
                .emit()

            if (!isRecordingForSessions.contains(sessionId)) {
                isRecordingForSessions.add(sessionId)
                instance.sdkLoggerProvider
                    .get(GlobalRumConstants.RUM_TRACER_NAME)
                    .logRecordBuilder()
                    .setTimestamp(metadata.startUnixMs, TimeUnit.MILLISECONDS)
                    .setAttribute(
                        GlobalRumConstants.LOG_EVENT_NAME_KEY,
                        RumConstants.SESSION_REPLAY_IS_RECORDING_EVENT_NAME
                    )
                    .setAttribute(GlobalRumConstants.COMPONENT_KEY, RumConstants.COMPONENT_SESSION_REPLAY)
                    .setAttribute(RumConstants.SESSION_REPLAY_KEY, RumConstants.SESSION_REPLAY_PROVIDER)
                    .setAttribute(GlobalRumConstants.SESSION_ID_KEY, sessionId)
                    .emit()
            }

            return true
        }

        private fun shouldDisplayWireframe(attributes: Attributes): Boolean = !attributes.containsAny(
            "splunk.agent.internal.sessionReplay.hideWireframe"
        )
    }

    internal data class RuntimeState(
        var moduleConfiguration: SessionReplayModuleConfiguration? = null,
        var statusOverride: Status? = null,
        var isRecordingRequested: Boolean = false,
        var isSessionDisabledBySampling: Boolean = false
    )
}
