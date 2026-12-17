package net.netmonhome.sonda

import android.os.SystemClock
import org.json.JSONObject
import java.io.IOException
import java.math.BigDecimal
import java.math.RoundingMode
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * Router 4G/5G (ZTE e TP-Link), come in sysops.py e probe.py della sonda Python: si leggono segnale,
 * traffico e consumo del mese; nessuna impostazione del router viene cambiata. Il riepilogo va nel
 * report con la chiave del tipo («zte», «tplink»), il traffico nello storico con lo stesso id.
 * Utente e password restano sul telefono.
 */
open class RouterError(message: String) : Exception(message)

interface MobileRouter {
    /** Riepilogo per il server (schema comune ZTE / TP-Link). RouterError o IOException se non riesce. */
    fun summary(): JSONObject

    /** Ultimi contatori del traffico letti con il riepilogo (nessuna richiesta in più al router), o null. */
    fun countersSnapshot(): Fritz.Counters?
}

/** Funzioni comuni (_zte_num, _zte_int, _zte_text in sysops.py). */
object Mob {
    private val NUM_RE = Regex("^[+-]?(\\d+\\.?\\d*|\\.\\d+)([eE][+-]?\\d+)?$")

    fun str(v: Any?): String = if (v == null || v == JSONObject.NULL) "" else v.toString()

    /** Numero decimale come float() di Python (niente «12f», «0x…» o «NaN» di Java), null se non lo è. */
    fun parse(s: String): Double? = s.trim().takeIf { NUM_RE.matches(it) }?.toDoubleOrNull()

    /** Arrotondamento come round(x, 1) di Python (sul valore esatto del double, pari in caso di metà). */
    fun round1(x: Double): Double = BigDecimal(x).setScale(1, RoundingMode.HALF_EVEN).toDouble()

    /** Numero da un campo del router ("-95", "12.5", "" se assente), null se manca o è fuori limite. */
    fun num(v: Any?, lo: Double, hi: Double): Double? {
        val x = parse(str(v).trim().split(Regex("\\s+")).firstOrNull() ?: return null) ?: return null
        return if (x in lo..hi) round1(x) else null
    }

    fun int(v: Any?): Long? {
        val x = parse(str(v)) ?: return null
        val n = x.toLong()                     // int(float(…)): verso lo zero
        return if (n >= 0 && n < (1L shl 62)) n else null
    }

    fun text(v: Any?, n: Int = 40): String =
        str(v).replace(Regex("[\\x00-\\x1f\\x7f]"), "").trim().take(n)

    /** Oggetto senza i campi vuoti (None o "" in Python). */
    fun compact(m: Map<String, Any?>): JSONObject = JSONObject().also { o ->
        for ((k, v) in m) if (v != null && v != "") o.put(k, v)
    }

    fun orNull(v: Any?): Any = v ?: JSONObject.NULL

    /** Testo di un'eccezione di rete, come reason di urllib. */
    fun reason(e: Throwable): String = text(e.message ?: e.javaClass.simpleName, 80)

    /** Indirizzo base http del router: IPv6 tra parentesi quadre, porta solo se non è la 80. */
    fun hostPort(host: String, port: Int): String {
        val h = if (host.contains(':')) "[$host]" else host
        return if (port == 80) h else "$h:$port"
    }

    const val MAX_RESPONSE = 256 * 1024
    const val BACKOFF_MIN = 60             // router che non risponde: pausa iniziale (s), poi doppia a ogni errore
    const val BACKOFF_MAX = 900            // fino a 15 minuti
    const val YIELD = 300                  // qualcuno è nella pagina web del router: la sonda non entra per 5 minuti
    const val MIN_EVERY = 60               // al router al massimo un riepilogo al minuto

    /** Risposta HTTP letta (al massimo MAX_RESPONSE byte), con i cookie ricevuti. */
    class Http(val status: Int, val body: String, val cookies: Map<String, String>)

    /** Richiesta senza redirect e senza gestione automatica dei cookie. */
    fun http(url: String, method: String, body: ByteArray?, headers: Map<String, String>, timeoutMs: Int): Http {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.instanceFollowRedirects = false
            c.useCaches = false
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
            c.requestMethod = method
            for ((k, v) in headers) c.setRequestProperty(k, v)
            if (body != null) {
                c.doOutput = true
                c.setFixedLengthStreamingMode(body.size)
                c.outputStream.use { it.write(body) }
            }
            val status = c.responseCode
            val cookies = LinkedHashMap<String, String>()
            for ((k, values) in c.headerFields) {
                if (k == null || !k.equals("Set-Cookie", ignoreCase = true)) continue
                for (v in values) {
                    val pair = v.substringBefore(';')
                    if ('=' in pair) cookies[pair.substringBefore('=').trim()] = pair.substringAfter('=').trim()
                }
            }
            val stream = if (status >= 400) c.errorStream else c.inputStream
            val data = stream?.use { s ->
                val buf = java.io.ByteArrayOutputStream()
                val chunk = ByteArray(16 * 1024)
                while (buf.size() <= MAX_RESPONSE) {
                    val n = s.read(chunk)
                    if (n < 0) break
                    buf.write(chunk, 0, n)
                }
                buf.toByteArray()
            } ?: ByteArray(0)
            if (data.size > MAX_RESPONSE) throw RouterError("risposta del router troppo grande")
            return Http(status, String(data, Charsets.UTF_8), cookies)
        } finally {
            c.disconnect()
        }
    }
}

/**
 * Le sessioni con i router 4G/5G della configurazione (una per tipo, la stessa per riepilogo e traffico),
 * come mobile_router() e mobile_summary() in probe.py.
 */
class MobileRouters(private val clock: () -> Long = SystemClock::elapsedRealtime) {
    private class St(val key: Triple<String, String, String>, val router: MobileRouter) {
        @Volatile var last: Pair<Long, JSONObject>? = null
    }
    private val state = ConcurrentHashMap<String, St>()

    fun router(cfg: ProbeConfig, kind: String): MobileRouter? {
        val login = cfg.mobile(kind)
        if (login == null) {
            state.remove(kind)
            return null
        }
        val key = Triple(login.host, login.password, login.user)
        synchronized(this) {
            val cur = state[kind]
            if (cur != null && cur.key == key) return cur.router
            val r = make(kind, login.host, login.password, login.user, clock) ?: return null
            state[kind] = St(key, r)
            return r
        }
    }

    /** Router attivi, per il campionatore del traffico. */
    fun active(cfg: ProbeConfig): List<Pair<String, MobileRouter>> =
        KINDS.keys.mapNotNull { k -> router(cfg, k)?.let { k to it } }

    /** Riepilogo per il report, null se il router non è configurato. Con controlli più fitti di
     *  router_poll si rimanda l'ultimo riepilogo invece di interrogare di nuovo il router. */
    fun summary(cfg: ProbeConfig, kind: String): JSONObject? {
        val router = router(cfg, kind) ?: return null
        val st = state[kind]?.takeIf { it.router === router }
        val last = st?.last
        if (last != null && clock() - last.first < (cfg.routerEvery(kind) - 2) * 1000L) return last.second
        return try {
            val out = router.summary()
            st?.last = clock() to out
            out
        } catch (e: RouterError) {
            JSONObject().put("ok", false).put("error", (e.message ?: "errore").take(200))
        } catch (e: IOException) {
            JSONObject().put("ok", false).put("error", ("router non raggiungibile: " + Mob.reason(e)).take(200))
        }
    }

    companion object {
        /** Tipo -> nome nei messaggi. */
        val KINDS = linkedMapOf("zte" to "router ZTE", "tplink" to "router TP-Link")

        fun make(kind: String, host: String, password: String, user: String, clock: () -> Long = SystemClock::elapsedRealtime,
                 port: Int = 80): MobileRouter? = when (kind) {
            "zte" -> Zte(host, password, user, port = port, clock = clock)
            "tplink" -> Tplink(host, password, user, port = port, clock = clock)
            else -> null
        }

        /** Tipo di rete come lo scrive il router (ENDC, SA, LTE…) in parole note, come nel pannello. */
        fun networkName(n: String): String {
            val k = n.uppercase().replace(Regex("[^A-Z0-9]"), "")
            return when {
                k.isEmpty() -> ""
                "ENDC" in k || "NSA" in k -> "5G NSA"
                k.endsWith("SA") || "NR5G" in k || k == "NR" || "5G" in k -> "5G SA"
                "LTE" in k || "4G" in k -> "4G"
                listOf("WCDMA", "UMTS", "HSPA", "3G").any { it in k } -> "3G"
                else -> n
            }
        }

        /** Prova dall'app (zte_test / tplink_test): accesso e un riepilogo, oppure il motivo dell'errore. */
        fun test(kind: String, host: String, password: String, user: String, port: Int = 80): JSONObject {
            val s = try {
                make(kind, host, password, user, port = port)!!.summary()
            } catch (e: RouterError) {
                return JSONObject().put("ok", false).put("error", e.message)
            } catch (e: IOException) {
                return JSONObject().put("ok", false).put("error", "router non raggiungibile a questo indirizzo (${Mob.reason(e)})")
            }
            if (s.optString("login_error").isNotEmpty()) return JSONObject().put("ok", false).put("error", s.optString("login_error"))
            val sig = s.optJSONObject("nr")?.takeIf { it.length() > 0 } ?: s.optJSONObject("lte") ?: JSONObject()
            return JSONObject().put("ok", true).put("network", networkName(s.optString("network")))
                .put("operator", s.optString("operator")).put("firmware", s.optString("firmware"))
                .put("rsrp", sig.opt("rsrp") ?: JSONObject.NULL).put("sinr", sig.opt("sinr") ?: JSONObject.NULL)
        }
    }
}
