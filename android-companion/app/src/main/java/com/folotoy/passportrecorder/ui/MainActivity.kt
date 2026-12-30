package com.folotoy.passportrecorder.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.Ndef
import android.nfc.tech.NdefFormatable
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.provider.DocumentsContract
import android.provider.Settings
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.BluetoothSearching
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.BatteryFull
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.BluetoothConnected
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Nfc
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.folotoy.passportrecorder.BuildConfig
import com.folotoy.passportrecorder.ble.ConnectionState
import com.folotoy.passportrecorder.ble.KeymapBinding
import com.folotoy.passportrecorder.ble.KeymapPresets
import com.folotoy.passportrecorder.ble.KeymapSlot
import com.folotoy.passportrecorder.ble.KeymapStore
import com.folotoy.passportrecorder.ble.RecorderBleService
import com.folotoy.passportrecorder.ble.RecorderUiState
import com.folotoy.passportrecorder.ble.RecordingPhase
import com.folotoy.passportrecorder.feishu.PassportBridge
import com.folotoy.passportrecorder.feishu.FeishuAuthManager
import com.folotoy.passportrecorder.feishu.FeishuAuthState
import com.folotoy.passportrecorder.feishu.FeishuConfig
import com.folotoy.passportrecorder.feishu.FeishuDefaults
import com.folotoy.passportrecorder.feishu.FeishuSyncManager
import com.folotoy.passportrecorder.feishu.FeishuSyncRecord
import com.folotoy.passportrecorder.feishu.FeishuSyncStatus
import com.folotoy.passportrecorder.feishu.FeishuTaskManager
import com.folotoy.passportrecorder.feishu.VoiceTaskStatus
import com.folotoy.passportrecorder.feishu.VoiceTaskUiState
import com.folotoy.passportrecorder.muyu.MuyuTracker
import com.folotoy.passportrecorder.muyu.MuyuUiState
import com.folotoy.passportrecorder.storage.RecordingItem
import com.folotoy.passportrecorder.storage.RecordingsRepository
import java.util.Locale

internal fun scanPermissions(sdk: Int): List<String> = if (sdk >= Build.VERSION_CODES.S) {
    listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
} else {
    listOf(Manifest.permission.ACCESS_FINE_LOCATION)
}

class MainActivity : ComponentActivity() {

    private var bleService: RecorderBleService? = null
    private var serviceBound: Boolean = false

    private var mediaPlayer: MediaPlayer? = null
    private var playingRecordingId by mutableStateOf<String?>(null)
    private var permissionsGranted by mutableStateOf(false)
    private var ignoringBatteryOptimizations by mutableStateOf(true)
    private var selectedTab by mutableStateOf(MainTab.RECORDER)
    private var activeSubPage by mutableStateOf<SecondaryPage?>(null)
    private var feishuOAuthUrl by mutableStateOf<String?>(null)
    private var nfcTargetUrl by mutableStateOf(DEFAULT_BADGE_NFC_URL)
    private var nfcStatusText by mutableStateOf("Tap Start Write, then touch phone back to AI Passport NFC logo")
    private var nfcWritingActive by mutableStateOf(false)
    private lateinit var feishuSyncManager: FeishuSyncManager
    private lateinit var feishuTaskManager: FeishuTaskManager
    private lateinit var keymapStore: KeymapStore

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshPermissionAndBatteryState()
        if (permissionsGranted) {
            startAndBindService(RecorderBleService.ACTION_SCAN_AND_CONNECT)
        }
    }

    private val optionalPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { bleService?.refreshRecordings() }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val localBinder = service as? RecorderBleService.LocalBinder
            bleService = localBinder?.getService()
            serviceBound = true
            bleService?.refreshRecordings()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bleService = null
            serviceBound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RecorderBleService.loadVoicePreference(this)
        feishuSyncManager = FeishuSyncManager.getInstance(applicationContext)
        feishuTaskManager = FeishuTaskManager.getInstance(applicationContext)
        keymapStore = KeymapStore(applicationContext)
        MuyuTracker.refresh(applicationContext)
        MuyuTracker.scheduleNextMondayTenAm(applicationContext)
        MuyuTracker.checkAndDeliverMondayEasterEgg(applicationContext, forcePreview = false)
        refreshPermissionAndBatteryState()
        handleOAuthIntentIfPresent(intent)

        setContent {
            MaterialTheme {
                val uiState by RecorderBleService.uiState.collectAsStateWithLifecycle()
                val feishuAuthState by feishuSyncManager.authState.collectAsStateWithLifecycle()
                val feishuSyncMap by feishuSyncManager.syncMap.collectAsStateWithLifecycle()
                val voiceTaskUiState by feishuTaskManager.uiState.collectAsStateWithLifecycle()
                val muyuUiState by MuyuTracker.uiState.collectAsStateWithLifecycle()
                val keymapBindings by keymapStore.bindings.collectAsStateWithLifecycle()

                PassportRecorderApp(
                    selectedTab = selectedTab,
                    activeSubPage = activeSubPage,
                    onSelectTab = { tab ->
                        if (activeSubPage == SecondaryPage.NFC) stopNfcReaderMode()
                        activeSubPage = null
                        selectedTab = tab
                    },
                    onOpenSubPage = { page ->
                        if (page == SecondaryPage.NFC) {
                            nfcStatusText = "点击开始写入，然后将手机背面贴近设备 NFC 标识"
                        }
                        activeSubPage = page
                    },
                    onNavigateBack = {
                        if (activeSubPage == SecondaryPage.NFC) stopNfcReaderMode()
                        activeSubPage = null
                    },
                    state = uiState,
                    feishuAuthState = feishuAuthState,
                    feishuSyncMap = feishuSyncMap,
                    voiceTaskUiState = voiceTaskUiState,
                    muyuUiState = muyuUiState,
                    permissionsGranted = permissionsGranted,
                    ignoringBatteryOptimizations = ignoringBatteryOptimizations,
                    playingRecordingId = playingRecordingId,
                    nfcUrl = nfcTargetUrl,
                    nfcStatusText = nfcStatusText,
                    nfcWritingActive = nfcWritingActive,
                    onNfcUrlChange = { nfcTargetUrl = it },
                    onStartNfcWrite = { startNfcBadgeWrite(nfcTargetUrl) },
                    onStopNfcWrite = { stopNfcReaderMode() },
                    onRequestPermissions = { requestMissingPermissions() },
                    onRequestOptionalPermissions = { requestOptionalPermissions() },
                    onOpenBatterySettings = { openBatteryOptimizationSettings() },
                    onScanOrConnect = { handleScanOrConnect() },
                    onDisconnect = { handleDisconnect() },
                    onVoiceEnabledChange = { RecorderBleService.setVoiceEnabled(this, it) },
                    onTestCheer = {
                        val ok = bleService?.triggerCheerNow() == true
                        Toast.makeText(
                            this,
                            when {
                                ok -> "已请求显示「爸爸加油」图片（5 秒）"
                                uiState.voiceSyncFailed -> "工牌未确认播报设置，请更新固件或重连"
                                else -> "请先连接 AI Passport 蓝牙"
                            },
                            Toast.LENGTH_SHORT
                        ).show()
                    },
                    onRefreshRecordings = { refreshRecordings() },
                    onTogglePlay = { item -> togglePlayback(item) },
                    onShareRecording = { item -> shareRecording(item) },
                    onOpenInFiles = { openRecordingsInFilesApp() },
                    onPreviewMondayMuyu = {
                        val report = MuyuTracker.checkAndDeliverMondayEasterEgg(
                            applicationContext,
                            forcePreview = true
                        )
                        val sentToDevice = report != null && (bleService?.triggerMuyuWeeklyReport(report) == true)
                        Toast.makeText(
                            this,
                            if (sentToDevice) {
                                "已发送周一木鱼彩蛋到手机通知 + 设备屏幕！"
                            } else {
                                "已发送手机通知（连接设备蓝牙后可同步显示）"
                            },
                            Toast.LENGTH_SHORT
                        ).show()
                    },
                    onSaveFeishuConfig = { cfg ->
                        val ok = saveFeishuSettings(cfg)
                        if (ok) Toast.makeText(this, "已保存到本机", Toast.LENGTH_SHORT).show()
                    },
                    onStartFeishuOAuthWithConfig = { cfg ->
                        if (saveFeishuSettings(cfg)) startFeishuOAuth()
                    },
                    onClearFeishuAuth = {
                        feishuSyncManager.clearAuth()
                        Toast.makeText(this, "已清除飞书授权", Toast.LENGTH_SHORT).show()
                    },
                    onCopyFeishuRedirectUri = {
                        copyToClipboard("Feishu Redirect URI", FeishuAuthManager.REDIRECT_URI)
                        Toast.makeText(this, "已复制: ${FeishuAuthManager.REDIRECT_URI}", Toast.LENGTH_SHORT).show()
                    },
                    onUploadToFeishu = { item ->
                        if (!feishuAuthState.isAuthorized) {
                            activeSubPage = SecondaryPage.FEISHU
                            Toast.makeText(this, "请先在飞书设置页完成授权", Toast.LENGTH_SHORT).show()
                        } else {
                            feishuSyncManager.enqueueUpload(item)
                        }
                    },
                    onRetryVoiceTask = { feishuTaskManager.retryLast() },
                    onSendTextTask = { feishuTaskManager.sendTextTask(it) },
                    onOpenMinuteUrl = { url -> openExternalUrl(url) },
                    keymapBindings = keymapBindings,
                    onUpdateKeymapSlot = { slot, binding ->
                        keymapStore.updateSlot(slot, binding)
                        val pushed = bleService?.pushSingleKeymapSlot(slot, binding) == true
                        Toast.makeText(
                            this,
                            if (pushed) "已同步 ${slot.displayName} 到工牌" else "已保存（连接工牌后自动同步）",
                            Toast.LENGTH_SHORT
                        ).show()
                    },
                    onSyncAllKeymap = {
                        bleService?.syncKeymapToDevice(keymapStore.current())
                        Toast.makeText(this, "正在同步全部 9 个键位到工牌…", Toast.LENGTH_SHORT).show()
                    },
                    onResetKeymapDefaults = {
                        keymapStore.resetDefaults()
                        bleService?.resetKeymapOnDevice()
                        Toast.makeText(this, "已恢复默认键位配置", Toast.LENGTH_SHORT).show()
                    }
                )

                val oauthUrl = feishuOAuthUrl
                if (oauthUrl != null) {
                    FeishuOAuthWebViewDialog(
                        authorizeUrl = oauthUrl,
                        onDismiss = { feishuOAuthUrl = null },
                        onCallbackIntercepted = { callbackUri ->
                            feishuOAuthUrl = null
                            Toast.makeText(this, "正在完成飞书授权…", Toast.LENGTH_SHORT).show()
                            feishuSyncManager.exchangeOAuthCode(
                                code = callbackUri.getQueryParameter("code"),
                                state = callbackUri.getQueryParameter("state"),
                                error = callbackUri.getQueryParameter("error")
                            ) { result ->
                                result.onSuccess {
                                    Toast.makeText(this, "飞书妙记授权成功！", Toast.LENGTH_LONG).show()
                                }.onFailure { err ->
                                    Toast.makeText(this, "飞书授权失败: ${err.message}", Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleOAuthIntentIfPresent(intent)
    }

    private fun handleOAuthIntentIfPresent(intent: Intent?) {
        val uri = intent?.data ?: return
        if (uri.scheme == "passportrecorder" && uri.host == "feishu") {
            Toast.makeText(this, "Completing Feishu authorization…", Toast.LENGTH_SHORT).show()
            feishuSyncManager.handleOAuthCallback(uri) { result ->
                result.onSuccess {
                    Toast.makeText(this, "飞书妙记授权成功！", Toast.LENGTH_LONG).show()
                }.onFailure { err ->
                    Toast.makeText(this, "Feishu auth failed: ${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun saveFeishuSettings(config: FeishuConfig): Boolean {
        return runCatching { feishuSyncManager.saveConfig(config) }.onFailure {
            Toast.makeText(this, "无法安全保存，请检查系统密钥库后重试", Toast.LENGTH_LONG).show()
        }.isSuccess
    }

    private fun startFeishuOAuth() {
        runCatching {
            val url = feishuSyncManager.authManager.buildAuthorizeUrl()
            feishuOAuthUrl = url
        }.onFailure { err ->
            Toast.makeText(this, err.message ?: "Unable to launch Feishu OAuth", Toast.LENGTH_LONG).show()
        }
    }

    private fun openExternalUrl(url: String) {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.onFailure {
            Toast.makeText(this, "Unable to open link: $url", Toast.LENGTH_SHORT).show()
        }
    }

    private fun startNfcBadgeWrite(rawUrl: String) {
        val url = rawUrl.trim()
        if (url.isBlank()) {
            nfcStatusText = "Please enter a valid URL"
            return
        }
        val adapter = NfcAdapter.getDefaultAdapter(this)
        if (adapter == null) {
            nfcStatusText = "This phone / container does not expose Android NFC hardware"
            return
        }
        if (!adapter.isEnabled) {
            nfcStatusText = "NFC is turned off. Please enable NFC in phone Settings."
            return
        }
        nfcWritingActive = true
        nfcStatusText = "Ready! Hold phone back against AI Passport NFC logo…"
        val flags = NfcAdapter.FLAG_READER_NFC_A or
            NfcAdapter.FLAG_READER_NFC_B or
            NfcAdapter.FLAG_READER_NFC_F or
            NfcAdapter.FLAG_READER_NFC_V
        adapter.enableReaderMode(this, { tag ->
            writeUrlToNfcTag(tag, url)
        }, flags, null)
    }

    private fun stopNfcReaderMode() {
        nfcWritingActive = false
        runCatching {
            NfcAdapter.getDefaultAdapter(this)?.disableReaderMode(this)
        }
    }

    private fun writeUrlToNfcTag(tag: Tag, url: String) {
        val record = NdefRecord.createUri(url)
        val message = NdefMessage(arrayOf(record))
        val msgBytes = message.toByteArray().size
        val resultMsg = runCatching {
            val ndef = Ndef.get(tag)
            if (ndef != null) {
                ndef.connect()
                try {
                    if (!ndef.isWritable) error("Tag is read-only")
                    if (ndef.maxSize < msgBytes) error("URL too long ($msgBytes B > ${ndef.maxSize} B)")
                    ndef.writeNdefMessage(message)
                    "Success! Written to NTAG213 ($msgBytes / ${ndef.maxSize} B)"
                } finally {
                    runCatching { ndef.close() }
                }
            } else {
                val formatable = NdefFormatable.get(tag)
                    ?: error("Tag does not support NDEF")
                formatable.connect()
                try {
                    formatable.format(message)
                    "Formatted & written to NFC tag ($msgBytes B)"
                } finally {
                    runCatching { formatable.close() }
                }
            }
        }.getOrElse { err ->
            "NFC write failed: ${err.message}"
        }
        runOnUiThread {
            stopNfcReaderMode()
            nfcStatusText = resultMsg
            Toast.makeText(this, resultMsg, Toast.LENGTH_LONG).show()
        }
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    private fun sharePlainText(text: String) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        runCatching { startActivity(Intent.createChooser(intent, "Share to Doubao")) }
    }

    override fun onStart() {
        super.onStart()
        refreshPermissionAndBatteryState()
        val intent = Intent(this, RecorderBleService::class.java)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionAndBatteryState()
        bleService?.refreshRecordings()
    }

    override fun onStop() {
        super.onStop()
        stopNfcReaderMode()
        stopPlayback()
        if (serviceBound) {
            runCatching { unbindService(serviceConnection) }
            serviceBound = false
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        stopPlayback()
    }

    private fun requestOptionalPermissions() {
        val optional = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.ACCESS_COARSE_LOCATION)
                add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
                add(Manifest.permission.READ_MEDIA_AUDIO)
            } else {
                add(Manifest.permission.READ_EXTERNAL_STORAGE)
                if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
        optionalPermissionLauncher.launch(optional.toTypedArray())
    }

    private fun refreshPermissionAndBatteryState() {
        permissionsGranted = scanPermissions(Build.VERSION.SDK_INT).all { perm ->
            ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED
        }
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        ignoringBatteryOptimizations = pm?.isIgnoringBatteryOptimizations(packageName) ?: true
    }

    private fun requestMissingPermissions() {
        val missing = scanPermissions(Build.VERSION.SDK_INT).filter { perm ->
            ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED
        }.toTypedArray()
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing)
        } else {
            refreshPermissionAndBatteryState()
        }
    }

    private fun openBatteryOptimizationSettings() {
        val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        runCatching { startActivity(intent) }.onFailure {
            Toast.makeText(this, "Open Battery settings to allow unrestricted background BLE", Toast.LENGTH_LONG).show()
        }
    }

    private fun handleScanOrConnect() {
        refreshPermissionAndBatteryState()
        if (!permissionsGranted) {
            requestMissingPermissions()
            return
        }
        startAndBindService(RecorderBleService.ACTION_SCAN_AND_CONNECT)
    }

    private fun handleDisconnect() {
        val svc = bleService
        if (svc != null) {
            svc.disconnect(userInitiated = true)
        } else {
            val intent = Intent(this, RecorderBleService::class.java).apply {
                action = RecorderBleService.ACTION_DISCONNECT
            }
            startService(intent)
        }
    }

    private fun refreshRecordings() {
        bleService?.refreshRecordings()
    }

    private fun startAndBindService(action: String) {
        val intent = Intent(this, RecorderBleService::class.java).apply {
            this.action = action
        }
        ContextCompat.startForegroundService(this, intent)
        if (!serviceBound) {
            bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        }
    }

    private fun togglePlayback(item: RecordingItem) {
        if (playingRecordingId == item.id) {
            stopPlayback()
            return
        }
        stopPlayback()
        runCatching {
            val player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(this@MainActivity, item.uri)
                setOnCompletionListener {
                    stopPlayback()
                }
                setOnErrorListener { _, _, _ ->
                    stopPlayback()
                    true
                }
                prepare()
                start()
            }
            mediaPlayer = player
            playingRecordingId = item.id
        }.onFailure { err ->
            stopPlayback()
            Toast.makeText(this, "Cannot play file: ${err.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopPlayback() {
        mediaPlayer?.let { player ->
            runCatching {
                if (player.isPlaying) player.stop()
                player.release()
            }
        }
        mediaPlayer = null
        playingRecordingId = null
    }

    private fun shareRecording(item: RecordingItem) {
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "audio/wav"
            putExtra(Intent.EXTRA_STREAM, item.uri)
            putExtra(Intent.EXTRA_SUBJECT, item.displayName)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(shareIntent, "Share ${item.displayName}"))
    }

    private fun openRecordingsInFilesApp() {
        val folderUri = Uri.parse(
            "content://com.android.externalstorage.documents/document/primary%3ARecordings%2FAIPassport"
        )
        val primaryIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(folderUri, DocumentsContract.Document.MIME_TYPE_DIR)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val launched = runCatching { startActivity(primaryIntent) }.isSuccess
        if (!launched) {
            val fallback = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(
                    android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    "vnd.android.cursor.dir/audio"
                )
            }
            runCatching { startActivity(fallback) }.onFailure {
                Toast.makeText(
                    this,
                    "Files saved to ${RecordingsRepository.PUBLIC_DISPLAY_PATH}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }
}

private enum class MainTab(val title: String) {
    RECORDER("录音"),
    FUN("玩法"),
    SETTINGS("设置")
}

private enum class SecondaryPage(val title: String) {
    FEISHU("工牌任务与飞书"),
    KEYMAP("按键自定义"),
    NFC("NFC 电子工卡"),
    PERMISSIONS("权限与后台保活")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PassportRecorderApp(
    selectedTab: MainTab,
    activeSubPage: SecondaryPage?,
    onSelectTab: (MainTab) -> Unit,
    onOpenSubPage: (SecondaryPage) -> Unit,
    onNavigateBack: () -> Unit,
    state: RecorderUiState,
    feishuAuthState: FeishuAuthState,
    feishuSyncMap: Map<String, FeishuSyncRecord>,
    voiceTaskUiState: VoiceTaskUiState,
    muyuUiState: MuyuUiState,
    permissionsGranted: Boolean,
    ignoringBatteryOptimizations: Boolean,
    playingRecordingId: String?,
    nfcUrl: String,
    nfcStatusText: String,
    nfcWritingActive: Boolean,
    onNfcUrlChange: (String) -> Unit,
    onStartNfcWrite: () -> Unit,
    onStopNfcWrite: () -> Unit,
    onRequestPermissions: () -> Unit,
    onRequestOptionalPermissions: () -> Unit,
    onOpenBatterySettings: () -> Unit,
    onScanOrConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onVoiceEnabledChange: (Boolean) -> Unit,
    onTestCheer: () -> Unit,
    onRefreshRecordings: () -> Unit,
    onTogglePlay: (RecordingItem) -> Unit,
    onShareRecording: (RecordingItem) -> Unit,
    onOpenInFiles: () -> Unit,
    onPreviewMondayMuyu: () -> Unit,
    onSaveFeishuConfig: (FeishuConfig) -> Unit,
    onStartFeishuOAuthWithConfig: (FeishuConfig) -> Unit,
    onClearFeishuAuth: () -> Unit,
    onCopyFeishuRedirectUri: () -> Unit,
    onUploadToFeishu: (RecordingItem) -> Unit,
    onRetryVoiceTask: () -> Unit,
    onSendTextTask: (String) -> Unit,
    onOpenMinuteUrl: (String) -> Unit,
    keymapBindings: Map<KeymapSlot, KeymapBinding>,
    onUpdateKeymapSlot: (KeymapSlot, KeymapBinding) -> Unit,
    onSyncAllKeymap: () -> Unit,
    onResetKeymapDefaults: () -> Unit
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = activeSubPage?.title ?: when (selectedTab) {
                            MainTab.RECORDER -> "AI Passport"
                            MainTab.FUN -> "设备玩法"
                            MainTab.SETTINGS -> "设置"
                        },
                        fontWeight = FontWeight.SemiBold
                    )
                },
                navigationIcon = {
                    if (activeSubPage != null) {
                        IconButton(onClick = onNavigateBack) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                        }
                    }
                }
            )
        },
        bottomBar = {
            if (activeSubPage == null) {
                NavigationBar {
                    NavigationBarItem(
                        selected = selectedTab == MainTab.RECORDER,
                        onClick = { onSelectTab(MainTab.RECORDER) },
                        icon = { Icon(Icons.Rounded.Mic, contentDescription = "录音") },
                        label = { Text("录音") }
                    )
                    NavigationBarItem(
                        selected = selectedTab == MainTab.FUN,
                        onClick = { onSelectTab(MainTab.FUN) },
                        icon = { Icon(Icons.Rounded.AutoAwesome, contentDescription = "玩法") },
                        label = { Text("玩法") }
                    )
                    NavigationBarItem(
                        selected = selectedTab == MainTab.SETTINGS,
                        onClick = { onSelectTab(MainTab.SETTINGS) },
                        icon = { Icon(Icons.Rounded.Settings, contentDescription = "设置") },
                        label = { Text("设置") }
                    )
                }
            }
        }
    ) { innerPadding ->
        when (activeSubPage) {
            SecondaryPage.FEISHU -> {
                FeishuSettingsSubPage(
                    modifier = Modifier.padding(innerPadding),
                    authState = feishuAuthState,
                    onSaveConfig = onSaveFeishuConfig,
                    onStartOAuth = onStartFeishuOAuthWithConfig,
                    onClearAuth = onClearFeishuAuth,
                    onCopyRedirectUri = onCopyFeishuRedirectUri,
                )
            }

            SecondaryPage.KEYMAP -> {
                KeymapSettingsSubPage(
                    modifier = Modifier.padding(innerPadding),
                    isConnected = state.connectionState == ConnectionState.CONNECTED,
                    bindings = keymapBindings,
                    onUpdateSlot = onUpdateKeymapSlot,
                    onSyncAll = onSyncAllKeymap,
                    onResetDefaults = onResetKeymapDefaults
                )
            }

            SecondaryPage.NFC -> {
                NfcBadgeSubPage(
                    modifier = Modifier.padding(innerPadding),
                    url = nfcUrl,
                    statusText = nfcStatusText,
                    isWriting = nfcWritingActive,
                    onUrlChange = onNfcUrlChange,
                    onStartWrite = onStartNfcWrite,
                    onStopWrite = onStopNfcWrite
                )
            }

            SecondaryPage.PERMISSIONS -> {
                PermissionsSubPage(
                    modifier = Modifier.padding(innerPadding),
                    permissionsGranted = permissionsGranted,
                    ignoringBatteryOptimizations = ignoringBatteryOptimizations,
                    onRequestPermissions = onRequestPermissions,
                    onRequestOptionalPermissions = onRequestOptionalPermissions,
                    onOpenBatterySettings = onOpenBatterySettings
                )
            }

            null -> when (selectedTab) {
                MainTab.RECORDER -> {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding),
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        item {
                            ConnectionCard(
                                state = state,
                                permissionsGranted = permissionsGranted,
                                ignoringBatteryOptimizations = ignoringBatteryOptimizations,
                                onRequestPermissions = onRequestPermissions,
                                onOpenBatterySettings = onOpenBatterySettings,
                                onScanOrConnect = onScanOrConnect,
                                onDisconnect = onDisconnect,
                                onTestCheer = onTestCheer
                            )
                        }

                        item {
                            LiveRecordingCard(state = state)
                        }

                        item {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "最近录音",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        text = RecordingsRepository.PUBLIC_DISPLAY_PATH,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    IconButton(onClick = onRefreshRecordings) {
                                        Icon(Icons.Rounded.Refresh, contentDescription = "刷新录音")
                                    }
                                    TextButton(onClick = onOpenInFiles) {
                                        Icon(
                                            Icons.Rounded.FolderOpen,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text("文件夹")
                                    }
                                }
                            }
                        }

                        if (state.recordings.isEmpty()) {
                            item {
                                Card(
                                    modifier = Modifier.fillMaxWidth(),
                                    colors = CardDefaults.cardColors(
                                        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
                                    )
                                ) {
                                    Text(
                                        text = "暂无录音。按下设备中键（OK）即可实时录音并自动上传飞书妙记。",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(16.dp)
                                    )
                                }
                            }
                        } else {
                            items(state.recordings, key = { it.id }) { item ->
                                RecordingRowCard(
                                    item = item,
                                    syncRecord = feishuSyncMap[item.displayName],
                                    isPlaying = playingRecordingId == item.id,
                                    onTogglePlay = { onTogglePlay(item) },
                                    onShare = { onShareRecording(item) },
                                    onUploadToFeishu = { onUploadToFeishu(item) },
                                    onOpenMinuteUrl = onOpenMinuteUrl
                                )
                            }
                        }
                    }
                }

                MainTab.FUN -> {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding),
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        item {
                            VoiceTaskFunCard(
                                state = voiceTaskUiState,
                                config = feishuAuthState.config,
                                onSendText = onSendTextTask,
                                onRetry = onRetryVoiceTask,
                                onOpenTaskUrl = onOpenMinuteUrl,
                                onOpenFeishuSettings = { onOpenSubPage(SecondaryPage.FEISHU) }
                            )
                        }

                        item {
                            MuyuWeeklyCard(
                                state = muyuUiState,
                                onPreviewMondayEasterEgg = onPreviewMondayMuyu
                            )
                        }

                        item {
                            WifiCheerCard(
                                state = state,
                                onTestCheer = onTestCheer
                            )
                        }

                        item {
                            SettingsMenuRowCard(
                                icon = Icons.Rounded.Nfc,
                                title = "NFC 电子工卡写入",
                                subtitle = "把个人主页链接写入设备 NTAG213 芯片",
                                onClick = { onOpenSubPage(SecondaryPage.NFC) }
                            )
                        }
                    }
                }

                MainTab.SETTINGS -> {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding),
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        item {
                            VoicePlaybackCard(state, onVoiceEnabledChange)
                        }

                        item {
                            SettingsMenuRowCard(
                                icon = if (feishuAuthState.isAuthorized) Icons.Rounded.CloudDone else Icons.Rounded.CloudUpload,
                                title = "工牌任务与飞书",
                                subtitle = when {
                                    PassportBridge.configError(feishuAuthState.config) != null -> "配置文字任务、工作流、语音闪念和妙记"
                                    !feishuAuthState.config.hasAppCredentials -> "文字任务和工作流 · 在飞书查看回复"
                                    else -> "已配置任务和回复会话 · 管理妙记授权"
                                },
                                onClick = { onOpenSubPage(SecondaryPage.FEISHU) }
                            )
                        }

                        item {
                            SettingsMenuRowCard(
                                icon = Icons.Rounded.Settings,
                                title = "按键自定义（声明式绑定）",
                                subtitle = "自由配置 3 键 × 3 手势（免刷固件热生效）",
                                onClick = { onOpenSubPage(SecondaryPage.KEYMAP) }
                            )
                        }

                        item {
                            SettingsMenuRowCard(
                                icon = Icons.Rounded.Nfc,
                                title = "NFC 电子工卡",
                                subtitle = "配置并写入个人工卡跳转链接",
                                onClick = { onOpenSubPage(SecondaryPage.NFC) }
                            )
                        }

                        item {
                            SettingsMenuRowCard(
                                icon = Icons.Rounded.Security,
                                title = "权限与后台保活",
                                subtitle = if (permissionsGranted && ignoringBatteryOptimizations) {
                                    "蓝牙和后台保活已就绪"
                                } else {
                                    "待检查蓝牙权限或电池优化"
                                },
                                onClick = { onOpenSubPage(SecondaryPage.PERMISSIONS) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun VoicePlaybackCard(state: RecorderUiState, onEnabledChange: (Boolean) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .toggleable(value = state.voiceEnabled, role = Role.Switch, onValueChange = onEnabledChange)
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("语音播报", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(
                    "控制工作流结果、Codex 回复和「爸爸加油」的声音。关闭后仍显示文字和图片，录音和手动敲木鱼不受影响。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (state.voiceSyncFailed) {
                    Text(
                        "工牌未确认设置，请更新固件或重连。旧固件静音时会跳过「爸爸加油」，文字卡和周报可能仍有提示音。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
            Switch(checked = state.voiceEnabled, onCheckedChange = null)
        }
    }
}

@Composable
private fun SettingsMenuRowCard(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun VoiceTaskFunCard(
    state: VoiceTaskUiState,
    config: FeishuConfig,
    onSendText: (String) -> Unit,
    onRetry: () -> Unit,
    onOpenTaskUrl: (String) -> Unit,
    onOpenFeishuSettings: () -> Unit
) {
    var draft by remember { mutableStateOf("") }
    val configured = PassportBridge.configError(config) == null
    val validText = PassportBridge.validTask(draft)
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "工作流与语音闪念",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = state.statusDetail,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (state.status == VoiceTaskStatus.ERROR) {
                            Color(0xFFD93025)
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
                if (state.status == VoiceTaskStatus.TRANSCRIBING || state.status == VoiceTaskStatus.CREATING) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                } else if (state.status == VoiceTaskStatus.ERROR && state.lastRecording != null) {
                    OutlinedButton(
                        onClick = onRetry,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text("重试", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }

            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                label = { Text("发给电脑上 Codex 的文字") },
                minLines = 2,
                maxLines = 5,
                isError = draft.isNotBlank() && !validText,
                supportingText = {
                    Text(when {
                        !configured -> "请先配置群机器人、目标群 ID 和配对密钥。"
                        draft.isNotBlank() && !validText -> "请移除无效字符，并将正文控制在 4096 字节以内。"
                        !config.hasAppCredentials -> "群成员可见正文。发送后请在飞书查看结果。"
                        else -> "群成员可见正文。电脑的签名回复会显示在这里。"
                    })
                },
                modifier = Modifier.fillMaxWidth()
            )
            if (configured) {
                Button(
                    onClick = {
                        if (PassportBridge.validTask(draft)) {
                            onSendText(draft.trim())
                            draft = ""
                        }
                    },
                    enabled = validText,
                    modifier = Modifier.fillMaxWidth()
                ) { Text("发送给 Codex") }
            } else {
                TextButton(onClick = onOpenFeishuSettings) { Text("配置工牌任务与飞书") }
            }

            if (state.recentTasks.isNotEmpty()) {
                HorizontalDivider()
                state.recentTasks.take(3).forEach { task ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = task.summary,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (!task.dueHint.isNullOrBlank()) {
                                Text(
                                    text = task.dueHint,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                        if (!task.taskUrl.isNullOrBlank()) {
                            IconButton(onClick = { onOpenTaskUrl(task.taskUrl) }) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                    contentDescription = "在飞书中打开",
                                    tint = Color(0xFF1B873F)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WifiCheerCard(
    state: RecorderUiState,
    onTestCheer: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Wifi,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Column {
                        Text(
                            text = "Wi-Fi 彩蛋 · 爸爸加油",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = when {
                                !state.wifiConnected -> "当前未连接 Wi-Fi"
                                state.currentWifiSsid != null -> "当前 Wi-Fi：${state.currentWifiSsid}"
                                else -> "Wi-Fi 已连接（系统隐藏 SSID，重连自动触发）"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            FilledTonalButton(
                onClick = onTestCheer,
                enabled = state.connectionState == ConnectionState.CONNECTED,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("立即向设备推送「爸爸加油」(5秒)")
            }
        }
    }
}


@Composable
private fun FeishuSettingsSubPage(
    modifier: Modifier = Modifier,
    authState: FeishuAuthState,
    onSaveConfig: (FeishuConfig) -> Unit,
    onStartOAuth: (FeishuConfig) -> Unit,
    onClearAuth: () -> Unit,
    onCopyRedirectUri: () -> Unit
) {
    var draft by remember(authState.config) { mutableStateOf(authState.config) }
    var showImport by remember { mutableStateOf(false) }
    var importedText by remember { mutableStateOf("") }
    var importError by remember { mutableStateOf(false) }
    var showMinutes by remember { mutableStateOf(false) }
    val hasBridge = draft.groupWebhook.isNotBlank() || draft.pairingKey.isNotBlank() ||
        draft.flashGroupChatId.isNotBlank() || draft.paipaiP2pChatId.isNotBlank()
    val error = if (hasBridge) PassportBridge.configError(draft) else null
    val canSave = error == null && !showImport
    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("工牌任务", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        if (FeishuDefaults.bundled.pairingKey.isNotEmpty()) {
            Text("个人版已预置飞书和电脑配对配置。请勿转发此安装包。", style = MaterialTheme.typography.bodySmall)
            TextButton(
                enabled = !showImport,
                onClick = { draft = FeishuDefaults.restore(draft) }
            ) { Text("填入个人版默认配置") }
        } else {
            Text(
                "先在电脑端配置飞书群机器人。Webhook 决定消息发到哪个群，请确认它和目标群 ID 对应。",
                style = MaterialTheme.typography.bodySmall
            )
        }
        OutlinedButton(
            onClick = { showImport = !showImport; importedText = ""; importError = false },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(if (showImport) "取消导入" else "粘贴三行配置")
        }
        if (showImport) {
            Text(
                "请只复制 feishu.groupWebhook、feishu.flashGroupChatId 和 bridge.pairingKey 三行。填入后回复会话默认使用目标群。",
                style = MaterialTheme.typography.bodySmall
            )
            SecretInput(importedText, "粘贴三行 key=value", multiline = true) {
                importedText = it
                importError = false
            }
            if (importError) Text("格式无效。请检查三行内容，勿粘贴完整配置文件。", color = MaterialTheme.colorScheme.error)
            Button(onClick = {
                val parsed = PassportBridge.importSettings(importedText, draft)
                if (parsed == null) {
                    importError = true
                } else {
                    draft = parsed
                    importedText = ""
                    showImport = false
                }
            }) { Text("填入") }
        }
        SecretInput(draft.groupWebhook, "群机器人 Webhook") { draft = PassportBridge.withWebhook(draft, it) }
        if (draft.useLarkDomain != authState.config.useLarkDomain) {
            Text(
                "服务区域已切换，旧区域的凭据已从表单清除。保存后将退出原授权，需重新填写对应区域的应用凭据。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary
            )
        }
        OutlinedTextField(
            value = draft.flashGroupChatId,
            onValueChange = { draft = draft.copy(flashGroupChatId = it.trim()) },
            label = { Text("目标群 ID（oc_ 开头）") },
            singleLine = true, modifier = Modifier.fillMaxWidth()
        )
        SecretInput(draft.pairingKey, "配对密钥（64 位十六进制）") { draft = draft.copy(pairingKey = it.trim()) }
        OutlinedTextField(
            value = draft.paipaiP2pChatId,
            onValueChange = { draft = draft.copy(paipaiP2pChatId = it.trim()) },
            label = { Text("单独回复的会话 ID（可选）") },
            supportingText = { Text("留空从目标群读取，私聊请与电脑端设置一致。") },
            singleLine = true, modifier = Modifier.fillMaxWidth()
        )
        if (error != null) Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        Text(
            when {
                !hasBridge -> "填写以上三项即可发送文字任务和工作流。"
                !draft.hasAppCredentials -> "可发送文字任务和工作流，结果请在飞书查看。填写下方两项可接收回复并使用语音闪念。"
                else -> "可使用语音闪念和工牌回传。请确保应用能读取回复会话，并已开通语音识别。"
            },
            style = MaterialTheme.typography.bodySmall
        )
        HorizontalDivider()
        Text("飞书应用（可选）", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        OutlinedTextField(
            value = draft.appId,
            onValueChange = { draft = draft.copy(appId = it.trim()) },
            label = { Text("App ID") },
            singleLine = true, modifier = Modifier.fillMaxWidth()
        )
        SecretInput(draft.appSecret, "App Secret") { draft = draft.copy(appSecret = it.trim()) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (draft.groupWebhook.isBlank()) "使用 Lark 国际版" else "使用 Lark 国际版（由 Webhook 决定）",
                modifier = Modifier.weight(1f)
            )
            Switch(
                checked = draft.useLarkDomain,
                enabled = draft.groupWebhook.isBlank(),
                onCheckedChange = { draft = PassportBridge.withRegion(draft, it) }
            )
        }
        Button(enabled = canSave, onClick = { onSaveConfig(draft) }, modifier = Modifier.fillMaxWidth()) {
            Text("保存配置")
        }
        Text("只保存在这台手机上。保存不会发送消息。", style = MaterialTheme.typography.bodySmall)
        HorizontalDivider()
        OutlinedButton(onClick = { showMinutes = !showMinutes }, modifier = Modifier.fillMaxWidth()) {
            Text(if (showMinutes) "收起妙记设置" else "飞书妙记同步与授权")
        }
        if (showMinutes) {
            Text(authState.statusDetail, style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = onCopyRedirectUri) {
                Text("复制回调地址 ${FeishuAuthManager.REDIRECT_URI}", style = MaterialTheme.typography.labelSmall)
            }
            SecretInput(draft.folderToken, "Drive Folder Token（可选）") { draft = draft.copy(folderToken = it.trim()) }
            SecretInput(draft.manualAccessToken, "手动 user_access_token（可选）") {
                draft = draft.copy(manualAccessToken = it.trim())
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("停止会议录音后自动上传妙记", modifier = Modifier.weight(1f))
                Switch(checked = draft.autoUploadEnabled, onCheckedChange = { draft = draft.copy(autoUploadEnabled = it) })
            }
            Button(
                enabled = canSave && draft.appId.isNotBlank(),
                onClick = { onStartOAuth(draft) },
                modifier = Modifier.fillMaxWidth()
            ) { Text("保存并授权妙记") }
            if (authState.isAuthorized) {
                TextButton(onClick = onClearAuth) { Text("退出飞书授权", color = MaterialTheme.colorScheme.error) }
            }
        }
    }
}

@Composable
private fun SecretInput(value: String, label: String, multiline: Boolean = false, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = !multiline,
        minLines = if (multiline) 3 else 1,
        maxLines = if (multiline) 4 else 1,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrect = false),
        visualTransformation = PasswordVisualTransformation(),
        modifier = Modifier.fillMaxWidth()
    )
}

@Composable
private fun NfcBadgeSubPage(
    modifier: Modifier = Modifier,
    url: String,
    statusText: String,
    isWriting: Boolean,
    onUrlChange: (String) -> Unit,
    onStartWrite: () -> Unit,
    onStopWrite: () -> Unit
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "写入 NTAG213 电子工卡链接",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = onUrlChange,
                    label = { Text("跳转 URL") },
                    singleLine = false,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isWriting) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (isWriting) {
                    OutlinedButton(onClick = onStopWrite, modifier = Modifier.fillMaxWidth()) {
                        Text("停止等待刷卡")
                    }
                } else {
                    Button(onClick = onStartWrite, modifier = Modifier.fillMaxWidth()) {
                        Text("开始写入（贴近设备 NFC 标识）")
                    }
                }
            }
        }
    }
}

@Composable
private fun PermissionsSubPage(
    modifier: Modifier = Modifier,
    permissionsGranted: Boolean,
    ignoringBatteryOptimizations: Boolean,
    onRequestPermissions: () -> Unit,
    onRequestOptionalPermissions: () -> Unit,
    onOpenBatterySettings: () -> Unit
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("蓝牙连接权限", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(
                    text = when {
                        permissionsGranted -> "已允许扫描和连接工牌 ✓"
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> "请允许访问附近的设备。"
                        else -> "此 Android 版本扫描蓝牙需要位置权限。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (!permissionsGranted) {
                    Button(onClick = onRequestPermissions, modifier = Modifier.fillMaxWidth()) {
                        Text("申请蓝牙连接权限")
                    }
                }
                Text(
                    "通知、读取已有录音和识别 Wi-Fi 名称的权限可按需授予。拒绝这些可选权限仍能连接工牌。",
                    style = MaterialTheme.typography.bodySmall
                )
                OutlinedButton(onClick = onRequestOptionalPermissions, modifier = Modifier.fillMaxWidth()) {
                    Text("申请可选权限")
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("后台电池优化白名单", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(
                    text = if (ignoringBatteryOptimizations) "已加入白名单 ✓" else "建议关闭电池优化，防止锁屏后蓝牙录音和定时推送中断。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedButton(onClick = onOpenBatterySettings, modifier = Modifier.fillMaxWidth()) {
                    Text("打开系统电池设置")
                }
            }
        }
    }
}

@Composable
private fun ConnectionCard(
    state: RecorderUiState,
    permissionsGranted: Boolean,
    ignoringBatteryOptimizations: Boolean,
    onRequestPermissions: () -> Unit,
    onOpenBatterySettings: () -> Unit,
    onScanOrConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onTestCheer: () -> Unit
) {
    val isConnected = state.connectionState == ConnectionState.CONNECTED
    val isBusy = state.connectionState == ConnectionState.SCANNING ||
        state.connectionState == ConnectionState.CONNECTING

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    val icon = when (state.connectionState) {
                        ConnectionState.CONNECTED -> Icons.Rounded.BluetoothConnected
                        ConnectionState.SCANNING, ConnectionState.CONNECTING -> Icons.AutoMirrored.Rounded.BluetoothSearching
                        ConnectionState.DISCONNECTED -> Icons.Rounded.Bluetooth
                    }
                    val tint = if (isConnected) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    Icon(icon, contentDescription = null, tint = tint)
                    Column {
                        Text(
                            text = state.deviceName ?: "AI Passport",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = buildConnectionSubtitle(state),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                if (state.batteryPercent != null || isConnected) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Rounded.BatteryFull,
                            contentDescription = "Battery",
                            modifier = Modifier.size(18.dp),
                            tint = when {
                                state.batteryPercent == null -> MaterialTheme.colorScheme.outline
                                state.batteryPercent <= 20 -> MaterialTheme.colorScheme.error
                                else -> Color(0xFF16A34A)
                            }
                        )
                        Spacer(modifier = Modifier.width(2.dp))
                        val pctText = state.batteryPercent?.let { "$it%" } ?: "N/A"
                        val mvText = state.batteryMv?.let {
                            String.format(Locale.US, " (%.2fV)", it / 1000.0)
                        } ?: ""
                        Text(
                            text = "$pctText$mvText",
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                }
            }

            Text(
                text = when {
                    !state.wifiConnected -> "Wi-Fi: 未连接"
                    state.currentWifiSsid != null -> "Wi-Fi: ${state.currentWifiSsid}"
                    else -> "Wi-Fi: 已连接（系统隐藏 SSID，重连自动触发爸爸加油）"
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Text(
                text = state.statusMessage,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (isConnected) {
                    FilledTonalButton(
                        onClick = onTestCheer,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("爸爸加油")
                    }
                    OutlinedButton(
                        onClick = onDisconnect,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Disconnect")
                    }
                } else if (isBusy) {
                    OutlinedButton(
                        onClick = onDisconnect,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Disconnect")
                    }
                } else {
                    Button(
                        onClick = onScanOrConnect,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Scan & Connect")
                    }
                }
            }

            if (!permissionsGranted || !ignoringBatteryOptimizations) {
                HorizontalDivider()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (!permissionsGranted) {
                        FilledTonalButton(
                            onClick = onRequestPermissions,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Grant Permissions")
                        }
                    }
                    if (!ignoringBatteryOptimizations) {
                        TextButton(
                            onClick = onOpenBatterySettings,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Battery Unrestricted")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveRecordingCard(state: RecorderUiState) {
    val dotColor = when (state.recordingPhase) {
        RecordingPhase.RECORDING -> Color(0xFFD93025)
        RecordingPhase.PAUSED -> Color(0xFFE37400)
        RecordingPhase.IDLE -> MaterialTheme.colorScheme.outline
    }
    val phaseLabel = when (state.recordingPhase) {
        RecordingPhase.RECORDING -> "RECORDING"
        RecordingPhase.PAUSED -> "PAUSED"
        RecordingPhase.IDLE -> "IDLE"
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = dotColor.copy(alpha = 0.14f)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(dotColor)
                        )
                        Text(
                            text = phaseLabel,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = dotColor
                        )
                    }
                }

                Icon(
                    imageVector = if (state.recordingPhase == RecordingPhase.PAUSED) {
                        Icons.Rounded.Pause
                    } else {
                        Icons.Rounded.Mic
                    },
                    contentDescription = null,
                    tint = dotColor
                )
            }

            Text(
                text = formatElapsedMs(state.elapsedMs),
                style = MaterialTheme.typography.displaySmall.copy(
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold
                )
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                MetricColumn(label = "Frames", value = state.receivedFrames.toString())
                MetricColumn(label = "Dropped", value = state.droppedFrames.toString())
                MetricColumn(label = "Marks", value = state.bookmarkCount.toString())
                MetricColumn(label = "MTU", value = state.negotiatedMtu.toString())
            }
        }
    }
}

@Composable
private fun MetricColumn(label: String, value: String) {
    Column(horizontalAlignment = Alignment.Start) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun FeishuMinutesCard(
    authState: FeishuAuthState,
    onOpenSetup: () -> Unit,
    onQuickLogin: () -> Unit,
    onToggleAutoUpload: (Boolean) -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = if (authState.isAuthorized) {
                            Icons.Rounded.CloudDone
                        } else {
                            Icons.Rounded.CloudUpload
                        },
                        contentDescription = null,
                        tint = if (authState.isAuthorized) {
                            Color(0xFF1B873F)
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                    Column {
                        Text(
                            text = "Feishu Minutes Sync",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = authState.statusDetail,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                IconButton(onClick = onOpenSetup) {
                    Icon(Icons.Rounded.Settings, contentDescription = "Feishu Settings")
                }
            }

            if (!authState.isAuthorized) {
                Button(
                    onClick = onQuickLogin,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Login Feishu (One-Tap)")
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Auto-upload to Minutes on stop",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Switch(
                        checked = authState.config.autoUploadEnabled,
                        onCheckedChange = onToggleAutoUpload
                    )
                }
            }
        }
    }
}

@Composable
private fun FeishuOAuthWebViewDialog(
    authorizeUrl: String,
    onDismiss: () -> Unit,
    onCallbackIntercepted: (Uri) -> Unit
) {
    var handled by remember(authorizeUrl) { mutableStateOf(false) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .padding(12.dp),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Feishu Authorization",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    TextButton(onClick = onDismiss) {
                        Text("Close")
                    }
                }
                HorizontalDivider()
                AndroidView(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            webViewClient = object : WebViewClient() {
                                private fun tryHandleCallback(url: String?): Boolean {
                                    if (url == null || handled) return false
                                    if (url.startsWith(FeishuAuthManager.REDIRECT_URI) ||
                                        url.startsWith("passportrecorder://feishu/callback")
                                    ) {
                                        handled = true
                                        onCallbackIntercepted(Uri.parse(url))
                                        return true
                                    }
                                    if (!url.startsWith("http://") && !url.startsWith("https://")) {
                                        // Forward custom schemes like lark:// or feishu:// to the installed Feishu app
                                        // while keeping the WebView alive so polling completes when returning.
                                        runCatching {
                                            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                                        }
                                        return true
                                    }
                                    return false
                                }

                                override fun shouldOverrideUrlLoading(
                                    view: WebView?,
                                    request: WebResourceRequest?
                                ): Boolean {
                                    return tryHandleCallback(request?.url?.toString())
                                }

                                @Deprecated("Deprecated in Java")
                                override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                                    return tryHandleCallback(url)
                                }

                                override fun onPageStarted(
                                    view: WebView?,
                                    url: String?,
                                    favicon: android.graphics.Bitmap?
                                ) {
                                    if (tryHandleCallback(url)) {
                                        view?.stopLoading()
                                    }
                                }
                            }
                            loadUrl(authorizeUrl)
                        }
                    }
                )
            }
        }
    }
}

@Composable
private fun NfcBadgeWriteDialog(
    url: String,
    statusText: String,
    isWriting: Boolean,
    onUrlChange: (String) -> Unit,
    onStartWrite: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Write Badge NFC (NTAG213)") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Write your profile link to the passive NTAG213 tag on the back of AI Passport (max 144 bytes):",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = onUrlChange,
                    label = { Text("Profile URL") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (statusText.startsWith("Success")) Color(0xFF1B873F) else MaterialTheme.colorScheme.primary
                )
                Button(
                    onClick = onStartWrite,
                    enabled = !isWriting && url.isNotBlank(),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (isWriting) "Waiting for NFC tag…" else "Start Write NFC")
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Close")
            }
        }
    )
}

@Composable
private fun RecordingRowCard(
    item: RecordingItem,
    syncRecord: FeishuSyncRecord?,
    isPlaying: Boolean,
    onTogglePlay: () -> Unit,
    onShare: () -> Unit,
    onUploadToFeishu: () -> Unit,
    onOpenMinuteUrl: (String) -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onTogglePlay) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                        contentDescription = if (isPlaying) "Stop playback" else "Play recording",
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.displayName,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "${formatElapsedMs(item.durationMs)}  •  ${formatBytes(item.sizeBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                when (syncRecord?.status) {
                    FeishuSyncStatus.QUEUED, FeishuSyncStatus.UPLOADING -> {
                        CircularProgressIndicator(
                            modifier = Modifier
                                .padding(horizontal = 10.dp)
                                .size(20.dp),
                            strokeWidth = 2.dp
                        )
                    }
                    FeishuSyncStatus.SYNCED -> {
                        val url = syncRecord.minuteUrl
                        if (!url.isNullOrBlank()) {
                            IconButton(onClick = { onOpenMinuteUrl(url) }) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                    contentDescription = "Open Feishu Minute",
                                    tint = Color(0xFF1B873F)
                                )
                            }
                        }
                    }
                    else -> {
                        IconButton(onClick = onUploadToFeishu) {
                            Icon(
                                imageVector = Icons.Rounded.CloudUpload,
                                contentDescription = "Upload to Feishu Minutes",
                                tint = if (syncRecord?.status == FeishuSyncStatus.FAILED) {
                                    Color(0xFFD93025)
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }
                    }
                }

                IconButton(onClick = onShare) {
                    Icon(
                        imageVector = Icons.Rounded.Share,
                        contentDescription = "Share recording"
                    )
                }
            }

            if (syncRecord != null && syncRecord.status != FeishuSyncStatus.IDLE) {
                val statusText = when (syncRecord.status) {
                    FeishuSyncStatus.QUEUED -> "Feishu Minutes: queued…"
                    FeishuSyncStatus.UPLOADING -> "Feishu Minutes: uploading…"
                    FeishuSyncStatus.SYNCED -> "Synced to Feishu Minutes"
                    FeishuSyncStatus.FAILED -> "Upload failed: ${syncRecord.errorMessage ?: "retry"}"
                    FeishuSyncStatus.IDLE -> ""
                }
                val statusColor = when (syncRecord.status) {
                    FeishuSyncStatus.SYNCED -> Color(0xFF1B873F)
                    FeishuSyncStatus.FAILED -> Color(0xFFD93025)
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.labelSmall,
                    color = statusColor,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp)
                )
            }
        }
    }
}

@Composable
private fun MuyuWeeklyCard(
    state: MuyuUiState,
    onPreviewMondayEasterEgg: () -> Unit
) {
    val report = state.lastWeekReport
    val maxDayCount = (state.recent7Days.maxOfOrNull { it.count } ?: 0).coerceAtLeast(1)

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "🪵 电子木鱼 · 每日累计",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "今日敲击 ${state.todayCount} 次 · 周一 10:00 推送上周走势彩蛋",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                OutlinedButton(
                    onClick = onPreviewMondayEasterEgg,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text("预览周一彩蛋", style = MaterialTheme.typography.labelMedium)
                }
            }

            if (state.recent7Days.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(74.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.Bottom
                ) {
                    state.recent7Days.forEachIndexed { idx, entry ->
                        val isToday = idx == state.recent7Days.lastIndex
                        val barFraction = if (entry.count <= 0) 0.08f else {
                            (entry.count.toFloat() / maxDayCount).coerceIn(0.18f, 1f)
                        }
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Bottom,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(
                                text = "${entry.count}",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (isToday) Color(0xFFD97706) else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.height(2.dp))
                            Box(
                                modifier = Modifier
                                    .width(18.dp)
                                    .height((38f * barFraction).dp)
                                    .background(
                                        color = when {
                                            entry.count <= 0 -> MaterialTheme.colorScheme.outlineVariant
                                            isToday -> Color(0xFFD97706)
                                            else -> Color(0xFFF59E0B)
                                        },
                                        shape = RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp)
                                    )
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = if (isToday) "今" else entry.label,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = if (isToday) FontWeight.Bold else FontWeight.Normal,
                                color = if (isToday) Color(0xFFD97706) else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            if (report != null) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surface
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = if (report.totalCount > 0) {
                                "上周（${report.weekRangeText}）共 ${report.totalCount} 次 · 最高 ${report.peakDayLabel}（${report.peakCount}次）"
                            } else {
                                "上周（${report.weekRangeText}）共 0 次 · 情绪很稳"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = report.encouragement,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

private val DEFAULT_BADGE_NFC_URL: String = BuildConfig.BADGE_NFC_URL

private fun buildConnectionSubtitle(state: RecorderUiState): String {
    val parts = mutableListOf<String>()
    parts.add(
        when (state.connectionState) {
            ConnectionState.CONNECTED -> "Connected"
            ConnectionState.CONNECTING -> "Connecting"
            ConnectionState.SCANNING -> "Scanning"
            ConnectionState.DISCONNECTED -> "Disconnected"
        }
    )
    if (state.isBonded) parts.add("Bonded")
    if (state.isSecured) parts.add("Encrypted")
    return parts.joinToString(" • ")
}

private fun formatElapsedMs(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    return String.format(Locale.US, "%02d:%02d", mins, secs)
}

private fun formatBytes(bytes: Long): String {
    return when {
        bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }
}

@Composable
private fun KeymapSettingsSubPage(
    modifier: Modifier = Modifier,
    isConnected: Boolean,
    bindings: Map<KeymapSlot, KeymapBinding>,
    onUpdateSlot: (KeymapSlot, KeymapBinding) -> Unit,
    onSyncAll: () -> Unit,
    onResetDefaults: () -> Unit
) {
    var editingSlot by remember { mutableStateOf<KeymapSlot?>(null) }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant
                )
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "声明式按键绑定",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "点击任意键位槽可随时切换绑定的工作流、语音路由或本地动作，保存后通过 BLE 自动下发并持久化到工牌 NVS（录音进行中仍保留停止/暂停安全控制）。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = onSyncAll,
                            enabled = isConnected
                        ) {
                            Text("同步全部到工牌")
                        }
                        OutlinedButton(onClick = onResetDefaults) {
                            Text("恢复默认")
                        }
                    }
                }
            }
        }

        items(KeymapSlot.values().toList()) { slot ->
            val current = bindings[slot] ?: KeymapPresets.DEFAULTS[slot] ?: KeymapPresets.NONE
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { editingSlot = slot }
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = slot.displayName,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = current.displayTitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    Text(
                        text = current.kind.uppercase(Locale.US),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }

    val slotToEdit = editingSlot
    if (slotToEdit != null) {
        var customWfName by remember(slotToEdit) { mutableStateOf("") }
        var customWfLabel by remember(slotToEdit) { mutableStateOf("") }
        Dialog(onDismissRequest = { editingSlot = null }) {
            Card(modifier = Modifier.fillMaxWidth()) {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    item {
                        Text(
                            text = "绑定 ${slotToEdit.displayName}",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    items(KeymapPresets.ALL) { preset ->
                        OutlinedButton(
                            onClick = {
                                onUpdateSlot(slotToEdit, preset)
                                editingSlot = null
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = preset.displayTitle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    item {
                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                        Text(
                            text = "自定义工作流（与电脑端名称一致）",
                            style = MaterialTheme.typography.labelMedium
                        )
                        OutlinedTextField(
                            value = customWfName,
                            onValueChange = { customWfName = it },
                            supportingText = { Text("1–31 位，以小写字母开头，仅限小写字母、数字、下划线") },
                            label = { Text("工作流名（如 check_leave）") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        OutlinedTextField(
                            value = customWfLabel,
                            onValueChange = { customWfLabel = it.take(20) },
                            label = { Text("工牌屏幕等待文案（英文，可选）") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            TextButton(onClick = { editingSlot = null }) {
                                Text("取消")
                            }
                            Button(
                                enabled = Regex("[a-z][a-z0-9_]{0,30}").matches(customWfName),
                                onClick = {
                                    val lbl = customWfLabel.ifBlank { customWfName.uppercase(Locale.US).take(16) }
                                    onUpdateSlot(
                                        slotToEdit,
                                        KeymapBinding(
                                            kind = "workflow",
                                            param = customWfName,
                                            label = lbl,
                                            displayTitle = KeymapPresets.resolveDisplayTitle("workflow", customWfName)
                                        )
                                    )
                                    editingSlot = null
                                }
                            ) {
                                Text("绑定自定义")
                            }
                        }
                    }
                }
            }
        }
    }
}
