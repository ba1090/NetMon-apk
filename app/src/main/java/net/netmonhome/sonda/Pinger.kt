package net.netmonhome.sonda

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

/** Esito del ping. via: «icmp» (comando ping) o «tcp» (prova di riserva); note: perché il ping non va. */
data class PingResult(val ok: Boolean, val rtt: Double?, val via: String = "icmp", val note: String? = null)

/**
 * Ping con il comando di sistema (/system/bin/ping): su Android un'app non può aprire socket ICMP
 * "raw", e il comando ping è presente su tutti i telefoni. Come run_pings() in probe.py: ordine di
 * partenza che ruota a ogni ciclo, al massimo ping_parallel ping insieme, avvii distanziati.
 */
object Pinger {
    private const val PING_GAP_MS = 200L
    private val RTT_RE = Regex("= [\\d.]+/([\\d.]+)/")

    private fun binary(v6: Boolean): String {
        val names = if (v6) listOf("ping6", "ping") else listOf("ping")
        for (n in names) for (d in listOf("/system/bin", "/system/xbin", "/bin", "/usr/bin")) {
            val f = File(d, n)
            if (f.exists()) return f.path
        }
        return names.first()
    }

    suspend fun pingAll(devices: Map<String, String>, count: Int, timeout: Int, parallel: Int,
                        cycle: Int): Map<String, PingResult> = coroutineScope {
        val names = devices.keys.toList()
        if (names.isEmpty()) return@coroutineScope emptyMap()
        val shift = cycle % names.size
        val rotated = names.drop(shift) + names.take(shift)
        val slots = Semaphore(parallel.coerceIn(1, 16))
        val jobs = rotated.mapIndexed { i, name ->
            async(Dispatchers.IO) {
                delay(i * PING_GAP_MS / parallel.coerceIn(1, 16))
                slots.withPermit { name to ping(devices.getValue(name), count, timeout) }
            }
        }
        val res = jobs.awaitAll().toMap()
        names.associateWith { res[it] ?: PingResult(false, null) }   // nell'ordine della configurazione
    }

    suspend fun ping(host: String, count: Int, timeout: Int): PingResult = withContext(Dispatchers.IO) {
        if (!ProbeConfig.validHost(host)) return@withContext PingResult(false, null, note = "indirizzo non valido")
        val icmp = icmp(host, count, timeout)
        if (icmp.ok) return@withContext icmp
        // Su alcuni telefoni il comando ping non è permesso alle app, e alcuni dispositivi non rispondono
        // al ping: se una porta TCP risponde (anche «connessione rifiutata») il dispositivo è acceso.
        tcp(host, timeout)?.let { return@withContext PingResult(true, it, "tcp", icmp.note) }
        icmp
    }

    private fun icmp(host: String, count: Int, timeout: Int): PingResult {
        val cmd = listOf(binary(host.contains(':')), "-n", "-q", "-c", count.toString(),
            "-W", timeout.toString(), host)
        return try {
            val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val limit = count.toLong() * (timeout + 1) + 2
            val out = StringBuilder()
            val reader = Thread { runCatching { out.append(p.inputStream.bufferedReader().readText()) } }.apply { start() }
            if (!p.waitFor(limit, TimeUnit.SECONDS)) {
                p.destroyForcibly()
                return PingResult(false, null, note = "il comando ping non ha finito in tempo")
            }
            reader.join(1000)
            val code = p.exitValue()
            val rtt = RTT_RE.find(out)?.groupValues?.get(1)?.toDoubleOrNull()
            if (code == 0) return PingResult(true, rtt?.let { Math.round(it * 100) / 100.0 })
            val text = out.lines().map { it.trim() }.lastOrNull { it.isNotEmpty() && !it.startsWith("---") && !it.startsWith("rtt") }
            PingResult(false, null, note = if (code == 1) "nessuna risposta al ping"
                else "ping non riuscito (codice $code${text?.let { ": " + it.take(120) } ?: ""})")
        } catch (e: Exception) {
            PingResult(false, null, note = "comando ping non disponibile (${e.message?.take(120)})")
        }
    }

    /** Millisecondi della prima porta TCP che risponde (connessa o rifiutata), null se nessuna. */
    internal fun tcp(host: String, timeout: Int, ports: List<Int> = TCP_PORTS): Double? {
        val addr = try { java.net.InetAddress.getByName(host) } catch (e: Exception) { return null }
        for (port in ports) {
            val t0 = System.nanoTime()
            val answered = try {
                java.net.Socket().use { it.connect(java.net.InetSocketAddress(addr, port), timeout.coerceIn(1, 10) * 1000) }
                true
            } catch (e: java.net.ConnectException) {
                // rifiutata dal dispositivo (RST): è acceso. «Host unreachable» o «Network unreachable» no.
                val m = e.message ?: ""
                "refused" in m.lowercase() || "ECONNREFUSED" in m
            } catch (e: Exception) {
                false
            }
            if (answered) return Math.round((System.nanoTime() - t0) / 10_000.0) / 100.0
        }
        return null
    }

    private val TCP_PORTS = listOf(80, 443, 53, 22)
}
