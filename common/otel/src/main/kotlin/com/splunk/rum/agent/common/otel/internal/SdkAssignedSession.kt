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

import com.splunk.rum.common.logger.Logger
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.context.ContextKey
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The session ID and previous session ID the SDK assigned to a span or log. For SDK use only.
 *
 * With background session creation disabled, telemetry is uploaded only if it was recorded during a session, and it
 * keeps that session even if the session has ended by the time the telemetry is exported. `session.id` cannot be
 * trusted for that decision, because the app or the customer span interceptor can set or change it. So when the SDK
 * assigns a session, it also stores the assignment in internal session attributes, which only the SDK reads. The
 * export step uses them to decide whether to keep the telemetry, then removes them. They never reach storage, the
 * customer span interceptor or the backend.
 *
 * Like any attribute, the internal session attributes count toward the attribute limit (128 by default). If a span
 * or log runs out of room before they are added, they are dropped, and the SDK can no longer verify which session
 * it belongs to. That telemetry is then dropped instead of being uploaded with a guessed session.
 */
data class SdkAssignedSession(val id: String, val previousId: String?) {
    companion object {
        /**
         * Assigns a session to a span that is about to start. When the log exporter turns a log into a span, it uses
         * this so the span gets the log's session instead of whichever session is current at export time.
         */
        val CONTEXT_KEY: ContextKey<SdkAssignedSession> = ContextKey.named("splunk-startup-session")

        /**
         * Tells a span that is about to start that its source had no session, so it must not be given the current
         * session either.
         */
        val NO_SESSION_CONTEXT_KEY: ContextKey<Boolean> = ContextKey.named("splunk-no-session-at-capture")

        /**
         * Internal session attributes on a span, written when the span starts. An empty ID means the span started
         * while no session was active.
         */
        val CAPTURED_SPAN_ID_KEY = AttributeKey.stringKey("splunk.agent.internal.span.session_id")
        val CAPTURED_SPAN_PREVIOUS_ID_KEY = AttributeKey.stringKey("splunk.agent.internal.span.previous_session_id")

        /**
         * Internal session attributes on a log, written when the log is recorded. An empty ID means the log was
         * recorded while no session was active. The log exporter reads them when it turns the log into a span.
         */
        val CAPTURED_LOG_ID_KEY = AttributeKey.stringKey("splunk.agent.internal.log.session_id")
        val CAPTURED_LOG_PREVIOUS_ID_KEY = AttributeKey.stringKey("splunk.agent.internal.log.previous_session_id")

        /**
         * Set on an app lifecycle log whose `session.id` and `session.previous_id` the SDK wrote itself, so those
         * values can be trusted as the log's session.
         */
        val LIFECYCLE_LOG_KEY: AttributeKey<Boolean> =
            AttributeKey.booleanKey("splunk.agent.internal.lifecycle.session_assigned")

        /**
         * Prepares a span's session attributes for the customer interceptor and storage.
         *
         * Removes the internal session attributes and sets `session.previous_id` back to the value the SDK assigned,
         * in case the app overwrote it. `session.id` is left as is, so the export step can still notice if the
         * interceptor changes it. Attributes without internal session attributes are returned unchanged.
         */
        fun prepareSessionAttributesForExport(attributes: Attributes): Attributes {
            if (attributes.get(CAPTURED_SPAN_ID_KEY) == null) return attributes
            val previousId = attributes.get(CAPTURED_SPAN_PREVIOUS_ID_KEY)?.takeIf(String::isNotEmpty)
            return attributes.toBuilder()
                .remove(CAPTURED_SPAN_ID_KEY)
                .remove(CAPTURED_SPAN_PREVIOUS_ID_KEY)
                .remove(GlobalRumConstants.PREVIOUS_SESSION_ID_KEY)
                .apply { previousId?.let { put(GlobalRumConstants.PREVIOUS_SESSION_ID_KEY, it) } }
                .build()
        }

        /**
         * Returns the session the SDK assigned, read from the internal session attributes, or null if the span or
         * log has no session.
         *
         * The SDK always writes both attributes. An empty ID means no session was active. A missing attribute means
         * the SDK can't verify the assignment, so the span or log is treated as having no session. The attribute
         * limit is the expected cause.
         */
        fun resolveSessionAssignment(id: String?, previousId: String?): SdkAssignedSession? {
            if (id.isNullOrEmpty() || previousId == null) return null
            return SdkAssignedSession(id, previousId.takeIf(String::isNotEmpty))
        }

        /**
         * True when an internal session attribute is missing, so the SDK cannot verify which session it assigned.
         * An empty ID is not missing: it means no session was assigned.
         */
        fun isSessionAssignmentMissing(id: String?, previousId: String?): Boolean =
            id == null || (id.isNotEmpty() && previousId == null)

        private const val TAG = "SdkAssignedSession"
        private val unverifiedDropReported = AtomicBoolean(false)

        /**
         * Logs a warning the first time in this process that telemetry is dropped because its session assignment
         * could not be verified. Later drops are not logged, so an app whose telemetry is regularly too large does
         * not flood Logcat.
         *
         * @param exceededAttributeLimit true when OpenTelemetry reports that attributes were dropped from the span or
         * log, which is the expected cause.
         */
        fun warnUnverifiedAssignmentDropped(kind: String, name: String, exceededAttributeLimit: Boolean) {
            if (!unverifiedDropReported.compareAndSet(false, true)) return
            val cause = if (exceededAttributeLimit) {
                " OpenTelemetry also reported dropped attributes, so the attribute limit is the likely cause."
            } else {
                ""
            }
            Logger.w(
                TAG,
                "Dropped $kind '$name' because the SDK could not verify its session assignment.$cause " +
                    "Further drops for this reason are not logged."
            )
        }
    }
}
