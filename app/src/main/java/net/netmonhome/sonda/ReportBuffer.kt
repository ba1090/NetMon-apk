package net.netmonhome.sonda

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Misure raccolte mentre il server non risponde, inviate a blocchi a /api/backfill appena torna
 * raggiungibile. Come il buffer della sonda Python: una riga JSON per misura, al massimo MAX righe.
 */
class ReportBuffer(dir: File) {
    private val file = File(dir, "buffer.jsonl")
    private var count: Int = -1

    @Synchronized
    fun count(): Int {
        if (count < 0) count = if (file.exists()) file.useLines { it.count() } else 0
        return count
    }

    @Synchronized
    fun append(record: JSONObject) {
        val n = count()
        file.appendText(record.toString() + "\n")
        count = n + 1
        if (count > MAX * 11 / 10) trim()          // riscrittura solo oltre il 10% in più
    }

    private fun trim() {
        val last = ArrayDeque<String>(MAX + 1)
        file.forEachLine { last.addLast(it); if (last.size > MAX) last.removeFirst() }
        val tmp = File(file.path + ".tmp")
        tmp.writeText(last.joinToString("\n", postfix = "\n"))
        tmp.renameTo(file)
        count = last.size
    }

    /** Invia tutto a blocchi di BATCH. Restano nel file solo le righe non accettate dal server. */
    @Synchronized
    fun flush(send: (JSONArray) -> Unit) {
        if (count() == 0 || !file.exists()) { count = 0; return }
        val lines = file.readLines()
        var sent = 0
        try {
            for (chunk in lines.chunked(BATCH)) {
                val batch = JSONArray()
                for (l in chunk) try { batch.put(JSONObject(l)) } catch (e: Exception) { /* riga rovinata */ }
                if (batch.length() > 0) send(batch)
                sent += chunk.size
            }
        } finally {
            if (sent >= lines.size) {
                file.delete()
                count = 0
            } else if (sent > 0) {
                val rest = lines.drop(sent)
                val tmp = File(file.path + ".tmp")
                tmp.writeText(rest.joinToString("\n", postfix = "\n"))
                tmp.renameTo(file)
                count = rest.size
            }
        }
    }

    companion object {
        const val MAX = 5000
        const val BATCH = 200
    }
}
