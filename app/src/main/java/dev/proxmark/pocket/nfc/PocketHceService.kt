package dev.proxmark.pocket.nfc

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.app.Service
import android.graphics.drawable.Icon
import android.nfc.cardemulation.HostApduService
import android.os.Bundle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.proxmark.pocket.MainActivity
import dev.proxmark.pocket.R

/**
 * Process-wide live state and pure Type 4 Tag APDU state machine for Android Host Card Emulation (HCE).
 *
 * Emulates an NFC Forum Type 4 Tag (`AID D2760000850101`) serving any user-configured NDEF URL,
 * text, or Wi-Fi credential so tapping the phone against another phone or Proxmark reader transfers
 * the payload with real-time APDU hit telemetry.
 */
object PocketHceEngine {
    private val CC_FILE = byteArrayOf(
        0x00, 0x0F, // CCLEN = 15 bytes
        0x20,       // Mapping version 2.0
        0x00, 0x3B, // MLe (59 bytes max R-APDU data)
        0x00, 0x34, // MLc (52 bytes max C-APDU data)
        0x04, 0x06, // NDEF File Control TLV (T=04, L=06)
        0xE1.toByte(), 0x04, // File ID = E104
        0x04, 0x00, // Max NDEF size = 1024 bytes
        0x00,       // Read access: free
        0xFF.toByte() // Write access: read-only
    )

    private val SW_OK = byteArrayOf(0x90.toByte(), 0x00)
    private val SW_NOT_FOUND = byteArrayOf(0x6A, 0x82.toByte())
    private val SW_WRONG_P1P2 = byteArrayOf(0x6A, 0x86.toByte())
    private val SW_UNSUPPORTED = byteArrayOf(0x6D, 0x00)

    private enum class SelectedFile { NONE, APP, CC, NDEF }

    @Volatile private var selectedFile = SelectedFile.NONE
    @Volatile private var ndefFileBytes: ByteArray = buildNdefFile(
        PhoneNfcProtocol.buildNdefMessageBytes(NdefDraftKind.URL, "https://proxmark.org")
    )

    var active by mutableStateOf(false)
        private set
    var payloadLabel by mutableStateOf("https://proxmark.org")
        private set
    /** What [configureAndStart] was last given, so that the settings sheet opens on it. */
    var kind by mutableStateOf(NdefDraftKind.URL)
        private set
    var primary by mutableStateOf("https://proxmark.org")
        private set
    var secondary by mutableStateOf("")
        private set
    var apduHits by mutableIntStateOf(0)
        private set
    var lastApduSummary by mutableStateOf("")
        private set

    fun configureAndStart(kind: NdefDraftKind, primary: String, secondary: String = "") {
        // A reader would refuse a file longer than the capability container allows.
        if (PhoneNfcProtocol.emulationProblem(kind, primary, secondary) != null) return
        val msg = PhoneNfcProtocol.buildNdefMessageBytes(kind, primary, secondary)
        ndefFileBytes = buildNdefFile(msg)
        this.kind = kind
        this.primary = primary
        this.secondary = secondary
        payloadLabel = if (kind == NdefDraftKind.WIFI) "Wi-Fi: $primary" else primary.trim()
        selectedFile = SelectedFile.NONE
        apduHits = 0
        lastApduSummary = "Waiting for reader tap…"
        active = true
    }

    /** Takes down what was put up to say that emulation is on. */
    @Volatile var onStopped: (() -> Unit)? = null

    fun stop() {
        active = false
        selectedFile = SelectedFile.NONE
        onStopped?.invoke()
    }

    fun resetSelection() {
        selectedFile = SelectedFile.NONE
    }

    private fun buildNdefFile(ndefMsg: ByteArray): ByteArray {
        val len = ndefMsg.size.coerceAtMost(0xFFFF)
        val out = ByteArray(2 + len)
        out[0] = ((len shr 8) and 0xFF).toByte()
        out[1] = (len and 0xFF).toByte()
        System.arraycopy(ndefMsg, 0, out, 2, len)
        return out
    }

    /** Processes an ISO 7816-4 C-APDU from an external NFC reader according to NFC Forum T4T spec. */
    fun processCommandApdu(apdu: ByteArray): ByteArray {
        if (!active || apdu.size < 4) return SW_NOT_FOUND
        val cla = apdu[0].toInt() and 0xFF
        val ins = apdu[1].toInt() and 0xFF
        val p1 = apdu[2].toInt() and 0xFF
        val p2 = apdu[3].toInt() and 0xFF

        apduHits++

        // SELECT (00 A4 ...)
        if (cla == 0x00 && ins == 0xA4) {
            val lc = if (apdu.size >= 5) apdu[4].toInt() and 0xFF else 0
            if (apdu.size < 5 + lc) return SW_NOT_FOUND
            val data = apdu.copyOfRange(5, 5 + lc)
            return when {
                p1 == 0x04 && data.contentEquals(PhoneNfcProtocol.NDEF_T4T_AID) -> {
                    selectedFile = SelectedFile.APP
                    lastApduSummary = "SELECT NDEF T4T App → 9000"
                    SW_OK
                }
                p1 == 0x00 && data.size == 2 && data[0] == 0xE1.toByte() && data[1] == 0x03.toByte() -> {
                    selectedFile = SelectedFile.CC
                    lastApduSummary = "SELECT CC (E103) → 9000"
                    SW_OK
                }
                p1 == 0x00 && data.size == 2 && data[0] == 0xE1.toByte() && data[1] == 0x04.toByte() -> {
                    selectedFile = SelectedFile.NDEF
                    lastApduSummary = "SELECT NDEF (E104) → 9000"
                    SW_OK
                }
                else -> {
                    lastApduSummary = "SELECT ${PhoneNfcProtocol.bytesToCompactHex(data)} → 6A82"
                    SW_NOT_FOUND
                }
            }
        }

        // READ BINARY (00 B0 P1=offHi P2=offLo Le)
        if (cla == 0x00 && ins == 0xB0) {
            val offset = (p1 shl 8) or p2
            val le = if (apdu.size >= 5) {
                val raw = apdu[4].toInt() and 0xFF
                if (raw == 0) 256 else raw
            } else 256

            val backing = when (selectedFile) {
                SelectedFile.CC -> CC_FILE
                SelectedFile.NDEF -> ndefFileBytes
                else -> return SW_NOT_FOUND
            }
            if (offset > backing.size) return SW_WRONG_P1P2
            val count = minOf(le, backing.size - offset)
            val slice = backing.copyOfRange(offset, offset + count)
            lastApduSummary = "READ ${selectedFile.name} @$offset ($count B) → 9000"
            return slice + SW_OK
        }

        lastApduSummary = "APDU ${PhoneNfcProtocol.bytesToSpacedHex(apdu.take(4).toByteArray())} → 6D00"
        return SW_UNSUPPORTED
    }
}

/** Android Host Card Emulation service backed by [PocketHceEngine]. */
class PocketHceService : HostApduService() {
    override fun processCommandApdu(commandApdu: ByteArray?, extras: Bundle?): ByteArray {
        val cmd = commandApdu ?: return byteArrayOf(0x6A, 0x82.toByte())
        return PocketHceEngine.processCommandApdu(cmd)
    }

    override fun onDeactivated(reason: Int) {
        PocketHceEngine.resetSelection()
    }
}

/**
 * The notification that says this phone is emulating a tag, with a one-tap Stop: emulation goes on after the
 * app is left, the lock screen included.
 */
object HceNotice {
    private const val CHANNEL = "hce"
    const val ID = 4711
    /** Whether this process asked for [HceTaskService]. Only then is it asked to stop. */
    private var watching = false

    fun show(context: Context) {
        val app = context.applicationContext
        PocketHceEngine.onStopped = { cancel(app) }
        val manager = app.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Tag emulation", NotificationManager.IMPORTANCE_LOW)
        )
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val stop = PendingIntent.getBroadcast(app, 0, Intent(app, HceStopReceiver::class.java), flags)
        val open = PendingIntent.getActivity(
            app, 0,
            Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            flags
        )
        val notification = Notification.Builder(app, CHANNEL)
            .setSmallIcon(R.drawable.ic_nfc)
            .setContentTitle("This phone is emulating a tag")
            // The payload is left out: it can be a Wi-Fi name, and this shows on the lock screen.
            .setContentText("Readers can read it, also with the phone locked. Closing Pocket ends it.")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(Icon.createWithResource(app, R.drawable.ic_stop), "Stop", stop).build())
            .build()
        runCatching { manager.notify(ID, notification) }
        // Hears of the app being swiped away. Only allowed while the app is in front, which is when it matters.
        runCatching { app.startService(Intent(app, HceTaskService::class.java)) }
            .onSuccess { watching = true }
    }

    fun cancel(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(ID)
        // Every start of the app comes through here, and there is then no service of this process to stop.
        if (watching) {
            watching = false
            runCatching { context.stopService(Intent(context, HceTaskService::class.java)) }
        }
    }
}

/** Ends emulation when the app is swiped away, so that nothing goes on saying it is still on. */
class HceTaskService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    override fun onTaskRemoved(rootIntent: Intent?) {
        PocketHceEngine.stop()
        HceNotice.cancel(this)
        stopSelf()
    }
}

class HceStopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        PocketHceEngine.stop()
        HceNotice.cancel(context)
    }
}
