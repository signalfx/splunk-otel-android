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
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.sdk.resources.Resource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`

class StoredAppResourceTest {

    private val storage = mock(IAgentStorage::class.java).also {
        `when`(it.readOrCreateAppInstallationId()).thenReturn("installation-id")
        `when`(it.readOrUpdateAppPreviousVersion("2.0.0")).thenReturn("1.0.0")
    }

    @Test
    fun `remove keeps other resource attributes and schema url`() {
        val attributes = Attributes.of(SERVICE_NAME_KEY, "app", APP_VERSION_KEY, "1.0")
        val resource = Resource.create(
            attributes.toBuilder()
                .put(APP_INSTALLATION_ID_KEY, IAgentStorage.PENDING_APP_INSTALLATION_ID)
                .put(APP_PREVIOUS_VERSION_KEY, IAgentStorage.PENDING_APP_PREVIOUS_VERSION)
                .build(),
            SCHEMA_URL
        )

        assertEquals(Resource.create(attributes, SCHEMA_URL), StoredAppResource.remove(resource))
    }

    @Test
    fun `complete replaces the pending values with the stored ones`() {
        val completed = StoredAppResource.complete(pendingResource(), storage)

        assertEquals("installation-id", completed.getAttribute(APP_INSTALLATION_ID_KEY))
        assertEquals("1.0.0", completed.getAttribute(APP_PREVIOUS_VERSION_KEY))
        assertEquals("2.0.0", completed.getAttribute(APP_VERSION_KEY))
        assertEquals("app", completed.getAttribute(SERVICE_NAME_KEY))
        assertEquals(SCHEMA_URL, completed.schemaUrl)
    }

    @Test
    fun `complete tracks the app version of the resource`() {
        StoredAppResource.complete(pendingResource(), storage)

        verify(storage).readOrUpdateAppPreviousVersion("2.0.0")
    }

    @Test
    fun `complete omits the app previous version when storage has none`() {
        `when`(storage.readOrUpdateAppPreviousVersion("2.0.0")).thenReturn(null)

        val completed = StoredAppResource.complete(pendingResource(), storage)

        assertNull(completed.getAttribute(APP_PREVIOUS_VERSION_KEY))
        assertEquals("2.0.0", completed.getAttribute(APP_VERSION_KEY))
        assertEquals("installation-id", completed.getAttribute(APP_INSTALLATION_ID_KEY))
    }

    @Test
    fun `complete omits the app previous version when the resource has no app version`() {
        val resource = Resource.create(
            Attributes.of(APP_PREVIOUS_VERSION_KEY, IAgentStorage.PENDING_APP_PREVIOUS_VERSION)
        )

        val completed = StoredAppResource.complete(resource, storage)

        assertNull(completed.getAttribute(APP_PREVIOUS_VERSION_KEY))
        verify(storage, never()).readOrUpdateAppPreviousVersion(anyString())
    }

    @Test
    fun `complete replaces only the values that are pending`() {
        val resource = Resource.create(
            Attributes.of(
                APP_VERSION_KEY,
                "2.0.0",
                APP_INSTALLATION_ID_KEY,
                "stored-installation-id",
                APP_PREVIOUS_VERSION_KEY,
                IAgentStorage.PENDING_APP_PREVIOUS_VERSION
            )
        )

        val completed = StoredAppResource.complete(resource, storage)

        assertEquals("stored-installation-id", completed.getAttribute(APP_INSTALLATION_ID_KEY))
        assertEquals("1.0.0", completed.getAttribute(APP_PREVIOUS_VERSION_KEY))
        verify(storage, never()).readOrCreateAppInstallationId()
    }

    @Test
    fun `complete reuses one completed resource for the same source`() {
        val resource = pendingResource()

        val first = StoredAppResource.complete(resource, storage)
        val second = StoredAppResource.complete(resource, storage)

        assertSame(first, second)
        verify(storage, times(1)).readOrCreateAppInstallationId()
        verify(storage, times(1)).readOrUpdateAppPreviousVersion("2.0.0")
    }

    @Test
    fun `complete leaves a resource without pending values unchanged`() {
        val resource = Resource.create(
            Attributes.of(
                APP_VERSION_KEY,
                "2.0.0",
                APP_INSTALLATION_ID_KEY,
                "stored-installation-id",
                APP_PREVIOUS_VERSION_KEY,
                "1.0.0"
            )
        )

        assertSame(resource, StoredAppResource.complete(resource, storage))
        verifyNoInteractions(storage)
    }

    private fun pendingResource(): Resource = Resource.create(
        Attributes.builder()
            .put(SERVICE_NAME_KEY, "app")
            .put(APP_VERSION_KEY, "2.0.0")
            .put(APP_INSTALLATION_ID_KEY, IAgentStorage.PENDING_APP_INSTALLATION_ID)
            .put(APP_PREVIOUS_VERSION_KEY, IAgentStorage.PENDING_APP_PREVIOUS_VERSION)
            .build(),
        SCHEMA_URL
    )

    private companion object {
        const val SCHEMA_URL = "https://opentelemetry.io/schemas/1.0.0"
        val SERVICE_NAME_KEY: AttributeKey<String> = AttributeKey.stringKey("service.name")
        val APP_VERSION_KEY: AttributeKey<String> = AttributeKey.stringKey("app.version")
        val APP_INSTALLATION_ID_KEY: AttributeKey<String> = AttributeKey.stringKey("app.installation.id")
        val APP_PREVIOUS_VERSION_KEY: AttributeKey<String> = AttributeKey.stringKey("app.previous_version")
    }
}
