package net.netmonhome.sonda

import android.os.SystemClock
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Base64

/**
 * Router 4G/5G ZTE con la pagina web «goform» (MC7010, MC801A, MF289…), come ZteRouter in sysops.py:
 * GET /goform/goform_get_cmd_process?cmd=campo1,campo2&multi_data=1 dà i campi in JSON. Molti si leggono
 * solo dopo l'accesso (POST goformId=LOGIN, o LOGIN_MULTI_USER con l'utente sui firmware con più
 * utenti): la password viaggia come SHA256(SHA256(password) + LD) in maiuscolo, dove LD cambia a ogni
 * accesso; i firmware vecchi la vogliono in base64. Si legge soltanto.
 * Una sessione (cookie) usata da riepilogo e traffico, una richiesta alla volta.
 */
class Zte(
    private val host: String,
    private val password: String,
    user: String = "",
    private val timeoutMs: Int = 8000,
    private val port: Int = 80,
    private val clock: () -> Long = SystemClock::elapsedRealtime,     // ms, monotono
) : MobileRouter {
    private val user = user.trim()
    private val lock = Any()
    private val cookies = LinkedHashMap<String, String>()
    private var variant: Pair<String, String>? = null   // (modo della password, utente) accettato dal router
    private var badUntil = 0L                    // dopo una password rifiutata, niente tentativi fino a qui
    private var downUntil = 0L                   // router che non risponde: nessuna richiesta fino a qui
    private var backoff = 0
    private var lastLogin = 0L
    private var authedAt = 0L                    // ultima lettura con la sessione aperta
    private var yieldUntil = 0L                  // qualcuno usa la pagina web del router: niente accessi fino a qui
    private var lastGood: Pair<Double, JSONObject>? = null
    @Volatile private var snapshot: Fritz.Counters? = null
    private var loginError: String? = null
    private var everLoggedIn = false             // lastLogin vale 0 anche all'avvio del telefono

    private fun base() = "http://" + Mob.hostPort(host, port)

    private fun headers() = mapOf("Referer" to base() + "/index.html", "X-Requested-With" to "XMLHttpRequest",
        "User-Agent" to "netmon") + (if (cookies.isEmpty()) emptyMap()
        else mapOf("Cookie" to cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }))

    private fun open(url: String, method: String, body: ByteArray?, extra: Map<String, String> = emptyMap()): JSONObject {
        val r = Mob.http(url, method, body, headers() + extra, timeoutMs)
        cookies.putAll(r.cookies)
        if (r.status != 200) throw IOException("HTTP Error ${r.status}")       // come HTTPError di urllib
        return try {
            JSONObject(r.body.ifBlank { "{}" })
        } catch (e: JSONException) {
            throw RouterError("il router non risponde come un ZTE (pagina goform assente)")
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    fun get(fields: List<String>): JSONObject {
        val q = listOf("isTest" to "false", "cmd" to fields.joinToString(","), "multi_data" to "1",
            "_" to System.currentTimeMillis().toString()).joinToString("&") { "${enc(it.first)}=${enc(it.second)}" }
        return open(base() + "/goform/goform_get_cmd_process?" + q, "GET", null)
    }

    fun post(form: Map<String, String>): JSONObject {
        val body = form.entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }.toByteArray()
        return open(base() + "/goform/goform_set_cmd_process", "POST", body,
            mapOf("Content-Type" to "application/x-www-form-urlencoded; charset=UTF-8"))
    }

    private fun sha(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
        .joinToString("") { "%02X".format(it) }

    /**
     * Accesso, nei modi dei firmware ZTE conosciuti:
     *   multi  LOGIN_MULTI_USER, utente nel campo «user», SHA256(SHA256(password)+LD)
     *   sha    LOGIN, SHA256(SHA256(password)+LD), utente facoltativo in «username»
     *   b64    LOGIN, password in base64 (firmware vecchi)
     * Un modo che il router non conosce risponde «failure» e non conta come password sbagliata; senza
     * utente si prova anche «admin». Al massimo LOGIN_TRIES errori; se nessuno riesce, niente tentativi
     * per LOGIN_RETRY secondi: il router blocca dopo pochi errori.
     */
    fun login() {
        if (clock() < badUntil) throw RouterError(loginError ?: RESULTS.getValue("3"))
        get(listOf("wa_inner_version"))          // come la pagina del router, prima dell'accesso
        val tries = variant?.let { listOf(it) } ?: if (user.isNotEmpty())
            listOf("multi" to user, "sha" to user, "b64" to user)
        else listOf("sha" to "", "multi" to "admin", "b64" to "", "sha" to "admin")
        var last = "3"
        var wrong = 0
        var worst: String? = null
        var mode = ""
        for ((m, u) in tries) {
            mode = m
            val pw = if (m == "multi" || m == "sha") {
                val ld = Mob.text(get(listOf("LD")).opt("LD"), 128).uppercase()   // cambia a ogni accesso
                if (ld.isEmpty()) continue
                sha(sha(password) + ld)
            } else Base64.getEncoder().encodeToString(password.toByteArray())
            val form = if (m == "multi") linkedMapOf("isTest" to "false", "goformId" to "LOGIN_MULTI_USER", "user" to u, "password" to pw)
            else linkedMapOf("isTest" to "false", "goformId" to "LOGIN", "password" to pw).also { if (u.isNotEmpty()) it["username"] = u }
            last = Mob.str(post(form).opt("result"))
            if (last == "0" || last == "4") {
                variant = m to u
                loginError = null
                return
            }
            if (last == "2" || last == "5") break   // un altro accesso aperto o router bloccato: inutile insistere
            if (last != "failure") {
                wrong++
                worst = last
                // LOGIN_MULTI_USER riconosciuto ma password rifiutata: gli altri modi (LOGIN) non servono
                if (wrong >= LOGIN_TRIES || m == "multi") break
            }
        }
        last = worst ?: last
        var err = RESULTS[last] ?: (RESULTS.getValue("failure") + " (risposta ${last.ifEmpty { "vuota" }})")
        if (last == "3" && mode == "multi") err = RESULTS.getValue("3multi")
        loginError = err
        badUntil = clock() + LOGIN_RETRY * 1000L
        throw RouterError(err)
    }

    private fun authed(d: JSONObject): Boolean {
        if (Mob.str(d.opt("loginfo")) == "ok") return true
        // firmware che non dicono se l'accesso c'è: bastano i campi che senza accesso restano vuoti
        return Mob.str(d.opt("loginfo")).isEmpty() &&
            listOf("monthly_rx_bytes", "lte_rsrp", "Z5g_rsrp").any { Mob.str(d.opt(it)).isNotEmpty() }
    }

    private fun mins(until: Long, now: Long) = maxOf(1L, Math.round((until - now) / 60_000.0))

    /**
     * Campi del router; se servono e c'è la password, fa l'accesso e rilegge. Router che non risponde:
     * pausa crescente senza richieste; al massimo un accesso ogni LOGIN_EVERY secondi; se la sessione cade
     * poco dopo una lettura riuscita qualcuno è entrato nella pagina del router e la sonda non rientra
     * per 5 minuti (lo scollegherebbe).
     */
    fun read(fields: List<String>): Pair<JSONObject, String?> = synchronized(lock) {
        val now = clock()
        if (now < downUntil) throw RouterError("il router non rispondeva: nuova prova tra ${mins(downUntil, now)} min")
        try {
            var data = get(fields)
            if (authed(data) || password.isEmpty()) {
                backoff = 0
                if (authed(data)) authedAt = now
                return data to null
            }
            if (authedAt != 0L && now - authedAt < TAKEOVER_WINDOW * 1000L) {
                yieldUntil = now + Mob.YIELD * 1000L
                authedAt = 0L
            }
            if (now < yieldUntil) {
                backoff = 0
                return data to ("la pagina web del router è aperta da un altro accesso: per non scollegarlo la sonda " +
                    "non rientra per ${mins(yieldUntil, now)} min")
            }
            if (everLoggedIn && now - lastLogin < LOGIN_EVERY * 1000L) {
                backoff = 0
                return data to "il router ha chiuso la sessione: nuovo accesso tra qualche minuto"
            }
            lastLogin = now
            everLoggedIn = true
            try {
                login()
            } catch (e: RouterError) {
                backoff = 0
                return data to (e.message ?: "accesso non riuscito")
            }
            data = get(fields)
            backoff = 0
            if (authed(data)) authedAt = clock()
            return data to null
        } catch (e: IOException) {
            backoff = minOf(Mob.BACKOFF_MAX, maxOf(Mob.BACKOFF_MIN, backoff * 2))
            downUntil = clock() + backoff * 1000L
            throw e
        }
    }

    /** Riepilogo: una richiesta al router (più l'accesso, se serve), con i contatori del traffico. */
    override fun summary(): JSONObject {
        val (data, err) = read(FIELDS)
        var out = summaryFrom(data)
        val tx = Mob.int(data.opt("realtime_tx_bytes"))
        val rx = Mob.int(data.opt("realtime_rx_bytes"))
        val nowS = System.currentTimeMillis() / 1000.0
        if (tx != null || rx != null) {
            snapshot = Fritz.Counters(nowS, tx, rx, Mob.int(data.opt("realtime_tx_thrpt")), Mob.int(data.opt("realtime_rx_thrpt")))
        }
        val good = lastGood
        if (authed(data)) {
            lastGood = nowS to JSONObject(out.toString())
        } else if (err != null && good != null && nowS - good.first < 3600) {
            // senza sessione il router dà pochi campi: restano gli ultimi valori completi, con la loro ora
            val merged = JSONObject(good.second.toString())
            for (k in out.keys()) {
                val v = out.opt(k)
                val empty = v == null || v == JSONObject.NULL || v == "" ||
                    (v is JSONObject && v.length() == 0) || (v is org.json.JSONArray && v.length() == 0)
                if (!empty) merged.put(k, v)
            }
            out = merged.put("stale_at", good.first)
        }
        if (err != null) out.put("login_error", err)
        else if (password.isEmpty() && !authed(data)) {
            out.put("login_error", "senza password il router dà solo pochi dati: indicala nella pagina della sonda")
        }
        return out
    }

    override fun countersSnapshot(): Fritz.Counters? = snapshot

    companion object {
        val FIELDS = listOf(
            "loginfo", "network_type", "network_provider", "signalbar", "ppp_status", "wan_ipaddr",
            "simcard_roam", "modem_main_state", "wa_inner_version", "cr_version",
            "rssi", "lte_rsrp", "lte_rsrq", "lte_snr", "lte_rssi", "lte_pci", "cell_id",
            "lte_ca_pcell_band", "wan_active_band", "wan_lte_ca",
            "Z5g_rsrp", "Z5g_rsrq", "Z5g_SINR", "Z5g_snr", "nr5g_action_band", "nr5g_pci", "nr5g_cell_id",
            "realtime_tx_thrpt", "realtime_rx_thrpt", "realtime_tx_bytes", "realtime_rx_bytes", "realtime_time",
            "monthly_tx_bytes", "monthly_rx_bytes", "monthly_time", "date_month",
            "data_volume_limit_switch", "data_volume_limit_unit", "data_volume_limit_size",
            "data_volume_alert_percent",
        )
        const val LOGIN_RETRY = 900          // password rifiutata: si riprova solo dopo 15 minuti
        const val LOGIN_EVERY = 300          // al massimo un accesso ogni 5 minuti
        const val TAKEOVER_WINDOW = 240      // sessione caduta entro 4 minuti dall'ultima lettura = qualcuno è entrato
        const val LOGIN_TRIES = 2            // risposte di errore per ogni accesso (il router blocca dopo 5 errori)
        val RESULTS = mapOf(
            "1" to "accesso non riuscito",
            "2" to "il router accetta un accesso alla volta: chiudi la sua pagina web e riprova",
            "3" to "password non accettata dal router",
            "3multi" to "utente o password non accettati dal router",
            "5" to "troppi tentativi sbagliati: il router ha bloccato l'accesso per qualche minuto",
            "failure" to "accesso rifiutato dal router: controlla utente e password (l'utente di solito è admin)",
        )

        /** Soglia del piano impostata nel router (zte_limit): data_volume_limit_size è «valore_unità» in MB. */
        fun limit(d: JSONObject): JSONObject? {
            if (Mob.str(d.opt("data_volume_limit_switch")) != "1") return null
            val alert = Mob.num(d.opt("data_volume_alert_percent"), 1.0, 100.0)
            val size = Mob.str(d.opt("data_volume_limit_size"))
            if (Mob.str(d.opt("data_volume_limit_unit")).ifEmpty { "data" } == "data") {
                val parts = size.split("_")
                val a = Mob.parse(parts[0]) ?: return null
                val b = if (parts.size > 1 && parts[1].isNotEmpty()) Mob.parse(parts[1]) ?: return null else 1.0
                val mb = a * b
                if (!(mb > 0 && mb < 1e12)) return null
                return JSONObject().put("kind", "data").put("bytes", (mb * 1024 * 1024).toLong()).put("alert_pct", Mob.orNull(alert))
            }
            val hours = Mob.num(size, 0.01, 1e6) ?: return null
            return JSONObject().put("kind", "time").put("hours", hours).put("alert_pct", Mob.orNull(alert))
        }

        /** Riepilogo per il server dai campi letti (zte_summary_from): tutto facoltativo. */
        fun summaryFrom(d: JSONObject): JSONObject {
            fun g(k: String) = d.opt(k)
            fun or(a: String, b: String) = Mob.str(g(a)).ifEmpty { Mob.str(g(b)) }
            val lte = Mob.compact(linkedMapOf(
                "rsrp" to Mob.num(g("lte_rsrp"), -160.0, -20.0), "rsrq" to Mob.num(g("lte_rsrq"), -40.0, 10.0),
                "sinr" to Mob.num(g("lte_snr"), -30.0, 60.0),
                "rssi" to Mob.num(or("lte_rssi", "rssi"), -130.0, 0.0),
                "band" to Mob.text(or("lte_ca_pcell_band", "wan_active_band"), 20),
                "pci" to Mob.text(g("lte_pci"), 10), "cell" to Mob.text(g("cell_id"), 20)))
            val nr = Mob.compact(linkedMapOf(
                "rsrp" to Mob.num(g("Z5g_rsrp"), -160.0, -20.0), "rsrq" to Mob.num(g("Z5g_rsrq"), -40.0, 10.0),
                "sinr" to Mob.num(or("Z5g_SINR", "Z5g_snr"), -30.0, 60.0),
                "band" to Mob.text(g("nr5g_action_band"), 20), "pci" to Mob.text(g("nr5g_pci"), 10),
                "cell" to Mob.text(g("nr5g_cell_id"), 20)))
            val ppp = Mob.str(g("ppp_status"))
            val rx = Mob.int(g("realtime_rx_thrpt"))
            val tx = Mob.int(g("realtime_tx_thrpt"))
            return JSONObject()
                .put("ok", true)
                .put("firmware", Mob.text(or("wa_inner_version", "cr_version"), 60))
                .put("operator", Mob.text(g("network_provider")))
                .put("network", Mob.text(g("network_type"), 20))
                .put("connected", if (ppp.isEmpty()) JSONObject.NULL else ("connected" in ppp && "disconnect" !in ppp))
                .put("ip", Mob.text(g("wan_ipaddr"), 64))
                .put("roaming", Mob.str(g("simcard_roam")).lowercase() in setOf("roaming", "international", "1"))
                .put("bars", Mob.orNull(Mob.num(g("signalbar"), 0.0, 5.0)))
                .put("cell", Mob.text(or("nr5g_cell_id", "cell_id"), 20))
                .put("ca", Mob.text(g("wan_lte_ca"), 20))
                .put("lte", lte)
                .put("nr", nr)
                .put("rate_down", Mob.orNull(rx?.let { it * 8 }))
                .put("rate_up", Mob.orNull(tx?.let { it * 8 }))
                .put("connection_uptime", Mob.orNull(Mob.int(g("realtime_time"))))
                .put("month_down", Mob.orNull(Mob.int(g("monthly_rx_bytes"))))
                .put("month_up", Mob.orNull(Mob.int(g("monthly_tx_bytes"))))
                .put("month_time", Mob.orNull(Mob.int(g("monthly_time"))))
                .put("limit", Mob.orNull(limit(d)))
        }
    }
}
