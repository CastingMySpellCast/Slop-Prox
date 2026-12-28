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
import android.os.Handler
import android.os.IBinder
import android.os.Looper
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
    private val handler = Handler(Looper.getMainLooper())
    private val renewWakeLock = Runnable { acquireWakeLock() }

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
        val busy = intent?.getBooleanExtra(EXTRA_BUSY, false) ?: false
        val showStop = intent?.getBooleanExtra(EXTRA_STOPPABLE, busy) ?: false
        val preferConnectedDevice = intent?.getBooleanExtra(EXTRA_PREFER_CONNECTED_DEVICE, true) ?: true

        if (busy) acquireWakeLock() else releaseWakeLock()

        ensureChannel()
        val notification = buildNotification(title, detail, showStop)
        val started = startForegroundSafely(notification, preferConnectedDevice)
        startPending = false
        if (!started || stopPending) {
            stopPending = false
            releaseWakeLock()
            if (started) stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    // Android 15 limits how long a dataSync service may run in the background each day
    override fun onTimeout(startId: Int, fgsType: Int) {
        dataSyncExhausted = true
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        onBackgroundTimeLimit?.invoke()
    }

    private fun acquireWakeLock() {
        runCatching {
            val pm = getSystemService(PowerManager::class.java) ?: return
            val wl = cpuWakeLock ?: pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "ProxmarkPocket:ActiveRfCompute"
            ).apply { setReferenceCounted(false) }.also { cpuWakeLock = it }
            // The timeout keeps the lock from leaking; renewing it covers jobs that run for hours.
            wl.acquire(WAKE_LOCK_TIMEOUT_MS)
            handler.removeCallbacks(renewWakeLock)
            handler.postDelayed(renewWakeLock, WAKE_LOCK_RENEW_MS)
        }
    }

    private fun releaseWakeLock() {
        handler.removeCallbacks(renewWakeLock)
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
        private const val EXTRA_STOPPABLE = "stoppable"
        private const val EXTRA_PREFER_CONNECTED_DEVICE = "prefer_connected_device"
        private const val WAKE_LOCK_TIMEOUT_MS = 15L * 60L * 1000L
        private const val WAKE_LOCK_RENEW_MS = 10L * 60L * 1000L

        @Volatile
        var onStopRequested: (() -> Unit)? = null

        @Volatile
        var onBackgroundTimeLimit: (() -> Unit)? = null

        // from startForegroundService until the service has answered with startForeground
        @Volatile
        private var startPending = false

        @Volatile
        private var stopPending = false

        @Volatile
        private var dataSyncExhausted = false

        /** Opening the app restores the dataSync allowance. */
        fun onAppForegrounded() {
            dataSyncExhausted = false
        }

        /** [busy] keeps the phone awake; [stoppable] offers Stop in the notification. */
        fun update(
            context: Context,
            title: String,
            detail: String,
            busy: Boolean,
            preferConnectedDevice: Boolean = true,
            stoppable: Boolean = busy
        ) {
            stopPending = false
            // Android would refuse the start, and a refused start crashes the app
            if (dataSyncExhausted && !preferConnectedDevice) return
            val intent = Intent(context, Pm3ForegroundService::class.java).apply {
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_DETAIL, detail)
                putExtra(EXTRA_BUSY, busy)
                putExtra(EXTRA_STOPPABLE, stoppable)
                putExtra(EXTRA_PREFER_CONNECTED_DEVICE, preferConnectedDevice)
            }
            startPending = true
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }.onFailure { startPending = false }
        }

        fun stop(context: Context) {
            if (startPending) {
                // stopping before startForeground crashes the app, so the service stops itself
                stopPending = true
                return
            }
            val intent = Intent(context, Pm3ForegroundService::class.java).apply {
                action = ACTION_STOP_SERVICE
            }
            runCatching {
                context.stopService(intent)
            }
        }
    }
}
