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
import com.splunk.rum.agent.common.otel.SplunkOpenTelemetrySdk
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.LOG_EVENT_NAME_KEY
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.PREVIOUS_SESSION_ID_KEY
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.SESSION_ID_KEY
import com.splunk.rum.agent.common.otel.internal.OfflineOtelDataProcessor
import com.splunk.rum.agent.common.otel.internal.SdkAssignedSession
import com.splunk.rum.agent.common.storage.AgentStorage
import com.splunk.rum.agent.common.storage.IAgentStorage
import com.splunk.rum.agent.common.storage.SessionId
import com.splunk.rum.common.storage.cache.FileSimplePermanentCache
import com.splunk.rum.common.storage.extensions.noBackupFilesDirCompat
import com.splunk.rum.common.storage.filemanager.FileManagerFactory
import com.splunk.rum.common.storage.preferences.Preferences
import com.splunk.rum.common.utils.AppStateObserver
import com.splunk.rum.integration.agent.api.AgentConfiguration
import com.splunk.rum.integration.agent.api.EndpointConfiguration
import com.splunk.rum.integration.agent.api.SplunkRum
import com.splunk.rum.integration.agent.api.resource.AgentResource
import com.splunk.rum.integration.agent.api.session.Session
import com.splunk.rum.integration.agent.api.session.SessionListener
import com.splunk.rum.integration.agent.api.spaninterceptor.MutableSpanData
import com.splunk.rum.integration.agent.common.attributes.MutableAttributes
import com.splunk.rum.integration.agent.internal.AgentIntegration
import com.splunk.rum.integration.agent.internal.attributes.ScreenNameTracker
import com.splunk.rum.integration.agent.internal.session.ISplunkSessionManager
import com.splunk.rum.integration.agent.internal.session.SplunkSessionManager
import com.splunk.rum.integration.agent.internal.user.IUserManager
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.trace.SpanBuilder
import io.opentelemetry.context.Context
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
            writeSessionIds(listOf(previousSession))
            commit()
        }
        resetAgentStorageSingleton()

        val allowPreferencesLoad = CountDownLatch(1)
        val preferencesLoadFinished = AtomicBoolean(false)
        val preferencesFile = File(testStorageDir, "1/preferences/preferences.dat")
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
        assertEquals(previousSession.id, sessionManager.sessionId(previousSession.validFrom))
        assertEquals(sessionId, sessionManager.sessionId(System.currentTimeMillis()))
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
    fun `only telemetry recorded during a session reaches storage, including across a gap`() {
        val a = SdkAssignedSession("session-a", null)
        val b = SdkAssignedSession("session-b", a.id)
        var current: SdkAssignedSession? = null
        val intercepted = CopyOnWriteArrayList<SpanData>()
        `when`(mockSessionManager.sessionListeners).thenReturn(mutableSetOf())
        `when`(mockSessionManager.currentStartupSession()).thenAnswer { current }
        `when`(mockSessionManager.captureSessionAndTrackActivity()).thenAnswer { current }
        `when`(mockAgentConfig.spanInterceptor).thenReturn { span ->
            intercepted += span
            if (span.name == "ordinary.gap") {
                MutableSpanData(span).apply {
                    setAttributes(span.attributes.toBuilder().put(SESSION_ID_KEY, b.id).build())
                }
            } else {
                span
            }
        }
        val sdk = installSplunkRumAgent(
            globalAttributes = MutableAttributes(
                Attributes.of(SESSION_ID_KEY, "customer-id", PREVIOUS_SESSION_ID_KEY, "customer-previous")
            )
        ) as OpenTelemetrySdk

        fun emit(scope: String, name: String) {
            sdk.sdkLoggerProvider.get(scope).logRecordBuilder()
                .setAttribute(LOG_EVENT_NAME_KEY, name)
                .setAttribute(SESSION_ID_KEY, "customer-id")
                .emit()
        }

        val tracer = sdk.getTracer("test")
        current = a
        val spanA = tracer.spanBuilder("ordinary.in-a").startSpan()
        emit("custom", "log.in-a")
        emit("com.splunk.rum.crash", "crash.in-a")
        current = null
        val gapSpan = tracer.spanBuilder("ordinary.gap").startSpan()
        emit("custom", "log.gap")
        emit("com.splunk.rum.crash", "crash.gap")
        current = b
        spanA.end()
        gapSpan.end()
        tracer.spanBuilder("ordinary.in-b").startSpan().end()
        emit("custom", "log.in-b")
        assertTrue(sdk.sdkLoggerProvider.forceFlush().join(10, TimeUnit.SECONDS).isSuccess)
        assertTrue(sdk.sdkTracerProvider.forceFlush().join(10, TimeUnit.SECONDS).isSuccess)

        for (name in listOf("ordinary.in-a", "log.in-a", "crash.in-a")) {
            val span = intercepted.single { it.name == name }
            assertEquals(a.id, span.attributes.get(SESSION_ID_KEY))
            assertNull(span.attributes.get(PREVIOUS_SESSION_ID_KEY))
        }
        for (name in listOf("ordinary.in-b", "log.in-b")) {
            val span = intercepted.single { it.name == name }
            assertEquals(b.id, span.attributes.get(SESSION_ID_KEY))
            assertEquals(a.id, span.attributes.get(PREVIOUS_SESSION_ID_KEY))
        }

        val payloads = testStorageDir.walk().filter { it.isFile }
            .map { String(it.readBytes(), Charsets.ISO_8859_1) }.toList()
        for (name in listOf("ordinary.in-a", "log.in-a", "crash.in-a", "ordinary.in-b", "log.in-b")) {
            assertEquals(name, 1, payloads.count { it.contains(name) })
        }
        // Telemetry without a session is dropped before the customer interceptor, even with an app-supplied
        // session.id, so an interceptor that relies on session.id never sees a span without one.
        for (name in listOf("ordinary.gap", "log.gap", "crash.gap")) {
            assertEquals(name, 0, intercepted.count { it.name == name })
            assertFalse(name, payloads.any { it.contains(name) })
        }
        val unexpectedSessions = intercepted.mapNotNull { span ->
            val id = span.attributes.get(SESSION_ID_KEY)
            if (id == a.id || id == b.id) null else "${span.name}=$id"
        }
        assertEquals("Unexpected session IDs at the interceptor", emptyList<String>(), unexpectedSessions)
        assertFalse(payloads.any { it.contains("splunk.agent.internal.span.session_id") })
        assertFalse(payloads.any { it.contains("customer-id") })
    }

    @Test
    fun `telemetry with too many attributes to keep its session is dropped instead of given a guessed session`() {
        val a = SdkAssignedSession("session-a", null)
        val b = SdkAssignedSession("session-b", a.id)
        var current: SdkAssignedSession? = a
        val intercepted = CopyOnWriteArrayList<SpanData>()
        `when`(mockSessionManager.sessionListeners).thenReturn(mutableSetOf())
        `when`(mockSessionManager.currentStartupSession()).thenAnswer { current }
        `when`(mockSessionManager.captureSessionAndTrackActivity()).thenAnswer { current }
        `when`(mockAgentConfig.spanInterceptor).thenReturn { span ->
            intercepted += span
            span
        }
        val sdk = installSplunkRumAgent() as OpenTelemetrySdk
        val tracer = sdk.getTracer("test")
        val earlier = System.currentTimeMillis() - 60_000

        fun SpanBuilder.withAttributes(count: Int) = apply { repeat(count) { setAttribute("attr.$it", "value") } }
        fun fullLog(name: String, timestamp: Long? = null) = sdk.sdkLoggerProvider.get("custom").logRecordBuilder()
            .apply { timestamp?.let { setTimestamp(it, TimeUnit.MILLISECONDS) } }
            .setAttribute(LOG_EVENT_NAME_KEY, name)
            .setAttribute(SESSION_ID_KEY, "customer-id")
            .apply { repeat(200) { setAttribute(AttributeKey.stringKey("attr.$it"), "value") } }
            .emit()

        // The default limit is 128 attributes. With 100, the SDK's own attributes still fit.
        tracer.spanBuilder("span.fits").withAttributes(100).startSpan().end()
        // With 200, the SDK's attributes are dropped, so the session is unknown.
        tracer.spanBuilder("span.full-in-a").withAttributes(200).startSpan().end()
        fullLog("log.full-in-a")
        // Assigned to B, with a start time from before B began, the way App Start is reported.
        current = b
        tracer.spanBuilder("span.full-assigned-b")
            .setParent(Context.current().with(SdkAssignedSession.CONTEXT_KEY, b))
            .setStartTimestamp(earlier, TimeUnit.MILLISECONDS)
            .withAttributes(200)
            .startSpan()
            .end()
        // Recorded while no session was active, with a timestamp from when A was active.
        current = null
        fullLog("log.full-in-gap", timestamp = earlier)
        assertTrue(sdk.sdkLoggerProvider.forceFlush().join(10, TimeUnit.SECONDS).isSuccess)
        assertTrue(sdk.sdkTracerProvider.forceFlush().join(10, TimeUnit.SECONDS).isSuccess)

        val payloads = testStorageDir.walk().filter { it.isFile }
            .map { String(it.readBytes(), Charsets.ISO_8859_1) }.toList()
        assertEquals(a.id, intercepted.single { it.name == "span.fits" }.attributes.get(SESSION_ID_KEY))
        assertEquals(1, payloads.count { it.contains("span.fits") })
        for (name in listOf("span.full-in-a", "log.full-in-a", "span.full-assigned-b", "log.full-in-gap")) {
            assertEquals(name, 0, intercepted.count { it.name == name })
            assertFalse(name, payloads.any { it.contains(name) })
        }
        assertFalse(payloads.any { it.contains("customer-id") })
        assertFalse(payloads.any { it.contains("splunk.agent.internal.") })
    }

    @Test
    fun `the screen added at log emit is preserved in storage after navigation`() {
        val session = SdkAssignedSession("session-a", null)
        `when`(mockSessionManager.sessionListeners).thenReturn(mutableSetOf())
        `when`(mockSessionManager.captureSessionAndTrackActivity()).thenReturn(session)
        `when`(mockAgentConfig.spanInterceptor).thenReturn { it }
        val sdk = installSplunkRumAgent() as OpenTelemetrySdk
        val previousScreen = ScreenNameTracker.screenName
        try {
            ScreenNameTracker.screenName = "screen-at-log-emit"
            sdk.sdkLoggerProvider.get("custom").logRecordBuilder()
                .setAttribute(LOG_EVENT_NAME_KEY, "screen-probe")
                .emit()
            ScreenNameTracker.screenName = "screen-at-log-flush"

            assertTrue(sdk.sdkLoggerProvider.forceFlush().join(10, TimeUnit.SECONDS).isSuccess)
            assertTrue(sdk.sdkTracerProvider.forceFlush().join(10, TimeUnit.SECONDS).isSuccess)

            val payload = testStorageDir.walk().filter { it.isFile }
                .map { String(it.readBytes(), Charsets.ISO_8859_1) }
                .single { it.contains("screen-probe") }
            assertTrue(payload.contains("screen.name"))
            assertTrue(payload.contains("screen-at-log-emit"))
            assertFalse(payload.contains("screen-at-log-flush"))
        } finally {
            ScreenNameTracker.screenName = previousScreen
        }
    }

    @Test
    fun `rejecting a span does not release a pending session start`() {
        val seen = CopyOnWriteArrayList<String>()
        val sessionStartIntercepted = CountDownLatch(1)
        `when`(mockAgentConfig.spanInterceptor).thenReturn { span ->
            seen += span.name
            if (span.name == "session.start") sessionStartIntercepted.countDown()
            span.takeUnless { it.name == "rejected" }
        }
        val manager = AgentIntegration.obtainInstance(application)
            .createSessionManager(storage, allowBackgroundSessionCreation = true)
        val sdk = installSplunkRumAgent(sessionManager = manager) as OpenTelemetrySdk
        val tracer = sdk.getTracer("test")

        tracer.spanBuilder("rejected").startSpan().end()
        assertTrue(sdk.sdkTracerProvider.forceFlush().join(10, TimeUnit.SECONDS).isSuccess)
        assertTrue(sdk.sdkLoggerProvider.forceFlush().join(10, TimeUnit.SECONDS).isSuccess)
        assertTrue(sdk.sdkTracerProvider.forceFlush().join(10, TimeUnit.SECONDS).isSuccess)
        assertEquals(listOf("rejected"), seen.toList())

        tracer.spanBuilder("accepted").startSpan().end()
        assertTrue(sdk.sdkTracerProvider.forceFlush().join(10, TimeUnit.SECONDS).isSuccess)
        assertTrue(sdk.sdkLoggerProvider.forceFlush().join(10, TimeUnit.SECONDS).isSuccess)
        assertTrue(sdk.sdkTracerProvider.forceFlush().join(10, TimeUnit.SECONDS).isSuccess)
        // A repeated forceFlush can complete while the next batch is still pending.
        assertTrue(
            "session.start did not reach the interceptor: $seen",
            sessionStartIntercepted.await(10, TimeUnit.SECONDS)
        )
        assertEquals(listOf("rejected", "accepted", "session.start"), seen.toList())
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
        forwardingListener.onSessionStarted("A", 1L)
        forwardingListener.onSessionEnded("A", 2L)
        forwardingListener.onSessionStarted("B", 3L)
        `when`(mockSessionManager.previousSessionId).thenReturn("B")
        forwardingListener.onSessionStarted("C", 4L)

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
                override fun onSessionStarted(sessionId: String, timestamp: Long) {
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
        storageExecutor: Executor = Executor { it.run() },
        sessionManager: ISplunkSessionManager = mockSessionManager,
        globalAttributes: MutableAttributes = MutableAttributes()
    ): OpenTelemetry {
        closeTestSdk()
        return SplunkRumAgentCore.install(
            application,
            mockAgentConfig,
            mockUserManager,
            sessionManager,
            agentStorage,
            emptyList(),
            globalAttributes,
            mockOfflineOtelDataProcessor,
            storageExecutor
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
        closeTestSdk()
        resetAgentStorageSingleton()

        if (testStorageDir.exists()) {
            testStorageDir.deleteRecursively()
        }
    }

    private fun closeTestSdk() {
        // Stop the old exporters before another test replaces the SDK used for log conversion.
        val sdk = SplunkOpenTelemetrySdk.instance ?: return
        val shutdown = sdk.shutdown().join(10, TimeUnit.SECONDS)
        SplunkOpenTelemetrySdk.instance = null
        assertTrue("Test SDK did not shut down", shutdown.isSuccess)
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
