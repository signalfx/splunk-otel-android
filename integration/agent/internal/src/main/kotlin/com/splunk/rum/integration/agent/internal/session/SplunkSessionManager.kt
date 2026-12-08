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
import com.splunk.rum.integration.agent.internal.id.SessionId
import com.splunk.rum.integration.agent.internal.session.SplunkSessionManager.SessionListener
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture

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
    fun reset()
    fun sessionId(timestamp: Long): String?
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
    private val onSessionCreated: (String, String?, Long) -> Unit = { _, _, _ -> }
) : ISplunkSessionManager {
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private val appStateObserver = AppStateObserver

    private var backgroundGraceWatcher: ScheduledFuture<*>? = null
    private var sessionLengthWatcher: ScheduledFuture<*>? = null
    private var isForeground = false

    private val sessionIds: MutableList<SessionIdStorageData> by lazy {
        agentStorage.readSessionIds().toMutableList()
    }

    override val sessionSnapshot: SessionSnapshot?
        @Synchronized get() {
            val id = sessionId ?: return null
            val start = sessionIds.lastOrNull { it.id == id }?.validFrom ?: System.currentTimeMillis()
            val lastActivity = agentStorage.readSessionLastActivity() ?: start
            return SessionSnapshot(id, start, lastActivity)
        }

    override val sessionId: String?
        @Synchronized get() = if (allowBackgroundSessionCreation) {
            createNewSessionIfNeeded()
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

    @Synchronized
    override fun currentStartupSession(): SdkAssignedSession? = super.currentStartupSession()

    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    internal var sessionBackgroundTimeout: Long = DEFAULT_SESSION_BACKGROUND_TIMEOUT

    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    internal var maxSessionLength: Long = DEFAULT_SESSION_LENGTH

    override fun install(application: Application) {
        sessionIdAtInstall = if (allowBackgroundSessionCreation) createNewSessionIfNeeded() else null
        appStateObserver.listeners.add(AppStateObserverListener())
        appStateObserver.attach(application)

        // An Activity may have started before this manager installed its listener.
        if (!allowBackgroundSessionCreation && appStateObserver.hasStartedActivity) {
            sessionIdAtInstall = enterForeground()
        }
    }

    @Synchronized
    override fun reset() {
        cancelBackgroundGraceWatcher()
        cancelSessionLengthWatcher()
        isForeground = false
        previousSessionId = null
        clearLastSession()
    }

    override fun sessionId(timestamp: Long): String? = sessionIds
        .filter { it.validFrom <= timestamp }
        .maxByOrNull { it.validFrom }
        ?.id

    /** Reads the current ID, rotating an expired session only while an Activity is started. */
    @Synchronized
    private fun readCurrentSessionId(): String? {
        val savedId = agentStorage.readSessionId() ?: return null
        val now = System.currentTimeMillis()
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
    private fun createNewSessionIfNeeded(): String {
        val savedSessionId = agentStorage.readSessionId()
        val backgroundGraceDeadline = agentStorage.readSessionValidUntilInBackground()
        val sessionLifetimeDeadline = agentStorage.readSessionValidUntil()
        val now = System.currentTimeMillis()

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
        previousSessionId = savedSessionId
        agentStorage.writeSessionId(newSessionId)
        agentStorage.writeSessionValidUntil(now + maxSessionLength)
        onSessionCreated(newSessionId, previousSessionId, now)
        sessionIds.add(SessionIdStorageData(newSessionId, now))
        agentStorage.writeSessionIds(sessionIds)
        val session = SdkAssignedSession(newSessionId, savedSessionId)
        sessionListeners.forEachFast { it.onSessionStarted(session, now) }
        return newSessionId
    }

    override fun trackSessionActivity() {
        if (allowBackgroundSessionCreation || sessionId != null) {
            agentStorage.writeSessionLastActivity(System.currentTimeMillis())
        }
    }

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
        clearLastSession()
        val timestamp = System.currentTimeMillis()
        val newId = SessionId.generate()
        previousSessionId = previousId
        agentStorage.writeSessionId(newId)
        agentStorage.writeSessionValidUntil(timestamp + maxSessionLength)
        onSessionCreated(newId, previousId, timestamp)
        sessionIds.add(SessionIdStorageData(newId, timestamp))
        agentStorage.writeSessionIds(sessionIds)
        scheduleSessionLengthWatcher(newId, maxSessionLength)
        val session = SdkAssignedSession(newId, previousId)
        sessionListeners.forEachFast { it.onSessionStarted(session, timestamp) }
        return newId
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
        val now = System.currentTimeMillis()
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
            createNewSessionIfNeeded()
            return
        }
        if (isForeground) return

        val deadline = agentStorage.readSessionValidUntilInBackground() ?: return
        val remaining = deadline - System.currentTimeMillis()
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
        agentStorage.writeSessionValidUntilInBackground(System.currentTimeMillis() + sessionBackgroundTimeout)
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
    }
}
