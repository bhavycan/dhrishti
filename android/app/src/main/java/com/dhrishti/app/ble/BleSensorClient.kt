package com.dhrishti.app.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.dhrishti.app.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Finds the Dhrishti chest unit over BLE, subscribes to its 20 Hz sensor
 * notifications and publishes the latest packet as [state] (plan §7.2).
 *
 * All connection bookkeeping runs on the main thread ([handler]); packets are
 * published straight from the binder thread for the lowest latency.
 */
@SuppressLint("MissingPermission") // checked in hasPermissions() before any BLE call
class BleSensorClient(context: Context) {

    private val context = context.applicationContext
    private val bluetoothManager = this.context.getSystemService(BluetoothManager::class.java)
    private val handler = Handler(Looper.getMainLooper())

    private val _state = MutableStateFlow(SensorState())
    val state: StateFlow<SensorState> = _state.asStateFlow()

    @Volatile private var running = false
    private var scanning = false
    private var gatt: BluetoothGatt? = null
    /** Command characteristic (ground calibration); null with older firmware. */
    private var commandChar: BluetoothGattCharacteristic? = null
    private var profileChar: BluetoothGattCharacteristic? = null
    private val replies = ConcurrentLinkedQueue<CommandReply>()
    private var rememberedAddress: String? = null
    /** Try a direct connect to [rememberedAddress] before scanning (once per drop). */
    private var tryDirectNext = false
    private var reconnectAttempt = 0

    // Packet rate for the status screen.
    private var rateWindowStartMs = 0L
    private var rateCount = 0

    // ---------------------------------------------------------------------
    // Public API
    // ---------------------------------------------------------------------

    fun start() {
        handler.post {
            if (running) return@post
            running = true
            reconnectAttempt = 0
            tryDirectNext = rememberedAddress != null
            Log.i("BLE start")
            connectOrScan()
        }
    }

    fun stop() {
        handler.post {
            running = false
            handler.removeCallbacksAndMessages(null)
            stopScan()
            closeGatt()
            _state.value = SensorState(link = LinkState.IDLE)
            Log.i("BLE stop")
        }
    }

    /**
     * Sends a command byte to the unit (plan §6.4). Fire-and-forget: the result
     * arrives as a [CommandReply] (see [pollReply]); if the write can't be sent,
     * no reply comes and the caller times out.
     */
    fun sendCommand(command: CommandReply.Command) {
        handler.post {
            val g = gatt
            val c = commandChar
            if (!running || g == null || c == null || !_state.value.commandsReady) {
                Log.w("BLE command $command not sent: commands not ready")
                return@post
            }
            val value = byteArrayOf(command.code)
            val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeCharacteristic(c, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
                    BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                @Suppress("DEPRECATION")
                c.value = value
                @Suppress("DEPRECATION")
                g.writeCharacteristic(c)
            }
            if (ok) Log.i("BLE command $command sent") else Log.w("BLE command $command write could not start")
        }
    }

    /** Next reply notified by the unit, or null. Any thread. */
    fun pollReply(): CommandReply? = replies.poll()

    // ---------------------------------------------------------------------
    // Preconditions
    // ---------------------------------------------------------------------

    fun hasPermissions(): Boolean = requiredPermissions().all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun preconditionFailure(): LinkState? {
        if (!hasPermissions()) return LinkState.NO_PERMISSION
        val adapter = bluetoothManager?.adapter ?: return LinkState.BLUETOOTH_OFF
        if (!adapter.isEnabled) return LinkState.BLUETOOTH_OFF
        // Android 10-11: BLE scans silently return nothing with location services off.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            val lm = context.getSystemService(LocationManager::class.java)
            if (lm != null && !lm.isLocationEnabled) return LinkState.LOCATION_OFF
        }
        return null
    }

    // ---------------------------------------------------------------------
    // Connection state machine (main thread)
    // ---------------------------------------------------------------------

    private fun connectOrScan() {
        if (!running) return
        val failure = preconditionFailure()
        if (failure != null) {
            setLink(failure)
            // Re-check periodically: the user may grant / switch on meanwhile.
            handler.postDelayed(::connectOrScan, PRECONDITION_RECHECK_MS)
            return
        }

        val address = rememberedAddress
        if (address != null && tryDirectNext) {
            tryDirectNext = false
            // Fast path: the unit we were connected to restarts advertising immediately.
            Log.i("BLE direct connect to remembered $address")
            val device = bluetoothManager.adapter.getRemoteDevice(address)
            connect(device)
            // If it isn't there, give up on the direct attempt and scan instead.
            handler.postDelayed(directConnectTimeout, DIRECT_CONNECT_TIMEOUT_MS)
        } else {
            startScan()
        }
    }

    private val directConnectTimeout = Runnable {
        if (running && _state.value.link == LinkState.CONNECTING) {
            Log.w("BLE direct connect timed out, scanning")
            closeGatt()
            startScan()
        }
    }

    private fun scheduleReconnect() {
        if (!running) return
        val delay = (RECONNECT_BASE_MS shl reconnectAttempt.coerceAtMost(4)).coerceAtMost(RECONNECT_MAX_MS)
        reconnectAttempt++
        Log.i("BLE reconnect in $delay ms (attempt $reconnectAttempt)")
        handler.postDelayed(::connectOrScan, delay)
    }

    private fun startScan() {
        if (!running || scanning) return
        val scanner = bluetoothManager.adapter.bluetoothLeScanner
        if (scanner == null) {
            setLink(LinkState.BLUETOOTH_OFF)
            handler.postDelayed(::connectOrScan, PRECONDITION_RECHECK_MS)
            return
        }
        val filters = listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE_UUID)).build())
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        // One long-running filtered scan; restarting scans repeatedly gets throttled
        // by Android (5 starts / 30 s).
        scanner.startScan(filters, settings, scanCallback)
        scanning = true
        handler.postDelayed(scanWatchdog, PRECONDITION_RECHECK_MS)
        setLink(LinkState.SCANNING)
        Log.i("BLE scanning for ${SERVICE_UUID}")
    }

    /**
     * Android stops a scan silently (no callback) when Bluetooth is switched off or
     * the permission is revoked. Notice that and restart once things are back.
     */
    private val scanWatchdog = object : Runnable {
        override fun run() {
            if (!running || !scanning) return
            if (preconditionFailure() != null) {
                scanning = false
                connectOrScan() // reports the failure and re-checks periodically
                return
            }
            handler.postDelayed(this, PRECONDITION_RECHECK_MS)
        }
    }

    private fun stopScan() {
        handler.removeCallbacks(scanWatchdog)
        if (!scanning) return
        scanning = false
        try {
            bluetoothManager.adapter.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (e: IllegalStateException) {
            // Adapter turned off: nothing to stop.
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            handler.post {
                if (!running || !scanning) return@post
                Log.i("BLE found ${result.device.address} rssi=${result.rssi}")
                stopScan()
                connect(result.device)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            handler.post {
                Log.e("BLE scan failed: $errorCode")
                scanning = false
                scheduleReconnect()
            }
        }
    }

    private fun connect(device: BluetoothDevice) {
        closeGatt()
        setLink(LinkState.CONNECTING)
        gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    private fun closeGatt() {
        handler.removeCallbacks(directConnectTimeout)
        gatt?.let {
            try {
                it.disconnect()
                it.close()
            } catch (e: Exception) {
                Log.w("BLE close: $e")
            }
        }
        gatt = null
        commandChar = null
        profileChar = null
        _state.update { it.copy(commandsReady = false, profileSupported = false, profile = null) }
    }

    private fun onLinkLost(reason: String) {
        Log.w("BLE link lost: $reason")
        closeGatt()
        setLink(LinkState.SCANNING)
        scheduleReconnect()
    }

    private fun setLink(link: LinkState) {
        _state.update { it.copy(link = link) }
    }

    // ---------------------------------------------------------------------
    // GATT callbacks (binder thread)
    // ---------------------------------------------------------------------

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            handler.post {
                if (g != gatt) {
                    g.close() // a stale gatt from an earlier attempt
                    return@post
                }
                if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                    handler.removeCallbacks(directConnectTimeout)
                    Log.i("BLE connected to ${g.device.address}")
                    rememberedAddress = g.device.address
                    tryDirectNext = true
                    g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                    if (!g.discoverServices()) onLinkLost("discoverServices() returned false")
                } else {
                    onLinkLost("state=$newState status=$status")
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            handler.post {
                if (g != gatt) return@post
                val service = g.getService(SERVICE_UUID)
                val characteristic = service?.getCharacteristic(SENSOR_CHAR_UUID)
                if (status != BluetoothGatt.GATT_SUCCESS || characteristic == null) {
                    onLinkLost("sensor characteristic not found (status=$status)")
                    return@post
                }
                commandChar = service.getCharacteristic(COMMAND_CHAR_UUID)
                if (commandChar == null) Log.i("BLE: no command characteristic (older firmware), no ground calibration")
                profileChar = service.getCharacteristic(PROFILE_CHAR_UUID)
                if (profileChar == null) Log.i("BLE: no profile characteristic (older firmware), no stairs detection")
                if (!enableNotifications(g, characteristic)) onLinkLost("CCCD write could not start")
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            handler.post {
                if (g != gatt || descriptor.uuid != CCCD_UUID) return@post
                when (descriptor.characteristic.uuid) {
                    SENSOR_CHAR_UUID ->
                        if (status == BluetoothGatt.GATT_SUCCESS) {
                            Log.i("BLE notifications enabled")
                            reconnectAttempt = 0
                            setLink(LinkState.CONNECTED)
                            // Next GATT operation only after this one completed:
                            // sensor -> command -> profile CCCD -> REPORT_BASELINE.
                            val c = commandChar
                            if (c != null) {
                                if (!enableNotifications(g, c)) Log.w("BLE command CCCD write could not start")
                            } else {
                                enableProfile(g)
                            }
                        } else {
                            onLinkLost("CCCD write failed: $status")
                        }
                    COMMAND_CHAR_UUID -> {
                        if (status == BluetoothGatt.GATT_SUCCESS) {
                            Log.i("BLE command replies enabled")
                            _state.update { it.copy(commandsReady = true) }
                        } else {
                            // Not fatal: sensing works, only calibration is unavailable.
                            Log.w("BLE command CCCD write failed: $status")
                        }
                        // The baseline request waits until the profile CCCD write is done.
                        if (!enableProfile(g) && _state.value.commandsReady) sendCommand(CommandReply.Command.REPORT_BASELINE)
                    }
                    PROFILE_CHAR_UUID -> {
                        if (status == BluetoothGatt.GATT_SUCCESS) {
                            Log.i("BLE profile notifications enabled")
                            _state.update { it.copy(profileSupported = true) }
                        } else {
                            // Not fatal: only stairs detection is unavailable.
                            Log.w("BLE profile CCCD write failed: $status")
                        }
                        if (_state.value.commandsReady) sendCommand(CommandReply.Command.REPORT_BASELINE)
                    }
                }
            }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            onNotification(characteristic, value)
        }

        @Deprecated("Used on Android 12 and below")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                onNotification(characteristic, characteristic.value ?: return)
            }
        }
    }

    /** Starts the profile CCCD write; false if there is no profile characteristic or it could not start. */
    private fun enableProfile(g: BluetoothGatt): Boolean {
        val p = profileChar ?: return false
        if (enableNotifications(g, p)) return true
        Log.w("BLE profile CCCD write could not start")
        return false
    }

    /** @return false if the CCCD is missing or the write could not start. */
    private fun enableNotifications(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic): Boolean {
        g.setCharacteristicNotification(characteristic, true)
        val cccd = characteristic.getDescriptor(CCCD_UUID) ?: return false
        val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(cccd, value) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            cccd.value = value
            @Suppress("DEPRECATION")
            g.writeDescriptor(cccd)
        }
    }

    private fun onNotification(characteristic: BluetoothGattCharacteristic, value: ByteArray) {
        when (characteristic.uuid) {
            SENSOR_CHAR_UUID -> onPacketBytes(value)
            COMMAND_CHAR_UUID -> onCommandBytes(value)
            PROFILE_CHAR_UUID -> onProfileBytes(value)
        }
    }

    private fun onProfileBytes(bytes: ByteArray) {
        if (!running) return
        val profile = ForwardProfile.parse(bytes)
        if (profile == null) {
            Log.w("Bad profile: ${bytes.size} bytes, version ${bytes.firstOrNull()}")
            return
        }
        _state.update { it.copy(profile = profile, profileAtMs = SystemClock.elapsedRealtime()) }
    }

    private fun onCommandBytes(bytes: ByteArray) {
        if (!running) return
        val reply = CommandReply.parse(bytes)
        if (reply == null) {
            Log.w("Short command reply: ${bytes.size} bytes")
            return
        }
        Log.i("BLE reply: $reply")
        _state.update { it.copy(groundBaselineMm = reply.baselineMm) }
        replies.add(reply)
    }

    private fun onPacketBytes(bytes: ByteArray) {
        if (!running) return
        val now = SystemClock.elapsedRealtime()
        when (val result = SensorPacket.parse(bytes)) {
            is SensorPacket.ParseResult.Ok -> {
                if (now - rateWindowStartMs >= 1_000) {
                    _state.update { it.copy(packetsPerSecond = rateCount) }
                    rateCount = 0
                    rateWindowStartMs = now
                }
                rateCount++
                _state.update {
                    it.copy(
                        // A packet can only arrive on a live link.
                        link = LinkState.CONNECTED,
                        packet = result.packet,
                        receivedAtMs = now,
                        versionMismatch = false,
                    )
                }
            }
            is SensorPacket.ParseResult.VersionMismatch -> {
                Log.w("Firmware version mismatch: packet v${result.version}, app expects v${SensorPacket.VERSION}")
                _state.update { it.copy(versionMismatch = true) }
            }
            is SensorPacket.ParseResult.TooShort -> Log.w("Short packet: ${result.size} bytes")
        }
    }

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("8f1c0001-6b3a-4d2e-9a11-3c5e7a9b0000")
        val SENSOR_CHAR_UUID: UUID = UUID.fromString("8f1c0002-6b3a-4d2e-9a11-3c5e7a9b0000")
        val COMMAND_CHAR_UUID: UUID = UUID.fromString("8f1c0003-6b3a-4d2e-9a11-3c5e7a9b0000")
        val PROFILE_CHAR_UUID: UUID = UUID.fromString("8f1c0004-6b3a-4d2e-9a11-3c5e7a9b0000")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        private const val DIRECT_CONNECT_TIMEOUT_MS = 2_500L
        private const val RECONNECT_BASE_MS = 250L
        private const val RECONNECT_MAX_MS = 4_000L
        private const val PRECONDITION_RECHECK_MS = 2_000L

        fun requiredPermissions(): Array<String> =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
            }
    }
}
