/*
 * Ported from Square's auth/LoginKeepAlive.kt (github.com/Lelonio/Square,
 * GPL-3.0).
 */
package com.music.bitchord.auth

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.music.bitchord.R
import com.music.bitchord.data.DebugLog as Log

/**
 * Keeps the app awake while Spotify's sign-in page is up in the browser.
 *
 * The sign-in comes back as a request to the app's own listener on 127.0.0.1
 * ([SpotifyLoopback]), and the app is in the background the whole time.
 * Android freezes a background process with nothing in the foreground (by
 * default since Android 14), and a frozen process still accepts the browser's
 * connection but never answers it. A foreground service is what Android
 * leaves running, so one is held for exactly as long as the sign-in waits.
 */
class LoginKeepAlive : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        channel()
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.spotify_signing_in))
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        return START_NOT_STICKY
    }

    private fun channel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.spotify_signing_in_channel), NotificationManager.IMPORTANCE_LOW),
        )
    }

    companion object {
        private const val CHANNEL_ID = "spotify_login"
        private const val NOTIFICATION_ID = 4_301

        /**
         * Started before the browser opens, while the app is still in front.
         * Failing to start is no reason to refuse the sign-in: it still works
         * wherever the process isn't frozen.
         */
        fun start(context: Context) {
            runCatching {
                context.startForegroundService(Intent(context, LoginKeepAlive::class.java))
            }.onFailure { Log.w("SpotifyLoopback", "sign-in keep-alive not started: $it") }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, LoginKeepAlive::class.java)) }
        }
    }
}
