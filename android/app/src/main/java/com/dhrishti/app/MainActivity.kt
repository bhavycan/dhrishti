package com.dhrishti.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.camera.view.PreviewView
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dhrishti.app.ble.BleSensorClient
import com.dhrishti.app.detect.CameraPipeline
import com.dhrishti.app.detect.DetectionFrame
import com.dhrishti.app.ui.DebugOverlay
import com.dhrishti.app.ui.DhrishtiTheme
import com.dhrishti.app.ui.MainScreen

class MainActivity : ComponentActivity() {

    private val vm: MainViewModel by viewModels()

    private val previewView by lazy {
        PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FIT_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }

    private lateinit var camera: CameraPipeline

    private fun cameraGranted() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        camera = CameraPipeline(applicationContext, object : CameraPipeline.Listener {
            override fun onFrame(frame: DetectionFrame) = vm.onFrame(frame)
            override fun onDetectorReady(accelerator: String, inputSize: Int) = vm.onDetectorReady(accelerator, inputSize)
            override fun onDetectorFailed(reason: String) = vm.onDetectorFailed(reason)
            override fun onCameraFov(hfovDeg: Double, vfovDeg: Double) = vm.onCameraFov(hfovDeg, vfovDeg)
        })

        setContent {
            val state by vm.ui.collectAsStateWithLifecycle()
            val overlay by vm.overlay.collectAsStateWithLifecycle()

            val permissionLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestMultiplePermissions()
            ) { result ->
                val bleOk = BleSensorClient.requiredPermissions().all { result[it] ?: vm.hasBluetoothPermissions() }
                if (!bleOk) {
                    Log.w("Bluetooth permission denied: $result")
                    vm.onBluetoothPermissionDenied()
                }
                // Start either way: camera-only or sensor-only modes still help,
                // and the user is told what is missing.
                vm.start(cameraGranted())
            }

            // Keep the screen on while navigating (the user can dim brightness).
            LaunchedEffect(state.running) {
                if (state.running) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }

            // Camera runs only while navigating; the preview only in debug view.
            LaunchedEffect(state.running, state.debugView, state.camera == CameraStatus.NO_PERMISSION) {
                if (state.running && cameraGranted()) {
                    camera.bind(this@MainActivity, if (state.debugView) previewView else null)
                } else {
                    camera.unbind()
                }
            }

            DhrishtiTheme {
                MainScreen(
                    state = state,
                    onToggle = {
                        if (state.running) {
                            vm.stop()
                        } else {
                            val missing = (BleSensorClient.requiredPermissions() + Manifest.permission.CAMERA).filter {
                                ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
                            }
                            if (missing.isEmpty()) vm.start(cameraGranted = true)
                            else permissionLauncher.launch(missing.toTypedArray())
                        }
                    },
                    onDebugViewChange = vm::setDebugView,
                    onCalibrateGround = vm::calibrateGround,
                    onObjectNamesChange = vm::setObjectNames,
                    onStairsDetectionChange = vm::setStairsDetection,
                    debugContent = { DebugOverlay(previewView, overlay) },
                )
            }
        }
    }

    override fun onDestroy() {
        camera.shutdown()
        super.onDestroy()
    }
}
