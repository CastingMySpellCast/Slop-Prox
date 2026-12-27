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
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Keeps active Proxmark hardware links (USB OTG, Bluetooth Classic, BLE, TCP) and
 * long-running RF jobs (`hf mf hardnested`, `hf 14a sniff`, `pm3_flash`) alive when
 * the screen turns off or the user switches apps.
 */
class Pm3ForegroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_SERVICE -> {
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

        ensureChannel()
        val notification = buildNotification(title, detail, showStop)
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (_: SecurityException) {
            // Device policy or missing runtime permission for connectedDevice FGS:
            // fail safely without crashing the app; activity wake lock still protects foreground runs.
            stopSelf()
            return START_NOT_STICKY
        } catch (_: Throwable) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Active Proxmark Session",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps USB, Bluetooth, BLE, and long RF commands running when backgrounded."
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

        @Volatile
        var onStopRequested: (() -> Unit)? = null

        fun update(context: Context, title: String, detail: String, busy: Boolean) {
            val intent = Intent(context, Pm3ForegroundService::class.java).apply {
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_DETAIL, detail)
                putExtra(EXTRA_BUSY, busy)
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, Pm3ForegroundService::class.java).apply {
                action = ACTION_STOP_SERVICE
            }
            runCatching {
                context.stopService(intent)
            }
        }
    }
}
