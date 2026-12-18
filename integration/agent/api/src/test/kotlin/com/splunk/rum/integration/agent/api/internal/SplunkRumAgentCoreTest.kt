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

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.LOG_EVENT_NAME_KEY
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.SESSION_ID_KEY
import com.splunk.rum.agent.common.otel.internal.OfflineOtelDataProcessor
import com.splunk.rum.agent.common.storage.AgentStorage
import com.splunk.rum.agent.common.storage.IAgentStorage
import com.splunk.rum.agent.common.storage.SessionId
import com.splunk.rum.common.storage.cache.FileSimplePermanentCache
import com.splunk.rum.common.storage.extensions.noBackupFilesDirCompat
import com.splunk.rum.common.storage.filemanager.FileManagerFactory
import com.splunk.rum.common.storage.preferences.Preferences
import com.splunk.rum.integration.agent.api.AgentConfiguration
import com.splunk.rum.integration.agent.api.EndpointConfiguration
import com.splunk.rum.integration.agent.api.SplunkRum
import com.splunk.rum.integration.agent.api.resource.AgentResource
import com.splunk.rum.integration.agent.api.session.Session
import com.splunk.rum.integration.agent.common.attributes.MutableAttributes
import com.splunk.rum.integration.agent.internal.AgentIntegration
import com.splunk.rum.integration.agent.internal.session.ISplunkSessionManager
import com.splunk.rum.integration.agent.internal.user.IUserManager
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.trace.data.SpanData
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.RETURNS_DEEP_STUBS
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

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
        resetSplunkRumInstance()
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
        `when`(suppliedStorage.readOrCreateAppInstallationId()).thenReturn("existing-installation-id")

        installSplunkRumAgent(suppliedStorage)

        verify(suppliedStorage).readOrCreateAppInstallationId()
        verify(suppliedStorage, never()).writeAppInstallationId(org.mockito.ArgumentMatchers.anyString())
    }

    @Test
    fun `install reads the app installation id on the storage executor`() {
        val suppliedStorage = mock(IAgentStorage::class.java)
        val storageExecutor = QueuedExecutor()

        installSplunkRumAgent(suppliedStorage, storageExecutor)

        verify(suppliedStorage, never()).readOrCreateAppInstallationId()

        storageExecutor.runQueuedTasks()

        verify(suppliedStorage).readOrCreateAppInstallationId()
    }

    @Test
    fun `install migrates the legacy session history on the storage executor`() {
        val storageExecutor = QueuedExecutor()

        installSplunkRumAgent(mock(IAgentStorage::class.java), storageExecutor)

        verify(mockSessionManager, never()).migrateLegacySessionIds(anyMigration())

        storageExecutor.runQueuedTasks()

        verify(mockSessionManager).migrateLegacySessionIds(anyMigration())
    }

    @Test
    fun `install does not migrate the legacy session history in a secondary process`() {
        // Modules attach only in the main process, so a secondary process would delete the history before the main
        // process lets Session Replay store the sessions of its legacy data.
        val suppliedStorage = mock(IAgentStorage::class.java)

        installSplunkRumAgent(suppliedStorage, isMainProcess = { false })

        verify(mockSessionManager, never()).migrateLegacySessionIds(anyMigration())
        verify(suppliedStorage).readOrCreateAppInstallationId()
    }

    private fun anyMigration(): ((Long) -> String?) -> Boolean =
        org.mockito.ArgumentMatchers.any<((Long) -> String?) -> Boolean>() ?: { true }

    @Test
    fun `install records the app version without a previous version on first run`() {
        `when`(mockAgentConfig.appVersion).thenReturn(CURRENT_VERSION)

        installSplunkRumAgent()

        assertEquals(CURRENT_VERSION, storage.readAppVersion())
        assertNull(storage.readAppPreviousVersion())
    }

    @Test
    fun `install records the previous app version after an upgrade`() {
        `when`(mockAgentConfig.appVersion).thenReturn(PREVIOUS_VERSION)
        installSplunkRumAgent()

        // Simulate an app restart after an upgrade.
        SplunkRumAgentCore.isRunning = false
        AgentIntegration.modules.clear()
        `when`(mockAgentConfig.appVersion).thenReturn(CURRENT_VERSION)
        installSplunkRumAgent()

        assertEquals(CURRENT_VERSION, storage.readAppVersion())
        assertEquals(PREVIOUS_VERSION, storage.readAppPreviousVersion())
    }

    @Test
    fun `install records the app version on the storage executor`() {
        `when`(mockAgentConfig.appVersion).thenReturn(CURRENT_VERSION)
        val suppliedStorage = mock(IAgentStorage::class.java)
        val storageExecutor = QueuedExecutor()

        installSplunkRumAgent(suppliedStorage, storageExecutor)

        verify(suppliedStorage, never()).readOrUpdateAppPreviousVersion(anyString())

        storageExecutor.runQueuedTasks()

        verify(suppliedStorage).readOrUpdateAppPreviousVersion(CURRENT_VERSION)
    }

    @Test
    fun `install records the app version on the storage executor when sampled out`() {
        `when`(mockAgentConfig.session.samplingRate).thenReturn(0.0)
        `when`(mockAgentConfig.appVersion).thenReturn(CURRENT_VERSION)
        val suppliedStorage = mock(IAgentStorage::class.java)
        val storageExecutor = QueuedExecutor()

        installSplunkRumAgent(suppliedStorage, storageExecutor)

        verify(suppliedStorage, never()).readOrUpdateAppPreviousVersion(anyString())

        storageExecutor.runQueuedTasks()

        verify(suppliedStorage).readOrUpdateAppPreviousVersion(CURRENT_VERSION)
        verify(suppliedStorage, never()).readOrCreateAppInstallationId()
    }

    @Test
    fun `app previous version does not skip a version that only ran in sampled-out launches`() {
        `when`(mockAgentConfig.appVersion).thenReturn(OLDER_VERSION)
        installSplunkRumAgent()

        // Simulate an upgrade whose only launch is sampled out.
        SplunkRumAgentCore.isRunning = false
        AgentIntegration.modules.clear()
        `when`(mockAgentConfig.session.samplingRate).thenReturn(0.0)
        `when`(mockAgentConfig.appVersion).thenReturn(PREVIOUS_VERSION)
        installSplunkRumAgent()
        assertFalse("the second launch must be sampled out", SplunkRumAgentCore.isRunning)

        // Simulate the next upgrade, whose launch is sampled in.
        `when`(mockAgentConfig.session.samplingRate).thenReturn(1.0)
        `when`(mockAgentConfig.appVersion).thenReturn(CURRENT_VERSION)
        installSplunkRumAgent()

        assertEquals(CURRENT_VERSION, storage.readAppVersion())
        assertEquals(PREVIOUS_VERSION, storage.readAppPreviousVersion())
    }

    @Test
    fun `install and startup telemetry do not wait for stored preferences`() {
        cleanupStorage()
        val previousSession = SessionId("previous-session", 1_000L)
        AgentStorage.attach(application).apply {
            writeAppInstallationId("stored-installation-id")
            writeAppVersion(PREVIOUS_VERSION)
            writeAnonymousUserId("stored-user-id")
            commit()
        }
        resetAgentStorageSingleton()

        val allowPreferencesLoad = CountDownLatch(1)
        val preferencesLoadFinished = AtomicBoolean(false)
        val preferencesFile = File(testStorageDir, "1/preferences/preferences.dat")

        Preferences.create { FileSimplePermanentCache(preferencesFile, FileManagerFactory.createPlainFileManager()) }
            .putString("SESSION_IDS", """[{"id":"${previousSession.id}","validFrom":${previousSession.validFrom}}]""")
            .commit()
        setAgentPreferences(
            Preferences.create {
                allowPreferencesLoad.await(10, TimeUnit.SECONDS)
                preferencesLoadFinished.set(true)
                FileSimplePermanentCache(preferencesFile, FileManagerFactory.createPlainFileManager())
            }
        )
        val exportedSpans = CopyOnWriteArrayList<SpanData>()
        val configuration = AgentConfiguration(
            endpoint = EndpointConfiguration("test", "test-token"),
            appName = "test-app",
            deploymentEnvironment = "test",
            appVersion = CURRENT_VERSION,
            spanInterceptor = { span ->
                exportedSpans += span
                span
            }
        )

        val splunkRum = SplunkRum.install(application, configuration)
        val sessionId = splunkRum.session.state.id
        splunkRum.openTelemetry.getTracer("test").spanBuilder("startup").startSpan().end()

        assertFalse("install waited for stored preferences", preferencesLoadFinished.get())

        allowPreferencesLoad.countDown()
        (splunkRum.openTelemetry as OpenTelemetrySdk).sdkTracerProvider.forceFlush().join(10, TimeUnit.SECONDS)

        val span = exportedSpans.single { it.name == "startup" }
        assertEquals(
            "stored-installation-id",
            span.resource.getAttribute(AttributeKey.stringKey(AgentResource.KEY_APP_INSTALLATION_ID))
        )
        assertEquals(CURRENT_VERSION, span.resource.getAttribute(APP_VERSION_KEY))
        assertEquals(PREVIOUS_VERSION, span.resource.getAttribute(APP_PREVIOUS_VERSION_KEY))
        assertEquals("stored-user-id", span.attributes.get(AttributeKey.stringKey("user.anonymous_id")))
        assertEquals(sessionId, span.attributes.get(SESSION_ID_KEY))

        val agentStorage = AgentStorage.attach(application)
        assertEquals("stored-installation-id", agentStorage.readAppInstallationId())
        assertEquals(CURRENT_VERSION, agentStorage.readAppVersion())
        assertEquals(PREVIOUS_VERSION, agentStorage.readAppPreviousVersion())
        assertEquals("stored-user-id", agentStorage.readAnonymousUserId())

        val sessionManager = (splunkRum.session as Session).sessionManager
        assertEquals(sessionId, sessionManager.sessionSnapshot.sessionId)

        awaitUntil { !agentStorage.hasLegacySessionIds() }
        assertEquals(emptyList<SessionId>(), agentStorage.readLegacySessionIds())
    }

    private fun awaitUntil(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "Condition not met within $timeoutMs ms" }
            Thread.sleep(10)
        }
    }

    @Test
    fun `first launch telemetry omits the app previous version`() {
        cleanupStorage()
        val exportedSpans = CopyOnWriteArrayList<SpanData>()
        val configuration = AgentConfiguration(
            endpoint = EndpointConfiguration("test", "test-token"),
            appName = "test-app",
            deploymentEnvironment = "test",
            appVersion = CURRENT_VERSION,
            spanInterceptor = { span ->
                exportedSpans += span
                span
            }
        )

        val splunkRum = SplunkRum.install(application, configuration)
        splunkRum.openTelemetry.getTracer("test").spanBuilder("startup").startSpan().end()
        (splunkRum.openTelemetry as OpenTelemetrySdk).sdkTracerProvider.forceFlush().join(10, TimeUnit.SECONDS)

        val resource = exportedSpans.single { it.name == "startup" }.resource
        assertEquals(CURRENT_VERSION, resource.getAttribute(APP_VERSION_KEY))
        assertNull(resource.getAttribute(APP_PREVIOUS_VERSION_KEY))
        assertEquals(CURRENT_VERSION, AgentStorage.attach(application).readAppVersion())
    }

    @Test
    fun `crash reported before stored identity is read is stored with the stored ids`() {
        cleanupStorage()
        AgentStorage.attach(application).apply {
            writeAppInstallationId("stored-installation-id")
            writeAppVersion(PREVIOUS_VERSION)
            writeAnonymousUserId("stored-user-id")
            commit()
        }
        resetAgentStorageSingleton()

        val allowPreferencesLoad = CountDownLatch(1)
        val preferencesFile = File(testStorageDir, "1/preferences/preferences.dat")
        setAgentPreferences(
            Preferences.create {
                allowPreferencesLoad.await(10, TimeUnit.SECONDS)
                FileSimplePermanentCache(preferencesFile, FileManagerFactory.createPlainFileManager())
            }
        )
        val configuration = AgentConfiguration(
            endpoint = EndpointConfiguration("test", "test-token"),
            appName = "test-app",
            deploymentEnvironment = "test",
            appVersion = CURRENT_VERSION
        )
        val openTelemetry = SplunkRum.install(application, configuration).openTelemetry as OpenTelemetrySdk

        openTelemetry.sdkLoggerProvider.get("com.splunk.rum.crash")
            .logRecordBuilder()
            .setAttribute(LOG_EVENT_NAME_KEY, "device.crash")
            .emit()
        val crashFlushed = CountDownLatch(1)
        thread {
            openTelemetry.sdkLoggerProvider.forceFlush().join(10, TimeUnit.SECONDS)
            crashFlushed.countDown()
        }

        assertFalse("crash was stored before stored ids were read", crashFlushed.await(500, TimeUnit.MILLISECONDS))
        allowPreferencesLoad.countDown()
        assertTrue(crashFlushed.await(10, TimeUnit.SECONDS))

        val crashPayloads = testStorageDir.walk()
            .filter { it.isFile }
            .map { String(it.readBytes(), Charsets.ISO_8859_1) }
            .filter { it.contains("device.crash") }
            .toList()
        assertTrue(crashPayloads.isNotEmpty())
        crashPayloads.forEach { payload ->
            assertTrue(payload.contains("stored-installation-id"))
            assertTrue(payload.contains(PREVIOUS_VERSION))
            assertTrue(payload.contains("stored-user-id"))
            assertFalse(payload.contains("<pending initialization>"))
        }
    }

    @Test
    fun `crash is stored once when the span pipeline exports before the process dies`() {
        cleanupStorage()
        val configuration = AgentConfiguration(
            endpoint = EndpointConfiguration("test", "test-token"),
            appName = "test-app",
            deploymentEnvironment = "test"
        )
        val openTelemetry = SplunkRum.install(application, configuration).openTelemetry as OpenTelemetrySdk

        openTelemetry.sdkLoggerProvider.get("com.splunk.rum.crash")
            .logRecordBuilder()
            .setAttribute(LOG_EVENT_NAME_KEY, "device.crash")
            .emit()
        openTelemetry.sdkLoggerProvider.forceFlush().join(10, TimeUnit.SECONDS)
        // A regular span proves that the span pipeline writes to storage in this test.
        openTelemetry.getTracer("test").spanBuilder("pipeline.probe").startSpan().end()
        // Stands in for the batch span processor's scheduled export running before the process dies.
        openTelemetry.sdkTracerProvider.forceFlush().join(10, TimeUnit.SECONDS)

        val payloads = testStorageDir.walk()
            .filter { it.isFile }
            .map { String(it.readBytes(), Charsets.ISO_8859_1) }
            .toList()
        assertEquals(1, payloads.count { it.contains("pipeline.probe") })
        assertEquals("crash must be stored exactly once", 1, payloads.count { it.contains("device.crash") })
    }

    @Test
    fun `install does not configure context storage provider when sampled out`() {
        `when`(mockAgentConfig.session.samplingRate).thenReturn(0.0)
        assertNull(System.getProperty(contextStorageProviderProperty))

        installSplunkRumAgent()

        assertNull(System.getProperty(contextStorageProviderProperty))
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
        storageExecutor: Executor = Executor { it.run() },
        isMainProcess: () -> Boolean = { true }
    ) {
        SplunkRumAgentCore.install(
            application,
            mockAgentConfig,
            mockUserManager,
            mockSessionManager,
            agentStorage,
            emptyList(),
            MutableAttributes(),
            mockOfflineOtelDataProcessor,
            storageExecutor,
            isMainProcess
        )
    }

    private fun setAgentPreferences(preferences: Preferences) {
        val preferencesStoreClass = Class.forName(
            "com.splunk.rum.agent.common.storage.AgentPreferencesStore"
        )
        val preferencesStore = preferencesStoreClass.getField("INSTANCE").get(null)
        val preferencesField = preferencesStoreClass.getDeclaredField("instance")
        preferencesField.isAccessible = true
        preferencesField.set(preferencesStore, preferences)
    }

    private class QueuedExecutor : Executor {
        private val tasks = ArrayDeque<Runnable>()

        override fun execute(command: Runnable) {
            tasks.addLast(command)
        }

        fun runQueuedTasks() {
            while (tasks.isNotEmpty()) {
                tasks.removeFirst().run()
            }
        }
    }

    private fun cleanupStorage() {
        resetAgentStorageSingleton()

        if (testStorageDir.exists()) {
            testStorageDir.deleteRecursively()
        }
    }

    private fun resetSplunkRumInstance() {
        val instanceField = SplunkRum::class.java.getDeclaredField("instanceInternal")
        instanceField.isAccessible = true
        instanceField.set(null, null)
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

    private companion object {
        const val OLDER_VERSION = "0.9.0-older"
        const val PREVIOUS_VERSION = "1.0.0-previous"
        const val CURRENT_VERSION = "2.0.0-current"
        val APP_VERSION_KEY: AttributeKey<String> = AttributeKey.stringKey(AgentResource.KEY_APP_VERSION)
        val APP_PREVIOUS_VERSION_KEY: AttributeKey<String> =
            AttributeKey.stringKey(AgentResource.KEY_APP_PREVIOUS_VERSION)
    }
}
