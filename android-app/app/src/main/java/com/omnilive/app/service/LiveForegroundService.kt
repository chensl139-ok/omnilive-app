package com.omnilive.app.service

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
import com.omnilive.app.MainActivity
import com.omnilive.app.R

/**
 * Foreground service keeping microphone call & MediaProjection screen share alive
 * even when user switches out of OmniLive to WeChat/Douyin/Home screen.
 */
class LiveForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val withScreen = intent?.getBooleanExtra(EXTRA_WITH_SCREEN, false) ?: false
        val statusLabel = intent?.getStringExtra(EXTRA_STATUS)
            ?: if (withScreen) "OmniLive 正在实时通话与屏幕共享" else "OmniLive 实时语音通话中"

        createChannel()
        val notification = buildNotification(statusLabel)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val svcType = if (withScreen && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else if (withScreen) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                0
            }
            if (svcType != 0) {
                startForeground(NOTIF_ID, notification, svcType)
            } else {
                startForeground(NOTIF_ID, notification)
            }
        } else {
            startForeground(NOTIF_ID, notification)
        }

        return START_STICKY
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java)
            if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "OmniLive 实时通话与屏幕共享",
                    NotificationManager.IMPORTANCE_LOW
                )
                mgr.createNotificationChannel(ch)
            }
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("OmniLive")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "omnilive_call_channel"
        private const val NOTIF_ID = 1001
        const val ACTION_STOP = "com.omnilive.app.STOP_LIVE"
        const val EXTRA_WITH_SCREEN = "with_screen"
        const val EXTRA_STATUS = "status"

        fun start(context: Context, withScreen: Boolean = false, status: String? = null) {
            val i = Intent(context, LiveForegroundService::class.java).apply {
                putExtra(EXTRA_WITH_SCREEN, withScreen)
                if (status != null) putExtra(EXTRA_STATUS, status)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(i)
            } else {
                context.startService(i)
            }
        }

        fun stop(context: Context) {
            val i = Intent(context, LiveForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(i) }
        }
    }
}
