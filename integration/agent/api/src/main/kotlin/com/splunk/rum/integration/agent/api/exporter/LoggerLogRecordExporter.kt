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

package com.splunk.rum.integration.agent.api.exporter

import com.splunk.rum.agent.common.otel.extensions.joinToString
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants
import com.splunk.rum.agent.common.otel.internal.SessionReplayLogSession
import com.splunk.rum.common.logger.Logger
import com.splunk.rum.common.utils.extensions.forEachFast
import com.splunk.rum.integration.agent.api.internal.StoredIdentityAttributes
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.logs.data.LogRecordData
import io.opentelemetry.sdk.logs.export.LogRecordExporter
import java.util.concurrent.atomic.AtomicBoolean

internal class LoggerLogRecordExporter(private val storedIdentity: StoredIdentityAttributes) : LogRecordExporter {

    private val isShutdown = AtomicBoolean(false)

    override fun export(logs: MutableCollection<LogRecordData>): CompletableResultCode {
        if (isShutdown.get()) {
            return CompletableResultCode.ofFailure()
        }

        logs.forEachFast { log ->
            val instrumentationScopeInfo = log.instrumentationScopeInfo

            /**
             * FIXME
             *
             * This is a simple hack that ensures that only logs from the session replay instrumentation are
             * processed by this exporter, because all other logs are currently transformed into spans
             * and would therefore be logged twice.
             *
             * This should be reworked into a more general solution that properly resolves the logging duplication.
             */
            val sessionId = log.attributes.get(SessionReplayLogSession.VALIDATED_ID)
            if (instrumentationScopeInfo.name != GlobalRumConstants.SESSION_REPLAY_INSTRUMENTATION_SCOPE_NAME ||
                sessionId.isNullOrEmpty() || sessionId != log.attributes.get(GlobalRumConstants.SESSION_ID_KEY)
            ) {
                return@forEachFast
            }

            val resourceAttributes = storedIdentity.resourceAttributesIfRead(log.resource)

            val attributes = log.attributes.toBuilder().remove(SessionReplayLogSession.VALIDATED_ID).build()

            Logger.i(TAG) {
                "severityText=${log.severityText}, " +
                    "severity=${log.severity}, " +
                    "timestampEpochNanos=${log.timestampEpochNanos}, " +
                    "observedTimestampEpochNanos=${log.observedTimestampEpochNanos}, " +
                    "traceId=${log.spanContext.traceId}, " +
                    "spanId=${log.spanContext.spanId}, " +
                    "traceFlags=${log.spanContext.traceFlags}, " +
                    "resources=${resourceAttributes.joinToString(", ", "[", "]")}, " +
                    "attributes=${attributes.joinToString(", ", "[", "]")}, " +
                    "totalAttributeCount=${log.totalAttributeCount}, " +
                    "instrumentationScopeInfo.name=${instrumentationScopeInfo.name}, " +
                    "instrumentationScopeInfo.version=${instrumentationScopeInfo.version}"
            }
        }

        return CompletableResultCode.ofSuccess()
    }

    override fun flush(): CompletableResultCode = CompletableResultCode.ofSuccess()

    override fun shutdown(): CompletableResultCode = if (!isShutdown.compareAndSet(false, true)) {
        CompletableResultCode.ofSuccess()
    } else {
        flush()
    }

    private companion object {
        const val TAG = "LoggerLogRecordExporter"
    }
}
