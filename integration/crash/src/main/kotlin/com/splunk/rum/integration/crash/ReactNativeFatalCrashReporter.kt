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

package com.splunk.rum.integration.crash

import android.os.SystemClock
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants
import com.splunk.rum.common.logger.Logger
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.Tracer
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Fatal JavaScript crash entry point for the React Native bridge. This API is reserved for the hybrid SDK.
 */
object ReactNativeFatalCrashReporter {

    /**
     * Records the JavaScript [type], [message], and raw [stacktrace] plus the bridge's [attributes].
     *
     * Waits within [timeoutMillis], capped at two seconds, for exact-span local persistence.
     * Returns true only after confirmation, and requires a suppression marker if native crash capture is enabled.
     */
    @JvmStatic
    @JvmOverloads
    fun record(
        type: String,
        message: String,
        stacktrace: String,
        attributes: Attributes,
        timeoutMillis: Long = MAX_TIMEOUT_MILLIS
    ): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMillis.coerceIn(0, MAX_TIMEOUT_MILLIS)
        return CrashModuleIntegration.activeFatalRecorder?.record(type, message, stacktrace, attributes, deadline)
            ?: false
    }
}

internal fun interface FatalCrashPersistence {
    /**
     * Ends [span] exactly once. A confirming implementation registers the exact span before ending it
     * and returns true only after that span is confirmed in local storage within [remainingMillis].
     */
    fun endAndConfirm(span: Span, remainingMillis: () -> Long): Boolean
}

internal class ReactNativeFatalCrashRecorder(
    private val tracer: () -> Tracer,
    private val sessionId: () -> String,
    private val persistence: FatalCrashPersistence,
    private val marker: ReactNativeFatalCrashMarker?,
    private val isActive: () -> Boolean,
    private val elapsedRealtime: () -> Long = SystemClock::elapsedRealtime,
    private val worker: Executor = Executor { task ->
        thread(isDaemon = true, name = "SplunkReactNativeFatalCrash", block = task::run)
    }
) {
    private val workerActive = AtomicBoolean()

    fun record(
        type: String,
        message: String,
        stacktrace: String,
        attributes: Attributes,
        deadline: Long
    ): Boolean {
        var attempt: ReactNativeFatalCrashMarker.Attempt? = null
        fun remainingMillis() = deadline - elapsedRealtime()

        try {
            attempt = marker?.begin()
            if (remainingMillis() <= 0) return false

            // Keep span processors and export work off the caller so slow synchronous callbacks cannot
            // extend its wait. Keep the slot until the worker actually finishes, even after a timeout.
            val task = FutureTask {
                try {
                    if (remainingMillis() <= 0 || !isActive()) return@FutureTask null
                    val span = startCrashSpan(type, message, stacktrace, attributes)
                    if (!span.spanContext.isSampled || !span.isRecording || remainingMillis() <= 0) {
                        span.end()
                        return@FutureTask null
                    }
                    if (persistence.endAndConfirm(span, ::remainingMillis)) span.spanContext else null
                } catch (failure: Throwable) {
                    Logger.e(TAG, "Failed to record fatal React Native crash", failure)
                    null
                } finally {
                    workerActive.set(false)
                }
            }
            if (!workerActive.compareAndSet(false, true)) return false
            try {
                worker.execute(task)
            } catch (_: Throwable) {
                workerActive.set(false)
                return false
            }

            val remaining = remainingMillis()
            if (remaining <= 0) return false
            val confirmed = task.get(remaining, TimeUnit.MILLISECONDS) ?: return false
            if (remainingMillis() <= 0 || !isActive()) return false

            return marker == null || (attempt != null && marker.arm(attempt, confirmed.spanId, deadline))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        } catch (_: Throwable) {
            return false
        } finally {
            marker?.finish(attempt)
        }
    }

    private fun startCrashSpan(type: String, message: String, stacktrace: String, attributes: Attributes): Span {
        val crashSessionId = sessionId()
        val callerAttributes = attributes.toBuilder().removeIf { it.key in NATIVE_ATTRIBUTE_NAMES }.build()

        return tracer().spanBuilder(SPAN_NAME)
            .setNoParent()
            .setAttribute(GlobalRumConstants.COMPONENT_KEY, GlobalRumConstants.COMPONENT_CRASH)
            .setAttribute(GlobalRumConstants.ERROR_KEY, "true")
            .setAttribute(GlobalRumConstants.EXCEPTION_TYPE_KEY, type)
            .setAttribute(GlobalRumConstants.EXCEPTION_MESSAGE_KEY, message)
            .setAttribute(GlobalRumConstants.EXCEPTION_STACKTRACE_KEY, stacktrace)
            .setAttribute(GlobalRumConstants.SESSION_ID_KEY, crashSessionId)
            .setAttribute(CRASH_SESSION_ID_KEY, crashSessionId)
            .setAllAttributes(callerAttributes)
            .startSpan()
    }

    private companion object {
        private const val TAG = "ReactNativeFatalCrashReporter"
        private const val SPAN_NAME = "SplunkCrashReport"
        private val CRASH_SESSION_ID_KEY = AttributeKey.stringKey("crash.rumSessionId")
        private val NATIVE_ATTRIBUTE_NAMES = setOf(
            GlobalRumConstants.COMPONENT_KEY.key,
            GlobalRumConstants.ERROR_KEY.key,
            GlobalRumConstants.EXCEPTION_TYPE_KEY.key,
            GlobalRumConstants.EXCEPTION_MESSAGE_KEY.key,
            GlobalRumConstants.EXCEPTION_STACKTRACE_KEY.key,
            GlobalRumConstants.SESSION_ID_KEY.key,
            GlobalRumConstants.PREVIOUS_SESSION_ID_KEY.key,
            CRASH_SESSION_ID_KEY.key
        )
    }
}

private const val MAX_TIMEOUT_MILLIS = 2_000L
