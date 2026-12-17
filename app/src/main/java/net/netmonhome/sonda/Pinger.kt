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

data class PingResult(val ok: Boolean, val rtt: Double?)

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
        if (!ProbeConfig.validHost(host)) return@withContext PingResult(false, null)
        val cmd = listOf(binary(host.contains(':')), "-n", "-q", "-c", count.toString(),
            "-W", timeout.toString(), host)
        try {
            val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val limit = count.toLong() * (timeout + 1) + 2
            val out = StringBuilder()
            val reader = Thread { out.append(p.inputStream.bufferedReader().readText()) }.apply { start() }
            if (!p.waitFor(limit, TimeUnit.SECONDS)) {
                p.destroyForcibly()
                return@withContext PingResult(false, null)
            }
            reader.join(1000)
            val ok = p.exitValue() == 0
            val rtt = RTT_RE.find(out)?.groupValues?.get(1)?.toDoubleOrNull()
            PingResult(ok, if (ok && rtt != null) Math.round(rtt * 100) / 100.0 else null)
        } catch (e: Exception) {
            PingResult(false, null)
        }
    }
}
