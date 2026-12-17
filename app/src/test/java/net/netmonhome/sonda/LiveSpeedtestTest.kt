package net.netmonhome.sonda

import org.junit.Assume.assumeTrue
import org.junit.Test

/** Solo a mano: ./gradlew testDebugUnitTest -Dnetmon.live=1 (misura la linea vera). */
class LiveSpeedtestTest {
    @Test
    fun live() {
        assumeTrue(System.getProperty("netmon.live") == "1")
        println("LIVE " + Speedtest().run("live"))
    }
}
