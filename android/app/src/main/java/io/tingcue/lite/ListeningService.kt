package io.tingcue.lite

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

class ListeningService : Service() {
    private val tc
        get() = application as TingCue

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") {
            tc.meeting.stop()
            return START_NOT_STICKY
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("listening", "TingCue", NotificationManager.IMPORTANCE_LOW)
        )
        val open =
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE,
            )
        val end =
            PendingIntent.getService(
                this,
                1,
                Intent(this, ListeningService::class.java).setAction("stop"),
                PendingIntent.FLAG_IMMUTABLE,
            )
        val en = tc.settings.getString("ui", "zh") == "en"
        val notification =
            Notification.Builder(this, "listening")
                .setSmallIcon(io.tingcue.lite.R.drawable.mic)
                .setContentTitle("TingCue Lite")
                .setContentText(if (en) "Listening to this meeting" else "正在聆听本场会话")
                .setOngoing(true)
                .setContentIntent(open)
                .addAction(
                    Notification.Action.Builder(null, if (en) "End" else "结束会话", end).build()
                )
                .build()
        if (Build.VERSION.SDK_INT >= 30)
            startForeground(7, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        else startForeground(7, notification)
        tc.meeting.start(
            intent?.getBooleanExtra("keepAudio", false) == true,
            intent?.getStringArrayExtra("quoteTickets")?.toList().orEmpty(),
            denoise = intent?.getBooleanExtra("denoise", false) == true,
        ) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        tc.meeting.stop()
        super.onDestroy()
    }
}
