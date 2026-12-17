package net.netmonhome.sonda

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

class MainActivity : ComponentActivity() {
    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) { Screen() }
            }
        }
    }
}

private val GREEN = Color(0xFF2DA44E)
private val RED = Color(0xFFCF222E)

@Composable
private fun Screen() {
    val ctx = LocalContext.current
    val storage = remember { Storage(ctx) }
    val status by ProbeState.status.collectAsStateWithLifecycle()
    var cfg by remember { mutableStateOf(storage.loadConfig()) }
    var enabled by remember { mutableStateOf(ProbeService.isEnabled(ctx)) }
    // la configurazione può cambiare dal server: riletta a ogni ciclo
    LaunchedEffect(status.lastCycle) { cfg = storage.loadConfig() }
    val server = @Composable {
        ServerCard(cfg) { url, token, name, interval ->
            val cur = storage.loadConfig()
            val sharedChanged = name != cur.probeName || interval != cur.interval
            val updated = cur.copy(serverUrl = url, token = token, probeName = name, interval = interval,
                configRev = if (sharedChanged) cur.configRev + 1 else cur.configRev)
            storage.saveConfig(updated)
            cfg = updated
        }
    }

    Column(
        Modifier.fillMaxSize().safeDrawingPadding().imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text("NetMon Sonda", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)

        StatusCard(status, enabled, cfg.ready) { on ->
            if (on) ProbeService.start(ctx) else ProbeService.stop(ctx)
            enabled = on
        }
        // finché mancano indirizzo e token il riquadro del server sta in cima: senza quello la sonda non parte
        if (!cfg.ready) server()
        BatteryHint()
        DevicesCard(cfg, status) { devices ->
            val updated = storage.loadConfig().let { it.copy(devices = devices, configRev = it.configRev + 1) }
            storage.saveConfig(updated)
            cfg = updated
        }
        FritzCard(cfg) { on, host, user, password ->
            val updated = storage.loadConfig().copy(fritzEnabled = on, fritzHost = host, fritzUser = user,
                fritzPassword = password)
            storage.saveConfig(updated)
            cfg = updated
        }
        MoreFritzCard(cfg) { list ->
            val updated = storage.loadConfig().copy(fritzMore = list)
            storage.saveConfig(updated)
            cfg = updated
        }
        for (kind in MobileRouters.KINDS.keys) {
            MobileCard(kind, cfg) { on, host, user, password ->
                val cur = storage.loadConfig()
                val updated = if (kind == "zte") cur.copy(zteEnabled = on, zteHost = host, zteUser = user, ztePassword = password)
                else cur.copy(tplinkEnabled = on, tplinkHost = host, tplinkUser = user, tplinkPassword = password)
                storage.saveConfig(updated)
                cfg = updated
            }
        }
        if (cfg.ready) server()
        Text("Versione ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.outline)
    }
}

@Composable
private fun StatusCard(s: ProbeStatus, enabled: Boolean, ready: Boolean, onToggle: (Boolean) -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Sonda", style = MaterialTheme.typography.titleMedium)
                    Text(if (enabled) "Accesa" else "Spenta", style = MaterialTheme.typography.bodyMedium)
                }
                Switch(checked = enabled, enabled = ready || enabled, onCheckedChange = onToggle)
            }
            if (!ready) Text("Per accenderla scrivi il token della sonda (Dashboard → Impostazioni → Sonde) nel riquadro Server qui sotto e premi Salva.",
                style = MaterialTheme.typography.bodySmall)
            if (s.lastCycle > 0) {
                val t = DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(s.lastCycle))
                Text("Ultimo controllo: $t", style = MaterialTheme.typography.bodySmall)
                val server = when {
                    s.refused != null -> null
                    s.error != null -> "Server non raggiungibile: ${s.error}"
                    else -> "Server: dati inviati" + (s.serverMs?.let { " ($it ms)" } ?: "")
                }
                if (server != null) Text(server, style = MaterialTheme.typography.bodySmall,
                    color = if (s.error != null) RED else MaterialTheme.colorScheme.onSurface)
                if (s.buffered > 0) Text("${s.buffered} misure in attesa di invio",
                    style = MaterialTheme.typography.bodySmall)
            }
            if (s.speedtestRunning) Text("Speedtest in corso…", style = MaterialTheme.typography.bodySmall)
            s.lastSpeedtest?.let { st ->
                Text(if (st.optBoolean("ok")) "Ultimo speedtest: ↓ ${st.opt("down_mbps")} ↑ ${st.opt("up_mbps")} Mbit/s, " +
                    "ping ${st.opt("ping_ms")} ms" else "Ultimo speedtest non riuscito: ${st.optString("error")}",
                    style = MaterialTheme.typography.bodySmall)
            }
            s.refused?.let {
                Card(colors = CardDefaults.cardColors(containerColor = RED.copy(alpha = 0.12f))) {
                    Text("Il server rifiuta i dati: $it", Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@SuppressLint("BatteryLife")
@Composable
private fun BatteryHint() {
    val ctx = LocalContext.current
    val pm = ctx.getSystemService(PowerManager::class.java)
    var ignoring by remember { mutableStateOf(pm.isIgnoringBatteryOptimizations(ctx.packageName)) }
    if (ignoring) return
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Risparmio energetico", style = MaterialTheme.typography.titleMedium)
            Text("Android può sospendere la sonda quando lo schermo è spento. Escludi l'app dall'ottimizzazione " +
                "della batteria e lascia il telefono in carica.", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = {
                ctx.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:${ctx.packageName}")))
                ignoring = true
            }) { Text("Escludi dall'ottimizzazione") }
        }
    }
}

@Composable
private fun DevicesCard(cfg: ProbeConfig, s: ProbeStatus, onChange: (LinkedHashMap<String, String>) -> Unit) {
    var name by remember { mutableStateOf("") }
    var host by remember { mutableStateOf("") }
    var err by remember { mutableStateOf<String?>(null) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Dispositivi (${cfg.devices.size}/${cfg.devicesMax})", style = MaterialTheme.typography.titleMedium)
            if (cfg.devices.isEmpty()) Text("Nessun dispositivo. Aggiungili qui oppure dalla dashboard: " +
                "la sonda li riceve dal server.", style = MaterialTheme.typography.bodySmall)
            for ((n, h) in cfg.devices) {
                val r = s.results[n]
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(10.dp).background(
                        when (r?.ok) { true -> GREEN; false -> RED; null -> Color.Gray }, CircleShape))
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(n, style = MaterialTheme.typography.bodyLarge)
                        Text(h + (r?.rtt?.let { " · $it ms" } ?: "") + (if (r?.via == "tcp") " (TCP)" else ""),
                            style = MaterialTheme.typography.bodySmall)
                        r?.note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = if (r.ok) Color.Gray else RED) }
                    }
                    IconButton(onClick = { onChange(LinkedHashMap(cfg.devices).apply { remove(n) }) }) {
                        Icon(Icons.Filled.Delete, contentDescription = "Togli $n")
                    }
                }
            }
            HorizontalDivider()
            OutlinedTextField(name, { name = it }, label = { Text("Nome (es. router)") }, singleLine = true,
                modifier = Modifier.fillMaxWidth())
            OutlinedTextField(host, { host = it.trim() }, label = { Text("Indirizzo IP o nome") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth())
            err?.let { Text(it, color = RED, style = MaterialTheme.typography.bodySmall) }
            Button(onClick = {
                err = when {
                    !ProbeConfig.NAME_RE.matches(name) -> "Nome: lettere, numeri, spazi, . _ - (max 40)"
                    !ProbeConfig.validHost(host) -> "Indirizzo non valido"
                    cfg.devices.containsKey(name) -> "Esiste già un dispositivo con questo nome"
                    cfg.devices.size >= cfg.devicesMax -> "Limite di ${cfg.devicesMax} dispositivi raggiunto"
                    else -> null
                }
                if (err == null) {
                    onChange(LinkedHashMap(cfg.devices).apply { put(name, host) })
                    name = ""; host = ""
                }
            }) { Text("Aggiungi") }
        }
    }
}

@Composable
private fun ServerCard(cfg: ProbeConfig, onSave: (String, String, String, Int) -> Unit) {
    var url by remember(cfg.serverUrl) { mutableStateOf(cfg.serverUrl) }
    var token by remember(cfg.token) { mutableStateOf(cfg.token) }
    var name by remember(cfg.probeName) { mutableStateOf(cfg.probeName) }
    var interval by remember(cfg.interval) { mutableStateOf(cfg.interval.toString()) }
    var msg by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Server", style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(url, { url = it.trim() }, label = { Text("Indirizzo dei report") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth())
            OutlinedTextField(token, { token = it.trim() }, label = { Text("Token della sonda") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
            Text("Dashboard → Impostazioni → Sonde → «Aggiungi una sonda»: copia il token.",
                style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(name, { name = it }, label = { Text("Nome della sonda") }, singleLine = true,
                modifier = Modifier.fillMaxWidth())
            OutlinedTextField(interval, { interval = it.filter(Char::isDigit) }, label = { Text("Secondi tra due controlli") },
                singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth())
            msg?.let { (t, ok) -> Text(t, color = if (ok) GREEN else RED, style = MaterialTheme.typography.bodySmall) }
            Button(onClick = {
                val sec = interval.toIntOrNull()
                msg = when {
                    !ProbeConfig.validServerUrl(url) ->
                        "Indirizzo non valido: deve finire con /api/report; https:// (http:// solo nella rete di casa)" to false
                    token.isEmpty() -> "Manca il token" to false
                    !ProbeConfig.NAME_RE.matches(name) -> "Nome: lettere, numeri, spazi, . _ - (max 40)" to false
                    sec == null || sec !in 10..3600 -> "Secondi: da 10 a 3600" to false
                    else -> null
                }
                if (msg == null) {
                    onSave(url, token, name, sec!!)
                    msg = "Salvato" to true
                }
            }) { Text("Salva") }
        }
    }
}

@Composable
private fun FritzCard(cfg: ProbeConfig, onSave: (Boolean, String, String, String) -> Unit) {
    var on by remember(cfg.fritzEnabled) { mutableStateOf(cfg.fritzEnabled) }
    var host by remember(cfg.fritzHost) { mutableStateOf(cfg.fritzHost) }
    var user by remember(cfg.fritzUser) { mutableStateOf(cfg.fritzUser) }
    var password by remember(cfg.fritzPassword) { mutableStateOf(cfg.fritzPassword) }
    var msg by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var testing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("FRITZ!Box", style = MaterialTheme.typography.titleMedium)
                    Text("Internet, traffico, Wi-Fi, ospiti e rete mesh", style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = on, onCheckedChange = { on = it })
            }
            if (on) {
                OutlinedTextField(host, { host = it.trim() }, label = { Text("Indirizzo (es. 192.168.178.1)") },
                    singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth())
                OutlinedTextField(user, { user = it.trim() }, label = { Text("Utente (vuoto = ultimo che ha fatto l'accesso)") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(password, { password = it }, label = { Text("Password") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                Text("Nel FRITZ!Box: Sistema → Utenti FRITZ!Box, un utente con «Impostazioni FRITZ!Box»; " +
                    "Rete domestica → Rete → Impostazioni di rete: «Consenti accesso per applicazioni» acceso. " +
                    "Utente e password restano sul telefono.", style = MaterialTheme.typography.bodySmall)
            }
            msg?.let { (t, ok) -> Text(t, color = if (ok) GREEN else RED, style = MaterialTheme.typography.bodySmall) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    msg = if (on && !ProbeConfig.validHost(host)) "Indirizzo del FRITZ!Box non valido" to false
                    else { onSave(on, host, user, password); "Salvato" to true }
                }) { Text("Salva") }
                if (on) OutlinedButton(enabled = !testing && ProbeConfig.validHost(host), onClick = {
                    testing = true
                    msg = "Collegamento al FRITZ!Box…" to true
                    val test = cfg.copy(fritzEnabled = true, fritzHost = host, fritzUser = user, fritzPassword = password)
                    scope.launch {
                        val s = withContext(Dispatchers.IO) { Fritz().summary(test) }
                        msg = if (s?.optBoolean("ok") == true) {
                            val model = s.optString("model").ifEmpty { "FRITZ!Box" }
                            val net = when (s.opt("connected")) { true -> "Internet collegato"; false -> "Internet scollegato"; else -> "" }
                            listOf(model, s.optString("firmware").takeIf { it.isNotEmpty() }?.let { "FRITZ!OS $it" }, net)
                                .filter { !it.isNullOrEmpty() }.joinToString(" · ") to true
                        } else "Errore: ${s?.optString("error") ?: "nessuna risposta"}" to false
                        testing = false
                    }
                }) { Text("Prova") }
            }
        }
    }
}

/** Router 4G/5G ZTE o TP-Link: accesso locale e prova del collegamento (come la pagina della sonda Python). */
@Composable
private fun MobileCard(kind: String, cfg: ProbeConfig, onSave: (Boolean, String, String, String) -> Unit) {
    val zte = kind == "zte"
    val cOn = if (zte) cfg.zteEnabled else cfg.tplinkEnabled
    val cHost = if (zte) cfg.zteHost else cfg.tplinkHost
    val cUser = if (zte) cfg.zteUser else cfg.tplinkUser
    val cPassword = if (zte) cfg.ztePassword else cfg.tplinkPassword
    var on by remember(cOn) { mutableStateOf(cOn) }
    var host by remember(cHost) { mutableStateOf(cHost) }
    var user by remember(cUser) { mutableStateOf(cUser) }
    var password by remember(cPassword) { mutableStateOf(cPassword) }
    var msg by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var testing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val name = MobileRouters.KINDS.getValue(kind)
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(if (zte) "Router 4G/5G ZTE" else "Router 4G/5G TP-Link", style = MaterialTheme.typography.titleMedium)
                    Text(if (zte) "MC7010, MC801A, MF289 e simili: segnale, traffico e consumo del mese"
                        else "Archer NX200-Outdoor e simili: segnale, traffico e consumo del mese",
                        style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = on, onCheckedChange = { on = it })
            }
            if (on) {
                OutlinedTextField(host, { host = it.trim() }, label = { Text("Indirizzo (es. ${if (zte) "192.168.0.1" else "192.168.254.1"})") },
                    singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth())
                OutlinedTextField(user, { user = it.trim().take(64) },
                    label = { Text(if (zte) "Utente (facoltativo, es. admin)" else "Utente (facoltativo, di solito «user»)") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(password, { password = it }, label = { Text("Password della pagina del router") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                Text(if (zte) "Si legge soltanto: nessuna impostazione del router viene cambiata. Se qualcuno è nella " +
                    "pagina web del router la sonda non rientra per 5 minuti. Utente e password restano sul telefono."
                    else "Il router accetta un accesso alla volta: la sonda entra, legge ed esce subito. Se qualcuno è " +
                    "nella pagina web del router aspetta 5 minuti. Utente e password restano sul telefono.",
                    style = MaterialTheme.typography.bodySmall)
            }
            msg?.let { (t, ok) -> Text(t, color = if (ok) GREEN else RED, style = MaterialTheme.typography.bodySmall) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    msg = if (on && !ProbeConfig.validHost(host)) "Indirizzo del $name non valido" to false
                    else { onSave(on, host, user, password); "Salvato" to true }
                }) { Text("Salva") }
                if (on) OutlinedButton(enabled = !testing && ProbeConfig.validHost(host), onClick = {
                    testing = true
                    msg = "Collegamento al $name…" to true
                    scope.launch {
                        val r = withContext(Dispatchers.IO) {
                            runCatching { MobileRouters.test(kind, host, password, user) }
                                .getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "errore") }
                        }
                        msg = if (r.optBoolean("ok")) {
                            val sig = listOfNotNull(r.opt("rsrp").takeIf { it is Number }?.let { "RSRP $it dBm" },
                                r.opt("sinr").takeIf { it is Number }?.let { "SINR $it dB" }).joinToString(", ")
                            listOf(r.optString("network"), r.optString("operator"), sig,
                                r.optString("firmware").takeIf { it.isNotEmpty() }?.let { "firmware $it" })
                                .filter { !it.isNullOrEmpty() }.joinToString(" · ").ifEmpty { "Collegato" } to true
                        } else "Errore: ${r.optString("error")}" to false
                        testing = false
                    }
                }) { Text("Prova") }
            }
        }
    }
}

@Composable
private fun MoreFritzCard(cfg: ProbeConfig, onChange: (List<FritzBox>) -> Unit) {
    var name by remember { mutableStateOf("") }
    var host by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var wifiOnly by remember { mutableStateOf(true) }
    var msg by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var testing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val limit = cfg.fritzMax.coerceIn(0, 8)
    if (limit == 0 && cfg.fritzMore.isEmpty()) return
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Altri FRITZ!Box (${cfg.fritzMore.size}/$limit)", style = MaterialTheme.typography.titleMedium)
            Text("Ripetitori o un secondo FRITZ!Box nella stessa casa («solo Wi-Fi»: i client delle sue reti), " +
                "oppure un FRITZ!Box di un altro posto raggiungibile dal telefono (Internet, traffico, dispositivi).",
                style = MaterialTheme.typography.bodySmall)
            for (b in cfg.fritzMore) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(b.name.ifEmpty { b.host }, style = MaterialTheme.typography.bodyLarge)
                        Text(b.host + " · " + if (b.role == "wifi") "solo Wi-Fi" else "principale",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    IconButton(onClick = { onChange(cfg.fritzMore.filter { it.id != b.id }) }) {
                        Icon(Icons.Filled.Delete, contentDescription = "Togli ${b.name.ifEmpty { b.host }}")
                    }
                }
            }
            if (cfg.fritzMore.size < limit) {
                HorizontalDivider()
                OutlinedTextField(name, { name = it }, label = { Text("Nome (es. Repeater soggiorno)") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth())
                OutlinedTextField(host, { host = it.trim() }, label = { Text("Indirizzo") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth())
                OutlinedTextField(user, { user = it.trim() }, label = { Text("Utente (vuoto = ultimo che ha fatto l'accesso)") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(password, { password = it }, label = { Text("Password") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Solo Wi-Fi (ripetitore)", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = wifiOnly, onCheckedChange = { wifiOnly = it })
                }
                msg?.let { (t, ok) -> Text(t, color = if (ok) GREEN else RED, style = MaterialTheme.typography.bodySmall) }
                fun check(): String? = when {
                    !ProbeConfig.validHost(host) -> "Indirizzo non valido"
                    name.isNotEmpty() && !ProbeConfig.NAME_RE.matches(name) -> "Nome: lettere, numeri, spazi, . _ - (max 40)"
                    else -> null
                }
                fun box(id: String) = FritzBox(id, name.trim(), host, user, password, if (wifiOnly) "wifi" else "main")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        val err = check()
                        if (err != null) { msg = err to false; return@Button }
                        onChange(cfg.fritzMore + box(FritzBox.newId(cfg.fritzMore.map { it.id }.toSet())))
                        name = ""; host = ""; user = ""; password = ""; msg = null
                    }) { Text("Aggiungi") }
                    OutlinedButton(enabled = !testing, onClick = {
                        val err = check()
                        if (err != null) { msg = err to false; return@OutlinedButton }
                        testing = true
                        msg = "Collegamento al FRITZ!Box…" to true
                        val b = box("test")
                        scope.launch {
                            val r = withContext(Dispatchers.IO) { Fritz().summary(b) }
                            msg = if (r.optBoolean("ok")) listOf(r.optString("model").ifEmpty { "FRITZ!Box" },
                                r.optString("firmware").takeIf { it.isNotEmpty() }?.let { "FRITZ!OS $it" })
                                .filterNotNull().joinToString(" · ") to true
                            else "Errore: ${r.optString("error")}" to false
                            testing = false
                        }
                    }) { Text("Prova") }
                }
            }
        }
    }
}
