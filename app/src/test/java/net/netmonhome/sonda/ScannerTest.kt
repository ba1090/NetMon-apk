package net.netmonhome.sonda

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

class ScannerTest {
    /** Servizio finto: per ogni connessione legge la domanda e risponde con reply(domanda). */
    private fun fake(port: Int, greeting: ByteArray? = null, reply: (ByteArray) -> ByteArray): ServerSocket {
        val ss = ServerSocket(port, 10, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            while (true) {
                val c = try { ss.accept() } catch (e: Exception) { break }
                thread(isDaemon = true) {
                    c.use {
                        runCatching {
                            if (greeting != null) it.getOutputStream().write(greeting)
                            it.soTimeout = 2000
                            val buf = ByteArray(1024)
                            val n = it.getInputStream().read(buf)
                            if (n > 0) it.getOutputStream().write(reply(buf.copyOf(n)))
                            Thread.sleep(200)
                        }
                    }
                }
            }
        }
        return ss
    }

    @Test
    fun onlyHomeNetwork() {
        for (h in listOf("8.8.8.8", "127.0.0.1", "169.254.1.1", "224.0.0.1", "100.64.0.1")) {
            assertTrue(h, runCatching { Scanner.target(h) }.isFailure)
        }
        for (h in listOf("192.168.1.10", "10.0.0.2", "172.20.1.1", "fd00::1", "::ffff:192.168.1.2")) {
            assertTrue(h, runCatching { Scanner.target(h) }.isSuccess)
        }
        val r = Scanner.run("x", "8.8.8.8", "veloce")
        assertFalse(r.getBoolean("ok"))
        assertTrue(r.getString("error").contains("rete di casa"))
    }

    @Test
    fun modes() {
        assertTrue(Scanner.ports("veloce").keys.containsAll(listOf(22, 23, 80, 443, 3389)))
        assertFalse(Scanner.ports("veloce").containsKey(631))
        assertEquals(53, Scanner.ports("standard").size)
        val deep = Scanner.ports("approfondito")
        assertTrue((1..1024).all { it in deep } && 11434 in deep && 50000 in deep)
        assertEquals("Telnet", deep.getValue(23).service)
    }

    @Test
    fun detailsOfOpenServices() {
        val redis = fake(6379) { "+PONG\r\n".toByteArray() }
        val mqtt = fake(1883) { byteArrayOf(0x20, 2, 0, 0) }
        val web = fake(8080) {
            "HTTP/1.0 200 OK\r\nServer: CamWeb 1.2\r\n\r\n<input type=password>".toByteArray()
        }
        try {
            val only = listOf(6379, 1883, 8080, 5999).associateWith {
                Scanner.PORTS[it] ?: Scanner.P("?", "bassa", "")
            }
            val r = Scanner.run("s1", "127.0.0.1", "standard", allowLoopback = true, only = only)
            assertTrue(r.toString(), r.getBoolean("ok"))
            val ports = r.getJSONArray("ports")
            val byPort = (0 until ports.length()).associate { ports.getJSONObject(it).getInt("port") to ports.getJSONObject(it) }
            assertEquals(setOf(1883, 6379, 8080), byPort.keys)          // 5999 chiusa
            assertEquals("alta", byPort.getValue(6379).getString("risk"))
            assertTrue(byPort.getValue(1883).getString("note").contains("senza password"))
            assertEquals("media", byPort.getValue(8080).getString("risk"))
            assertTrue(byPort.getValue(8080).getString("note").contains("CamWeb 1.2"))
            assertEquals(4, r.getInt("checked"))
            assertTrue(r.getBoolean("complete"))
        } finally {
            redis.close(); mqtt.close(); web.close()
        }
    }

    @Test
    fun portCheckWhenPingFails() {
        val web = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) { while (true) runCatching { web.accept().close() }.onFailure { return@thread } }
        try {
            val ports = Scanner.portCheckFrom(JSONObject("""{"tv":[1, ${web.localPort}, 99999, true],"nas":[]}"""))
            assertEquals(mapOf("tv" to listOf(1, web.localPort)), ports)
            val devices = mapOf("tv" to "127.0.0.1", "nas" to "127.0.0.1")
            assertEquals(mapOf("tv" to web.localPort),
                Scanner.portCheck(devices, listOf("tv", "nas"), ports, allowLoopback = true))
            assertTrue(Scanner.portCheck(devices, listOf("tv"), ports).isEmpty())    // 127.0.0.1: non è la rete di casa
        } finally {
            web.close()
        }
    }
}
