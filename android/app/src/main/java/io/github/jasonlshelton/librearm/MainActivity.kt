package io.github.jasonlshelton.librearm

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val model: AppViewModel by viewModels()

    private val bluetoothPermissions =
        if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private var retryAfterGrant = false

    private val requestBluetooth =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            if (hasBluetoothPermissions()) {
                model.permissionMessage = null
                if (retryAfterGrant) model.bp.startConnect() else model.connectOnce()
            } else {
                model.permissionMessage =
                    if (Build.VERSION.SDK_INT >= 31) "LibreArm needs the Nearby devices permission to find the cuff."
                    else "LibreArm needs the Location permission, because this version of Android requires it for Bluetooth scanning."
            }
            requestHealthIfNeeded()
        }

    private val requestHealth =
        registerForActivityResult(PermissionController.createRequestPermissionResultContract()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            LibreArmTheme {
                MainScreen(
                    model = model,
                    onRetry = ::retryConnection,
                    onSaveToHealthChange = {
                        model.changeSaveToHealth(it)
                        if (it) requestHealthIfNeeded()
                    },
                )
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                model.bp.state.map { it.isMeasuring }.distinctUntilChanged().collect { measuring ->
                    if (measuring) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        }

        if (savedInstanceState == null) {
            if (hasBluetoothPermissions()) {
                model.connectOnce()
                requestHealthIfNeeded()
            } else {
                requestBluetooth.launch(bluetoothPermissions)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (hasBluetoothPermissions()) model.bp.refreshBattery()
    }

    private fun retryConnection() {
        if (hasBluetoothPermissions()) {
            model.permissionMessage = null
            model.bp.startConnect()
        } else {
            retryAfterGrant = true
            requestBluetooth.launch(bluetoothPermissions)
        }
    }

    private fun requestHealthIfNeeded() {
        if (!model.saveToHealth || !model.healthStore.isAvailable) return
        lifecycleScope.launch {
            val granted = runCatching { model.healthStore.hasPermissions() }.getOrDefault(true)
            if (!granted) requestHealth.launch(HealthConnectStore.PERMISSIONS)
        }
    }

    private fun hasBluetoothPermissions() = bluetoothPermissions.all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }
}

/** Opened by Health Connect to explain how health data is used. */
class PrivacyActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            LibreArmTheme {
                Scaffold { padding ->
                    Column(Modifier.padding(padding).padding(16.dp)) {
                        Text(
                            "LibreArm writes your blood pressure and heart rate to Health Connect when you save a reading. " +
                                "It doesn't read, share or sell health data, and it has no accounts, servers or tracking. " +
                                "Everything stays on this phone unless another app you allow reads it from Health Connect."
                        )
                    }
                }
            }
        }
    }
}
