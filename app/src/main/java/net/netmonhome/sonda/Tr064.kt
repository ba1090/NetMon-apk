package net.netmonhome.sonda

import org.w3c.dom.Element
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import javax.xml.parsers.DocumentBuilderFactory

/** Il FRITZ!Box ha risposto con un errore SOAP (azione non supportata, permessi): non è un problema di rete. */
class Tr064Error(message: String) : Exception(message)

/** Utente o password rifiutati: come un errore di rete interrompe il riepilogo (nessun dato leggibile). */
class Tr064AuthError : IOException("utente o password del FRITZ!Box non accettati")

/**
 * Client TR-064 minimo per il FRITZ!Box, al posto della libreria Python fritzconnection: legge
 * tr64desc.xml (servizi, modello, versione del FRITZ!OS), chiama le azioni SOAP con l'autenticazione
 * HTTP Digest e scarica i file che il FRITZ!Box prepara (elenco dei dispositivi, mappa mesh).
 *
 * Gli errori di rete sono IOException (come OSError in Python): interrompono il riepilogo. Gli errori
 * SOAP sono Tr064Error: un dato manca, il resto continua.
 */
class Tr064(host: String, private var user: String, private val password: String,
            private val timeoutMs: Int = 8000, port: Int = 49000) {
    data class Service(val type: String, val controlUrl: String, val scpdUrl: String)

    val base = "http://" + (if (host.contains(':')) "[$host]" else host) + ":$port"
    var services: Map<String, Service> = emptyMap(); private set
    var modelName: String? = null; private set
    var systemVersion: String? = null; private set
    private var digest: DigestState? = null

    /** Legge la descrizione dei servizi. Da chiamare una volta, prima delle azioni. */
    fun load() {
        val doc = xml(get("/tr64desc.xml"))
        val out = linkedMapOf<String, Service>()
        val nodes = doc.getElementsByTagName("service")
        for (i in 0 until nodes.length) {
            val s = nodes.item(i) as Element
            val id = text(s, "serviceId") ?: continue
            val type = text(s, "serviceType") ?: continue
            val control = text(s, "controlURL") ?: continue
            out[id.substringAfterLast(':')] = Service(type, control, text(s, "SCPDURL") ?: "")
        }
        if (out.isEmpty()) throw IOException("a quell'indirizzo non risponde un FRITZ!Box (nessun servizio TR-064)")
        services = out
        modelName = doc.getElementsByTagName("modelName").item(0)?.textContent?.trim()
        val sv = doc.getElementsByTagName("systemVersion").item(0) as? Element
        if (sv != null) {
            // come fritzconnection: «Minor.Patch», per esempio 7.57
            val minor = text(sv, "Minor"); val patch = text(sv, "Patch")
            if (!minor.isNullOrEmpty() && !patch.isNullOrEmpty()) systemVersion = "$minor.$patch"
        }
        // Come fritzconnection: senza utente, dal FRITZ!OS 7.24 si usa l'ultimo utente che ha fatto l'accesso
        if (user.isEmpty()) {
            user = DEFAULT_USER
            val ver = systemVersion?.toDoubleOrNull()
            if (ver != null && ver >= 7.24 && password.isNotEmpty() && "LANConfigSecurity1" in services) {
                runCatching {
                    val list = call("LANConfigSecurity1", "X_AVM-DE_GetUserList")["NewX_AVM-DE_UserList"] ?: ""
                    val names = xml(list.toByteArray()).getElementsByTagName("Username")
                    for (i in 0 until names.length) {
                        val e = names.item(i) as Element
                        if (e.getAttribute("last_user") == "1") { user = e.textContent.trim(); digest = null; break }
                    }
                }
            }
        }
    }

    /** Azione SOAP: argomenti di uscita come testo (NewXxx -> valore). */
    fun call(service: String, action: String, args: Map<String, String> = emptyMap()): Map<String, String> {
        val svc = services[service] ?: throw Tr064Error("servizio $service non disponibile su questo FRITZ!Box")
        val argXml = args.entries.joinToString("") { "<${it.key}>${esc(it.value)}</${it.key}>" }
        val body = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<s:Envelope s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\" " +
            "xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body>" +
            "<u:$action xmlns:u=\"${svc.type}\">$argXml</u:$action></s:Body></s:Envelope>"
        val (status, raw) = post(svc.controlUrl, body.toByteArray(), mapOf(
            "Content-Type" to "text/xml; charset=\"utf-8\"", "SOAPAction" to "${svc.type}#$action"))
        if (status == 401) throw Tr064AuthError()
        val doc = try { xml(raw) } catch (e: Exception) {
            throw if (status == 200) Tr064Error("risposta non valida a $action") else IOException("FRITZ!Box: errore $status")
        }
        if (status != 200) {
            val desc = doc.getElementsByTagName("errorDescription").item(0)?.textContent
            val code = doc.getElementsByTagName("errorCode").item(0)?.textContent
            throw Tr064Error("$action: ${desc ?: "errore $status"}${code?.let { " ($it)" } ?: ""}")
        }
        val resp = doc.getElementsByTagNameNS("*", "${action}Response").item(0) as? Element
            ?: firstElementChild(doc.getElementsByTagNameNS("*", "Body").item(0) as? Element)
            ?: return emptyMap()
        val out = linkedMapOf<String, String>()
        var n = resp.firstChild
        while (n != null) {
            if (n is Element) out[n.localName ?: n.nodeName] = n.textContent ?: ""
            n = n.nextSibling
        }
        return out
    }

    /** Azioni Get* senza argomenti di ingresso di un servizio (dalla sua descrizione SCPD). */
    fun simpleGetActions(service: String): List<String> {
        val svc = services[service] ?: return emptyList()
        val doc = xml(get(svc.scpdUrl))
        val out = mutableListOf<String>()
        val actions = doc.getElementsByTagName("action")
        for (i in 0 until actions.length) {
            val a = actions.item(i) as Element
            val name = text(a, "name") ?: continue
            if (!name.startsWith("Get")) continue
            val dirs = a.getElementsByTagName("direction")
            if ((0 until dirs.length).any { dirs.item(it).textContent.trim() == "in" }) continue
            out += name
        }
        return out.sorted()
    }

    /** File preparato dal FRITZ!Box (il percorso contiene già la sessione): elenco dispositivi, mappa mesh. */
    fun get(path: String): ByteArray {
        val (status, raw) = request("GET", path, null, emptyMap())
        if (status != 200) throw IOException("FRITZ!Box: errore $status per $path")
        return raw
    }

    // ---- HTTP con autenticazione Digest (Android non la gestisce da sé)

    private fun post(path: String, body: ByteArray, headers: Map<String, String>) = request("POST", path, body, headers)

    private fun request(method: String, path: String, body: ByteArray?, headers: Map<String, String>): Pair<Int, ByteArray> {
        val url = if (path.startsWith("http")) path else base + path
        var tries = 0
        while (true) {
            tries++
            val conn = URL(url).openConnection() as HttpURLConnection
            try {
                conn.requestMethod = method
                conn.connectTimeout = timeoutMs
                conn.readTimeout = timeoutMs
                conn.instanceFollowRedirects = false
                headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
                if (password.isNotEmpty()) digest?.let { conn.setRequestProperty("Authorization", it.header(method, uriOf(url))) }
                if (body != null) {
                    conn.doOutput = true
                    conn.setFixedLengthStreamingMode(body.size)
                    conn.outputStream.use { it.write(body) }
                }
                val status = conn.responseCode
                if (status == 401 && password.isNotEmpty() && tries < 3) {
                    val challenge = conn.getHeaderField("WWW-Authenticate")
                    readAll(conn.errorStream)
                    val state = challenge?.let { DigestState.parse(it, user, password) }
                    if (state != null) { digest = state; continue }
                }
                val raw = readAll(if (status >= 400) conn.errorStream else conn.inputStream)
                return status to raw
            } finally {
                conn.disconnect()
            }
        }
    }

    private class DigestState(val realm: String, val nonce: String, val qop: String?, val opaque: String?,
                              val algorithm: String?, val user: String, val password: String) {
        private var nc = 0
        private val rnd = SecureRandom()

        @Synchronized
        fun header(method: String, uri: String): String {
            nc++
            val ncs = "%08x".format(nc)
            val cnonce = ByteArray(8).also { rnd.nextBytes(it) }.joinToString("") { "%02x".format(it) }
            val ha1 = md5("$user:$realm:$password")
            val ha2 = md5("$method:$uri")
            val response = if (qop != null) md5("$ha1:$nonce:$ncs:$cnonce:auth:$ha2") else md5("$ha1:$nonce:$ha2")
            val sb = StringBuilder("Digest username=\"$user\", realm=\"$realm\", nonce=\"$nonce\", uri=\"$uri\", " +
                "response=\"$response\"")
            if (algorithm != null) sb.append(", algorithm=$algorithm")
            if (opaque != null) sb.append(", opaque=\"$opaque\"")
            if (qop != null) sb.append(", qop=auth, nc=$ncs, cnonce=\"$cnonce\"")
            return sb.toString()
        }

        companion object {
            private val PARAM = Regex("(\\w+)=(\"([^\"]*)\"|([^,\\s]+))")
            fun parse(h: String, user: String, password: String): DigestState? {
                if (!h.trim().startsWith("Digest", ignoreCase = true)) return null
                val p = PARAM.findAll(h).associate { m -> m.groupValues[1].lowercase() to
                    (m.groups[3]?.value ?: m.groupValues[4]) }
                val realm = p["realm"] ?: return null
                val nonce = p["nonce"] ?: return null
                val qop = p["qop"]?.split(',')?.map { it.trim() }?.firstOrNull { it == "auth" }
                return DigestState(realm, nonce, qop, p["opaque"], p["algorithm"], user, password)
            }
            fun md5(s: String) = MessageDigest.getInstance("MD5").digest(s.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }
    }

    companion object {
        const val DEFAULT_USER = "dslf-config"          // FRITZ!OS precedenti alla 7.24
        private const val MAX_BODY = 8 * 1024 * 1024

        private fun uriOf(url: String): String {
            val u = URL(url)
            return (u.path.ifEmpty { "/" }) + (u.query?.let { "?$it" } ?: "")
        }

        private fun readAll(s: InputStream?): ByteArray {
            if (s == null) return ByteArray(0)
            s.use {
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (true) {
                    val n = it.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MAX_BODY) throw IOException("risposta del FRITZ!Box troppo grande")
                }
                return out.toByteArray()
            }
        }

        fun xml(raw: ByteArray) = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            // niente DTD: un file con entità esterne non viene letto (non tutti i parser lo supportano)
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            isExpandEntityReferences = false
        }.newDocumentBuilder().parse(raw.inputStream())

        private fun text(parent: Element, tag: String): String? {
            val l = parent.getElementsByTagName(tag)
            return if (l.length > 0) l.item(0).textContent?.trim() else null
        }

        private fun firstElementChild(e: Element?): Element? {
            var n = e?.firstChild
            while (n != null) { if (n is Element) return n; n = n.nextSibling }
            return null
        }

        private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    }
}
