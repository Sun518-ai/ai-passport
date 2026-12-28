package com.folotoy.passportrecorder.ble

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.ParcelUuid
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.folotoy.passportrecorder.BuildConfig
import com.folotoy.passportrecorder.R
import com.folotoy.passportrecorder.audio.ImaAdpcmDecoder
import com.folotoy.passportrecorder.audio.StreamingWavWriter
import com.folotoy.passportrecorder.feishu.FeishuSyncManager
import com.folotoy.passportrecorder.feishu.FeishuTaskManager
import com.folotoy.passportrecorder.muyu.MuyuTracker
import com.folotoy.passportrecorder.muyu.WeeklyMuyuReport
import com.folotoy.passportrecorder.storage.RecordingItem
import com.folotoy.passportrecorder.storage.RecordingsRepository
import com.folotoy.passportrecorder.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.TimeZone
import java.util.concurrent.Executors

enum class ConnectionState {
    DISCONNECTED,
    SCANNING,
    CONNECTING,
    CONNECTED
}

enum class RecordingPhase {
    IDLE,
    RECORDING,
    PAUSED
}

data class RecorderUiState(
    val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
    val deviceName: String? = null,
    val deviceAddress: String? = null,
    val isBonded: Boolean = false,
    val isSecured: Boolean = false,
    val batteryPercent: Int? = null,
    val batteryMv: Int? = null,
    val wifiConnected: Boolean = false,
    val currentWifiSsid: String? = null,
    val negotiatedMtu: Int = 23,
    val recordingPhase: RecordingPhase = RecordingPhase.IDLE,
    val activeSessionId: Int? = null,
    val elapsedMs: Long = 0L,
    val receivedFrames: Int = 0,
    val droppedFrames: Int = 0,
    val bookmarkCount: Int = 0,
    val lastSavedFileName: String? = null,
    val statusMessage: String = "Ready to connect",
    val recordings: List<RecordingItem> = emptyList()
)

/**
 * Foreground BLE service (`connectedDevice`) that maintains the Nordic UART dual-channel
 * connection to the FoloToy AI Passport, decodes 208-byte IMA-ADPCM frames in real time,
 * writes WAV files with safe disconnect finalization, and exports to `Recordings/AIPassport/`.
 */
class RecorderBleService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): RecorderBleService = this@RecorderBleService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "PassportAudioIO").apply { priority = Thread.NORM_PRIORITY + 1 }
    }
    private val ioDispatcher = ioExecutor.asCoroutineDispatcher()

    private lateinit var repository: RecordingsRepository
    private var bluetoothAdapter: BluetoothAdapter? = null
    private var bluetoothGatt: BluetoothGatt? = null
    private var controlRxChar: BluetoothGattCharacteristic? = null
    private var controlTxChar: BluetoothGattCharacteristic? = null
    private var audioTxChar: BluetoothGattCharacteristic? = null
    private var audioRxChar: BluetoothGattCharacteristic? = null
    private var speakerStreamJob: Job? = null

    private val lineAccumulator = PassportProtocol.LineAccumulator()
    private val writerLock = Any()
    private var activeWriter: StreamingWavWriter? = null
    private var activeFileName: String? = null
    private var activeRecordingMode: String = "meeting"
    private var recordingAccumulatedMs: Long = 0L
    private var recordingResumeMonoMs: Long = 0L

    private var scanTimeoutJob: Job? = null
    private var reconnectJob: Job? = null
    private var timerJob: Job? = null
    private var mondayMuyuJob: Job? = null
    private var isScanning: Boolean = false
    private var userRequestedDisconnect: Boolean = false
    private var pendingSubscribeAfterBond: Boolean = false
    private var bondRetryJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var isWifiConnected: Boolean = false
    private var isOnCoastWifi: Boolean = false
    private var lastCoastCheerMonoMs: Long = 0L
    private var wifiCallbackRegistered: Boolean = false

    private val wifiNetworkCallback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
            override fun onAvailable(network: Network) {
                handleWifiConnected(readCurrentWifiSsid())
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val info = caps.transportInfo as? WifiInfo
                handleWifiConnected(extractCleanSsid(info?.ssid) ?: readCurrentWifiSsid())
            }

            override fun onLost(network: Network) {
                handleWifiDisconnected()
            }
        }
    } else {
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                handleWifiConnected(readCurrentWifiSsid())
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                handleWifiConnected(readCurrentWifiSsid())
            }

            override fun onLost(network: Network) {
                handleWifiDisconnected()
            }
        }
    }

    private val wifiStateReceiver = object : BroadcastReceiver() {
        @Suppress("DEPRECATION")
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != WifiManager.NETWORK_STATE_CHANGED_ACTION) return
            val netInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(WifiManager.EXTRA_NETWORK_INFO, android.net.NetworkInfo::class.java)
            } else {
                intent.getParcelableExtra(WifiManager.EXTRA_NETWORK_INFO)
            }
            if (netInfo?.isConnected == true) {
                val extraWifiInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(WifiManager.EXTRA_WIFI_INFO, WifiInfo::class.java)
                } else {
                    intent.getParcelableExtra(WifiManager.EXTRA_WIFI_INFO)
                }
                handleWifiConnected(extractCleanSsid(extraWifiInfo?.ssid) ?: readCurrentWifiSsid())
            } else if (netInfo != null && !netInfo.isConnectedOrConnecting) {
                handleWifiDisconnected()
            }
        }
    }

    private val bondStateReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
            val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            } ?: return
            val bondState = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)
            val gatt = bluetoothGatt ?: return
            if (device.address != gatt.device.address) return

            Log.i(TAG, "Bond state changed for ${device.address}: $bondState")
            if (bondState == BluetoothDevice.BOND_BONDED) {
                _uiState.update { it.copy(isBonded = true, statusMessage = "Paired! Subscribing channels…") }
                if (pendingSubscribeAfterBond) {
                    pendingSubscribeAfterBond = false
                    scheduleChannelSubscribeRetry(gatt, delayMs = 350L)
                }
            }
        }
    }

    private val prefs by lazy {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        repository = RecordingsRepository(applicationContext)
        val btManager = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        bluetoothAdapter = btManager?.adapter
        createNotificationChannel()
        val bondFilter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(bondStateReceiver, bondFilter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(bondStateReceiver, bondFilter)
        }
        registerWifiMonitor()
        val wifiFilter = IntentFilter(WifiManager.NETWORK_STATE_CHANGED_ACTION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(wifiStateReceiver, wifiFilter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(wifiStateReceiver, wifiFilter)
        }
        MuyuTracker.refresh(applicationContext)
        MuyuTracker.scheduleNextMondayTenAm(applicationContext)
        startMondayMuyuWatcher()
        refreshRecordings()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureForegroundNotification()
        when (intent?.action) {
            ACTION_SCAN_AND_CONNECT -> scanAndConnect()
            ACTION_DISCONNECT -> disconnect(userInitiated = true)
            ACTION_REFRESH_RECORDINGS -> refreshRecordings()
            else -> {
                if (_uiState.value.connectionState == ConnectionState.DISCONNECTED) {
                    tryAutoConnectBonded()
                }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        super.onDestroy()
        if (activeInstance === this) activeInstance = null
        stopScan()
        reconnectJob?.cancel()
        bondRetryJob?.cancel()
        timerJob?.cancel()
        mondayMuyuJob?.cancel()
        unregisterWifiMonitor()
        runCatching { unregisterReceiver(wifiStateReceiver) }
        runCatching { unregisterReceiver(bondStateReceiver) }
        disconnect(userInitiated = true)
        finalizeActiveRecording(sendAck = false, reason = "service_destroyed")
        releaseWakeLock()
        serviceScope.cancel()
        ioExecutor.shutdown()
    }

    fun refreshRecordings() {
        serviceScope.launch(ioDispatcher) {
            val list = repository.listRecordings()
            _uiState.update { it.copy(recordings = list) }
        }
    }

    @SuppressLint("MissingPermission")
    fun scanAndConnect() {
        userRequestedDisconnect = false
        reconnectJob?.cancel()
        ensureForegroundNotification()

        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            updateStatus("Bluetooth is off. Please enable Bluetooth.")
            return
        }
        if (!hasBlePermissions()) {
            updateStatus("Bluetooth permissions required")
            return
        }

        // Prefer direct reconnect if our last bonded AI Passport is already paired.
        val lastAddress = prefs.getString(KEY_LAST_ADDRESS, null)
        if (lastAddress != null) {
            val bonded = adapter.bondedDevices?.firstOrNull { it.address == lastAddress }
            if (bonded != null) {
                connectToDevice(bonded, autoConnect = false)
                return
            }
        }

        startBleScan()
    }

    @SuppressLint("MissingPermission")
    fun disconnect(userInitiated: Boolean = true) {
        userRequestedDisconnect = userInitiated
        reconnectJob?.cancel()
        stopScan()

        val gatt = bluetoothGatt
        bluetoothGatt = null
        controlRxChar = null
        controlTxChar = null
        audioTxChar = null
        lineAccumulator.reset()

        if (gatt != null && hasConnectPermission()) {
            runCatching {
                gatt.disconnect()
                gatt.close()
            }
        }

        finalizeActiveRecording(sendAck = false, reason = "disconnected")

        _uiState.update {
            it.copy(
                connectionState = ConnectionState.DISCONNECTED,
                isSecured = false,
                recordingPhase = RecordingPhase.IDLE,
                activeSessionId = null,
                statusMessage = if (userInitiated) "Disconnected" else "Connection lost"
            )
        }
        updateForegroundNotification()
    }

    @SuppressLint("MissingPermission")
    private fun tryAutoConnectBonded() {
        val adapter = bluetoothAdapter ?: return
        if (!adapter.isEnabled || !hasConnectPermission()) return
        val lastAddress = prefs.getString(KEY_LAST_ADDRESS, null) ?: return
        val bonded = adapter.bondedDevices?.firstOrNull { it.address == lastAddress } ?: return
        userRequestedDisconnect = false
        connectToDevice(bonded, autoConnect = true)
    }

    @SuppressLint("MissingPermission")
    private fun startBleScan() {
        val adapter = bluetoothAdapter ?: return
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            updateStatus("BLE scanner unavailable")
            return
        }
        if (isScanning) return

        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(PassportProtocol.SERVICE_UUID))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        isScanning = true
        _uiState.update {
            it.copy(
                connectionState = ConnectionState.SCANNING,
                statusMessage = "Scanning for AI Passport…"
            )
        }
        updateForegroundNotification()

        runCatching {
            scanner.startScan(listOf(filter), settings, scanCallback)
        }.onFailure { err ->
            isScanning = false
            Log.e(TAG, "Failed to start BLE scan", err)
            _uiState.update {
                it.copy(
                    connectionState = ConnectionState.DISCONNECTED,
                    statusMessage = "Scan failed: ${err.message}"
                )
            }
            updateForegroundNotification()
            return
        }

        scanTimeoutJob?.cancel()
        scanTimeoutJob = serviceScope.launch {
            delay(SCAN_TIMEOUT_MS)
            if (isScanning) {
                stopScan()
                if (_uiState.value.connectionState == ConnectionState.SCANNING) {
                    _uiState.update {
                        it.copy(
                            connectionState = ConnectionState.DISCONNECTED,
                            statusMessage = "No AI Passport found. Tap Scan to retry."
                        )
                    }
                    updateForegroundNotification()
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopScan() {
        scanTimeoutJob?.cancel()
        scanTimeoutJob = null
        if (!isScanning) return
        isScanning = false
        if (hasScanPermission()) {
            runCatching { bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback) }
        }
    }

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device ?: return
            stopScan()
            connectToDevice(device, autoConnect = false)
        }

        override fun onScanFailed(errorCode: Int) {
            isScanning = false
            _uiState.update {
                it.copy(
                    connectionState = ConnectionState.DISCONNECTED,
                    statusMessage = "BLE scan error ($errorCode)"
                )
            }
            updateForegroundNotification()
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectToDevice(device: BluetoothDevice, autoConnect: Boolean) {
        if (!hasConnectPermission()) {
            updateStatus("BLUETOOTH_CONNECT permission required")
            return
        }
        stopScan()

        bluetoothGatt?.let { existing ->
            runCatching {
                existing.disconnect()
                existing.close()
            }
        }

        val name = device.name ?: "AI Passport"
        val bonded = device.bondState == BluetoothDevice.BOND_BONDED
        prefs.edit().putString(KEY_LAST_ADDRESS, device.address).apply()

        _uiState.update {
            it.copy(
                connectionState = ConnectionState.CONNECTING,
                deviceName = name,
                deviceAddress = device.address,
                isBonded = bonded,
                statusMessage = if (autoConnect) "Waiting for $name…" else "Connecting to $name…"
            )
        }
        updateForegroundNotification()

        bluetoothGatt = device.connectGatt(
            this,
            autoConnect,
            gattCallback,
            BluetoothDevice.TRANSPORT_LE
        )
    }

    private val gattCallback = object : BluetoothGattCallback() {

        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                reconnectJob?.cancel()
                val bonded = gatt.device.bondState == BluetoothDevice.BOND_BONDED
                _uiState.update {
                    it.copy(
                        connectionState = ConnectionState.CONNECTING,
                        deviceName = gatt.device.name ?: it.deviceName ?: "AI Passport",
                        deviceAddress = gatt.device.address,
                        isBonded = bonded,
                        statusMessage = "Negotiating MTU & channels…"
                    )
                }
                updateForegroundNotification()

                gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                if (!gatt.requestMtu(PassportProtocol.TARGET_MTU)) {
                    gatt.discoverServices()
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                Log.w(TAG, "GATT disconnected (status=$status, userInitiated=$userRequestedDisconnect)")
                val disconnectedDevice = gatt.device
                runCatching { gatt.close() }
                if (bluetoothGatt == gatt) {
                    bluetoothGatt = null
                }
                controlRxChar = null
                controlTxChar = null
                audioTxChar = null
                lineAccumulator.reset()

                // Safely finalize any in-progress recording so the WAV header is always valid!
                finalizeActiveRecording(sendAck = false, reason = "ble_disconnect")

                _uiState.update {
                    it.copy(
                        connectionState = ConnectionState.DISCONNECTED,
                        isSecured = false,
                        recordingPhase = RecordingPhase.IDLE,
                        activeSessionId = null,
                        statusMessage = if (userRequestedDisconnect) {
                            "Disconnected"
                        } else {
                            "Disconnected (auto-reconnecting…)"
                        }
                    )
                }
                updateForegroundNotification()

                if (!userRequestedDisconnect && disconnectedDevice.bondState == BluetoothDevice.BOND_BONDED) {
                    scheduleAutoReconnect(disconnectedDevice)
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            Log.i(TAG, "MTU changed: mtu=$mtu status=$status")
            _uiState.update { it.copy(negotiatedMtu = mtu) }
            gatt.discoverServices()
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.e(TAG, "Service discovery failed: status=$status")
                updateStatus("Service discovery failed ($status)")
                return
            }

            val service = gatt.getService(PassportProtocol.SERVICE_UUID)
            if (service == null) {
                Log.e(TAG, "Passport service UUID not found on device")
                updateStatus("Passport BLE service not found")
                return
            }

            controlRxChar = service.getCharacteristic(PassportProtocol.CONTROL_RX_UUID)
            controlTxChar = service.getCharacteristic(PassportProtocol.CONTROL_TX_UUID)
            audioTxChar = service.getCharacteristic(PassportProtocol.AUDIO_TX_UUID)
            audioRxChar = service.getCharacteristic(PassportProtocol.AUDIO_RX_UUID)

            val ctrlTx = controlTxChar
            if (ctrlTx == null) {
                updateStatus("Missing Control TX characteristic")
                return
            }

            // Step 1 of sequential CCCD subscription: Control TX first
            enableNotifications(gatt, ctrlTx)
        }

        @SuppressLint("MissingPermission")
        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.e(TAG, "CCCD write failed for ${descriptor.characteristic.uuid}: status=$status")
                if (status == BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION ||
                    status == BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION ||
                    status == 137
                ) {
                    pendingSubscribeAfterBond = true
                    updateStatus("Pairing required — confirm 6-digit passkey")
                    if (gatt.device.bondState == BluetoothDevice.BOND_NONE) {
                        runCatching { gatt.device.createBond() }
                    } else if (gatt.device.bondState == BluetoothDevice.BOND_BONDED) {
                        // Already bonded; link encryption may still be completing asynchronously.
                        scheduleChannelSubscribeRetry(gatt, delayMs = 600L)
                    }
                } else {
                    updateStatus("Channel subscribe failed ($status)")
                }
                return
            }
            pendingSubscribeAfterBond = false

            when (descriptor.characteristic.uuid) {
                PassportProtocol.CONTROL_TX_UUID -> {
                    // Step 2 of sequential CCCD subscription: Audio Stream TX next
                    val audTx = audioTxChar
                    if (audTx != null) {
                        enableNotifications(gatt, audTx)
                    } else {
                        onAllChannelsReady(gatt)
                    }
                }

                PassportProtocol.AUDIO_TX_UUID -> {
                    onAllChannelsReady(gatt)
                }
            }
        }

        // Android 13+ (API 33+) callback
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleCharacteristicNotification(characteristic.uuid, value)
        }

        // Legacy API 26–32 callback
        @Suppress("DEPRECATION")
        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                val value = characteristic.value ?: return
                handleCharacteristicNotification(characteristic.uuid, value.copyOf())
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun onAllChannelsReady(gatt: BluetoothGatt) {
        // Request 2M PHY for higher throughput and lower radio airtime when supported.
        if (bluetoothAdapter?.isLe2MPhySupported == true) {
            runCatching {
                gatt.setPreferredPhy(
                    BluetoothDevice.PHY_LE_2M_MASK,
                    BluetoothDevice.PHY_LE_2M_MASK,
                    BluetoothDevice.PHY_OPTION_NO_PREFERRED
                )
            }
        }

        val bonded = gatt.device.bondState == BluetoothDevice.BOND_BONDED
        _uiState.update {
            it.copy(
                connectionState = ConnectionState.CONNECTED,
                isBonded = bonded,
                isSecured = bonded,
                statusMessage = "Connected & ready"
            )
        }
        updateForegroundNotification()

        // Send initial wall-clock time sync and declarative button keymap to device.
        sendTimeSync()
        syncKeymapToDevice()

        // If already connected to 'coast' Wi-Fi, trigger the cheer greeting once.
        val currentSsid = readCurrentWifiSsid()
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val activeCaps = cm?.getNetworkCapabilities(cm.activeNetwork)
        val hasWifi = activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        isWifiConnected = hasWifi
        _uiState.update { it.copy(wifiConnected = hasWifi, currentWifiSsid = currentSsid) }
        if (isTargetCheerSsid(currentSsid)) {
            isOnCoastWifi = true
            maybeTriggerCoastCheer(force = false, reason = "Connected to '$TARGET_CHEER_WIFI_SSID'")
        }
    }

    fun sendNoteAckToDevice(
        ok: Boolean,
        title: String,
        body: String,
        durationMs: Int = 5000
    ): Boolean {
        val payload = PassportProtocol.buildNoteAck(
            ok = ok,
            title = title,
            body = body,
            durationMs = durationMs
        )
        return writeControlRx(payload)
    }

    fun syncKeymapToDevice(bindings: Map<KeymapSlot, KeymapBinding>? = null) {
        val map = bindings ?: KeymapStore(applicationContext).current()
        serviceScope.launch(ioDispatcher) {
            delay(180L)
            for ((slot, binding) in map) {
                val payload = PassportProtocol.buildKeymapSet(
                    slotWireId = slot.wireId,
                    kind = binding.kind,
                    param = binding.param,
                    label = binding.label
                )
                writeControlRx(payload)
                delay(45L)
            }
            Log.i(TAG, "Synced ${map.size} declarative keymap slots to device")
        }
    }

    fun pushSingleKeymapSlot(slot: KeymapSlot, binding: KeymapBinding): Boolean {
        val payload = PassportProtocol.buildKeymapSet(
            slotWireId = slot.wireId,
            kind = binding.kind,
            param = binding.param,
            label = binding.label
        )
        return writeControlRx(payload)
    }

    fun resetKeymapOnDevice(): Boolean {
        return writeControlRx(PassportProtocol.buildKeymapReset())
    }

    @SuppressLint("MissingPermission")
    fun streamAudioToDevice(adpcmBytes: ByteArray): Boolean {
        val gatt = bluetoothGatt ?: return false
        val rx = audioRxChar ?: return false
        if (!hasConnectPermission() || adpcmBytes.size < ImaAdpcmDecoder.FRAME_BYTES) return false

        val totalFrames = adpcmBytes.size / ImaAdpcmDecoder.FRAME_BYTES
        speakerStreamJob?.cancel()
        speakerStreamJob = serviceScope.launch(ioDispatcher) {
            Log.i(TAG, "Streaming $totalFrames IMA-ADPCM frames (${adpcmBytes.size} B) to device speaker")
            val prefillFrames = 10
            var steadyStartMs = 0L
            for (i in 0 until totalFrames) {
                if (!isActive) break
                val start = i * ImaAdpcmDecoder.FRAME_BYTES
                val frame = adpcmBytes.copyOfRange(start, start + ImaAdpcmDecoder.FRAME_BYTES)
                val ok = writeAudioRxFrame(gatt, rx, frame)
                if (!ok) {
                    delay(8L)
                    writeAudioRxFrame(gatt, rx, frame)
                }
                // Prefill 10 frames quickly into ESP32-C3's 32-frame jitter buffer (~10-frame cushion),
                // then pace at exact 25.0 ms/frame against a monotonic wall clock so the ring buffer
                // neither overflows on long replies (>2.4s) nor underruns on BLE jitter.
                if (i < prefillFrames) {
                    delay(12L)
                    if (i == prefillFrames - 1) {
                        steadyStartMs = SystemClock.elapsedRealtime()
                    }
                } else {
                    val frameIndexAfterPrefill = (i - prefillFrames + 1).toLong()
                    var targetMs = steadyStartMs + frameIndexAfterPrefill * 25L
                    var waitMs = targetMs - SystemClock.elapsedRealtime()
                    if (waitMs < -150L) {
                        // Re-anchor after an OS stall so we do not burst-overflow the device ring.
                        steadyStartMs = SystemClock.elapsedRealtime() - frameIndexAfterPrefill * 25L
                        waitMs = 0L
                    }
                    if (waitMs > 0L) {
                        delay(waitMs)
                    }
                }
            }
            Log.i(TAG, "Finished streaming $totalFrames audio frames to device speaker")
        }
        return true
    }

    @SuppressLint("MissingPermission")
    private fun writeAudioRxFrame(
        gatt: BluetoothGatt,
        rx: BluetoothGattCharacteristic,
        frame: ByteArray
    ): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeCharacteristic(
                    rx,
                    frame,
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                ) == android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                rx.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                @Suppress("DEPRECATION")
                rx.value = frame
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(rx)
            }
        }.getOrDefault(false)
    }

    fun triggerCheerNow(): Boolean {
        val sent = writeControlRx(PassportProtocol.buildCheerTrigger(5000))
        if (sent) {
            updateStatus("Sent cheer: 爸爸加油!")
        }
        return sent
    }

    fun triggerMuyuWeeklyReport(report: WeeklyMuyuReport): Boolean {
        val payload = PassportProtocol.buildMuyuWeekly(
            total = report.totalCount,
            peakDayEn = report.peakDayEn,
            peakCount = report.peakCount,
            durationMs = 8000
        )
        val sent = writeControlRx(payload)
        if (sent) {
            updateStatus("Sent Weekly Muyu to device (${report.totalCount} taps)")
        }
        return sent
    }

    private fun registerWifiMonitor() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        runCatching {
            cm.registerNetworkCallback(req, wifiNetworkCallback)
            wifiCallbackRegistered = true
        }.onFailure { err ->
            Log.w(TAG, "Unable to register Wi-Fi callback: ${err.message}")
        }
    }

    private fun unregisterWifiMonitor() {
        if (!wifiCallbackRegistered) return
        wifiCallbackRegistered = false
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        runCatching { cm.unregisterNetworkCallback(wifiNetworkCallback) }
    }

    private fun handleWifiDisconnected() {
        val wasConnected = isWifiConnected
        isWifiConnected = false
        isOnCoastWifi = false
        // Reset cooldown on disconnect so reconnecting Wi-Fi immediately triggers the cheer again.
        lastCoastCheerMonoMs = 0L
        _uiState.update { it.copy(wifiConnected = false, currentWifiSsid = null) }
        if (wasConnected) {
            Log.i(TAG, "Wi-Fi disconnected; ready to trigger cheer on reconnect")
        }
    }

    private fun handleWifiConnected(ssid: String?) {
        val wasConnected = isWifiConnected
        isWifiConnected = true
        _uiState.update { it.copy(wifiConnected = true, currentWifiSsid = ssid) }

        val onCoast = isTargetCheerSsid(ssid)
        if (onCoast && !isOnCoastWifi) {
            isOnCoastWifi = true
            Log.i(TAG, "Connected to target Wi-Fi '$ssid'; triggering cheer")
            maybeTriggerCoastCheer(force = false, reason = "Wi-Fi '$ssid' connected")
        } else if (ssid == null && !wasConnected) {
            // HarmonyOS / DroiTong often masks SSID as <unknown ssid>; still honor reconnect transition.
            isOnCoastWifi = true
            Log.i(TAG, "Wi-Fi reconnected (SSID masked by OS/DroiTong); triggering cheer fallback")
            maybeTriggerCoastCheer(force = false, reason = "Wi-Fi reconnected")
        } else if (ssid != null && !onCoast) {
            isOnCoastWifi = false
        }
    }

    private fun maybeTriggerCoastCheer(force: Boolean, reason: String = "Wi-Fi '$TARGET_CHEER_WIFI_SSID'") {
        if (_uiState.value.connectionState != ConnectionState.CONNECTED) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && lastCoastCheerMonoMs != 0L && (now - lastCoastCheerMonoMs) < COAST_CHEER_COOLDOWN_MS) {
            return
        }
        if (writeControlRx(PassportProtocol.buildCheerTrigger(5000))) {
            lastCoastCheerMonoMs = now
            updateStatus("$reason · Sent 爸爸加油!")
        }
    }

    @Suppress("DEPRECATION")
    private fun readCurrentWifiSsid(): String? {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return null
        return runCatching { extractCleanSsid(wm.connectionInfo?.ssid) }.getOrNull()
    }

    private fun extractCleanSsid(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim().removeSurrounding("\"")
        if (trimmed.isBlank() || trimmed.equals("<unknown ssid>", ignoreCase = true)) {
            return null
        }
        return trimmed
    }

    private fun isTargetCheerSsid(ssid: String?): Boolean {
        return TARGET_CHEER_WIFI_SSID.isNotBlank() &&
            ssid != null &&
            ssid.equals(TARGET_CHEER_WIFI_SSID, ignoreCase = true)
    }

    @SuppressLint("MissingPermission")
    private fun enableNotifications(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic
    ) {
        gatt.setCharacteristicNotification(characteristic, true)
        val cccd = characteristic.getDescriptor(PassportProtocol.CCCD_UUID) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
        } else {
            @Suppress("DEPRECATION")
            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION")
            gatt.writeDescriptor(cccd)
        }
    }

    @SuppressLint("MissingPermission")
    private fun writeControlRx(payload: ByteArray): Boolean {
        val gatt = bluetoothGatt ?: return false
        val rx = controlRxChar ?: return false
        if (!hasConnectPermission()) return false

        val writeType = if ((rx.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(rx, payload, writeType) == android.bluetooth.BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            rx.writeType = writeType
            @Suppress("DEPRECATION")
            rx.value = payload
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(rx)
        }
    }

    private fun sendTimeSync() {
        val nowMs = System.currentTimeMillis()
        val epochSec = nowMs / 1000L
        val tzOffsetSec = TimeZone.getDefault().getOffset(nowMs) / 1000
        val bytes = PassportProtocol.buildTimeSync(epochSec, tzOffsetSec)
        writeControlRx(bytes)
    }

    private fun startMondayMuyuWatcher() {
        mondayMuyuJob?.cancel()
        mondayMuyuJob = serviceScope.launch(ioDispatcher) {
            while (isActive) {
                val report = MuyuTracker.checkAndDeliverMondayEasterEgg(
                    applicationContext,
                    forcePreview = false
                )
                if (report != null) {
                    triggerMuyuWeeklyReport(report)
                    MuyuTracker.scheduleNextMondayTenAm(applicationContext)
                }
                delay(60_000L)
            }
        }
    }

    private fun handleCharacteristicNotification(uuid: java.util.UUID, data: ByteArray) {
        when (uuid) {
            PassportProtocol.CONTROL_TX_UUID -> {
                serviceScope.launch(ioDispatcher) {
                    val lines = lineAccumulator.feed(data)
                    for (line in lines) {
                        val msg = PassportProtocol.parseControlLine(line) ?: continue
                        handleControlMessage(msg)
                    }
                }
            }

            PassportProtocol.AUDIO_TX_UUID -> {
                serviceScope.launch(ioDispatcher) {
                    handleAudioPacket(data)
                }
            }
        }
    }

    private fun handleControlMessage(msg: PassportProtocol.ControlMessage) {
        when (msg) {
            is PassportProtocol.ControlMessage.RecStart -> {
                // If an earlier session wasn't closed cleanly, finalize it first.
                if (activeWriter != null) {
                    finalizeActiveRecording(sendAck = false, reason = "superseded")
                }
                startRecordingSession(msg.sessionId, msg.sampleRate, msg.mode)
            }

            is PassportProtocol.ControlMessage.RecPause -> {
                if (_uiState.value.recordingPhase == RecordingPhase.RECORDING) {
                    recordingAccumulatedMs += (android.os.SystemClock.elapsedRealtime() - recordingResumeMonoMs)
                    stopElapsedTimer()
                    _uiState.update {
                        it.copy(
                            recordingPhase = RecordingPhase.PAUSED,
                            elapsedMs = recordingAccumulatedMs,
                            statusMessage = "Recording paused"
                        )
                    }
                    updateForegroundNotification()
                }
            }

            is PassportProtocol.ControlMessage.RecResume -> {
                if (_uiState.value.recordingPhase == RecordingPhase.PAUSED) {
                    recordingResumeMonoMs = android.os.SystemClock.elapsedRealtime()
                    startElapsedTimer()
                    _uiState.update {
                        it.copy(
                            recordingPhase = RecordingPhase.RECORDING,
                            statusMessage = "Recording…"
                        )
                    }
                    updateForegroundNotification()
                }
            }

            is PassportProtocol.ControlMessage.RecMark -> {
                _uiState.update {
                    it.copy(
                        bookmarkCount = it.bookmarkCount + 1,
                        statusMessage = "Bookmark added (#${it.bookmarkCount + 1})"
                    )
                }
            }

            is PassportProtocol.ControlMessage.RecStop -> {
                finalizeActiveRecording(sendAck = true, reason = msg.reason.ifBlank { "normal" })
            }

            is PassportProtocol.ControlMessage.DeviceStatus -> {
                _uiState.update { state ->
                    state.copy(
                        batteryPercent = msg.batteryPercent ?: state.batteryPercent,
                        batteryMv = msg.batteryMv ?: state.batteryMv,
                        deviceName = msg.deviceName ?: state.deviceName,
                        isSecured = msg.secured ?: state.isSecured
                    )
                }
                updateForegroundNotification()
            }

            is PassportProtocol.ControlMessage.MuyuTap -> {
                val todayTotal = MuyuTracker.recordTap(
                    context = applicationContext,
                    delta = msg.delta,
                    deviceTodayCount = msg.todayCount
                )
                Log.i(TAG, "Muyu tap synced: +${msg.delta}, today=$todayTotal")
            }

            is PassportProtocol.ControlMessage.WorkflowTrigger -> {
                Log.i(TAG, "Workflow trigger received from device: ${msg.name}")
                FeishuTaskManager.getInstance(applicationContext).triggerWorkflow(msg.name)
            }

            is PassportProtocol.ControlMessage.Unknown -> {
                Log.d(TAG, "Ignoring unknown control cmd: ${msg.cmd}")
            }
        }
    }

    private fun startRecordingSession(sessionId: Int, sampleRate: Int, mode: String = "meeting") {
        synchronized(writerLock) {
            val stagingFile = repository.createStagingFile(sessionId)
            activeFileName = stagingFile.name
            activeRecordingMode = mode
            activeWriter = StreamingWavWriter(
                outputFile = stagingFile,
                sessionId = sessionId,
                sampleRateHz = sampleRate
            )
            recordingAccumulatedMs = 0L
            recordingResumeMonoMs = android.os.SystemClock.elapsedRealtime()
        }
        acquireWakeLock()
        startElapsedTimer()

        _uiState.update {
            it.copy(
                recordingPhase = RecordingPhase.RECORDING,
                activeSessionId = sessionId,
                elapsedMs = 0L,
                receivedFrames = 0,
                droppedFrames = 0,
                bookmarkCount = 0,
                statusMessage = if (mode == "task") {
                    "语音闪念中（松手/按键结束创建飞书待办）…"
                } else {
                    "Recording session #$sessionId…"
                }
            )
        }
        updateForegroundNotification()
    }

    private fun handleAudioPacket(raw: ByteArray) {
        val frame = ImaAdpcmDecoder.parseFrame(raw) ?: return

        val result = synchronized(writerLock) {
            // Auto-open writer if audio frames arrive before rec/start (defensive recovery).
            if (activeWriter == null) {
                startRecordingSession(frame.sessionId, ImaAdpcmDecoder.SAMPLE_RATE_HZ)
            }
            activeWriter?.writeFrame(frame)
        } ?: return
        if (!result.accepted) return

        _uiState.update {
            it.copy(
                receivedFrames = result.totalReceivedFrames,
                droppedFrames = result.totalDroppedFrames,
                bookmarkCount = if (frame.isBookmark) it.bookmarkCount + 1 else it.bookmarkCount
            )
        }
    }

    private fun finalizeActiveRecording(sendAck: Boolean, reason: String) {
        val (writer, targetName, recMode) = synchronized(writerLock) {
            val w = activeWriter ?: return
            val name = activeFileName ?: w.outputFile.name
            val mode = activeRecordingMode
            activeWriter = null
            activeFileName = null
            activeRecordingMode = "meeting"
            Triple(w, name, mode)
        }
        stopElapsedTimer()
        releaseWakeLock()

        val finalized = writer.finalizeFile()

        var exportOk = false
        var savedName = ""
        var exportedItem: RecordingItem? = null
        var errorMsg = ""

        if (finalized.pcmBytes > 0L) {
            runCatching {
                repository.exportToPublicRecordings(
                    stagingFile = finalized.file,
                    displayName = targetName,
                    durationMs = finalized.durationMs
                )
            }.onSuccess { exported ->
                exportOk = true
                savedName = exported.displayName
                exportedItem = RecordingItem(
                    id = exported.uri.toString(),
                    displayName = exported.displayName,
                    uri = exported.uri,
                    sizeBytes = exported.sizeBytes,
                    durationMs = finalized.durationMs,
                    dateAddedSeconds = System.currentTimeMillis() / 1000L
                )
                if (recMode == "task") {
                    FeishuTaskManager.getInstance(applicationContext).createTaskFromVoice(exportedItem!!)
                } else {
                    FeishuSyncManager.getInstance(applicationContext).autoUploadIfEnabled(exportedItem!!)
                }
            }.onFailure { err ->
                Log.e(TAG, "Failed to export WAV recording", err)
                errorMsg = err.message ?: "export_failed"
            }
        } else {
            runCatching { finalized.file.delete() }
            exportOk = true
            savedName = ""
        }

        if (sendAck) {
            val ack = PassportProtocol.buildRecAck(
                sessionId = finalized.sessionId,
                ok = exportOk,
                rxFrames = finalized.receivedFrames,
                fileName = savedName,
                error = errorMsg
            )
            writeControlRx(ack)
        }

        val queriedList = repository.listRecordings()
        val updatedList = if (exportedItem != null && queriedList.none { it.displayName == exportedItem!!.displayName }) {
            listOf(exportedItem!!) + queriedList
        } else {
            queriedList
        }
        _uiState.update {
            it.copy(
                recordingPhase = RecordingPhase.IDLE,
                activeSessionId = null,
                lastSavedFileName = savedName.ifBlank { it.lastSavedFileName },
                recordings = updatedList,
                statusMessage = when {
                    savedName.isNotBlank() && reason == "ble_disconnect" ->
                        "Saved partial recording $savedName after disconnect"
                    savedName.isNotBlank() ->
                        "Saved $savedName (${finalized.receivedFrames} frames)"
                    errorMsg.isNotBlank() ->
                        "Save failed: $errorMsg"
                    else ->
                        "Recording stopped"
                }
            )
        }
        updateForegroundNotification()
    }

    @SuppressLint("MissingPermission")
    private fun scheduleChannelSubscribeRetry(gatt: BluetoothGatt, delayMs: Long) {
        bondRetryJob?.cancel()
        bondRetryJob = serviceScope.launch {
            delay(delayMs)
            if (bluetoothGatt == gatt) {
                val ctrlTx = controlTxChar
                if (ctrlTx != null) {
                    Log.i(TAG, "Retrying Control TX notification subscription after bond/encryption")
                    enableNotifications(gatt, ctrlTx)
                }
            }
        }
    }

    private fun scheduleAutoReconnect(device: BluetoothDevice) {
        reconnectJob?.cancel()
        reconnectJob = serviceScope.launch {
            delay(RECONNECT_DELAY_MS)
            if (!userRequestedDisconnect && _uiState.value.connectionState == ConnectionState.DISCONNECTED) {
                connectToDevice(device, autoConnect = true)
            }
        }
    }

    private fun startElapsedTimer() {
        timerJob?.cancel()
        timerJob = serviceScope.launch {
            while (isActive) {
                val now = android.os.SystemClock.elapsedRealtime()
                val elapsed = recordingAccumulatedMs + (now - recordingResumeMonoMs)
                _uiState.update { it.copy(elapsedMs = elapsed) }
                updateForegroundNotification()
                delay(500L)
            }
        }
    }

    private fun stopElapsedTimer() {
        timerJob?.cancel()
        timerJob = null
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$TAG:RecordingWakeLock").apply {
            setReferenceCounted(false)
            acquire(WAKELOCK_TIMEOUT_MS)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let {
            if (it.isHeld) runCatching { it.release() }
        }
        wakeLock = null
    }

    private fun ensureForegroundNotification() {
        val notification = buildNotification(_uiState.value)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }.onFailure { err ->
            Log.w(TAG, "Unable to enter foreground service state yet: ${err.message}")
        }
    }

    private fun updateForegroundNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        nm.notify(NOTIFICATION_ID, buildNotification(_uiState.value))
    }

    private fun buildNotification(state: RecorderUiState): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = when (state.recordingPhase) {
            RecordingPhase.RECORDING -> "Recording from ${state.deviceName ?: "AI Passport"}"
            RecordingPhase.PAUSED -> "Recording Paused"
            RecordingPhase.IDLE -> when (state.connectionState) {
                ConnectionState.CONNECTED -> "Connected: ${state.deviceName ?: "AI Passport"}"
                ConnectionState.CONNECTING -> "Connecting to AI Passport…"
                ConnectionState.SCANNING -> "Scanning for AI Passport…"
                ConnectionState.DISCONNECTED -> "AI Passport Disconnected"
            }
        }

        val text = when (state.recordingPhase) {
            RecordingPhase.RECORDING, RecordingPhase.PAUSED -> {
                val secs = state.elapsedMs / 1000L
                val mm = secs / 60L
                val ss = secs % 60L
                String.format(
                    java.util.Locale.US,
                    "%02d:%02d | %d frames (%d dropped)",
                    mm,
                    ss,
                    state.receivedFrames,
                    state.droppedFrames
                )
            }

            RecordingPhase.IDLE -> {
                val batt = state.batteryPercent?.let { " | Battery $it%" } ?: ""
                "${state.statusMessage}$batt"
            }
        }

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pendingIntent)
            .build()
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun updateStatus(message: String) {
        _uiState.update { it.copy(statusMessage = message) }
        updateForegroundNotification()
    }

    private fun hasBlePermissions(): Boolean = hasConnectPermission() && hasScanPermission()

    private fun hasConnectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun hasScanPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    companion object {
        private const val TAG = "RecorderBleService"
        private const val PREFS_NAME = "passport_ble_prefs"
        private const val KEY_LAST_ADDRESS = "last_device_address"
        private const val NOTIFICATION_CHANNEL_ID = "passport_ble_recorder"
        private const val NOTIFICATION_ID = 1001
        private const val SCAN_TIMEOUT_MS = 15_000L
        private const val RECONNECT_DELAY_MS = 3_000L
        private const val COAST_CHEER_COOLDOWN_MS = 5_000L
        private val TARGET_CHEER_WIFI_SSID: String = BuildConfig.WIFI_CHEER_SSID
        private const val WAKELOCK_TIMEOUT_MS = 2 * 60 * 60 * 1000L // 2 hours safety cap

        const val ACTION_SCAN_AND_CONNECT = "com.folotoy.passportrecorder.ACTION_SCAN_AND_CONNECT"
        const val ACTION_DISCONNECT = "com.folotoy.passportrecorder.ACTION_DISCONNECT"
        const val ACTION_REFRESH_RECORDINGS = "com.folotoy.passportrecorder.ACTION_REFRESH_RECORDINGS"

        private val _uiState = MutableStateFlow(RecorderUiState())
        val uiState: StateFlow<RecorderUiState> = _uiState.asStateFlow()

        @Volatile
        private var activeInstance: RecorderBleService? = null

        fun pushNoteAckToDevice(ok: Boolean, title: String, body: String, durationMs: Int = 5000): Boolean {
            return activeInstance?.sendNoteAckToDevice(ok, title, body, durationMs) == true
        }

        fun pushAudioToDevice(adpcmBytes: ByteArray): Boolean {
            return activeInstance?.streamAudioToDevice(adpcmBytes) == true
        }
    }
}
