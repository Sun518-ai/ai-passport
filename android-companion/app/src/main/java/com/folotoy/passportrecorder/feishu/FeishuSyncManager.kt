package com.folotoy.passportrecorder.feishu

import android.content.Context
import android.net.Uri
import android.util.Log
import com.folotoy.passportrecorder.storage.RecordingItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors

enum class FeishuSyncStatus {
    IDLE,
    QUEUED,
    UPLOADING,
    SYNCED,
    FAILED
}

data class FeishuSyncRecord(
    val displayName: String,
    val status: FeishuSyncStatus = FeishuSyncStatus.IDLE,
    val minuteUrl: String? = null,
    val minuteToken: String? = null,
    val errorMessage: String? = null,
    val updatedAtMs: Long = 0L
)

/**
 * Coordinates automatic & manual Feishu Minutes uploads with persistent per-recording sync status.
 */
class FeishuSyncManager private constructor(private val appContext: Context) {

    val authManager = FeishuAuthManager(appContext)
    private val minutesClient = FeishuMinutesClient()
    private val loopbackServer = FeishuOAuthLoopbackServer()

    private val uploadExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "FeishuMinutesUpload")
    }
    private val scope = CoroutineScope(SupervisorJob() + uploadExecutor.asCoroutineDispatcher())
    private val stateFile = File(appContext.filesDir, "feishu_sync_state.json")

    private val _authState = MutableStateFlow(authManager.currentAuthState())
    val authState: StateFlow<FeishuAuthState> = _authState.asStateFlow()

    private val _syncMap = MutableStateFlow<Map<String, FeishuSyncRecord>>(loadPersistedMap())
    val syncMap: StateFlow<Map<String, FeishuSyncRecord>> = _syncMap.asStateFlow()

    fun refreshAuthState() {
        _authState.value = authManager.currentAuthState()
    }

    fun saveConfig(config: FeishuConfig) {
        authManager.saveConfig(config)
        refreshAuthState()
    }

    fun clearAuth() {
        authManager.clearTokens()
        refreshAuthState()
    }

    fun startLoopbackOAuthListener(onComplete: (Result<FeishuAuthState>) -> Unit) {
        loopbackServer.start { code, state, error ->
            val result = runCatching {
                if (!error.isNullOrBlank()) {
                    throw IOException("Feishu authorization rejected: $error")
                }
                authManager.exchangeCode(code, state)
            }
            result.onSuccess { authState ->
                _authState.value = authState
            }
            CoroutineScope(Dispatchers.Main).launch {
                onComplete(result)
            }
            result.map { "OK" }
        }
    }

    fun handleOAuthCallback(uri: Uri, onComplete: (Result<FeishuAuthState>) -> Unit) {
        scope.launch {
            val result = runCatching { authManager.exchangeCallbackUri(uri) }
            result.onSuccess { state ->
                _authState.value = state
            }
            CoroutineScope(Dispatchers.Main).launch {
                onComplete(result)
            }
        }
    }

    fun exchangeOAuthCode(code: String?, state: String?, error: String?, onComplete: (Result<FeishuAuthState>) -> Unit) {
        scope.launch {
            val result = runCatching {
                if (!error.isNullOrBlank()) {
                    throw IOException("Feishu authorization rejected: $error")
                }
                authManager.exchangeCode(code, state)
            }
            result.onSuccess { authState ->
                _authState.value = authState
            }
            CoroutineScope(Dispatchers.Main).launch {
                onComplete(result)
            }
        }
    }

    fun autoUploadIfEnabled(item: RecordingItem) {
        val state = authManager.currentAuthState()
        _authState.value = state
        if (!state.config.autoUploadEnabled || !state.isAuthorized) {
            return
        }
        enqueueUpload(item)
    }

    fun enqueueUpload(item: RecordingItem) {
        val existing = _syncMap.value[item.displayName]
        if (existing?.status == FeishuSyncStatus.UPLOADING || existing?.status == FeishuSyncStatus.QUEUED) {
            return
        }

        updateRecord(
            FeishuSyncRecord(
                displayName = item.displayName,
                status = FeishuSyncStatus.QUEUED,
                updatedAtMs = System.currentTimeMillis()
            )
        )

        scope.launch {
            performUpload(item)
        }
    }

    private fun performUpload(item: RecordingItem) {
        updateRecord(
            FeishuSyncRecord(
                displayName = item.displayName,
                status = FeishuSyncStatus.UPLOADING,
                updatedAtMs = System.currentTimeMillis()
            )
        )

        var tempFile: File? = null
        try {
            val cfg = authManager.loadConfig()
            val token = authManager.getValidAccessToken()
            _authState.value = authManager.currentAuthState()

            val localCopy = copyUriToTempFile(item.uri, item.displayName)
            tempFile = localCopy

            val res = minutesClient.uploadWavToMinutes(
                accessToken = token,
                apiBaseUrl = cfg.apiBaseUrl,
                wavFile = localCopy,
                displayName = item.displayName,
                explicitFolderToken = cfg.folderToken
            )

            updateRecord(
                FeishuSyncRecord(
                    displayName = item.displayName,
                    status = FeishuSyncStatus.SYNCED,
                    minuteUrl = res.minuteUrl,
                    minuteToken = res.minuteToken,
                    errorMessage = null,
                    updatedAtMs = System.currentTimeMillis()
                )
            )
            Log.i(TAG, "Uploaded ${item.displayName} to Feishu Minutes: ${res.minuteUrl}")
        } catch (e: Exception) {
            Log.e(TAG, "Feishu Minutes upload failed for ${item.displayName}", e)
            updateRecord(
                FeishuSyncRecord(
                    displayName = item.displayName,
                    status = FeishuSyncStatus.FAILED,
                    errorMessage = e.message ?: "Upload failed",
                    updatedAtMs = System.currentTimeMillis()
                )
            )
        } finally {
            runCatching { tempFile?.delete() }
        }
    }

    @Throws(IOException::class)
    private fun copyUriToTempFile(uri: Uri, displayName: String): File {
        val dir = File(appContext.cacheDir, "feishu_upload").apply { mkdirs() }
        val tmp = File(dir, "${System.currentTimeMillis()}_${displayName.replace("/", "_")}")
        val input = appContext.contentResolver.openInputStream(uri)
            ?: throw IOException("Unable to read recording file: $displayName")
        input.use { src ->
            FileOutputStream(tmp).use { dst ->
                src.copyTo(dst, bufferSize = 32 * 1024)
            }
        }
        return tmp
    }

    private fun updateRecord(record: FeishuSyncRecord) {
        _syncMap.update { current ->
            val next = current.toMutableMap()
            next[record.displayName] = record
            persistMap(next)
            next
        }
    }

    private fun loadPersistedMap(): Map<String, FeishuSyncRecord> {
        if (!stateFile.exists()) return emptyMap()
        return runCatching {
            val root = JSONObject(stateFile.readText(StandardCharsets.UTF_8))
            val map = LinkedHashMap<String, FeishuSyncRecord>()
            val keys = root.keys()
            while (keys.hasNext()) {
                val name = keys.next()
                val o = root.optJSONObject(name) ?: continue
                val statusStr = o.optString("status", FeishuSyncStatus.IDLE.name)
                val parsedStatus = runCatching { FeishuSyncStatus.valueOf(statusStr) }
                    .getOrDefault(FeishuSyncStatus.IDLE)
                // Any interrupted in-flight upload becomes FAILED on cold restart so user can retry.
                val effectiveStatus = if (parsedStatus == FeishuSyncStatus.UPLOADING || parsedStatus == FeishuSyncStatus.QUEUED) {
                    FeishuSyncStatus.FAILED
                } else {
                    parsedStatus
                }
                map[name] = FeishuSyncRecord(
                    displayName = name,
                    status = effectiveStatus,
                    minuteUrl = o.optString("minute_url", "").ifBlank { null },
                    minuteToken = o.optString("minute_token", "").ifBlank { null },
                    errorMessage = o.optString("error", "").ifBlank { null },
                    updatedAtMs = o.optLong("updated_at", 0L)
                )
            }
            map
        }.getOrDefault(emptyMap())
    }

    private fun persistMap(map: Map<String, FeishuSyncRecord>) {
        runCatching {
            val root = JSONObject()
            for ((name, rec) in map) {
                root.put(name, JSONObject().apply {
                    put("status", rec.status.name)
                    put("minute_url", rec.minuteUrl.orEmpty())
                    put("minute_token", rec.minuteToken.orEmpty())
                    put("error", rec.errorMessage.orEmpty())
                    put("updated_at", rec.updatedAtMs)
                })
            }
            stateFile.writeText(root.toString(), StandardCharsets.UTF_8)
        }
    }

    companion object {
        private const val TAG = "FeishuSyncManager"

        @Volatile
        private var instance: FeishuSyncManager? = null

        fun getInstance(context: Context): FeishuSyncManager {
            return instance ?: synchronized(this) {
                instance ?: FeishuSyncManager(context.applicationContext).also { instance = it }
            }
        }
    }
}
