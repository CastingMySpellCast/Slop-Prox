package dev.proxmark.pocket

import android.app.Application
import dev.proxmark.pocket.nativebridge.Pm3SessionManager

/**
 * Process-scoped Application holding the active [SessionController] so hardware transports
 * (USB OTG, Bluetooth Classic, BLE, Wi-Fi TCP), long-running RF/flash coroutines, and live
 * terminal output survive Activity recreation and ViewModel lifecycle teardown.
 */
class PocketApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Emulation ends with the process; a notification left over from before must not claim otherwise.
        dev.proxmark.pocket.nfc.HceNotice.cancel(this)
        // before any client runs, so nothing is in use
        dev.proxmark.pocket.plot.clearPictureCaches(this)
        dev.proxmark.pocket.tools.VaultActions.clientDirectory =
            dev.proxmark.pocket.nativebridge.Pm3Resources.pm3Dir(this)
    }

    val sessionController: SessionController by lazy {
        SessionController(applicationContext)
    }

    val sessionManager: Pm3SessionManager
        get() = sessionController.session
}
