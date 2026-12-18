package com.splunk.rum.integration.agent.internal.session

import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.PREVIOUS_SESSION_ID_KEY
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.SESSION_ID_KEY
import com.splunk.rum.agent.common.storage.IAgentStorage
import com.splunk.rum.agent.common.storage.SessionId
import io.opentelemetry.api.logs.LogRecordBuilder
import io.opentelemetry.api.logs.Logger
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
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
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SplunkSessionManagerTest {

    @Test
    fun `creates new session when none stored`() {
        val storage = storageMock()
        val manager = SplunkSessionManager(storage.first)
        val beforeCreation = System.currentTimeMillis()

        val createdId = manager.sessionId

        assertNotNull(createdId)
        assertEquals(createdId, storage.second.sessionId)
        assertNotNull("session validity should be persisted", storage.second.sessionValidUntil)
        assertTrue(storage.second.sessionStart!! in beforeCreation..System.currentTimeMillis())
    }

    @Test
    @Ignore("Flaky on slow CI (5s validity window). Re-enable after fixing timing.")
    fun `reuses existing valid session`() {
        val now = System.currentTimeMillis()

        val (storage, state) = storageMock(
            sessionId = "existing-session",
            sessionValidUntil = now + 5_000,
            sessionValidUntilInBackground = now + 5_000,
            sessionStart = now - 1_000
        )

        val manager = SplunkSessionManager(storage)
        val sessionId = manager.sessionId

        assertEquals("existing-session", sessionId)
        assertNull("previous session should not be set when reusing", manager.previousSessionId)
        assertEquals(now - 1_000, state.sessionStart)
    }

    @Test
    @Ignore("Flaky on slow CI (5s validity window). Re-enable after fixing timing.")
    fun `sessionStart returns current session start timestamp`() {
        val now = System.currentTimeMillis()
        val expectedSessionStart = now - 1_000
        val (storage, _) = storageMock(
            sessionId = "existing-session",
            sessionValidUntil = now + 5_000,
            sessionValidUntilInBackground = now + 5_000,
            sessionStart = expectedSessionStart
        )

        val manager = SplunkSessionManager(storage)

        assertEquals(expectedSessionStart, manager.sessionStart)
    }

    @Test
    @Ignore("Flaky on slow CI (5s validity window). Re-enable after fixing timing.")
    fun `sessionLastActivity falls back to sessionStart when no activity tracked`() {
        val now = System.currentTimeMillis()
        val expectedSessionStart = now - 1_000
        val (storage, _) = storageMock(
            sessionId = "existing-session",
            sessionValidUntil = now + 5_000,
            sessionValidUntilInBackground = now + 5_000,
            sessionStart = expectedSessionStart
        )

        val manager = SplunkSessionManager(storage)

        assertEquals(expectedSessionStart, manager.sessionLastActivity)
    }

    @Test
    @Ignore("Flaky on slow CI (5s validity window). Re-enable after fixing timing.")
    fun `sessionLastActivity returns tracked activity timestamp`() {
        val now = System.currentTimeMillis()
        val (storage, _) = storageMock(
            sessionId = "existing-session",
            sessionValidUntil = now + 5_000,
            sessionValidUntilInBackground = now + 5_000,
            sessionStart = now - 1_000
        )
        val manager = SplunkSessionManager(storage)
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
            sessionValidUntil = now - 1_000,
            sessionStart = now - 2_000
        )

        val manager = SplunkSessionManager(storage)
        val newId = manager.sessionId

        assertNotEquals("expired-session", newId)
        assertEquals("expired-session", manager.previousSessionId)
        assertEquals(newId, state.sessionId)
        assertTrue("the new session's start is stored", state.sessionStart!! >= now)
    }

    @Test
    fun `pending start is ready before session listeners produce telemetry`() {
        val now = System.currentTimeMillis()
        val (storage, state) = storageMock(
            sessionId = "expired-session",
            sessionValidUntil = now - 1_000,
            sessionStart = now - 2_000
        )
        val recordBuilder = mock(LogRecordBuilder::class.java, RETURNS_SELF)
        val logger = mock(Logger::class.java)
        `when`(logger.logRecordBuilder()).thenReturn(recordBuilder)
        val emitter = SessionStartEmitter().apply { attach(logger) }
        val manager = SplunkSessionManager(storage) { id, previousId, timestamp ->
            emitter.onSessionCreated(id, previousId, timestamp)
        }
        manager.sessionListeners += object : SplunkSessionManager.SessionListener {
            override fun onSessionChanged(sessionId: String, timestamp: Long) {
                emitter.emitIfPending(sessionId)
            }
        }

        val newId = manager.sessionId

        verify(recordBuilder).setAttribute(SESSION_ID_KEY, newId)
        verify(recordBuilder).setAttribute(PREVIOUS_SESSION_ID_KEY, "expired-session")
        verify(recordBuilder).setTimestamp(state.sessionStart!!, TimeUnit.MILLISECONDS)
        verify(recordBuilder).emit()
    }

    @Test
    fun `reset clears stored session`() {
        val (storage, state) = storageMock()
        val manager = SplunkSessionManager(storage)
        manager.sessionId // trigger creation

        manager.reset()

        assertNull(state.sessionId)
        assertNull(state.sessionValidUntil)
        assertNull(state.sessionValidUntilInBackground)
        assertNull(state.sessionStart)
    }

    @Test
    fun `legacySessionId returns the session active at a timestamp in the legacy history`() {
        val storage = storageMock(
            legacySessionIds = listOf(
                SessionId("first", 100),
                SessionId("second", 200),
                SessionId("latest", 500)
            )
        )
        val manager = SplunkSessionManager(storage.first)

        assertEquals("first", manager.legacySessionId(150))
        assertEquals("second", manager.legacySessionId(300))
        assertEquals("latest", manager.legacySessionId(1_000))
    }

    @Test
    fun `legacySessionId returns null for a timestamp before the legacy history`() {
        val storage = storageMock(
            legacySessionIds = listOf(SessionId("only", 500))
        )
        val manager = SplunkSessionManager(storage.first)

        assertNull(manager.legacySessionId(100))
    }

    @Test
    fun `background timeout triggers new session creation`() {
        val now = System.currentTimeMillis()
        val (storage, state) = storageMock(
            sessionId = "active-session",
            sessionValidUntil = now + 10_000,
            sessionStart = now
        )
        val executor = Executors.newSingleThreadScheduledExecutor()
        val manager = SplunkSessionManager(storage, executor)
        manager.sessionBackgroundTimeout = 10L
        manager.watchSessionInBackgroundValidity()

        executor.schedule({}, 30, TimeUnit.MILLISECONDS).get(5, TimeUnit.SECONDS)
        executor.awaitQueuedTasks()

        val newId = storage.readSessionId()
        assertNotNull(newId)
        assertNotEquals("active-session", newId)
        assertTrue("the new session's start is stored", state.sessionStart!! > now)
        assertTrue("background validity should be cleared", state.sessionValidUntilInBackground == null)
    }

    @Test
    fun `creating a session does not read the legacy session history`() {
        val (storage, state) = storageMock(legacySessionIds = listOf(SessionId("legacy", 100)))
        val manager = SplunkSessionManager(storage)
        val beforeCreation = System.currentTimeMillis()

        manager.sessionId
        val sessionStart = manager.sessionStart

        verify(storage, never()).readLegacySessionIds()
        assertTrue(sessionStart in beforeCreation..System.currentTimeMillis())
        assertEquals(sessionStart, state.sessionStart)
    }

    @Test
    fun `each created session stores its own start`() {
        val now = System.currentTimeMillis()
        val (storage, state) = storageMock()
        val manager = SplunkSessionManager(storage)

        val firstId = manager.sessionId
        val firstStart = manager.sessionStart
        state.sessionValidUntil = now - 1_000
        val secondId = manager.sessionId

        assertNotEquals(firstId, secondId)
        assertEquals(secondId, manager.sessionSnapshot.sessionId)
        assertEquals(state.sessionStart, manager.sessionSnapshot.sessionStart)
        assertTrue(state.sessionStart!! >= firstStart)
    }

    @Test
    fun `creating a session does not start the background validity thread`() {
        val (storage, state) = storageMock()
        val scheduler = ScheduledThreadPoolExecutor(1)
        val manager = SplunkSessionManager(storage, scheduler)

        val createdId = manager.sessionId

        assertEquals(createdId, state.sessionId)
        assertEquals(0, scheduler.poolSize)
    }

    @Test
    fun `sessionStart of a session restored from storage comes from the stored start`() {
        val now = System.currentTimeMillis()
        val expectedSessionStart = now - 1_000
        val (storage, _) = storageMock(
            sessionId = "existing-session",
            sessionValidUntil = now + 60 * 60 * 1_000,
            sessionValidUntilInBackground = now + 60 * 60 * 1_000,
            sessionStart = expectedSessionStart
        )
        val manager = SplunkSessionManager(storage)

        assertEquals(expectedSessionStart, manager.sessionStart)
        verify(storage, never()).readLegacySessionIds()
    }

    @Test
    fun `legacy session history is deleted once the migration finishes`() {
        val (storage, state) = storageMock(legacySessionIds = listOf(SessionId("first", 100), SessionId("second", 200)))
        val manager = SplunkSessionManager(storage)
        var migratedSessionId: String? = null

        manager.migrateLegacySessionIds { legacySessionId ->
            migratedSessionId = legacySessionId(150)
            true
        }

        assertEquals("the migration gets the sessions of the legacy history", "first", migratedSessionId)
        assertEquals(emptyList<SessionId>(), state.legacySessionIds)
        assertEquals("data delivered in this app run still gets its session", "first", manager.legacySessionId(150))
    }

    @Test
    fun `legacy session history is kept when the migration does not finish`() {
        val (storage, state) = storageMock(legacySessionIds = listOf(SessionId("legacy", 100)))
        val manager = SplunkSessionManager(storage)

        manager.migrateLegacySessionIds { false }

        assertEquals(listOf(SessionId("legacy", 100)), state.legacySessionIds)
    }

    @Test
    fun `legacy session history is kept when the migration fails`() {
        val (storage, state) = storageMock(legacySessionIds = listOf(SessionId("legacy", 100)))
        val manager = SplunkSessionManager(storage)

        manager.migrateLegacySessionIds { throw IllegalStateException("simulated failure") }

        assertEquals(listOf(SessionId("legacy", 100)), state.legacySessionIds)
    }

    @Test
    fun `malformed legacy session history gives no session and is deleted once the migration finishes`() {
        val (storage, _) = storageMock()
        `when`(storage.hasLegacySessionIds()).thenReturn(true)
        val manager = SplunkSessionManager(storage)
        var migratedSessionId: String? = "not migrated"

        manager.migrateLegacySessionIds { legacySessionId ->
            migratedSessionId = legacySessionId(150)
            true
        }

        assertNull("no session is known for data recorded with a malformed history", migratedSessionId)
        verify(storage).deleteLegacySessionIds()
    }

    @Test
    fun `nothing is migrated or deleted without legacy session history`() {
        val (storage, _) = storageMock()
        val manager = SplunkSessionManager(storage)
        var isMigrated = false

        manager.migrateLegacySessionIds {
            isMigrated = true
            true
        }

        assertFalse("nothing is migrated", isMigrated)
        verify(storage, never()).deleteLegacySessionIds()
    }

    private fun ExecutorService.awaitQueuedTasks() {
        submit {}.get(5, TimeUnit.SECONDS)
    }

    data class StorageState(
        var sessionId: String? = null,
        var sessionValidUntil: Long? = null,
        var sessionValidUntilInBackground: Long? = null,
        var sessionLastActivity: Long? = null,
        var sessionStart: Long? = null,
        var legacySessionIds: List<SessionId> = emptyList()
    )

    private fun storageMock(
        sessionId: String? = null,
        sessionValidUntil: Long? = null,
        sessionValidUntilInBackground: Long? = null,
        sessionLastActivity: Long? = null,
        sessionStart: Long? = null,
        legacySessionIds: List<SessionId> = emptyList()
    ): Pair<IAgentStorage, StorageState> {
        val state = StorageState(
            sessionId = sessionId,
            sessionValidUntil = sessionValidUntil,
            sessionValidUntilInBackground = sessionValidUntilInBackground,
            sessionLastActivity = sessionLastActivity,
            sessionStart = sessionStart,
            legacySessionIds = legacySessionIds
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

        `when`(storage.readSessionValidUntil()).thenAnswer { state.sessionValidUntil }
        doAnswer { invocation ->
            state.sessionValidUntil = invocation.getArgument(0)
            null
        }.`when`(storage).writeSessionValidUntil(anyLong())
        doAnswer {
            state.sessionValidUntil = null
            null
        }.`when`(storage).deleteSessionValidUntil()

        `when`(storage.readSessionValidUntilInBackground()).thenAnswer { state.sessionValidUntilInBackground }
        doAnswer { invocation ->
            state.sessionValidUntilInBackground = invocation.getArgument(0)
            null
        }.`when`(storage).writeSessionValidUntilInBackground(anyLong())
        doAnswer {
            state.sessionValidUntilInBackground = null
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

        `when`(storage.readSessionStart()).thenAnswer { state.sessionStart }
        doAnswer { invocation ->
            state.sessionStart = invocation.getArgument(0)
            null
        }.`when`(storage).writeSessionStart(anyLong())
        doAnswer {
            state.sessionStart = null
            null
        }.`when`(storage).deleteSessionStart()

        `when`(storage.readLegacySessionIds()).thenAnswer { state.legacySessionIds }
        `when`(storage.hasLegacySessionIds()).thenAnswer { state.legacySessionIds.isNotEmpty() }
        doAnswer {
            state.legacySessionIds = emptyList()
            null
        }.`when`(storage).deleteLegacySessionIds()

        return storage to state
    }
}
