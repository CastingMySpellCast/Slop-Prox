package dev.proxmark.pocket

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Keeps active Proxmark hardware links (USB OTG, Bluetooth Classic, BLE, TCP) and
 * long-running RF/crypto jobs (`hf mf autopwn`, `hardnested`, `hf 14a sniff`, `pm3_flash`)
 * alive and prevents Doze CPU core throttling while a job is actively executing.
 */
class Pm3ForegroundService : Service() {
    private var cpuWakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_SERVICE -> {
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_CANCEL_COMMAND -> {
                onStopRequested?.invoke()
                return START_NOT_STICKY
            }
        }

        val title = intent?.getStringExtra(EXTRA_TITLE) ?: "Proxmark Pocket active"
        val detail = intent?.getStringExtra(EXTRA_DETAIL) ?: "Reader session running"
        val showStop = intent?.getBooleanExtra(EXTRA_BUSY, false) ?: false
        val preferConnectedDevice = intent?.getBooleanExtra(EXTRA_PREFER_CONNECTED_DEVICE, true) ?: true

        if (showStop) acquireWakeLock() else releaseWakeLock()

        ensureChannel()
        val notification = buildNotification(title, detail, showStop)
        val started = startForegroundSafely(notification, preferConnectedDevice)
        startPending = false
        if (!started) {
            releaseWakeLock()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    // Android 15 gives dataSync six hours a day and crashes an app that does not stop when told
    override fun onTimeout(startId: Int, fgsType: Int) {
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun acquireWakeLock() {
        runCatching {
            val pm = getSystemService(PowerManager::class.java) ?: return
            val wl = cpuWakeLock ?: pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "ProxmarkPocket:ActiveRfCompute"
            ).apply { setReferenceCounted(false) }.also { cpuWakeLock = it }
            if (!wl.isHeld) {
                // 15-minute safety cap ensures WakeLock can never leak indefinitely.
                wl.acquire(15L * 60L * 1000L)
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            cpuWakeLock?.let { if (it.isHeld) it.release() }
        }
    }

    private fun startForegroundSafely(notification: Notification, preferConnectedDevice: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < 34) {
            return runCatching { startForeground(NOTIFICATION_ID, notification) }.isSuccess
        }
        val candidates = if (preferConnectedDevice) {
            intArrayOf(
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            // the other type once dataSync's hours are used up: stopping without startForeground crashes
            intArrayOf(
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        }
        for (fgsType in candidates) {
            val ok = try {
                startForeground(NOTIFICATION_ID, notification, fgsType)
                true
            } catch (_: SecurityException) {
                false
            } catch (_: Throwable) {
                false
            }
            if (ok) return true
        }
        return false
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Active Proxmark Session",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps USB, Bluetooth, BLE, Wi-Fi TCP, and long RF commands running when backgrounded."
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(title: String, detail: String, showStop: Boolean): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val openPending = PendingIntent.getActivity(this, 0, openIntent, piFlags)

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_sensors)
            .setContentTitle(title)
            .setContentText(detail)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .setPriority(NotificationCompat.PRIORITY_LOW)

        if (showStop) {
            val stopIntent = Intent(this, Pm3ForegroundService::class.java).apply {
                action = ACTION_CANCEL_COMMAND
            }
            val stopPending = PendingIntent.getService(this, 1, stopIntent, piFlags)
            builder.addAction(R.drawable.ic_stop, "Stop", stopPending)
        }
        return builder.build()
    }

    companion object {
        private const val CHANNEL_ID = "pm3_active_session"
        private const val NOTIFICATION_ID = 4109
        private const val ACTION_STOP_SERVICE = "dev.proxmark.pocket.action.STOP_FGS"
        private const val ACTION_CANCEL_COMMAND = "dev.proxmark.pocket.action.CANCEL_CMD"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_DETAIL = "detail"
        private const val EXTRA_BUSY = "busy"
        private const val EXTRA_PREFER_CONNECTED_DEVICE = "prefer_connected_device"

        @Volatile
        var onStopRequested: (() -> Unit)? = null

        // asked to start in the foreground and not there yet
        @Volatile
        private var startPending = false

        fun update(
            context: Context,
            title: String,
            detail: String,
            busy: Boolean,
            preferConnectedDevice: Boolean = true
        ) {
            val intent = Intent(context, Pm3ForegroundService::class.java).apply {
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_DETAIL, detail)
                putExtra(EXTRA_BUSY, busy)
                putExtra(EXTRA_PREFER_CONNECTED_DEVICE, preferConnectedDevice)
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
                startPending = true
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, Pm3ForegroundService::class.java).apply {
                action = ACTION_STOP_SERVICE
            }
            runCatching {
                // Android kills an app that stops a service before it called startForeground,
                // so a pending one is told to stop itself once it has.
                if (startPending) context.startService(intent) else context.stopService(intent)
            }
        }
    }
}
