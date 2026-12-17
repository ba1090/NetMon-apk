package net.netmonhome.sonda

import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Router 4G/5G TP-Link con la pagina web cifrata «GDPR» (Archer NX200, NX200-Outdoor, MR…), come
 * TplinkRouter in sysops.py:
 *   1. POST /cgi/getGDPRParm -> var ee="010001"; var nn="…"; var seq="…";  (chiave RSA a 512 bit)
 *   2. chiave e vettore AES-128-CBC (16 cifre ciascuno) mandati firmati con l'accesso:
 *      POST /cgi_gdpr?9 «sign=<RSA>\r\ndata=<AES base64>\r\n»; sign è RSA senza riempimento, a blocchi,
 *      di «key=K&iv=I&h=MD5(utente+password)&s=seq+len(data)» (senza key e iv nelle richieste successive).
 *   3. GET / con il cookie della sessione dà il token per l'intestazione TokenID.
 *   4. letture: {"data":{campo:"",…,"stack":…},"operation":"go"|"gl","oid":"DEV2_…"} cifrato allo stesso modo.
 * Il router tiene un solo accesso alla volta: la sonda entra, legge ed esce. Se qualcuno è già nella
 * pagina del router aspetta 5 minuti prima di entrare (e scollegarlo).
 */
class Tplink(
    private val host: String,
    private val password: String,
    user: String = "",
    private val timeoutMs: Int = 8000,
    private val port: Int = 80,
    private val clock: () -> Long = SystemClock::elapsedRealtime,     // ms, monotono
) : MobileRouter {
    private val user = user.trim()
    private val lock = Any()
    private var cookies = LinkedHashMap<String, String>()
    private var token = ""
    private var key = ""
    private var iv = ""
    private var nn = ""
    private var ee = ""
    private var h = ""
    private var seq = 0L
    private var loggedIn = false                 // la nostra sessione è (forse) ancora aperta nel router
    private var badUntil = 0L
    private var downUntil = 0L
    private var backoff = 0
    private var busySince = 0L                   // da quando qualcuno è nella pagina web del router (0 = nessuno)
    private var lastGood: Pair<Double, JSONObject>? = null
    @Volatile private var snapshot: Fritz.Counters? = null
    private var slow: Slow? = null
    private var loginError: String? = null

    /** Firmware, operatore e interfaccia Internet: si rileggono ogni SLOW secondi. */
    private class Slow(val at: Long, val info: JSONObject, val prof: JSONObject, val stack: String?, val ip: String)

    // ---- HTTP
    private fun hostPort() = Mob.hostPort(host, port)

    /** Richiesta al router. auth=false: senza il cookie della sessione (getBusy e getGDPRParm con il
     *  cookie di una sessione aperta rispondono 406). */
    private fun http(method: String, path: String, body: String = "", headers: Map<String, String> = emptyMap(),
                     auth: Boolean = true): String {
        val hd = linkedMapOf("Referer" to "http://${hostPort()}/", "Content-Type" to "text/plain",
            "User-Agent" to "netmon")
        if (cookies.isNotEmpty() && auth) hd["Cookie"] = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
        hd.putAll(headers)
        val r = Mob.http("http://${hostPort()}$path", method, if (method == "POST") body.toByteArray() else null, hd, timeoutMs)
        cookies.putAll(r.cookies)
        if (r.status != 200) throw RouterError("il router risponde con l'errore HTTP ${r.status}")
        return r.body
    }

    private fun cipher(mode: Int) = Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
        init(mode, SecretKeySpec(key.toByteArray(), "AES"), IvParameterSpec(this@Tplink.iv.toByteArray()))
    }

    private fun enc(text: String, login: Boolean = false): String {
        val data = Base64.getEncoder().encodeToString(cipher(Cipher.ENCRYPT_MODE).doFinal(text.toByteArray()))
        val sig = (if (login) "key=$key&iv=$iv&" else "") + "h=$h&s=${seq + data.length}"
        return "sign=${rsa(sig, nn, ee)}\r\ndata=$data\r\n"
    }

    private fun dec(text: String): String = try {
        String(cipher(Cipher.DECRYPT_MODE).doFinal(Base64.getDecoder().decode(text.trim())), Charsets.UTF_8)
    } catch (e: Exception) {
        if (e is IOException) throw e
        throw RouterError("risposta del router non decifrabile (sessione scaduta?)")
    }

    // ---- accesso
    /** True se qualcuno ha un accesso aperto nella pagina web del router. */
    fun busy(): Boolean = js(http("POST", "/cgi/getBusy", auth = false), "isLogined") == "1"

    private fun login() {
        val page = http("GET", "/", auth = false)
        if (js(page, "forbidFlag") == "1") {
            throw RouterError("troppi tentativi sbagliati: il router ha bloccato l'accesso per qualche minuto")
        }
        val u = user.ifEmpty { if (js(page, "adminType") == "admin") "admin" else "user" }
        val t = http("POST", "/cgi/getGDPRParm", auth = false)
        val e = js(t, "ee")
        val n = js(t, "nn")
        val s = js(t, "seq")
        if (e.isNullOrEmpty() || n == null || s.isNullOrEmpty() || !s.all { it in '0'..'9' } || s.length > 18 ||
            !Regex("[0-9A-Fa-f]{64,1024}").matches(n)) {
            throw RouterError("il router non risponde come un TP-Link con la pagina cifrata (getGDPRParm assente)")
        }
        ee = e; nn = n; seq = s.toLong()
        val rnd = SecureRandom()
        key = (1..16).joinToString("") { rnd.nextInt(10).toString() }
        iv = (1..16).joinToString("") { rnd.nextInt(10).toString() }
        h = MessageDigest.getInstance("MD5").digest((u + password).toByteArray()).joinToString("") { "%02x".format(it) }
        cookies = LinkedHashMap()
        token = ""
        val b64 = Base64.getEncoder()
        val body = obj("data" to obj("UserName" to str(b64.encodeToString(u.toByteArray())),
            "Passwd" to str(b64.encodeToString(password.toByteArray())), "Action" to str("1"),
            "stack" to str(STACK0), "pstack" to str(STACK0)), "operation" to str("cgi"), "oid" to str("/cgi/login"))
        loggedIn = true                       // da qui la sessione può esistere: il logout si fa comunque
        val r = dec(http("POST", "/cgi_gdpr?9", enc(body + "\r\n", true), mapOf("TokenID" to "")))
        val ret = js(r, "\$.ret") ?: ""
        if (ret != "0") {
            var err = RESULTS[ret] ?: "accesso rifiutato dal router (risposta ${ret.ifEmpty { "vuota" }})"
            if (ret == "71233" && user.isEmpty()) err += " (utente «$u»)"
            loginError = err
            badUntil = clock() + LOGIN_RETRY * 1000L
            throw RouterError(err)
        }
        loginError = null
        token = js(http("GET", "/"), "token") ?: ""
        if (token.isEmpty()) throw RouterError("accesso riuscito ma il router non dà il token della sessione")
    }

    private fun logout() {
        if (!loggedIn) return
        try {
            val body = obj("data" to obj("stack" to str(STACK0), "pstack" to str(STACK0)), "operation" to str("cgi"),
                "oid" to str("/cgi/logout"))
            http("POST", "/cgi_gdpr?9", enc(body + "\r\n"), mapOf("TokenID" to token))
            loggedIn = false
        } catch (e: IOException) {
            // resta loggedIn: al prossimo giro non conta come «altro accesso»
        } catch (e: RouterError) {
        }
        cookies = LinkedHashMap()
        token = ""
    }

    /** Lettura di un oggetto (op «go») o di una lista («gl») del router. */
    private fun dm(op: String, oid: String, fields: List<String> = emptyList(), stack: String = STACK0): Any {
        val data = fields.map { it to str("") } + listOf("stack" to str(stack), "pstack" to str(STACK0))
        val body = obj("data" to obj(*data.toTypedArray()), "operation" to str(op), "oid" to str(oid)) + "\r\n"
        val text = dec(http("POST", "/cgi_gdpr?9", enc(body), mapOf("TokenID" to token)))
        val o = try { JSONObject(text) } catch (e: JSONException) {
            throw RouterError("risposta del router non valida per $oid")
        }
        if (o.opt("success") != true) {
            throw RouterError("il router rifiuta la lettura di $oid (errore ${Mob.str(o.opt("errorcode")).ifEmpty { "None" }})")
        }
        val out = o.opt("data")
        return if (op == "gl") {
            val list = ArrayList<JSONObject>()
            if (out is JSONArray) for (i in 0 until out.length()) (out.opt(i) as? JSONObject)?.let { list += it }
            list
        } else out as? JSONObject ?: JSONObject()
    }

    private fun go(oid: String, fields: List<String>, stack: String = STACK0) = dm("go", oid, fields, stack) as JSONObject

    @Suppress("UNCHECKED_CAST")
    private fun gl(oid: String, fields: List<String>) = dm("gl", oid, fields) as List<JSONObject>

    /** Interfaccia Internet (quella mobile, non la LAN, attiva) e il suo indirizzo IPv4. */
    private fun wan(): Pair<String?, String> {
        var stack: String? = null
        for (it in gl("DEV2_IP_INTF", listOf("status", "X_TP_ConnType", "X_TP_ConnName"))) {
            if (Mob.str(it.opt("status")) == "Up" && Mob.str(it.opt("X_TP_ConnType")).uppercase() != "LAN") {
                stack = Mob.str(it.opt("stack"))
                break
            }
        }
        var ip = ""
        if (!stack.isNullOrEmpty()) {
            val first = stack.split(",")[0]
            for (a in gl("DEV2_IP_INTF_V4ADDR", listOf("IPAddress"))) {
                val addr = Mob.str(a.opt("IPAddress"))
                if (Mob.str(a.opt("stack")).split(",")[0] == first && addr != "" && addr != "0.0.0.0") {
                    ip = addr
                    break
                }
            }
        }
        return stack to ip
    }

    private fun readAll(): JSONObject {
        val now = clock()
        var sl = slow
        if (sl == null || now - sl.at > SLOW * 1000L) {
            val info = go("DEV2_DEV_INFO", listOf("softwareVersion", "modelName"))
            val prof = go("DEV2_LTE_PROF_STAT", listOf("ispName", "spn"), "1,0,0,0,0,0")
            val (stack, ip) = try { wan() } catch (e: RouterError) { null to "" }
            sl = Slow(now, info, prof, stack, ip)
            slow = sl
        }
        val link = go("DEV2_LTE_LINK_CFG", listOf("simStatus", "networkType", "roamingStatus", "connectStatus"), "1,0,0,0,0,0")
        val cells = gl("DEV2_LTE_SERVING_CELL_INFO", listOf("networkType", "cellConnectionStatus", "band", "cid", "PCI",
            "RSRP", "RSRQ", "SNR", "RSSI", "SSRSRP", "SSRSRQ", "SSSINR"))
        val intf = go("DEV2_XTP_LTE_INTF_CFG", listOf("curRxSpeed", "curTxSpeed", "totalStatistics", "enableDataLimit",
            "dataLimit", "warningPercent"), "1,0,0,0,0,0")
        val out = summaryFrom(link, cells, intf, sl.prof, sl.info, sl.ip)
        if (!sl.stack.isNullOrEmpty()) {
            try {
                val st = go("DEV2_IP_INTF_STATS", listOf("bytesSent", "bytesReceived"), sl.stack)
                val tx = Mob.int(st.opt("bytesSent"))
                val rx = Mob.int(st.opt("bytesReceived"))
                if (tx != null && rx != null) {
                    snapshot = Fritz.Counters(System.currentTimeMillis() / 1000.0, tx, rx,
                        Mob.int(intf.opt("curTxSpeed")), Mob.int(intf.opt("curRxSpeed")))
                    out.put("connected", true)
                }
            } catch (e: RouterError) {
                slow = null                    // interfaccia cambiata: si cerca di nuovo al prossimo giro
            }
        }
        return out
    }

    /** Ultimo riepilogo completo (al massimo di un'ora fa) con la sua ora e la nota, o solo la nota. */
    private fun stale(note: String): JSONObject {
        val g = lastGood
        if (g != null && System.currentTimeMillis() / 1000.0 - g.first < 3600) {
            return JSONObject(g.second.toString()).put("stale_at", g.first).put("login_error", note)
        }
        return JSONObject().put("ok", true).put("login_error", note).put("lte", JSONObject()).put("nr", JSONObject())
    }

    override fun summary(): JSONObject = synchronized(lock) {
        val now = clock()
        if (now < downUntil) {
            throw RouterError("il router non rispondeva: nuova prova tra ${maxOf(1L, Math.round((downUntil - now) / 60_000.0))} min")
        }
        if (password.isEmpty()) return stale("senza password il router non dà i dati: indicala nella pagina della sonda")
        if (now < badUntil) return stale(loginError ?: RESULTS.getValue("71233"))
        try {
            // Un solo accesso alla volta: se qualcuno (non la sonda) è nella pagina del router, la sonda
            // aspetta YIELD secondi; poi entra comunque (chi è dentro viene scollegato).
            if (busy() && !loggedIn) {
                if (busySince == 0L) busySince = now
                if (now - busySince < Mob.YIELD * 1000L) {
                    backoff = 0
                    val left = maxOf(1L, Math.round((Mob.YIELD * 1000L - (now - busySince)) / 60_000.0))
                    return stale("la pagina web del router è aperta da un altro accesso: per non scollegarlo la sonda non entra per $left min")
                }
            }
            busySince = 0L
            val out = try {
                login()
                readAll()
            } finally {
                logout()
            }
            backoff = 0
            lastGood = System.currentTimeMillis() / 1000.0 to JSONObject(out.toString())
            return out
        } catch (e: RouterError) {
            backoff = 0
            val le = loginError
            if (le != null && e.message == le) return stale(le)
            throw e
        } catch (e: IOException) {
            backoff = minOf(Mob.BACKOFF_MAX, maxOf(Mob.BACKOFF_MIN, backoff * 2))
            downUntil = clock() + backoff * 1000L
            throw e
        }
    }

    override fun countersSnapshot(): Fritz.Counters? = snapshot

    /** Per i test: come se l'altro accesso fosse iniziato `ms` millisecondi prima. */
    internal fun busyFor(ms: Long) { busySince -= ms }
    internal val waitingSince get() = busySince

    companion object {
        const val LOGIN_RETRY = 900        // password rifiutata: si riprova solo dopo 15 minuti
        const val SLOW = 600               // firmware, operatore e interfaccia Internet: ogni 10 minuti
        const val STACK0 = "0,0,0,0,0,0"
        val RESULTS = mapOf(
            "71233" to "utente o password non accettati dal router",
            "71234" to "accesso rifiutato dal router (richiesta non valida)",
        )

        /** JSON compatto come json.dumps(…, separators=(",", ":")) di Python (org.json scrive «\/»). */
        internal fun str(s: String): String {
            val b = StringBuilder("\"")
            for (c in s) when {
                c == '"' -> b.append("\\\"")
                c == '\\' -> b.append("\\\\")
                c == '\n' -> b.append("\\n")
                c == '\r' -> b.append("\\r")
                c == '\t' -> b.append("\\t")
                c < ' ' || c.code > 0x7e -> b.append("\\u%04x".format(c.code))
                else -> b.append(c)
            }
            return b.append('"').toString()
        }

        internal fun obj(vararg kv: Pair<String, String>): String =
            kv.joinToString(",", "{", "}") { "${str(it.first)}:${it.second}" }

        /** Valore di «var nome="…";» o «$.ret=…;» nel testo JavaScript del router, null se manca. */
        fun js(text: String, name: String): String? =
            Regex("(?<![\\w$.])" + Regex.escape(name) + "\\s*=\\s*\"?([^\";\\r\\n]*)\"?\\s*;").find(text)?.groupValues?.get(1)

        /** RSA senza riempimento come la pagina del router: blocchi della lunghezza della chiave, zeri in coda. */
        fun rsa(text: String, nn: String, ee: String): String {
            val n = BigInteger(nn, 16)
            val e = BigInteger(ee, 16)
            val nb = (n.bitLength() + 7) / 8
            val raw = text.toByteArray()
            val out = StringBuilder()
            var i = 0
            while (i < raw.size) {
                val block = raw.copyOfRange(i, minOf(raw.size, i + nb)).copyOf(nb)
                out.append(BigInteger(1, block).modPow(e, n).toString(16).padStart(nb * 2, '0'))
                i += nb
            }
            return out.toString()
        }

        private fun tpNum(v: Any?, lo: Double, hi: Double, div: Double = 1.0): Double? {
            val x = Mob.num(v, -1e18, 1e18) ?: return null
            val y = Mob.round1(x / div)
            return if (y in lo..hi) y else null
        }

        /** Celle in uso (cellConnectionStatus 1): (4G, 5G, altre 4G). networkType 3/7 = LTE, 8 = 5G NR. */
        fun cells(list: List<JSONObject>): Triple<JSONObject?, JSONObject?, List<JSONObject>> {
            var lte: JSONObject? = null
            var nr: JSONObject? = null
            val more = ArrayList<JSONObject>()
            for (c in list) {
                if (Mob.str(c.opt("cellConnectionStatus")) != "1") continue
                when (Mob.str(c.opt("networkType"))) {
                    "8" -> if (nr == null) nr = c
                    "3", "7" -> if (lte == null) lte = c else more += c
                }
            }
            return Triple(lte, nr, more)
        }

        private fun cellId(v: Any?): String {
            val s = Mob.text(v, 20)
            return if (s in setOf("", "0", "268435455", "4294967295")) "" else s    // 0xFFFFFFF: cella non nota
        }

        /** Riepilogo per il server, nello stesso formato del router ZTE (tplink_summary_from). */
        fun summaryFrom(link: JSONObject, cellList: List<JSONObject>, intf: JSONObject, prof: JSONObject = JSONObject(),
                        info: JSONObject = JSONObject(), ip: String = ""): JSONObject {
            val (lte, nr, more) = cells(cellList)
            val lsig = if (lte == null) JSONObject() else Mob.compact(linkedMapOf(
                "rsrp" to tpNum(lte.opt("RSRP"), -160.0, -20.0), "rsrq" to tpNum(lte.opt("RSRQ"), -40.0, 10.0),
                "sinr" to tpNum(lte.opt("SNR"), -30.0, 60.0, 10.0), "rssi" to tpNum(lte.opt("RSSI"), -130.0, 0.0),
                "band" to Mob.text(lte.opt("band"), 10), "pci" to Mob.text(lte.opt("PCI"), 10), "cell" to cellId(lte.opt("cid"))))
            val nsig = if (nr == null) JSONObject() else {
                val band = Mob.text(nr.opt("band"), 10)
                Mob.compact(linkedMapOf(
                    "rsrp" to tpNum(nr.opt("SSRSRP"), -160.0, -20.0), "rsrq" to tpNum(nr.opt("SSRSRQ"), -40.0, 10.0),
                    "sinr" to tpNum(nr.opt("SSSINR"), -30.0, 60.0, 10.0),
                    "band" to (if (band.isNotEmpty() && band.all { it in '0'..'9' } && band != "0") "n$band" else band),
                    "pci" to Mob.text(nr.opt("PCI"), 10), "cell" to cellId(nr.opt("cid"))))
            }
            val kind = Mob.str(link.opt("networkType"))
            val network = when {
                nr != null && lte != null -> "5G NSA"
                nr != null || kind == "8" -> if (lte == null) "5G SA" else "5G NSA"
                kind == "7" -> "4G+"
                kind == "3" || lte != null -> "4G"
                kind == "2" || kind == "4" -> "3G"
                else -> ""
            }
            val rx = Mob.int(intf.opt("curRxSpeed"))
            val tx = Mob.int(intf.opt("curTxSpeed"))
            val total = Mob.int(Mob.str(intf.opt("totalStatistics")).split(".")[0])
            var limit: JSONObject? = null
            if (Mob.str(intf.opt("enableDataLimit")) == "1") {
                val mb = Mob.num(intf.opt("dataLimit"), 1.0, 1e12)        // la pagina del router lo scrive in MB
                if (mb != null) limit = JSONObject().put("kind", "data").put("bytes", (mb * 1024 * 1024).toLong())
                    .put("alert_pct", Mob.orNull(Mob.num(intf.opt("warningPercent"), 1.0, 100.0)))
            }
            val bands = if (lte == null) emptyList() else (listOf(lte) + more).map { Mob.text(it.opt("band"), 6) }
            val out = JSONObject()
                .put("ok", true)
                .put("firmware", Mob.text(info.opt("softwareVersion"), 60))
                .put("operator", Mob.text(Mob.str(prof.opt("ispName")).ifEmpty { Mob.str(prof.opt("spn")) }))
                .put("network", network)
                .put("connected", JSONObject.NULL)
                .put("ip", Mob.text(ip, 64))
                .put("roaming", Mob.str(link.opt("roamingStatus")).ifEmpty { "0" } != "0")
                .put("bars", JSONObject.NULL)
                .put("cell", cellId(nr?.opt("cid")).ifEmpty { cellId(lte?.opt("cid")) })
                .put("ca", if (bands.size > 1) bands.filter { it.isNotEmpty() }.joinToString("+") { "B$it" } else "")
                .put("lte", lsig)
                .put("nr", nsig)
                .put("rate_down", Mob.orNull(rx?.let { it * 8 }))
                .put("rate_up", Mob.orNull(tx?.let { it * 8 }))
                .put("connection_uptime", JSONObject.NULL)
                // il router conta il periodo (dal giorno di rinnovo) in un solo numero, download e upload insieme
                .put("month_down", Mob.orNull(total))
                .put("month_up", JSONObject.NULL)
                .put("month_time", JSONObject.NULL)
                .put("limit", Mob.orNull(limit))
            if (Mob.str(link.opt("simStatus")).ifEmpty { "3" } !in setOf("3", "5")) {
                out.put("login_error", "SIM non pronta nel router (controlla la SIM e il PIN)")
            }
            return out
        }
    }
}
