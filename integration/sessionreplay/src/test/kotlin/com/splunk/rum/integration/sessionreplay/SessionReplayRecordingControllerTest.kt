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

import org.junit.Assert.assertEquals
import org.junit.Test

class SessionReplayRecordingControllerTest {

    private val actions = mutableListOf<String>()
    private val controller = SessionReplayRecordingController(
        { actions += "start" },
        { actions += "stop" },
        { actions += "start-chunk-if-idle" },
        { actions += "sampled-out=$it" }
    )

    @Test
    fun `waits for installation and uses the configured rate for an early session`() {
        controller.sessionStarted("a")
        controller.start()
        assertEquals(emptyList<String>(), actions)

        controller.install("old") { false }

        assertEquals(listOf("sampled-out=true"), actions)
    }

    @Test
    fun `records only after a session starts and resumes after a gap`() {
        controller.install(null) { true }
        controller.start()
        assertEquals(emptyList<String>(), actions)
        controller.sessionStarted("a")
        controller.sessionEnded("a")
        controller.sessionEnded("a")
        controller.sessionStarted("b")
        controller.sessionEnded("a")

        assertEquals(
            listOf("sampled-out=false", "start", "stop", "sampled-out=false", "sampled-out=false", "start"),
            actions
        )
    }

    @Test
    fun `explicit start retries after the recorder fails to start`() {
        var storageAvailable = false
        var isRecording = false
        val controller = SessionReplayRecordingController(
            {
                if (storageAvailable) isRecording = true
            },
            { isRecording = false },
            { actions += "start-chunk-if-idle" },
            {}
        )
        controller.install("a") { true }
        controller.start()
        assertEquals(false, isRecording)

        storageAvailable = true
        controller.start()
        assertEquals(true, isRecording)

        controller.sessionEnded("a")
        assertEquals(false, isRecording)
    }

    @Test
    fun `explicit stop in a gap clears the pending request`() {
        controller.install(null) { true }
        controller.start()
        controller.sessionStarted("a")
        controller.sessionEnded("a")
        controller.stop()
        controller.sessionStarted("b")

        assertEquals(listOf("start", "stop"), actions.filterNot { it.startsWith("sampled-out=") })
    }

    @Test
    fun `new session is sampled separately and stays stopped when sampled out`() {
        var sampledIn = true
        controller.install(null) { sampledIn }
        controller.start()
        controller.sessionStarted("a")
        controller.sessionEnded("a")
        sampledIn = false
        controller.sessionStarted("b")

        assertEquals(listOf("sampled-out=false", "start", "stop", "sampled-out=false", "sampled-out=true"), actions)
    }

    @Test
    fun `restored session can record and rotation without a gap asks for a chunk if idle`() {
        controller.install("a") { true }
        controller.start()
        controller.sessionStarted("b")

        assertEquals(listOf("sampled-out=false", "start", "sampled-out=false", "start-chunk-if-idle"), actions)
    }
}
