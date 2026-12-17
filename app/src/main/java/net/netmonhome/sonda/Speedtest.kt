package net.netmonhome.sonda

import android.util.Log
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Speedtest chiesto dalla pagina, come run_speedtest() in probe.py: latenza, download e upload verso
 * i server di velocità di Cloudflare, con più connessioni in parallelo, ognuna limitata nel tempo e
 * nei byte. La velocità si calcola dopo i primi secondi (accelerazione delle connessioni TCP); il
 * tetto ai byte cresce con la velocità misurata, fino a un massimo assoluto.
 *
 * Upload: in Python si tolgono i byte ancora nel buffer del sistema (TIOCOUTQ), che da Java non si
 * leggono. Qui contano solo i byte di richieste POST già confermate dal server, con blocchi che
 * crescono finché ogni richiesta dura almeno mezzo secondo: così l'inizio non sembra velocissimo.
 */
class Speedtest(
    private val base: String = "https://speed.cloudflare.com",
    private val seconds: Double = 8.0,
    private val warmup: Double = 2.0,
    private val streams: Int = 4,
) {
    private class Stats(var total: Long, var budget: Long, var acked: Long = 0)

    fun run(id: String?): JSONObject {
        val out = JSONObject().put("id", id ?: JSONObject.NULL).put("ts", System.currentTimeMillis() / 1000.0)
        try {
            val pings = ArrayList<Double>()
            var colo = ""
            repeat(6) {
                val t = System.nanoTime()
                val c = open("$base/__down?bytes=0")
                if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode}")
                c.inputStream.use { it.readBytes() }      // letta tutta: la connessione resta aperta per la prossima
                run {
                    val ms = (System.nanoTime() - t) / 1e6
                    // tolto il tempo di elaborazione di Cloudflare (Server-Timing), come fa il loro sito
                    val dur = Regex("dur=([\\d.]+)").find(c.getHeaderField("server-timing") ?: "")
                        ?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
                    pings += max(0.1, ms - dur)
                    val ray = c.getHeaderField("cf-ray") ?: ""
                    if ('-' in ray) colo = ray.substringAfterLast('-')
                }
            }
            val p = pings.drop(1)                         // il primo include l'apertura della connessione
            val mid = p.sorted()[p.size / 2]
            val jitter = p.zipWithNext { a, b -> abs(a - b) }.sum() / max(1, p.size - 1)
            val (dRate, down) = measure(MAX_DOWN, CAP_DOWN, upload = false)
            val (uRate, up) = measure(MAX_UP, CAP_UP, upload = true)
            if (down == 0L) throw IOException("download non riuscito")
            out.put("ok", true).put("ping_ms", r1(mid)).put("jitter_ms", r1(jitter))
                .put("down_mbps", r1(dRate * 8 / 1e6)).put("up_mbps", r1(uRate * 8 / 1e6))
                .put("bytes_down", down).put("bytes_up", up).put("server", "Cloudflare $colo".trim())
        } catch (e: Exception) {
            out.put("ok", false).put("error", (e.message ?: e.javaClass.simpleName).take(200))
        }
        Log.i(TAG, "SpeedTest: " + if (out.optBoolean("ok"))
            "↓ ${out.opt("down_mbps")} ↑ ${out.opt("up_mbps")} Mbit/s, ping ${out.opt("ping_ms")} ms"
        else "non riuscito: ${out.optString("error")}")
        return out
    }

    /** (byte al secondo, byte totali), come _speed_streams in probe.py. */
    private fun measure(base: Long, cap: Long, upload: Boolean): Pair<Double, Long> {
        val st = Stats(0, base)
        val start = System.nanoTime()
        val deadline = start + (seconds * 1e9).toLong()
        fun add(n: Long): Boolean = synchronized(st) { st.total += n; st.total < st.budget }
        fun ack(n: Long) = synchronized(st) { st.acked += n }
        val workers = (1..streams).map {
            thread(isDaemon = true, name = "speedtest") {
                try { if (upload) uploadWork(deadline, ::add, ::ack) else downloadWork(deadline, ::add) }
                catch (e: Exception) { Log.w(TAG, "SpeedTest ${if (upload) "upload" else "download"}: ${e.message}") }
            }
        }
        val samples = arrayListOf(0.0 to 0L)              // (secondi dall'inizio, byte arrivati)
        while (workers.any { it.isAlive } && System.nanoTime() < deadline + 20_000_000_000L) {
            Thread.sleep(100)
            val now = (System.nanoTime() - start) / 1e9
            synchronized(st) {
                val done = max(samples.last().second, if (upload) st.acked else st.total)
                val old = samples.lastOrNull { now - it.first >= 0.5 } ?: samples[0]
                val rate = (done - old.second) / max(0.05, now - old.first)
                // tetto: almeno quello di base; se la linea va più veloce, quanto serve per arrivare
                // alla fine del tempo alla velocità degli ultimi 0,5 secondi
                st.budget = max(st.budget, min(cap.toDouble(), st.total + rate * (seconds - now + 0.5)).toLong())
                samples += now to done
            }
        }
        workers.forEach { it.join(1000) }
        val total = synchronized(st) { if (upload) st.acked else st.total }
        if (!upload) samples += min((System.nanoTime() - start) / 1e9, seconds) to total
        else samples += samples.last().first to max(samples.last().second, total)
        val last = samples.last().second
        val end = samples.first { it.second >= last }    // dopo non è arrivato più niente
        val warm = samples.firstOrNull { it.first >= warmup }
        if (warm != null && end.first - warm.first >= MIN_WINDOW && end.second > warm.second) {
            return (end.second - warm.second) / (end.first - warm.first) to total
        }
        return end.second / max(0.001, end.first) to total
    }

    private fun downloadWork(deadline: Long, add: (Long) -> Boolean) {
        val buf = ByteArray(65536)
        while (System.nanoTime() < deadline) {
            val c = open("$base/__down?bytes=25000000")
            if (c.responseCode != 200) { Log.w(TAG, "SpeedTest download: HTTP ${c.responseCode}"); return }
            c.inputStream.use { s ->
                while (true) {
                    if (System.nanoTime() >= deadline) { c.disconnect(); return }   // a metà: si chiude e basta
                    val n = s.read(buf)
                    if (n < 0) break
                    if (!add(n.toLong())) { c.disconnect(); return }
                }
            }
        }
    }

    private fun uploadWork(deadline: Long, add: (Long) -> Boolean, ack: (Long) -> Unit) {
        val block = ByteArray(65536) { '0'.code.toByte() }
        var size = 256 * 1024
        while (System.nanoTime() < deadline) {
            val c = open("$base/__up")
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/octet-stream")
            c.setFixedLengthStreamingMode(size)
            val t0 = System.nanoTime()
            var more = true
            c.outputStream.use { o ->
                var sent = 0
                while (sent < size) {
                    if (System.nanoTime() >= deadline) { c.disconnect(); return }
                    val n = min(block.size, size - sent)
                    o.write(block, 0, n)
                    sent += n
                    if (!add(n.toLong())) more = false
                }
            }
            if (c.responseCode != 200) { Log.w(TAG, "SpeedTest upload: HTTP ${c.responseCode}"); return }
            c.inputStream.use { it.readBytes() }
            if (System.nanoTime() > deadline) return                 // confermato fuori tempo: non conta
            ack(size.toLong())                                        // il server ha ricevuto tutto il blocco
            if ((System.nanoTime() - t0) / 1e9 < 0.5 && size < MAX_BLOCK) size *= 2
            if (!more) return
        }
    }

    private fun open(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = CONNECT_TIMEOUT
        readTimeout = 15_000
        setRequestProperty("User-Agent", "netmon-probe")
    }

    companion object {
        private const val TAG = "NetMonSonda"
        const val MAX_DOWN = 120_000_000L     // byte scaricati sulle linee fino a ~120 Mbit/s
        const val CAP_DOWN = 750_000_000L     // tetto assoluto, per le linee veloci
        const val MAX_UP = 30_000_000L
        const val CAP_UP = 250_000_000L
        const val MIN_WINDOW = 1.0
        const val MAX_BLOCK = 8 * 1024 * 1024      // blocchi più grandi sforerebbero troppo il tetto di byte
        const val CONNECT_TIMEOUT = 4_000
        private fun r1(v: Double) = Math.round(v * 10) / 10.0
    }
}
