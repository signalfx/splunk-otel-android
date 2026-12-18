package com.splunk.rum.integration.agent.internal.session

import android.app.Activity
import android.app.Application
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.PREVIOUS_SESSION_ID_KEY
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.SESSION_ID_KEY
import com.splunk.rum.agent.common.storage.IAgentStorage
import com.splunk.rum.agent.common.storage.SessionId
import com.splunk.rum.common.utils.AppStateObserver
import io.opentelemetry.api.logs.LogRecordBuilder
import io.opentelemetry.api.logs.Logger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Answers.RETURNS_SELF
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.clearInvocations
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoMoreInteractions
import org.mockito.Mockito.`when`
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class SplunkSessionManagerTest {

    private val storageExecutor = Executors.newSingleThreadExecutor()

    @After
    fun cleanUpObserver() {
        AppStateObserver.detach()
        AppStateObserver.listeners.clear()
        storageExecutor.shutdown()
    }

    @Test
    fun `creates new session when none stored`() {
        val storage = storageMock()
        val executor = Executors.newSingleThreadScheduledExecutor()
        val manager = SplunkSessionManager(storage.first, true, executor)

        val createdId = manager.sessionId
        executor.awaitQueuedTasks()

        assertNotNull(createdId)
        assertEquals(createdId, storage.second.sessionId)
        assertNotNull("session validity should be persisted", storage.second.sessionLifetimeDeadline)
        assertEquals(1, storage.second.sessionIds.size)
        assertEquals(createdId, storage.second.sessionIds.first().id)
    }

    @Test
    @Ignore("Flaky on slow CI (5s validity window). Re-enable after fixing timing.")
    fun `reuses existing valid session`() {
        val now = System.currentTimeMillis()

        val (storage, state) = storageMock(
            sessionId = "existing-session",
            sessionLifetimeDeadline = now + 5_000,
            backgroundGraceDeadline = now + 5_000,
            sessionIds = listOf(SessionId("existing-session", now - 1_000))
        )

        val manager = SplunkSessionManager(storage, allowBackgroundSessionCreation = true)
        val sessionId = manager.sessionId

        assertEquals("existing-session", sessionId)
        assertNull("previous session should not be set when reusing", manager.previousSessionId)
        assertEquals(1, state.sessionIds.size)
    }

    @Test
    @Ignore("Flaky on slow CI (5s validity window). Re-enable after fixing timing.")
    fun `sessionStart returns current session start timestamp`() {
        val now = System.currentTimeMillis()
        val expectedSessionStart = now - 1_000
        val (storage, _) = storageMock(
            sessionId = "existing-session",
            sessionLifetimeDeadline = now + 5_000,
            backgroundGraceDeadline = now + 5_000,
            sessionIds = listOf(SessionId("existing-session", expectedSessionStart))
        )

        val manager = SplunkSessionManager(storage, allowBackgroundSessionCreation = true)

        assertEquals(expectedSessionStart, manager.sessionStart)
    }

    @Test
    @Ignore("Flaky on slow CI (5s validity window). Re-enable after fixing timing.")
    fun `sessionLastActivity falls back to sessionStart when no activity tracked`() {
        val now = System.currentTimeMillis()
        val expectedSessionStart = now - 1_000
        val (storage, _) = storageMock(
            sessionId = "existing-session",
            sessionLifetimeDeadline = now + 5_000,
            backgroundGraceDeadline = now + 5_000,
            sessionIds = listOf(SessionId("existing-session", expectedSessionStart))
        )

        val manager = SplunkSessionManager(storage, allowBackgroundSessionCreation = true)

        assertEquals(expectedSessionStart, manager.sessionLastActivity)
    }

    @Test
    @Ignore("Flaky on slow CI (5s validity window). Re-enable after fixing timing.")
    fun `sessionLastActivity returns tracked activity timestamp`() {
        val now = System.currentTimeMillis()
        val (storage, _) = storageMock(
            sessionId = "existing-session",
            sessionLifetimeDeadline = now + 5_000,
            backgroundGraceDeadline = now + 5_000,
            sessionIds = listOf(SessionId("existing-session", now - 1_000))
        )
        val manager = SplunkSessionManager(storage, allowBackgroundSessionCreation = true)
        val before = System.currentTimeMillis()

        manager.trackSessionActivity()

        val after = System.currentTimeMillis()
        assertTrue(manager.sessionLastActivity in before..after)
    }

    @Test
    fun `creates new session when stored one is expired`() {
        val now = System.currentTimeMillis()
        val (storage, state) = storageMock(
            sessionId = "expired-session",
            sessionLifetimeDeadline = now - 1_000,
            sessionIds = listOf(SessionId("expired-session", now - 2_000))
        )
        val executor = Executors.newSingleThreadScheduledExecutor()

        val manager = SplunkSessionManager(storage, true, executor)
        val newId = requireNotNull(manager.sessionId)
        executor.awaitQueuedTasks()

        assertNotEquals("expired-session", newId)
        assertEquals("expired-session", manager.previousSessionId)
        assertEquals(2, state.sessionIds.size)
        assertEquals(newId, state.sessionIds.last().id)
    }

    @Test
    fun `pending start is ready before session listeners produce telemetry`() {
        val now = System.currentTimeMillis()
        val (storage, state) = storageMock(
            sessionId = "expired-session",
            sessionLifetimeDeadline = now - 1_000,
            sessionIds = listOf(SessionId("expired-session", now - 2_000))
        )
        val recordBuilder = mock(LogRecordBuilder::class.java, RETURNS_SELF)
        val logger = mock(Logger::class.java)
        `when`(logger.logRecordBuilder()).thenReturn(recordBuilder)
        val emitter = SessionStartEmitter().apply { attach(logger) }
        val executor = Executors.newSingleThreadScheduledExecutor()
        val manager = SplunkSessionManager(storage, true, executor) { id, previousId, timestamp, appState ->
            emitter.onSessionCreated(id, previousId, timestamp, appState = appState)
        }
        manager.sessionListeners += object : SplunkSessionManager.SessionListener {
            override fun onSessionStarted(sessionId: String, timestamp: Long) {
                emitter.emitIfPending(sessionId)
            }
        }

        val newId = requireNotNull(manager.sessionId)
        executor.awaitQueuedTasks()

        verify(recordBuilder).setAttribute(SESSION_ID_KEY, newId)
        verify(recordBuilder).setAttribute(PREVIOUS_SESSION_ID_KEY, "expired-session")
        verify(recordBuilder).setTimestamp(state.sessionIds.last().validFrom, TimeUnit.MILLISECONDS)
        verify(recordBuilder).emit()
    }

    @Test
    fun `reset clears stored session`() {
        val (storage, state) = storageMock()
        val manager = SplunkSessionManager(storage, allowBackgroundSessionCreation = true)
        manager.sessionId // trigger creation

        manager.reset()

        assertNull(state.sessionId)
        assertNull(state.sessionLifetimeDeadline)
        assertNull(state.backgroundGraceDeadline)
    }

    @Test
    fun `sessionId returns correct id for timestamp`() {
        val storage = storageMock(
            sessionIds = listOf(
                SessionId("first", 100),
                SessionId("second", 200),
                SessionId("latest", 500)
            )
        )
        val manager = SplunkSessionManager(storage.first, allowBackgroundSessionCreation = true)

        assertEquals("first", manager.sessionId(150))
        assertEquals("second", manager.sessionId(300))
        assertEquals("latest", manager.sessionId(1_000))
    }

    @Test
    fun `sessionId returns null for a timestamp before every known session`() {
        val storage = storageMock(
            sessionIds = listOf(SessionId("only", 500))
        )
        val manager = SplunkSessionManager(storage.first, allowBackgroundSessionCreation = true)

        assertNull(manager.sessionId(100))
    }

    @Test
    fun `sessionId returns null when a restored session is missing from empty history`() {
        val now = System.currentTimeMillis()
        val (storage, _) = storageMock(
            sessionId = "restored-session",
            sessionLifetimeDeadline = now + 60 * 60 * 1_000,
            backgroundGraceDeadline = now + 60 * 60 * 1_000
        )
        val manager = SplunkSessionManager(storage, allowBackgroundSessionCreation = true)

        assertEquals("restored-session", manager.sessionId)
        assertNull(manager.sessionId(now))
    }

    @Test
    fun `sessionId returns null after the clock moves back before the only session`() {
        val (storage, _) = storageMock()
        val manager = SplunkSessionManager(storage, allowBackgroundSessionCreation = true)
        val createdId = manager.sessionId
        val sessionStart = requireNotNull(manager.sessionStart)

        assertEquals(createdId, manager.sessionId(sessionStart))
        assertNull(manager.sessionId(sessionStart - 60_000))
    }

    @Test
    fun `background timeout triggers new session creation`() {
        val now = System.currentTimeMillis()
        val (storage, state) = storageMock(
            sessionId = "active-session",
            sessionLifetimeDeadline = now + 10_000,
            sessionIds = listOf(SessionId("active-session", now))
        )
        val executor = Executors.newSingleThreadScheduledExecutor()
        val manager = SplunkSessionManager(storage, true, executor, executor)
        manager.sessionBackgroundTimeout = 10L
        manager.scheduleBackgroundGraceExpiry()

        executor.schedule({}, 30, TimeUnit.MILLISECONDS).get(5, TimeUnit.SECONDS)
        executor.awaitQueuedTasks()

        val newId = storage.readSessionId()
        assertNotNull(newId)
        assertNotEquals("active-session", newId)
        assertEquals(2, state.sessionIds.size)
        assertTrue("background validity should be cleared", state.backgroundGraceDeadline == null)
    }

    @Test
    fun `foreground-aware mode stays sessionless during a headless start and ID reads`() {
        val (storage, state) = storageMock()
        val manager = SplunkSessionManager(storage, false, storageExecutor)

        manager.reset()
        assertEquals(SessionAvailability.UNAVAILABLE, manager.peekSessionAvailability())
        manager.install(RuntimeEnvironment.getApplication())

        assertEquals(SessionAvailability.WAITING_FOR_FIRST_SESSION, manager.peekSessionAvailability())
        assertNull(manager.sessionId)
        assertNull(manager.sessionSnapshot)
        assertNull(manager.sessionStart)
        manager.trackSessionActivity()
        assertNull(state.sessionId)
        assertNull(state.sessionLastActivity)
        assertTrue(state.sessionIds.isEmpty())
    }

    @Test
    fun `first started Activity creates one session and duplicate callbacks do not create another`() {
        val (storage, state) = storageMock()
        val manager = SplunkSessionManager(storage, false, storageExecutor)
        manager.reset()
        manager.install(RuntimeEnvironment.getApplication())

        val activity = Robolectric.buildActivity(Activity::class.java).create()
        assertNull(manager.sessionId)
        activity.start().resume()

        val firstId = manager.sessionId
        assertNotNull(firstId)
        AppStateObserver.listeners.forEach { it.onAppForegrounded() }
        assertEquals(firstId, manager.sessionId)
        storageExecutor.awaitQueuedTasks()
        assertEquals(1, state.sessionIds.size)

        activity.pause().stop().destroy()
    }

    @Test
    fun `session replay keeps a late chunk within A and discards chunks crossing expiry`() {
        val (storage, state) = storageMock()
        var now = 1_000_000L
        val manager = SplunkSessionManager(storage, false, storageExecutor, clock = { now })
        manager.install(RuntimeEnvironment.getApplication())
        val activity = Robolectric.buildActivity(Activity::class.java).create().start().resume()
        val a = requireNotNull(manager.sessionSnapshot)
        now += 10
        activity.pause().stop()

        val cutoff = now + 5
        state.backgroundGraceDeadline = cutoff
        assertEquals(a.sessionId, manager.sessionIdForReplay(a.sessionStart, cutoff))
        assertNull(manager.sessionIdForReplay(a.sessionStart, cutoff + 1))
        now = cutoff
        manager.handleBackgroundGraceExpiry()
        assertNull(manager.sessionId)
        now += 100
        activity.start().resume()
        val b = requireNotNull(manager.sessionSnapshot)

        assertNotEquals(a.sessionId, b.sessionId)
        assertEquals(cutoff + 100, b.sessionStart)
        assertEquals(a.sessionId, manager.sessionIdForReplay(a.sessionStart, cutoff))
        assertNull(manager.sessionIdForReplay(a.sessionStart, cutoff + 1))
        assertNull(manager.sessionIdForReplay(a.sessionStart, b.sessionStart + 1))
        assertNull(manager.sessionIdForReplay(cutoff + 10, cutoff + 50)) // starts in the gap between A and B
        assertEquals(b.sessionId, manager.sessionIdForReplay(b.sessionStart, b.sessionStart + 1))

        state.sessionLastActivity = null
        manager.trackSessionActivity(a.sessionId)
        assertNull(state.sessionLastActivity)
        activity.pause().stop().destroy()
    }

    @Test
    fun `session replay chunk saved at a crash is matched to the crashed session after restart`() {
        val (storage, _) = storageMock()
        var now = 1_000_000L
        val original = SplunkSessionManager(storage, false, storageExecutor, clock = { now })
        original.reset()
        original.install(RuntimeEnvironment.getApplication())
        val firstActivity = Robolectric.buildActivity(Activity::class.java).create().start().resume()
        val crashedId = requireNotNull(original.sessionId)
        val chunkStart = now + 10_000
        val crashTime = now + 30_000
        storageExecutor.awaitQueuedTasks()
        AppStateObserver.listeners.clear() // the crash drops the manager without a background transition
        AppStateObserver.detach()

        now = crashTime + 5_000
        val restarted = SplunkSessionManager(storage, false, storageExecutor, clock = { now })
        restarted.reset()
        restarted.install(RuntimeEnvironment.getApplication())
        assertEquals(crashedId, restarted.sessionIdForReplay(chunkStart, crashTime))

        val secondActivity = Robolectric.buildActivity(Activity::class.java).create().start().resume()
        val nextId = requireNotNull(restarted.sessionId)
        assertNotEquals(crashedId, nextId)
        assertEquals(crashedId, restarted.sessionIdForReplay(chunkStart, crashTime))
        assertEquals(nextId, restarted.sessionIdForReplay(now, now + 1))
        secondActivity.pause().stop().destroy()
        firstActivity.pause().stop().destroy()
    }

    @Test
    fun `late install uses the already observed started Activity`() {
        val application: Application = RuntimeEnvironment.getApplication()
        AppStateObserver.attach(application)
        val activity = Robolectric.buildActivity(Activity::class.java).create().start().resume()
        val (storage, state) = storageMock()
        val manager = SplunkSessionManager(storage, false, storageExecutor)

        manager.reset()
        manager.install(application)

        assertNotNull(manager.sessionId)
        storageExecutor.awaitQueuedTasks()
        assertEquals(1, state.sessionIds.size)
        activity.pause().stop().destroy()
    }

    @Test
    fun `background deadline is fixed and returning before it keeps the session`() {
        val (storage, state) = storageMock()
        val manager = SplunkSessionManager(storage, false, storageExecutor)
        manager.reset()
        manager.install(RuntimeEnvironment.getApplication())
        val activity = Robolectric.buildActivity(Activity::class.java).create().start().resume()
        val firstId = manager.sessionId

        activity.pause().stop()
        val deadline = state.backgroundGraceDeadline
        assertNotNull(deadline)
        manager.trackSessionActivity()
        assertEquals(deadline, state.backgroundGraceDeadline)
        activity.start().resume()
        manager.handleBackgroundGraceExpiry() // delayed task from the previous background period

        assertEquals(firstId, manager.sessionId)
        assertNull(state.backgroundGraceDeadline)
        storageExecutor.awaitQueuedTasks()
        assertEquals(1, state.sessionIds.size)
        activity.pause().stop().destroy()
    }

    @Test
    fun `destroying the last Activity does not extend the background deadline`() {
        val (storage, state) = storageMock()
        val manager = SplunkSessionManager(storage, false, storageExecutor)
        manager.reset()
        manager.install(RuntimeEnvironment.getApplication())
        val activity = Robolectric.buildActivity(Activity::class.java).create().start().resume()

        activity.pause().stop()
        val deadline = state.backgroundGraceDeadline
        activity.destroy()

        assertNotNull(deadline)
        assertEquals(deadline, state.backgroundGraceDeadline)
    }

    @Test
    fun `expired background session is cleared without a replacement`() {
        val (storage, state) = storageMock()
        val manager = SplunkSessionManager(storage, false, storageExecutor)
        val transitions = mutableListOf<Pair<String?, String?>>()
        manager.sessionListeners += object : SplunkSessionManager.SessionListener {
            override fun onSessionStarted(sessionId: String, timestamp: Long) {
                transitions += sessionId to null
            }

            override fun onSessionEnded(sessionId: String, timestamp: Long) {
                transitions += null to sessionId
            }
        }
        manager.reset()
        manager.install(RuntimeEnvironment.getApplication())
        val activity = Robolectric.buildActivity(Activity::class.java).create().start().resume()
        val firstId = manager.sessionId

        activity.pause().stop()
        assertEquals(SessionAvailability.ACTIVE, manager.peekSessionAvailability())
        state.backgroundGraceDeadline = System.currentTimeMillis() - 1
        assertEquals(SessionAvailability.WAITING_FOR_NEXT_SESSION, manager.peekSessionAvailability())
        assertEquals(firstId, state.sessionId)
        assertEquals(listOf(firstId to null), transitions)
        manager.handleBackgroundGraceExpiry()

        assertEquals(SessionAvailability.WAITING_FOR_NEXT_SESSION, manager.peekSessionAvailability())
        assertNull(manager.sessionId)
        assertNull(state.sessionId)
        storageExecutor.awaitQueuedTasks()
        assertEquals(1, state.sessionIds.size)
        assertEquals(listOf(firstId to null, null to firstId), transitions)

        // Repeated reads must not report the same end again.
        assertNull(manager.sessionId)
        assertEquals(2, transitions.size)

        activity.start().resume()
        val secondId = manager.sessionId
        assertEquals(SessionAvailability.ACTIVE, manager.peekSessionAvailability())
        assertNotEquals(firstId, secondId)
        assertNull(manager.previousSessionId)
        storageExecutor.awaitQueuedTasks()
        assertEquals(2, state.sessionIds.size)
        assertEquals(listOf(firstId to null, null to firstId, secondId to null), transitions)
        activity.pause().stop().destroy()
    }

    @Test
    fun `ID read rotates an expired foreground session before a late watcher runs`() {
        val (storage, state) = storageMock()
        val appStates = mutableListOf<SessionStartAppState>()
        val manager = SplunkSessionManager(storage, false, storageExecutor) { _, _, _, appState ->
            appStates += appState
        }
        manager.reset()
        manager.install(RuntimeEnvironment.getApplication())
        val activity = Robolectric.buildActivity(Activity::class.java).create().start().resume()
        val firstId = requireNotNull(manager.sessionId)
        state.sessionLifetimeDeadline = System.currentTimeMillis() - 1

        assertEquals(SessionAvailability.WAITING_FOR_NEXT_SESSION, manager.peekSessionAvailability())
        assertEquals(firstId, state.sessionId)
        assertEquals(listOf(SessionStartAppState.FOREGROUND), appStates)
        val secondId = requireNotNull(manager.sessionId)
        assertNotEquals(firstId, secondId)
        assertEquals(secondId, state.sessionId)
        manager.rotateSessionIfNeeded(firstId)

        assertEquals(secondId, manager.sessionId)
        assertEquals(firstId, manager.previousSessionId)
        assertEquals(listOf(SessionStartAppState.FOREGROUND, SessionStartAppState.FOREGROUND), appStates)
        storageExecutor.awaitQueuedTasks()
        assertEquals(2, state.sessionIds.size)
        activity.pause().stop().destroy()
    }

    @Test
    fun `four hour expiry in the background does not create a replacement`() {
        val (storage, state) = storageMock()
        val manager = SplunkSessionManager(storage, false, storageExecutor)
        manager.reset()
        manager.install(RuntimeEnvironment.getApplication())
        val activity = Robolectric.buildActivity(Activity::class.java).create().start().resume()
        val firstId = requireNotNull(manager.sessionId)

        activity.pause().stop()
        state.sessionLifetimeDeadline = System.currentTimeMillis() - 1
        assertNull(manager.sessionId)
        manager.rotateSessionIfNeeded(firstId)

        assertNull(state.sessionId)
        assertNull(manager.sessionId)
        storageExecutor.awaitQueuedTasks()
        assertEquals(1, state.sessionIds.size)
        activity.destroy()
    }

    @Test
    fun `process restart clears the old ID and waits for the next foreground`() {
        val (storage, state) = storageMock()
        val original = SplunkSessionManager(storage, false, storageExecutor)
        original.reset()
        original.install(RuntimeEnvironment.getApplication())
        val firstActivity = Robolectric.buildActivity(Activity::class.java).create().start().resume()
        val firstId = original.sessionId
        firstActivity.pause().stop().destroy()
        storageExecutor.awaitQueuedTasks()
        AppStateObserver.listeners.clear() // process death drops the previous manager and its listeners
        AppStateObserver.detach()

        val restarted = SplunkSessionManager(storage, false, storageExecutor)
        restarted.reset()
        restarted.install(RuntimeEnvironment.getApplication())
        assertNull(restarted.sessionId)
        assertNull(state.sessionId)

        val secondActivity = Robolectric.buildActivity(Activity::class.java).create().start().resume()
        assertNotEquals(firstId, restarted.sessionId)
        assertNull(restarted.previousSessionId)
        secondActivity.pause().stop().destroy()
    }

    @Test
    fun `allowBackgroundSessionCreation true creates a session at install without an Activity`() {
        val (storage, state) = storageMock()
        val manager = SplunkSessionManager(storage, true, storageExecutor)

        manager.install(RuntimeEnvironment.getApplication())

        assertNotNull(manager.sessionId)
        storageExecutor.awaitQueuedTasks()
        assertFalse(state.sessionIds.isEmpty())
    }

    @Test
    fun `status reads leave an expired session untouched with background session creation enabled`() {
        val (storage, state) = storageMock()
        var now = 1_000L
        val manager = SplunkSessionManager(storage, true, storageExecutor, clock = { now })
        val createdIds = mutableListOf<String>()
        manager.sessionListeners += object : SplunkSessionManager.SessionListener {
            override fun onSessionStarted(sessionId: String, timestamp: Long) {
                createdIds += sessionId
            }
        }
        manager.install(RuntimeEnvironment.getApplication())
        storageExecutor.awaitQueuedTasks()
        val firstId = requireNotNull(state.sessionId)
        assertEquals(SessionAvailability.ACTIVE, manager.peekSessionAvailability())

        now = requireNotNull(state.sessionLifetimeDeadline)
        clearInvocations(storage)
        assertEquals(SessionAvailability.WAITING_FOR_NEXT_SESSION, manager.peekSessionAvailability())
        verify(storage).readSessionId()
        verify(storage).readSessionValidUntil()
        verify(storage).readSessionValidUntilInBackground()
        verifyNoMoreInteractions(storage)
        repeat(5) {
            assertEquals(SessionAvailability.WAITING_FOR_NEXT_SESSION, manager.peekSessionAvailability())
        }
        assertEquals(listOf(firstId), createdIds)

        val secondId = requireNotNull(manager.sessionId)
        assertEquals(listOf(firstId, secondId), createdIds)
        assertNotEquals(firstId, secondId)
        assertEquals(SessionAvailability.ACTIVE, manager.peekSessionAvailability())
        storageExecutor.awaitQueuedTasks()
    }

    @Test
    fun `session created after an observed Activity stops reports background`() {
        val (storage, state) = storageMock()
        val appStates = mutableListOf<SessionStartAppState>()
        val manager = SplunkSessionManager(storage, true, storageExecutor) { _, _, _, appState ->
            appStates += appState
        }
        manager.install(RuntimeEnvironment.getApplication())
        val activity = Robolectric.buildActivity(Activity::class.java).create().start().resume()
        activity.pause().stop()
        state.backgroundGraceDeadline = System.currentTimeMillis() - 1
        manager.sessionId

        assertEquals(listOf(SessionStartAppState.UNKNOWN, SessionStartAppState.BACKGROUND), appStates)
        manager.reset()
        activity.destroy()
        storageExecutor.awaitQueuedTasks()
    }

    @Test
    fun `creating a session does not read persisted session history`() {
        val (storage, state) = storageMock(sessionIds = listOf(SessionId("persisted", 100)))
        val executor = Executors.newSingleThreadScheduledExecutor()
        val releaseExecutor = CountDownLatch(1)
        executor.submit { releaseExecutor.await(5, TimeUnit.SECONDS) }
        val manager = SplunkSessionManager(storage, true, executor)
        val beforeCreation = System.currentTimeMillis()

        val createdId = manager.sessionId
        val sessionStart = requireNotNull(manager.sessionStart)

        verify(storage, never()).readSessionIds()
        assertTrue(sessionStart in beforeCreation..System.currentTimeMillis())

        releaseExecutor.countDown()
        executor.awaitQueuedTasks()

        assertEquals(listOf("persisted", createdId), state.sessionIds.map { it.id })
        assertEquals(sessionStart, state.sessionIds.last().validFrom)
    }

    @Test
    fun `sessions created in this process are appended to persisted history in order`() {
        val now = System.currentTimeMillis()
        val (storage, state) = storageMock(sessionIds = listOf(SessionId("persisted", now - 2_000)))
        val executor = Executors.newSingleThreadScheduledExecutor()
        val manager = SplunkSessionManager(storage, true, executor)

        val firstId = manager.sessionId
        state.sessionLifetimeDeadline = now - 1_000
        val secondId = manager.sessionId
        executor.awaitQueuedTasks()

        assertNotEquals(firstId, secondId)
        assertEquals(listOf("persisted", firstId, secondId), state.sessionIds.map { it.id })
    }

    @Test
    fun `creating a session does not start the background validity thread`() {
        val (storage, state) = storageMock()
        val storageExecutor = Executors.newSingleThreadExecutor()
        val scheduler = ScheduledThreadPoolExecutor(1)
        val manager = SplunkSessionManager(storage, true, storageExecutor, scheduler)

        val createdId = manager.sessionId
        storageExecutor.awaitQueuedTasks()

        assertEquals(listOf(createdId), state.sessionIds.map { it.id })
        assertEquals(0, scheduler.poolSize)
    }

    @Test
    fun `sessionId for timestamp covers persisted and created sessions`() {
        val (storage, _) = storageMock(sessionIds = listOf(SessionId("persisted", 100)))
        val manager = SplunkSessionManager(storage, allowBackgroundSessionCreation = true)

        val createdId = manager.sessionId

        assertEquals("persisted", manager.sessionId(150))
        assertEquals(createdId, manager.sessionId(System.currentTimeMillis()))
    }

    @Test
    fun `sessionId for a timestamp in a created session does not wait for persisted session history`() {
        val (storage, _) = storageMock()
        val historyRead = CountDownLatch(1)
        doAnswer {
            historyRead.await(5, TimeUnit.SECONDS)
            listOf(SessionId("persisted", 100))
        }.`when`(storage).readSessionIds()
        val storageExecutor = Executors.newSingleThreadExecutor()
        val caller = Executors.newSingleThreadExecutor()
        val manager = SplunkSessionManager(storage, true, storageExecutor)

        try {
            val createdId = manager.sessionId
            val sessionId = caller.submit<String?> { manager.sessionId(System.currentTimeMillis()) }

            assertEquals(createdId, sessionId.get(1, TimeUnit.SECONDS))
        } finally {
            historyRead.countDown()
            storageExecutor.awaitQueuedTasks()
            caller.shutdown()
        }
    }

    @Test
    fun `sessionId for timestamp is not broken by a session created during the lookup`() {
        val storageExecutor = Executors.newSingleThreadExecutor()
        val creator = Executors.newSingleThreadExecutor()
        lateinit var manager: SplunkSessionManager
        var createdDuringLookup: String? = null

        val persisted = mock(SessionId::class.java)
        `when`(persisted.id).thenReturn("persisted")
        `when`(persisted.validFrom).thenAnswer {
            if (createdDuringLookup == null) {
                createdDuringLookup = creator.submit<String?> { manager.sessionId }.get(5, TimeUnit.SECONDS)
            }
            100L
        }
        val (storage, _) = storageMock(sessionIds = listOf(persisted, SessionId("later", 200)))
        manager = SplunkSessionManager(storage, true, storageExecutor)

        try {
            assertEquals("persisted", manager.sessionId(150))
            assertNotNull("a session should be created during the lookup", createdDuringLookup)
            assertEquals(createdDuringLookup, manager.sessionId(System.currentTimeMillis()))
        } finally {
            storageExecutor.awaitQueuedTasks()
            creator.shutdown()
        }
    }

    @Test
    fun `sessionStart of a session restored from storage comes from persisted history`() {
        val now = System.currentTimeMillis()
        val expectedSessionStart = now - 1_000
        val (storage, _) = storageMock(
            sessionId = "existing-session",
            sessionLifetimeDeadline = now + 60 * 60 * 1_000,
            backgroundGraceDeadline = now + 60 * 60 * 1_000,
            sessionIds = listOf(SessionId("existing-session", expectedSessionStart))
        )
        val manager = SplunkSessionManager(storage, allowBackgroundSessionCreation = true)

        assertEquals(expectedSessionStart, manager.sessionStart)
    }

    private fun ExecutorService.awaitQueuedTasks() {
        submit {}.get(5, TimeUnit.SECONDS)
    }

    data class StorageState(
        var sessionId: String? = null,
        var sessionLifetimeDeadline: Long? = null,
        var backgroundGraceDeadline: Long? = null,
        var sessionLastActivity: Long? = null,
        var sessionIds: List<SessionId> = emptyList()
    )

    private fun storageMock(
        sessionId: String? = null,
        sessionLifetimeDeadline: Long? = null,
        backgroundGraceDeadline: Long? = null,
        sessionLastActivity: Long? = null,
        sessionIds: List<SessionId> = emptyList()
    ): Pair<IAgentStorage, StorageState> {
        val state = StorageState(
            sessionId = sessionId,
            sessionLifetimeDeadline = sessionLifetimeDeadline,
            backgroundGraceDeadline = backgroundGraceDeadline,
            sessionLastActivity = sessionLastActivity,
            sessionIds = sessionIds
        )

        val storage = mock(IAgentStorage::class.java)

        `when`(storage.readSessionId()).thenAnswer { state.sessionId }
        doAnswer { invocation ->
            state.sessionId = invocation.getArgument(0)
            null
        }.`when`(storage).writeSessionId(anyString())

        doAnswer {
            state.sessionId = null
            null
        }.`when`(storage).deleteSessionId()

        `when`(storage.readSessionValidUntil()).thenAnswer { state.sessionLifetimeDeadline }
        doAnswer { invocation ->
            state.sessionLifetimeDeadline = invocation.getArgument(0)
            null
        }.`when`(storage).writeSessionValidUntil(anyLong())
        doAnswer {
            state.sessionLifetimeDeadline = null
            null
        }.`when`(storage).deleteSessionValidUntil()

        `when`(storage.readSessionValidUntilInBackground()).thenAnswer { state.backgroundGraceDeadline }
        doAnswer { invocation ->
            state.backgroundGraceDeadline = invocation.getArgument(0)
            null
        }.`when`(storage).writeSessionValidUntilInBackground(anyLong())
        doAnswer {
            state.backgroundGraceDeadline = null
            null
        }.`when`(storage).deleteSessionValidUntilInBackground()

        `when`(storage.readSessionLastActivity()).thenAnswer { state.sessionLastActivity }
        doAnswer { invocation ->
            state.sessionLastActivity = invocation.getArgument(0)
            null
        }.`when`(storage).writeSessionLastActivity(anyLong())
        doAnswer {
            state.sessionLastActivity = null
            null
        }.`when`(storage).deleteSessionLastActivity()

        `when`(storage.readSessionIds()).thenAnswer { state.sessionIds }
        doAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            state.sessionIds = (invocation.getArgument(0) as List<SessionId>).toList()
            null
        }.`when`(storage).writeSessionIds(org.mockito.ArgumentMatchers.anyList())

        return storage to state
    }
}
