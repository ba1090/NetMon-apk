package net.netmonhome.sonda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

/** Speedtest contro un finto speed.cloudflare.com in locale. */
class SpeedtestTest {
    @Test
    fun measuresAgainstFakeServer() {
        val uploaded = AtomicLong()
        val server = FakeHttp { r ->
            when (r.path) {
                "/__down" -> {
                    val n = (r.query ?: "").substringAfter("bytes=").toInt().coerceAtMost(2_000_000)
                    FakeHttp.Response(200, ByteArray(n), mapOf("Server-Timing" to "cfRequestDuration;dur=0.5",
                        "cf-ray" to "8f1e2d3c4b5a6978-MXP"))
                }
                "/__up" -> { uploaded.addAndGet(r.body.size.toLong()); FakeHttp.Response(200, ByteArray(0)) }
                else -> FakeHttp.Response(404, ByteArray(0))
            }
        }
        try {
            val r = Speedtest("http://127.0.0.1:${server.port}", seconds = 1.5, warmup = 0.5, streams = 2).run("abc")
            assertTrue(r.toString(), r.getBoolean("ok"))
            assertEquals("abc", r.getString("id"))
            assertEquals("Cloudflare MXP", r.getString("server"))
            assertTrue(r.getDouble("down_mbps") > 0)
            assertTrue(r.getDouble("up_mbps") > 0)
            assertTrue(r.getLong("bytes_down") > 0)
            assertTrue(r.getLong("bytes_up") in 1..uploaded.get())   // contati solo i blocchi confermati
            assertTrue(r.getDouble("ping_ms") >= 0.1)
        } finally {
            server.stop()
        }
    }

    @Test
    fun failsCleanly() {
        val server = FakeHttp { FakeHttp.Response(500, ByteArray(0)) }
        try {
            val r = Speedtest("http://127.0.0.1:${server.port}", seconds = 1.0, warmup = 0.2, streams = 1).run("x")
            assertFalse(r.getBoolean("ok"))
            assertTrue(r.getString("error").contains("500"))
        } finally {
            server.stop()
        }
    }
}
