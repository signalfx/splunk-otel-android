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
import com.splunk.rum.agent.common.storage.IAgentStorage
import com.splunk.rum.agent.common.storage.SessionId as SessionIdStorageData
import com.splunk.rum.common.utils.AppStateObserver
import com.splunk.rum.common.utils.extensions.forEachFast
import com.splunk.rum.common.utils.extensions.safeSchedule
import com.splunk.rum.integration.agent.internal.id.SessionId
import com.splunk.rum.integration.agent.internal.session.SplunkSessionManager.SessionListener
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture

interface ISplunkSessionManager {
    val sessionId: String

    /** The session selected at install, including a restored session. Reading it cannot rotate it. */
    val sessionIdAtInstall: String? get() = null

    val sessionStart: Long
    val sessionLastActivity: Long
    val sessionSnapshot: SessionSnapshot
    val previousSessionId: String?
    val sessionListeners: MutableSet<SessionListener>

    fun install(application: Application)
    fun trackSessionActivity()
    fun reset()

    /**
     * Returns the session that was active at [timestamp] according to the session history that SDK 2.4.0 and older
     * wrote, or null if the history has no such session. Only for Session Replay data that those versions recorded,
     * because it does not carry its session ID.
     *
     * TODO: Migration (DEMRUM-7196). Remove once Session Replay data recorded by SDK 2.4.0 and older can no longer arrive.
     */
    fun legacySessionId(timestamp: Long): String?

    /**
     * Lets [migrate] store the sessions of the data recorded by SDK 2.4.0 and older with the data, giving it
     * [legacySessionId], and deletes the session history those versions wrote once [migrate] finishes. It waits until
     * the stored preferences are loaded, so it must not run on the main thread.
     *
     * TODO: Migration (DEMRUM-7196). Remove together with [legacySessionId].
     */
    fun migrateLegacySessionIds(migrate: (legacySessionId: (timestamp: Long) -> String?) -> Boolean) = Unit
}

object NoOpSplunkSessionManager : ISplunkSessionManager {
    override val sessionId: String = ""
    override val sessionSnapshot: SessionSnapshot = SessionSnapshot.NO_OP
    override val previousSessionId: String? = null
    override val sessionStart: Long = 0L
    override val sessionLastActivity: Long = 0L
    override val sessionListeners: MutableSet<SessionListener> = mutableSetOf()
    override fun install(application: Application) = Unit
    override fun trackSessionActivity() = Unit
    override fun reset() = Unit

    override fun legacySessionId(timestamp: Long): String? = null
}

class SplunkSessionManager internal constructor(
    private val agentStorage: IAgentStorage,
    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor(),
    private val onSessionCreated: (String, String?, Long) -> Unit = { _, _, _ -> }
) : ISplunkSessionManager {
    private val appStateObserver = AppStateObserver

    private var sessionValidityWatcher: ScheduledFuture<*>? = null

    /**
     * The session history that SDK 2.4.0 and older wrote. It is read only when needed, because reading it waits until
     * the stored preferences are loaded.
     *
     * TODO: Migration (DEMRUM-7196). Remove together with [legacySessionId].
     */
    private val legacySessionIds: List<SessionIdStorageData> by lazy { agentStorage.readLegacySessionIds() }

    override val sessionSnapshot: SessionSnapshot
        @Synchronized get() {
            val id = createNewSessionIfNeeded()
            val start = agentStorage.readSessionStart() ?: System.currentTimeMillis()
            val lastActivity = agentStorage.readSessionLastActivity() ?: start
            return SessionSnapshot(id, start, lastActivity)
        }

    /**
     * The value is valid after the [install] function is called.
     */
    @set:Synchronized
    override var sessionId: String
        get() = createNewSessionIfNeeded()
        private set(value) {
            previousSessionId = agentStorage.readSessionId()
            agentStorage.writeSessionId(value)
            agentStorage.writeSessionValidUntil(System.currentTimeMillis() + maxSessionLength)
        }

    override var previousSessionId: String? = null
        private set

    override val sessionStart: Long
        get() = sessionSnapshot.sessionStart

    override val sessionLastActivity: Long
        get() = sessionSnapshot.sessionLastActivity

    override val sessionListeners: MutableSet<SessionListener> = HashSet()

    override var sessionIdAtInstall: String? = null
        private set

    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    internal var sessionBackgroundTimeout: Long = DEFAULT_SESSION_BACKGROUND_TIMEOUT

    private var maxSessionLength: Long = DEFAULT_SESSION_LENGTH

    override fun install(application: Application) {
        sessionIdAtInstall = createNewSessionIfNeeded()

        appStateObserver.listeners.add(AppStateObserverListener())
        appStateObserver.attach(application)
    }

    override fun reset() {
        clearLastSession()
    }

    override fun legacySessionId(timestamp: Long): String? =
        legacySessionIds.filter { it.validFrom <= timestamp }.maxByOrNull { it.validFrom }?.id

    override fun migrateLegacySessionIds(migrate: (legacySessionId: (timestamp: Long) -> String?) -> Boolean) {
        if (!agentStorage.hasLegacySessionIds()) return

        if (runCatching { migrate(::legacySessionId) }.getOrDefault(false)) {
            agentStorage.deleteLegacySessionIds()
        }
    }

    @Synchronized
    private fun createNewSessionIfNeeded(): String {
        val savedSessionId = agentStorage.readSessionId()
        val sessionValidInBackgroundUntil = agentStorage.readSessionValidUntilInBackground()
        val sessionValidUntil = agentStorage.readSessionValidUntil()
        val now = System.currentTimeMillis()

        val backgroundValidity = if (sessionValidInBackgroundUntil !=
            null
        ) {
            sessionValidInBackgroundUntil > now
        } else {
            true
        }

        val isCurrentSessionIdValid = savedSessionId != null &&
            backgroundValidity &&
            sessionValidUntil != null &&
            sessionValidUntil > now

        if (isCurrentSessionIdValid) {
            return requireNotNull(savedSessionId)
        }

        deleteSessionInBackgroundValidationTime()
        deleteSessionValidationTime()
        deleteSessionLastActivity()

        val newSessionId = SessionId.generate()
        sessionId = newSessionId
        agentStorage.writeSessionStart(now)
        onSessionCreated(newSessionId, previousSessionId, now)
        sessionListeners.forEachFast { it.onSessionChanged(newSessionId, now) }
        return newSessionId
    }

    override fun trackSessionActivity() {
        agentStorage.writeSessionLastActivity(System.currentTimeMillis())
    }

    fun deleteSessionLastActivity() {
        agentStorage.deleteSessionLastActivity()
    }

    private fun clearLastSession() {
        deleteSessionValidationTime()
        deleteSessionInBackgroundValidationTime()
        deleteSessionLastActivity()
        agentStorage.deleteSessionStart()
        agentStorage.deleteSessionId()
    }

    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    internal fun watchSessionInBackgroundValidity() {
        saveSessionInBackgroundValidationTime()

        sessionValidityWatcher = executor.safeSchedule(sessionBackgroundTimeout) {
            sessionValidityWatcher = null

            deleteSessionInBackgroundValidationTime()
            deleteSessionValidationTime()

            createNewSessionIfNeeded()
        }
    }

    private fun cancelSessionWatcher() {
        sessionValidityWatcher?.cancel(false)
        sessionValidityWatcher = null
    }

    private fun saveSessionInBackgroundValidationTime() {
        agentStorage.writeSessionValidUntilInBackground(System.currentTimeMillis() + sessionBackgroundTimeout)
    }

    private fun deleteSessionInBackgroundValidationTime() {
        agentStorage.deleteSessionValidUntilInBackground()
    }

    private fun deleteSessionValidationTime() {
        agentStorage.deleteSessionValidUntil()
    }

    interface SessionListener {
        fun onSessionChanged(sessionId: String, timestamp: Long)
    }

    private inner class AppStateObserverListener : AppStateObserver.Listener {

        override fun onAppStarted() {
            deleteSessionInBackgroundValidationTime()
        }

        override fun onAppBackgrounded() {
            watchSessionInBackgroundValidity()
        }

        override fun onAppForegrounded() {
            cancelSessionWatcher()
        }

        override fun onAppClosed() {
            cancelSessionWatcher()
            saveSessionInBackgroundValidationTime()
        }
    }

    private companion object {
        const val DEFAULT_SESSION_BACKGROUND_TIMEOUT = 15L * 60L * 1000L // 15m
        const val DEFAULT_SESSION_LENGTH = 4L * 60L * 60L * 1000L // 4h
    }
}
