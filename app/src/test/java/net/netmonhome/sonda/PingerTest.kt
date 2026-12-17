package net.netmonhome.sonda

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** Prova di riserva quando il comando ping non va: una porta TCP che risponde vuol dire «acceso». */
class PingerTest {
    @Test
    fun tcpAnswerOrRefusalMeansUp() {
        val open = FakeHttp { FakeHttp.Response(200, ByteArray(0)) }
        try {
            assertNotNull(Pinger.tcp("127.0.0.1", 1, listOf(open.port)))
        } finally {
            open.stop()
        }
        val closed = java.net.ServerSocket(0).use { it.localPort }
        assertNotNull(Pinger.tcp("127.0.0.1", 1, listOf(closed)))          // rifiutata: il dispositivo c'è
        assertNull(Pinger.tcp("nome.che.non.esiste.invalid", 1))
    }
}
