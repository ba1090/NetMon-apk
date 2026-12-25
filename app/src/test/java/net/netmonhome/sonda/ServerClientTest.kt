package net.netmonhome.sonda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ServerClientTest {
    private val client = ServerClient("0".repeat(32), "test")

    @Test
    fun tokenNeverLeavesInClearOutsideHome() {
        // example.invalid non esiste: senza il controllo l'errore sarebbe quello del DNS
        for (url in listOf("http://example.invalid/api/report", "HTTP://example.invalid/api/report", "http://203.0.113.9/api/report")) {
            try {
                client.request("GET", url, "segreto", timeoutSec = 1)
                fail("richiesta partita verso $url")
            } catch (e: HttpError) {
                assertTrue(e.message!!, e.message!!.startsWith("indirizzo non sicuro"))
            }
        }
    }

    @Test
    fun homeServerStillWorksInClear() {
        var seen = ""
        val server = FakeHttp { r ->
            seen = r.header("Authorization") ?: ""
            FakeHttp.Response(200, "{\"ok\": true}".toByteArray())
        }
        try {
            val r = client.request("GET", "http://127.0.0.1:${server.port}/api/probe-config", "segreto")
            assertTrue(r.getBoolean("ok"))
            assertEquals("Bearer segreto", seen)
        } finally {
            server.stop()
        }
    }
}
