package net.netmonhome.sonda

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import kotlin.concurrent.thread

/** Server HTTP/1.1 minimo per i test (una richiesta per connessione). */
class FakeHttp(private val handler: (Request) -> Response) {
    class Request(val method: String, val path: String, val query: String?, val headers: Map<String, String>, val body: ByteArray) {
        fun header(name: String) = headers[name.lowercase()]
    }
    class Response(val status: Int, val body: ByteArray, val headers: Map<String, String> = emptyMap())

    private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = socket.localPort

    init {
        thread(isDaemon = true) {
            while (true) {
                val c = try { socket.accept() } catch (e: SocketException) { break }
                thread(isDaemon = true) {
                    c.use {
                        val input = BufferedInputStream(it.getInputStream())
                        val lines = generateSequence { readLine(input) }.takeWhile { l -> l.isNotEmpty() }.toList()
                        if (lines.isEmpty()) return@thread
                        val (method, target) = lines[0].split(" ")
                        val headers = lines.drop(1).associate { l -> l.substringBefore(':').trim().lowercase() to l.substringAfter(':').trim() }
                        val body = ByteArray(headers["content-length"]?.toInt() ?: 0)
                        var off = 0
                        while (off < body.size) { val n = input.read(body, off, body.size - off); if (n < 0) break; off += n }
                        val r = handler(Request(method, target.substringBefore('?'), target.substringAfter('?', "").ifEmpty { null }, headers, body))
                        val out = it.getOutputStream()
                        val head = StringBuilder("HTTP/1.1 ${r.status} X\r\nContent-Length: ${r.body.size}\r\nConnection: close\r\n")
                        r.headers.forEach { (k, v) -> head.append("$k: $v\r\n") }
                        out.write(head.append("\r\n").toString().toByteArray())
                        out.write(r.body)
                        out.flush()
                    }
                }
            }
        }
    }

    fun stop() = socket.close()

    private fun readLine(s: InputStream): String? {
        val b = ByteArrayOutputStream()
        while (true) {
            val c = s.read()
            if (c < 0) return if (b.size() == 0) null else b.toString()
            if (c == '\n'.code) return b.toString().trimEnd('\r')
            b.write(c)
        }
    }

    companion object {
        /** Confronto JSON per valore (i numeri come double, l'ordine delle chiavi non conta). */
        fun same(a: Any?, b: Any?): Boolean = when {
            a == null || a == JSONObject.NULL -> b == null || b == JSONObject.NULL
            a is Number && b is Number -> a.toDouble() == b.toDouble()
            a is JSONObject && b is JSONObject -> a.keys().asSequence().toSet() == b.keys().asSequence().toSet() &&
                a.keys().asSequence().all { same(a.opt(it), b.opt(it)) }
            a is JSONArray && b is JSONArray -> a.length() == b.length() && (0 until a.length()).all { same(a.opt(it), b.opt(it)) }
            else -> a == b
        }
    }
}
