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

import android.content.Context
import android.os.Looper
import android.os.StatFs
import android.util.Log
import com.splunk.rum.agent.common.storage.extensions.MB
import com.splunk.rum.agent.common.storage.extensions.availableBlocksCompat
import com.splunk.rum.agent.common.storage.extensions.blockSizeCompat
import com.splunk.rum.agent.common.storage.policy.StoragePolicy
import com.splunk.rum.common.logger.Logger
import com.splunk.rum.common.storage.Storage
import com.splunk.rum.common.storage.cache.FilePermanentCache
import com.splunk.rum.common.storage.filemanager.FileManagerFactory
import com.splunk.rum.common.storage.preferences.Preferences
import com.splunk.rum.common.utils.extensions.toJSONArray
import com.splunk.rum.common.utils.runOnBackgroundThread
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONException

/**
 * Ideas:
 * - Remove the unnecessary folders with single files in them.
 * - Video image storage needs rework!
 * - If we rework the network layer we can make paths private, because they are now used only for the FILE multipart parts.
 *
 * SDK storage structure:
 *  agent/
 *    └─<STORAGE_VERSION>/
 *           ├─logs/
 *           ├─spans/
 *           └─session_replay/
 */
class AgentStorage private constructor(context: Context, private val preferences: Preferences) : IAgentStorage {

    private val internalStorage =
        Storage(FilePermanentCache(FileManagerFactory.createPlainFileManager()))

    private val rootDir = AgentStorageFiles.rootDir(context)
    private val agentVersionDir = AgentStorageFiles.versionDir(rootDir)
    private val logDir = File(agentVersionDir, "logs")
    private val spanDir = File(agentVersionDir, "spans")
    private val sessionReplayDir = File(agentVersionDir, "session_replay")

    init {
        agentVersionDir.mkdirs()
        logDir.mkdirs()
        spanDir.mkdirs()
        sessionReplayDir.mkdirs()
    }

    override val freeSpace: Long
        get() {
            if (!rootDir.exists()) {
                rootDir.mkdirs()
            }

            val freeSpace = StatFs(rootDir.path).run { availableBlocksCompat * blockSizeCompat }
            Logger.v(TAG) { "freeSpace: $freeSpace" }
            return freeSpace
        }

    override val rootDirPath: String
        get() {
            val path = rootDir.path
            Logger.v(TAG) { "consistentDirPath: $path" }
            return path
        }

    override val isStorageFull: Boolean
        get() {
            val isFull = !StoragePolicy(rootDir, 1000.MB, 0.2f, 50.MB).check(freeSpace)
            Logger.v(TAG) { "isStorageFull: $isFull" }
            return isFull
        }

    override fun writeEndpointConfig(config: StoredEndpointConfig) {
        preferences.putString(ENDPOINT_CONFIG, config.toJson())
        clearLegacyEndpointKeys()
    }

    override fun readEndpointConfig(): StoredEndpointConfig? {
        val json = preferences.getString(ENDPOINT_CONFIG)
        if (json != null) {
            val config = StoredEndpointConfig.fromJson(json)
            if (config == null) {
                Logger.w(TAG, "readEndpointConfig() stored JSON is corrupted, discarding")
                preferences.remove(ENDPOINT_CONFIG)
            }
            return config
        }
        return migrateFromLegacyKeys()
    }

    override fun deleteEndpointConfig() {
        preferences.remove(ENDPOINT_CONFIG)
        clearLegacyEndpointKeys()
    }

    /**
     * One-time migration from separate legacy keys to atomic ENDPOINT_CONFIG.
     * Synchronized so that concurrent callers cannot interleave reads and clears,
     * which would overwrite ENDPOINT_CONFIG with partially null values.
     */
    private fun migrateFromLegacyKeys(): StoredEndpointConfig? = synchronized(migrationLock) {
        preferences.getString(ENDPOINT_CONFIG)?.let { return@synchronized StoredEndpointConfig.fromJson(it) }

        val tracesUrl = preferences.getString(TRACES_BASE_URL) ?: return@synchronized null
        val config = StoredEndpointConfig(
            tracesBaseUrl = tracesUrl,
            sessionReplayBaseUrl = preferences.getString(LOGS_BASE_URL),
            rumAccessToken = preferences.getString(RUM_ACCESS_TOKEN)
        )
        Logger.d(TAG, "Migrating legacy endpoint keys to atomic config")
        preferences.putString(ENDPOINT_CONFIG, config.toJson())
        clearLegacyEndpointKeys()
        config
    }

    private fun clearLegacyEndpointKeys() {
        preferences.remove(TRACES_BASE_URL)
        preferences.remove(LOGS_BASE_URL)
        preferences.remove(RUM_ACCESS_TOKEN)
    }

    internal fun writeLegacyEndpointKeys(
        tracesBaseUrl: String? = null,
        logsBaseUrl: String? = null,
        rumAccessToken: String? = null
    ) {
        tracesBaseUrl?.let { preferences.putString(TRACES_BASE_URL, it) }
        logsBaseUrl?.let { preferences.putString(LOGS_BASE_URL, it) }
        rumAccessToken?.let { preferences.putString(RUM_ACCESS_TOKEN, it) }
    }

    override fun writeDeviceId(value: String) {
        preferences.putString(DEVICE_ID, value)
    }

    override fun readDeviceId(): String? = preferences.getString(DEVICE_ID)

    override fun writeAppInstallationId(value: String) {
        preferences.putString(APP_INSTALLATION_ID, value)
    }

    override fun readAppInstallationId(): String? = preferences.getString(APP_INSTALLATION_ID)

    override fun readOrCreateAppInstallationId(): String = synchronized(appInstallationIdLock) {
        readAppInstallationId() ?: UUID.randomUUID().toString().replace("-", "").also { writeAppInstallationId(it) }
    }

    override fun writeAppVersion(value: String) {
        preferences.putString(APP_VERSION, value)
    }

    override fun readAppVersion(): String? = preferences.getString(APP_VERSION)

    override fun writeAppPreviousVersion(value: String) {
        preferences.putString(APP_PREVIOUS_VERSION, value)
    }

    override fun readAppPreviousVersion(): String? = preferences.getString(APP_PREVIOUS_VERSION)

    override fun readOrUpdateAppPreviousVersion(currentVersion: String): String? = synchronized(appVersionLock) {
        if (currentVersion.isBlank()) return@synchronized null

        when (val recordedVersion = readAppVersion()) {
            currentVersion -> readAppPreviousVersion()
            null -> {
                writeAppVersion(currentVersion)
                null
            }
            else -> {
                writeAppPreviousVersion(recordedVersion)
                writeAppVersion(currentVersion)
                recordedVersion
            }
        }
    }

    override fun writeSessionId(value: String) {
        preferences.putString(SESSION_ID, value)
    }

    override fun readSessionId(): String? = preferences.getString(SESSION_ID)

    override fun deleteSessionId() {
        preferences.remove(SESSION_ID)
    }

    override fun writeSessionValidUntil(value: Long) {
        preferences.putLong(SESSION_VALID_UNTIL, value)
    }

    override fun readSessionValidUntil(): Long? = preferences.getLong(SESSION_VALID_UNTIL)

    override fun deleteSessionValidUntil() {
        preferences.remove(SESSION_VALID_UNTIL)
    }

    override fun writeSessionValidUntilInBackground(value: Long) {
        preferences.putLong(SESSION_VALID_UNTIL_IN_BACKGROUND, value)
    }

    override fun readSessionValidUntilInBackground(): Long? = preferences.getLong(SESSION_VALID_UNTIL_IN_BACKGROUND)

    override fun deleteSessionValidUntilInBackground() {
        preferences.remove(SESSION_VALID_UNTIL_IN_BACKGROUND)
    }

    override fun writeSessionLastActivity(value: Long) {
        preferences.putLong(SESSION_LAST_ACTIVITY, value)
    }

    override fun readSessionLastActivity(): Long? = preferences.getLong(SESSION_LAST_ACTIVITY)

    override fun deleteSessionLastActivity() {
        preferences.remove(SESSION_LAST_ACTIVITY)
    }

    override fun writeOtelLogData(id: String, data: ByteArray): Boolean {
        val file: File = otelLogDataFile(id)
        val success = internalStorage.writeBytes(file, data)
        Logger.d(TAG) { "createOtelLogDataFile(): id = $id, success = $success" }

        return success
    }

    override fun getOtelLogDataFile(id: String): File? {
        val file: File = otelLogDataFile(id)
        return if (file.exists()) {
            file
        } else {
            null
        }
    }

    override fun deleteOtelLogData(id: String) {
        val file: File = otelLogDataFile(id)
        file.delete()
    }

    override fun writeOtelSpanData(id: String, data: ByteArray): Boolean {
        val file: File = otelSpanDataFile(id)
        val success = internalStorage.writeBytes(file, data)
        Logger.d(TAG) { "writeOtelSpanData(): id = $id, success = $success" }

        return success
    }

    override fun getOtelSpanDataFile(id: String): File? {
        val file: File = otelSpanDataFile(id)
        return if (file.exists()) {
            file
        } else {
            null
        }
    }

    override fun deleteOtelSpanData(id: String) {
        val file: File = otelSpanDataFile(id)
        file.delete()
    }

    override fun writeOtelSessionReplayData(id: String, data: ByteArray): Boolean {
        val file: File = sessionReplayDataFile(id)
        val success = internalStorage.writeBytes(file, data)
        Logger.d(TAG) { "writeOtelSessionReplayData(): id = $id, success = $success" }

        return success
    }

    override fun getOtelSessionReplayDataFile(id: String): File? {
        val file: File = sessionReplayDataFile(id)
        return if (file.exists()) {
            file
        } else {
            null
        }
    }

    override fun deleteOtelSessionReplayData(id: String) {
        val file: File = sessionReplayDataFile(id)
        file.delete()
    }

    override fun writeSessionStart(value: Long) {
        preferences.putLong(SESSION_START, value)
    }

    override fun readSessionStart(): Long? = preferences.getLong(SESSION_START)

    override fun deleteSessionStart() {
        preferences.remove(SESSION_START)
    }

    override fun readLegacySessionIds(): List<SessionId> {
        val value = preferences.getString(SESSION_IDS)
        if (value.isNullOrBlank()) return emptyList()

        return runCatching {
            val sessionIds = value.toJSONArray()
            (0 until sessionIds.length()).map { sessionIds.getJSONObject(it) }.map { SessionId.fromJSONObject(it) }
        }.getOrElse { emptyList() }
    }

    override fun hasLegacySessionIds(): Boolean = SESSION_IDS in preferences

    override fun deleteLegacySessionIds() {
        if (SESSION_IDS in preferences) preferences.remove(SESSION_IDS)
    }

    override fun getLogs(olderThan: Long): List<File> = logDir.listFiles()?.filter {
        it.lastModified() < olderThan
    } ?: emptyList()

    override fun getSessionReplayData(olderThan: Long): List<File> = sessionReplayDir.listFiles()?.filter {
        it.lastModified() < olderThan
    } ?: emptyList()

    override fun getSpans(olderThan: Long): List<File> = spanDir.listFiles()?.filter {
        it.lastModified() < olderThan
    } ?: emptyList()

    override fun commit() {
        preferences.commit()
    }

    override fun addBufferedSpanId(id: String) {
        val ids = getBufferedSpanIds().toMutableSet()
        if (ids.add(id)) {
            val array = JSONArray(ids)
            preferences.putString(SPAN_IDS_KEY, array.toString())
        }
    }

    override fun setBufferedSpanIds(ids: List<String>) {
        val array = JSONArray(ids)
        preferences.putString(SPAN_IDS_KEY, array.toString())
    }

    override fun getBufferedSpanIds(): List<String> {
        val json = preferences.getString(SPAN_IDS_KEY)
        return if (json.isNullOrBlank()) {
            emptyList()
        } else {
            try {
                val array = JSONArray(json)
                List(array.length()) { array.getString(it) }
            } catch (e: Exception) {
                Logger.e(TAG, e) { "getBufferedSpanIds(): spanIds: $json" }
                emptyList()
            }
        }
    }

    override fun clearBufferedSpanIds() {
        preferences.remove(SPAN_IDS_KEY)
    }

    override fun addBufferedSessionReplayId(id: String) {
        val ids = getBufferedSessionReplayIds().toMutableSet()
        if (ids.add(id)) {
            val array = JSONArray(ids)
            preferences.putString(SESSION_REPLAY_IDS_KEY, array.toString())
        }
    }

    override fun setBufferedSessionReplayIds(ids: List<String>) {
        val array = JSONArray(ids)
        preferences.putString(SESSION_REPLAY_IDS_KEY, array.toString())
    }

    override fun getBufferedSessionReplayIds(): List<String> {
        val json = preferences.getString(SESSION_REPLAY_IDS_KEY)

        if (json.isNullOrBlank()) {
            return emptyList()
        }

        return try {
            val array = JSONArray(json)
            List(array.length()) { array.getString(it) }
        } catch (e: JSONException) {
            Logger.e(TAG, "getBufferedSessionReplayIds(): sessionReplayIds: $e")
            clearBufferedSessionReplayIds()
            emptyList()
        }
    }

    override fun clearBufferedSessionReplayIds() {
        preferences.remove(SESSION_REPLAY_IDS_KEY)
    }

    private fun otelLogDataFile(id: String) = File(logDir, "$id.dat")
    private fun otelSpanDataFile(id: String) = File(spanDir, "$id.dat")
    private fun sessionReplayDataFile(id: String) = File(sessionReplayDir, "$id.dat")

    override fun writeAnonymousUserId(value: String) {
        preferences.putString(ANONYMOUS_USER_ID, value)
    }

    override fun readAnonymousUserId(): String? = preferences.getString(ANONYMOUS_USER_ID)

    override fun deleteAnonymousUserId() {
        preferences.remove(ANONYMOUS_USER_ID)
    }

    fun cleanUpStorage(context: Context): Boolean {
        val files = ArrayList<File>()
        files += rootDir.listFiles()

        val filesToDelete = ArrayList<File>()

        for (file in files) {
            if (file.exists() && file != agentVersionDir) {
                filesToDelete += file
            }
        }

        return if (filesToDelete.isNotEmpty()) {
            runOnBackgroundThread {
                for (file in filesToDelete) {
                    val success = file.deleteRecursively()
                    Logger.w(TAG, "deleteOldDirectories(): file = $file, success = $success")
                }
            }

            false
        } else {
            true
        }
    }

    companion object {
        private const val ENDPOINT_CONFIG = "ENDPOINT_CONFIG"
        private const val TRACES_BASE_URL = "TRACES_BASE_URL"
        private const val LOGS_BASE_URL = "LOGS_BASE_URL"
        private const val RUM_ACCESS_TOKEN = "RUM_ACCESS_TOKEN"
        private const val DEVICE_ID = "DEVICE_ID"
        private const val APP_INSTALLATION_ID = "APP_INSTALLATION_ID"
        private const val APP_VERSION = "APP_VERSION"
        private const val APP_PREVIOUS_VERSION = "APP_PREVIOUS_VERSION"
        private const val SESSION_ID = "SESSION_ID"

        private const val ANONYMOUS_USER_ID = "ANONYMOUS_USER_ID"

        /** TODO: Migration (DEMRUM-7196). Written by SDK 2.4.0 and older, see [readLegacySessionIds]. */
        private const val SESSION_IDS = "SESSION_IDS"
        private const val SESSION_START = "SESSION_START"
        private const val SESSION_VALID_UNTIL = "SESSION_VALID_UNTIL"
        private const val SESSION_VALID_UNTIL_IN_BACKGROUND = "SESSION_VALID_UNTIL_IN_BACKGROUND"
        private const val SESSION_LAST_ACTIVITY = "SESSION_LAST_ACTIVITY"
        private const val SPAN_IDS_KEY = "BUFFERED_SPAN_IDS"
        private const val SESSION_REPLAY_IDS_KEY = "BUFFERED_SESSION_REPLAY_IDS"

        private const val TAG = "AgentStorage"
        private val migrationLock = Any()
        private val appInstallationIdLock = Any()
        private val appVersionLock = Any()

        private val instance = AtomicReference<IAgentStorage?>()

        fun attach(context: Context): IAgentStorage {
            instance.get()?.let { return it }

            // Callers never wait for storage initialization. A rare race may build two candidates;
            // only the first published instance is retained. Candidates share the process Preferences owner,
            // so discarding a candidate does not create or cancel another preference load.
            val applicationContext = context.applicationContext ?: context
            val candidate = AgentStorage(applicationContext, AgentPreferencesStore.obtain(applicationContext))
            val initializationThread = Thread.currentThread()
            val threadType = if (initializationThread === Looper.getMainLooper().thread) "main" else "background"
            if (instance.compareAndSet(null, candidate)) {
                Log.d(TAG, "attach(): AgentStorage initialized on $threadType thread '${initializationThread.name}'.")
                return candidate
            }

            Log.d(
                TAG,
                "attach(): AgentStorage candidate initialized on $threadType thread '${initializationThread.name}' " +
                    "and discarded because another thread published the singleton."
            )
            return instance.get() ?: candidate
        }

        internal fun resetForTest() {
            instance.set(null)
        }
    }
}
