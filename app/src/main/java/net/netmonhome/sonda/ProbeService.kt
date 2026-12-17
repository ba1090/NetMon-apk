package net.netmonhome.sonda

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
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
 * dopo il riavvio del telefono (BootReceiver) se era acceso. Un Wi-Fi lock tiene la scheda Wi-Fi
 * fuori dal risparmio energetico a schermo spento. Un controllo riavvia il ciclo della sonda se non
 * finisce un giro da troppo tempo, e il registro (EventLog) annota rete persa, Doze e riavvii.
 */
class ProbeService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var loop: Job? = null
    private var wake: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var engine: Job? = null
    private var engineStarted = 0L
    private var receiver: BroadcastReceiver? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null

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
        if (wifiLock == null) runCatching {
            @Suppress("DEPRECATION")
            wifiLock = (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "netmon:sonda").apply {
                    setReferenceCounted(false)
                    acquire()
                }
        }
        if (receiver == null) watchSystem()
        if (loop?.isActive != true) {
            EventLog.add(this, "Sonda avviata" + if (batteryExempt()) "" else
                " (non esclusa dall'ottimizzazione della batteria: Android può fermarla)")
            loop = scope.launch {
                startEngine()
                var lastTick = SystemClock.elapsedRealtime()
                var lastUp = SystemClock.uptimeMillis()
                while (true) {                               // aggiorna la notifica e controlla il ciclo
                    delay(5_000)
                    val now = SystemClock.elapsedRealtime()
                    val up = SystemClock.uptimeMillis()
                    if (now - lastTick > FROZEN_MS) frozen(now - lastTick, up - lastUp)
                    lastTick = now
                    lastUp = up
                    getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification(summary()))
                    checkEngine()
                }
            }
            // aggiornamento automatico: primo controllo dopo qualche minuto, poi Updater decide (circa una volta al giorno)
            scope.launch(Dispatchers.IO) {
                delay(3 * 60_000L)
                while (true) {
                    runCatching { Updater.maybeCheck(applicationContext) }
                    delay(3600_000L)
                }
            }
        }
        return START_STICKY
    }

    private fun startEngine() {
        engineStarted = System.currentTimeMillis()
        engine = scope.launch { ProbeEngine(applicationContext).run() }
    }

    /**
     * Questo controllo gira ogni 5 secondi: se tra due giri passa più di un minuto, l'app è rimasta
     * ferma. Se nel frattempo il processore era sveglio (uptime cresciuto con il tempo reale) Android
     * ha congelato l'app, come fanno i risparmi energetici di alcuni produttori; altrimenti il telefono
     * è andato in sospensione nonostante il wake lock. Il ciclo non è bloccato: non lo si riavvia.
     */
    private fun frozen(gap: Long, upGap: Long) {
        val cpuAwake = upGap > gap / 2
        EventLog.add(this, "App ferma per ${duration(gap)}: " + (if (cpuAwake)
            "congelata da Android (risparmio energetico del telefono)" else "telefono in sospensione") +
            (if (idleMode()) ", Android in Doze" else "") +
            (if (batteryExempt()) "" else ", app non esclusa dall'ottimizzazione della batteria"))
        engineStarted = System.currentTimeMillis()
    }

    private fun duration(ms: Long): String {
        val s = ms / 1000
        return if (s < 120) "$s s" else "${s / 60} min ${s % 60} s"
    }

    /** Se il ciclo della sonda non finisce un giro da troppo tempo (rete o comando bloccati) lo riavvia. */
    private fun checkEngine() {
        val cfg = runCatching { Storage(this).loadConfig() }.getOrNull() ?: return
        if (!cfg.ready) return
        val limit = maxOf(cfg.interval * 4L, 300L) * 1000
        val last = maxOf(ProbeState.status.value.lastCycle, engineStarted)
        val idle = System.currentTimeMillis() - last
        if (idle < limit) return
        val stage = ProbeState.stage.ifEmpty { "avvio" }
        val since = if (ProbeState.stageSince > 0) " da " + duration(SystemClock.elapsedRealtime() - ProbeState.stageSince) else ""
        EventLog.add(this, "Nessun ciclo da ${idle / 60_000} min, fermo in «$stage»$since: " +
            "riavvio del ciclo della sonda" + (if (idleMode()) " (Android in Doze)" else ""))
        engine?.cancel()
        startEngine()
    }

    private fun batteryExempt() =
        (getSystemService(POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)

    private fun idleMode() = (getSystemService(POWER_SERVICE) as PowerManager).isDeviceIdleMode

    /** Annota nel registro Doze, corrente e rete: le cause più comuni di una sonda che smette di inviare. */
    private fun watchSystem() {
        val rx = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                when (i.action) {
                    PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> EventLog.add(c,
                        if (idleMode()) "Android entra in Doze" + (if (batteryExempt()) "" else ": rete bloccata per l'app")
                        else "Android esce da Doze")
                    Intent.ACTION_POWER_CONNECTED -> EventLog.add(c, "Telefono attaccato alla corrente")
                    Intent.ACTION_POWER_DISCONNECTED -> EventLog.add(c, "Telefono staccato dalla corrente")
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        ContextCompat.registerReceiver(this, rx, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        receiver = rx
        val cb = object : ConnectivityManager.NetworkCallback() {
            private var lostAt = 0L
            override fun onAvailable(network: Network) {
                if (lostAt > 0) EventLog.add(this@ProbeService, "Rete di nuovo disponibile dopo ${(System.currentTimeMillis() - lostAt) / 1000} s")
                lostAt = 0
            }
            override fun onLost(network: Network) {
                lostAt = System.currentTimeMillis()
                EventLog.add(this@ProbeService, "Rete persa")
            }
            private var wasBlocked = false
            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                if (blocked == wasBlocked) return
                wasBlocked = blocked
                EventLog.add(this@ProbeService, if (blocked) "Android blocca la rete per l'app" else "Rete sbloccata per l'app")
            }
        }
        runCatching {
            getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(cb)
            netCallback = cb
        }
    }

    override fun onDestroy() {
        scope.cancel()
        wake?.let { if (it.isHeld) it.release() }
        wake = null
        wifiLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
        receiver?.let { runCatching { unregisterReceiver(it) } }
        receiver = null
        netCallback?.let { cb -> runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb) } }
        netCallback = null
        EventLog.add(this, "Sonda fermata")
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
        private const val FROZEN_MS = 60_000L          // giri del controllo più distanti di così: app ferma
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
