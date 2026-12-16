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

package com.splunk.rum.integration.startup

import android.app.Application
import android.app.Instrumentation
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.splunk.rum.agent.common.otel.SplunkOpenTelemetrySdk
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.PREVIOUS_SESSION_ID_KEY
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.SESSION_ID_KEY
import com.splunk.rum.integration.agent.common.attributes.MutableAttributes
import com.splunk.rum.integration.agent.internal.AgentIntegration
import com.splunk.rum.integration.agent.internal.processor.GlobalAttributeSpanProcessor
import com.splunk.rum.integration.agent.internal.processor.SessionIdSpanProcessor
import com.splunk.rum.integration.agent.internal.session.ISplunkSessionManager
import com.splunk.rum.integration.agent.internal.session.SessionSnapshot
import com.splunk.rum.integration.agent.internal.session.SplunkSessionManager
import com.splunk.rum.startup.ApplicationStartupTimekeeper
import io.opentelemetry.context.Context
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.ReadWriteSpan
import io.opentelemetry.sdk.trace.ReadableSpan
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.SpanProcessor
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import io.opentelemetry.sdk.trace.export.SpanExporter
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Verifies startup spans through the real startup module and OpenTelemetry exporter.
 *
 * Trigger startup callbacks directly because the test runner's background launch makes the first
 * Activity a warm start. Control session changes and reset shared state to keep tests independent.
 */
@RunWith(AndroidJUnit4::class)
class StartupTrackingInstrumentedTest {

    private val exportedSpans = CopyOnWriteArrayList<SpanData>()

    private val collectingExporter = object : SpanExporter {
        override fun export(spans: MutableCollection<SpanData>): CompletableResultCode {
            exportedSpans.addAll(spans)
            return CompletableResultCode.ofSuccess()
        }

        override fun flush() = CompletableResultCode.ofSuccess()
        override fun shutdown() = CompletableResultCode.ofSuccess()
    }

    private val instrumentation: Instrumentation
        get() = InstrumentationRegistry.getInstrumentation()

    private lateinit var tracerProvider: SdkTracerProvider
    private lateinit var sessionManager: TestSessionManager
    private lateinit var globalAttributes: MutableAttributes
    private var onAppStart: (() -> Unit)? = null

    @Before
    fun setUp() {
        waitForIdle()
        resetStartupState()
        exportedSpans.clear()
        sessionManager = TestSessionManager()
        globalAttributes = MutableAttributes()
        onAppStart = null
        configureTracerProvider()
    }

    private fun configureTracerProvider(includeSessionProcessor: Boolean = true) {
        tracerProvider = SdkTracerProvider.builder()
            .addSpanProcessor(GlobalAttributeSpanProcessor(globalAttributes))
            .apply {
                if (includeSessionProcessor) {
                    addSpanProcessor(SessionIdSpanProcessor(sessionManager))
                }
            }
            .addSpanProcessor(object : SpanProcessor {
                override fun onStart(parentContext: Context, span: ReadWriteSpan) {
                    if (span.name == RumConstants.APP_START_SPAN_NAME) {
                        onAppStart?.invoke()
                    }
                }

                override fun isStartRequired(): Boolean = true
                override fun onEnd(span: ReadableSpan) = Unit
                override fun isEndRequired(): Boolean = false
            })
            .addSpanProcessor(SimpleSpanProcessor.create(collectingExporter))
            .build()
        SplunkOpenTelemetrySdk.instance = OpenTelemetrySdk.builder()
            .setTracerProvider(tracerProvider)
            .build()
    }

    @After
    fun tearDown() {
        SplunkOpenTelemetrySdk.instance = null
        sessionManager.sessionListeners.clear()
        tracerProvider.shutdown().join(5, TimeUnit.SECONDS)
        resetStartupState()
    }

    @Test
    fun coldStartDefersInstallSpanUntilInstallTimingCompletes() {
        val installStart = System.currentTimeMillis() - 150
        val installEndElapsed = recordInstallTiming(installStart, complete = false)
        val startupStart = installStart - 10
        val startupEnd = installStart + INSTALL_DURATION_MILLIS + 10

        reportColdStart(startupStart, startupEnd)

        assertTrue("Cold start should be deferred until agent installation", appStartSpans().isEmpty())

        installAgent()

        waitForIdle()

        val coldStart = appStartSpans().single()
        assertEquals(RumConstants.APP_START_TYPE_COLD, coldStart.startType())
        assertSpanTiming(coldStart, startupStart, startupEnd)
        assertEquals(SESSION_A, coldStart.attributes.get(SESSION_ID_KEY))

        assertTrue(
            "Install span should not be emitted before install timing completes",
            installSpans().isEmpty()
        )
        assertNotNull(
            "Install span emission should be deferred until install timing completes",
            AgentIntegration.onInstallTimingComplete
        )

        completeInstallTiming(installEndElapsed)
        waitForIdle()

        assertNull(
            "Deferred callback should be cleared once invoked",
            AgentIntegration.onInstallTimingComplete
        )

        assertInstallSpan(coldStart, installStart)

        reportHotStart()
        waitForIdle()

        val appStarts = appStartSpans()
        assertEquals("Expected cold and hot AppStart spans", 2, appStarts.size)
        assertEquals(
            listOf(RumConstants.APP_START_TYPE_COLD, RumConstants.APP_START_TYPE_HOT),
            appStarts.map { it.startType() }
        )

        assertEquals("Install span should still only be reported once after hot start", 1, installSpans().size)
    }

    @Test
    fun customSessionIdRetainsColdStartInstallationDiagnostic() {
        globalAttributes[SESSION_ID_KEY] = CUSTOM_SESSION_C
        val installStart = System.currentTimeMillis() - 150
        recordInstallTiming(installStart)
        installAgent()

        val startupStart = installStart - 10
        val startupEnd = installStart + INSTALL_DURATION_MILLIS + 10
        reportColdStart(startupStart, startupEnd)

        val coldStart = appStartSpans().single()
        assertSpanTiming(coldStart, startupStart, startupEnd)
        assertEquals(CUSTOM_SESSION_C, coldStart.attributes.get(SESSION_ID_KEY))
        assertEquals("A custom session ID must not discard a normal cold installation", 1, installSpans().size)
        assertInstallSpan(coldStart, installStart, expectedSessionId = CUSTOM_SESSION_C)
        assertEquals("A custom exported ID must not introduce a creating SDK session read", 0, sessionManager.idReads)
    }

    @Test
    fun constantCustomSessionIdDoesNotHideSdkRollover() {
        assertCustomSessionIdDoesNotHideRollover(CUSTOM_SESSION_C)
    }

    @Test
    fun customSessionIdMatchingOriginalSdkSessionDoesNotHideRollover() {
        assertCustomSessionIdDoesNotHideRollover(SESSION_A)
    }

    @Test
    fun changedCustomSessionIdRetainsDiagnosticWhenSdkSessionIsUnchanged() {
        globalAttributes[SESSION_ID_KEY] = CUSTOM_SESSION_C
        val installStart = System.currentTimeMillis() - 150
        recordInstallTiming(installStart)
        installAgent()

        globalAttributes[SESSION_ID_KEY] = CUSTOM_SESSION_D
        reportColdStart(installStart - 10, installStart + INSTALL_DURATION_MILLIS + 10)

        val coldStart = appStartSpans().single()
        assertEquals(CUSTOM_SESSION_D, coldStart.attributes.get(SESSION_ID_KEY))
        assertInstallSpan(coldStart, installStart, expectedSessionId = CUSTOM_SESSION_D)
    }

    @Test
    fun sessionRolloverOmitsInstallSpanAndPreservesSubsequentAppStarts() {
        val installStart = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(6)
        recordInstallTiming(installStart)
        installAgent()
        assertEquals("Capturing installation ownership must not read a session getter", 0, sessionManager.idReads)

        sessionManager.changeSession(SESSION_B)
        val startupStart = System.currentTimeMillis() - START_DURATION_MILLIS
        val startupEnd = startupStart + START_DURATION_MILLIS
        reportWarmStart(startupStart, startupEnd)

        val warmStart = appStartSpans().single()
        assertSpanTiming(warmStart, startupStart, startupEnd)
        assertEquals(SESSION_B, warmStart.attributes.get(SESSION_ID_KEY))
        assertEquals(SESSION_A, warmStart.attributes.get(PREVIOUS_SESSION_ID_KEY))
        assertTrue("Installation from session A must not be attached to session B", installSpans().isEmpty())

        // Later AppStart events must not retry a discarded installation diagnostic.
        sessionManager.changeSession(SESSION_A)
        reportHotStart(installStart - 10, installStart + INSTALL_DURATION_MILLIS + 10)

        assertEquals(
            listOf(RumConstants.APP_START_TYPE_WARM, RumConstants.APP_START_TYPE_HOT),
            appStartSpans().map { it.startType() }
        )
        assertTrue("An omitted installation diagnostic must not be emitted later", installSpans().isEmpty())
    }

    @Test
    fun knownInstallationSessionRetainsDiagnosticBeforeLaterWarmStart() {
        val installStart = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(2)
        recordInstallTiming(installStart)
        installAgent()

        val startupStart = System.currentTimeMillis() - START_DURATION_MILLIS
        reportWarmStart(startupStart, startupStart + START_DURATION_MILLIS)

        val warmStart = appStartSpans().single()
        assertEquals(SESSION_A, warmStart.attributes.get(SESSION_ID_KEY))
        assertInstallSpan(warmStart, installStart)
    }

    @Test
    fun restoredInstallationSessionRetainsDiagnosticBeforeLaterWarmStart() {
        sessionManager.sessionIdOnInstall = null
        val installStart = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(2)
        recordInstallTiming(installStart)
        installAgent()
        assertEquals(0, sessionManager.idReads)

        val startupStart = System.currentTimeMillis() - START_DURATION_MILLIS
        reportWarmStart(startupStart, startupStart + START_DURATION_MILLIS)

        val warmStart = appStartSpans().single()
        assertEquals(SESSION_A, warmStart.attributes.get(SESSION_ID_KEY))
        assertInstallSpan(warmStart, installStart)
    }

    @Test
    fun restoredInstallationSessionOmitsDiagnosticAfterRolloverDuringInstall() {
        sessionManager.sessionIdOnInstall = null
        sessionManager.sessionIdChangedDuringInstall = SESSION_B
        val installStart = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(2)
        recordInstallTiming(installStart)
        installAgent()

        val startupStart = System.currentTimeMillis() - START_DURATION_MILLIS
        reportWarmStart(startupStart, startupStart + START_DURATION_MILLIS)

        val warmStart = appStartSpans().single()
        assertEquals(SESSION_B, warmStart.attributes.get(SESSION_ID_KEY))
        assertEquals(SESSION_A, warmStart.attributes.get(PREVIOUS_SESSION_ID_KEY))
        assertTrue("The rollover must not replace the restored install session", installSpans().isEmpty())
    }

    @Test
    fun restoredInstallationSessionOmitsDiagnosticAfterRolloverDuringAppStart() {
        sessionManager.sessionIdOnInstall = null
        val installStart = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(2)
        recordInstallTiming(installStart)
        installAgent()
        onAppStart = { sessionManager.changeSession(SESSION_B) }

        val startupStart = System.currentTimeMillis() - START_DURATION_MILLIS
        reportWarmStart(startupStart, startupStart + START_DURATION_MILLIS)

        val warmStart = appStartSpans().single()
        assertEquals(SESSION_A, warmStart.attributes.get(SESSION_ID_KEY))
        assertTrue("Ownership changed during AppStart creation", installSpans().isEmpty())
    }

    @Test
    fun rolloverDuringInstallationDoesNotReplaceOriginalOwnership() {
        sessionManager.sessionIdChangedDuringInstall = SESSION_B
        val installStart = System.currentTimeMillis() - 150
        recordInstallTiming(installStart)
        installAgent()

        val startupStart = System.currentTimeMillis() - START_DURATION_MILLIS
        reportWarmStart(startupStart, startupStart + START_DURATION_MILLIS)

        val warmStart = appStartSpans().single()
        assertEquals(SESSION_B, warmStart.attributes.get(SESSION_ID_KEY))
        assertTrue("A rollover during installation must not replace its original session", installSpans().isEmpty())
    }

    @Test
    fun installationWithoutSessionOmitsDiagnosticBeforeDelayedForeground() {
        sessionManager.sessionIdOnInstall = null
        sessionManager.currentSessionId = null
        val installStart = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(6)
        recordInstallTiming(installStart)
        installAgent()

        assertEquals("Installing without a session must not read a creating getter", 0, sessionManager.idReads)
        assertTrue("Background installation alone must not emit spans", exportedSpans.isEmpty())

        sessionManager.changeSession(SESSION_B)
        val startupStart = System.currentTimeMillis() - START_DURATION_MILLIS
        val startupEnd = startupStart + START_DURATION_MILLIS
        reportWarmStart(startupStart, startupEnd)

        val warmStart = appStartSpans().single()
        assertSpanTiming(warmStart, startupStart, startupEnd)
        assertEquals(SESSION_B, warmStart.attributes.get(SESSION_ID_KEY))
        assertTrue("Old installation timing must not extend the first foreground session", installSpans().isEmpty())
    }

    @Test
    fun installationWithoutSessionRetainsDiagnosticWithinColdStart() {
        sessionManager.sessionIdOnInstall = null
        sessionManager.currentSessionId = null
        val installStart = System.currentTimeMillis() - 150
        recordInstallTiming(installStart)
        installAgent()

        sessionManager.changeSession(SESSION_A)
        reportColdStart(installStart - 10, installStart + INSTALL_DURATION_MILLIS + 10)

        assertInstallSpan(appStartSpans().single(), installStart)
    }

    @Test
    fun installationWithoutOriginRetainsLateInstallAfterCachedWarmStart() {
        sessionManager.sessionIdOnInstall = null
        sessionManager.currentSessionId = null
        sessionManager.sessionIdChangedDuringInstall = SESSION_A
        val installStart = System.currentTimeMillis() - 50
        recordInstallTiming(installStart)
        val startupStart = installStart - START_DURATION_MILLIS - 10
        val startupEnd = startupStart + START_DURATION_MILLIS

        reportWarmStart(startupStart, startupEnd)
        assertTrue("Startup should wait for installation", exportedSpans.isEmpty())
        installAgent()

        val warmStart = appStartSpans().single()
        assertSpanTiming(warmStart, startupStart, startupEnd)
        assertInstallSpan(warmStart, installStart)
    }

    @Test
    fun deferredInstallKeepsParentSessionWhenCurrentSessionChanges() {
        assertDeferredInstallKeepsParentSession(previousSessionId = null)
    }

    @Test
    fun deferredInstallKeepsParentPreviousSessionWhenCurrentSessionChanges() {
        assertDeferredInstallKeepsParentSession(previousSessionId = SESSION_PREVIOUS)
    }

    @Test
    fun deferredInstallKeepsCustomParentSessionWhenSdkSessionChanges() {
        assertDeferredInstallKeepsParentSession(previousSessionId = null, exportedSessionId = CUSTOM_SESSION_C)
    }

    @Test
    fun deferredInstallKeepsCustomParentPreviousSessionWhenSdkSessionChanges() {
        assertDeferredInstallKeepsParentSession(
            previousSessionId = SESSION_PREVIOUS,
            exportedSessionId = CUSTOM_SESSION_C
        )
    }

    @Test
    fun sdkRolloverDuringCustomAppStartCreationOmitsOnlyInstallationDiagnostic() {
        globalAttributes[SESSION_ID_KEY] = CUSTOM_SESSION_C
        val installStart = System.currentTimeMillis() - 150
        recordInstallTiming(installStart)
        installAgent()
        onAppStart = { sessionManager.changeSession(SESSION_B) }

        val startupStart = installStart - 10
        val startupEnd = installStart + INSTALL_DURATION_MILLIS + 10
        reportColdStart(startupStart, startupEnd)

        val coldStart = appStartSpans().single()
        assertEquals(CUSTOM_SESSION_C, coldStart.attributes.get(SESSION_ID_KEY))
        assertSpanTiming(coldStart, startupStart, startupEnd)
        assertTrue("Ambiguous SDK ownership must not attach installation to a new session", installSpans().isEmpty())
    }

    @Test
    fun missingParentSessionOmitsOnlyInstallationDiagnostic() {
        tracerProvider.shutdown().join(5, TimeUnit.SECONDS)
        configureTracerProvider(includeSessionProcessor = false)
        val installStart = System.currentTimeMillis() - 150
        recordInstallTiming(installStart)
        installAgent()

        reportColdStart(installStart - 10, installStart + INSTALL_DURATION_MILLIS + 10)

        assertEquals(1, appStartSpans().size)
        assertNull(appStartSpans().single().attributes.get(SESSION_ID_KEY))
        assertTrue("An installation diagnostic needs an owning parent session", installSpans().isEmpty())
    }

    private fun assertCustomSessionIdDoesNotHideRollover(exportedSessionId: String) {
        globalAttributes[SESSION_ID_KEY] = exportedSessionId
        val installStart = System.currentTimeMillis() - 150
        recordInstallTiming(installStart)
        installAgent()

        sessionManager.changeSession(SESSION_B)
        val startupStart = System.currentTimeMillis() - START_DURATION_MILLIS
        val startupEnd = startupStart + START_DURATION_MILLIS
        reportWarmStart(startupStart, startupEnd)

        val warmStart = appStartSpans().single()
        assertEquals(exportedSessionId, warmStart.attributes.get(SESSION_ID_KEY))
        assertSpanTiming(warmStart, startupStart, startupEnd)
        assertTrue("The exported ID must not hide a real SDK session rollover", installSpans().isEmpty())
    }

    private fun assertDeferredInstallKeepsParentSession(
        previousSessionId: String?,
        exportedSessionId: String = SESSION_A
    ) {
        if (exportedSessionId != SESSION_A) {
            globalAttributes[SESSION_ID_KEY] = exportedSessionId
        }
        sessionManager.previousSessionId = previousSessionId
        val installStart = System.currentTimeMillis() - 150
        val installEndElapsed = recordInstallTiming(installStart, complete = false)
        installAgent()
        assertEquals(0, sessionManager.idReads)

        reportColdStart(installStart - 10, installStart + INSTALL_DURATION_MILLIS + 10)
        val coldStart = appStartSpans().single()
        assertEquals(exportedSessionId, coldStart.attributes.get(SESSION_ID_KEY))
        assertEquals(previousSessionId, coldStart.attributes.get(PREVIOUS_SESSION_ID_KEY))
        assertTrue(installSpans().isEmpty())

        // Rotate after AppStart creation, before its deferred installation span.
        sessionManager.changeSession(SESSION_B)
        completeInstallTiming(installEndElapsed)

        assertInstallSpan(coldStart, installStart, previousSessionId, exportedSessionId)
        assertEquals(
            "The child must inherit its parent's session without a current-session read",
            if (exportedSessionId == SESSION_A) 1 else 0,
            sessionManager.idReads
        )
    }

    private fun installAgent() {
        val application = instrumentation.targetContext.applicationContext as Application
        AgentIntegration.instance.install(
            application,
            SplunkOpenTelemetrySdk.instance!!,
            sessionManager,
            listOf(StartupModuleConfiguration()),
            globalAttributes
        )
    }

    private fun recordInstallTiming(startTimestamp: Long, complete: Boolean = true): Long {
        val startElapsed = SystemClock.elapsedRealtime() - 150
        val endElapsed = startElapsed + INSTALL_DURATION_MILLIS
        AgentIntegration.installStartTimestamp = startTimestamp
        AgentIntegration.installStartElapsed = startElapsed
        AgentIntegration.installEndElapsed = endElapsed.takeIf { complete }
        return endElapsed
    }

    private fun assertInstallSpan(
        parent: SpanData,
        installStart: Long,
        previousSessionId: String? = null,
        expectedSessionId: String = SESSION_A
    ) {
        val installSpan = installSpans().single()
        assertEquals("Installation should remain a child of AppStart", parent.spanId, installSpan.parentSpanId)
        assertEquals(parent.traceId, installSpan.traceId)
        assertEquals(expectedSessionId, installSpan.attributes.get(SESSION_ID_KEY))
        assertEquals(previousSessionId, installSpan.attributes.get(PREVIOUS_SESSION_ID_KEY))
        assertSpanTiming(installSpan, installStart, installStart + INSTALL_DURATION_MILLIS)
        assertTrue(installSpan.events.any { it.name == "startup_initialized" })
    }

    private fun assertSpanTiming(span: SpanData, startTimestamp: Long, endTimestamp: Long) {
        assertEquals(startTimestamp, TimeUnit.NANOSECONDS.toMillis(span.startEpochNanos))
        assertEquals(endTimestamp, TimeUnit.NANOSECONDS.toMillis(span.endEpochNanos))
    }

    private fun resetStartupState() {
        // Reset shared startup state between tests.
        val startupClass = StartupModuleIntegration::class.java
        val stateFields: List<Pair<String, Any?>> = listOf(
            "isInitializationReported" to false,
            "isInstallComplete" to false,
            "installationSessionId" to null,
            "latestSdkSessionId" to null,
            "sdkSessionChangeCount" to 0L
        )
        for ((name, value) in stateFields) {
            startupClass.getDeclaredField(name).apply { isAccessible = true }.set(StartupModuleIntegration, value)
        }
        val cacheField = startupClass.getDeclaredField("cache").apply { isAccessible = true }
        (cacheField.get(StartupModuleIntegration) as MutableList<*>).clear()
        AgentIntegration.modules.clear()
        AgentIntegration.installStartTimestamp = null
        AgentIntegration.installStartElapsed = null
        AgentIntegration.installEndElapsed = null
        AgentIntegration.onInstallTimingComplete = null
    }

    /** Mirrors the tail of [com.splunk.rum.integration.agent.api.SplunkRum.install]. */
    private fun completeInstallTiming(installEndElapsed: Long) {
        AgentIntegration.installEndElapsed = installEndElapsed
        AgentIntegration.onInstallTimingComplete?.invoke()
        AgentIntegration.onInstallTimingComplete = null
    }

    private fun reportColdStart(startTimestamp: Long, endTimestamp: Long) {
        ApplicationStartupTimekeeper.listeners.forEach {
            it.onColdStarted(startTimestamp, endTimestamp, endTimestamp - startTimestamp)
        }
    }

    private fun reportWarmStart(startTimestamp: Long, endTimestamp: Long) {
        ApplicationStartupTimekeeper.listeners.forEach {
            it.onWarmStarted(startTimestamp, endTimestamp, endTimestamp - startTimestamp)
        }
    }

    private fun reportHotStart(
        startTimestamp: Long = System.currentTimeMillis() - START_DURATION_MILLIS,
        endTimestamp: Long = startTimestamp + START_DURATION_MILLIS
    ) {
        ApplicationStartupTimekeeper.listeners.forEach {
            it.onHotStarted(startTimestamp, endTimestamp, endTimestamp - startTimestamp)
        }
    }

    private fun waitForIdle() {
        instrumentation.waitForIdleSync()
        val latch = CountDownLatch(1)
        instrumentation.runOnMainSync { latch.countDown() }
        assertTrue("Main thread did not become idle", latch.await(5, TimeUnit.SECONDS))
    }

    private fun appStartSpans(): List<SpanData> = exportedSpans.filter {
        it.name == RumConstants.APP_START_SPAN_NAME
    }

    private fun installSpans(): List<SpanData> = exportedSpans.filter {
        it.name == RumConstants.APP_START_INSTALL_SPAN_NAME
    }

    private fun SpanData.startType(): String? = attributes.get(RumConstants.APP_START_TYPE_KEY)

    private class TestSessionManager : ISplunkSessionManager {
        var sessionIdOnInstall: String? = SESSION_A
        var sessionIdChangedDuringInstall: String? = null
        var currentSessionId: String? = SESSION_A
        var idReads = 0
            private set

        override var sessionIdAtInstall: String? = null
            private set

        override val sessionId: String
            get() {
                idReads++
                return checkNotNull(currentSessionId) { "No session should be read before foreground" }
            }
        override val sessionStart: Long = System.currentTimeMillis()
        override val sessionLastActivity: Long = sessionStart
        override val sessionSnapshot: SessionSnapshot
            get() = SessionSnapshot(sessionId, sessionStart, sessionLastActivity)
        override var previousSessionId: String? = null
        override val sessionListeners = mutableSetOf<SplunkSessionManager.SessionListener>()

        override fun install(application: Application) {
            sessionIdAtInstall = sessionIdOnInstall ?: currentSessionId
            sessionIdOnInstall?.let { changeSession(it, previousSessionId) }
            sessionIdChangedDuringInstall?.let { changeSession(it) }
        }

        fun changeSession(id: String, previousId: String? = currentSessionId) {
            previousSessionId = previousId
            currentSessionId = id
            sessionListeners.toList().forEach { it.onSessionChanged(id, System.currentTimeMillis()) }
        }

        override fun trackSessionActivity() = Unit
        override fun reset() = Unit
        override fun legacySessionId(timestamp: Long): String? = null
    }

    private companion object {
        const val START_DURATION_MILLIS = 100L
        const val INSTALL_DURATION_MILLIS = 40L
        const val SESSION_A = "11111111111111111111111111111111"
        const val SESSION_B = "22222222222222222222222222222222"
        const val SESSION_PREVIOUS = "33333333333333333333333333333333"
        const val CUSTOM_SESSION_C = "44444444444444444444444444444444"
        const val CUSTOM_SESSION_D = "55555555555555555555555555555555"
    }
}
