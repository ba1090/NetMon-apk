package net.netmonhome.sonda

import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import org.w3c.dom.Element
import java.io.IOException
import kotlin.math.roundToInt

/**
 * FRITZ!Box principale: riepilogo per il report e contatori del traffico, come la classe Fritz di
 * probe.py. Credenziali solo locali: al server va solo il riepilogo.
 *
 * Una sola connessione TR-064 condivisa (la descrizione dei servizi si legge una volta); le chiamate
 * passano una alla volta (lock), così riepilogo e campionatore del traffico non si accavallano.
 * I dati che cambiano di rado si rileggono ogni 10 minuti; mappa mesh, elenco dispositivi e fibra
 * ogni 5 minuti, e solo allora vanno nel report (il server tiene l'ultima ricevuta).
 */
class Fritz(private val clock: () -> Long = { SystemClock.elapsedRealtime() }, private val port: Int = 49000) {
    private val lock = Any()
    private var tr: Tr064? = null
    private var key: Triple<String, String, String>? = null
    private var fails = 0

    private var static: JSONObject? = null; private var staticAt: Long? = null
    private var wlanServices: List<String>? = null
    private var wlanInfo: Map<String, Map<String, String>> = emptyMap(); private var wlanAt: Long? = null
    private var wlans: JSONArray? = null
    private var hosts: Triple<Int, Int, Int>? = null; private var hostsAt: Long? = null
    private var hostList: List<Map<String, String>>? = null
    private var guests: JSONArray? = null; private var guestsCount: Int? = null; private var guestsAt: Long = 0
    private var addon: Map<String, String>? = null; private var addonAt: Long? = null
    private var extIp: String? = null; private var extIpAt: Long? = null
    private var lastUptime: Long? = null; private var lastConnected: Boolean? = null
    private var meshAt: Long? = null; private var fiberAt: Long? = null
    private var lanPrev: Triple<Long, Long, Long>? = null      // ultimi contatori della porta LAN (ripetitore)
    private val names = HashMap<String, String>()

    private fun reset() {
        static = null; staticAt = null; wlanServices = null; wlanInfo = emptyMap(); wlanAt = null; wlans = null
        hosts = null; hostsAt = null; hostList = null; guests = null; guestsCount = null; guestsAt = 0
        addon = null; addonAt = null; extIp = null; extIpAt = null; lastUptime = null; lastConnected = null
        meshAt = null; fiberAt = null; lanPrev = null; names.clear()
    }

    /** Dopo REBUILD_AFTER errori di fila si rilegge anche la descrizione dei servizi. */
    fun failed() = synchronized(lock) {
        fails++
        if (fails >= REBUILD_AFTER) { tr = null; fails = 0 }
    }

    private fun connection(box: FritzBox): Tr064 = synchronized(lock) {
        val k = Triple(box.host, box.user, box.password)
        val cur = tr
        if (cur != null && key == k) return cur
        val t = Tr064(k.first, k.second, k.third, port = port)
        t.load()
        if (key != k) reset()
        tr = t; key = k
        t
    }

    private fun call(t: Tr064, service: String, action: String) = synchronized(lock) { t.call(service, action) }

    /** Come _soft in probe.py: un errore di rete interrompe il riepilogo, un errore SOAP dà il valore di riserva. */
    private inline fun <T> soft(default: T, fn: () -> T): T = try { fn() } catch (e: IOException) { throw e } catch (e: Exception) { default }

    // ---- traffico: una chiamata per campione (contatori e velocità insieme)

    data class Counters(val ts: Double, val sent: Long?, val recv: Long?, val rateUp: Long?, val rateDown: Long?)

    fun addonInfos(box: FritzBox): Counters = synchronized(lock) {
        val t = connection(box)
        val info = t.call("WANCommonIFC1", "GetAddonInfos")
        var sent = info["NewX_AVM_DE_TotalBytesSent64"]?.toLongOrNull()
        var recv = info["NewX_AVM_DE_TotalBytesReceived64"]?.toLongOrNull()
        if (sent == null || recv == null) {                    // FRITZ!OS vecchi: contatori a 32 bit
            sent = t.call("WANCommonIFC1", "GetTotalBytesSent")["NewTotalBytesSent"]?.toLongOrNull()
            recv = t.call("WANCommonIFC1", "GetTotalBytesReceived")["NewTotalBytesReceived"]?.toLongOrNull()
        }
        addon = info; addonAt = clock(); fails = 0
        Counters(System.currentTimeMillis() / 1000.0, sent, recv,
            info["NewByteSendRate"]?.toLongOrNull(), info["NewByteReceiveRate"]?.toLongOrNull())
    }

    // ---- riepilogo allegato a ogni report

    /** Riepilogo del FRITZ!Box principale della configurazione (null se spento). */
    fun summary(cfg: ProbeConfig): JSONObject? = cfg.fritzBoxes().firstOrNull { it.id == "main" }?.let { summary(it) }

    fun summary(box: FritzBox): JSONObject {
        return try {
            val d = if (box.role == "wifi") buildWifiSummary(box) else buildSummary(box)
            fails = 0
            d
        } catch (e: Exception) {
            failed()
            Log.e(TAG, "FRITZ!Box ${box.host} non raggiungibile: ${e.message}")
            JSONObject().put("ok", false).put("error", (e.message ?: e.javaClass.simpleName).take(200))
        }
    }

    /** FRITZ!Box «solo Wi-Fi» (ripetitore o secondo FRITZ nella stessa casa): contano i client delle sue
     *  reti; Internet, traffico, ospiti e dispositivi li conosce il principale. */
    private fun buildWifiSummary(box: FritzBox): JSONObject {
        val t = connection(box)
        val mono = clock()
        val wl = readWlans(t, mono)                      // prima chiamata di rete: se non risponde, ci si ferma qui
        if (staticAt == null || mono - staticAt!! > SLOW_EVERY) {
            val dev = soft(emptyMap()) { call(t, "DeviceInfo1", "GetInfo") }
            static = JSONObject()
                .put("model", t.modelName ?: dev["NewModelName"] ?: JSONObject.NULL)
                .put("firmware", t.systemVersion ?: dev["NewSoftwareVersion"] ?: JSONObject.NULL)
                .put("device_uptime", dev["NewUpTime"]?.toLongOrNull() ?: JSONObject.NULL)
            staticAt = mono
        }
        val st = static!!
        val up0 = st.opt("device_uptime")
        val data = JSONObject().put("ok", true).put("model", st.opt("model")).put("firmware", st.opt("firmware"))
            .put("wlans", wl)
            .put("device_uptime", if (up0 is Number) up0.toLong() + (mono - staticAt!!) / 1000 else JSONObject.NULL)
        soft<JSONObject?>(null) { lanRates(t, mono) }?.let { r -> for (k in r.keys()) data.put(k, r.get(k)) }
        return data
    }

    /** Traffico della porta LAN del ripetitore (bit/s, media dall'ultimo riepilogo). */
    private fun lanRates(t: Tr064, mono: Long): JSONObject? {
        if ("LANEthernetInterfaceConfig1" !in t.services) return null
        val st = call(t, "LANEthernetInterfaceConfig1", "GetStatistics")
        val rx = st["NewBytesReceived"]?.toLongOrNull() ?: return null
        val tx = st["NewBytesSent"]?.toLongOrNull() ?: return null
        val prev = lanPrev
        lanPrev = Triple(mono, rx, tx)
        if (prev == null || mono - prev.first < 5_000) return null
        val dt = (mono - prev.first) / 1000.0
        fun rate(now: Long, before: Long): Any {
            var d = now - before
            if (d < 0 && before < (1L shl 32)) d += 1L shl 32       // contatore a 32 bit ripartito da zero
            return if (d >= 0) (d * 8 / dt).toLong() else JSONObject.NULL
        }
        return JSONObject().put("lan_rx_rate", rate(rx, prev.second)).put("lan_tx_rate", rate(tx, prev.third))
            .put("lan_dt", Math.round(dt * 10) / 10.0)
    }

    private fun buildSummary(box: FritzBox): JSONObject {
        val t = connection(box)
        val mono = clock()
        fun late() = clock() - mono > SUMMARY_BUDGET

        // prima chiamata: se il router non risponde, si capisce subito
        val status = soft<Map<String, String>?>(null) { call(t, "WANIPConn1", "GetStatusInfo") }
        if (staticAt == null || mono - staticAt!! > SLOW_EVERY) {
            val dev = soft(emptyMap()) { call(t, "DeviceInfo1", "GetInfo") }
            val link = soft(emptyMap()) { call(t, "WANCommonIFC1", "GetCommonLinkProperties") }
            static = JSONObject()
                .put("model", t.modelName ?: dev["NewModelName"] ?: JSONObject.NULL)
                .put("firmware", t.systemVersion ?: dev["NewSoftwareVersion"] ?: JSONObject.NULL)
                .put("device_uptime", dev["NewUpTime"]?.toLongOrNull() ?: JSONObject.NULL)
                .put("max_up", link["NewLayer1UpstreamMaxBitRate"]?.toLongOrNull() ?: JSONObject.NULL)
                .put("max_down", link["NewLayer1DownstreamMaxBitRate"]?.toLongOrNull() ?: JSONObject.NULL)
            staticAt = mono
        }
        val st = static!!
        val data = JSONObject().put("ok", true)
        for (k in listOf("model", "firmware", "max_up", "max_down")) data.put(k, st.opt(k))
        val up0 = st.opt("device_uptime")
        data.put("device_uptime", if (up0 is Number) up0.toLong() + (mono - staticAt!!) / 1000 else JSONObject.NULL)

        val connected: Boolean? = status?.let { it["NewConnectionStatus"] == "Connected" }
        val uptime = status?.get("NewUptime")?.toLongOrNull()
        val reconnected = uptime != null && lastUptime != null && uptime < lastUptime!!
        if (extIpAt == null || reconnected || connected != lastConnected || mono - extIpAt!! > SLOW_EVERY) {
            extIp = soft(null) { call(t, "WANIPConn1", "GetExternalIPAddress")["NewExternalIPAddress"] }
            extIpAt = mono
        }
        lastUptime = uptime; lastConnected = connected
        data.put("connected", connected ?: JSONObject.NULL)
            .put("connection_uptime", uptime ?: JSONObject.NULL)
            .put("external_ip", extIp ?: JSONObject.NULL)

        // velocità istantanea: riuso l'ultima lettura del traffico se recente
        val info = if (addonAt != null && mono - addonAt!! < 45_000) addon
        else soft<Map<String, String>?>(null) { call(t, "WANCommonIFC1", "GetAddonInfos") }
        data.put("rate_up", info?.get("NewByteSendRate")?.toLongOrNull()?.times(8) ?: JSONObject.NULL)
        data.put("rate_down", info?.get("NewByteReceiveRate")?.toLongOrNull()?.times(8) ?: JSONObject.NULL)

        if ((hostsAt == null || mono - hostsAt!! > MESH_EVERY) && !late()) {
            soft<Triple<Int, Int, Int>?>(null) { readHosts(t) }?.let { hosts = it; hostsAt = mono }
        }
        data.put("hosts_active", hosts?.second ?: JSONObject.NULL)
            .put("hosts_known", hosts?.first ?: JSONObject.NULL)
            .put("lan_active", hosts?.third ?: JSONObject.NULL)
        try {
            data.put("wlans", if (late() && wlans != null) wlans else readWlans(t, mono))
        } catch (e: IOException) { throw e } catch (e: Exception) {
            data.put("wlans_error", (e.message ?: "").take(200))
        }
        try {
            data.put("guests", if (late() && guests != null) guests else readGuests(t, data.optJSONArray("wlans"), mono))
        } catch (e: IOException) { throw e } catch (e: Exception) {
            data.put("guests_error", (e.message ?: "").take(200))
        }
        if ((meshAt == null || mono - meshAt!! > MESH_EVERY) && !late()) {
            meshAt = mono
            val byMac = HashMap<String, JSONObject>()
            try {
                readMesh(t, byMac)?.let { data.put("mesh", it) }
            } catch (e: IOException) { throw e } catch (e: Exception) {
                Log.i(TAG, "Mappa mesh del FRITZ!Box non disponibile: ${e.message}")
            }
            hostList?.let {
                data.put("netdev", netDevices(it, byMac))
                data.put("guest_hosts", guestHosts(it))
            }
        }
        if ((fiberAt == null || mono - fiberAt!! > MESH_EVERY) && !late()) {
            fiberAt = mono
            soft<JSONObject?>(null) { readFiber(t) }?.let { data.put("fiber", it) }
        }
        return data
    }

    /** Elenco completo dei dispositivi (X_AVM-DE_GetHostListPath): noti, attivi, attivi via cavo. */
    private fun readHosts(t: Tr064): Triple<Int, Int, Int> {
        val list = hostAttributes(t)
        hostList = list
        val active = list.filter { truthy(it["Active"]) }
        return Triple(list.size, active.size, active.count { (it["InterfaceType"] ?: "").equals("ethernet", true) })
    }

    private fun hostAttributes(t: Tr064): List<Map<String, String>> {
        val path = call(t, "Hosts1", "X_AVM-DE_GetHostListPath")["NewX_AVM-DE_HostListPath"]
            ?: throw Tr064Error("elenco dei dispositivi non disponibile")
        val doc = Tr064.xml(synchronized(lock) { t.get(path) })
        val items = doc.getElementsByTagName("Item")
        val out = ArrayList<Map<String, String>>(items.length)
        for (i in 0 until items.length) {
            val m = HashMap<String, String>()
            var n = (items.item(i) as Element).firstChild
            while (n != null) {
                if (n is Element) m[n.localName ?: n.nodeName] = n.textContent?.trim() ?: ""
                n = n.nextSibling
            }
            out += m
        }
        return out.sortedBy { it["Index"]?.toIntOrNull() ?: 0 }
    }

    /** Client collegati a ciascuna rete Wi-Fi attiva; l'ultima rete è quella ospiti. */
    private fun readWlans(t: Tr064, mono: Long): JSONArray {
        val services = wlanServices ?: t.services.keys.filter { it.startsWith("WLANConfiguration") }
            .sortedBy { it.removePrefix("WLANConfiguration").toIntOrNull() ?: 0 }.also { wlanServices = it }
        if (wlanAt == null || mono - wlanAt!! > SLOW_EVERY) {
            wlanInfo = services.associateWith { call(t, it, "GetInfo") }
            wlanAt = mono
        }
        val out = JSONArray()
        services.forEachIndexed { i, svc ->
            val info = wlanInfo[svc] ?: emptyMap()
            if (!truthy(info["NewEnable"])) return@forEachIndexed
            val clients = call(t, svc, "GetTotalAssociations")["NewTotalAssociations"]?.toIntOrNull() ?: 0
            val freq = info["NewX_AVM-DE_FrequencyBand"] ?: ""
            val ch = info["NewChannel"]?.toIntOrNull() ?: 0
            val band = when {
                freq.startsWith("24") -> "2,4 GHz"
                freq.startsWith("5") -> "5 GHz"
                freq.startsWith("6") -> "6 GHz"
                ch in 1..14 -> "2,4 GHz"
                ch > 0 -> "5 GHz"
                else -> ""
            }
            out.put(JSONObject().put("ssid", info["NewSSID"] ?: "").put("band", band).put("clients", clients)
                .put("guest", services.size > 1 && i == services.size - 1))
        }
        wlans = out
        return out
    }

    /** Dispositivi collegati alla rete ospiti: {mac, ip, name, signal}. L'elenco si rilegge solo se
     *  cambia il numero di client della rete ospiti, o dopo GUEST_EVERY. */
    private fun readGuests(t: Tr064, wl: JSONArray?, mono: Long): JSONArray {
        var count: Int? = null
        if (wl != null) for (i in 0 until wl.length()) {
            val w = wl.getJSONObject(i)
            if (w.optBoolean("guest")) count = w.optInt("clients")
        }
        if (count == 0) {
            guests = JSONArray(); guestsCount = 0; guestsAt = mono
            return guests!!
        }
        val cached = guests
        if (cached != null && count != null && count == guestsCount && mono - guestsAt < GUEST_EVERY) return cached
        val list = hostAttributes(t).filter { truthy(it["X_AVM-DE_Guest"]) && truthy(it["Active"]) && !it["MACAddress"].isNullOrEmpty() }
        val out = JSONArray()
        for (h in list.take(50)) {
            val mac = h["MACAddress"]!!.uppercase()
            h["HostName"]?.takeIf { it.isNotEmpty() }?.let { names[mac] = it }
            out.put(JSONObject().put("mac", mac).put("ip", h["IPAddress"] ?: JSONObject.NULL)
                .put("name", names[mac] ?: "").put("signal", JSONObject.NULL))
        }
        if (names.size > 500) names.clear()
        guests = out; guestsCount = count; guestsAt = mono
        return out
    }

    private fun readMesh(t: Tr064, byMac: MutableMap<String, JSONObject>): JSONObject? {
        val path = call(t, "Hosts1", "X_AVM-DE_GetMeshListPath")["NewX_AVM-DE_MeshListPath"]
            ?: throw Tr064Error("mappa mesh non disponibile")
        val topo = JSONObject(String(synchronized(lock) { t.get(path) }))
        return parseMesh(topo, byMac)
    }

    /** Stato della linea in fibra (X_AVM-DE_WANFiber1): tutte le azioni Get* senza argomenti. */
    private fun readFiber(t: Tr064): JSONObject? {
        if ("X_AVM-DE_WANFiber1" !in t.services) return null
        val out = JSONObject()
        for (name in synchronized(lock) { t.simpleGetActions("X_AVM-DE_WANFiber1") }) {
            val res = soft(emptyMap()) { call(t, "X_AVM-DE_WANFiber1", name) }
            for ((k, v) in res) {
                val key = fiberKey(k)
                if (!out.has(key) && v.length <= 100) out.put(key, typed(v))
                if (out.length() >= 30) break
            }
        }
        return if (fiberActive(out)) out else null
    }

    companion object {
        private const val TAG = "NetMonSonda"
        const val SLOW_EVERY = 600_000L
        const val GUEST_EVERY = 300_000L
        const val SUMMARY_BUDGET = 15_000L
        const val REBUILD_AFTER = 3
        const val MESH_EVERY = 300_000L
        const val MESH_NODES = 10
        const val MESH_CLIENTS = 60
        const val WEAK_DBM = -75
        const val WEAK_KBIT = 30_000
        const val NETDEV_MAX = 200
        const val GUEST_HOSTS_MAX = 100            // ospiti noti al FRITZ!Box, anche scollegati
        const val GUEST_NET = "192.168.189."       // rete ospiti del FRITZ!Box, sempre questa

        fun truthy(v: Any?) = v == true || v == 1 || v == "1" || v == "true" || v == "True"

        private fun int(v: Any?): Int? = when (v) {
            is Number -> v.toInt()
            is String -> v.trim().toIntOrNull()
            else -> null
        }

        /** Testo TR-064 come valore JSON: numeri e booleani riconosciuti, il resto come testo. */
        fun typed(v: String): Any = v.toLongOrNull() ?: v.toDoubleOrNull()?.takeIf { v.contains('.') } ?: v

        fun fiberKey(k: String) = k.removePrefix("New").replace(Regex("^X_AVM[-_]DE_"), "").take(40)

        fun fiberActive(values: JSONObject): Boolean {
            for (k in values.keys()) {
                when (val v = values.opt(k)) {
                    is Boolean -> continue
                    is Number -> if (v.toDouble() != 0.0) return true
                    is String -> if (v.trim().lowercase() !in setOf("", "0", "unknown", "none", "n/a", "-", "disabled")) return true
                }
            }
            return false
        }

        private fun band(iface: JSONObject): String {
            if (iface.optString("type").uppercase() == "LAN") return "cavo"
            val name = iface.optString("name").uppercase()
            for ((tag, b) in listOf("2G" to "2,4 GHz", "2.4" to "2,4 GHz", "5G" to "5 GHz", "6G" to "6 GHz")) {
                if (tag in name) return b
            }
            val ch = int(iface.opt("current_channel")) ?: 0
            return if (ch in 1..14) "2,4 GHz" else if (ch != 0) "5 GHz" else "Wi-Fi"
        }

        private fun dbm(link: JSONObject): Int? {
            for (k in listOf("rx_rcpi", "tx_rcpi")) {
                val v = int(link.opt(k))
                if (v != null && v in 1..220) return (v / 2.0 - 110).roundToInt()
            }
            return null
        }

        private fun rate(l: JSONObject, key: String): Int? =
            listOfNotNull(int(l.opt("${key}_rx")), int(l.opt("${key}_tx"))).filter { it >= 0 }.maxOrNull()

        private fun objects(a: JSONArray?): List<JSONObject> =
            if (a == null) emptyList() else (0 until a.length()).mapNotNull { a.optJSONObject(it) }

        /** Riassunto della mappa mesh, come parse_mesh() in probe.py. byMac: MAC -> nodo, banda, segnale,
         *  velocità di ogni dispositivo, per l'elenco dei dispositivi in rete (i MAC non vanno al server). */
        fun parseMesh(topo: JSONObject, byMac: MutableMap<String, JSONObject>? = null): JSONObject? {
            val nodes = LinkedHashMap<String, JSONObject>()
            for (n in objects(topo.optJSONArray("nodes"))) n.optString("uid").takeIf { it.isNotEmpty() }?.let { nodes[it] = n }
            val ifaceOf = HashMap<String, Pair<String, JSONObject>>()
            for ((uid, n) in nodes) for (i in objects(n.optJSONArray("node_interfaces"))) {
                i.optString("uid").takeIf { it.isNotEmpty() }?.let { ifaceOf[it] = uid to i }
            }
            data class Link(val a: Pair<String, JSONObject>, val b: Pair<String, JSONObject>, val l: JSONObject)
            val links = ArrayList<Link>()
            val seen = HashSet<String>()
            for ((_, n) in nodes) for (i in objects(n.optJSONArray("node_interfaces"))) {
                for (l in objects(i.optJSONArray("node_links"))) {
                    val lid = l.optString("uid").ifEmpty { l.optString("node_interface_1_uid") + "|" + l.optString("node_interface_2_uid") }
                    if (lid in seen || l.optString("state", "CONNECTED").uppercase() != "CONNECTED") continue
                    seen += lid
                    val a = ifaceOf[l.optString("node_interface_1_uid")]
                    val b = ifaceOf[l.optString("node_interface_2_uid")]
                    if (a != null && b != null && a.first != b.first) links += Link(a, b, l)
                }
            }
            val meshed = nodes.filter { (_, n) -> truthy(n.opt("is_meshed")) ||
                n.optString("mesh_role").lowercase() in setOf("master", "slave") }.keys
            val master = meshed.firstOrNull { nodes[it]!!.optString("mesh_role").lowercase() == "master" } ?: return null

            val parent = linkedMapOf<String, String?>(master to null)
            val uplink = HashMap<String, JSONObject>()
            val todo = ArrayDeque(listOf(master))
            while (todo.isNotEmpty()) {
                val cur = todo.removeFirst()
                for (lk in links) for ((me, other) in listOf(lk.a to lk.b, lk.b to lk.a)) {
                    if (me.first == cur && other.first in meshed && other.first !in parent) {
                        parent[other.first] = cur
                        uplink[other.first] = JSONObject()
                            .put("type", if (me.second.optString("type") != "LAN") band(me.second) else band(other.second))
                            .put("rate", rate(lk.l, "cur_data_rate") ?: JSONObject.NULL)
                            .put("max", rate(lk.l, "max_data_rate") ?: JSONObject.NULL)
                            .put("signal", dbm(lk.l) ?: JSONObject.NULL)
                        todo.addLast(other.first)
                    }
                }
            }
            val clients = parent.keys.associateWith { ArrayList<JSONObject>() }
            for ((uid, n) in nodes) {
                if (uid in meshed) continue
                var best: Triple<Pair<String, JSONObject>, JSONObject, Boolean>? = null
                for (lk in links) for ((me, other) in listOf(lk.a to lk.b, lk.b to lk.a)) {
                    if (me.first == uid && other.first in parent) {
                        val wifi = lk.l.optString("type").uppercase() == "WLAN" || other.second.optString("type") == "WLAN"
                        if (best == null || (wifi && !best.third)) best = Triple(other, lk.l, wifi)
                    }
                }
                val (other, l, wifi) = best ?: continue
                val b = if (wifi) band(other.second) else "cavo"
                val sig = dbm(l); val cur = rate(l, "cur_data_rate")
                val nodeName = nodes[other.first]!!.optString("device_name").take(40)
                val mac = n.optString("device_mac_address")
                if (byMac != null && mac.isNotEmpty()) byMac[mac.lowercase()] = JSONObject().put("node", nodeName)
                    .put("band", b).put("signal", sig ?: JSONObject.NULL).put("rate", cur ?: JSONObject.NULL)
                val weak = wifi && ((sig != null && sig <= WEAK_DBM) || (sig == null && cur != null && cur in 1 until WEAK_KBIT))
                clients.getValue(other.first) += JSONObject()
                    .put("name", n.optString("device_name").ifEmpty { mac.ifEmpty { "?" } }.take(40))
                    .put("band", b).put("rate", cur ?: JSONObject.NULL).put("signal", sig ?: JSONObject.NULL).put("weak", weak)
            }
            val order = listOf(master) + parent.keys.filter { it != master }
            val out = JSONArray()
            for (uid in order.take(MESH_NODES)) {
                val n = nodes[uid]!!
                val cl = clients.getValue(uid).sortedWith(compareBy({ it.optString("band") != "cavo" }, { it.optString("name").lowercase() }))
                out.put(JSONObject().put("name", n.optString("device_name").ifEmpty { "FRITZ!" }.take(40))
                    .put("model", n.optString("device_model").take(40))
                    .put("master", uid == master)
                    .put("up", uplink[uid] ?: JSONObject.NULL)
                    .put("parent", parent[uid]?.let { nodes[it]!!.optString("device_name").take(40) } ?: "")
                    .put("clients", JSONArray(cl.take(MESH_CLIENTS)))
                    .put("more", maxOf(0, cl.size - MESH_CLIENTS)))
            }
            return JSONObject().put("nodes", out).put("clients", parent.keys.sumOf { clients.getValue(it).size })
        }

        /**
         * Ospiti noti al FRITZ!Box, anche scollegati: MAC, nome e ultimo IP, come guest_hosts() in probe.py.
         * Il server li usa per dare un nome agli ospiti in «Non avvisare per questi dispositivi» senza
         * aspettare che si ricolleghino. Solo gli ospiti: dei dispositivi di casa il MAC non esce dalla sonda.
         */
        fun guestHosts(hosts: List<Map<String, String>>): JSONArray {
            val out = JSONArray()
            for (h in hosts) {
                if (out.length() >= GUEST_HOSTS_MAX) break
                val mac = (h["MACAddress"] ?: "").uppercase()
                val ip = (h["IPAddress"] ?: "").take(45)
                val name = (h["HostName"] ?: "").take(60)
                if (mac.isNotEmpty() && (name.isNotEmpty() || ip.isNotEmpty()) &&
                    (truthy(h["X_AVM-DE_Guest"]) || ip.startsWith(GUEST_NET))) {
                    out.put(JSONObject().put("mac", mac).put("name", name).put("ip", ip))
                }
            }
            return out
        }

        /** Dispositivi noti al FRITZ!Box per la pagina «Dispositivi in rete», come net_devices() in probe.py. */
        fun netDevices(hosts: List<Map<String, String>>, byMac: Map<String, JSONObject>): JSONArray {
            val out = ArrayList<JSONObject>()
            for (h in hosts) {
                val mac = (h["MACAddress"] ?: "").lowercase()
                val m = byMac[mac]
                val mBand = m?.optString("band")?.takeIf { it.isNotEmpty() }
                val itype = (h["InterfaceType"] ?: "").lowercase()
                val wifi = itype.startsWith("802.11") || (mBand != null && mBand != "cavo")
                val lan = !wifi && (itype == "ethernet" || mBand == "cavo")
                val active = truthy(h["Active"])
                val speed = int(h["X_AVM-DE_Speed"])
                val mRate = m?.opt("rate") as? Number
                val rate = if (mRate != null && mRate.toInt() != 0) (mRate.toDouble() / 1000).roundToInt()
                    else if (speed != null && speed > 0) speed else null
                val port = int(h["X_AVM-DE_Port"])
                out += JSONObject()
                    .put("name", (h["HostName"] ?: "").take(60))
                    .put("ip", (h["IPAddress"] ?: "").take(45))
                    .put("on", active)
                    .put("via", if (wifi) "wifi" else if (lan) "lan" else "")
                    .put("port", if (lan && port != null && port in 1..64) port else JSONObject.NULL)
                    .put("node", m?.optString("node")?.takeIf { it.isNotEmpty() } ?: JSONObject.NULL)
                    .put("band", if (wifi) mBand ?: JSONObject.NULL else JSONObject.NULL)
                    .put("signal", if (wifi) m?.opt("signal") ?: JSONObject.NULL else JSONObject.NULL)
                    .put("rate", if (active) rate ?: JSONObject.NULL else JSONObject.NULL)
                    .put("model", (h["X_AVM-DE_Model"] ?: "").take(60))
                    .put("guest", truthy(h["X_AVM-DE_Guest"]))
            }
            out.sortWith(compareBy({ !it.optBoolean("on") }, { it.optString("name").lowercase() }))
            return JSONArray(out.take(NETDEV_MAX))
        }
    }
}

/**
 * Traffico Internet dei FRITZ!Box principali, come TrafficSampler in probe.py: ognuno letto con il suo
 * intervallo (routerEvery), campioni [ts, up bit/s, down bit/s, durata s] tenuti per FRITZ!Box fino al
 * report successivo (al massimo 5000 ciascuno). I FRITZ «solo Wi-Fi» non hanno traffico Internet.
 */
class TrafficSampler(private val fritzFor: (String) -> Fritz,
                     private val mobile: (ProbeConfig) -> List<Pair<String, MobileRouter>> = { emptyList() }) {
    private class State(var prev: Triple<Double, Long, Long>? = null, var due: Long = 0, var downUntil: Long = 0,
                        var lastError: Long = 0, val samples: ArrayDeque<JSONArray> = ArrayDeque(), var seen: Double = 0.0)
    private val boxes = HashMap<String, State>()

    /** Campioni raccolti dall'ultimo report, per id del FRITZ!Box. */
    @Synchronized
    fun take(): Map<String, JSONArray> {
        val out = LinkedHashMap<String, JSONArray>()
        for ((id, st) in boxes) if (st.samples.isNotEmpty()) {
            out[id] = JSONArray(st.samples.toList())
            st.samples.clear()
        }
        return out
    }

    /** Legge i FRITZ!Box di turno; restituisce i millisecondi da aspettare prima del prossimo giro. */
    fun step(cfg: ProbeConfig, now: Long = SystemClock.elapsedRealtime()): Long {
        val active = cfg.fritzBoxes().filter { it.role == "main" && cfg.routerEvery(it.id) > 0 }
        // router 4G/5G: stesso storico, id «zte» e «tplink»
        val routers = runCatching { mobile(cfg) }.getOrDefault(emptyList())
        synchronized(this) { boxes.keys.retainAll(active.map { it.id }.toSet() + routers.map { it.first }) }
        if (active.isEmpty() && routers.isEmpty()) return 30_000
        for ((id, router) in routers) {
            val st = synchronized(this) { boxes.getOrPut(id) { State() } }
            if (now < st.due) continue
            st.due = now + MOBILE_CHECK * 1000L
            // nessuna richiesta in più al router: i contatori arrivano con il riepilogo (uno al controllo)
            val snap = router.countersSnapshot() ?: continue
            if (snap.ts <= st.seen) continue                  // nessun riepilogo nuovo dall'ultimo campione
            st.seen = snap.ts
            add(id, snap, MOBILE_CHECK)
        }
        for (box in active) {
            val st = synchronized(this) { boxes.getOrPut(box.id) { State() } }
            val every = maxOf(2, cfg.routerEvery(box.id))
            if (now >= st.due && now >= st.downUntil) {
                sample(box, st, every, now)
                st.due = now + every * 1000L
            }
        }
        val ids = active.map { it.id } + routers.map { it.first }
        val next = synchronized(this) { ids.minOf { maxOf(boxes[it]?.due ?: now, boxes[it]?.downUntil ?: now) } }
        return (next - now).coerceIn(500L, 30_000L)
    }

    private fun sample(box: FritzBox, st: State, every: Int, now: Long) {
        val c = try {
            fritzFor(box.id).addonInfos(box)
        } catch (e: Exception) {
            fritzFor(box.id).failed()
            synchronized(this) { st.prev = null }
            st.downUntil = now + RETRY_AFTER
            if (System.currentTimeMillis() - st.lastError > 300_000) {     // un messaggio ogni 5 minuti al massimo
                st.lastError = System.currentTimeMillis()
                Log.e("NetMonSonda", "Lettura del traffico dal FRITZ!Box ${box.name.ifEmpty { box.host }} non riuscita: ${e.message}")
            }
            return
        }
        add(box.id, c, every)
    }

    @Synchronized
    internal fun add(id: String, c: Fritz.Counters, every: Int) {
        val st = boxes.getOrPut(id) { State() }
        val p = st.prev
        val dt: Double; val up: Double; val down: Double
        if (p != null && c.sent != null && c.recv != null && c.sent >= p.second && c.recv >= p.third && c.ts > p.first) {
            dt = c.ts - p.first                               // media reale dai contatori: coglie i picchi brevi
            up = (c.sent - p.second) * 8 / dt; down = (c.recv - p.third) * 8 / dt
        } else {
            dt = every.toDouble()                              // primo campione o contatori azzerati
            up = (c.rateUp ?: 0) * 8.0; down = (c.rateDown ?: 0) * 8.0
        }
        st.prev = if (c.sent != null && c.recv != null) Triple(c.ts, c.sent, c.recv) else null
        st.samples.addLast(JSONArray().put(Math.round(c.ts * 10) / 10.0).put(Math.round(up)).put(Math.round(down))
            .put(Math.round(dt * 10) / 10.0))
        while (st.samples.size > TRAFFIC_MAX) st.samples.removeFirst()
    }

    companion object {
        const val TRAFFIC_MAX = 5000
        const val RETRY_AFTER = 60_000L
        const val MOBILE_CHECK = 10           // secondi: controllo dei contatori già letti dal riepilogo dei router 4G/5G
    }
}
