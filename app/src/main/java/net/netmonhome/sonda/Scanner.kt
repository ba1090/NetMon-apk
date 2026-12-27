package net.netmonhome.sonda

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.cert.X509Certificate
import java.util.Date
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

/**
 * Controllo di sicurezza di un dispositivo della rete di casa, chiesto dalla pagina (o una volta al
 * giorno dal server), come run_scan() in probe.py. Solo indirizzi privati: la sonda non scansiona mai
 * Internet, qualunque cosa chieda il server. Connessioni TCP normali, poche alla volta e con pause brevi
 * (alcuni dispositivi IoT economici si bloccano con le scansioni aggressive). Sui servizi trovati solo
 * domande innocue (intestazione, certificato, «serve una password?»): nessun tentativo di entrare.
 */
object Scanner {
    private const val TAG = "NetMonSonda"
    data class P(val service: String, val risk: String, val note: String)

    const val PARALLEL = 6                    // connessioni contemporanee
    const val TIMEOUT_MS = 1200               // per porta
    val BUDGET = mapOf("veloce" to 60, "standard" to 150, "approfondito" to 900)   // secondi in tutto
    const val PORTCHECK_TIMEOUT_MS = 1000
    const val PORTCHECK_BUDGET_MS = 8000L

    // porta -> (servizio, rischio se aperta, nota). Rischio: alta | media | bassa | info (da probe.py)
    val PORTS: Map<Int, P> = linkedMapOf(
        21 to P("FTP", "media", "trasferimento file senza cifratura: password in chiaro sulla rete"),
        22 to P("SSH", "info", "accesso remoto cifrato: usa password robuste o chiavi"),
        23 to P("Telnet", "alta", "accesso remoto senza cifratura, tipico delle botnet IoT (Mirai): va disattivato"),
        25 to P("SMTP", "bassa", "server di posta"),
        53 to P("DNS", "info", "server DNS"),
        80 to P("HTTP", "info", "pagina web senza HTTPS"),
        81 to P("HTTP", "info", "pagina web senza HTTPS"),
        110 to P("POP3", "bassa", "posta senza cifratura"),
        111 to P("RPC", "media", "servizio di sistema esposto (rpcbind)"),
        135 to P("MS RPC", "media", "servizio Windows esposto"),
        139 to P("NetBIOS", "media", "condivisione file Windows (vecchio protocollo)"),
        143 to P("IMAP", "bassa", "posta senza cifratura"),
        161 to P("SNMP", "media", "gestione di rete: spesso con password predefinite"),
        443 to P("HTTPS", "info", "pagina web cifrata"),
        445 to P("SMB", "media", "condivisione file Windows: tienila solo se necessaria"),
        502 to P("Modbus", "alta", "protocollo industriale senza autenticazione"),
        554 to P("RTSP", "media", "flusso video (telecamere)"),
        631 to P("IPP", "bassa", "stampante"),
        873 to P("rsync", "media", "sincronizzazione file"),
        1080 to P("SOCKS", "media", "proxy"),
        1883 to P("MQTT", "media", "messaggi IoT senza cifratura"),
        1900 to P("UPnP", "media", "configurazione automatica del router e dei dispositivi"),
        2323 to P("Telnet", "alta", "Telnet su porta alternativa, tipico delle botnet IoT: va disattivato"),
        2375 to P("Docker", "alta", "API di Docker senza cifratura: chi la raggiunge controlla il computer"),
        3000 to P("HTTP", "info", "pagina web (porta di sviluppo)"),
        3306 to P("MySQL", "media", "database raggiungibile dalla rete"),
        3389 to P("RDP", "alta", "desktop remoto di Windows: bersaglio frequente di attacchi"),
        5000 to P("HTTP/UPnP", "bassa", "pagina web o descrizione UPnP"),
        5353 to P("mDNS", "info", "scoperta dei dispositivi in rete"),
        5432 to P("PostgreSQL", "media", "database raggiungibile dalla rete"),
        5555 to P("ADB", "alta", "debug di Android aperto: chi lo raggiunge controlla il dispositivo"),
        5900 to P("VNC", "alta", "desktop remoto"),
        5901 to P("VNC", "alta", "desktop remoto"),
        6379 to P("Redis", "media", "database in memoria"),
        6668 to P("Tuya", "info", "dispositivo smart Tuya"),
        7547 to P("TR-069", "media", "gestione remota del router da parte dell'operatore"),
        8000 to P("HTTP", "info", "pagina web senza HTTPS"),
        8008 to P("HTTP", "info", "pagina web (Chromecast e simili)"),
        8080 to P("HTTP", "info", "pagina web senza HTTPS"),
        8081 to P("HTTP", "info", "pagina web senza HTTPS"),
        8123 to P("Home Assistant", "info", "Home Assistant"),
        8443 to P("HTTPS", "info", "pagina web cifrata"),
        8883 to P("MQTT TLS", "info", "messaggi IoT cifrati"),
        8888 to P("HTTP", "info", "pagina web senza HTTPS"),
        9000 to P("HTTP", "info", "pagina web"),
        9100 to P("Stampa RAW", "bassa", "stampante: accetta lavori da chiunque in rete"),
        9200 to P("Elasticsearch", "alta", "database spesso senza password"),
        11211 to P("Memcached", "media", "cache in memoria"),
        1880 to P("Node-RED", "media", "editor di automazioni"),
        27017 to P("MongoDB", "media", "database raggiungibile dalla rete"),
        37777 to P("Dahua DVR", "media", "videoregistratore di telecamere"),
        49152 to P("UPnP", "bassa", "descrizione UPnP del dispositivo"),
        62078 to P("iPhone sync", "info", "sincronizzazione di un dispositivo Apple")
    )

    val PORTS_DEEP: Map<Int, P> = linkedMapOf(
        1433 to P("MS SQL", "media", "database raggiungibile dalla rete"),
        1521 to P("Oracle", "media", "database raggiungibile dalla rete"),
        1723 to P("PPTP", "media", "VPN con cifratura debole"),
        2049 to P("NFS", "media", "cartelle condivise in rete (NFS)"),
        2379 to P("etcd", "alta", "archivio di configurazione spesso senza password"),
        3128 to P("Proxy", "media", "proxy web"),
        4444 to P("?", "media", "porta usata spesso da programmi di controllo remoto non voluti"),
        5060 to P("SIP", "info", "telefonia VoIP"),
        5357 to P("WSD", "info", "scoperta dei dispositivi Windows"),
        5601 to P("Kibana", "media", "pannello di analisi dati"),
        5672 to P("AMQP", "media", "code di messaggi"),
        5985 to P("WinRM", "media", "gestione remota di Windows"),
        5986 to P("WinRM", "media", "gestione remota di Windows"),
        6000 to P("X11", "alta", "schermo grafico raggiungibile dalla rete"),
        8009 to P("AJP", "media", "connettore di Tomcat"),
        8086 to P("InfluxDB", "media", "database raggiungibile dalla rete"),
        8090 to P("HTTP", "info", "pagina web senza HTTPS"),
        8291 to P("Winbox", "media", "gestione dei router MikroTik"),
        8384 to P("Syncthing", "info", "pannello di Syncthing"),
        9090 to P("HTTP", "info", "pagina web senza HTTPS"),
        9091 to P("HTTP", "info", "pagina web (Transmission e simili)"),
        9443 to P("HTTPS", "info", "pagina web cifrata"),
        10000 to P("Webmin", "media", "pannello di amministrazione del sistema"),
        11434 to P("Ollama", "media", "API di intelligenza artificiale senza password"),
        15672 to P("RabbitMQ", "media", "pannello delle code di messaggi"),
        16992 to P("Intel AMT", "alta", "gestione remota del computer a livello hardware"),
        16993 to P("Intel AMT", "alta", "gestione remota del computer a livello hardware"),
        25565 to P("Minecraft", "info", "server di gioco"),
        32400 to P("Plex", "info", "server multimediale Plex"),
        51413 to P("BitTorrent", "info", "condivisione file BitTorrent")
    )

    /** Altre porte note solo nel controllo approfondito (oltre a tutte quelle da 1 a 1024). */
    private val DEEP_EXTRA = listOf(1080, 2082, 2083, 4443, 5000, 5001, 7000, 7001, 7070, 7443, 8001, 8002, 8010,
        8088, 8089, 8180, 8181, 8200, 8500, 8880, 8889, 8899, 9001, 9080, 9999, 10001, 18080, 20000, 49153, 50000)
    private val HTTP_PORTS = setOf(80, 81, 3000, 5000, 8000, 8008, 8080, 8081, 8123, 8888, 9000, 1880, 49152)
    private val TLS_PORTS = setOf(443, 8443)

    fun ports(mode: String): Map<Int, P> = when (mode) {
        "veloce" -> PORTS.filter { (p, v) -> v.risk == "alta" || v.risk == "media" || p in setOf(22, 80, 443) }
        "approfondito" -> {
            val out = LinkedHashMap<Int, P>()
            for (p in 1..1024) out[p] = P("?", "bassa", "")
            out.putAll(PORTS_DEEP)
            for (p in DEEP_EXTRA) out.putIfAbsent(p, P("?", "bassa", ""))
            out.putAll(PORTS)
            out
        }
        else -> PORTS
    }

    /** IP privato del dispositivo, o IllegalArgumentException: la sonda controlla solo la rete di casa. */
    fun target(host: String, allowLoopback: Boolean = false): InetAddress {
        if (!ProbeConfig.validHost(host)) throw IllegalArgumentException("indirizzo non valido")
        var ip = ProbeConfig.parseIp(host) ?: InetAddress.getAllByName(host).first()
        if (ip is Inet6Address) {
            val b = ip.address
            if ((0 until 10).all { b[it].toInt() == 0 } && b[10].toInt() == -1 && b[11].toInt() == -1) {
                ip = InetAddress.getByAddress(b.copyOfRange(12, 16))          // IPv4 scritto come IPv6
            }
        }
        val b = ip.address.map { it.toInt() and 0xFF }
        val private = if (ip is Inet4Address) b[0] == 10 || (b[0] == 172 && b[1] in 16..31) || (b[0] == 192 && b[1] == 168)
            else (b[0] and 0xFE) == 0xFC
        if (!(private || (allowLoopback && ip.isLoopbackAddress)) || ip.isMulticastAddress || ip.isAnyLocalAddress || ip.isLinkLocalAddress) {
            throw IllegalArgumentException("${ip.hostAddress} non è un indirizzo della rete di casa: controllo non eseguito")
        }
        return ip
    }

    fun run(id: String, host: String, mode0: String, allowLoopback: Boolean = false,
            only: Map<Int, P>? = null): JSONObject {
        val mode = if (mode0 in BUDGET) mode0 else "standard"
        val t0 = System.currentTimeMillis()
        val out = JSONObject().put("id", id).put("host", host).put("mode", mode).put("ts", t0 / 1000.0)
        try {
            val ip = target(host, allowLoopback)
            out.put("ip", ip.hostAddress)
            val deadline = System.nanoTime() + BUDGET.getValue(mode) * 1_000_000_000L
            val table = only ?: ports(mode)                  // only: solo per i test
            val todo = ArrayDeque(table.keys.sorted())
            val found = ArrayList<JSONObject>()
            val workers = (1..PARALLEL).map {
                thread(isDaemon = true, name = "scan") {
                    while (System.nanoTime() < deadline) {
                        val port = synchronized(todo) { todo.removeFirstOrNull() } ?: return@thread
                        val sock = open(ip, port, TIMEOUT_MS)
                        if (sock == null) { Thread.sleep(50); continue }   // passo gentile anche sulle porte chiuse
                        var (service, risk, note) = table.getValue(port)
                        var detail: Pair<String, String>? = null
                        sock.use { s ->
                            if (port in PORTS) detail = detail(ip, port, s)
                            else unknownDetail(ip, s)?.let { (svc, r, n) -> service = svc; detail = r to n }
                        }
                        if (port in TLS_PORTS) detail = tlsDetail(ip, port) ?: detail
                        detail?.let { risk = it.first; note = it.second }
                        if (note.isEmpty()) note = "servizio non riconosciuto: controlla che sia voluto"
                        synchronized(found) {
                            found += JSONObject().put("port", port).put("service", service).put("risk", risk).put("note", note.take(160))
                        }
                        Thread.sleep(100)
                    }
                }
            }
            for (w in workers) w.join(maxOf(1000L, (deadline - System.nanoTime()) / 1_000_000 + 5000))
            out.put("ok", true).put("ports", JSONArray(found.sortedBy { it.getInt("port") }))
                .put("checked", table.size).put("complete", synchronized(todo) { todo.isEmpty() })
        } catch (e: Exception) {
            out.put("ok", false).put("error", (e.message ?: e.javaClass.simpleName).take(200))
        }
        out.put("seconds", Math.round((System.currentTimeMillis() - t0) / 100.0) / 10.0)
        Log.i(TAG, "Controllo di sicurezza ($mode) di $host: " + if (out.optBoolean("ok"))
            "${out.getJSONArray("ports").length()} porte aperte" else "non riuscito: ${out.optString("error")}")
        return out
    }

    /** Per i dispositivi che non rispondono al ping: la prima porta (tra quelle già viste aperte) che
     *  accetta una connessione. Solo indirizzi della rete di casa. */
    fun portCheck(devices: Map<String, String>, down: List<String>, ports: Map<String, List<Int>>,
                  allowLoopback: Boolean = false): Map<String, Int> {
        val found = LinkedHashMap<String, Int>()
        val deadline = System.nanoTime() + PORTCHECK_BUDGET_MS * 1_000_000
        for (name in down) {
            val list = ports[name] ?: continue
            val host = devices[name] ?: continue
            val ip = try { target(host, allowLoopback) } catch (e: Exception) { continue }
            for (port in list) {
                if (System.nanoTime() > deadline) return found
                val s = open(ip, port, PORTCHECK_TIMEOUT_MS) ?: continue
                s.close()
                found[name] = port
                break
            }
        }
        return found
    }

    /** Porte da provare quando il ping fallisce, come le manda il server (al massimo 5 per dispositivo). */
    fun portCheckFrom(raw: JSONObject): Map<String, List<Int>> {
        val out = LinkedHashMap<String, List<Int>>()
        for (name in raw.keys().asSequence().take(200)) {
            val a = raw.optJSONArray(name) ?: continue
            val ok = (0 until minOf(5, a.length())).mapNotNull { a.opt(it) as? Int }.filter { it in 1..65535 }
            if (ok.isNotEmpty()) out[name.take(40)] = ok
        }
        return out
    }

    private fun open(ip: InetAddress, port: Int, timeout: Int): Socket? = try {
        Socket().apply { connect(InetSocketAddress(ip, port), timeout) }
    } catch (e: IOException) {
        null
    }

    private fun recv(s: Socket, n: Int = 512, waitMs: Int = 1500): ByteArray = try {
        s.soTimeout = waitMs
        val buf = ByteArray(n)
        val r = s.getInputStream().read(buf)
        if (r <= 0) ByteArray(0) else buf.copyOf(r)
    } catch (e: IOException) {
        ByteArray(0)
    }

    private fun send(s: Socket, data: ByteArray) { s.getOutputStream().write(data); s.getOutputStream().flush() }
    private fun latin(b: ByteArray) = String(b, Charsets.ISO_8859_1)
    private fun host(ip: InetAddress) = if (ip is Inet6Address) "[${ip.hostAddress}]" else ip.hostAddress!!

    /** Domande innocue al servizio aperto: (rischio, nota) da sostituire, o null. */
    private fun detail(ip: InetAddress, port: Int, s: Socket): Pair<String, String>? = try {
        when (port) {
            21 -> {
                val banner = latin(recv(s)).trim().take(80)
                send(s, "USER anonymous\r\n".toByteArray())
                var r: Pair<String, String>? = null
                if (latin(recv(s)).startsWith("331")) {
                    send(s, "PASS netmon@example.com\r\n".toByteArray())
                    if (latin(recv(s)).startsWith("230")) r = "alta" to ("FTP accetta l'accesso anonimo, senza password" +
                        if (banner.isNotEmpty()) " ($banner)" else "")
                }
                r ?: if (banner.isEmpty()) null else "media" to "FTP senza cifratura: $banner"
            }
            23, 2323 -> null
            22 -> latin(recv(s)).trim().take(80).takeIf { it.isNotEmpty() }?.let { "info" to "accesso remoto cifrato: $it" }
            1883 -> {
                // CONNECT MQTT 3.1.1 senza utente né password: CONNACK 0 vuol dire «entra chiunque»
                send(s, byteArrayOf(0x10, 0x14, 0, 4) + "MQTT".toByteArray() + byteArrayOf(4, 2, 0, 30, 0, 8) + "netmon00".toByteArray())
                val r = recv(s, 4)
                if (r.size >= 4 && r[0].toInt() == 0x20 && r[3].toInt() == 0)
                    "alta" to "MQTT accetta connessioni senza password: chiunque in rete legge e comanda i dispositivi" else null
            }
            6379 -> {
                send(s, "PING\r\n".toByteArray())
                if (latin(recv(s, 64)).startsWith("+PONG")) "alta" to "Redis risponde senza password" else null
            }
            5900, 5901 -> {
                val ver = recv(s, 12)
                if (latin(ver).startsWith("RFB ")) {
                    send(s, ver)
                    val t = recv(s, 64)
                    val n = if (t.isNotEmpty()) t[0].toInt() and 0xFF else 0
                    if (t.size >= 2 && n > 0 && (1..minOf(n, t.size - 1)).any { t[it].toInt() == 1 })
                        "alta" to "VNC senza password: chiunque in rete vede e usa lo schermo" else null
                } else null
            }
            554 -> {
                send(s, "DESCRIBE rtsp://${host(ip)}/ RTSP/1.0\r\nCSeq: 1\r\nAccept: application/sdp\r\n\r\n".toByteArray())
                if (latin(recv(s, 200)).startsWith("RTSP/1.0 200")) "alta" to "il video della telecamera si apre senza password" else null
            }
            9200 -> {
                send(s, "GET / HTTP/1.0\r\nHost: ${host(ip)}\r\n\r\n".toByteArray())
                if (Regex("^HTTP/1\\.[01] 200").containsMatchIn(latin(recv(s, 200)))) "alta" to "Elasticsearch risponde senza password" else null
            }
            in HTTP_PORTS -> {
                send(s, "GET / HTTP/1.0\r\nHost: ${host(ip)}\r\nUser-Agent: netmon\r\n\r\n".toByteArray())
                val head = StringBuilder()
                while (head.length < 4096 && "\r\n\r\n" !in head) {
                    val c = recv(s, 1024)
                    if (c.isEmpty()) break
                    head.append(latin(c))
                }
                val text = head.toString()
                if (!text.startsWith("HTTP/")) null
                else {
                    val server = Regex("(?im)^server:\\s*(.{1,60})$").find(text)?.groupValues?.get(1)?.trim()
                    val what = PORTS.getValue(port).service
                    val note = (if (server != null) "$what: $server" else what) + " senza HTTPS"
                    when {
                        port == 1880 && " 200 " in text.substringBefore("\r\n") -> "alta" to "editor di Node-RED aperto senza password"
                        Regex("(?i)type=[\"']?password|www-authenticate:\\s*basic").containsMatchIn(text) ->
                            "media" to "$note: la password viaggia in chiaro"
                        else -> PORTS.getValue(port).risk to note
                    }
                }
            }
            else -> null
        }
    } catch (e: IOException) {
        null
    }

    /** Porta non in elenco (controllo approfondito): se risponde come pagina web lo dice. */
    private fun unknownDetail(ip: InetAddress, s: Socket): Triple<String, String, String>? = try {
        send(s, "GET / HTTP/1.0\r\nHost: ${host(ip)}\r\nUser-Agent: netmon\r\n\r\n".toByteArray())
        val text = latin(recv(s, 1024))
        if (!text.startsWith("HTTP/")) null
        else {
            val server = Regex("(?im)^server:\\s*(.{1,60})$").find(text)?.groupValues?.get(1)?.trim()
            Triple("HTTP", "info", "pagina web" + (server?.let { " ($it)" } ?: "") + " senza HTTPS")
        }
    } catch (e: IOException) {
        null
    }

    /** Certificato della pagina cifrata: scaduto, in scadenza o protocollo vecchio. Il certificato si
     *  legge senza verificarlo (i dispositivi di casa ne hanno quasi sempre uno fatto da sé): niente
     *  dati viaggiano su questa connessione. */
    private fun tlsDetail(ip: InetAddress, port: Int): Pair<String, String>? {
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(c: Array<X509Certificate>?, a: String?) {}
            override fun checkServerTrusted(c: Array<X509Certificate>?, a: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }
        return try {
            val ctx = SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(trustAll), null) }
            val raw = Socket().apply { connect(InetSocketAddress(ip, port), 3000); soTimeout = 3000 }
            (ctx.socketFactory.createSocket(raw, ip.hostAddress, port, true) as SSLSocket).use { s ->
                s.startHandshake()
                val version = s.session.protocol ?: ""
                val cert = s.session.peerCertificates.firstOrNull() as? X509Certificate
                val notes = ArrayList<String>()
                var risk = "info"
                if (version in setOf("TLSv1", "TLSv1.1", "SSLv3")) { notes += "protocollo vecchio ($version)"; risk = "media" }
                if (cert != null) {
                    val days = ((cert.notAfter.time - Date().time) / 86_400_000.0).let { Math.floor(it).toInt() }
                    if (days < 0) { notes += "certificato scaduto"; risk = "media" }
                    else if (days < 21) { notes += "certificato in scadenza tra $days giorni"; if (risk == "info") risk = "bassa" }
                }
                if (notes.isEmpty()) null else risk to "pagina cifrata: " + notes.joinToString(", ")
            }
        } catch (e: Exception) {
            null
        }
    }
}
