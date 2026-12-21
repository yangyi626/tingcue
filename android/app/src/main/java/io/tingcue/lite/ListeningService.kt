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
        if (tc.erasing) {
            tc.startingMeeting = false
            stopSelf(startId)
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
        val local = intent?.getBooleanExtra("recordOnly", false) == true
        val bean = intent?.getBooleanExtra("bean", false) == true
        val notification =
            Notification.Builder(this, "listening")
                .setSmallIcon(io.tingcue.lite.R.drawable.mic)
                .setContentTitle("TingCue Lite")
                .setContentText(
                    if (bean) (if (en) "Using TingCue Bean" else "正在使用录音豆收音")
                    else if (local) (if (en) "Recording on this device" else "正在本机录音")
                    else if (en) "Listening to this meeting" else "正在聆听本场会话"
                )
                .setOngoing(true)
                .setContentIntent(open)
                .setOnlyAlertOnce(true)
                .addAction(
                    Notification.Action.Builder(null, if (en) "End" else "结束会话", end).build()
                )
                .build()
        if (bean && Build.VERSION.SDK_INT >= 29) {
            try {
                startForeground(
                    7,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                )
            } catch (_: SecurityException) {
                tc.startingMeeting = false
                tc.message("beanPermission")
                stopSelf(startId)
                return START_NOT_STICKY
            }
        } else if (Build.VERSION.SDK_INT >= 30)
            startForeground(7, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        else startForeground(7, notification)
        // Keep the reservation until Meeting has entered connecting.
        try {
            tc.meeting.start(
                intent?.getBooleanExtra("keepAudio", false) == true,
                intent?.getStringArrayExtra("quoteTickets")?.toList().orEmpty(),
                skipPersonal = intent?.getBooleanExtra("skipPersonal", false) == true,
                temporaryRole = intent?.getStringExtra("role").orEmpty(),
                denoise = intent?.getBooleanExtra("denoise", false) == true,
                localOnly = local,
                bean = bean,
                repair = local && bean && intent?.getBooleanExtra("repair", false) == true,
                onSaving = {
                    // Notification permission can be denied without affecting the local save.
                    runCatching {
                        val saving =
                            Notification.Builder.recoverBuilder(this, notification)
                                .setContentText(
                                    if (local) (if (en) "Saving recording" else "正在保存录音")
                                    else if (en) "Saving transcript" else "正在保存转写"
                                )
                                .setActions()
                                .build()
                        nm.notify(7, saving)
                    }
                },
            ) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        } finally {
            tc.startingMeeting = false
            if (tc.meeting.phase == "idle") tc.resumeStyles()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        tc.meeting.stop()
        super.onDestroy()
    }
}
