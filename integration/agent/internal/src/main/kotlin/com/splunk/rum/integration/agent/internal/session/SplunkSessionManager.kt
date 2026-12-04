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
    fun sessionId(timestamp: Long): String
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

    override fun sessionId(timestamp: Long): String = ""
}

class SplunkSessionManager internal constructor(
    private val agentStorage: IAgentStorage,
    private val storageExecutor: ExecutorService = newStorageExecutor(),
    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor(),
    private val onSessionCreated: (String, String?, Long) -> Unit = { _, _, _ -> }
) : ISplunkSessionManager {
    private val appStateObserver = AppStateObserver

    private var sessionValidityWatcher: ScheduledFuture<*>? = null

    /** Sessions created by this instance, in creation order. Guarded by this instance's monitor. */
    private val createdSessionIds = mutableListOf<SessionIdStorageData>()

    /**
     * Session history written before this instance was created. It must be read before this instance
     * writes the history for the first time, otherwise it would already contain [createdSessionIds].
     */
    private val persistedSessionIds: List<SessionIdStorageData> by lazy { agentStorage.readSessionIds() }

    override val sessionSnapshot: SessionSnapshot
        @Synchronized get() {
            val id = createNewSessionIfNeeded()
            val start = findSessionStart(id) ?: System.currentTimeMillis()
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

    override fun sessionId(timestamp: Long): String {
        val created = synchronized(this) { createdSessionIds.toList() }

        return (created.latestValidAt(timestamp) ?: persistedSessionIds.latestValidAt(timestamp))
            ?.id
            ?: throw IllegalArgumentException("No valid session for timestamp: $timestamp")
    }

    private fun List<SessionIdStorageData>.latestValidAt(timestamp: Long): SessionIdStorageData? =
        filter { it.validFrom <= timestamp }.maxByOrNull { it.validFrom }

    private fun findSessionStart(id: String): Long? = createdSessionIds.lastOrNull { it.id == id }?.validFrom
        ?: persistedSessionIds.lastOrNull { it.id == id }?.validFrom

    private fun persistSessionIds() {
        storageExecutor.safeSubmit {
            val persisted = persistedSessionIds
            val created = synchronized(this@SplunkSessionManager) { createdSessionIds.toList() }
            agentStorage.writeSessionIds(persisted + created)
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
        onSessionCreated(newSessionId, previousSessionId, now)
        createdSessionIds.add(SessionIdStorageData(newSessionId, now))
        persistSessionIds()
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
