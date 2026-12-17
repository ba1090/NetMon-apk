package net.netmonhome.sonda

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/**
 * Servizio in primo piano: la sonda gira anche con lo schermo spento. Un wake lock parziale tiene
 * sveglio il processore (il telefono-sonda di solito resta in carica); il servizio riparte da solo
 * dopo il riavvio del telefono (BootReceiver) se era acceso.
 */
class ProbeService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var loop: Job? = null
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, NOTIF_ID, notification("Avvio…"), type)
        if (wake == null) {
            wake = (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "netmon:sonda").apply {
                    setReferenceCounted(false)
                    acquire()
                }
        }
        if (loop?.isActive != true) {
            loop = scope.launch {
                launch { ProbeEngine(applicationContext).run() }
                while (true) {                               // aggiorna la notifica
                    delay(5_000)
                    getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification(summary()))
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        wake?.let { if (it.isHeld) it.release() }
        wake = null
        super.onDestroy()
    }

    private fun summary(): String {
        val s = ProbeState.status.value
        if (s.lastCycle == 0L) return s.error ?: "In attesa del primo ciclo"
        val up = s.results.count { it.value.ok }
        val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(s.lastCycle))
        val net = when {
            s.refused != null -> "dati rifiutati dal server"
            s.error != null -> "server non raggiungibile" + if (s.buffered > 0) " (${s.buffered} in attesa)" else ""
            else -> "inviato"
        }
        return "$up/${s.results.size} dispositivi raggiungibili · $time · $net"
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_probe)
            .setContentTitle("Sonda NetMon attiva")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    companion object {
        const val CHANNEL = "sonda"
        const val NOTIF_ID = 1
        private const val PREFS = "service"

        fun isEnabled(ctx: Context) = ctx.getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("enabled", false)
        private fun setEnabled(ctx: Context, on: Boolean) =
            ctx.getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("enabled", on).apply()

        fun start(ctx: Context) {
            setEnabled(ctx, true)
            ContextCompat.startForegroundService(ctx, Intent(ctx, ProbeService::class.java))
        }

        fun stop(ctx: Context) {
            setEnabled(ctx, false)
            ctx.stopService(Intent(ctx, ProbeService::class.java))
        }
    }
}
