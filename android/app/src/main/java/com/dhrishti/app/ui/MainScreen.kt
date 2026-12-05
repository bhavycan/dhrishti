package com.dhrishti.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dhrishti.app.CameraStatus
import com.dhrishti.app.R
import com.dhrishti.app.UiState
import com.dhrishti.app.ble.GroundStatus
import com.dhrishti.app.ble.LinkState
import com.dhrishti.app.ble.Posture
import com.dhrishti.app.ble.SensorPacket

private val StartGreen = Color(0xFF1B5E20)
private val StopRed = Color(0xFFB71C1C)

@Composable
fun DhrishtiTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme(background = Color.Black), content = content)
}

/**
 * One screen: a big start/stop surface (double-tap anywhere; with TalkBack, its
 * normal double-tap-to-activate) and status lines.
 *
 * A single tap does nothing on purpose: the phone sits in a chest mount and
 * stray touches must not stop navigation.
 */
@Composable
fun MainScreen(
    state: UiState,
    onToggle: () -> Unit,
    onDebugViewChange: (Boolean) -> Unit = {},
    onCalibrateGround: () -> Unit = {},
    onObjectNamesChange: (Boolean) -> Unit = {},
    onStairsDetectionChange: (Boolean) -> Unit = {},
    debugContent: @Composable () -> Unit = {},
) {
    val toggleLabel = stringResource(if (state.running) R.string.cd_stop else R.string.cd_start)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .safeDrawingPadding()
            .pointerInput(Unit) { detectTapGestures(onDoubleTap = { onToggle() }) }
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (state.running && state.debugView) debugContent()

        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(24.dp))
                .background(if (state.running) StopRed else StartGreen)
                .semantics {
                    role = Role.Button
                    contentDescription = toggleLabel
                    onClick(label = toggleLabel) { onToggle(); true }
                },
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = stringResource(if (state.running) R.string.button_stop else R.string.button_start),
                    color = Color.White,
                    fontSize = 72.sp,
                    fontWeight = FontWeight.Bold,
                )
                Text(stringResource(R.string.button_hint), color = Color.White.copy(alpha = 0.8f), fontSize = 18.sp)
            }
        }

        StatusLines(state)

        // Always enabled: if calibration can't run now, the app says why (spoken).
        OutlinedButton(onClick = onCalibrateGround, modifier = Modifier.fillMaxWidth()) {
            Text(
                stringResource(if (state.calibrating) R.string.button_calibrating else R.string.button_calibrate),
                fontSize = 18.sp,
            )
        }

        // Off: only the sensors speak. On: the camera's object names too.
        OutlinedButton(onClick = { onObjectNamesChange(!state.objectNames) }, modifier = Modifier.fillMaxWidth()) {
            Text(
                stringResource(if (state.objectNames) R.string.button_object_names_on else R.string.button_object_names_off),
                fontSize = 18.sp,
            )
        }

        // Off: stairs-up detection (forward sensor rows) doesn't run.
        OutlinedButton(onClick = { onStairsDetectionChange(!state.stairsDetection) }, modifier = Modifier.fillMaxWidth()) {
            Text(
                stringResource(if (state.stairsDetection) R.string.button_stairs_on else R.string.button_stairs_off),
                fontSize = 18.sp,
            )
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.debug_view), color = Color.White, fontSize = 16.sp, modifier = Modifier.weight(1f))
            Switch(checked = state.debugView, onCheckedChange = onDebugViewChange)
        }

        Text(
            text = stringResource(R.string.disclaimer),
            color = Color.White.copy(alpha = 0.7f),
            fontSize = 14.sp,
        )
    }
}

@Composable
private fun StatusLines(state: UiState) {
    val p = state.packet
    val noData = stringResource(R.string.status_no_data)
    val showData = state.running && !state.stale && p != null

    @Composable
    fun mm(v: Int?): String = if (v == null || v <= 0) noData else stringResource(R.string.mm, v)

    val link = when {
        state.versionMismatch -> stringResource(R.string.link_fw_mismatch)
        state.link == LinkState.IDLE -> stringResource(R.string.link_idle)
        state.link == LinkState.NO_PERMISSION -> stringResource(R.string.link_no_permission)
        state.link == LinkState.BLUETOOTH_OFF -> stringResource(R.string.link_bt_off)
        state.link == LinkState.LOCATION_OFF -> stringResource(R.string.link_location_off)
        state.link == LinkState.SCANNING -> stringResource(R.string.link_scanning)
        state.link == LinkState.CONNECTING -> stringResource(R.string.link_connecting)
        state.stale -> stringResource(R.string.link_stale, state.packetAgeMs.toInt())
        else -> stringResource(R.string.link_connected, state.packetsPerSecond, state.packetAgeMs.toInt())
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        StatusText(stringResource(R.string.status_sensor, link), highlight = state.running && state.stale)
        val camera = when (state.camera) {
            CameraStatus.OFF -> stringResource(R.string.camera_off)
            CameraStatus.NO_PERMISSION -> stringResource(R.string.camera_no_permission)
            CameraStatus.STARTING -> stringResource(R.string.camera_starting)
            CameraStatus.STALLED -> stringResource(R.string.camera_stalled)
            CameraStatus.DETECTOR_FAILED -> stringResource(R.string.camera_detector_failed)
            CameraStatus.RUNNING -> stringResource(
                R.string.camera_running, state.cameraFps, state.inferenceMs.toInt(), state.accelerator,
                if (state.frameAgeMs >= 0) "${state.frameAgeMs} ms" else noData,
            )
        }
        StatusText(
            stringResource(R.string.status_camera, camera),
            highlight = state.camera == CameraStatus.STALLED || state.camera == CameraStatus.DETECTOR_FAILED,
        )
        if (showData) {
            StatusText(
                stringResource(
                    R.string.status_forward,
                    mm(p.zoneMm(com.dhrishti.app.ble.Zone.LEFT)),
                    mm(p.zoneMm(com.dhrishti.app.ble.Zone.CENTER)),
                    mm(p.zoneMm(com.dhrishti.app.ble.Zone.RIGHT)),
                ),
            )
            StatusText(
                stringResource(
                    R.string.status_ground,
                    p.groundStatus.name,
                    if (p.downValid) mm(p.groundRawMm) else noData,
                    if (p.downValid) mm(p.groundAvgMm) else noData,
                    mm(state.groundBaselineMm),
                ),
                highlight = p.groundStatus == GroundStatus.DROP || p.groundStatus == GroundStatus.RAISED ||
                    p.groundStatus == GroundStatus.OBSTACLE,
            )
            val extras = buildString {
                if (p.walking) append(stringResource(R.string.status_walking)).append(' ')
                if (p.groundPaused) append(stringResource(R.string.status_paused))
            }
            StatusText(
                stringResource(
                    R.string.status_body,
                    if (p.mpuValid) p.posture.name else noData,
                    p.angleDeg,
                    extras,
                ),
            )
            if (state.stairsDetection) {
                val a = state.stairs
                val verdict = stringResource(if (state.stairsUp) R.string.status_stairs_up else R.string.status_stairs_no)
                val detail = when {
                    !state.profileSupported -> stringResource(R.string.status_stairs_no_profile)
                    a == null -> verdict
                    else -> stringResource(
                        R.string.status_stairs_detail,
                        verdict,
                        a.slopeDeg?.let { "%.0f°".format(it) } ?: noData,
                        a.points,
                    )
                }
                StatusText(stringResource(R.string.status_stairs, detail), highlight = state.stairsUp)
            }
        }
    }
}

@Composable
private fun StatusText(text: String, highlight: Boolean = false) {
    Text(
        text = text,
        color = if (highlight) Color(0xFFFFD54F) else Color.White,
        fontSize = 18.sp,
    )
}

@Preview(widthDp = 360, heightDp = 720)
@Composable
private fun MainScreenPreview() {
    DhrishtiTheme {
        MainScreen(
            UiState(
                running = true,
                link = LinkState.CONNECTED,
                stale = false,
                packet = SensorPacket(
                    seq = 1, fwdValid = true, downValid = true, mpuValid = true,
                    groundPaused = false, walking = true, groundStatus = GroundStatus.NORMAL,
                    leftMm = 0, centerMm = 1234, rightMm = 640, groundRawMm = 1602, groundAvgMm = 1598,
                    posture = Posture.STANDING, fwdAgeMs = 30, angleDeg = 3.4f, espMillis = 0,
                ),
                packetAgeMs = 32,
                packetsPerSecond = 20,
            ),
            onToggle = {},
        )
    }
}
