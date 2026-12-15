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

import com.splunk.rum.agent.common.storage.IAgentStorage
import com.splunk.rum.common.logger.Logger
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.sdk.resources.Resource
import io.opentelemetry.sdk.trace.data.DelegatingSpanData
import io.opentelemetry.sdk.trace.data.SpanData
import java.util.concurrent.TimeUnit

/**
 * Replaces [IAgentStorage.PENDING_APP_INSTALLATION_ID] and [IAgentStorage.PENDING_APP_PREVIOUS_VERSION] in a resource
 * with the values in storage. May wait for storage, so it is used only on export threads.
 */
internal object StoredAppResource {

    private const val TAG = "StoredAppResource"
    private val APP_VERSION_KEY: AttributeKey<String> = AttributeKey.stringKey("app.version")
    private val APP_INSTALLATION_ID_KEY: AttributeKey<String> = AttributeKey.stringKey("app.installation.id")
    private val APP_PREVIOUS_VERSION_KEY: AttributeKey<String> = AttributeKey.stringKey("app.previous_version")

    /** OTLP marshalers group telemetry by resource identity, so a resource is completed only once. */
    private var lastCompleted: CompletedResource? = null

    fun complete(resource: Resource, storage: IAgentStorage): Resource =
        if (resource.hasPendingInstallationId() || resource.hasPendingPreviousVersion()) {
            completed(resource, storage)
        } else {
            resource
        }

    fun remove(resource: Resource): Resource = resource.toBuilder()
        .removeIf { it == APP_INSTALLATION_ID_KEY || it == APP_PREVIOUS_VERSION_KEY }
        .build()

    @Synchronized
    private fun completed(resource: Resource, storage: IAgentStorage): Resource {
        lastCompleted?.let { if (it.source === resource) return it.completed }

        Logger.d(TAG, "Reading the stored app attributes from storage.")
        val readStartNanos = System.nanoTime()
        val builder = resource.toBuilder()

        if (resource.hasPendingInstallationId()) {
            builder.put(APP_INSTALLATION_ID_KEY, storage.readOrCreateAppInstallationId())
        }

        if (resource.hasPendingPreviousVersion()) {
            val previousVersion = resource.getAttribute(APP_VERSION_KEY)
                ?.let { storage.readOrUpdateAppPreviousVersion(it) }

            // Omitted rather than emitted as an empty string when there is no previous version.
            if (previousVersion == null) {
                builder.removeIf { it == APP_PREVIOUS_VERSION_KEY }
            } else {
                builder.put(APP_PREVIOUS_VERSION_KEY, previousVersion)
            }
        }

        Logger.d(TAG) {
            val readMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - readStartNanos)
            "Stored app attributes read from storage after $readMillis ms."
        }

        val completed = builder.build()
        lastCompleted = CompletedResource(resource, completed)
        return completed
    }

    private fun Resource.hasPendingInstallationId(): Boolean =
        getAttribute(APP_INSTALLATION_ID_KEY) == IAgentStorage.PENDING_APP_INSTALLATION_ID

    private fun Resource.hasPendingPreviousVersion(): Boolean =
        getAttribute(APP_PREVIOUS_VERSION_KEY) == IAgentStorage.PENDING_APP_PREVIOUS_VERSION

    private class CompletedResource(val source: Resource, val completed: Resource)
}

internal fun SpanData.withStoredAppResource(storage: IAgentStorage): SpanData {
    val resource = StoredAppResource.complete(resource, storage)

    return if (resource === this.resource) {
        this
    } else {
        object : DelegatingSpanData(this) {
            override fun getResource(): Resource = resource
        }
    }
}
