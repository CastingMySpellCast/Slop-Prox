package dev.proxmark.pocket

import android.app.Application
import dev.proxmark.pocket.nativebridge.Pm3SessionManager

/**
 * Process-scoped Application holding the active [Pm3SessionManager] so hardware transports
 * (USB OTG, Bluetooth Classic, BLE, Wi-Fi TCP) and long-running RF/flash commands survive
 * Activity recreation and ViewModel lifecycle teardown.
 */
class PocketApplication : Application() {
    val sessionManager: Pm3SessionManager by lazy {
        Pm3SessionManager(applicationContext)
    }
}
