package co.naivo.rawbeat.ble

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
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
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import co.naivo.rawbeat.analytics.HrvCalculator
import co.naivo.rawbeat.data.PulseDatabase
import co.naivo.rawbeat.sleep.SleepStagingEngine
import kotlinx.coroutines.flow.MutableStateFlow
import java.time.Instant
import java.util.ArrayDeque
import java.util.UUID

data class RawPacketItem(
    val timestamp: String,
    val charShort: String,
    val typeHex: String,
    val length: Int,
    val crcValid: Boolean,
    val hex: String,
)

data class TelemetryState(
    val status: String = "Disconnected",
    val connected: Boolean = false,
    val recording: Boolean = false,
    val demoMode: Boolean = false,
    val deviceName: String = "--",
    val liveBpm: Int? = null,
    val batteryPct: Int? = null,
    val rmssdMs: Double? = null,
    val sdnnMs: Double? = null,
    val rrLocked: Boolean = false,
    val crcValidCount: Int = 0,
    val totalPackets: Int = 0,
    val recentBpms: List<Int> = emptyList(),
    val recentPackets: List<RawPacketItem> = emptyList(),
    val isSyncing: Boolean = false,
    val syncedCount: Int = 0,
    val lastSyncEpoch: Long? = null,
    val rtcEpoch: Long? = null,
    val rtcStatus: String = "Awaiting RTC",
    val syncLog: List<String> = emptyList(),
    val stressScore: Double = 0.9,
)

object BleStateBus {
    val state = MutableStateFlow(TelemetryState())
}

@SuppressLint("MissingPermission")
class RawBeatBleService : Service() {

    companion object {
        const val ACTION_CONNECT = "co.naivo.rawbeat.ACTION_CONNECT"
        const val ACTION_RECORD_ON = "co.naivo.rawbeat.ACTION_RECORD_ON"
        const val ACTION_RECORD_OFF = "co.naivo.rawbeat.ACTION_RECORD_OFF"
        const val ACTION_HISTORY_SYNC = "co.naivo.rawbeat.ACTION_HISTORY_SYNC"
        const val ACTION_TEST_BUZZ = "co.naivo.rawbeat.ACTION_TEST_BUZZ"
        const val ACTION_DISCONNECT = "co.naivo.rawbeat.ACTION_DISCONNECT"

        val PROPRIETARY_SERVICE: UUID = UUID.fromString("61080001-8D6D-82B8-614A-1C8CB0F8DCC6")
        val CMD_TO_STRAP: UUID = UUID.fromString("61080002-8D6D-82B8-614A-1C8CB0F8DCC6")
        val CMD_FROM_STRAP: UUID = UUID.fromString("61080003-8D6D-82B8-614A-1C8CB0F8DCC6")
        val EVENTS_CHAR: UUID = UUID.fromString("61080004-8D6D-82B8-614A-1C8CB0F8DCC6")
        val DATA_FROM_STRAP: UUID = UUID.fromString("61080005-8D6D-82B8-614A-1C8CB0F8DCC6")
        // 61080007 is intentionally left unsubscribed.
        val BATTERY_SERVICE: UUID = UUID.fromString("0000180F-0000-1000-8000-00805F9B34FB")
        val BATTERY_LEVEL: UUID = UUID.fromString("00002A19-0000-1000-8000-00805F9B34FB")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")

        private const val CHANNEL_ID = "rawbeat_ble"
        private const val NOTIF_ID = 1001
        private const val TAG = "RawBeatBLE"
        private const val PREFS_NAME = "rawbeat_ble_prefs"
        private const val KEY_LAST_MAC = "last_mac_address"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val gattQueue = ArrayDeque<() -> Unit>()
    private var gattBusy = false
    private var gatt: BluetoothGatt? = null
    private var cmdChar: BluetoothGattCharacteristic? = null
    private var batteryChar: BluetoothGattCharacteristic? = null
    private var db: PulseDatabase? = null
    private var sessionId: Long = -1L
    private var cmdSeq = 1
    private var scanTimeoutRunnable: Runnable? = null
    private var reconnectRunnable: Runnable? = null
    private var userRequestedDisconnect = false
    private var reconnectAttempt = 0
    private var passiveReconnectActive = false
    private var lastKnownDevice: BluetoothDevice? = null
    private val maxActiveReconnectAttempts = 5
    private val hrvCalc = HrvCalculator()
    private val pendingHistoryBatch = ArrayList<HistoricalSample>()
    private var rtcCheckedThisConn = false
    private var rtcSyncedThisConn = false
    private var lastHistoryBatchTrimPtr: Long? = null
    private var historyBatchesDrained = 0
    private var btStateReceiverRegistered = false

    private val btStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            when (state) {
                BluetoothAdapter.STATE_OFF, BluetoothAdapter.STATE_TURNING_OFF -> {
                    Log.d(TAG, "Bluetooth adapter turning off/off; cancelling reconnect timers")
                    cancelScanTimeout()
                    cancelReconnect()
                    closeGattSafely()
                    updateState { it.copy(status = "Bluetooth Off — waiting to resume", connected = false, recording = false) }
                }
                BluetoothAdapter.STATE_ON -> {
                    Log.d(TAG, "Bluetooth adapter ON; scheduling auto-reconnect if not manually disconnected")
                    if (!userRequestedDisconnect) {
                        reconnectAttempt = 0
                        passiveReconnectActive = false
                        scheduleReconnect("bt_state_on")
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        db = PulseDatabase(applicationContext)
        ensureChannel()
        if (!btStateReceiverRegistered) {
            registerReceiver(btStateReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
            btStateReceiverRegistered = true
        }
    }

    override fun onDestroy() {
        cancelScanTimeout()
        cancelReconnect()
        if (btStateReceiverRegistered) {
            try {
                unregisterReceiver(btStateReceiver)
            } catch (_: Exception) { }
            btStateReceiverRegistered = false
        }
        closeGattSafely()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat("RawBeat BLE Ready")
        when (intent?.action) {
            ACTION_CONNECT -> {
                userRequestedDisconnect = false
                reconnectAttempt = 0
                passiveReconnectActive = false
                cancelReconnect()
                startScan()
            }
            ACTION_RECORD_ON -> sendToggleHr(true)
            ACTION_RECORD_OFF -> sendToggleHr(false)
            ACTION_HISTORY_SYNC -> sendSafeHistorySync()
            ACTION_TEST_BUZZ -> sendExperimentalBuzz()
            ACTION_DISCONNECT -> disconnectAndStop()
        }
        return START_STICKY
    }

    private fun startForegroundCompat(text: String) {
        val notif = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun ensureChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(CHANNEL_ID, "RawBeat Telemetry", NotificationManager.IMPORTANCE_LOW)
        mgr.createNotificationChannel(ch)
    }

    private fun buildNotification(text: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("RawBeat")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()

    private fun adapter(): BluetoothAdapter? =
        (getSystemService(BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private fun prefs() = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun cancelScanTimeout() {
        scanTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        scanTimeoutRunnable = null
    }

    private fun cancelReconnect() {
        reconnectRunnable?.let { mainHandler.removeCallbacks(it) }
        reconnectRunnable = null
    }

    private fun closeGattSafely() {
        gattBusy = false
        gattQueue.clear()
        val old = gatt
        gatt = null
        try {
            old?.disconnect()
        } catch (_: Exception) { }
        try {
            old?.close()
        } catch (_: Exception) { }
    }

    /**
     * Two-tier reconnect state machine:
     * Tier 1: Active fast retries with exponential backoff (autoConnect=false, TRANSPORT_LE) up to 5 attempts.
     * Tier 2: Passive indefinite background reconnect (autoConnect=true, TRANSPORT_LE) using bonded MAC/device.
     */
    private fun scheduleReconnect(reason: String) {
        if (userRequestedDisconnect) return
        val btAdapter = adapter()
        if (btAdapter == null || !btAdapter.isEnabled) {
            Log.d(TAG, "scheduleReconnect($reason): adapter disabled; waiting for ACTION_STATE_CHANGED")
            updateState { it.copy(status = "Waiting for Bluetooth...", connected = false, recording = false) }
            return
        }
        cancelReconnect()

        val lastMac = prefs().getString(KEY_LAST_MAC, null)
        val device = lastKnownDevice ?: lastMac?.let {
            try {
                btAdapter.getRemoteDevice(it)
            } catch (_: Exception) {
                null
            }
        }

        if (device == null) {
            Log.d(TAG, "scheduleReconnect($reason): no known device/MAC; falling back to scan")
            startScan()
            return
        }

        if (reconnectAttempt < maxActiveReconnectAttempts) {
            reconnectAttempt++
            val delayMs = (1_500L * (1L shl (reconnectAttempt - 1))).coerceAtMost(30_000L)
            Log.d(TAG, "Tier 1 active reconnect #$reconnectAttempt/$maxActiveReconnectAttempts in ${delayMs}ms (reason=$reason, mac=${device.address})")
            updateState {
                it.copy(
                    status = "Reconnecting ($reconnectAttempt/$maxActiveReconnectAttempts) in ${delayMs / 1000}s...",
                    connected = false,
                    recording = false,
                )
            }
            val r = Runnable {
                reconnectRunnable = null
                if (userRequestedDisconnect || BleStateBus.state.value.connected) return@Runnable
                closeGattSafely()
                Log.d(TAG, "Tier 1 connectGatt(autoConnect=false, TRANSPORT_LE) -> ${device.address}")
                gatt = device.connectGatt(this@RawBeatBleService, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            }
            reconnectRunnable = r
            mainHandler.postDelayed(r, delayMs)
        } else {
            passiveReconnectActive = true
            Log.d(TAG, "Tier 2 passive indefinite reconnect (autoConnect=true, TRANSPORT_LE) -> ${device.address}")
            updateState {
                it.copy(
                    status = "Out of range • Waiting passively for strap...",
                    connected = false,
                    recording = false,
                )
            }
            closeGattSafely()
            gatt = device.connectGatt(this@RawBeatBleService, true, gattCallback, BluetoothDevice.TRANSPORT_LE)
        }
    }

    private fun startScan() {
        val a = adapter() ?: return updateState { it.copy(status = "Bluetooth unavailable") }
        cancelScanTimeout()
        updateState { it.copy(status = "Scanning (unfiltered BLE)...") }
        val scanner = a.bluetoothLeScanner ?: run {
            Log.d(TAG, "BluetoothLeScanner unavailable")
            updateState { it.copy(status = "BLE scanner unavailable") }
            return
        }
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        val filters = emptyList<ScanFilter>()
        Log.d(TAG, "Starting unfiltered BLE scan (lastMac=${prefs().getString(KEY_LAST_MAC, null)})")
        scanner.startScan(filters, settings, scanCallback)
        val timeout = Runnable {
            scanTimeoutRunnable = null
            try {
                scanner.stopScan(scanCallback)
            } catch (_: Exception) { }
            if (gatt == null && !BleStateBus.state.value.connected) {
                Log.d(TAG, "Scan timeout reached (15s); no matching strap found")
                updateState { it.copy(status = "Scan finished (no matching strap found)") }
            }
        }
        scanTimeoutRunnable = timeout
        mainHandler.postDelayed(timeout, 15_000L)
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (gatt != null) return
            val scanName = result.scanRecord?.deviceName?.trim().orEmpty()
            val devName = result.device.name?.trim().orEmpty()
            val displayName = scanName.ifEmpty { devName }.ifEmpty { "Unknown" }
            val address = result.device.address.orEmpty()
            val serviceUuids = result.scanRecord?.serviceUuids.orEmpty()
            val uuidStrings = serviceUuids.map { it.uuid.toString().uppercase() }

            val matchesServiceUuid = uuidStrings.any {
                it.contains("61080001") || it.contains("61080000")
            }
            val matchesName = devName.uppercase().startsWith("WHOOP") ||
                scanName.uppercase().startsWith("WHOOP")
            val lastMac = prefs().getString(KEY_LAST_MAC, null)
            val matchesLastMac = !lastMac.isNullOrBlank() && lastMac.equals(address, ignoreCase = true)

            if (matchesServiceUuid || matchesName || matchesLastMac) {
                cancelScanTimeout()
                Log.d(
                    TAG,
                    "Match found: name=$displayName address=$address rssi=${result.rssi} serviceUuids=$serviceUuids " +
                        "(byUuid=$matchesServiceUuid, byName=$matchesName, byMac=$matchesLastMac)"
                )
                adapter()?.bluetoothLeScanner?.stopScan(this)
                lastKnownDevice = result.device
                updateState {
                    it.copy(
                        status = "Matched $displayName ($address, ${result.rssi} dBm) • Connecting...",
                        deviceName = displayName,
                    )
                }
                closeGattSafely()
                gatt = result.device.connectGatt(
                    this@RawBeatBleService,
                    false,
                    gattCallback,
                    BluetoothDevice.TRANSPORT_LE,
                )
            }
        }

        override fun onScanFailed(errorCode: Int) {
            cancelScanTimeout()
            Log.d(TAG, "onScanFailed: errorCode=$errorCode")
            updateState { it.copy(status = "Scan failed (code=$errorCode)") }
        }
    }

    private fun enqueueGatt(op: () -> Unit) {
        mainHandler.post {
            gattQueue.addLast(op)
            drainGattQueue()
        }
    }

    private fun drainGattQueue() {
        if (gattBusy) return
        val next = gattQueue.pollFirst() ?: return
        gattBusy = true
        next()
    }

    private fun completeGattOp() {
        mainHandler.post {
            gattBusy = false
            drainGattQueue()
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            Log.d(TAG, "onConnectionStateChange: status=$status newState=$newState device=${g.device.address}")
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                cancelScanTimeout()
                cancelReconnect()
                reconnectAttempt = 0
                passiveReconnectActive = false
                lastKnownDevice = g.device
                prefs().edit().putString(KEY_LAST_MAC, g.device.address).apply()
                hrvCalc.reset()
                rtcCheckedThisConn = false
                rtcSyncedThisConn = false
                pendingHistoryBatch.clear()
                lastHistoryBatchTrimPtr = null
                historyBatchesDrained = 0
                gattBusy = false
                gattQueue.clear()
                updateState { it.copy(status = "Connected • Negotiating MTU...", connected = true) }
                // Strict sequential chain: requestMtu -> discoverServices -> read 2A19 -> CCCD 0003/04/05 -> commands
                enqueueGatt {
                    Log.d(TAG, "Requesting MTU 247")
                    if (!g.requestMtu(247)) {
                        Log.d(TAG, "requestMtu returned false; proceeding to discoverServices")
                        completeGattOp()
                        enqueueGatt {
                            if (!g.discoverServices()) completeGattOp()
                        }
                    }
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                val reason = when (status) {
                    8 -> "link supervision timeout / out of range"
                    19 -> "remote terminated"
                    133 -> "GATT_ERROR (133)"
                    else -> "status=$status"
                }
                Log.d(TAG, "Disconnected ($reason) — closing old BluetoothGatt cleanly")
                gattBusy = false
                gattQueue.clear()
                if (sessionId > 0) {
                    db?.endSession(sessionId, Instant.now().toString(), BleStateBus.state.value.batteryPct)
                    sessionId = -1L
                }
                try {
                    g.close()
                } catch (_: Exception) { }
                if (gatt === g) gatt = null
                updateState { it.copy(status = "Disconnected ($reason)", connected = false, recording = false) }
                if (!userRequestedDisconnect) {
                    scheduleReconnect(reason)
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            Log.d(TAG, "onMtuChanged: mtu=$mtu status=$status")
            completeGattOp()
            enqueueGatt {
                Log.d(TAG, "Starting discoverServices()")
                updateState { it.copy(status = "Discovering GATT services...") }
                if (!g.discoverServices()) {
                    Log.d(TAG, "discoverServices() returned false")
                    completeGattOp()
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            Log.d(TAG, "onServicesDiscovered: status=$status services=${g.services.map { it.uuid }}")
            completeGattOp()
            if (status != BluetoothGatt.GATT_SUCCESS) {
                updateState { it.copy(status = "Service discovery failed (status=$status)") }
                return
            }

            val prop = g.getService(PROPRIETARY_SERVICE)
            cmdChar = prop?.getCharacteristic(CMD_TO_STRAP)
            batteryChar = g.getService(BATTERY_SERVICE)?.getCharacteristic(BATTERY_LEVEL)

            batteryChar?.let { b ->
                enqueueGatt {
                    Log.d(TAG, "Reading battery 2A19")
                    if (!g.readCharacteristic(b)) completeGattOp()
                }
            }

            // Strictly sequential CCCD notifications for 0003, 0004, 0005 (0007 left unsubscribed)
            val notifyChars = listOf(CMD_FROM_STRAP, EVENTS_CHAR, DATA_FROM_STRAP)
                .mapNotNull { prop?.getCharacteristic(it) }
            notifyChars.forEachIndexed { idx, ch ->
                enqueueGatt {
                    Log.d(TAG, "Enabling CCCD notify for ${ch.uuid} (${idx + 1}/${notifyChars.size})")
                    g.setCharacteristicNotification(ch, true)
                    val desc = ch.getDescriptor(CCCD)
                    if (desc != null) {
                        desc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        if (!g.writeDescriptor(desc)) {
                            Log.d(TAG, "writeDescriptor returned false for ${ch.uuid}")
                            completeGattOp()
                        }
                    } else {
                        completeGattOp()
                    }
                }
            }
            if (notifyChars.isNotEmpty()) {
                enqueueGatt {
                    updateState { it.copy(status = "Ready (subscribed 0003/04/05)") }
                    Log.d(TAG, "GATT setup complete; auto-starting TOGGLE_REALTIME_HR ON + 0x16 backfill sync")
                    completeGattOp()
                    sendToggleHr(true)
                    // Backfill missed packets from any walk-away/overnight gap
                    mainHandler.postDelayed({
                        if (BleStateBus.state.value.connected && !BleStateBus.state.value.isSyncing) {
                            sendSafeHistorySync()
                        }
                    }, 1200L)
                }
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            Log.d(TAG, "onDescriptorWrite: char=${descriptor.characteristic?.uuid} status=$status")
            completeGattOp()
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            Log.d(TAG, "onCharacteristicWrite: char=${characteristic.uuid} status=$status")
            completeGattOp()
        }

        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            Log.d(TAG, "onCharacteristicRead: char=${characteristic.uuid} status=$status")
            if (characteristic.uuid == BATTERY_LEVEL) {
                val pct = characteristic.value?.firstOrNull()?.let { it.toInt() and 0xFF }
                if (pct != null) updateState { it.copy(batteryPct = pct) }
            }
            completeGattOp()
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            val bytes = characteristic.value ?: return
            Log.d(TAG, "onCharacteristicChanged: char=${characteristic.uuid} len=${bytes.size}")
            handleIncomingPacket(characteristic.uuid.toString(), bytes)
        }
    }

    private fun handleIncomingPacket(uuid: String, bytes: ByteArray) {
        val nowIso = Instant.now().toString()
        val frame = FrameCodec.validateFrame(bytes)
        val typeHex = frame.packetType?.let { "0x%02X".format(it) } ?: "--"
        val short = if (uuid.length >= 8) uuid.substring(4, 8) else uuid

        if (sessionId > 0) {
            db?.insertRawPacket(sessionId, nowIso, uuid, frame.packetType, bytes.size, frame.crcValid, frame.rawHex)
        }

        val pkt = RawPacketItem(nowIso.take(19).replace("T", " "), short, typeHex, bytes.size, frame.crcValid, frame.rawHex)
        val sample = if (frame.packetType == FrameCodec.TYPE_REALTIME_DATA) {
            FrameCodec.decodeRealtimeData(frame, nowIso)
        } else null

        if (sample != null) {
            // Ensure continuous SQLite storage even if user did not manually toggle Record
            if (sessionId <= 0) {
                sessionId = db?.createSession(
                    nowIso,
                    BleStateBus.state.value.deviceName,
                    BleStateBus.state.value.batteryPct,
                    "android_auto_live",
                ) ?: -1L
            }
            Log.d(
                TAG,
                "RX 0x28 ($short) crc=${frame.crcValid} hrBpm=${sample.bpm} rrIntervals=${sample.rrIntervalsMs} status=[0x%02X,0x%02X]"
                    .format(sample.statusByte22, sample.statusByte23)
            )
            if (sessionId > 0) db?.insertRealtimeSample(sessionId, sample)
            checkRtcGuard(sample.deviceTimestampUtc, "0x28")
            hrvCalc.ingest(System.currentTimeMillis(), sample.rrIntervalsMs)
        } else if (frame.packetType == FrameCodec.TYPE_HISTORICAL) {
            val hist = FrameCodec.decodeHistoricalData(frame, nowIso)
            if (hist != null) {
                checkRtcGuard(hist.deviceTimestampUtc, "0x2F")
                pendingHistoryBatch.add(hist)
                if (pendingHistoryBatch.size >= 40) {
                    flushHistoryBatchSafely()
                }
                Log.d(TAG, "RX 0x2F ($short) seq=${hist.seq} ts=${hist.deviceTimestampUtc} hr=${hist.hrBpm} g=${"%.2f".format(hist.gravityMag)}")
            }
        } else if (frame.packetType == FrameCodec.TYPE_METADATA) {
            val meta = FrameCodec.decodeMetadata(frame)
            if (meta != null) {
                meta.deviceTimestampUtc?.let { checkRtcGuard(it, "0x31") }
                handleMetadataFrame(meta)
            }
        } else {
            Log.d(TAG, "RX $typeHex ($short) len=${bytes.size} crc=${frame.crcValid}")
        }
        val hrv = hrvCalc.compute()

        updateState { cur ->
            val bpms = if (sample != null) (cur.recentBpms + sample.bpm).takeLast(120) else cur.recentBpms
            cur.copy(
                liveBpm = sample?.bpm ?: cur.liveBpm,
                rmssdMs = hrv?.rmssdMs ?: cur.rmssdMs,
                sdnnMs = hrv?.sdnnMs ?: cur.sdnnMs,
                rrLocked = hrv != null,
                crcValidCount = cur.crcValidCount + if (frame.crcValid) 1 else 0,
                totalPackets = cur.totalPackets + 1,
                recentBpms = bpms,
                recentPackets = (listOf(pkt) + cur.recentPackets).take(40),
            )
        }
    }

    private fun checkRtcGuard(deviceEpoch: Long, source: String) {
        if (deviceEpoch <= 0L) return
        val valid = deviceEpoch >= FrameCodec.MIN_VALID_RTC_EPOCH
        if (!rtcCheckedThisConn) {
            rtcCheckedThisConn = true
            Log.d(TAG, "RTC check ($source): deviceEpoch=$deviceEpoch valid=$valid")
        }
        updateState {
            it.copy(
                rtcEpoch = deviceEpoch,
                rtcStatus = if (valid) "RTC Valid ($deviceEpoch)" else "RTC Stale (<2020) • Syncing Clock",
            )
        }
        if (!valid && !rtcSyncedThisConn) {
            rtcSyncedThisConn = true
            val g = gatt ?: return
            val ch = cmdChar ?: return
            val nowSec = System.currentTimeMillis() / 1000L
            val frame = FrameCodec.buildSetClockCommand(cmdSeq++, nowSec)
            appendSyncLog("RTC < 1577836800 detected ($deviceEpoch). Sending SET_CLOCK (0x0A) -> $nowSec")
            enqueueGatt {
                ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                ch.value = frame
                if (!g.writeCharacteristic(ch)) completeGattOp()
            }
        }
    }

    private fun flushHistoryBatchSafely(): Boolean {
        if (pendingHistoryBatch.isEmpty()) return true
        val copy = ArrayList(pendingHistoryBatch)
        return try {
            val inserted = db?.insertHistoricalBatch(copy) ?: 0
            pendingHistoryBatch.clear()
            val total = db?.getHistoricalCount() ?: 0
            appendSyncLog("Committed 0x2F batch: +$inserted new (${copy.size} decoded, $total total)")
            updateState {
                it.copy(
                    syncedCount = it.syncedCount + inserted,
                    lastSyncEpoch = System.currentTimeMillis() / 1000L,
                )
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "SQLite commit FAILED; refusing to send 0x17 trim ACK!", e)
            appendSyncLog("ERROR: SQLite commit failed (${e.message}) — 0x17 trim skipped safely")
            false
        }
    }

    private fun handleMetadataFrame(meta: MetadataFrame) {
        Log.d(TAG, "RX 0x31 subtype=0x%02X kind=${meta.kind} ts=${meta.deviceTimestampUtc} trim=${meta.trimPointer}".format(meta.subtype))
        when (meta.kind) {
            MetadataKind.HISTORY_END -> {
                val committed = flushHistoryBatchSafely()
                val trimPtr = meta.trimPointer
                if (committed && trimPtr != null && trimPtr > 0L && trimPtr != lastHistoryBatchTrimPtr && BleStateBus.state.value.isSyncing) {
                    lastHistoryBatchTrimPtr = trimPtr
                    historyBatchesDrained++
                    val g = gatt ?: return
                    val ch = cmdChar ?: return
                    val ackFrame = FrameCodec.buildHistoricalDataResultCommand(cmdSeq++, trimPtr)
                    appendSyncLog("Batch #$historyBatchesDrained committed -> sending 0x17 ACK (trim=$trimPtr)")
                    enqueueGatt {
                        ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                        ch.value = ackFrame
                        if (!g.writeCharacteristic(ch)) completeGattOp()
                    }
                    // Request next batch after trim ACK
                    val nextReq = FrameCodec.buildSendHistoricalDataZeroTrim(cmdSeq++)
                    enqueueGatt {
                        ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                        ch.value = nextReq
                        if (!g.writeCharacteristic(ch)) completeGattOp()
                    }
                }
            }
            MetadataKind.HISTORY_COMPLETE -> {
                flushHistoryBatchSafely()
                runSleepStagingAfterSync()
                appendSyncLog("HISTORY_COMPLETE reached after $historyBatchesDrained batch(es).")
                updateState {
                    it.copy(
                        isSyncing = false,
                        lastSyncEpoch = System.currentTimeMillis() / 1000L,
                        status = "Sync Complete (${it.syncedCount} rows)",
                    )
                }
            }
            else -> Unit
        }
    }

    private fun runSleepStagingAfterSync() {
        val database = db ?: return
        try {
            val sinceMs = System.currentTimeMillis() - 7L * 86_400_000L
            val pts = database.getRecentCombinedSamples(sinceMs)
            val profile = database.loadUserProfile()
            val sessions = SleepStagingEngine.detectAndStageSessions(pts, profile)
            sessions.forEach { database.upsertSleepSession(it) }
            appendSyncLog("SleepStagingEngine processed ${pts.size} points -> ${sessions.size} sleep episode(s).")
        } catch (e: Exception) {
            Log.w(TAG, "Sleep staging post-sync failed: ${e.message}")
        }
    }

    private fun appendSyncLog(msg: String) {
        val ts = Instant.now().toString().substring(11, 19)
        Log.d(TAG, "SYNC: $msg")
        updateState { cur -> cur.copy(syncLog = (listOf("[$ts] $msg") + cur.syncLog).take(30)) }
    }

    private fun sendToggleHr(enable: Boolean) {
        val g = gatt ?: return
        val ch = cmdChar ?: return
        if (enable && sessionId <= 0) {
            sessionId = db?.createSession(
                Instant.now().toString(),
                BleStateBus.state.value.deviceName,
                BleStateBus.state.value.batteryPct,
                "android_live",
            ) ?: -1L
        }
        val frame = FrameCodec.buildToggleRealtimeHrCommand(cmdSeq++, enable)
        Log.d(TAG, "Queueing TOGGLE_REALTIME_HR enable=$enable to ${ch.uuid}: ${FrameCodec.formatHex(frame)}")
        enqueueGatt {
            ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            ch.value = frame
            Log.d(TAG, "Writing TOGGLE_REALTIME_HR enable=$enable: ${FrameCodec.formatHex(frame)}")
            if (!g.writeCharacteristic(ch)) {
                Log.d(TAG, "writeCharacteristic returned false for TOGGLE_REALTIME_HR enable=$enable")
                completeGattOp()
            }
        }
        if (!enable && sessionId > 0) {
            db?.endSession(sessionId, Instant.now().toString(), BleStateBus.state.value.batteryPct)
            sessionId = -1L
        }
        updateState { it.copy(recording = enable, status = if (enable) "Streaming Live HR" else "Ready") }
    }

    private fun sendSafeHistorySync() {
        val g = gatt ?: return
        val ch = cmdChar ?: return
        pendingHistoryBatch.clear()
        lastHistoryBatchTrimPtr = null
        historyBatchesDrained = 0
        val frame = FrameCodec.buildSendHistoricalDataZeroTrim(cmdSeq++)
        appendSyncLog("Starting multi-batch 0x2F drain -> SEND_HISTORICAL_DATA (0x16)")
        updateState { it.copy(isSyncing = true, status = "Syncing 0x2F history...") }
        enqueueGatt {
            ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            ch.value = frame
            if (!g.writeCharacteristic(ch)) {
                appendSyncLog("ERROR: writeCharacteristic returned false for 0x16")
                completeGattOp()
            }
        }
        // Check RTC if strap hasn't reported one yet after short delay
        mainHandler.postDelayed({
            if (!rtcCheckedThisConn && BleStateBus.state.value.connected) {
                checkRtcGuard(0L, "sync_init")
            }
        }, 2500L)
    }

    private fun sendExperimentalBuzz() {
        val g = gatt ?: return
        val ch = cmdChar ?: return
        val frame = FrameCodec.buildExperimentalBuzzCommand(cmdSeq++)
        appendSyncLog("Sent experimental buzz test (0x4F) via gattQueue")
        enqueueGatt {
            ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            ch.value = frame
            if (!g.writeCharacteristic(ch)) completeGattOp()
        }
    }

    private fun disconnectAndStop() {
        userRequestedDisconnect = true
        cancelScanTimeout()
        cancelReconnect()
        if (BleStateBus.state.value.recording) sendToggleHr(false)
        closeGattSafely()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun updateState(transform: (TelemetryState) -> TelemetryState) {
        BleStateBus.state.value = transform(BleStateBus.state.value)
    }
}
