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

package com.splunk.rum.integration.agent.api.internal

import android.app.Activity
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.splunk.rum.agent.common.otel.internal.OfflineOtelDataProcessor
import com.splunk.rum.agent.common.storage.AgentStorage
import com.splunk.rum.agent.common.storage.IAgentStorage
import com.splunk.rum.common.storage.extensions.noBackupFilesDirCompat
import com.splunk.rum.common.utils.AppStateObserver
import com.splunk.rum.integration.agent.api.AgentConfiguration
import com.splunk.rum.integration.agent.api.EndpointConfiguration
import com.splunk.rum.integration.agent.api.session.SessionListener
import com.splunk.rum.integration.agent.common.attributes.MutableAttributes
import com.splunk.rum.integration.agent.internal.AgentIntegration
import com.splunk.rum.integration.agent.internal.session.ISplunkSessionManager
import com.splunk.rum.integration.agent.internal.session.SplunkSessionManager
import com.splunk.rum.integration.agent.internal.user.IUserManager
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.RETURNS_DEEP_STUBS
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.Robolectric

@RunWith(AndroidJUnit4::class)
class SplunkRumAgentCoreTest {

    private lateinit var application: Application
    private lateinit var storage: AgentStorage
    private lateinit var testStorageDir: File
    private lateinit var mockUserManager: IUserManager
    private lateinit var mockSessionManager: ISplunkSessionManager
    private lateinit var mockAgentConfig: AgentConfiguration

    private val contextStorageProviderProperty = "io.opentelemetry.context.contextStorageProvider"
    private var previousContextStorageProviderValue: String? = null

    private lateinit var mockOfflineOtelDataProcessor: OfflineOtelDataProcessor

    @Before
    fun setUp() {
        application = ApplicationProvider.getApplicationContext()

        storage = AgentStorage.attach(application) as AgentStorage

        testStorageDir = File(application.noBackupFilesDirCompat, "agent")

        mockUserManager = mock(IUserManager::class.java)
        mockSessionManager = mock(ISplunkSessionManager::class.java)
        mockAgentConfig = mock(AgentConfiguration::class.java, RETURNS_DEEP_STUBS)
        mockOfflineOtelDataProcessor = mock(OfflineOtelDataProcessor::class.java, RETURNS_DEEP_STUBS)

        // Setup some needed defaults
        `when`(mockAgentConfig.session.samplingRate).thenReturn(1.0)
        `when`(mockAgentConfig.copy()).thenReturn(mockAgentConfig)
        `when`(mockAgentConfig.endpoint).thenReturn(
            EndpointConfiguration("test", "test-token")
        )

        // Snapshot any prior value so tearDown can restore it; install() flows below mutate
        // this JVM-wide property and we don't want to discard a value set by the Gradle test
        // runner or by a prior test's leftover state.
        previousContextStorageProviderValue = System.getProperty(contextStorageProviderProperty)
        System.clearProperty(contextStorageProviderProperty)
    }

    @After
    fun tearDown() {
        cleanupStorage()
        SplunkRumAgentCore.isRunning = false
        AgentIntegration.modules.clear()
        when (val previous = previousContextStorageProviderValue) {
            null -> System.clearProperty(contextStorageProviderProperty)
            else -> System.setProperty(contextStorageProviderProperty, previous)
        }
    }

    @Test
    fun `install generates app installation id on first run`() {
        val initialId = storage.readAppInstallationId()

        assertNull("Initial installation ID should be null", initialId)

        installSplunkRumAgent()

        val storedId = storage.readAppInstallationId()
        assertNotNull("Installation ID should be generated", storedId)
    }

    @Test
    fun `install persists app installation id across multiple calls`() {
        // First install
        installSplunkRumAgent()
        val firstCallId = storage.readAppInstallationId()

        // Reset running state to allow re-installation
        SplunkRumAgentCore.isRunning = false
        AgentIntegration.modules.clear()

        // Second install (simulating app restart)
        installSplunkRumAgent()
        val secondCallId = storage.readAppInstallationId()

        assertEquals("Installation ID should persist across calls", firstCallId, secondCallId)
    }

    @Test
    fun `install generates unique ids for fresh installations`() {
        // First installation
        installSplunkRumAgent()
        val firstId = storage.readAppInstallationId()

        // Simulate fresh install
        cleanupStorage()
        SplunkRumAgentCore.isRunning = false
        AgentIntegration.modules.clear()
        storage = AgentStorage.attach(application) as AgentStorage

        // Second installation
        installSplunkRumAgent()
        val secondId = storage.readAppInstallationId()

        assertNotNull("First ID should exist", firstId)
        assertNotNull("Second ID should exist", secondId)
        assertNotEquals("Installation IDs should be unique", firstId, secondId)
    }

    @Test
    fun `install configures context storage provider when actually starting RUM`() {
        assertNull(System.getProperty(contextStorageProviderProperty))

        installSplunkRumAgent()

        assertEquals("default", System.getProperty(contextStorageProviderProperty))
    }

    @Test
    fun `install uses the supplied storage instance`() {
        val suppliedStorage = mock(IAgentStorage::class.java)
        `when`(suppliedStorage.readAppInstallationId()).thenReturn("existing-installation-id")

        installSplunkRumAgent(suppliedStorage)

        verify(suppliedStorage).readAppInstallationId()
        verify(suppliedStorage, never()).writeAppInstallationId(org.mockito.ArgumentMatchers.anyString())
    }

    @Test
    fun `install does not configure context storage provider when sampled out`() {
        `when`(mockAgentConfig.session.samplingRate).thenReturn(0.0)
        assertNull(System.getProperty(contextStorageProviderProperty))

        installSplunkRumAgent()

        assertNull(System.getProperty(contextStorageProviderProperty))
    }

    @Test
    fun `public listener reports session end and next start`() {
        val internalListeners = mutableSetOf<SplunkSessionManager.SessionListener>()
        val transitions = mutableListOf<Pair<String?, String?>>()
        val listener = object : SessionListener {
            override fun onSessionChanged(newSessionId: String?, previousSessionId: String?) {
                transitions += newSessionId to previousSessionId
            }
        }
        `when`(mockSessionManager.sessionListeners).thenReturn(internalListeners)
        `when`(mockAgentConfig.session.listeners).thenReturn(listOf(listener))

        installSplunkRumAgent()

        val forwardingListener = internalListeners.single()
        forwardingListener.onSessionChanged("A", 1L)
        forwardingListener.onSessionEnded("A", 2L)
        forwardingListener.onSessionChanged("B", 3L)
        `when`(mockSessionManager.previousSessionId).thenReturn("B")
        forwardingListener.onSessionChanged("C", 4L)

        assertEquals(listOf("A" to null, null to "A", "B" to null, "C" to "B"), transitions)
    }

    @Test
    fun `throwing public listener does not interrupt session transitions`() {
        val sessionStorage = mock(IAgentStorage::class.java)
        var storedSessionId: String? = null
        var backgroundDeadline: Long? = null
        `when`(sessionStorage.readSessionId()).thenAnswer { storedSessionId }
        `when`(sessionStorage.readSessionValidUntil()).thenReturn(Long.MAX_VALUE)
        `when`(sessionStorage.readSessionValidUntilInBackground()).thenAnswer { backgroundDeadline }
        doAnswer {
            storedSessionId = it.getArgument(0)
            null
        }.`when`(sessionStorage).writeSessionId(anyString())
        doAnswer {
            storedSessionId = null
            null
        }.`when`(sessionStorage).deleteSessionId()
        doAnswer {
            backgroundDeadline = null
            null
        }.`when`(sessionStorage).deleteSessionValidUntilInBackground()

        val manager = AgentIntegration.obtainInstance(application)
            .createSessionManager(sessionStorage, allowBackgroundSessionCreation = false)
        val publicTransitions = mutableListOf<Pair<String?, String?>>()
        val sdkTransitions = mutableListOf<Pair<String?, String?>>()
        val throwingListener = object : SessionListener {
            override fun onSessionChanged(newSessionId: String?, previousSessionId: String?) {
                error("Customer session listener failed")
            }
        }
        val recordingListener = object : SessionListener {
            override fun onSessionChanged(newSessionId: String?, previousSessionId: String?) {
                publicTransitions += newSessionId to previousSessionId
            }
        }
        `when`(mockAgentConfig.session.listeners).thenReturn(listOf(throwingListener, recordingListener))
        val previousAppStateListeners = AppStateObserver.listeners.toList()
        AppStateObserver.detach()
        try {
            installSplunkRumAgent(sessionManager = manager)
            manager.sessionListeners += object : SplunkSessionManager.SessionListener {
                override fun onSessionChanged(sessionId: String, timestamp: Long) {
                    sdkTransitions += sessionId to manager.previousSessionId
                }

                override fun onSessionEnded(sessionId: String, timestamp: Long) {
                    sdkTransitions += null to sessionId
                }
            }
            val activity = Robolectric.buildActivity(Activity::class.java).create().start().resume()
            val firstId = requireNotNull(manager.sessionId)

            activity.pause().stop()
            backgroundDeadline = System.currentTimeMillis() - 1
            activity.start().resume()
            val secondId = requireNotNull(manager.sessionId)

            assertNotEquals(firstId, secondId)
            val expected = listOf(firstId to null, null to firstId, secondId to null)
            assertEquals(expected, publicTransitions)
            assertEquals(expected, sdkTransitions)
            activity.pause().stop().destroy()
        } finally {
            manager.reset()
            AppStateObserver.detach()
            AppStateObserver.listeners.removeAll { it !in previousAppStateListeners }
        }
    }

    @Test
    fun `configureContextStorageProvider() sets property to default when unset`() {
        SplunkRumAgentCore.configureContextStorageProvider()

        assertEquals("default", System.getProperty(contextStorageProviderProperty))
    }

    @Test
    fun `configureContextStorageProvider() leaves property alone when already set to default`() {
        System.setProperty(contextStorageProviderProperty, "default")

        SplunkRumAgentCore.configureContextStorageProvider()

        assertEquals("default", System.getProperty(contextStorageProviderProperty))
    }

    @Test
    fun `configureContextStorageProvider() preserves a non-default custom provider configured by host app`() {
        val custom = "com.example.MyContextStorageProvider"
        System.setProperty(contextStorageProviderProperty, custom)

        SplunkRumAgentCore.configureContextStorageProvider()

        assertEquals(custom, System.getProperty(contextStorageProviderProperty))
    }

    private fun installSplunkRumAgent(
        agentStorage: IAgentStorage = storage,
        sessionManager: ISplunkSessionManager = mockSessionManager
    ) {
        SplunkRumAgentCore.install(
            application,
            mockAgentConfig,
            mockUserManager,
            sessionManager,
            agentStorage,
            emptyList(),
            MutableAttributes(),
            mockOfflineOtelDataProcessor
        )
    }

    private fun cleanupStorage() {
        resetAgentStorageSingleton()

        if (testStorageDir.exists()) {
            testStorageDir.deleteRecursively()
        }
    }

    private fun resetAgentStorageSingleton() {
        val storageField = AgentStorage::class.java.getDeclaredField("instance")
        storageField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val storageInstance = storageField.get(null) as AtomicReference<Any?>
        storageInstance.set(null)

        val preferencesStoreClass = Class.forName(
            "com.splunk.rum.agent.common.storage.AgentPreferencesStore"
        )
        val preferencesStore = preferencesStoreClass.getField("INSTANCE").get(null)
        val preferencesField = preferencesStoreClass.getDeclaredField("instance")
        preferencesField.isAccessible = true
        preferencesField.set(preferencesStore, null)
    }
}
