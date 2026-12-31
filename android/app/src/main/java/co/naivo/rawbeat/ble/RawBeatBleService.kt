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
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import co.naivo.rawbeat.analytics.HrvCalculator
import co.naivo.rawbeat.data.PulseDatabase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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
    private val hrvCalc = HrvCalculator()

    override fun onCreate() {
        super.onCreate()
        db = PulseDatabase(applicationContext)
        ensureChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat("RawBeat BLE Ready")
        when (intent?.action) {
            ACTION_CONNECT -> startScan()
            ACTION_RECORD_ON -> sendToggleHr(true)
            ACTION_RECORD_OFF -> sendToggleHr(false)
            ACTION_HISTORY_SYNC -> sendSafeHistorySync()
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
                updateState {
                    it.copy(
                        status = "Matched $displayName ($address, ${result.rssi} dBm) • Connecting...",
                        deviceName = displayName,
                    )
                }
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
                prefs().edit().putString(KEY_LAST_MAC, g.device.address).apply()
                hrvCalc.reset()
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
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                gattBusy = false
                gattQueue.clear()
                if (sessionId > 0) {
                    db?.endSession(sessionId, Instant.now().toString(), BleStateBus.state.value.batteryPct)
                    sessionId = -1L
                }
                g.close()
                if (gatt === g) gatt = null
                updateState { it.copy(status = "Disconnected (status=$status)", connected = false, recording = false) }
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
                    Log.d(TAG, "GATT setup complete; ready for commands — auto-starting TOGGLE_REALTIME_HR ON")
                    completeGattOp()
                    sendToggleHr(true)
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
            Log.d(
                TAG,
                "RX 0x28 ($short) crc=${frame.crcValid} hrBpm=${sample.bpm} rrIntervals=${sample.rrIntervalsMs} status=[0x%02X,0x%02X]"
                    .format(sample.statusByte22, sample.statusByte23)
            )
            if (sessionId > 0) db?.insertRealtimeSample(sessionId, sample)
            hrvCalc.ingest(System.currentTimeMillis(), sample.rrIntervalsMs)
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
        // Strictly zero-trim 0x16 request; NEVER sends 0x17.
        val frame = FrameCodec.buildSendHistoricalDataZeroTrim(cmdSeq++)
        enqueueGatt {
            ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            ch.value = frame
            g.writeCharacteristic(ch)
        }
        updateState { it.copy(status = "Safe 0x16 history sync requested (zero trim)") }
    }

    private fun disconnectAndStop() {
        cancelScanTimeout()
        if (BleStateBus.state.value.recording) sendToggleHr(false)
        gatt?.disconnect()
        gatt?.close()
        gatt = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun updateState(transform: (TelemetryState) -> TelemetryState) {
        BleStateBus.state.value = transform(BleStateBus.state.value)
    }
}
