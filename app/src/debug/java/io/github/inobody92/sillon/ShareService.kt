package io.github.inobody92.sillon

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/**
 * Keeps this process and its network alive while a player reads from [NasDocuments] with the screen off. The player
 * is another app, so Android does not know that this one is in use.
 */
class ShareService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "NAS partagé", NotificationManager.IMPORTANCE_LOW))
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
            .setContentTitle("NAS accessible aux lecteurs de musique")
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(1001, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(1001, notification)
        }
        if (!running) SpikeLog.add("share service: started")
        running = true
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        SpikeLog.add("share service: stopped")
    }

    companion object {
        private const val CHANNEL = "nas_share"
        @Volatile private var running = false

        /** Android refuses it when no screen of this app was shown lately: opening the test screen once is enough. */
        fun start(context: Context) {
            if (running) return
            runCatching { context.startForegroundService(Intent(context, ShareService::class.java)) }
                .onFailure { SpikeLog.add("share service: refused, ${it::class.simpleName}") }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ShareService::class.java))
        }
    }
}
