package net.netmonhome.sonda

import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI

/** Un FRITZ!Box da leggere. id «main» è il principale di sempre (campi fritz_*); gli altri hanno un id
 *  fisso e un ruolo: «main» (Internet, traffico, ospiti, dispositivi) o «wifi» (ripetitore o secondo
 *  FRITZ nella stessa casa: solo i client delle sue reti). */
data class FritzBox(val id: String, val name: String, val host: String, val user: String = "",
                    val password: String = "", val role: String = "wifi") {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name).put("host", host)
        .put("user", user).put("password", password).put("role", role)

    companion object {
        val ID_RE = Regex("^[a-z0-9]{1,16}$")
        fun fromJson(o: JSONObject) = FritzBox(o.optString("id"), o.optString("name"), o.optString("host"),
            o.optString("user"), o.optString("password"), if (o.optString("role") == "main") "main" else "wifi")
        fun newId(taken: Set<String>): String {
            val rnd = java.security.SecureRandom()
            while (true) {
                val id = ByteArray(4).also { rnd.nextBytes(it) }.joinToString("") { "%02x".format(it) }
                if (id !in taken && id != "main") return id
            }
        }
    }
}

/** Accesso a un router 4G/5G (ZTE o TP-Link): solo locale, mai inviato al server. */
data class RouterLogin(val host: String, val user: String, val password: String)

/**
 * Configurazione della sonda: la stessa di config.yaml della sonda Python (NetMonLight/probe).
 * server_url, token e probe_name restano locali; gli altri campi (SHARED) si scambiano con il server
 * e vince la revisione più alta (config_rev).
 */
data class ProbeConfig(
    val serverUrl: String = DEFAULT_SERVER_URL,
    val token: String = "",
    val probeName: String = "android",
    val devices: LinkedHashMap<String, String> = linkedMapOf(),
    val interval: Int = 60,
    val pingCount: Int = 2,
    val pingTimeout: Int = 1,
    val pingParallel: Int = 2,
    val failThreshold: Int = 3,
    val alertMode: String = "fisso",
    val staleFactor: Double = 1.5,
    val offlineFactor: Double = 3.0,
    val staleSeconds: Int = 120,
    val offlineSeconds: Int = 240,
    val trafficInterval: Int = 30,
    val devicesMax: Int = 30,
    val fritzMax: Int = 4,
    val configPoll: Int = 60,
    val configRev: Int = 0,
    // FRITZ!Box principale: solo locale, mai inviato al server (al server va solo il riepilogo)
    val fritzEnabled: Boolean = false,
    val fritzHost: String = "192.168.178.1",
    val fritzUser: String = "",
    val fritzPassword: String = "",
    val fritzMore: List<FritzBox> = emptyList(),     // altri FRITZ!Box (solo locali, come i campi fritz_*)
    val routerPoll: Map<String, Int> = emptyMap(),   // secondi di lettura del traffico per router (dal server)
    // router 4G/5G ZTE (MC7010 e simili) e TP-Link (Archer NX200-Outdoor e simili): solo locali
    val zteEnabled: Boolean = false,
    val zteHost: String = "192.168.0.1",
    val zteUser: String = "",                        // vuoto: senza utente e con «admin»
    val ztePassword: String = "",
    val tplinkEnabled: Boolean = false,
    val tplinkHost: String = "192.168.254.1",
    val tplinkUser: String = "",                     // vuoto: l'utente che chiede la pagina del router (di solito «user»)
    val tplinkPassword: String = "",
) {
    /** Router 4G/5G «zte» o «tplink» da leggere, null se spento o con un indirizzo non valido. */
    fun mobile(kind: String): RouterLogin? = when (kind) {
        "zte" -> RouterLogin(zteHost, zteUser, ztePassword).takeIf { zteEnabled }
        "tplink" -> RouterLogin(tplinkHost, tplinkUser, tplinkPassword).takeIf { tplinkEnabled }
        else -> null
    }?.takeIf { validHost(it.host) }

    /** FRITZ!Box da leggere: il principale per primo (id «main»), poi gli altri fino a fritz_max. */
    fun fritzBoxes(): List<FritzBox> {
        val out = ArrayList<FritzBox>()
        if (fritzEnabled && fritzHost.isNotEmpty()) out += FritzBox("main", "", fritzHost, fritzUser, fritzPassword, "main")
        for (b in fritzMore.take(fritzMax.coerceIn(0, 8))) {
            if (b.host.isNotEmpty() && FritzBox.ID_RE.matches(b.id) && b.id != "main") out += b
        }
        return out
    }

    /** Ogni quanti secondi leggere il traffico: il principale traffic_interval, gli altri il loro valore
     *  (se manca, quello del principale). 0 = spento. */
    fun routerEvery(id: String): Int = when (id) {
        "main" -> trafficInterval
        in MOBILE -> maxOf(MOBILE_MIN_EVERY, routerPoll[id] ?: MOBILE_MIN_EVERY)   // router 4G/5G: almeno un minuto
        else -> routerPoll[id] ?: trafficInterval
    }

    /** Pronta per partire: indirizzo valido e token presente. I dispositivi possono arrivare dal server. */
    val ready: Boolean get() = validServerUrl(serverUrl) && token.isNotBlank() && NAME_RE.matches(probeName)

    /** Campi gestibili anche dal server (SHARED in probe.py), nel formato di ProbeConfig del server. */
    fun sharedJson(): JSONObject = JSONObject().apply {
        put("devices", JSONObject(devices as Map<*, *>))
        put("interval", interval)
        put("ping_count", pingCount)
        put("ping_timeout", pingTimeout)
        put("fail_threshold", failThreshold)
        put("alert_mode", alertMode)
        put("stale_factor", staleFactor)
        put("offline_factor", offlineFactor)
        put("stale_seconds", staleSeconds)
        put("offline_seconds", offlineSeconds)
        put("traffic_interval", trafficInterval)
        put("ping_parallel", pingParallel)
        put("probe_name", probeName)
        put("fritz_max", fritzMax)
        put("devices_max", devicesMax)
        put("router_poll", JSONObject(routerPoll as Map<*, *>))
    }

    fun thresholdsJson(): JSONObject = JSONObject().apply {
        put("fail_threshold", failThreshold)
        put("stale", staleSeconds.toDouble())
        put("offline", offlineSeconds.toDouble())
    }

    fun toJson(): JSONObject = sharedJson().apply {
        put("server_url", serverUrl)
        put("token", token)
        put("config_poll", configPoll)
        put("config_rev", configRev)
        put("fritz_enabled", fritzEnabled)
        put("fritz_host", fritzHost)
        put("fritz_user", fritzUser)
        put("fritz_password", fritzPassword)
        put("fritz_more", JSONArray(fritzMore.map { it.toJson() }))
        put("zte_enabled", zteEnabled)
        put("zte_host", zteHost)
        put("zte_user", zteUser)
        put("zte_password", ztePassword)
        put("tplink_enabled", tplinkEnabled)
        put("tplink_host", tplinkHost)
        put("tplink_user", tplinkUser)
        put("tplink_password", tplinkPassword)
    }

    /**
     * Configurazione arrivata dal server, controllata campo per campo come clean_remote() in probe.py:
     * un campo non valido mantiene il valore attuale, dispositivi non validi = configurazione rifiutata.
     */
    fun withRemote(remote: JSONObject, rev: Int): ProbeConfig {
        val devs = remote.optJSONObject("devices")
            ?: throw IllegalArgumentException("configurazione remota non valida (dispositivi)")
        if (devs.length() == 0 || devs.length() > MAX_DEVICES) {
            throw IllegalArgumentException("configurazione remota non valida (dispositivi)")
        }
        val newDevices = linkedMapOf<String, String>()
        for (name in devs.keys()) {
            val host = devs.opt(name)
            if (!NAME_RE.matches(name) || host !is String || !validHost(host)) {
                throw IllegalArgumentException("configurazione remota non valida (dispositivi)")
            }
            newDevices[name] = host
        }
        fun int(key: String, lo: Int, hi: Int, cur: Int): Int {
            val v = remote.opt(key)
            if (v !is Number || v is Double && v != Math.floor(v)) return cur
            val d = v.toDouble()
            return if (d in lo.toDouble()..hi.toDouble()) d.toInt() else cur
        }
        fun dbl(key: String, lo: Double, hi: Double, cur: Double): Double {
            val v = remote.opt(key)
            if (v !is Number) return cur
            val d = v.toDouble()
            return if (d in lo..hi) d else cur
        }
        val t = remote.opt("traffic_interval")
        val traffic = if (t is Int && (t == 0 || t in 2..300)) t else trafficInterval
        val mode = remote.optString("alert_mode").takeIf { it == "fisso" || it == "proporzionale" } ?: alertMode
        // probe_name può arrivare null (nome non cambiato dalla pagina): optString darebbe «null»
        val name = (remote.opt("probe_name") as? String)?.takeIf { NAME_RE.matches(it) } ?: probeName
        val rp = remote.optJSONObject("router_poll")?.let { cleanRouterPoll(it) } ?: routerPoll
        return copy(
            routerPoll = rp,
            devices = newDevices,
            interval = int("interval", 10, 3600, interval),
            pingCount = int("ping_count", 1, 10, pingCount),
            pingTimeout = int("ping_timeout", 1, 10, pingTimeout),
            failThreshold = int("fail_threshold", 1, 20, failThreshold),
            staleFactor = dbl("stale_factor", 1.0, 20.0, staleFactor),
            offlineFactor = dbl("offline_factor", 1.0, 20.0, offlineFactor),
            staleSeconds = int("stale_seconds", 10, 86400, staleSeconds),
            offlineSeconds = int("offline_seconds", 10, 86400, offlineSeconds),
            pingParallel = int("ping_parallel", 1, 16, pingParallel),
            fritzMax = int("fritz_max", 0, 8, fritzMax),
            devicesMax = int("devices_max", 1, MAX_DEVICES, devicesMax),
            trafficInterval = traffic,
            alertMode = mode,
            probeName = name,
            configRev = rev,
        )
    }

    companion object {
        const val DEFAULT_SERVER_URL = "https://netmonhome.net/api/report"
        const val MAX_DEVICES = 200

        /** Come NAME_RE della sonda e del server (\Z: niente a capo finale). */
        val NAME_RE = Regex("^[A-Za-z0-9][A-Za-z0-9 _.\\-]{0,39}$")
        private val HOST_RE = Regex("^[A-Za-z0-9][A-Za-z0-9.\\-]{0,252}$")
        private val IPV4_RE = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
        private val LOCAL_SUFFIXES = listOf(".local", ".lan", ".home", ".home.arpa", ".internal",
            ".localdomain", ".fritz.box")

        val MOBILE = setOf("zte", "tplink")
        const val ROUTER_POLL_MAX = 3600
        const val MOBILE_MIN_EVERY = 60

        /** Come clean_router_poll() in probe.py: FRITZ!Box (non «main») 0 oppure 2…3600, router mobili
         *  almeno 60 (tenuti anche se l'app non li legge: tornano al server così come sono). */
        fun cleanRouterPoll(rp: JSONObject): Map<String, Int> {
            val out = linkedMapOf<String, Int>()
            for (k in rp.keys().asSequence().take(16)) {
                val v = rp.opt(k)
                if (v !is Int) continue
                if (k in MOBILE) out[k] = v.coerceIn(MOBILE_MIN_EVERY, ROUTER_POLL_MAX)
                else if (FritzBox.ID_RE.matches(k) && k != "main" && (v == 0 || v in 2..ROUTER_POLL_MAX)) out[k] = v
            }
            return out
        }

        fun fromJson(o: JSONObject): ProbeConfig {
            val d = ProbeConfig()
            val devs = linkedMapOf<String, String>()
            o.optJSONObject("devices")?.let { j -> for (k in j.keys()) devs[k] = j.optString(k) }
            return ProbeConfig(
                serverUrl = o.optString("server_url", d.serverUrl),
                token = o.optString("token", d.token),
                probeName = o.optString("probe_name", d.probeName),
                devices = devs,
                interval = o.optInt("interval", d.interval),
                pingCount = o.optInt("ping_count", d.pingCount),
                pingTimeout = o.optInt("ping_timeout", d.pingTimeout),
                pingParallel = o.optInt("ping_parallel", d.pingParallel),
                failThreshold = o.optInt("fail_threshold", d.failThreshold),
                alertMode = o.optString("alert_mode", d.alertMode),
                staleFactor = o.optDouble("stale_factor", d.staleFactor),
                offlineFactor = o.optDouble("offline_factor", d.offlineFactor),
                staleSeconds = o.optInt("stale_seconds", d.staleSeconds),
                offlineSeconds = o.optInt("offline_seconds", d.offlineSeconds),
                trafficInterval = o.optInt("traffic_interval", d.trafficInterval),
                devicesMax = o.optInt("devices_max", d.devicesMax),
                fritzMax = o.optInt("fritz_max", d.fritzMax),
                configPoll = o.optInt("config_poll", d.configPoll),
                configRev = o.optInt("config_rev", d.configRev),
                fritzEnabled = o.optBoolean("fritz_enabled", d.fritzEnabled),
                fritzHost = o.optString("fritz_host", d.fritzHost),
                fritzUser = o.optString("fritz_user", d.fritzUser),
                fritzPassword = o.optString("fritz_password", d.fritzPassword),
                fritzMore = o.optJSONArray("fritz_more")?.let { a ->
                    (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(FritzBox::fromJson) }
                } ?: emptyList(),
                routerPoll = o.optJSONObject("router_poll")?.let { cleanRouterPoll(it) } ?: emptyMap(),
                zteEnabled = o.optBoolean("zte_enabled", d.zteEnabled),
                zteHost = o.optString("zte_host", d.zteHost),
                zteUser = o.optString("zte_user", d.zteUser),
                ztePassword = o.optString("zte_password", d.ztePassword),
                tplinkEnabled = o.optBoolean("tplink_enabled", d.tplinkEnabled),
                tplinkHost = o.optString("tplink_host", d.tplinkHost),
                tplinkUser = o.optString("tplink_user", d.tplinkUser),
                tplinkPassword = o.optString("tplink_password", d.tplinkPassword),
            )
        }

        /** IP (senza zona IPv6) o nome: come valid_host() in probe.py. Mai un trattino iniziale. */
        fun validHost(h: String): Boolean {
            if (h.isEmpty() || h.contains('%')) return false
            if (h.contains(':')) return parseIp(h) != null      // ::ffff:a.b.c.d Java lo dà già come IPv4
            if (IPV4_RE.matches(h)) return parseIp(h) is Inet4Address
            return HOST_RE.matches(h)
        }

        /** Indirizzo letterale senza risolvere nomi (null se non è un IP). */
        fun parseIp(h: String): InetAddress? {
            val ok = if (h.contains(':')) h.all { it.isLetterOrDigit() || it == ':' || it == '.' }
            else IPV4_RE.matches(h) && h.split('.').all { it.toInt() <= 255 }
            if (!ok) return null
            return try { InetAddress.getByName(h) } catch (e: Exception) { null }
        }

        fun isLocalHost(host: String?): Boolean {
            val h = (host ?: "").trim('[', ']').lowercase()
            val ip = parseIp(h)
            if (ip != null) {
                if (ip.isLoopbackAddress || ip.isSiteLocalAddress || ip.isLinkLocalAddress) return true
                // IPv6 privato (fc00::/7), che Java non considera "site local"
                return ip is Inet6Address && (ip.address[0].toInt() and 0xFE) == 0xFC
            }
            return h == "localhost" || LOCAL_SUFFIXES.any { h.endsWith(it) }
        }

        /** Come valid_server_url() in probe.py: https sempre, http solo verso la rete di casa. */
        fun validServerUrl(url: String): Boolean {
            val u = try { URI(url) } catch (e: Exception) { return false }
            val scheme = u.scheme?.lowercase() ?: return false
            if (scheme != "http" && scheme != "https") return false
            if (u.host.isNullOrEmpty() || u.rawQuery != null || u.rawUserInfo != null) return false
            if (!(u.rawPath ?: "").endsWith("/api/report")) return false
            return scheme == "https" || isLocalHost(u.host)
        }

        /** Indirizzo base del server (senza /api/report). */
        fun baseUrl(serverUrl: String): String = serverUrl.substringBeforeLast("/api/report")
    }
}
