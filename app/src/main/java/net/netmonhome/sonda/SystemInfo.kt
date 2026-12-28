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
        o.put("version", BuildConfig.VERSION_NAME)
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

    /** Batteria del telefono: livello, stato della carica, alimentazione e temperatura. */
    data class Battery(val pct: Int?, val status: String?, val plugged: String?, val tempC: Double?) {
        val onPower get() = plugged != null
        /** Stato della carica; piena anche quando il telefono (OnePlus) a fine carica dice «not_charging» invece di «full». */
        val state get() = if (status == "not_charging" && (pct ?: 0) >= 95) "full" else status
        /** Testo per l'app, es. «In carica (USB)» o «Scollegato dalla corrente». */
        fun describe(): String {
            val src = when (plugged) { "ac" -> "rete elettrica"; "usb" -> "USB"; "wireless" -> "wireless"; "dock" -> "base"; else -> null }
            // senza alimentazione conta solo quella: alcuni telefoni staccati dicono «not_charging» invece di «discharging»
            if (src == null && status != "full") return "Si scarica: scollegato dalla corrente"
            return when (state) {
                "charging" -> "In carica" + (src?.let { " ($it)" } ?: "")
                "full" -> "Carica completa" + (src?.let { ", alla corrente ($it)" } ?: "")
                "not_charging" -> "Alla corrente ma non si carica" + (src?.let { " ($it)" } ?: "")
                "discharging" -> "Si scarica: scollegato dalla corrente"
                else -> if (src != null) "Alla corrente ($src)" else "Scollegato dalla corrente"
            }
        }
    }

    fun battery(i: Intent): Battery {
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val temp = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        val status = when (i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)) {
            BatteryManager.BATTERY_STATUS_CHARGING -> "charging"
            BatteryManager.BATTERY_STATUS_DISCHARGING -> "discharging"
            BatteryManager.BATTERY_STATUS_FULL -> "full"
            BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "not_charging"
            else -> null
        }
        val plugged = when (i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)) {
            BatteryManager.BATTERY_PLUGGED_AC -> "ac"
            BatteryManager.BATTERY_PLUGGED_USB -> "usb"
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
            8 -> "dock"                                     // BATTERY_PLUGGED_DOCK (API 33)
            0 -> null
            else -> "ac"
        }
        return Battery(if (level >= 0 && scale > 0) level * 100 / scale else null, status, plugged,
            if (temp != Int.MIN_VALUE) temp / 10.0 else null)
    }

    fun battery(ctx: Context): Battery? =
        ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let(::battery)

    private fun battery(ctx: Context, o: JSONObject) {
        val b = battery(ctx) ?: return
        b.tempC?.let { o.put("temp_c", it) }                          // temperatura della batteria
        b.pct?.let { o.put("battery_pct", it) }
        o.put("battery_charging", b.onPower)                           // alla corrente (nome storico)
        o.put("battery_status", b.status ?: JSONObject.NULL)           // charging, discharging, full, not_charging
        o.put("battery_plugged", b.plugged ?: JSONObject.NULL)         // ac, usb, wireless, dock; null = a batteria
    }

    /** Nome della rete Wi-Fi, o null se Android non lo dà (permesso di posizione mancante o posizione spenta). */
    @Suppress("DEPRECATION")
    fun ssidOf(wi: android.net.wifi.WifiInfo?): String? =
        wi?.ssid?.removeSurrounding("\"")?.takeIf { it.isNotEmpty() && it != "<unknown ssid>" && it != "0x" }?.take(64)

    /** Nome della rete Wi-Fi in uso, se il telefono è in Wi-Fi e Android lo dà. */
    fun currentSsid(ctx: Context): String? = runCatching {
        @Suppress("DEPRECATION")
        ssidOf((ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).connectionInfo)
    }.getOrNull()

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
                // nome della rete: solo con il permesso di posizione (a schermo spento «Consenti sempre»)
                ssidOf(wi)?.let { o.put("ssid", it) }
            }
        }
    }
}
