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

import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants
import com.splunk.rum.integration.agent.internal.processor.SessionIdSpanProcessor
import com.splunk.rum.integration.agent.internal.session.ISplunkSessionManager
import com.splunk.rum.integration.agent.internal.session.NoOpSplunkSessionManager
import io.opentelemetry.context.Context
import io.opentelemetry.sdk.trace.ReadWriteSpan
import io.opentelemetry.sdk.trace.ReadableSpan
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.SpanProcessor
import io.opentelemetry.sdk.trace.data.SpanData
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Test

class SessionReplayRecordingMarkerTest {

    @Test
    fun `a late recording marker keeps the validated chunk ID in both modes`() {
        for (allowBackgroundSessions in listOf(false, true)) {
            val manager = object : ISplunkSessionManager by NoOpSplunkSessionManager {
                override val allowBackgroundSessionCreation = allowBackgroundSessions
                override val sessionId = "session-b"
                override val previousSessionId = "session-a"
            }
            val spans = mutableListOf<SpanData>()
            val collector = object : SpanProcessor {
                override fun isStartRequired() = false
                override fun onStart(parentContext: Context, span: ReadWriteSpan) = Unit
                override fun isEndRequired() = true
                override fun onEnd(span: ReadableSpan) {
                    spans += span.toSpanData()
                }
            }
            SdkTracerProvider.builder()
                .addSpanProcessor(SessionIdSpanProcessor(manager))
                .addSpanProcessor(collector)
                .build()
                .use { provider ->
                    emitSessionReplayRecordingMarker(
                        provider.get(GlobalRumConstants.RUM_TRACER_NAME),
                        "session-a",
                        123L
                    )
                }

            val marker = spans.single()
            assertEquals("session-a", marker.attributes.get(GlobalRumConstants.SESSION_ID_KEY))
            assertEquals(RumConstants.SESSION_REPLAY_IS_RECORDING_EVENT_NAME, marker.name)
            assertEquals(TimeUnit.MILLISECONDS.toNanos(123L), marker.startEpochNanos)
            assertEquals(marker.startEpochNanos, marker.endEpochNanos)
        }
    }
}
