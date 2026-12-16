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

package com.splunk.rum.agent.common.otel.span

import io.opentelemetry.context.Context
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.ReadWriteSpan
import io.opentelemetry.sdk.trace.ReadableSpan
import io.opentelemetry.sdk.trace.SpanProcessor
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * Wraps the batch span processor so it skips spans that another path writes to storage itself.
 *
 * The crash path writes its span straight to storage because the process is about to die. Ending that span
 * would also put it in [batchProcessor], which exports it again if the process lives until the next scheduled
 * export, and one crash would then be reported twice.
 *
 * The crash path [claim]s the span before ending it, so [onEnd] keeps it out of [batchProcessor], and
 * [release]s the claim once the span has ended. If the span cannot be written, the crash path [handBack]s it,
 * and [batchProcessor] exports it like any other span.
 */
internal class CrashSpanGate(private val batchProcessor: SpanProcessor) : SpanProcessor {

    private val claimedSpanIds: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())

    /** Keeps [span] out of the batch processor when it ends. Call before ending the span. */
    fun claim(span: ReadableSpan) {
        claimedSpanIds += span.spanContext.spanId
    }

    /** Drops the claim on [span] if ending it did not consume the claim, so claims cannot pile up. */
    fun release(span: ReadableSpan) {
        claimedSpanIds -= span.spanContext.spanId
    }

    /** Gives an ended span that was claimed to the batch processor after all. */
    fun handBack(span: ReadableSpan) {
        batchProcessor.onEnd(span)
    }

    override fun onStart(parentContext: Context, span: ReadWriteSpan) {
        batchProcessor.onStart(parentContext, span)
    }

    override fun isStartRequired(): Boolean = batchProcessor.isStartRequired()

    override fun onEnd(span: ReadableSpan) {
        if (claimedSpanIds.isNotEmpty() && claimedSpanIds.remove(span.spanContext.spanId)) {
            return
        }
        batchProcessor.onEnd(span)
    }

    override fun isEndRequired(): Boolean = batchProcessor.isEndRequired()

    override fun forceFlush(): CompletableResultCode = batchProcessor.forceFlush()

    override fun shutdown(): CompletableResultCode = batchProcessor.shutdown()
}
