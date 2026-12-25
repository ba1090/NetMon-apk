package net.netmonhome.sonda

import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Errore del server (status != null) o di rete (status == null). */
open class HttpError(message: String, val status: Int? = null, val detail: String = "") : IOException(message)

/** 410 con «moved»: il server dice che la sonda ora scrive a un altro indirizzo. */
class ProbeMoved(val url: String) : HttpError("sonda spostata su $url", 410)

/**
 * Client HTTP verso il server NetMon: stesse intestazioni della sonda Python (Authorization,
 * X-Netmon-Instance, X-Netmon-Host). HttpURLConnection riusa da sé la connessione (keep-alive).
 */
class ServerClient(private val instanceId: String, private val hostName: String) {
    /** Dopo un errore di rete la richiesta seguente apre una connessione nuova invece di riusare quella
     *  del pool, che dopo un cambio di rete (Wi-Fi riconnesso) può restare appesa a quella vecchia. */
    @Volatile private var fresh = false

    fun request(method: String, url: String, token: String, body: JSONObject? = null,
                params: Map<String, String> = emptyMap(), timeoutSec: Int = 15): JSONObject {
        val full = if (params.isEmpty()) url else url + (if ('?' in url) "&" else "?") +
            params.entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
        val conn = try {
            URL(full).openConnection() as HttpURLConnection
        } catch (e: Exception) {
            throw HttpError("indirizzo non valido: $url")
        }
        // Ultimo controllo prima di spedire il token: in chiaro solo verso la rete di casa, anche se un
        // indirizzo sbagliato fosse arrivato fin qui. Si guarda l'host che si apre davvero (conn.url).
        if (conn.url.protocol != "https" && !ProbeConfig.isLocalHost(conn.url.host))
            throw HttpError("indirizzo non sicuro: fuori dalla rete di casa serve https://")
        try {
            conn.requestMethod = method
            conn.connectTimeout = timeoutSec * 1000
            conn.readTimeout = timeoutSec * 1000
            conn.instanceFollowRedirects = false      // il token non va mai a un altro indirizzo
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("User-Agent", "netmon-probe")
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.setRequestProperty("X-Netmon-Instance", instanceId)
            conn.setRequestProperty("X-Netmon-Host", hostName)
            if (fresh) conn.setRequestProperty("Connection", "close")
            if (body != null) {
                val data = body.toString().toByteArray()
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setFixedLengthStreamingMode(data.size)
                conn.outputStream.use { it.write(data) }
            }
            val status = conn.responseCode
            val raw = readLimited(if (status >= 400) conn.errorStream else conn.inputStream)
            if (status == 410) {
                val moved = parse(raw)?.optString("moved", "") ?: ""
                if (moved.isNotEmpty()) throw ProbeMoved(moved)
            }
            if (status >= 400) {
                val detail = parse(raw)?.opt("detail")?.toString() ?: ""
                throw HttpError("$status ${conn.responseMessage ?: ""}: ${raw.take(200)}", status, detail)
            }
            fresh = false
            return parse(raw) ?: JSONObject()
        } catch (e: HttpError) {
            if (e.status == null) { fresh = true; conn.disconnect() }
            throw e
        } catch (e: IOException) {
            // errore di rete: la connessione si chiude e la prossima richiesta ne apre una nuova
            fresh = true
            conn.disconnect()
            throw HttpError(e.message ?: e.javaClass.simpleName)
        }
        // se va bene la connessione resta al pool di sistema (keep-alive): disconnect() la chiuderebbe
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun parse(raw: String): JSONObject? = try {
        if (raw.isBlank()) null else JSONTokener(raw).nextValue() as? JSONObject
    } catch (e: Exception) {
        null
    }

    private fun readLimited(stream: InputStream?): String {
        if (stream == null) return ""
        stream.use { s ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (true) {
                val n = s.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                if (out.size() > MAX_RESPONSE) throw HttpError("risposta del server troppo grande")
            }
            return out.toString("UTF-8")
        }
    }

    companion object {
        const val MAX_RESPONSE = 4 * 1024 * 1024
    }
}
