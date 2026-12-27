package dev.proxmark.pocket

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {
    private val model: PocketModel by viewModels()
    private val nearby = registerForActivityResult(RequestPermission()) { model.showDevices() }

    private val disconnects = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED -> model.refresh()
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    val peer = model.peer ?: return
                    @Suppress("DEPRECATION")
                    val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                    if (device?.address == peer.address) model.lostConnection()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // These protected broadcasts originate in the platform Bluetooth process.
        ContextCompat.registerReceiver(this, disconnects, IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        }, ContextCompat.RECEIVER_EXPORTED)
        setContent {
            val dark = when (model.theme) {
                Theme.System -> isSystemInDarkTheme()
                Theme.Light -> false
                Theme.Dark -> true
            }
            LaunchedEffect(dark) {
                val bar = if (dark) SystemBarStyle.dark(0) else SystemBarStyle.light(0, 0x22000000)
                enableEdgeToEdge(bar, bar)
            }
            PocketTheme(dark) {
                PocketApp(model,
                    connect = {
                        if (Build.VERSION.SDK_INT >= 31 && !model.permitted()) {
                            nearby.launch(Manifest.permission.BLUETOOTH_CONNECT)
                        } else model.showDevices()
                    },
                    bluetooth = { settings(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) },
                    permissions = { settings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:$packageName"))) },
                    share = { report ->
                        val intent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, report.shareText())
                        }
                        startActivity(Intent.createChooser(intent, "Share diagnostic report"))
                    })
            }
        }
    }

    private fun settings(intent: Intent) {
        try {
            startActivity(intent)
        } catch (_: android.content.ActivityNotFoundException) {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    override fun onResume() {
        super.onResume()
        model.refresh()
    }

    override fun onDestroy() {
        unregisterReceiver(disconnects)
        super.onDestroy()
    }
}
