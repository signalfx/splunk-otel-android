/*
 * Copyright 2024 Splunk Inc.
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

package com.splunk.rum.integration.agent.internal.session

import android.app.Application
import androidx.annotation.VisibleForTesting
import com.splunk.rum.agent.common.otel.internal.SdkAssignedSession
import com.splunk.rum.agent.common.storage.IAgentStorage
import com.splunk.rum.agent.common.storage.SessionId as SessionIdStorageData
import com.splunk.rum.common.utils.AppStateObserver
import com.splunk.rum.common.utils.extensions.forEachFast
import com.splunk.rum.common.utils.extensions.safeSchedule
import com.splunk.rum.common.utils.extensions.safeSubmit
import com.splunk.rum.common.utils.thread.NamedThreadFactory
import com.splunk.rum.integration.agent.internal.id.SessionId
import com.splunk.rum.integration.agent.internal.session.SplunkSessionManager.SessionListener
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

interface ISplunkSessionManager {
    val allowBackgroundSessionCreation: Boolean
    val sessionId: String?
    val sessionStart: Long?
    val sessionLastActivity: Long?
    val sessionSnapshot: SessionSnapshot?
    val previousSessionId: String?
    val sessionListeners: MutableSet<SessionListener>
    val sessionIdAtInstall: String? get() = null

    fun install(application: Application)
    fun peekSessionId(): String? = null
    fun currentStartupSession(): SdkAssignedSession? = sessionId?.let { SdkAssignedSession(it, previousSessionId) }
    fun trackSessionActivity()
    fun trackSessionActivity(sessionId: String) = trackSessionActivity()
    fun captureSessionAndTrackActivity(): SdkAssignedSession? =
        currentStartupSession()?.also { trackSessionActivity(it.id) }
    fun reset()
    fun sessionId(timestamp: Long): String?
    fun sessionIdForReplay(start: Long, end: Long): String? = sessionId(start)
}

object NoOpSplunkSessionManager : ISplunkSessionManager {
    override val allowBackgroundSessionCreation = true
    override val sessionId: String? = null
    override val sessionSnapshot: SessionSnapshot? = null
    override val previousSessionId: String? = null
    override val sessionStart: Long? = null
    override val sessionLastActivity: Long? = null
    override val sessionListeners: MutableSet<SessionListener> = mutableSetOf()
    override fun install(application: Application) = Unit
    override fun trackSessionActivity() = Unit
    override fun reset() = Unit

    override fun sessionId(timestamp: Long): String? = null
}

class SplunkSessionManager internal constructor(
    private val agentStorage: IAgentStorage,
    override val allowBackgroundSessionCreation: Boolean,
    private val storageExecutor: ExecutorService = newStorageExecutor(),
    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val onSessionCreated: (String, String?, Long, SessionStartAppState) -> Unit = { _, _, _, _ -> }
) : ISplunkSessionManager {
    private val appStateObserver = AppStateObserver

    private var backgroundGraceWatcher: ScheduledFuture<*>? = null
    private var sessionLengthWatcher: ScheduledFuture<*>? = null
    private var isForeground = false
    private var isInstalled = false
    private var hasStartedOrRestoredSession = false

    @Volatile
    private var hasObservedForegroundActivity = false

    /** Sessions created by this instance, in creation order. Guarded by this instance's monitor. */
    private class CreatedSession(val data: SessionIdStorageData, var replayEnd: Long? = null)

    private val createdSessions = mutableListOf<CreatedSession>()

    /**
     * Session history written before this instance was created. It must be read before this instance
     * writes the history for the first time, otherwise it would already contain [createdSessions].
     */
    private val persistedSessionIds: List<SessionIdStorageData> by lazy { agentStorage.readSessionIds() }

    override val sessionSnapshot: SessionSnapshot?
        @Synchronized get() {
            val id = sessionId ?: return null
            val start = findSessionStart(id) ?: clock()
            val lastActivity = agentStorage.readSessionLastActivity() ?: start
            return SessionSnapshot(id, start, lastActivity)
        }

    override val sessionId: String?
        @Synchronized get() = if (allowBackgroundSessionCreation) {
            getOrCreateSessionId()
        } else {
            readCurrentSessionId()
        }

    override var previousSessionId: String? = null
        private set

    override val sessionStart: Long?
        get() = sessionSnapshot?.sessionStart

    override val sessionLastActivity: Long?
        get() = sessionSnapshot?.sessionLastActivity

    override val sessionListeners: MutableSet<SessionListener> = HashSet()

    @Volatile
    override var sessionIdAtInstall: String? = null
        private set

    // Startup eligibility needs the stored ID without triggering rollover.
    @Synchronized
    override fun peekSessionId(): String? = agentStorage.readSessionId()

    @JvmSynthetic
    @Synchronized
    fun checkSessionStatus(): SessionAvailability {
        if (!isInstalled) return SessionAvailability.UNAVAILABLE
        if (!hasStartedOrRestoredSession) return SessionAvailability.WAITING_FOR_FIRST_SESSION

        if (agentStorage.readSessionId() != null) {
            val now = clock()
            val lengthDeadline = agentStorage.readSessionValidUntil()
            val backgroundDeadline = agentStorage.readSessionValidUntilInBackground()
            if (lengthDeadline != null && lengthDeadline > now &&
                (backgroundDeadline == null || backgroundDeadline > now)
            ) {
                return SessionAvailability.ACTIVE
            }
        }
        return SessionAvailability.WAITING_FOR_NEXT_SESSION
    }

    @Synchronized
    override fun currentStartupSession(): SdkAssignedSession? = super.currentStartupSession()

    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    internal var sessionBackgroundTimeout: Long = DEFAULT_SESSION_BACKGROUND_TIMEOUT

    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    internal var maxSessionLength: Long = DEFAULT_SESSION_LENGTH

    override fun install(application: Application) {
        synchronized(this) {
            isInstalled = true
            if (appStateObserver.hasStartedActivity) hasObservedForegroundActivity = true
            sessionIdAtInstall = if (allowBackgroundSessionCreation) {
                getOrCreateSessionId().also { hasStartedOrRestoredSession = true }
            } else {
                null
            }
        }
        appStateObserver.listeners.add(AppStateObserverListener())
        appStateObserver.attach(application)

        // An Activity may have started before this manager installed its listener.
        if (!allowBackgroundSessionCreation && appStateObserver.hasStartedActivity) {
            sessionIdAtInstall = enterForeground()
        }
    }

    @Synchronized
    override fun reset() {
        isInstalled = false
        hasStartedOrRestoredSession = false
        if (createdSessions.isNotEmpty()) {
            agentStorage.readSessionId()?.let { closeReplayInterval(it, clock()) }
        }
        cancelBackgroundGraceWatcher()
        cancelSessionLengthWatcher()
        isForeground = false
        previousSessionId = null
        clearLastSession()
    }

    override fun sessionId(timestamp: Long): String? {
        val created = synchronized(this) { createdSessions.map { it.data } }

        return (created.latestValidAt(timestamp) ?: persistedSessionIds.latestValidAt(timestamp))
            ?.id
    }

    private fun List<SessionIdStorageData>.latestValidAt(timestamp: Long): SessionIdStorageData? =
        filter { it.validFrom <= timestamp }.maxByOrNull { it.validFrom }

    override fun sessionIdForReplay(start: Long, end: Long): String? {
        if (end <= start) return null
        if (allowBackgroundSessionCreation) return sessionId(start)

        synchronized(this) {
            // A chunk that ends after its session's cutoff is dropped, even when the next session began right away
            // (a rotation without a gap). The recorder cannot split the open chunk at a rotation, so the last chunk of
            // the earlier session, up to the recorder's 20 second chunk length, can be lost. Keeping it under that
            // session instead could upload frames recorded after the next session began, which may be sampled out.
            val session = createdSessions.lastOrNull { it.data.validFrom <= start }
            if (session != null) {
                val cutoff = session.replayEnd ?: replayDeadline(Long.MAX_VALUE)
                return session.data.id.takeIf { end <= cutoff }
            }
        }

        // A chunk that starts before this launch's first session was recorded in an earlier launch. This happens
        // after a crash: the recorder saves the open chunk and delivers it on the next launch. Its session is found by
        // start time in the stored session history. Since don't know when that session ended, the check above is
        // skipped and a crash chunk that crossed a session rotation stays with the earlier session.
        return sessionId(start)
    }

    private fun closeReplayInterval(id: String, timestamp: Long) {
        createdSessions.lastOrNull { it.data.id == id }?.replayEnd = replayDeadline(timestamp)
    }

    private fun replayDeadline(fallback: Long): Long = minOf(
        fallback,
        agentStorage.readSessionValidUntil() ?: fallback,
        agentStorage.readSessionValidUntilInBackground() ?: fallback
    )

    private fun findSessionStart(id: String): Long? = createdSessions.lastOrNull { it.data.id == id }?.data?.validFrom
        ?: persistedSessionIds.lastOrNull { it.id == id }?.validFrom

    private fun persistSessionIds() {
        storageExecutor.safeSubmit {
            val persisted = persistedSessionIds
            val created = synchronized(this@SplunkSessionManager) { createdSessions.map { it.data } }
            agentStorage.writeSessionIds(persisted + created)
        }
    }

    /** Reads the current ID, rotating an expired session only while an Activity is started. */
    @Synchronized
    private fun readCurrentSessionId(): String? {
        val savedId = agentStorage.readSessionId() ?: return null
        val now = clock()
        val backgroundDeadline = agentStorage.readSessionValidUntilInBackground()
        val lengthDeadline = agentStorage.readSessionValidUntil()

        if (backgroundDeadline != null && backgroundDeadline <= now) {
            endCurrentSession(now)
            return null
        }
        if (lengthDeadline == null) {
            endCurrentSession(now)
            return null
        }
        if (lengthDeadline <= now) {
            if (isForeground && appStateObserver.hasStartedActivity) {
                // The watcher may run late; rotate once before returning an ID for new telemetry.
                rotateSessionIfNeeded(savedId)
                return agentStorage.readSessionId()
            }
            endCurrentSession(now)
            return null
        }
        return savedId
    }

    /** Reuses a valid ID or creates one, including during background execution. */
    @Synchronized
    private fun getOrCreateSessionId(): String {
        val savedSessionId = agentStorage.readSessionId()
        val backgroundGraceDeadline = agentStorage.readSessionValidUntilInBackground()
        val sessionLifetimeDeadline = agentStorage.readSessionValidUntil()
        val now = clock()

        val withinBackgroundGrace = backgroundGraceDeadline == null || backgroundGraceDeadline > now

        val isCurrentSessionIdValid = savedSessionId != null &&
            withinBackgroundGrace &&
            sessionLifetimeDeadline != null &&
            sessionLifetimeDeadline > now

        if (isCurrentSessionIdValid) {
            return requireNotNull(savedSessionId)
        }

        clearBackgroundGraceDeadline()
        clearSessionLifetimeDeadline()
        deleteSessionLastActivity()

        val newSessionId = SessionId.generate()
        val appState = captureAppStateAtSessionCreation()
        previousSessionId = savedSessionId
        agentStorage.writeSessionId(newSessionId)
        agentStorage.writeSessionValidUntil(now + maxSessionLength)
        hasStartedOrRestoredSession = true
        onSessionCreated(newSessionId, previousSessionId, now, appState)
        createdSessions.add(CreatedSession(SessionIdStorageData(newSessionId, now)))
        persistSessionIds()
        val session = SdkAssignedSession(newSessionId, savedSessionId)
        sessionListeners.forEachFast { it.onSessionStarted(session, now) }
        return newSessionId
    }

    override fun trackSessionActivity() {
        if (allowBackgroundSessionCreation || sessionId != null) {
            agentStorage.writeSessionLastActivity(clock())
        }
    }

    @Synchronized
    override fun trackSessionActivity(sessionId: String) {
        if (agentStorage.readSessionId() == sessionId) {
            agentStorage.writeSessionLastActivity(clock())
        }
    }

    @Synchronized
    override fun captureSessionAndTrackActivity(): SdkAssignedSession? =
        currentStartupSession()?.also { agentStorage.writeSessionLastActivity(clock()) }

    fun deleteSessionLastActivity() {
        agentStorage.deleteSessionLastActivity()
    }

    private fun clearLastSession() {
        clearSessionLifetimeDeadline()
        clearBackgroundGraceDeadline()
        deleteSessionLastActivity()
        agentStorage.deleteSessionId()
    }

    /** Clears the current session and notifies listeners once. */
    @Synchronized
    private fun endCurrentSession(timestamp: Long) {
        val endedId = agentStorage.readSessionId() ?: return
        closeReplayInterval(endedId, timestamp)
        cancelSessionLengthWatcher()
        clearLastSession()
        previousSessionId = null
        sessionListeners.forEachFast { it.onSessionEnded(endedId, timestamp) }
    }

    /** Reuses a valid session or creates one when an Activity starts. */
    @Synchronized
    private fun enterForeground(): String? {
        if (!appStateObserver.hasStartedActivity) return null

        // Check the deadline before clearing it so an expired session is not reused.
        val currentId = readCurrentSessionId()
        isForeground = true
        cancelBackgroundGraceWatcher()
        if (currentId != null) {
            hasStartedOrRestoredSession = true
            clearBackgroundGraceDeadline()
            return currentId
        }

        cancelSessionLengthWatcher()
        // A session after a gap is separate, only a foreground rotation links to the previous ID.
        return createForegroundSession(previousId = null)
    }

    /** Creates a session and schedules rotation at its length limit. */
    @Synchronized
    private fun createForegroundSession(previousId: String?): String {
        val timestamp = clock()
        if (previousId != null) closeReplayInterval(previousId, timestamp)
        clearLastSession()
        val newId = SessionId.generate()
        val appState = captureAppStateAtSessionCreation()
        previousSessionId = previousId
        agentStorage.writeSessionId(newId)
        agentStorage.writeSessionValidUntil(timestamp + maxSessionLength)
        hasStartedOrRestoredSession = true
        onSessionCreated(newId, previousId, timestamp, appState)
        createdSessions.add(CreatedSession(SessionIdStorageData(newId, timestamp)))
        persistSessionIds()
        scheduleSessionLengthWatcher(newId, maxSessionLength)
        val session = SdkAssignedSession(newId, previousId)
        sessionListeners.forEachFast { it.onSessionStarted(session, timestamp) }
        return newId
    }

    private fun captureAppStateAtSessionCreation(): SessionStartAppState {
        if (appStateObserver.hasStartedActivity) {
            hasObservedForegroundActivity = true
            return SessionStartAppState.FOREGROUND
        }
        return if (hasObservedForegroundActivity) SessionStartAppState.BACKGROUND else SessionStartAppState.UNKNOWN
    }

    private fun scheduleSessionLengthWatcher(sessionId: String, delay: Long) {
        cancelSessionLengthWatcher()
        sessionLengthWatcher = executor.safeSchedule(delay) {
            rotateSessionIfNeeded(sessionId)
        }
    }

    /** Ignores stale tasks, then rotates or ends an expired session based on Activity state. */
    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    @Synchronized
    internal fun rotateSessionIfNeeded(expectedId: String) {
        if (agentStorage.readSessionId() != expectedId) return
        val now = clock()
        val deadline = agentStorage.readSessionValidUntil() ?: return
        if (deadline > now) {
            scheduleSessionLengthWatcher(expectedId, deadline - now)
            return
        }

        if (isForeground && appStateObserver.hasStartedActivity) {
            createForegroundSession(previousId = expectedId)
        } else {
            endCurrentSession(now)
        }
    }

    private fun cancelSessionLengthWatcher() {
        sessionLengthWatcher?.cancel(false)
        sessionLengthWatcher = null
    }

    /** Saves the background grace deadline and schedules its timeout. */
    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    @Synchronized
    internal fun scheduleBackgroundGraceExpiry() {
        if (!allowBackgroundSessionCreation && readCurrentSessionId() == null) return
        saveBackgroundGraceDeadline()

        backgroundGraceWatcher = executor.safeSchedule(sessionBackgroundTimeout) {
            handleBackgroundGraceExpiry()
        }
    }

    /** Enforces the grace deadline; only allowBackgroundSessionCreation=true creates a replacement. */
    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    @Synchronized
    internal fun handleBackgroundGraceExpiry() {
        backgroundGraceWatcher = null
        if (allowBackgroundSessionCreation) {
            clearBackgroundGraceDeadline()
            clearSessionLifetimeDeadline()
            getOrCreateSessionId()
            return
        }
        if (isForeground) return

        val deadline = agentStorage.readSessionValidUntilInBackground() ?: return
        val remaining = deadline - clock()
        if (remaining > 0) {
            backgroundGraceWatcher = executor.safeSchedule(remaining) { handleBackgroundGraceExpiry() }
        } else {
            readCurrentSessionId()
        }
    }

    private fun cancelBackgroundGraceWatcher() {
        backgroundGraceWatcher?.cancel(false)
        backgroundGraceWatcher = null
    }

    private fun saveBackgroundGraceDeadline() {
        agentStorage.writeSessionValidUntilInBackground(clock() + sessionBackgroundTimeout)
    }

    private fun clearBackgroundGraceDeadline() {
        agentStorage.deleteSessionValidUntilInBackground()
    }

    private fun clearSessionLifetimeDeadline() {
        agentStorage.deleteSessionValidUntil()
    }

    interface SessionListener {
        fun onSessionStarted(sessionId: String, timestamp: Long)

        fun onSessionStarted(session: SdkAssignedSession, timestamp: Long) = onSessionStarted(session.id, timestamp)

        fun onSessionEnded(sessionId: String, timestamp: Long) {}
    }

    private inner class AppStateObserverListener : AppStateObserver.Listener {

        override fun onAppStarted() {
            if (allowBackgroundSessionCreation) clearBackgroundGraceDeadline()
        }

        override fun onAppBackgrounded() {
            backgroundApp()
        }

        override fun onAppForegrounded() {
            hasObservedForegroundActivity = true
            if (allowBackgroundSessionCreation) {
                cancelBackgroundGraceWatcher()
            } else {
                enterForeground()
            }
        }

        override fun onAppClosed() {
            if (allowBackgroundSessionCreation) {
                cancelBackgroundGraceWatcher()
                saveBackgroundGraceDeadline()
            }
        }
    }

    @Synchronized
    private fun backgroundApp() {
        isForeground = false
        scheduleBackgroundGraceExpiry()
    }

    private companion object {
        const val DEFAULT_SESSION_BACKGROUND_TIMEOUT = 15L * 60L * 1000L // 15m
        const val DEFAULT_SESSION_LENGTH = 4L * 60L * 60L * 1000L // 4h
        const val STORAGE_THREAD_KEEP_ALIVE_SECONDS = 5L

        /** Runs tasks in submission order on a single thread that ends when idle. */
        fun newStorageExecutor(): ExecutorService = ThreadPoolExecutor(
            0,
            1,
            STORAGE_THREAD_KEEP_ALIVE_SECONDS,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(),
            NamedThreadFactory("SplunkSessionStorage")
        )
    }
}

enum class SessionAvailability {
    UNAVAILABLE,
    WAITING_FOR_FIRST_SESSION,
    ACTIVE,
    WAITING_FOR_NEXT_SESSION
}
