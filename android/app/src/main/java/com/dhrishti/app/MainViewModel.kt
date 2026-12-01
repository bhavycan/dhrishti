package com.dhrishti.app

import android.app.Application
import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.dhrishti.app.audio.SpeechEngine
import com.dhrishti.app.ble.BleSensorClient
import com.dhrishti.app.ble.LinkAnnouncer
import com.dhrishti.app.ble.LinkState
import com.dhrishti.app.ble.SensorPacket
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class UiState(
    val running: Boolean = false,
    val link: LinkState = LinkState.IDLE,
    val stale: Boolean = true,
    val versionMismatch: Boolean = false,
    val packet: SensorPacket? = null,
    val packetAgeMs: Long = 0,
    val packetsPerSecond: Int = 0,
)

class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val ble = BleSensorClient(app)
    private val speech = SpeechEngine(app)
    private val linkAnnouncer = LinkAnnouncer()

    private val running = MutableStateFlow(false)
    private val now = MutableStateFlow(SystemClock.elapsedRealtime())

    val ui: StateFlow<UiState> = combine(ble.state, running, now) { s, run, t ->
        UiState(
            running = run,
            link = s.link,
            stale = s.isStale(t),
            versionMismatch = s.versionMismatch,
            packet = s.packet,
            packetAgeMs = if (s.packet == null) 0 else t - s.receivedAtMs,
            packetsPerSecond = s.packetsPerSecond,
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, UiState())

    private var lastSpokenLink: LinkState? = null
    private var versionMismatchSpoken = false

    init {
        say(R.string.say_app_started)
        viewModelScope.launch {
            while (true) {
                tick(SystemClock.elapsedRealtime())
                delay(TICK_MS)
            }
        }
    }

    private fun tick(t: Long) {
        now.value = t
        if (!running.value) return
        val s = ble.state.value

        when (linkAnnouncer.update(s.isStale(t), t)) {
            LinkAnnouncer.Event.SENSOR_CONNECTED -> say(R.string.say_sensor_connected, flush = true)
            LinkAnnouncer.Event.SENSOR_DISCONNECTED -> say(R.string.say_sensor_disconnected, flush = true)
            LinkAnnouncer.Event.SENSOR_NOT_CONNECTED -> say(R.string.say_sensor_not_connected, flush = true)
            null -> Unit
        }

        // Tell the user once when something they can fix blocks the link.
        if (s.link != lastSpokenLink) {
            lastSpokenLink = s.link
            when (s.link) {
                LinkState.NO_PERMISSION -> say(R.string.say_bt_permission)
                LinkState.BLUETOOTH_OFF -> say(R.string.say_bt_off)
                LinkState.LOCATION_OFF -> say(R.string.say_location_off)
                else -> Unit
            }
        }

        if (s.versionMismatch && !versionMismatchSpoken) {
            versionMismatchSpoken = true
            say(R.string.say_fw_mismatch, flush = true)
        }
    }

    fun toggle() {
        if (running.value) stop() else start()
    }

    fun start() {
        if (running.value) return
        running.value = true
        lastSpokenLink = null
        versionMismatchSpoken = false
        linkAnnouncer.start(SystemClock.elapsedRealtime())
        say(R.string.say_nav_started, flush = true)
        ble.start()
        Log.i("Navigation started")
    }

    fun stop() {
        if (!running.value) return
        running.value = false
        linkAnnouncer.stop()
        ble.stop()
        say(R.string.say_nav_stopped, flush = true)
        Log.i("Navigation stopped")
    }

    fun onBluetoothPermissionDenied() {
        say(R.string.say_bt_permission_why, flush = true)
    }

    fun hasBluetoothPermissions() = ble.hasPermissions()

    private fun say(@StringRes id: Int, flush: Boolean = false) {
        speech.speak(getApplication<Application>().getString(id), flush)
    }

    override fun onCleared() {
        ble.stop()
        speech.shutdown()
    }

    companion object {
        private const val TICK_MS = 100L
    }
}
