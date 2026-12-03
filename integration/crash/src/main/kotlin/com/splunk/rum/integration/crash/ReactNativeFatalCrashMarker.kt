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
import java.util.concurrent.atomic.AtomicReference

internal class ReactNativeFatalCrashMarker(private val elapsedRealtime: () -> Long = SystemClock::elapsedRealtime) {

    sealed interface State
    class Attempt internal constructor() : State
    private class Armed(val attempt: Attempt, val spanId: String, val armedAtMillis: Long) : State
    private object Ambiguous : State

    private val state = AtomicReference<State?>()

    fun begin(): Attempt? {
        val attempt = Attempt()
        while (true) {
            val current = state.get()
            if (current === Ambiguous) return null
            val next = when (current) {
                is Attempt -> Ambiguous
                is Armed -> if (isFresh(current)) Ambiguous else attempt
                else -> attempt
            }
            // An overlap makes class-and-age matching ambiguous for this SDK installation.
            if (state.compareAndSet(current, next)) return attempt.takeIf { next === it }
        }
    }

    fun arm(attempt: Attempt, spanId: String, deadline: Long): Boolean {
        val now = elapsedRealtime()
        return now < deadline && state.compareAndSet(attempt, Armed(attempt, spanId, now))
    }

    fun finish(attempt: Attempt?) {
        if (attempt != null) state.compareAndSet(attempt, null)
    }

    fun consumeIfMatching(throwable: Throwable): Boolean {
        if (throwable.javaClass.name != REACT_NATIVE_JAVASCRIPT_EXCEPTION) return false
        val candidate = state.get()
        return when (candidate) {
            is Armed -> {
                val fresh = isFresh(candidate)
                state.compareAndSet(candidate, null) && fresh
            }
            is Attempt -> {
                if (!state.compareAndSet(candidate, Ambiguous)) {
                    // An exception that arrived before arming must never consume a late marker.
                    val armed = state.get() as? Armed
                    if (armed?.attempt === candidate) state.compareAndSet(armed, Ambiguous)
                }
                false
            }
            else -> false
        }
    }

    private fun isFresh(marker: Armed): Boolean = elapsedRealtime() - marker.armedAtMillis in 0..VALIDITY_MILLIS

    private companion object {
        private const val VALIDITY_MILLIS = 2_000L
        private const val REACT_NATIVE_JAVASCRIPT_EXCEPTION = "com.facebook.react.common.JavascriptException"
    }
}
