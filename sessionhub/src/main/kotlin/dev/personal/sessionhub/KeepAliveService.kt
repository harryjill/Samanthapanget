package dev.personal.sessionhub

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import android.util.Log

/** Keeps SessionHub alive in the background while the controls are connected, and checks the connection every few seconds. */
class KeepAliveService : Service() {
    @Volatile private var running = false
    private var worker: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Keep running", NotificationManager.IMPORTANCE_LOW)
            )
            val open = PendingIntent.getActivity(
                this, 0, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val n = Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("SessionHub")
                .setContentText("Controls connected - running in the background")
                .setContentIntent(open)
                .setOngoing(true)
                .build()
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (t: Throwable) {
            Log.w("SessionHub", "keep-alive failed: $t")
        }
        acquireLocks()
        startHeartbeat()
        return START_STICKY
    }

    private fun acquireLocks() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "sessionhub:keepalive").also {
                    it.setReferenceCounted(false)
                    it.acquire()
                }
            }
        } catch (t: Throwable) {
            Log.w("SessionHub", "wake lock failed: $t")
        }
        try {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "sessionhub:wifi").also {
                    it.setReferenceCounted(false)
                    it.acquire()
                }
            }
        } catch (t: Throwable) {
            Log.w("SessionHub", "wifi lock failed: $t")
        }
    }

    private fun startHeartbeat() {
        if (running) return
        running = true
        worker = Thread {
            while (running) {
                try {
                    AdbHub.heartbeat(applicationContext)
                } catch (t: Throwable) {
                    Log.w("SessionHub", "heartbeat error: $t")
                }
                try {
                    Thread.sleep(8000)
                } catch (t: InterruptedException) {
                    break
                }
            }
        }.also {
            it.isDaemon = true
            it.start()
        }
    }

    override fun onDestroy() {
        running = false
        worker?.interrupt()
        worker = null
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (t: Throwable) {
        }
        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (t: Throwable) {
        }
        wakeLock = null
        wifiLock = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "keepalive"
        private const val NOTIF_ID = 4243

        fun start(ctx: Context) {
            try {
                ctx.startForegroundService(Intent(ctx, KeepAliveService::class.java))
            } catch (t: Throwable) {
                Log.w("SessionHub", "cannot start keep-alive: $t")
            }
        }

        fun stop(ctx: Context) {
            try {
                ctx.stopService(Intent(ctx, KeepAliveService::class.java))
            } catch (t: Throwable) {
            }
        }
    }
}
