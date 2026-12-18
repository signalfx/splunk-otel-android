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

package com.splunk.rum.agent.common.storage

import java.io.File

interface IAgentStorage {
    val freeSpace: Long
    val rootDirPath: String
    val isStorageFull: Boolean

    fun writeEndpointConfig(config: StoredEndpointConfig)
    fun readEndpointConfig(): StoredEndpointConfig?
    fun deleteEndpointConfig()

    fun writeDeviceId(value: String)
    fun readDeviceId(): String?

    fun writeAppInstallationId(value: String)
    fun readAppInstallationId(): String?

    /** Returns the stored app installation ID, creating and storing one first if there is none. */
    fun readOrCreateAppInstallationId(): String

    fun writeAppVersion(value: String)
    fun readAppVersion(): String?

    fun writeAppPreviousVersion(value: String)
    fun readAppPreviousVersion(): String?

    /**
     * Records [currentVersion] as the app version and returns the app version recorded before it, or null when there
     * is none. The previous version changes only when [currentVersion] differs from the previously recorded version, so repeated
     * calls with the same version return the same value. A blank [currentVersion] is not recorded and returns null.
     */
    fun readOrUpdateAppPreviousVersion(currentVersion: String): String?

    fun writeSessionId(value: String)
    fun readSessionId(): String?
    fun deleteSessionId()

    fun writeSessionValidUntil(value: Long)
    fun readSessionValidUntil(): Long?
    fun deleteSessionValidUntil()

    fun writeSessionValidUntilInBackground(value: Long)
    fun readSessionValidUntilInBackground(): Long?
    fun deleteSessionValidUntilInBackground()

    fun writeSessionLastActivity(value: Long)
    fun readSessionLastActivity(): Long?
    fun deleteSessionLastActivity()

    fun writeSessionStart(value: Long)
    fun readSessionStart(): Long?
    fun deleteSessionStart()

    fun writeAnonymousUserId(value: String)
    fun readAnonymousUserId(): String?
    fun deleteAnonymousUserId()

    fun writeOtelLogData(id: String, data: ByteArray): Boolean
    fun getOtelLogDataFile(id: String): File?
    fun deleteOtelLogData(id: String)

    fun writeOtelSpanData(id: String, data: ByteArray): Boolean
    fun getOtelSpanDataFile(id: String): File?
    fun deleteOtelSpanData(id: String)
    fun addBufferedSpanId(id: String)

    fun setBufferedSpanIds(ids: List<String>)
    fun getBufferedSpanIds(): List<String>
    fun clearBufferedSpanIds()

    fun writeOtelSessionReplayData(id: String, data: ByteArray): Boolean
    fun getOtelSessionReplayDataFile(id: String): File?
    fun deleteOtelSessionReplayData(id: String)

    fun addBufferedSessionReplayId(id: String)

    fun setBufferedSessionReplayIds(ids: List<String>)
    fun getBufferedSessionReplayIds(): List<String>
    fun clearBufferedSessionReplayIds()

    /**
     * The session history that SDK 2.4.0 and older wrote. It is no longer written, and it is deleted, see
     * [deleteLegacySessionIds], once Session Replay data recorded by those versions stores its session itself.
     *
     * TODO: Migration (DEMRUM-7196). Remove, together with [SessionId] and the functions below, once upgrades from
     * SDK 2.4.0 and older are no longer supported.
     */
    fun readLegacySessionIds(): List<SessionId>
    fun hasLegacySessionIds(): Boolean
    fun deleteLegacySessionIds()

    fun getSpans(olderThan: Long): List<File>

    fun getLogs(olderThan: Long): List<File>

    fun getSessionReplayData(olderThan: Long): List<File>

    fun commit()

    companion object {
        const val PENDING_APP_INSTALLATION_ID = "<pending initialization>"
        const val PENDING_APP_PREVIOUS_VERSION = "<pending initialization>"
    }
}
