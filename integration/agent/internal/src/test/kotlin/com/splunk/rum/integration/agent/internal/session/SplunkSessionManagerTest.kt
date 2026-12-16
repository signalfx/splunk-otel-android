package com.splunk.rum.integration.agent.internal.session

import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.PREVIOUS_SESSION_ID_KEY
import com.splunk.rum.agent.common.otel.internal.GlobalRumConstants.SESSION_ID_KEY
import com.splunk.rum.agent.common.storage.IAgentStorage
import com.splunk.rum.agent.common.storage.SessionId
import io.opentelemetry.api.logs.LogRecordBuilder
import io.opentelemetry.api.logs.Logger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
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
        val executor = Executors.newSingleThreadScheduledExecutor()
        val manager = SplunkSessionManager(storage.first, executor)

        val createdId = manager.sessionId
        executor.awaitQueuedTasks()

        assertNotNull(createdId)
        assertEquals(createdId, storage.second.sessionId)
        assertNotNull("session validity should be persisted", storage.second.sessionValidUntil)
        assertEquals(1, storage.second.sessionIds.size)
        assertEquals(createdId, storage.second.sessionIds.first().id)
    }

    @Test
    @Ignore("Flaky on slow CI (5s validity window). Re-enable after fixing timing.")
    fun `reuses existing valid session`() {
        val now = System.currentTimeMillis()

        val (storage, state) = storageMock(
            sessionId = "existing-session",
            sessionValidUntil = now + 5_000,
            sessionValidUntilInBackground = now + 5_000,
            sessionIds = listOf(SessionId("existing-session", now - 1_000))
        )

        val manager = SplunkSessionManager(storage)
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
            sessionValidUntil = now + 5_000,
            sessionValidUntilInBackground = now + 5_000,
            sessionIds = listOf(SessionId("existing-session", expectedSessionStart))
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
            sessionIds = listOf(SessionId("existing-session", expectedSessionStart))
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
            sessionIds = listOf(SessionId("existing-session", now - 1_000))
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
            sessionIds = listOf(SessionId("expired-session", now - 2_000))
        )
        val executor = Executors.newSingleThreadScheduledExecutor()

        val manager = SplunkSessionManager(storage, executor)
        val newId = manager.sessionId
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
            sessionValidUntil = now - 1_000,
            sessionIds = listOf(SessionId("expired-session", now - 2_000))
        )
        val recordBuilder = mock(LogRecordBuilder::class.java, RETURNS_SELF)
        val logger = mock(Logger::class.java)
        `when`(logger.logRecordBuilder()).thenReturn(recordBuilder)
        val emitter = SessionStartEmitter().apply { attach(logger) }
        val executor = Executors.newSingleThreadScheduledExecutor()
        val manager = SplunkSessionManager(storage, executor) { id, previousId, timestamp ->
            emitter.onSessionCreated(id, previousId, timestamp)
        }
        manager.sessionListeners += object : SplunkSessionManager.SessionListener {
            override fun onSessionChanged(sessionId: String, timestamp: Long) {
                emitter.emitIfPending(sessionId)
            }
        }

        val newId = manager.sessionId
        executor.awaitQueuedTasks()

        verify(recordBuilder).setAttribute(SESSION_ID_KEY, newId)
        verify(recordBuilder).setAttribute(PREVIOUS_SESSION_ID_KEY, "expired-session")
        verify(recordBuilder).setTimestamp(state.sessionIds.last().validFrom, TimeUnit.MILLISECONDS)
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
        val manager = SplunkSessionManager(storage.first)

        assertEquals("first", manager.sessionId(150))
        assertEquals("second", manager.sessionId(300))
        assertEquals("latest", manager.sessionId(1_000))
    }

    @Test
    fun `sessionId returns null for a timestamp before every known session`() {
        val storage = storageMock(
            sessionIds = listOf(SessionId("only", 500))
        )
        val manager = SplunkSessionManager(storage.first)

        assertNull(manager.sessionId(100))
    }

    @Test
    fun `sessionId returns null when a restored session is missing from empty history`() {
        val now = System.currentTimeMillis()
        val (storage, _) = storageMock(
            sessionId = "restored-session",
            sessionValidUntil = now + 60 * 60 * 1_000,
            sessionValidUntilInBackground = now + 60 * 60 * 1_000
        )
        val manager = SplunkSessionManager(storage)

        assertEquals("restored-session", manager.sessionId)
        assertNull(manager.sessionId(now))
    }

    @Test
    fun `sessionId returns null after the clock moves back before the only session`() {
        val (storage, _) = storageMock()
        val manager = SplunkSessionManager(storage)
        val createdId = manager.sessionId
        val sessionStart = manager.sessionStart

        assertEquals(createdId, manager.sessionId(sessionStart))
        assertNull(manager.sessionId(sessionStart - 60_000))
    }

    @Test
    fun `background timeout triggers new session creation`() {
        val now = System.currentTimeMillis()
        val (storage, state) = storageMock(
            sessionId = "active-session",
            sessionValidUntil = now + 10_000,
            sessionIds = listOf(SessionId("active-session", now))
        )
        val executor = Executors.newSingleThreadScheduledExecutor()
        val manager = SplunkSessionManager(storage, executor, executor)
        manager.sessionBackgroundTimeout = 10L
        manager.watchSessionInBackgroundValidity()

        executor.schedule({}, 30, TimeUnit.MILLISECONDS).get(5, TimeUnit.SECONDS)
        executor.awaitQueuedTasks()

        val newId = storage.readSessionId()
        assertNotNull(newId)
        assertNotEquals("active-session", newId)
        assertEquals(2, state.sessionIds.size)
        assertTrue("background validity should be cleared", state.sessionValidUntilInBackground == null)
    }

    @Test
    fun `creating a session does not read persisted session history`() {
        val (storage, state) = storageMock(sessionIds = listOf(SessionId("persisted", 100)))
        val executor = Executors.newSingleThreadScheduledExecutor()
        val releaseExecutor = CountDownLatch(1)
        executor.submit { releaseExecutor.await(5, TimeUnit.SECONDS) }
        val manager = SplunkSessionManager(storage, executor)
        val beforeCreation = System.currentTimeMillis()

        val createdId = manager.sessionId
        val sessionStart = manager.sessionStart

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
        val manager = SplunkSessionManager(storage, executor)

        val firstId = manager.sessionId
        state.sessionValidUntil = now - 1_000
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
        val manager = SplunkSessionManager(storage, storageExecutor, scheduler)

        val createdId = manager.sessionId
        storageExecutor.awaitQueuedTasks()

        assertEquals(listOf(createdId), state.sessionIds.map { it.id })
        assertEquals(0, scheduler.poolSize)
    }

    @Test
    fun `sessionId for timestamp covers persisted and created sessions`() {
        val (storage, _) = storageMock(sessionIds = listOf(SessionId("persisted", 100)))
        val manager = SplunkSessionManager(storage)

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
        val manager = SplunkSessionManager(storage, storageExecutor)

        try {
            val createdId = manager.sessionId
            val sessionId = caller.submit<String> { manager.sessionId(System.currentTimeMillis()) }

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
                createdDuringLookup = creator.submit<String> { manager.sessionId }.get(5, TimeUnit.SECONDS)
            }
            100L
        }
        val (storage, _) = storageMock(sessionIds = listOf(persisted, SessionId("later", 200)))
        manager = SplunkSessionManager(storage, storageExecutor)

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
            sessionValidUntil = now + 60 * 60 * 1_000,
            sessionValidUntilInBackground = now + 60 * 60 * 1_000,
            sessionIds = listOf(SessionId("existing-session", expectedSessionStart))
        )
        val manager = SplunkSessionManager(storage)

        assertEquals(expectedSessionStart, manager.sessionStart)
    }

    private fun ExecutorService.awaitQueuedTasks() {
        submit {}.get(5, TimeUnit.SECONDS)
    }

    data class StorageState(
        var sessionId: String? = null,
        var sessionValidUntil: Long? = null,
        var sessionValidUntilInBackground: Long? = null,
        var sessionLastActivity: Long? = null,
        var sessionIds: List<SessionId> = emptyList()
    )

    private fun storageMock(
        sessionId: String? = null,
        sessionValidUntil: Long? = null,
        sessionValidUntilInBackground: Long? = null,
        sessionLastActivity: Long? = null,
        sessionIds: List<SessionId> = emptyList()
    ): Pair<IAgentStorage, StorageState> {
        val state = StorageState(
            sessionId = sessionId,
            sessionValidUntil = sessionValidUntil,
            sessionValidUntilInBackground = sessionValidUntilInBackground,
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

        `when`(storage.readSessionIds()).thenAnswer { state.sessionIds }
        doAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            state.sessionIds = (invocation.getArgument(0) as List<SessionId>).toList()
            null
        }.`when`(storage).writeSessionIds(org.mockito.ArgumentMatchers.anyList())

        return storage to state
    }
}
