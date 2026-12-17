package net.netmonhome.sonda

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager

class SondaApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val ch = NotificationChannel(ProbeService.CHANNEL, getString(R.string.channel_name),
            NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) }
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }
}
