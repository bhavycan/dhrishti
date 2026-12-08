package com.dhrishti.app

import android.app.Application
import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.dhrishti.app.alert.AlertScheduler
import com.dhrishti.app.alert.CalibrationFlow
import com.dhrishti.app.alert.ResourcePhrases
import com.dhrishti.app.audio.SpeechEngine
import com.dhrishti.app.audio.ToneEngine
import com.dhrishti.app.audio.ToneTarget
import com.dhrishti.app.ble.BleSensorClient
import com.dhrishti.app.ble.CommandReply
import com.dhrishti.app.ble.GroundStatus
import com.dhrishti.app.ble.LinkAnnouncer
import com.dhrishti.app.ble.LinkState
import com.dhrishti.app.ble.SensorPacket
import com.dhrishti.app.detect.CameraWatchdog
import com.dhrishti.app.detect.DetectionFrame
import com.dhrishti.app.detect.ObjectFilter
import com.dhrishti.app.detect.StabilityTracker
import com.dhrishti.app.fusion.CameraFov
import com.dhrishti.app.fusion.FusedObject
import com.dhrishti.app.fusion.FusionEngine
import com.dhrishti.app.fusion.GroundDistance
import com.dhrishti.app.fusion.PhoneTilt
import com.dhrishti.app.fusion.SensorGeometry
import com.dhrishti.app.stairs.StairAnalysis
import com.dhrishti.app.stairs.StairDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

enum class CameraStatus { OFF, NO_PERMISSION, STARTING, RUNNING, STALLED, DETECTOR_FAILED }

data class UiState(
    val running: Boolean = false,
    val debugView: Boolean = false,
    val link: LinkState = LinkState.IDLE,
    val stale: Boolean = true,
    val versionMismatch: Boolean = false,
    val packet: SensorPacket? = null,
    val packetAgeMs: Long = 0,
    val packetsPerSecond: Int = 0,
    val camera: CameraStatus = CameraStatus.OFF,
    val cameraFps: Int = 0,
    val inferenceMs: Long = 0,
    val accelerator: String = "",
    val frameAgeMs: Long = -1,
    /** The unit's ground baseline, once reported (needs calibration-capable firmware). */
    val groundBaselineMm: Int? = null,
    val calibrating: Boolean = false,
    /** Camera object names are spoken (button); off = sensor output only. */
    val objectNames: Boolean = false,
    /** Stairs-up detection from the forward profile (button); off = not run. */
    val stairsDetection: Boolean = false,
    /** The unit sends the forward profile (newer firmware). */
    val profileSupported: Boolean = false,
    /** Latest frame's stairs analysis, and whether stairs up are confirmed (debug lines). */
    val stairs: StairAnalysis? = null,
    val stairsUp: Boolean = false,
)

/** One analysed frame, for the debug overlay. */
data class OverlayFrame(
    val frame: DetectionFrame,
    val fused: List<FusedObject>,
    val stable: List<FusedObject>,
    val geometry: SensorGeometry,
    val packet: SensorPacket?,
)

/**
 * The navigation loop: sensor packets + camera frames -> fusion -> alert scheduler
 * -> speech + tone. Scheduler state is only touched on the loop coroutine; camera
 * frames are handed over through an AtomicReference (latest wins).
 */
class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val ble = BleSensorClient(app)
    private val speech = SpeechEngine(app)
    private val tone = ToneEngine()
    private val scheduler = AlertScheduler(ResourcePhrases(app))
    private val fusion = FusionEngine(SensorGeometry(CameraFov.DEFAULT_PORTRAIT_HFOV_DEG))
    /** Phone camera tilt for the camera-only distance (fallback where the sensor has none). */
    private val phoneTilt = PhoneTilt(app)
    private val tracker = StabilityTracker() // analysis thread only
    private val linkAnnouncer = LinkAnnouncer()
    private val cameraWatchdog = CameraWatchdog()
    private val announced: Set<String> = loadAnnounceList()
    private val calibration = CalibrationFlow() // loop only
    private val calibrationRequested = AtomicBoolean(false)

    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    private val _overlay = MutableStateFlow<OverlayFrame?>(null)
    val overlay: StateFlow<OverlayFrame?> = _overlay.asStateFlow()

    @Volatile private var running = false
    @Volatile private var objectNames = false
    @Volatile private var stairsDetection = false
    private val stairDetector = StairDetector() // loop only
    private val pendingStable = AtomicReference<Pair<List<FusedObject>, Long>?>(null)

    // Loop-only state.
    private var lastPacketAtMs = -1L
    private var lastProfileAtMs = -1L
    private var stairsUp = false
    private var sensorWasFresh = false
    private var lastSpokenLink: LinkState? = null
    private var versionMismatchSpoken = false
    private var detectorFailedSpoken = false

    // Frame stats (analysis thread).
    private var fpsWindowStart = 0L
    private var fpsCount = 0

    init {
        say(R.string.say_app_started)
        viewModelScope.launch(Dispatchers.Default) {
            var tick = 0
            while (isActive) {
                loop(SystemClock.elapsedRealtime(), refreshUi = tick++ % UI_EVERY_N_TICKS == 0)
                delay(LOOP_MS)
            }
        }
    }

    // ------------------------------------------------------------------ the loop

    private fun loop(now: Long, refreshUi: Boolean) {
        val s = ble.state.value
        val fresh = s.freshPacket(now)

        if (refreshUi) {
            _ui.update {
                it.copy(
                    link = s.link,
                    stale = s.isStale(now),
                    versionMismatch = s.versionMismatch,
                    packet = s.packet,
                    packetAgeMs = if (s.packet == null) 0 else now - s.receivedAtMs,
                    packetsPerSecond = s.packetsPerSecond,
                    groundBaselineMm = s.groundBaselineMm,
                    calibrating = calibration.active,
                    profileSupported = s.profileSupported,
                    stairs = stairDetector.last,
                    stairsUp = stairsUp,
                )
            }
        }
        if (!running) {
            if (calibration.active) calibration.cancel()
            if (calibrationRequested.getAndSet(false)) say(R.string.say_calib_start_nav, flush = true)
            return
        }

        // Sensor -> scheduler + tone.
        if (fresh != null) {
            if (s.receivedAtMs != lastPacketAtMs) {
                lastPacketAtMs = s.receivedAtMs
                scheduler.onPacket(fresh)
                tone.setTarget(ToneTarget.from(fresh))
            }
        } else {
            if (sensorWasFresh) scheduler.onSensorStale()
            tone.setTarget(null)
        }
        sensorWasFresh = fresh != null

        // Forward profile -> stairs up (run only while the stairs detection button is on).
        val profile = if (stairsDetection && fresh != null) s.freshProfile(now) else null
        if (profile == null) {
            stairDetector.reset()
            stairsUp = false
            lastProfileAtMs = -1
        } else if (s.profileAtMs != lastProfileAtMs) {
            lastProfileAtMs = s.profileAtMs
            val up = stairDetector.update(profile)
            if (up != stairsUp) Log.i("Stairs up: $up (${stairDetector.last})")
            stairsUp = up
        }
        scheduler.stairsUpAhead = stairsUp

        // Camera -> scheduler (spoken only while the object names button is on).
        scheduler.objectNamesEnabled = objectNames
        pendingStable.getAndSet(null)?.let { (stable, at) -> scheduler.onObjects(stable, at) }

        // System announcements (P0, interrupt).
        when (linkAnnouncer.update(s.isStale(now), now)) {
            LinkAnnouncer.Event.SENSOR_CONNECTED -> say(R.string.say_sensor_connected, flush = true)
            LinkAnnouncer.Event.SENSOR_DISCONNECTED -> say(R.string.say_sensor_disconnected, flush = true)
            LinkAnnouncer.Event.SENSOR_NOT_CONNECTED -> say(R.string.say_sensor_not_connected, flush = true)
            null -> Unit
        }
        when (cameraWatchdog.update(now)) {
            CameraWatchdog.Event.CAMERA_STOPPED -> {
                Log.w("Camera stalled")
                _ui.update { it.copy(camera = CameraStatus.STALLED) }
                say(R.string.say_camera_stopped, flush = true)
            }
            CameraWatchdog.Event.CAMERA_RECOVERED -> {
                Log.i("Camera recovered")
                _ui.update { it.copy(camera = CameraStatus.RUNNING) }
            }
            null -> Unit
        }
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

        updateCalibration(now, s.isStale(now), s.commandsReady)

        // Alerts. Held back during calibration so its instructions and result are heard.
        if (!calibration.active) {
            scheduler.poll(now, speech.isSpeaking)?.let { u ->
                speech.speak(u.text, u.flush)
                if (u.hazard == GroundStatus.DROP) tone.playHazard()
            }
        }
        tone.ducked = speech.isSpeaking
    }

    // ------------------------------------------------------------------ ground calibration (plan §6.4)

    private fun updateCalibration(now: Long, stale: Boolean, commandsReady: Boolean) {
        if (calibrationRequested.getAndSet(false)) {
            when {
                calibration.active -> Unit // already running
                stale -> say(R.string.say_sensor_not_connected, flush = true)
                !commandsReady -> say(R.string.say_calib_unsupported, flush = true)
                calibration.begin(now) -> {
                    Log.i("Ground calibration requested")
                    say(R.string.say_calib_instruction, flush = true)
                }
            }
        }
        while (true) {
            val reply = ble.pollReply() ?: break
            when (val step = calibration.onReply(reply, now)) {
                null -> Unit
                CalibrationFlow.Step.LeanInstruction -> {
                    Log.i("Ground calibration: stand step OK (${reply.baselineMm} mm), lean step next")
                    say(R.string.say_calib_lean, flush = true)
                }
                is CalibrationFlow.Step.Done -> {
                    val result = step.result
                    Log.i("Ground calibration: ${result.outcome}, baseline ${result.baselineMm} mm")
                    say(
                        when (result.outcome) {
                            CalibrationFlow.Outcome.OK,
                            CalibrationFlow.Outcome.OK_STANDING_ONLY -> R.string.say_calib_done
                            CalibrationFlow.Outcome.OK_FALLBACK -> R.string.say_calib_done_fallback
                            CalibrationFlow.Outcome.NOT_STILL -> R.string.say_calib_not_still
                            CalibrationFlow.Outcome.NO_GROUND -> R.string.say_calib_no_ground
                            CalibrationFlow.Outcome.UNSTABLE -> R.string.say_calib_unstable
                            CalibrationFlow.Outcome.OUT_OF_RANGE -> R.string.say_calib_out_of_range
                            CalibrationFlow.Outcome.UNSUPPORTED -> R.string.say_calib_unsupported
                            CalibrationFlow.Outcome.LEAN_FAILED -> R.string.say_calib_lean_failed
                        },
                        flush = true,
                    )
                }
            }
        }
        when (calibration.tick(now, speech.isSpeaking)) {
            CalibrationFlow.Action.SEND_STAND -> ble.sendCommand(CommandReply.Command.CALIBRATE_GROUND)
            CalibrationFlow.Action.SEND_LEAN -> ble.sendCommand(CommandReply.Command.CALIBRATE_LEAN)
            CalibrationFlow.Action.TIMED_OUT -> {
                Log.w("Ground calibration: no reply")
                say(R.string.say_calib_no_reply, flush = true)
            }
            CalibrationFlow.Action.NONE -> Unit
        }
    }

    /** "Calibrate ground" button (any thread); handled on the loop. */
    fun calibrateGround() {
        calibrationRequested.set(true)
    }

    // ------------------------------------------------------------------ camera callbacks (analysis thread)

    fun onFrame(frame: DetectionFrame) {
        val now = SystemClock.elapsedRealtime()
        cameraWatchdog.onFrame(now)

        val packet = ble.state.value.freshPacket(now)
        val fused = fusion.fuse(frame.detections, frame.width, frame.height, packet, phoneTilt.pitchDownDeg(now))
        val stable = tracker.update(fused.filter { it.label in announced })
        pendingStable.set(stable to frame.capturedAtMs)

        if (now - fpsWindowStart >= 1_000) {
            val fps = fpsCount
            fpsCount = 0
            fpsWindowStart = now
            _ui.update { it.copy(cameraFps = fps) }
        }
        fpsCount++
        _ui.update {
            it.copy(
                inferenceMs = frame.inferenceMs,
                frameAgeMs = frame.frameAgeMs,
                camera = if (it.camera == CameraStatus.STARTING) CameraStatus.RUNNING else it.camera,
            )
        }
        if (frame.inferenceMs > INFERENCE_TARGET_MS) Log.d("inference ${frame.inferenceMs} ms > target $INFERENCE_TARGET_MS")
        if (_ui.value.debugView) _overlay.value = OverlayFrame(frame, fused, stable, fusion.geometry, packet)
    }

    fun onDetectorReady(accelerator: String, inputSize: Int) {
        Log.i("Detector ready: $accelerator, $inputSize px")
        _ui.update { it.copy(accelerator = accelerator) }
    }

    fun onDetectorFailed(reason: String) {
        Log.e("Detector failed: $reason")
        _ui.update { it.copy(camera = CameraStatus.DETECTOR_FAILED) }
        if (!detectorFailedSpoken) {
            detectorFailedSpoken = true
            say(R.string.say_detector_failed, flush = true)
        }
    }

    fun onCameraFov(hfovDeg: Double, vfovDeg: Double) {
        fusion.geometry = SensorGeometry(hfovDeg)
        fusion.ground = GroundDistance(vfovDeg)
    }

    // ------------------------------------------------------------------ controls

    fun toggle(cameraGranted: Boolean) {
        if (running) stop() else start(cameraGranted)
    }

    fun start(cameraGranted: Boolean) {
        if (running) return
        val now = SystemClock.elapsedRealtime()
        lastSpokenLink = null
        versionMismatchSpoken = false
        lastPacketAtMs = -1
        lastProfileAtMs = -1
        stairsUp = false
        stairDetector.reset()
        sensorWasFresh = false
        scheduler.reset()
        tracker.reset()
        pendingStable.set(null)
        linkAnnouncer.start(now)
        if (cameraGranted) cameraWatchdog.start(now) else cameraWatchdog.stop()
        _ui.update {
            it.copy(running = true, camera = if (cameraGranted) CameraStatus.STARTING else CameraStatus.NO_PERMISSION, cameraFps = 0)
        }
        running = true
        say(R.string.say_nav_started, flush = true)
        if (!cameraGranted) say(R.string.say_camera_permission)
        ble.start()
        tone.start()
        phoneTilt.start()
        Log.i("Navigation started (camera=$cameraGranted)")
    }

    fun stop() {
        if (!running) return
        running = false
        linkAnnouncer.stop()
        cameraWatchdog.stop()
        ble.stop()
        tone.stop()
        phoneTilt.stop()
        _ui.update { it.copy(running = false, camera = CameraStatus.OFF, cameraFps = 0) }
        _overlay.value = null
        say(R.string.say_nav_stopped, flush = true)
        Log.i("Navigation stopped")
    }

    /** "Object names" button (any thread): camera names spoken, or sensor output only. */
    fun setObjectNames(on: Boolean) {
        objectNames = on
        _ui.update { it.copy(objectNames = on) }
        say(if (on) R.string.say_object_names_on else R.string.say_object_names_off, flush = true)
        Log.i("Object names ${if (on) "on" else "off"}")
    }

    /** "Stairs detection" button (any thread): run the stairs-up detection, or not. */
    fun setStairsDetection(on: Boolean) {
        stairsDetection = on
        _ui.update { it.copy(stairsDetection = on) }
        say(if (on) R.string.say_stairs_on else R.string.say_stairs_off, flush = true)
        val s = ble.state.value
        if (on && running && s.link == LinkState.CONNECTED && !s.profileSupported) say(R.string.say_stairs_no_firmware)
        Log.i("Stairs detection ${if (on) "on" else "off"}")
    }

    fun setDebugView(on: Boolean) {
        _ui.update { it.copy(debugView = on) }
        if (!on) _overlay.value = null
    }

    fun onBluetoothPermissionDenied() {
        say(R.string.say_bt_permission_why, flush = true)
    }

    fun hasBluetoothPermissions() = ble.hasPermissions()

    private fun say(@StringRes id: Int, flush: Boolean = false) {
        speech.speak(getApplication<Application>().getString(id), flush)
    }

    /** assets/announce.txt (one class per line) overrides the default list, for custom models. */
    private fun loadAnnounceList(): Set<String> = try {
        getApplication<Application>().assets.open(ANNOUNCE_ASSET).bufferedReader().readLines()
            .map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.toSet()
            .also { Log.i("Announce list from $ANNOUNCE_ASSET: ${it.size} classes") }
    } catch (e: java.io.IOException) {
        ObjectFilter.ANNOUNCED
    }

    override fun onCleared() {
        stop()
        speech.shutdown()
    }

    companion object {
        private const val LOOP_MS = 20L
        private const val UI_EVERY_N_TICKS = 5 // 10 Hz status refresh
        private const val INFERENCE_TARGET_MS = 35L
        private const val ANNOUNCE_ASSET = "announce.txt"
    }
}
