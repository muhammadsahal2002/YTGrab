package com.ytgrab.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException

class DownloadService : Service() {

    companion object {
        const val ACTION_CANCEL = "com.ytgrab.app.CANCEL"
        private const val CHANNEL = "downloads"
        private const val NOTIF_ID = 1
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var wake: PowerManager.WakeLock? = null
    private var lastNotify = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            DownloadState.log("Cancelling…")
            Engine.cancelAll()
            job?.cancel()
            return START_NOT_STICKY
        }
        if (job?.isActive == true) return START_NOT_STICKY

        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW))
        val n = buildNotification("Starting…", -1)
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(NOTIF_ID, n)

        wake = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ytgrab:download")
            .apply { acquire(3 * 60 * 60 * 1000L) }

        val url = intent?.getStringExtra("url") ?: ""
        val start = intent?.getStringExtra("start") ?: ""
        val skip = intent?.getStringExtra("skip") ?: ""
        val cookies = intent?.getBooleanExtra("cookies", true) ?: true

        DownloadState.running = true
        job = scope.launch {
            var summary = "Stopped"
            try {
                summary = Engine.run(applicationContext, url, start, skip, cookies) { text, pct -> update(text, pct) }
            } catch (e: CancellationException) {
                summary = "Cancelled"
                DownloadState.log("Cancelled")
            } catch (e: Throwable) {
                summary = "Error: ${e.message}"
                DownloadState.log("Error: " + e.stackTraceToString().take(800))
            } finally {
                DownloadState.running = false
                DownloadState.status = summary
                DownloadState.progress = 0
                try { wake?.release() } catch (e: Throwable) { }
                stopForeground(STOP_FOREGROUND_REMOVE)
                val done = Notification.Builder(this@DownloadService, CHANNEL)
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle("YTGrab").setContentText(summary).setAutoCancel(true).build()
                nm.notify(NOTIF_ID + 1, done)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun update(text: String, pct: Int) {
        val now = System.currentTimeMillis()
        if (now - lastNotify < 1000) return
        lastNotify = now
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text, pct))
    }

    private fun buildNotification(text: String, pct: Int): Notification {
        val cancel = PendingIntent.getService(
            this, 1, Intent(this, DownloadService::class.java).setAction(ACTION_CANCEL), PendingIntent.FLAG_IMMUTABLE
        )
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("YTGrab")
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel), "Cancel", cancel
                ).build()
            )
        if (pct >= 0) b.setProgress(100, pct, false) else b.setProgress(0, 0, true)
        return b.build()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
