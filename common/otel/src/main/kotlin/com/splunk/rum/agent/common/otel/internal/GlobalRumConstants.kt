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

package com.splunk.rum.agent.common.otel.internal

import io.opentelemetry.api.common.AttributeKey

object GlobalRumConstants {

    /**
     * Tracer and instrumentation scope names.
     */
    const val RUM_TRACER_NAME = "SplunkRum"
    const val SESSION_REPLAY_INSTRUMENTATION_SCOPE_NAME = "SessionReplayDataScopeName"

    /**
     * Span names.
     */
    const val APP_START_SPAN_NAME = "AppStart"
    const val APP_START_INSTALL_SPAN_NAME = "SplunkRum.install"
    const val APP_LIFECYCLE_EVENT_NAME = "device.app.lifecycle"

    /**
     * Component values.
     */
    const val COMPONENT_HTTP = "http"
    const val COMPONENT_ERROR = "error"
    const val COMPONENT_CRASH = "crash"
    const val COMPONENT_ANR = "anr"

    /**
     * Application lifecycle state values.
     */
    const val APP_STATE_CREATED = "created"
    const val APP_STATE_FOREGROUND = "foreground"
    const val APP_STATE_BACKGROUND = "background"

    /**
     * Event and common attribute keys.
     */
    val LOG_EVENT_NAME_KEY: AttributeKey<String> = AttributeKey.stringKey("event.name")
    val COMPONENT_KEY: AttributeKey<String> = AttributeKey.stringKey("component")
    val APP_STATE_KEY: AttributeKey<String> = AttributeKey.stringKey("android.app.state")

    /**
     * Session attribute keys.
     */
    val SESSION_ID_KEY: AttributeKey<String> = AttributeKey.stringKey("session.id")
    val PREVIOUS_SESSION_ID_KEY: AttributeKey<String> = AttributeKey.stringKey("session.previous_id")

    /**
     * Log event names.
     */
    const val NAVIGATION_EVENT_NAME = "app.ui.navigation"

    /**
     * Screen values and attribute keys.
     */
    const val DEFAULT_SCREEN_NAME = "unknown"
    val SCREEN_NAME_KEY: AttributeKey<String> = AttributeKey.stringKey("screen.name")
    val LAST_SCREEN_NAME_KEY: AttributeKey<String> = AttributeKey.stringKey("last.screen.name")

    /**
     * Error attribute keys.
     */
    val ERROR_KEY: AttributeKey<String> = AttributeKey.stringKey("error")
    val EXCEPTION_TYPE_KEY: AttributeKey<String> = AttributeKey.stringKey("exception.type")
    val EXCEPTION_MESSAGE_KEY: AttributeKey<String> = AttributeKey.stringKey("exception.message")
    val EXCEPTION_STACKTRACE_KEY: AttributeKey<String> = AttributeKey.stringKey("exception.stacktrace")

    /**
     * Network headers.
     */
    const val SERVER_TIMING_HEADER = "server-timing"

    /**
     * Network attribute keys.
     */
    val LINK_SPAN_ID_KEY: AttributeKey<String> = AttributeKey.stringKey("link.spanId")
    val LINK_TRACE_ID_KEY: AttributeKey<String> = AttributeKey.stringKey("link.traceId")
    val HTTP_REQUEST_BODY_SIZE: AttributeKey<Long> = AttributeKey.longKey("http.request.body.size")
    val HTTP_RESPONSE_BODY_SIZE: AttributeKey<Long> = AttributeKey.longKey("http.response.body.size")
}
