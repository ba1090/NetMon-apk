package net.netmonhome.sonda

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class ProbeConfigTest {
    @Test
    fun serverUrl() {
        assertTrue(ProbeConfig.validServerUrl("https://netmonhome.net/api/report"))
        assertTrue(ProbeConfig.validServerUrl("http://192.168.1.5:8000/api/report"))
        assertTrue(ProbeConfig.validServerUrl("http://nas.local/api/report"))
        assertFalse(ProbeConfig.validServerUrl("http://example.com/api/report"))      // token in chiaro
        assertFalse(ProbeConfig.validServerUrl("https://example.com/api/other"))
        assertFalse(ProbeConfig.validServerUrl("https://u:p@example.com/api/report"))
        assertFalse(ProbeConfig.validServerUrl("https://example.com/api/report?x=1"))
        assertEquals("https://a.b", ProbeConfig.baseUrl("https://a.b/api/report"))
    }

    @Test
    fun hosts() {
        assertTrue(ProbeConfig.validHost("192.168.1.1"))
        assertTrue(ProbeConfig.validHost("fritz.box"))
        assertTrue(ProbeConfig.validHost("fe80::1"))
        assertFalse(ProbeConfig.validHost("fe80::1%wlan0"))
        assertFalse(ProbeConfig.validHost("-c 1000 x"))
        assertFalse(ProbeConfig.validHost("999.1.1.1"))
        assertFalse(ProbeConfig.validHost(""))
    }

    @Test
    fun remoteConfig() {
        val cfg = ProbeConfig(devices = linkedMapOf("a" to "1.1.1.1"), interval = 60)
        val remote = JSONObject("""{"devices":{"router":"192.168.1.1","nas":"nas.lan"},"interval":30,
            "ping_count":99,"alert_mode":"proporzionale","probe_name":"casa","traffic_interval":1}""")
        val out = cfg.withRemote(remote, 7)
        assertEquals(setOf("router", "nas"), out.devices.keys)   // l'ordine lo tiene org.json di Android, non quello dei test
        assertEquals(30, out.interval)
        assertEquals(2, out.pingCount)              // fuori limite: resta quello di prima
        assertEquals("proporzionale", out.alertMode)
        assertEquals("casa", out.probeName)
        assertEquals(30, out.trafficInterval)       // 1 non valido
        assertEquals(7, out.configRev)
    }

    @Test(expected = IllegalArgumentException::class)
    fun remoteConfigBadDevice() {
        ProbeConfig().withRemote(JSONObject("""{"devices":{"x":"-rf"}}"""), 1)
    }

    @Test
    fun jsonRoundTrip() {
        val cfg = ProbeConfig(token = "sonda_x", devices = linkedMapOf("b" to "1.2.3.4", "a" to "5.6.7.8"), configRev = 3)
        assertEquals(cfg, ProbeConfig.fromJson(JSONObject(cfg.toJson().toString())))
    }

    @Test
    fun buffer() {
        val dir = Files.createTempDirectory("buf").toFile()
        val b = ReportBuffer(dir)
        repeat(450) { b.append(JSONObject().put("ts", it)) }
        assertEquals(450, b.count())
        val sent = mutableListOf<JSONArray>()
        try {
            b.flush { if (sent.size == 1) throw HttpError("giù"); sent.add(it) }
        } catch (e: HttpError) { }
        assertEquals(250, ReportBuffer(dir).count())    // restano solo quelli non inviati
        b.flush { sent.add(it) }
        assertEquals(0, b.count())
        assertEquals(200, sent[1].getJSONObject(0).getInt("ts"))
    }

    @Test
    fun remoteConfigWithNullName() {
        val remote = org.json.JSONObject("""{"devices": {"gw": "192.168.1.1"}, "interval": 60, "probe_name": null,
            "router_poll": null, "net_reboot": null, "alert_mode": "fisso"}""")
        val c = ProbeConfig(probeName = "casa").withRemote(remote, 7)
        org.junit.Assert.assertEquals("casa", c.probeName)
        org.junit.Assert.assertEquals(mapOf("gw" to "192.168.1.1"), c.devices.toMap())
        org.junit.Assert.assertEquals(7, c.configRev)
    }
}
