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
                val characteristic = g.getService(SERVICE_UUID)?.getCharacteristic(SENSOR_CHAR_UUID)
                if (status != BluetoothGatt.GATT_SUCCESS || characteristic == null) {
                    onLinkLost("sensor characteristic not found (status=$status)")
                    return@post
                }
                enableNotifications(g, characteristic)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            handler.post {
                if (g != gatt || descriptor.uuid != CCCD_UUID) return@post
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    Log.i("BLE notifications enabled")
                    reconnectAttempt = 0
                    setLink(LinkState.CONNECTED)
                } else {
                    onLinkLost("CCCD write failed: $status")
                }
            }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            onPacketBytes(value)
        }

        @Deprecated("Used on Android 12 and below")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                onPacketBytes(characteristic.value ?: return)
            }
        }
    }

    private fun enableNotifications(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        g.setCharacteristicNotification(characteristic, true)
        val cccd = characteristic.getDescriptor(CCCD_UUID)
        if (cccd == null) {
            onLinkLost("CCCD missing")
            return
        }
        val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(cccd, value) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            cccd.value = value
            @Suppress("DEPRECATION")
            g.writeDescriptor(cccd)
        }
        if (!ok) onLinkLost("CCCD write could not start")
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
