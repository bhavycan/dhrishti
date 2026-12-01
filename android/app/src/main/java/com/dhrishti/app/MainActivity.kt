package com.dhrishti.app

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dhrishti.app.ble.BleSensorClient
import com.dhrishti.app.ui.DhrishtiTheme
import com.dhrishti.app.ui.MainScreen

class MainActivity : ComponentActivity() {

    private val vm: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            val state by vm.ui.collectAsStateWithLifecycle()

            val permissionLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestMultiplePermissions()
            ) { result ->
                if (!result.values.all { it }) {
                    Log.w("Bluetooth permission denied: $result")
                    vm.onBluetoothPermissionDenied()
                }
                // Start either way: without the sensor the app still runs
                // (and tells the user the sensor is not connected).
                vm.start()
            }

            // Keep the screen on while navigating (the user can dim brightness).
            LaunchedEffect(state.running) {
                if (state.running) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }

            DhrishtiTheme {
                MainScreen(
                    state = state,
                    onToggle = {
                        if (!state.running && !vm.hasBluetoothPermissions()) {
                            permissionLauncher.launch(BleSensorClient.requiredPermissions())
                        } else {
                            vm.toggle()
                        }
                    },
                )
            }
        }
    }
}
