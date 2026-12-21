package net.netmonhome.sonda

import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject

/** Stato mostrato nella schermata dell'app e nella notifica. */
data class ProbeStatus(
    val running: Boolean = false,
    val lastCycle: Long = 0,                 // ms (ora del telefono)
    val lastSendOk: Long = 0,
    val results: Map<String, PingResult> = emptyMap(),
    val buffered: Int = 0,
    val error: String? = null,               // ultimo errore di invio
    val refused: String? = null,             // il server rifiuta i dati (token usato da un altro dispositivo)
    val serverMs: Long? = null,
    val speedtestRunning: Boolean = false,
    val lastSpeedtest: JSONObject? = null,
)

object ProbeState {
    private val _status = MutableStateFlow(ProbeStatus())
    val status: StateFlow<ProbeStatus> = _status
    fun update(fn: (ProbeStatus) -> ProbeStatus) = _status.update(fn)

    /** Fase del ciclo in corso, per il registro quando il controllo trova il ciclo fermo. */
    @Volatile var stage: String = ""
        private set
    @Volatile var stageSince: Long = 0L
        private set
    fun stage(s: String) {
        stage = s
        stageSince = android.os.SystemClock.elapsedRealtime()
    }
}

/**
 * Il ciclo della sonda, come main() in probe.py: ping dei dispositivi, report a /api/report con lo
 * stato del telefono, configurazione e comandi nella risposta, misure nel buffer se il server non
 * risponde. Tra un ciclo e l'altro chiede al server se ha una configurazione nuova (config_poll).
 */
class ProbeEngine(private val ctx: Context) {
    private val storage = Storage(ctx)
    private val buffer = ReportBuffer(ctx.filesDir)
    private val client = ServerClient(storage.instanceId(), SystemInfo.hostName())
    private val fritzes = java.util.concurrent.ConcurrentHashMap<String, Fritz>()   // id -> connessione e cache
    private val mobiles = MobileRouters()                                             // router 4G/5G ZTE e TP-Link
    private val sampler = TrafficSampler(::fritzFor, mobiles::active)
    private val mobileJobs = HashMap<String, Deferred<JSONObject?>>()               // tipo -> riepilogo in corso
    private val fritzJobs = HashMap<String, Deferred<JSONObject>>()                 // id -> riepilogo in corso
    private var speedReq: String? = null              // speedtest chiesto dalla pagina, in attesa
    private val speedDone = LinkedHashSet<String>()   // già misurati (il server smette di chiederli dopo l'ack)
    private var scanReq: Triple<String, String, String>? = null   // controllo di sicurezza chiesto: id, host, modalità
    private val scanDone = LinkedHashSet<String>()
    private var scanJob: Deferred<JSONObject>? = null  // controllo in corso (in un filo a parte, fino a 15 minuti)
    private var scanResult: JSONObject? = null         // risultato da inviare finché il server non lo conferma
    @Volatile private var portCheck: Map<String, List<Int>> = emptyMap()   // porte da provare se il ping fallisce

    // Indirizzo del server cambiato dalla pagina: la sonda prova il nuovo indirizzo con il suo token, dice
    // l'esito al server attuale e, solo se quel server l'ha confermato, ci passa (come probe.py)
    private class ServerChange(val id: String, val url: String, val ok: Boolean, val error: String, var sent: Boolean = false)
    private var serverChange: ServerChange? = null

    private var pushConfig = true            // al primo giro la configurazione va comunque al server
    private var dupError = false
    private var serverMs: Long? = null
    private var lastContact = SystemClock.elapsedRealtime()
    private var failing = false                       // per scrivere nel registro solo i cambi di stato
    private var failingSince = 0L                     // primo invio fallito di fila (elapsedRealtime)
    private var failLogged = 0L                       // ultima riga «ancora fallito» nel registro
    private var lastResync = 0L                       // ultimo confronto con la configurazione del server

    suspend fun run() = coroutineScope {
        var cycle = 0
        ProbeState.update { it.copy(running = true, buffered = buffer.count()) }
        // traffico del FRITZ!Box: un campione ogni traffic_interval secondi, separato dai ping
        launch(Dispatchers.IO) {
            while (true) delay(runCatching { sampler.step(storage.loadConfig()) }.getOrDefault(30_000L))
        }
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val start = SystemClock.elapsedRealtime()
                var cfg = storage.loadConfig()          // l'app può averla cambiata
                if (!cfg.ready) {
                    ProbeState.update { it.copy(error = "Configurazione incompleta: indirizzo del server e token") }
                    delay(10_000)
                    continue
                }
                cycle++
                cfg = runCycle(this, cfg, cycle)
                waitNext(cfg, start)
            }
        } finally {
            ProbeState.update { it.copy(running = false) }
        }
    }

    private suspend fun runCycle(scope: CoroutineScope, start: ProbeConfig, cycle: Int): ProbeConfig {
        var cfg = start
        // riepilogo dei FRITZ!Box in parallelo ai ping, ognuno per conto suo: uno lento o spento non fa
        // aspettare gli altri. Se il riepilogo precedente di un FRITZ è ancora in corso, si aspetta quello.
        val boxes = cfg.fritzBoxes()
        val ids = boxes.map { it.id }.toSet()
        fritzes.keys.retainAll(ids)                         // FRITZ!Box tolti dalla configurazione
        fritzJobs.keys.retainAll(ids)
        val jobs = boxes.map { box ->
            val job = fritzJobs[box.id]?.takeIf { it.isActive }
                ?: scope.async(Dispatchers.IO) { fritzFor(box.id).summary(box) }
            fritzJobs[box.id] = job
            box to job
        }
        // router 4G/5G ZTE e TP-Link, ognuno per conto suo (come i FRITZ!Box)
        val mobile = MobileRouters.KINDS.keys.filter { cfg.mobile(it) != null }.map { kind ->
            val job = mobileJobs[kind]?.takeIf { it.isActive }
                ?: scope.async(Dispatchers.IO) {
                    // un errore non previsto non deve fermare la sonda (async lo passerebbe al ciclo)
                    try { mobiles.summary(cfg, kind) } catch (e: RuntimeException) {
                        JSONObject().put("ok", false).put("error", (e.message ?: e.javaClass.simpleName).take(200))
                    }
                }
            mobileJobs[kind] = job
            kind to job
        }
        mobileJobs.keys.retainAll(mobile.map { it.first }.toSet())
        ProbeState.stage("ping dei dispositivi")
        val results = Pinger.pingAll(cfg.devices, cfg.pingCount, cfg.pingTimeout, cfg.pingParallel, cycle)
        // speedtest chiesto dalla pagina: alla fine del ciclo dei ping, risultato con questo report
        val speed = speedReq?.let { id ->
            speedReq = null
            ProbeState.update { it.copy(speedtestRunning = true) }
            ProbeState.stage("speedtest")
            val r = kotlinx.coroutines.withContext(Dispatchers.IO) { Speedtest().run(id) }
            speedDone += id
            while (speedDone.size > 50) speedDone.remove(speedDone.first())
            ProbeState.update { it.copy(speedtestRunning = false, lastSpeedtest = r) }
            r
        }
        val scan = scanStep(scope)
        val measured = JSONObject()
        for ((name, r) in results) {
            measured.put(name, JSONObject().apply {
                put("ok", r.ok)
                put("host", cfg.devices[name])
                put("rtt", r.rtt ?: JSONObject.NULL)
            })
        }
        // niente ping, ma una porta già vista aperta risponde: il dispositivo è acceso
        val down = results.filterValues { !it.ok }.keys.toList()
        if (down.isNotEmpty() && portCheck.isNotEmpty()) {
            ProbeState.stage("controllo delle porte")
            val pc = kotlinx.coroutines.withContext(Dispatchers.IO) {
                runCatching { Scanner.portCheck(cfg.devices, down, portCheck) }.getOrDefault(emptyMap())
            }
            for ((n, port) in pc) measured.getJSONObject(n).put("port", port)
        }
        val record = JSONObject().put("ts", System.currentTimeMillis() / 1000.0).put("devices", measured)
        val payload = JSONObject()
            .put("probe", cfg.probeName)
            .put("interval", cfg.interval)
            .put("thresholds", cfg.thresholdsJson())
            .put("config_rev", cfg.configRev)
            .put("devices", measured)
        // Senza dispositivi (app appena installata) non si manda la configurazione: il server la
        // rifiuterebbe, e se ne ha una la rimanda lui con la risposta
        if (pushConfig && cfg.devices.isNotEmpty()) payload.put("config", cfg.sharedJson())
        val others = org.json.JSONArray()
        ProbeState.stage("FRITZ!Box e router")
        val deadline = SystemClock.elapsedRealtime() + 50_000
        for ((box, job) in jobs) {
            val s = withTimeoutOrNull(maxOf(100L, deadline - SystemClock.elapsedRealtime())) { job.await() }
                ?: JSONObject().put("ok", false).put("error", "il FRITZ!Box non ha risposto in tempo")
            if (box.id == "main") payload.put("fritz", s)
            else others.put(JSONObject(s.toString()).put("id", box.id).put("name", box.name).put("role", box.role))
        }
        if (others.length() > 0) payload.put("fritz_boxes", others)    // gli altri FRITZ!Box
        for ((kind, job) in mobile) {
            val wait = minOf(20_000L, maxOf(100L, deadline - SystemClock.elapsedRealtime()))
            val done = withTimeoutOrNull(wait) { job.await() ?: JSONObject.NULL }
            val s = done ?: JSONObject().put("ok", false).put("error", "il ${MobileRouters.KINDS[kind]} non ha risposto in tempo")
            if (s != JSONObject.NULL) payload.put(kind, s)   // router 4G/5G (un server vecchio lo ignora)
        }
        if (speed != null) payload.put("speedtest", speed)
        if (scan != null) payload.put("scan", scan)
        val traffic = sampler.take()
        traffic["main"]?.let {
            payload.put("traffic", it)
            record.put("traffic", it)                 // se l'invio fallisce finisce nel buffer su disco
        }
        val more = traffic.filterKeys { it != "main" }
        if (more.isNotEmpty()) {                       // traffico degli altri FRITZ principali, per id
            val m = JSONObject(more as Map<*, *>)
            payload.put("traffic_more", m)
            record.put("traffic_more", m)
        }
        ProbeState.stage("stato del telefono")
        runCatching { payload.put("system", SystemInfo.collect(ctx, buffer.count(), serverMs)) }
        serverChange?.takeIf { !it.sent }?.let {
            payload.put("server_change", JSONObject().put("id", it.id).put("ok", it.ok).put("error", it.error))
        }

        var error: String? = null
        try {
            ProbeState.stage("invio al server")
            if (!dupError) buffer.flush { batch ->
                client.request("POST", ProbeConfig.baseUrl(cfg.serverUrl) + "/api/backfill", cfg.token,
                    JSONObject().put("probe", cfg.probeName).put("reports", batch), timeoutSec = 30)
            }
            val t0 = SystemClock.elapsedRealtime()
            val reply = client.request("POST", cfg.serverUrl, cfg.token, payload)
            serverMs = SystemClock.elapsedRealtime() - t0
            lastContact = SystemClock.elapsedRealtime()
            if (dupError) Log.i(TAG, "Il server accetta di nuovo i dati di questa sonda")
            if (failing) EventLog.add(ctx, "Invio al server ripreso dopo ${(SystemClock.elapsedRealtime() - failingSince) / 60_000} min")
            failing = false
            dupError = false
            speedtestRequested(reply.opt("speedtest"))
            reply.optString("scan_ack").takeIf { it.isNotEmpty() && it == scanResult?.optString("id") }?.let { scanResult = null }
            scanRequested(reply.opt("scan"))
            reply.optJSONObject("port_check")?.let { portCheck = Scanner.portCheckFrom(it) }
                ?: run { if (reply.has("port_check")) portCheck = emptyMap() }
            if (speed != null && reply.optString("speedtest_ack") != speed.optString("id")) {
                Log.w(TAG, "Risultato dello speedtest non confermato dal server")
            }
            serverChangeRequested(reply.opt("server_change"), cfg)
            cfg = applyReply(cfg, reply)
            ProbeState.stage("confronto della configurazione")
            cfg = resync(cfg, reply)
            if (serverChangeAcked(reply.opt("server_change_ack"))) cfg = storage.loadConfig()   // da qui il nuovo
            val serverRev = reply.optInt("config_rev", 0)
            pushConfig = serverRev < cfg.configRev || !reply.optBoolean("has_config", false)
        } catch (e: HttpError) {
            when {
                e is ProbeMoved -> followMove(cfg, e.url)
                e.status == 409 -> {
                    if (!dupError) Log.e(TAG, "Il server rifiuta i dati: ${e.detail.ifEmpty { e.message }}")
                    dupError = true
                }
                else -> Log.e(TAG, "Invio al server fallito: ${e.message}")
            }
            error = e.message
            val now = SystemClock.elapsedRealtime()
            if (!failing) {
                EventLog.add(ctx, "Invio al server fallito: ${e.message}")
                failingSince = now
                failLogged = now
            } else if (now - failLogged >= FAIL_LOG_MS) {   // ogni 15 minuti, finché non riprende
                EventLog.add(ctx, "Invio al server ancora fallito da ${(now - failingSince) / 60_000} min: ${e.message}" +
                    " (${buffer.count() + 1} misure in attesa)")
                failLogged = now
            }
            failing = true
            runCatching { buffer.append(record) }
        }
        val refused = if (dupError) error else null
        ProbeState.update {
            it.copy(lastCycle = System.currentTimeMillis(), results = results, buffered = buffer.count(),
                error = error, refused = refused, serverMs = serverMs,
                lastSendOk = if (error == null) System.currentTimeMillis() else it.lastSendOk)
        }
        return cfg
    }

    /** Configurazione nuova dal server (vince la revisione più alta). I comandi non si eseguono:
     *  riavvio, aggiornamenti e reti Wi-Fi li gestisce Android (managed_by). */
    private fun applyReply(cfg: ProbeConfig, reply: JSONObject): ProbeConfig {
        val serverRev = reply.optInt("config_rev", 0)
        val remote = reply.optJSONObject("config")
        if (remote == null || serverRev <= cfg.configRev) return cfg
        return try {
            // rileggo: l'utente può aver salvato qualcosa dall'app nel frattempo
            val current = storage.loadConfig()
            if (current.configRev > cfg.configRev) return current
            val merged = current.withRemote(remote, serverRev)
            storage.saveConfig(merged)
            EventLog.add(ctx, "Configurazione dal server (rev $serverRev): " + changes(current, merged))
            merged
        } catch (e: Exception) {
            EventLog.add(ctx, "Configurazione dal server rifiutata (rev $serverRev): ${e.message ?: e.javaClass.simpleName}")
            cfg
        }
    }

    /**
     * Ogni 10 minuti confronta i dispositivi con quelli del server alla stessa revisione. Il server
     * manda la configurazione solo se ha una revisione più alta: se le due copie hanno lo stesso numero
     * ma dispositivi diversi (salvate insieme dall'app e dalla pagina) nessuno la rimanderebbe più, e la
     * sonda resterebbe con i nomi vecchi. In quel caso vince il server, come per una revisione nuova.
     */
    private fun resync(cfg: ProbeConfig, lastReply: JSONObject): ProbeConfig {
        val now = SystemClock.elapsedRealtime()
        if (lastResync != 0L && now - lastResync < RESYNC_MS) return cfg
        if (cfg.configRev < 1 || lastReply.optInt("config_rev", 0) != cfg.configRev) return cfg
        lastResync = now
        return try {
            val reply = client.request("GET", ProbeConfig.baseUrl(cfg.serverUrl) + "/api/probe-config", cfg.token,
                params = mapOf("probe" to cfg.probeName, "rev" to (cfg.configRev - 1).toString()), timeoutSec = 10)
            val remote = reply.optJSONObject("config") ?: return cfg
            if (reply.optInt("config_rev", 0) != cfg.configRev) return cfg      // cambiata nel frattempo: ci pensa il report
            val current = storage.loadConfig()
            if (current.configRev != cfg.configRev) return current
            val merged = current.withRemote(remote, cfg.configRev)
            if (merged.devices == current.devices) return current
            storage.saveConfig(merged)
            EventLog.add(ctx, "Dispositivi riallineati con il server (rev ${cfg.configRev}): " + changes(current, merged))
            merged
        } catch (e: Exception) {
            Log.w(TAG, "Confronto della configurazione non riuscito: ${e.message}")
            cfg
        }
    }

    /** Riassunto per il registro: dispositivi aggiunti, tolti e cambiati. */
    private fun changes(a: ProbeConfig, b: ProbeConfig): String {
        val added = b.devices.keys - a.devices.keys
        val removed = a.devices.keys - b.devices.keys
        val moved = b.devices.keys.filter { it in a.devices && a.devices[it] != b.devices[it] }
        val parts = buildList {
            if (added.isNotEmpty()) add("aggiunti " + added.joinToString(", "))
            if (removed.isNotEmpty()) add("tolti " + removed.joinToString(", "))
            if (moved.isNotEmpty()) add("indirizzo cambiato " + moved.joinToString(", "))
        }
        return (if (parts.isEmpty()) "dispositivi uguali" else parts.joinToString("; ")) +
            " (${b.devices.size} in tutto, ogni ${b.interval} s)"
    }

    private fun scanRequested(req: Any?) {
        val r = req as? JSONObject ?: return
        val id = r.optString("id").take(40).takeIf { it.isNotEmpty() } ?: return
        if (id in scanDone || scanJob != null || scanResult != null) return
        val mode = r.optString("mode").takeIf { it in Scanner.BUDGET } ?: "standard"
        scanReq = Triple(id, r.optString("host").take(253), mode)
    }

    /** Nel ciclo: avvia il controllo chiesto, raccoglie il risultato quando è pronto. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun scanStep(scope: CoroutineScope): JSONObject? {
        val job = scanJob
        val req = scanReq
        if (job == null && req != null && scanResult == null) {
            scanReq = null
            scanDone += req.first
            while (scanDone.size > 50) scanDone.remove(scanDone.first())
            scanJob = scope.async(Dispatchers.IO) { Scanner.run(req.first, req.second, req.third) }
        } else if (job != null && job.isCompleted) {
            scanJob = null
            scanResult = runCatching { job.getCompleted() }.getOrElse { e ->
                JSONObject().put("id", scanDone.lastOrNull()).put("ok", false).put("error", (e.message ?: "non riuscito").take(200))
            }
        }
        return scanResult
    }

    private fun fritzFor(id: String): Fritz = fritzes.getOrPut(id) { Fritz() }

    /** Richiesta di speedtest dal server (risposta al report o al controllo della configurazione). */
    private fun speedtestRequested(req: Any?) {
        val id = (req as? JSONObject)?.optString("id")?.take(40)?.takeIf { it.isNotEmpty() } ?: return
        if (id !in speedDone) speedReq = id
    }

    /** (true, "") se il server a quell'indirizzo riconosce il token di questa sonda, altrimenti (false, motivo). */
    private fun serverCheck(url: String, cfg: ProbeConfig): Pair<Boolean, String> {
        if (!ProbeConfig.validServerUrl(url)) return false to "indirizzo non valido (serve https://; http:// solo nella rete di casa)"
        return try {
            client.request("GET", ProbeConfig.baseUrl(url) + "/api/probe-config", cfg.token,
                params = mapOf("probe" to cfg.probeName, "rev" to cfg.configRev.toString()), timeoutSec = 10)
            true to ""
        } catch (e: ProbeMoved) {
            false to "quel server dice che la sonda appartiene a ${runCatching { java.net.URI(e.url).authority }.getOrNull() ?: e.url.take(100)}"
        } catch (e: HttpError) {
            when (e.status) {
                401, 403 -> false to "quel server non riconosce il token di questa sonda: crea lì una sonda nuova e usa il suo " +
                    "token, oppure sposta tutto il server con il backup completo"
                404 -> false to "a quell'indirizzo non risponde un server netmon"
                else -> false to "server non raggiungibile (${(e.message ?: "").take(120)})"
            }
        }
    }

    private fun serverChangeRequested(req: Any?, cfg: ProbeConfig) {
        val r = req as? JSONObject ?: return
        val id = r.optString("id").take(40)
        if (id.isEmpty() || id == serverChange?.id) return
        val url = r.optString("url").take(300)
        val (ok, error) = serverCheck(url, cfg)
        serverChange = ServerChange(id, url, ok, error)
        if (ok) Log.w(TAG, "Nuovo indirizzo del server accettato da $url: ci passo dopo averlo detto al server attuale")
        else Log.e(TAG, "Nuovo indirizzo del server $url non usato: $error")
    }

    /** Il server attuale ha ricevuto l'esito: se era positivo, da qui in poi si scrive al nuovo indirizzo. */
    private fun serverChangeAcked(ack: Any?): Boolean {
        val sc = serverChange ?: return false
        if (ack !is String || ack != sc.id || sc.sent) return false
        sc.sent = true
        if (!sc.ok) return false
        storage.saveConfig(storage.loadConfig().copy(serverUrl = sc.url))
        Log.w(TAG, "Indirizzo del server cambiato dalla pagina: ora scrive a ${sc.url}")
        return true
    }

    private fun followMove(cfg: ProbeConfig, url: String) {
        if (!ProbeConfig.validServerUrl(url)) {
            Log.e(TAG, "Indirizzo di spostamento non valido ricevuto dal server: ${url.take(200)}")
            return
        }
        if (url == cfg.serverUrl) return
        storage.saveConfig(storage.loadConfig().copy(serverUrl = url))
        Log.w(TAG, "Il server ha spostato questa sonda: ora scrive a $url")
    }

    /** Attesa fino al prossimo ciclo; il server si interroga a parte solo dopo config_poll secondi
     *  senza scambi riusciti (con ciclo di 60 s e config_poll 60, mai). */
    private suspend fun waitNext(start0: ProbeConfig, startedAt: Long) {
        var cfg = start0
        ProbeState.stage("attesa del prossimo ciclo")
        val deadline = startedAt + cfg.interval * 1000L
        while (true) {
            val now = SystemClock.elapsedRealtime()
            val left = deadline - now
            if (left <= 0) return
            val poll = cfg.configPoll * 1000L
            val due = if (poll > 0) lastContact + poll - now else left
            delay(maxOf(500L, minOf(left, due)))
            val after = SystemClock.elapsedRealtime()
            if (poll > 0 && after - lastContact >= poll && deadline - after > 2000) {
                try {
                    val reply = client.request("GET", ProbeConfig.baseUrl(cfg.serverUrl) + "/api/probe-config",
                        cfg.token, params = mapOf("probe" to cfg.probeName, "rev" to cfg.configRev.toString()),
                        timeoutSec = 10)
                    lastContact = SystemClock.elapsedRealtime()
                    speedtestRequested(reply.opt("speedtest"))
                    scanRequested(reply.opt("scan"))
                    val updated = applyReply(cfg, reply)
                    if (updated !== cfg) return            // riparte subito con la nuova configurazione
                    cfg = updated
                } catch (e: HttpError) {
                    lastContact = SystemClock.elapsedRealtime()   // riprova al giro successivo
                    if (e is ProbeMoved) { followMove(cfg, e.url); return }
                    if (e.status != 409) Log.e(TAG, "Controllo configurazione fallito: ${e.message}")
                }
            }
        }
    }

    companion object {
        const val TAG = "NetMonSonda"
        private const val RESYNC_MS = 10 * 60_000L
        private const val FAIL_LOG_MS = 15 * 60_000L
    }
}

