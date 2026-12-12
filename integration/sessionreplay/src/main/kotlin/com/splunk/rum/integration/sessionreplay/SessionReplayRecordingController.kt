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

/** Keeps app requests and session changes in order. */
internal class SessionReplayRecordingController(
    private val startRecorder: () -> Unit,
    private val stopRecorder: () -> Unit,
    /**
     * Starts a new chunk if the recorder has none open. It does not split a chunk that is already recording, so at a
     * rotation without a gap the open chunk runs on until the recorder closes it.
     */
    private val startChunkIfIdle: () -> Unit,
    private val onSamplingChanged: (Boolean) -> Unit
) {
    private var shouldRecord: (() -> Boolean)? = null
    private var sessionId: String? = null
    private var sampledIn = false
    private var recorderStartRequested = false
    private var requested = false

    @Synchronized
    fun install(restoredSessionId: String?, shouldRecord: () -> Boolean) {
        this.shouldRecord = shouldRecord
        sessionId = sessionId ?: restoredSessionId
        if (sessionId != null) applySampling(shouldRecord)
    }

    @Synchronized
    fun start() {
        requested = true
        resumeIfRequested()
    }

    @Synchronized
    fun stop() {
        requested = false
        pauseRecorder()
    }

    @Synchronized
    fun sessionStarted(id: String) {
        if (sessionId == id) return
        sessionId = id
        shouldRecord?.let(::applySampling)
    }

    private fun applySampling(shouldRecord: () -> Boolean) {
        sampledIn = shouldRecord()
        onSamplingChanged(!sampledIn)
        when {
            !sampledIn -> pauseRecorder()
            recorderStartRequested -> startChunkIfIdle()
            else -> resumeIfRequested()
        }
    }

    @Synchronized
    fun sessionEnded(id: String) {
        if (sessionId != id) return
        sessionId = null
        sampledIn = false
        pauseRecorder()
        onSamplingChanged(false)
    }

    private fun resumeIfRequested() {
        if (!requested || !sampledIn) return
        // Let the recorder handle repeated starts so the app can retry after a failed attempt.
        startRecorder()
        recorderStartRequested = true
    }

    private fun pauseRecorder() {
        if (!recorderStartRequested) return
        recorderStartRequested = false
        stopRecorder()
    }
}
