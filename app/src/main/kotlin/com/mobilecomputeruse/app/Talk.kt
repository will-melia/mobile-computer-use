package com.mobilecomputeruse.app

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Bundle
import android.service.quicksettings.TileService

fun canHear(context: Context) = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

/** The Talk icon. Shows nothing itself: it opens the bubble over whatever is on the screen, or the app if something is missing. */
class TalkActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (PhoneService.canTalk(this)) startForegroundService(Intent(this, VoiceService::class.java))
        else startActivity(Intent(this, MainActivity::class.java))
        finish()
    }
}

/** The same in the quick settings, to reach it from inside any app. */
class TalkTile : TileService() {
    override fun onClick() = unlockAndRun {
        startActivityAndCollapse(PendingIntent.getActivity(
            this, 0, Intent(this, TalkActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE,
        ))
    }
}

/** Runs while the bubble is open: Android gives the microphone and the speaker only to an app that shows this notification. */
class VoiceService : Service() {
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTE, note(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        val phone = PhoneService.running
        when {
            phone == null -> stopSelf()
            intent?.action == END -> phone.hangUp()
            else -> phone.talk()
        }
        return START_NOT_STICKY
    }

    private fun note(): Notification {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Talking to your phone", NotificationManager.IMPORTANCE_LOW))
        val end = PendingIntent.getService(this, 0, Intent(this, VoiceService::class.java).setAction(END), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("Your phone is listening")
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null as Icon?, "End", end).build())
            .build()
    }

    private companion object {
        const val CHANNEL = "talking"
        const val NOTE = 2
        const val END = "end"
    }
}
