package net.netmonhome.sonda

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.StatFs
import android.os.SystemClock
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Stato della sonda inviato in "system", con le stesse chiavi di collect_system() in probe.py.
 * managed_by dice al server che riavvio, aggiornamenti e reti Wi-Fi si fanno dal telefono: il server
 * non manda quei comandi e lo spiega nella pagina.
 */
object SystemInfo {
    const val MANAGED_BY = "Android"
    private val started = System.currentTimeMillis()

    fun hostName(): String =
        "${Build.MANUFACTURER}-${Build.MODEL}".replace(Regex("[^A-Za-z0-9._-]"), "-").take(60)

    fun collect(ctx: Context, buffered: Int, serverMs: Long?): JSONObject {
        val o = JSONObject()
        o.put("version", "android-${BuildConfig.VERSION_NAME}")
        o.put("model", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
        o.put("os", "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        o.put("kernel", System.getProperty("os.version") ?: JSONObject.NULL)
        o.put("cpus", Runtime.getRuntime().availableProcessors())
        o.put("hostname", hostName())
        o.put("ping_mode", "comando ping")
        o.put("uptime", SystemClock.elapsedRealtime() / 1000.0)
        o.put("probe_uptime", (System.currentTimeMillis() - started) / 1000.0)

        battery(ctx, o)

        runCatching {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
            o.put("mem_total", mi.totalMem)
            o.put("mem_available", mi.availMem)
        }
        runCatching {
            val st = StatFs(ctx.filesDir.path)
            o.put("disk_total", st.totalBytes)
            o.put("disk_used", st.totalBytes - st.availableBytes)
        }
        network(ctx, o)

        val rt = Runtime.getRuntime()
        o.put("probe_rss", rt.totalMemory() - rt.freeMemory())
        o.put("buffered", buffered)
        o.put("full_update", false)
        o.put("remote_ops", false)              // niente riavvio né aggiornamenti dal server
        o.put("managed_by", MANAGED_BY)
        o.put("speedtest", true)                 // la sonda sa eseguire lo speedtest chiesto dalla pagina
        o.put("scan", true)                      // e il controllo di sicurezza dei dispositivi
        o.put("scan_modes", true)                // con le modalità veloce, standard e approfondito
        o.put("port_check", true)                // e le porte già viste aperte quando il ping fallisce
        o.put("server_change", true)             // e il nuovo indirizzo del server chiesto dalla pagina,
        o.put("server_change_managed", true)     // che l'app prova e salva da sé anche se gestita da Android
        if (serverMs != null) o.put("server_ms", serverMs)
        return o
    }

    private fun battery(ctx: Context, o: JSONObject) {
        val i: Intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return
        val temp = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        if (temp != Int.MIN_VALUE) o.put("temp_c", temp / 10.0)        // temperatura della batteria
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level >= 0 && scale > 0) o.put("battery_pct", level * 100 / scale)
        val plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        o.put("battery_charging", plugged != 0)
    }

    private fun network(ctx: Context, o: JSONObject) {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val net = cm.activeNetwork ?: return
        val caps = cm.getNetworkCapabilities(net)
        val lp = cm.getLinkProperties(net)
        val iface = lp?.interfaceName
        o.put("iface", iface ?: JSONObject.NULL)
        lp?.linkAddresses?.firstOrNull { it.address is Inet4Address }?.let { o.put("ip", it.address.hostAddress) }
        val link = when {
            caps == null -> null
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "lan"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
            else -> null
        }
        if (link != null) o.put("link", link)
        if (iface != null) runCatching {
            NetworkInterface.getByName(iface)?.hardwareAddress?.let { mac ->
                o.put("mac", mac.joinToString(":") { "%02x".format(it) })
            }
        }
        if (link == "wifi") runCatching {
            @Suppress("DEPRECATION")
            val wi = (ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).connectionInfo
            if (wi != null) {
                if (wi.rssi in -126..-1) o.put("signal_dbm", wi.rssi)
                if (wi.frequency > 0) o.put("freq_mhz", wi.frequency)
                if (wi.linkSpeed > 0) o.put("bitrate_mbit", wi.linkSpeed.toDouble())
                // Il nome della rete (SSID) richiede il permesso di posizione: non si chiede
            }
        }
    }
}
