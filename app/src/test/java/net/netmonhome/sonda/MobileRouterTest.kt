package net.netmonhome.sonda

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.math.BigInteger
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64
import java.util.Random
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Router 4G/5G ZTE e TP-Link: finti router come nei test della sonda Python e confronto dei riepiloghi. */
class MobileRouterTest {
    private val servers = mutableListOf<FakeHttp>()
    private var now = 1_000_000L                     // orologio monotono finto (ms)
    private val clock = { now }

    @After
    fun stop() = servers.forEach { it.stop() }

    private fun res(name: String) = String(javaClass.getResource("/mobile/$name")!!.readBytes())
    private fun sha(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02X".format(it) }
    private fun json(s: String) = FakeHttp.Response(200, s.toByteArray(), mapOf("Content-Type" to "application/json"))

    // ------------------------------------------------------------------ ZTE

    private val fields = mapOf("network_type" to "ENDC", "network_provider" to "Operatore", "signalbar" to "4",
        "ppp_status" to "ppp_connected", "wan_ipaddr" to "10.1.2.3", "simcard_roam" to "Home",
        "wa_inner_version" to "BD_MC7010V1.0.0B05", "lte_rsrp" to "-95", "lte_rsrq" to "-11", "lte_snr" to "9.5",
        "lte_rssi" to "-67", "lte_ca_pcell_band" to "3", "Z5g_rsrp" to "-88", "Z5g_rsrq" to "-10.5", "Z5g_SINR" to "18",
        "nr5g_action_band" to "n78", "nr5g_cell_id" to "ab12", "realtime_tx_thrpt" to "125000",
        "realtime_rx_thrpt" to "2500000", "realtime_tx_bytes" to "1000", "realtime_rx_bytes" to "50000",
        "realtime_time" to "3600", "monthly_tx_bytes" to (2L shl 30).toString(), "monthly_rx_bytes" to (15L shl 30).toString(),
        "monthly_time" to "86400", "data_volume_limit_switch" to "1", "data_volume_limit_unit" to "data",
        "data_volume_limit_size" to "20_1024", "data_volume_alert_percent" to "80")

    /** Finto router ZTE: i campi si leggono solo dopo l'accesso (cookie stok). */
    inner class ZteFake(val password: String = "segreta", val mode: String = "sha", val user: String? = null) {
        var posts = 0
        var gets = 0
        val users = mutableListOf<String>()
        val values = HashMap(fields)
        var session = true                       // false: la sessione è caduta (qualcuno è entrato)
        private val ld = "ABCDEF0123"
        val server = FakeHttp { r -> handle(r) }.also { servers += it }
        val port get() = server.port

        private fun handle(r: FakeHttp.Request): FakeHttp.Response {
            if (r.method == "GET") {
                gets++
                assertTrue(r.header("Referer")!!.endsWith("/index.html"))
                val q = form(r.query ?: "")
                val cmds = q.getValue("cmd").split(",")
                if (cmds == listOf("LD")) return json(JSONObject().put("LD", if (mode == "b64") "" else ld).toString())
                val ok = session && "stok=ok" in (r.header("Cookie") ?: "")
                val o = JSONObject()
                for (c in cmds) o.put(c, if (ok) values[c] ?: "" else "")
                return json(o.put("loginfo", if (ok) "ok" else "").toString())
            }
            posts++
            val f = form(String(r.body))
            val pw = f["password"] ?: ""
            val good = if (mode == "b64") Base64.getEncoder().encodeToString(password.toByteArray()) else sha(sha(password) + ld)
            val okCookie = mapOf("Content-Type" to "application/json", "Set-Cookie" to "stok=ok; path=/")
            if (mode == "multi") {
                users += f["user"] ?: ""
                if (f["goformId"] != "LOGIN_MULTI_USER") return json("{\"result\":\"failure\"}")
                return if (pw == good && f["user"] == user) { session = true; FakeHttp.Response(200, "{\"result\":\"0\"}".toByteArray(), okCookie) }
                else json("{\"result\":\"3\"}")
            }
            if (f["goformId"] != "LOGIN") return json("{\"result\":\"failure\"}")
            users += f["username"] ?: ""
            if (user != null && f["username"] != user) return json("{\"result\":\"failure\"}")
            return if (pw == good) { session = true; FakeHttp.Response(200, "{\"result\":\"0\"}".toByteArray(), okCookie) }
            else json("{\"result\":\"3\"}")
        }

        private fun form(s: String) = s.split("&").filter { '=' in it }.associate {
            URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8")
        }

        fun zte(pw: String = password, u: String = "") = Zte("127.0.0.1", pw, u, port = port, clock = clock)
    }

    @Test
    fun summariesLikePython() {
        val exp = JSONObject(res("expected.json"))
        val z = exp.getJSONArray("zte")
        for (i in 0 until z.length()) {
            val c = z.getJSONObject(i)
            val got = Zte.summaryFrom(c.getJSONObject("in"))
            assertTrue("ZTE $i: $got\n!= ${c.get("out")}", FakeHttp.same(got, c.get("out")))
        }
        val t = exp.getJSONArray("tplink")
        for (i in 0 until t.length()) {
            val a = t.getJSONObject(i).getJSONArray("in")
            val cells = a.getJSONArray(1).let { l -> (0 until l.length()).map { l.getJSONObject(it) } }
            val got = Tplink.summaryFrom(a.getJSONObject(0), cells, a.getJSONObject(2), a.getJSONObject(3), a.getJSONObject(4), a.getString(5))
            assertTrue("TP-Link $i: $got\n!= ${t.getJSONObject(i).get("out")}", FakeHttp.same(got, t.getJSONObject(i).get("out")))
        }
        val n = exp.getJSONObject("network")
        for (k in n.keys()) assertEquals(k, n.getString(k), MobileRouters.networkName(k))
        val js = exp.getJSONArray("js")
        for (i in 0 until js.length()) {
            val c = js.getJSONArray(i)
            assertEquals(c.toString(), c.opt(2).takeIf { it != JSONObject.NULL }, Tplink.js(c.getString(0), c.getString(1)))
        }
    }

    @Test
    fun zteLoginShaAndRead() {
        val r = ZteFake()
        val z = r.zte()
        val s = z.summary()
        assertTrue(s.optBoolean("ok"))
        assertFalse(s.has("login_error"))
        assertEquals(-88.0, s.getJSONObject("nr").getDouble("rsrp"), 0.0)
        assertEquals(1, r.posts)
        z.summary()                                       // la sessione resta: nessun nuovo accesso
        assertEquals(1, r.posts)
        val c = z.countersSnapshot()!!
        assertEquals(listOf(1000L, 50000L, 125000L, 2500000L), listOf(c.sent, c.recv, c.rateUp, c.rateDown))
        val t = MobileRouters.test("zte", "127.0.0.1", "segreta", "", r.port)
        assertTrue(FakeHttp.same(t, JSONObject("""{"ok": true, "network": "5G NSA", "operator": "Operatore",
            "firmware": "BD_MC7010V1.0.0B05", "rsrp": -88.0, "sinr": 18.0}""")))
    }

    @Test
    fun zteOldFirmwareBase64() {
        val r = ZteFake(mode = "b64")
        assertEquals(2L shl 30, r.zte().summary().getLong("month_up"))
    }

    @Test
    fun zteWrongPasswordWaitsBeforeRetrying() {
        val r = ZteFake()
        val z = r.zte("sbagliata")
        assertEquals("password non accettata dal router", z.summary().getString("login_error"))
        assertEquals(3, r.posts)        // SHA256 (errore), LOGIN_MULTI_USER (non conosciuto), base64 (errore)
        assertTrue(z.summary().has("login_error"))
        assertEquals(3, r.posts)        // nessun altro tentativo per 15 minuti
        now += Zte.LOGIN_RETRY * 1000L
        z.summary()
        assertEquals(6, r.posts)
    }

    @Test
    fun zteFirmwareThatWantsTheUser() {
        val r = ZteFake(user = "admin")
        assertFalse(r.zte().summary().has("login_error"))
        assertEquals(listOf("", "", "admin"), r.users)
        r.users.clear()
        assertFalse(r.zte(u = "admin").summary().has("login_error"))
        assertEquals(listOf("admin"), r.users)
        r.users.clear()
        val s = r.zte(u = "altro").summary()
        assertTrue(s.getString("login_error").contains("controlla utente e password"))
        assertEquals(listOf("altro", "altro"), r.users)
    }

    @Test
    fun zteVodafoneMultiUser() {
        val r = ZteFake(mode = "multi", user = "Superuser")
        val s = r.zte(u = "Superuser").summary()
        assertFalse(s.has("login_error"))
        assertEquals("n78", s.getJSONObject("nr").getString("band"))
        assertEquals(1, r.posts)
        r.posts = 0
        assertEquals("utente o password non accettati dal router", r.zte("sbagliata", "Superuser").summary().getString("login_error"))
        assertEquals(1, r.posts)
    }

    @Test
    fun zteYieldsToSomeoneInTheWebPage() {
        val r = ZteFake()
        val z = r.zte()
        z.summary()
        assertEquals(1, r.posts)
        r.session = false                                 // qualcuno è entrato nella pagina del router
        now += 60_000
        val s = z.summary()
        assertEquals(1, r.posts)                          // la sonda non rientra (lo scollegherebbe)
        assertTrue(s.getString("login_error").contains("non rientra per 5 min"))
        assertEquals(-88.0, s.getJSONObject("nr").getDouble("rsrp"), 0.0)   // ultimi valori completi, con l'ora
        assertTrue(s.getDouble("stale_at") > 0)
        now += Mob.YIELD * 1000L
        assertFalse(z.summary().has("login_error"))
        assertEquals(2, r.posts)
    }

    @Test
    fun zteWithoutPasswordAndUnreachable() {
        val r = ZteFake()
        val s = r.zte("").summary()
        assertTrue(s.getString("login_error").contains("password"))
        assertEquals(0, r.posts)
        val dead = java.net.ServerSocket(0).use { it.localPort }
        val z = Zte("127.0.0.1", "x", port = dead, timeoutMs = 1000, clock = clock)
        try { z.summary(); fail() } catch (e: java.io.IOException) { }
        try { z.summary(); fail() } catch (e: RouterError) { assertTrue(e.message!!.contains("non rispondeva")) }
        val t = MobileRouters.test("zte", "127.0.0.1", "x", "", dead)
        assertTrue(t.getString("error").contains("non raggiungibile"))
    }

    @Test
    fun notAZteRouter() {
        val plain = FakeHttp { FakeHttp.Response(200, "<html>altro router</html>".toByteArray()) }.also { servers += it }
        val t = MobileRouters.test("zte", "127.0.0.1", "x", "", plain.port)
        assertFalse(t.getBoolean("ok"))
        assertTrue(t.getString("error").contains("ZTE"))
    }

    // ------------------------------------------------------------------ TP-Link

    private val rsa: Pair<BigInteger, BigInteger> = run {
        val rnd = Random(4242)
        val e = BigInteger.valueOf(65537)
        while (true) {
            val p = BigInteger.probablePrime(256, rnd)
            val q = BigInteger.probablePrime(256, rnd)
            val n = p * q
            val phi = (p - BigInteger.ONE) * (q - BigInteger.ONE)
            if (p != q && n.bitLength() == 512 && phi.gcd(e) == BigInteger.ONE) return@run n to e.modInverse(phi)
        }
        @Suppress("UNREACHABLE_CODE") error("")
    }

    private fun aes(mode: Int, key: String, iv: String, data: ByteArray): ByteArray =
        Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
            init(mode, SecretKeySpec(key.toByteArray(), "AES"), IvParameterSpec(iv.toByteArray()))
        }.doFinal(data)

    private fun unsign(sign: String): String {
        val (n, d) = rsa
        val out = java.io.ByteArrayOutputStream()
        for (i in sign.indices step 128) {
            val b = BigInteger(sign.substring(i, i + 128), 16).modPow(d, n).toByteArray()
            val block = ByteArray(64)
            val src = if (b.size > 64) b.copyOfRange(b.size - 64, b.size) else b
            System.arraycopy(src, 0, block, 64 - src.size, src.size)
            out.write(block)
        }
        return String(out.toByteArray()).trimEnd('\u0000')
    }

    private val cells = JSONArray("""[
        {"networkType": "3", "cellConnectionStatus": "1", "band": "1", "cid": "39150100", "PCI": "188",
         "RSRP": "-92", "RSRQ": "-7", "SNR": "135", "RSSI": "-87"},
        {"networkType": "8", "cellConnectionStatus": "1", "band": "78", "cid": "268435455", "PCI": "692",
         "SSRSRP": "-91", "SSRSRQ": "-11", "SSSINR": "140"},
        {"networkType": "3", "cellConnectionStatus": "2", "band": "3", "RSSI": "-100"}]""")

    /** Finto TP-Link: firma RSA, dati AES-CBC, un solo accesso alla volta (quello nuovo scollega l'altro). */
    inner class TpFake(val password: String = "segreta", val adminType: String = "user") {
        var active: String? = null               // null, "probe" o "other" (pagina aperta da qualcuno)
        var cookie: String? = null
        var keys: Pair<String, String>? = null
        var logins = 0; var attempts = 0; var logouts = 0; var reads = 0; var badSign = 0
        var forbid = 0
        val seq = 734512L
        var counters = longArrayOf(1000, 50000)
        val server = FakeHttp { r -> synchronized(this) { handle(r) } }.also { servers += it }
        val port get() = server.port

        private fun text(s: String, cookie: String? = null, status: Int = 200) = FakeHttp.Response(status, s.toByteArray(),
            mapOf("Content-Type" to "text/plain") + (cookie?.let { mapOf("Set-Cookie" to "JSESSIONID=$it; Path=/; HttpOnly") } ?: emptyMap()))

        private fun mine(r: FakeHttp.Request) = active == "probe" && cookie != null && "JSESSIONID=$cookie" in (r.header("Cookie") ?: "")

        private fun handle(r: FakeHttp.Request): FakeHttp.Response {
            if (r.method == "GET") {
                if (r.path != "/") return text("", status = 404)
                if (mine(r)) return text("<script>var token=\"tok-123\";</script>")
                return text("<script>var authTimes=0; var maxAuthTimes=1; var forbidFlag=$forbid; var forbidTime=0; " +
                    "var adminType=\"$adminType\";</script>")
            }
            when (r.path) {
                "/cgi/getBusy" -> return if (mine(r)) text("", status = 406)
                    else text("var isLogined=${if (active != null) 1 else 0}; var isBusy=0;")
                "/cgi/getGDPRParm" -> return text("var ee=\"010001\"; var nn=\"${rsa.first.toString(16).padStart(128, '0')}\"; " +
                    "var seq=\"$seq\"; \$.ret=0;")
                "/cgi_gdpr" -> {}
                else -> return text("", status = 404)
            }
            assertEquals("9", r.query)
            val parts = String(r.body).split("\r\n").filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
            val sig = unsign(parts.getValue("sign")).split("&").associate { it.substringBefore('=') to it.substringAfter('=') }
            val (key, iv) = if ("key" in sig) sig.getValue("key") to sig.getValue("iv")
                else if (mine(r)) keys!! else return text("", status = 403)
            val data = parts.getValue("data")
            if (sig["s"] != (seq + data.length).toString()) badSign++
            val req = JSONObject(String(aes(Cipher.DECRYPT_MODE, key, iv, Base64.getDecoder().decode(data))))
            val enc = { t: String -> Base64.getEncoder().encodeToString(aes(Cipher.ENCRYPT_MODE, key, iv, t.toByteArray())) }
            val d = req.getJSONObject("data")
            if (req.getString("oid") == "/cgi/login") {
                attempts++
                val user = String(Base64.getDecoder().decode(d.getString("UserName")))
                val pw = String(Base64.getDecoder().decode(d.getString("Passwd")))
                val want = if (adminType == "admin") "admin" else "user"
                val h = MessageDigest.getInstance("MD5").digest((user + pw).toByteArray()).joinToString("") { "%02x".format(it) }
                if (sig["h"] != h) badSign++
                if (user != want || pw != password) return text(enc("\$.ret=71233;"))
                logins++
                active = "probe"; cookie = "c$logins"; keys = key to iv
                return text(enc("\$.ret=0;"), cookie = cookie)
            }
            if (!mine(r)) return text("", status = 403)
            if (r.header("TokenID") != "tok-123") return text("", status = 403)
            if (req.getString("oid") == "/cgi/logout") {
                logouts++
                active = null; cookie = null
                return text(enc("\$.ret=0;"))
            }
            reads++
            val out = answer(req.getString("oid"), d.optString("stack"))
            return text(enc((if (out != null) JSONObject().put("success", true).put("data", out)
                else JSONObject().put("success", false).put("errorcode", 9003)).toString()))
        }

        private fun answer(oid: String, stack: String): Any? = when (oid) {
            "DEV2_LTE_LINK_CFG" -> JSONObject("""{"simStatus": "3", "networkType": "8", "roamingStatus": "0", "connectStatus": "4"}""")
            "DEV2_LTE_SERVING_CELL_INFO" -> JSONArray().also { a ->
                for (i in 0 until cells.length()) a.put(JSONObject(cells.getJSONObject(i).toString()).put("stack", "${i + 1},0,0,0,0,0"))
            }
            "DEV2_XTP_LTE_INTF_CFG" -> JSONObject().put("curRxSpeed", "250000").put("curTxSpeed", "12500")
                .put("totalStatistics", (54L shl 30).toString()).put("enableDataLimit", "1").put("dataLimit", "102400")
                .put("warningPercent", "90")
            "DEV2_LTE_PROF_STAT" -> JSONObject("""{"ispName": "Operatore", "spn": "OP"}""")
            "DEV2_DEV_INFO" -> JSONObject("""{"softwareVersion": "1.3.0 Build 260327", "modelName": "Archer NX200-Outdoor"}""")
            "DEV2_IP_INTF" -> JSONArray("""[{"stack": "1,0,0,0,0,0", "status": "Up", "X_TP_ConnType": "LAN", "X_TP_ConnName": "br0"},
                {"stack": "2,0,0,0,0,0", "status": "Down", "X_TP_ConnType": "PPP3G", "X_TP_ConnName": "ppp"},
                {"stack": "5,0,0,0,0,0", "status": "Up", "X_TP_ConnType": "", "X_TP_ConnName": "wan"}]""")
            "DEV2_IP_INTF_V4ADDR" -> JSONArray("""[{"stack": "1,1,0,0,0,0", "IPAddress": "192.168.254.1"},
                {"stack": "5,1,0,0,0,0", "IPAddress": "10.15.139.150"}]""")
            "DEV2_IP_INTF_STATS" -> if (stack == "5,0,0,0,0,0")
                JSONObject().put("bytesSent", counters[0].toString()).put("bytesReceived", counters[1].toString()) else null
            else -> null
        }

        fun tp(pw: String = password, u: String = "") = Tplink("127.0.0.1", pw, u, port = port, clock = clock)
    }

    @Test
    fun rsaLikeTheRouterPage() {
        val text = "k".repeat(70)                          // più lungo di un blocco: due blocchi
        val out = Tplink.rsa(text, rsa.first.toString(16).padStart(128, '0'), "010001")
        assertEquals(256, out.length)
        assertEquals(text, unsign(out))
        assertEquals("{\"a\":\"\\/x\\\"\\u00e8\"}".replace("\\/", "/"), Tplink.obj("a" to Tplink.str("/x\"è")))
    }

    @Test
    fun tplinkLoginReadAndLogout() {
        val r = TpFake()
        val t = r.tp()
        val s = t.summary()
        assertFalse(s.toString(), s.has("login_error"))
        assertEquals("5G NSA", s.getString("network"))
        assertEquals(true, s.get("connected"))
        assertEquals(-91.0, s.getJSONObject("nr").getDouble("rsrp"), 0.0)
        assertTrue(s.getString("firmware").startsWith("1.3.0"))
        assertEquals("10.15.139.150", s.getString("ip"))
        assertEquals(listOf(1, 1, 0), listOf(r.logins, r.logouts, r.badSign))
        assertNull(r.active)                               // uscita subito
        val c = t.countersSnapshot()!!
        assertEquals(listOf(1000L, 50000L), listOf(c.sent, c.recv))
        t.summary()
        assertEquals(listOf(2, 2), listOf(r.logins, r.logouts))
        val ok = MobileRouters.test("tplink", "127.0.0.1", "segreta", "", r.port)
        assertTrue(ok.toString(), ok.getBoolean("ok"))
        assertEquals("Operatore", ok.getString("operator"))
        assertEquals(-91.0, ok.getDouble("rsrp"), 0.0)
    }

    @Test
    fun tplinkWaitsFiveMinutesBeforeKickingSomeoneOut() {
        val r = TpFake()
        val t = r.tp()
        r.active = "other"
        assertTrue(t.summary().getString("login_error").contains("non entra per 5 min"))
        assertEquals(0, r.attempts)
        r.active = null
        assertFalse(t.summary().has("login_error"))
        r.active = "other"
        val s = t.summary()
        assertEquals(1, r.attempts)
        assertTrue(s.getString("login_error").contains("non entra per"))
        assertEquals(-91.0, s.getJSONObject("nr").getDouble("rsrp"), 0.0)   // ultimi valori completi, con l'ora
        assertTrue(s.getDouble("stale_at") > 0)
        now += Mob.YIELD * 1000L + 1000                     // passati i 5 minuti: entra (l'altro è scollegato) ed esce
        assertFalse(t.summary().has("login_error"))
        assertEquals(2, r.logins)
        assertNull(r.active)
        assertEquals(0L, t.waitingSince)
    }

    @Test
    fun tplinkWrongPasswordAdminAndLockout() {
        val r = TpFake()
        val t = r.tp("sbagliata")
        val s = t.summary()
        assertTrue(s.getString("login_error").contains("non accettati"))
        assertTrue(s.getString("login_error").contains("«user»"))
        assertEquals(1, r.attempts)
        assertNull(r.active)
        t.summary()
        assertEquals(1, r.attempts)                         // nessun nuovo tentativo per 15 minuti
        assertFalse(MobileRouters.test("tplink", "127.0.0.1", "sbagliata", "", r.port).getBoolean("ok"))
        assertTrue(r.tp("").summary().getString("login_error").contains("senza password"))

        val a = TpFake(adminType = "admin")
        assertFalse(a.tp().summary().has("login_error"))
        a.forbid = 1
        val out = MobileRouters.test("tplink", "127.0.0.1", "segreta", "", a.port)
        assertFalse(out.getBoolean("ok"))
        assertTrue(out.getString("error").contains("troppi tentativi"))
        assertEquals(1, a.attempts)                         // col blocco non si prova nemmeno
    }

    // ------------------------------------------------------------------ sonda: riepilogo e traffico

    @Test
    fun probeSummaryAndTraffic() {
        val r = ZteFake()
        val routers = MobileRouters(clock)
        val base = ProbeConfig(zteEnabled = true, zteHost = "127.0.0.1", ztePassword = "segreta")
        assertNull(routers.summary(base.copy(zteEnabled = false), "zte"))
        assertNull(ProbeConfig(zteEnabled = true, zteHost = "non valido!").mobile("zte"))
        assertEquals(60, base.routerEvery("zte"))
        assertEquals(120, base.copy(routerPoll = mapOf("zte" to 120)).routerEvery("zte"))
        // il finto router ha una porta sua: sessione fatta qui, poi la stessa per riepilogo e traffico
        val z = r.zte()
        val sampler = TrafficSampler({ Fritz() }, { listOf("zte" to z) })
        z.summary()
        val gets = r.gets
        sampler.step(base, now)                             // contatori presi dal riepilogo appena letto
        now += 10_000
        sampler.step(base, now)                             // nessun riepilogo nuovo: nessun campione
        assertEquals(gets, r.gets)                          // e nessuna richiesta in più al router
        r.values["realtime_rx_bytes"] = "1050000"
        Thread.sleep(20)
        z.summary()
        now += 10_000
        sampler.step(base, now)
        val samples = sampler.take()["zte"]!!
        assertEquals(2, samples.length())
        assertEquals(2_500_000L * 8, samples.getJSONArray(0).getLong(2))      // primo: velocità del router
        assertTrue(samples.getJSONArray(1).getLong(2) > 1_000_000)             // poi dai contatori

        // MobileRouters: riepilogo rimandato se chiesto prima di router_poll, errori come in probe.py
        val off = routers.summary(base.copy(zteHost = "127.0.0.2"), "zte")!!
        assertFalse(off.getBoolean("ok"))
        assertTrue(off.getString("error"), off.getString("error").startsWith("router non raggiungibile"))
        assertTrue(routers.active(base).single().first == "zte")
        assertTrue(routers.active(base.copy(zteEnabled = false)).isEmpty())
        val json = base.copy(tplinkEnabled = true, tplinkPassword = "x").toJson()
        val back = ProbeConfig.fromJson(json)
        assertEquals(listOf(true, "segreta", true, "192.168.254.1"), listOf(back.zteEnabled, back.ztePassword, back.tplinkEnabled, back.tplinkHost))
        assertFalse(base.sharedJson().toString().contains("segreta"))       // mai al server
    }
}
