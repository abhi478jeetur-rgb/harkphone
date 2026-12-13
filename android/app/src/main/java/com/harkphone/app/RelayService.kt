package com.harkphone.app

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
 * Hamesha chalu rehne wali foreground service.
 * Notification: "HarkPhone chalu hai" + Pause/Resume button.
 * Judav asal me RelayClient sambhalta hai; ye service use zinda rakhti hai.
 */
class RelayService : Service() {

    companion object {
        private const val CHANNEL_ID = "harkphone"
        private const val NOTIFICATION_ID = 1001

        const val ACTION_PAUSE = "com.harkphone.app.PAUSE"
        const val ACTION_RESUME = "com.harkphone.app.RESUME"
        const val ACTION_REFRESH = "com.harkphone.app.REFRESH"

        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, RelayService::class.java)
                )
            } catch (e: Exception) {
                // Background se foreground service kabhi-kabhi mana hoti hai;
                // app khulte hi MainActivity dobara chalu kar degi.
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, RelayService::class.java))
            } catch (e: Exception) {
                // Band hi hogi.
            }
        }

        /** Pause haalat badli ho to notification taaza karo. */
        fun refresh(context: Context) {
            try {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, RelayService::class.java).setAction(ACTION_REFRESH)
                )
            } catch (e: Exception) {
                // Service band hai to notification bhi nahi hai.
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        banaChannel()
        startForegroundWithType(notification())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE -> DeviceStore.setPaused(this, true)
            ACTION_RESUME -> DeviceStore.setPaused(this, false)
        }
        // Har start par notification taaza + judav pakka.
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        manager?.notify(NOTIFICATION_ID, notification())
        if (DeviceStore.isPaired(this)) {
            RelayClient.connect(this)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        RelayClient.disconnect()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundWithType(notification: Notification) {
        // specialUse: dataSync par Android 15 me samay-seema hai, is kaam
        // (apne phone ka hamesha-juda relay) ke liye specialUse sahi hai.
        // Type sirf Android 14+ par dena hai; purane par bina type chalega,
        // manifest wala specialUse wahan chup-chaap nazarandaaz hota hai.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun banaChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "HarkPhone",
                NotificationManager.IMPORTANCE_LOW
            )
            channel.description = "HarkPhone judav ki haalat"
            channel.setShowBadge(false)
            manager.createNotificationChannel(channel)
        }
    }

    private fun notification(): Notification {
        val paused = DeviceStore.isPaused(this)
        val kholoIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val pauseResumeAction = if (paused) ACTION_RESUME else ACTION_PAUSE
        val pauseResumeIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, RelayService::class.java).setAction(pauseResumeAction),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val haalat = when {
            paused -> "Pause hai — sab command band hain"
            RelayClient.state == RelayClient.State.JUDA -> "Relay se juda hai"
            else -> "Relay se jud raha hai…"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(if (paused) "HarkPhone pause hai" else "HarkPhone chalu hai")
            .setContentText(haalat)
            .setContentIntent(kholoIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(
                0,
                if (paused) "Resume" else "Pause",
                pauseResumeIntent
            )
            .build()
    }
}
