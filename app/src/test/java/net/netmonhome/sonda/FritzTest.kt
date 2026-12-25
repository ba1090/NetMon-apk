package net.netmonhome.sonda

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.security.MessageDigest
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/** Un finto FRITZ!Box (TR-064 con autenticazione Digest) e il confronto con la sonda Python. */
class FritzTest {
    private lateinit var server: FakeHttp
    private var port = 0
    private val calls = mutableListOf<String>()
    private var rxBytes = 1_000_000L
    private var lanRx = 0L

    private fun res(name: String) = javaClass.getResource("/fritz/$name")!!.readBytes()

    @Before
    fun start() {
        server = FakeHttp { handle(it) }
        port = server.port
    }

    @After
    fun stop() = server.stop()

    private fun send(status: Int, body: ByteArray, type: String = "text/xml", extra: Map<String, String> = emptyMap()) =
        FakeHttp.Response(status, body, mapOf("Content-Type" to type) + extra)

    private fun md5(s: String) = MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    /** Controlla l'intestazione Digest come il FRITZ!Box (utente netmon, password segreta). */
    private fun authorized(ex: FakeHttp.Request): Boolean {
        val h = ex.header("Authorization") ?: return false
        val p = Regex("(\\w+)=(\"([^\"]*)\"|([^,\\s]+))").findAll(h)
            .associate { it.groupValues[1] to (it.groups[3]?.value ?: it.groupValues[4]) }
        val ha1 = md5("${p["username"]}:$REALM:segreta")
        val ha2 = md5("${ex.method}:${p["uri"]}")
        return p["username"] == "netmon" && p["nonce"] == NONCE &&
            p["response"] == md5("$ha1:$NONCE:${p["nc"]}:${p["cnonce"]}:auth:$ha2")
    }

    private fun soap(action: String, svc: String, values: Map<String, Any>) =
        ("<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body>" +
            "<u:${action}Response xmlns:u=\"urn:dslforum-org:service:$svc:1\">" +
            values.entries.joinToString("") { "<${it.key}>${it.value}</${it.key}>" } +
            "</u:${action}Response></s:Body></s:Envelope>").toByteArray()

    private fun handle(ex: FakeHttp.Request): FakeHttp.Response {
        val path = ex.path
        return when {
            path == "/tr64desc.xml" -> send(200, DESC.toByteArray())
            path == "/hostlist.lua" -> send(200, res("hostlist.xml"))
            path == "/meshlist.lua" -> send(200, res("mesh.json"), "application/json")
            path.startsWith("/upnp/control/") -> {
                val svc = path.removePrefix("/upnp/control/")
                val action = ex.header("SOAPAction")!!.substringAfter('#')
                calls += "$svc#$action"
                if (action != "X_AVM-DE_GetUserList" && !authorized(ex)) {
                    return send(401, "<html>401</html>".toByteArray(), "text/html", mapOf("WWW-Authenticate" to
                        "Digest realm=\"$REALM\", nonce=\"$NONCE\", algorithm=MD5, qop=\"auth\""))
                }
                val v: Map<String, Any> = when ("$svc#$action") {
                    "LANConfigSecurity1#X_AVM-DE_GetUserList" -> mapOf("NewX_AVM-DE_UserList" to
                        "&lt;List&gt;&lt;Username last_user=\"0\"&gt;admin&lt;/Username&gt;" +
                        "&lt;Username last_user=\"1\"&gt;netmon&lt;/Username&gt;&lt;/List&gt;")
                    "WANIPConn1#GetStatusInfo" -> mapOf("NewConnectionStatus" to "Connected", "NewUptime" to 3600)
                    "WANIPConn1#GetExternalIPAddress" -> mapOf("NewExternalIPAddress" to "203.0.113.7")
                    "DeviceInfo1#GetInfo" -> mapOf("NewUpTime" to 86400, "NewSoftwareVersion" to "154.07.57")
                    "WANCommonIFC1#GetCommonLinkProperties" -> mapOf("NewLayer1UpstreamMaxBitRate" to 40_000_000,
                        "NewLayer1DownstreamMaxBitRate" to 250_000_000)
                    "WANCommonIFC1#GetAddonInfos" -> {
                        rxBytes += 5_000_000
                        mapOf("NewByteSendRate" to 1000, "NewByteReceiveRate" to 50000,
                            "NewX_AVM_DE_TotalBytesSent64" to 500_000, "NewX_AVM_DE_TotalBytesReceived64" to rxBytes)
                    }
                    "Hosts1#X_AVM-DE_GetHostListPath" -> mapOf("NewX_AVM-DE_HostListPath" to "/hostlist.lua?sid=abc")
                    "Hosts1#X_AVM-DE_GetMeshListPath" -> mapOf("NewX_AVM-DE_MeshListPath" to "/meshlist.lua?sid=abc")
                    "WLANConfiguration1#GetInfo" -> mapOf("NewEnable" to 1, "NewSSID" to "Casa",
                        "NewX_AVM-DE_FrequencyBand" to "2400", "NewChannel" to 6)
                    "WLANConfiguration2#GetInfo" -> mapOf("NewEnable" to 1, "NewSSID" to "Ospiti", "NewChannel" to 6)
                    "WLANConfiguration1#GetTotalAssociations" -> mapOf("NewTotalAssociations" to 4)
                    "WLANConfiguration2#GetTotalAssociations" -> mapOf("NewTotalAssociations" to 1)
                    "LANEthernetInterfaceConfig1#GetStatistics" -> {
                        lanRx += 1_250_000
                        mapOf("NewBytesReceived" to lanRx, "NewBytesSent" to 250_000)
                    }
                    else -> return send(500, ("<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\">" +
                        "<s:Body><s:Fault><detail><UPnPError><errorCode>401</errorCode>" +
                        "<errorDescription>Invalid Action</errorDescription></UPnPError></detail></s:Fault>" +
                        "</s:Body></s:Envelope>").toByteArray())
                }
                send(200, soap(action, svc, v))
            }
            else -> send(404, ByteArray(0))
        }
    }

    private fun cfg(password: String = "segreta") =
        ProbeConfig(fritzEnabled = true, fritzHost = "127.0.0.1", fritzUser = "", fritzPassword = password)

    @Test
    fun guestHostsOnlyGuestsWithNameOrIp() {
        val hosts = listOf(
            mapOf("MACAddress" to "aa:bb:cc:00:00:01", "HostName" to "Ospite", "IPAddress" to "192.168.189.20",
                "X_AVM-DE_Guest" to "1", "Active" to "0"),
            mapOf("MACAddress" to "aa:bb:cc:00:00:02", "HostName" to "", "IPAddress" to "192.168.189.21"),
            mapOf("MACAddress" to "aa:bb:cc:00:00:03", "HostName" to "Casa", "IPAddress" to "192.168.178.5"),
            mapOf("MACAddress" to "", "HostName" to "Senza MAC", "X_AVM-DE_Guest" to "1"),
            mapOf("MACAddress" to "aa:bb:cc:00:00:04", "HostName" to "", "IPAddress" to "", "X_AVM-DE_Guest" to "1"),
        )
        val g = Fritz.guestHosts(hosts)
        assertEquals(2, g.length())
        assertEquals("AA:BB:CC:00:00:01", g.getJSONObject(0).getString("mac"))
        assertEquals("Ospite", g.getJSONObject(0).getString("name"))
        assertEquals("192.168.189.21", g.getJSONObject(1).getString("ip"))
        val many = (1..150).map { mapOf("MACAddress" to "m$it", "HostName" to "h$it", "X_AVM-DE_Guest" to "1") }
        assertEquals(Fritz.GUEST_HOSTS_MAX, Fritz.guestHosts(many).length())
    }

    @Test
    fun summaryFromFakeFritz() {
        var now = 1_000_000L
        val fritz = Fritz(clock = { now }, port = port)
        val s = fritz.summary(cfg())!!
        assertTrue(s.toString(), s.getBoolean("ok"))
        assertEquals("FRITZ!Box 7590", s.getString("model"))
        assertEquals("7.57", s.getString("firmware"))
        assertEquals(true, s.get("connected"))
        assertEquals("203.0.113.7", s.getString("external_ip"))
        assertEquals(250_000_000L, s.getLong("max_down"))
        assertEquals(400_000L, s.getLong("rate_down"))           // byte/s * 8
        assertEquals(4, s.getInt("hosts_known"))
        assertEquals(3, s.getInt("hosts_active"))
        assertEquals(1, s.getInt("lan_active"))
        val wl = s.getJSONArray("wlans")
        assertEquals("2,4 GHz", wl.getJSONObject(0).getString("band"))
        assertTrue(wl.getJSONObject(1).getBoolean("guest"))
        val g = s.getJSONArray("guests").getJSONObject(0)
        assertEquals("CC:00:00:00:00:07", g.getString("mac"))
        assertEquals("Ospite", g.getString("name"))
        assertEquals(2, s.getJSONObject("mesh").getJSONArray("nodes").length())
        assertEquals(4, s.getJSONArray("netdev").length())
        assertFalse(s.has("fiber"))                              // servizio fibra assente

        // secondo riepilogo poco dopo: mesh ed elenco dispositivi non si rimandano
        now += 60_000
        val s2 = fritz.summary(cfg())!!
        assertFalse(s2.has("mesh"))
        assertFalse(s2.has("netdev"))
        assertEquals(86400L + 60, s2.getLong("device_uptime"))
    }

    @Test
    fun wrongPassword() {
        val s = Fritz(clock = { 0L }, port = port).summary(cfg("sbagliata"))!!
        assertFalse(s.getBoolean("ok"))
        assertTrue(s.getString("error"), s.getString("error").contains("password"))
    }

    @Test
    fun unreachable() {
        server.stop()
        val s = Fritz(clock = { 0L }, port = port).summary(cfg())!!
        assertFalse(s.getBoolean("ok"))
    }

    @Test
    fun disabled() {
        assertNull(Fritz(port = port).summary(ProbeConfig()))
    }

    @Test
    fun wifiOnlySummary() {
        var now = 0L
        val fritz = Fritz(clock = { now }, port = port)
        val box = FritzBox("ab12", "Repeater", "127.0.0.1", "", "segreta", "wifi")
        val s1 = fritz.summary(box)
        assertTrue(s1.toString(), s1.getBoolean("ok"))
        assertEquals(2, s1.getJSONArray("wlans").length())
        assertFalse(s1.has("external_ip"))                        // Internet lo conosce il principale
        assertFalse(s1.has("lan_rx_rate"))                        // primo giro: nessuna media
        now += 10_000
        val s2 = fritz.summary(box)
        assertEquals(1_000_000L, s2.getLong("lan_rx_rate"))       // 1,25 MB in 10 s = 1 Mbit/s
        assertEquals(10.0, s2.getDouble("lan_dt"), 0.0)
        assertFalse(calls.any { it.startsWith("WANIPConn1") })
    }

    @Test
    fun boxesAndRouterPoll() {
        val more = (1..6).map { FritzBox("b$it", "R$it", "10.0.0.$it", role = if (it == 1) "main" else "wifi") }
        val c = ProbeConfig(fritzEnabled = true, fritzHost = "192.168.178.1", fritzMore = more, fritzMax = 2,
            trafficInterval = 30, routerPoll = mapOf("b1" to 0))
        assertEquals(listOf("main", "b1", "b2"), c.fritzBoxes().map { it.id })
        assertEquals(30, c.routerEvery("main"))
        assertEquals(0, c.routerEvery("b1"))
        assertEquals(30, c.routerEvery("b2"))
        val rp = ProbeConfig.cleanRouterPoll(JSONObject("""{"main":5,"ab":1,"cd":120,"zte":10,"EF":30,"gh":0}"""))
        assertEquals(mapOf("cd" to 120, "zte" to 60, "gh" to 0), rp)
        val back = ProbeConfig.fromJson(JSONObject(c.toJson().toString()))
        assertEquals(c.fritzMore, back.fritzMore)
        assertEquals(c.routerPoll, back.routerPoll)
        assertFalse(c.sharedJson().toString().contains("10.0.0."))   // gli altri FRITZ!Box non vanno al server
    }

    @Test
    fun trafficOfSeveralBoxes() {
        val fritzes = HashMap<String, Fritz>()
        val sampler = TrafficSampler({ id -> fritzes.getOrPut(id) { Fritz(clock = { 0L }, port = port) } })
        val c = ProbeConfig(fritzEnabled = true, fritzHost = "127.0.0.1", fritzPassword = "segreta", trafficInterval = 30,
            fritzMore = listOf(FritzBox("b1", "Altro posto", "127.0.0.1", "", "segreta", "main"),
                FritzBox("b2", "Repeater", "127.0.0.1", "", "segreta", "wifi")))
        val wait = sampler.step(c, now = 1_000_000)
        assertEquals(30_000L, wait)
        val t = sampler.take()
        assertEquals(setOf("main", "b1"), t.keys)                 // il ripetitore non ha traffico Internet
        assertTrue(sampler.take().isEmpty())
        sampler.step(c, now = 1_010_000)                          // non ancora il suo turno
        assertTrue(sampler.take().isEmpty())
    }

    @Test
    fun trafficSamples() {
        val fritz = Fritz(clock = { 0L }, port = port)
        val sampler = TrafficSampler({ fritz })
        val box = cfg().fritzBoxes().first()
        sampler.add("main", fritz.addonInfos(box), 30)
        val c2 = fritz.addonInfos(box)
        sampler.add("main", c2.copy(ts = c2.ts + 10), 30)
        val t = sampler.take()["main"]!!
        assertEquals(2, t.length())
        assertEquals(400_000L, t.getJSONArray(0).getLong(2))         // primo: velocità istantanea
        assertEquals(30.0, t.getJSONArray(0).getDouble(3), 0.0)
        assertEquals(4_000_000.0, t.getJSONArray(1).getDouble(2), 40_000.0)   // 5 MB in ~10 s = 4 Mbit/s
        assertTrue(sampler.take().isEmpty())
    }

    @Test
    fun meshAndNetDevicesLikePython() {
        val expected = JSONObject(String(res("expected.json")))
        val byMac = HashMap<String, JSONObject>()
        val mesh = Fritz.parseMesh(JSONObject(String(res("mesh.json"))), byMac)!!
        assertTrue("mesh:\n$mesh\n${expected.get("mesh")}", FakeHttp.same(mesh, expected.getJSONObject("mesh")))
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(res("hostlist.xml").inputStream())
        val items = doc.getElementsByTagName("Item")
        val hosts = (0 until items.length).map { i ->
            val e = items.item(i) as Element
            val m = HashMap<String, String>()
            var n = e.firstChild
            while (n != null) { if (n is Element) m[n.nodeName] = n.textContent; n = n.nextSibling }
            m
        }.sortedBy { it["Index"]!!.toInt() }
        val nd = Fritz.netDevices(hosts, byMac)
        assertTrue("netdev:\n$nd\n${expected.get("netdev")}", FakeHttp.same(nd, expected.getJSONArray("netdev")))
    }

    companion object {
        const val REALM = "F!Box SOAP-Auth"
        const val NONCE = "0123456789ABCDEF"
        private fun svc(id: String) = "<service><serviceType>urn:dslforum-org:service:$id:1</serviceType>" +
            "<serviceId>urn:X_AVM-DE_x-com:serviceId:$id</serviceId><controlURL>/upnp/control/$id</controlURL>" +
            "<eventSubURL>/upnp/control/$id</eventSubURL><SCPDURL>/$id.xml</SCPDURL></service>"
        val DESC = "<?xml version=\"1.0\"?><root xmlns=\"urn:dslforum-org:device-1-0\">" +
            "<systemVersion><HW>226</HW><Major>154</Major><Minor>7</Minor><Patch>57</Patch>" +
            "<Display>154.07.57</Display></systemVersion>" +
            "<device><deviceType>urn:dslforum-org:device:InternetGatewayDevice:1</deviceType>" +
            "<modelName>FRITZ!Box 7590</modelName><serviceList>" +
            listOf("DeviceInfo1", "LANConfigSecurity1", "Hosts1", "WANCommonIFC1", "WANIPConn1",
                "WLANConfiguration1", "WLANConfiguration2", "LANEthernetInterfaceConfig1").joinToString("") { svc(it) } +
            "</serviceList></device></root>"
    }
}
