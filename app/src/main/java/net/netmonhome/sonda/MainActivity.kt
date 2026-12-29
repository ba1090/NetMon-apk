package net.netmonhome.sonda

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.lifecycle.compose.LifecycleResumeEffect
import android.location.LocationManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.sp
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.text.input.VisualTransformation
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
        // barra in alto blu scuro come la pagina della sonda: icone di stato chiare
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        setContent { SondaTheme { Screen() } }
    }

    override fun onResume() { super.onResume(); Updater.visible = true }
    override fun onPause() { Updater.visible = false; super.onPause() }
}

/** Sezioni del menu laterale, una alla volta come nella pagina della sonda. */
private enum class Page(val title: String, val icon: ImageVector) {
    STATO("Stato", SIcons.status), SERVER("Server", SIcons.server), ROUTER("Router", SIcons.router),
    DISPOSITIVI("Dispositivi", SIcons.devices),
}

@Composable
private fun Screen() {
    val ctx = LocalContext.current
    val storage = remember { Storage(ctx) }
    val status by ProbeState.status.collectAsStateWithLifecycle()
    var cfg by remember { mutableStateOf(storage.loadConfig()) }
    var enabled by remember { mutableStateOf(ProbeService.isEnabled(ctx)) }
    // finché mancano indirizzo e token si parte dal Server: senza quello la sonda non parte
    var page by rememberSaveable { mutableStateOf(if (cfg.ready) Page.STATO else Page.SERVER) }
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val p = pal
    // la configurazione può cambiare dal server: riletta a ogni ciclo
    LaunchedEffect(status.lastCycle) { cfg = storage.loadConfig() }
    BackHandler(drawer.isOpen) { scope.launch { drawer.close() } }

    ModalNavigationDrawer(drawerState = drawer, drawerContent = {
        ModalDrawerSheet(Modifier.width(264.dp), drawerContainerColor = p.bar, drawerContentColor = p.barInk,
            drawerShape = RoundedCornerShape(topEnd = 16.dp, bottomEnd = 16.dp)) {
            Column(Modifier.fillMaxHeight().statusBarsPadding().navigationBarsPadding().padding(12.dp)) {
                Row(Modifier.padding(start = 12.dp, top = 8.dp, bottom = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    LogoImage(32)
                    Spacer(Modifier.width(10.dp))
                    Text("Sonda di rete", color = p.barInk, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                }
                for (pg in Page.entries) {
                    val sel = pg == page
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                        .background(if (sel) p.barHover else Color.Transparent)
                        .clickable { page = pg; scope.launch { drawer.close() } }
                        .drawBehind { if (sel) drawRect(p.barAccent, size = Size(3.dp.toPx(), size.height)) }
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        LineIcon(pg.icon, p.barInk, 19)
                        Spacer(Modifier.width(12.dp))
                        Text(pg.title, color = p.barInk, fontSize = 15.sp,
                            fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Medium)
                    }
                }
                Spacer(Modifier.weight(1f))
                Text("Versione ${BuildConfig.VERSION_NAME}", Modifier.padding(12.dp), color = p.barMuted, fontSize = 12.sp,
                    fontFamily = Mono)
            }
        }
    }) {
        Column(Modifier.fillMaxSize().background(p.bg)) {
            TopBar(page.title, status, enabled) { scope.launch { drawer.open() } }
            Column(
                Modifier.fillMaxSize().navigationBarsPadding().imePadding().verticalScroll(rememberScrollState())
                    .padding(horizontal = 14.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                when (page) {
                    Page.STATO -> {
                        StatusCard(status, enabled, cfg.ready, onServer = { page = Page.SERVER }) { on ->
                            if (on) ProbeService.start(ctx) else ProbeService.stop(ctx)
                            enabled = on
                        }
                        WifiCard()
                        BatteryCard()
                        BatteryHint()
                        UpdateCard()
                        EventsCard()
                    }
                    Page.SERVER -> ServerCard(cfg) { url, token, name, interval ->
                        val cur = storage.loadConfig()
                        val sharedChanged = name != cur.probeName || interval != cur.interval
                        val updated = cur.copy(serverUrl = url, token = token, probeName = name, interval = interval,
                            configRev = if (sharedChanged) cur.configRev + 1 else cur.configRev)
                        storage.saveConfig(updated)
                        cfg = updated
                    }
                    Page.DISPOSITIVI -> DevicesCard(cfg, status) { devices ->
                        val updated = storage.loadConfig().let { it.copy(devices = devices, configRev = it.configRev + 1) }
                        storage.saveConfig(updated)
                        cfg = updated
                    }
                    Page.ROUTER -> {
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
                    }
                }
            }
        }
    }
}

/** Barra in alto: menu, logo, «Sonda di rete › sezione» e la spia del servizio. */
@Composable
private fun TopBar(title: String, s: ProbeStatus, enabled: Boolean, onMenu: () -> Unit) {
    val p = pal
    val (led, label) = when {
        !enabled -> p.off to "Spenta"
        s.refused != null || s.error != null -> p.bad to "Errore"
        s.lastCycle > 0 -> p.ok to "Attiva"
        else -> p.warn to "Avvio…"
    }
    Row(Modifier.fillMaxWidth().background(p.bar).statusBarsPadding().padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(40.dp).clip(CircleShape).border(1.dp, p.barLine, CircleShape)
            .clickable(onClickLabel = "Apri il menu", onClick = onMenu).semantics { contentDescription = "Menu" },
            contentAlignment = Alignment.Center) { LineIcon(SIcons.menu, p.barInk, 20) }
        Spacer(Modifier.width(12.dp))
        LogoImage(36)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text("Sonda di rete ›", color = p.barMuted, fontSize = 13.sp, fontWeight = FontWeight.Light, maxLines = 1)
            Text(title, color = p.barInk, fontSize = 21.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        }
        Led(led)
        Spacer(Modifier.width(6.dp))
        Text(label, color = p.barMuted, fontSize = 14.sp)
    }
}

@Composable
private fun StatusCard(s: ProbeStatus, enabled: Boolean, ready: Boolean, onServer: () -> Unit, onToggle: (Boolean) -> Unit) {
    val p = pal
    Section("Sonda", SIcons.status, hint = if (enabled) "Accesa: controlla la rete e invia i dati al server" else "Spenta",
        trailing = { Switch(checked = enabled, enabled = ready || enabled, onCheckedChange = onToggle) }) {
        if (!ready) {
            Note("Per accenderla scrivi il token della sonda (Dashboard → Impostazioni → Sonde) nella sezione Server e premi Salva.",
                p.warn)
            OutlinedButton(onClick = onServer) { Text("Vai a Server") }
        }
        if (s.lastCycle > 0) {
            val t = DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(s.lastCycle))
            StatRow("Ultimo controllo", t)
            when {
                s.refused != null -> {}
                s.error != null -> StatRow("Server", "non raggiungibile: ${s.error}", p.bad)
                else -> StatRow("Server", "dati inviati" + (s.serverMs?.let { " ($it ms)" } ?: ""), p.ok)
            }
            if (s.buffered > 0) StatRow("In attesa di invio", "${s.buffered} misure", p.warn)
        }
        if (s.speedtestRunning) StatRow("Speedtest", "in corso…", p.warn)
        s.lastSpeedtest?.let { st ->
            if (st.optBoolean("ok")) StatRow("Ultimo speedtest", "↓ ${st.opt("down_mbps")} ↑ ${st.opt("up_mbps")} Mbit/s · " +
                "ping ${st.opt("ping_ms")} ms")
            else StatRow("Ultimo speedtest", "non riuscito: ${st.optString("error")}", p.bad)
        }
        s.refused?.let { Note("Il server rifiuta i dati: $it", p.bad) }
    }
}

@Composable
private fun StatRow(label: String, value: String, color: Color = pal.ink) {
    Row(Modifier.fillMaxWidth().padding(start = 54.dp)) {
        Text(label, Modifier.width(130.dp), fontSize = 14.sp, color = pal.muted)
        Text(value, Modifier.weight(1f), fontSize = 14.sp, color = color)
    }
}

/**
 * Nome della rete Wi-Fi: Android lo dà solo con il permesso di posizione, e al servizio (a schermo
 * spento) solo con «Consenti sempre». Il riquadro dice cosa manca e apre la richiesta giusta.
 */
@Composable
private fun WifiCard() {
    val ctx = LocalContext.current
    val p = pal
    fun granted(perm: String) = ContextCompat.checkSelfPermission(ctx, perm) == PackageManager.PERMISSION_GRANTED
    var tick by remember { mutableStateOf(0) }
    LifecycleResumeEffect(Unit) { tick++; onPauseOrDispose { } }
    val fine = remember(tick) { granted(Manifest.permission.ACCESS_FINE_LOCATION) }
    val always = remember(tick) {
        Build.VERSION.SDK_INT < 29 || granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
    }
    val locOn = remember(tick) {
        val lm = ctx.getSystemService(LocationManager::class.java)
        Build.VERSION.SDK_INT < 28 || lm?.isLocationEnabled != false
    }
    val ssid = remember(tick, fine, always, locOn) { SystemInfo.currentSsid(ctx) }
    val askFine = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { tick++ }
    val askAlways = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { tick++ }
    val ok = fine && always && locOn
    Section("Rete Wi-Fi", SIcons.wifi,
        hint = "Il server mostra il nome della rete a cui è collegato il telefono. Android lo dà solo alle app " +
            "con il permesso di posizione: la sonda non legge la posizione e non la invia.",
        trailing = { Led(if (ok && ssid != null) p.ok else if (ok) p.off else p.warn) }) {
        StatRow("Rete", ssid ?: if (ok) "non in Wi-Fi" else "nome non disponibile", if (ssid != null) p.ink else p.muted)
        when {
            !fine -> OutlinedButton(onClick = {
                askFine.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
            }) { Text("Consenti la posizione") }
            !always -> {
                Hint("Per leggerlo anche a schermo spento scegli «Consenti sempre» nella pagina che si apre.")
                OutlinedButton(onClick = {
                    if (Build.VERSION.SDK_INT >= 29) askAlways.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                }) { Text("Consenti sempre") }
            }
            !locOn -> {
                Hint("La posizione del telefono è spenta: Android non dà il nome della rete.")
                OutlinedButton(onClick = { ctx.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }) {
                    Text("Attiva la posizione")
                }
            }
        }
    }
}

/**
 * Aggiornamento automatico dell'app: acceso di serie. Da Android 12 l'app si aggiorna da sola; prima
 * arriva una notifica e basta un tocco. Serve il permesso di installare app, chiesto qui.
 */
@Composable
private fun UpdateCard() {
    val ctx = LocalContext.current
    val p = pal
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { Updater.load(ctx) }
    val st by Updater.state.collectAsStateWithLifecycle()
    var auto by remember { mutableStateOf(Updater.autoEnabled(ctx)) }
    var allowed by remember { mutableStateOf(Updater.canInstall(ctx)) }
    LifecycleResumeEffect(Unit) { allowed = Updater.canInstall(ctx); onPauseOrDispose { } }
    val fmt = remember { java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale.ITALY) }
    Section("Aggiornamenti", SIcons.system,
        hint = "La sonda controlla una volta al giorno se c'è una versione nuova e si aggiorna da sola" +
            if (Build.VERSION.SDK_INT >= 31) "." else ": su questo Android arriva una notifica, toccala per installare.",
        trailing = { Switch(checked = auto, onCheckedChange = { auto = it; Updater.setAuto(ctx, it) }) }) {
        StatRow("Versione", BuildConfig.VERSION_NAME)
        if (st.latest.isNotEmpty() && Updater.newer(st.latest, BuildConfig.VERSION_NAME))
            StatRow("Disponibile", st.latest, p.warn)
        if (st.lastCheck > 0) StatRow("Ultimo controllo", fmt.format(Date(st.lastCheck)))
        if (st.message.isNotEmpty()) Hint(st.message)
        if (!allowed) {
            Note("Per aggiornarsi l'app deve poter installare app: attiva «Consenti da questa fonte».", p.warn)
            OutlinedButton(onClick = {
                ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}")))
            }) { Text("Consenti l'installazione") }
        }
        OutlinedButton(enabled = !st.checking, onClick = {
            scope.launch { withContext(Dispatchers.IO) { Updater.check(ctx.applicationContext, manual = true) } }
        }) { Text(if (st.checking) "Controllo…" else "Controlla ora") }
    }
}

/** Registro della sonda: le ultime cose successe, dalla più recente. */
@Composable
private fun EventsCard() {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { EventLog.load(ctx) }
    val events by EventLog.events.collectAsStateWithLifecycle()
    val p = pal
    val fmt = remember { java.text.SimpleDateFormat("dd/MM HH:mm:ss", java.util.Locale.ITALY) }
    Section("Registro", SIcons.system, hint = "Le ultime cose successe alla sonda: invii falliti e ripresi, rete persa, " +
        "Doze di Android, riavvii. Se smette di inviare, qui si vede perché.") {
        if (events.isEmpty()) Hint("Ancora niente.")
        for (e in events.takeLast(20).asReversed()) {
            Row(Modifier.fillMaxWidth()) {
                Text(fmt.format(Date(e.at)), Modifier.width(118.dp), fontFamily = Mono, fontSize = 12.sp, color = p.muted)
                Text(e.text, Modifier.weight(1f), fontSize = 13.sp, color = p.ink)
            }
        }
    }
}

/** Batteria del telefono, aggiornata quando Android ne annuncia un cambiamento. */
@Composable
private fun BatteryCard() {
    val ctx = LocalContext.current
    var b by remember { mutableStateOf(SystemInfo.battery(ctx)) }
    DisposableEffect(Unit) {
        val rx = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) { b = SystemInfo.battery(i) }
        }
        ContextCompat.registerReceiver(ctx, rx, IntentFilter(Intent.ACTION_BATTERY_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose { ctx.unregisterReceiver(rx) }
    }
    val bat = b ?: return
    val p = pal
    val color = when {
        !bat.onPower && (bat.pct ?: 100) <= 20 -> p.bad
        !bat.onPower || bat.state == "not_charging" -> p.warn
        else -> p.ok
    }
    Section("Batteria", SIcons.battery, hint = "La sonda deve restare alla corrente: a batteria si spegne quando si scarica.",
        trailing = { Row(verticalAlignment = Alignment.CenterVertically) {
            Led(color)
            Spacer(Modifier.width(6.dp))
            Text(bat.pct?.let { "$it%" } ?: "—", fontFamily = Mono, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = p.ink)
        } }) {
        StatRow("Stato", bat.describe(), color)
        bat.tempC?.let { StatRow("Temperatura", "%.1f °C".format(it).replace('.', ','), if (it >= 45) p.warn else p.ink) }
    }
}

@SuppressLint("BatteryLife")
@Composable
private fun BatteryHint() {
    val ctx = LocalContext.current
    val pm = ctx.getSystemService(PowerManager::class.java)
    // ricontrollato al ritorno nell'app: l'utente può aver detto di no nella finestra di Android
    var ignoring by remember { mutableStateOf(pm.isIgnoringBatteryOptimizations(ctx.packageName)) }
    LifecycleResumeEffect(Unit) { ignoring = pm.isIgnoringBatteryOptimizations(ctx.packageName); onPauseOrDispose { } }
    if (ignoring) return
    Section("Risparmio energetico", SIcons.battery, hint = "Dopo un po' a schermo spento Android mette il telefono " +
        "in Doze e toglie la rete all'app: la sonda smette di inviare. Escludi l'app dall'ottimizzazione della batteria.") {
        Note("La sonda non è esclusa dall'ottimizzazione della batteria.", pal.warn)
        OutlinedButton(onClick = {
            ctx.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:${ctx.packageName}")))
        }) { Text("Escludi dall'ottimizzazione") }
    }
}

@Composable
private fun DevicesCard(cfg: ProbeConfig, s: ProbeStatus, onChange: (LinkedHashMap<String, String>) -> Unit) {
    var name by remember { mutableStateOf("") }
    var host by remember { mutableStateOf("") }
    var err by remember { mutableStateOf<String?>(null) }
    val p = pal
    Section("Dispositivi", SIcons.devices, hint = "La sonda controlla ogni dispositivo a ogni giro " +
        "(${cfg.devices.size} di ${cfg.devicesMax}). Si aggiungono anche dalla dashboard: la sonda li riceve dal server.") {
        if (cfg.devices.isNotEmpty()) Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp), color = p.panel,
            border = BorderStroke(1.dp, p.line)) {
            Column {
                cfg.devices.entries.forEachIndexed { i, (n, h) ->
                    val r = s.results[n]
                    if (i > 0) HorizontalDivider(color = p.line)
                    Row(Modifier.padding(start = 12.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("${i + 1}", Modifier.width(22.dp), fontFamily = Mono, fontSize = 13.sp, color = p.muted)
                        Led(ledColor(r?.ok))
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(n, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = p.ink)
                            Text(h, fontFamily = Mono, fontSize = 13.sp, color = p.muted)
                            r?.note?.let { Text(it, fontSize = 12.sp, color = if (r.ok) p.muted else p.bad) }
                        }
                        r?.rtt?.let {
                            Text("$it ms" + (if (r.via == "tcp") " TCP" else ""), fontFamily = Mono, fontSize = 13.sp, color = p.muted)
                        }
                        IconButton(onClick = { onChange(LinkedHashMap(cfg.devices).apply { remove(n) }) }) {
                            Text("×", fontSize = 22.sp, color = p.muted)
                        }
                    }
                }
            }
        }
        OutlinedTextField(name, { name = it }, label = { Text("Nome (es. router)") }, singleLine = true,
            modifier = Modifier.fillMaxWidth())
        OutlinedTextField(host, { host = it.trim() }, label = { Text("Indirizzo IP o nome") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth())
        err?.let { Msg(it, false) }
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
        }) { Text("Aggiungi", fontWeight = FontWeight.SemiBold) }
    }
}

@Composable
private fun ServerCard(cfg: ProbeConfig, onSave: (String, String, String, Int) -> Unit) {
    var url by remember(cfg.serverUrl) { mutableStateOf(cfg.serverUrl) }
    var token by remember(cfg.token) { mutableStateOf(cfg.token) }
    var showToken by remember { mutableStateOf(false) }      // torna nascosto dopo Salva o cambiando pagina
    var name by remember(cfg.probeName) { mutableStateOf(cfg.probeName) }
    var interval by remember(cfg.interval) { mutableStateOf(cfg.interval.toString()) }
    var msg by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    Section("Server", SIcons.server, hint = "Dove la sonda invia i dati, con il token della dashboard, e ogni quanto controlla la rete.") {
        OutlinedTextField(url, { url = it.trim() }, label = { Text("Indirizzo dei report") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth())
        OutlinedTextField(token, { token = it.trim() }, label = { Text("Token della sonda") }, singleLine = true,
            visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
            // tastiera per password: niente correzioni né suggerimenti, anche con il token visibile
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            trailingIcon = {
                IconButton(onClick = { showToken = !showToken }) {
                    Icon(if (showToken) SIcons.eyeOff else SIcons.eye,
                        contentDescription = if (showToken) "Nascondi il token" else "Mostra il token")
                }
            },
            modifier = Modifier.fillMaxWidth())
        Hint("Dashboard → Impostazioni → Sonde → «Aggiungi una sonda»: copia il token.")
        OutlinedTextField(name, { name = it }, label = { Text("Nome della sonda") }, singleLine = true,
            modifier = Modifier.fillMaxWidth())
        OutlinedTextField(interval, { interval = it.filter(Char::isDigit) }, label = { Text("Secondi tra due controlli") },
            singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth())
        msg?.let { (t, ok) -> Msg(t, ok) }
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
                showToken = false
                msg = "Salvato" to true
            }
        }) { Text("Salva", fontWeight = FontWeight.SemiBold) }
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
    Section("FRITZ!Box", SIcons.router, hint = "Internet, traffico, Wi-Fi, ospiti e rete mesh",
        trailing = { Switch(checked = on, onCheckedChange = { on = it }) }) {
        if (on) {
            OutlinedTextField(host, { host = it.trim() }, label = { Text("Indirizzo (es. 192.168.178.1)") },
                singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth())
            OutlinedTextField(user, { user = it.trim() }, label = { Text("Utente (vuoto = ultimo che ha fatto l'accesso)") },
                singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(password, { password = it }, label = { Text("Password") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
            Hint("Nel FRITZ!Box: Sistema → Utenti FRITZ!Box, un utente con «Impostazioni FRITZ!Box»; " +
                "Rete domestica → Rete → Impostazioni di rete: «Consenti accesso per applicazioni» acceso. " +
                "Utente e password restano sul telefono.")
        }
        msg?.let { (t, ok) -> Msg(t, ok) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                msg = if (on && !ProbeConfig.validHost(host)) "Indirizzo del FRITZ!Box non valido" to false
                else { onSave(on, host, user, password); "Salvato" to true }
            }) { Text("Salva", fontWeight = FontWeight.SemiBold) }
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
    Section(if (zte) "Router 4G/5G ZTE" else "Router 4G/5G TP-Link", SIcons.router,
        hint = if (zte) "MC7010, MC801A, MF289 e simili: segnale, traffico e consumo del mese"
            else "Archer NX200-Outdoor e simili: segnale, traffico e consumo del mese",
        trailing = { Switch(checked = on, onCheckedChange = { on = it }) }) {
        if (on) {
            OutlinedTextField(host, { host = it.trim() }, label = { Text("Indirizzo (es. ${if (zte) "192.168.0.1" else "192.168.254.1"})") },
                singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth())
            OutlinedTextField(user, { user = it.trim().take(64) },
                label = { Text(if (zte) "Utente (facoltativo, es. admin)" else "Utente (facoltativo, di solito «user»)") },
                singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(password, { password = it }, label = { Text("Password della pagina del router") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
            Hint(if (zte) "Si legge soltanto: nessuna impostazione del router viene cambiata. Se qualcuno è nella " +
                "pagina web del router la sonda non rientra per 5 minuti. Utente e password restano sul telefono."
                else "Il router accetta un accesso alla volta: la sonda entra, legge ed esce subito. Se qualcuno è " +
                "nella pagina web del router aspetta 5 minuti. Utente e password restano sul telefono.")
        }
        msg?.let { (t, ok) -> Msg(t, ok) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                msg = if (on && !ProbeConfig.validHost(host)) "Indirizzo del $name non valido" to false
                else { onSave(on, host, user, password); "Salvato" to true }
            }) { Text("Salva", fontWeight = FontWeight.SemiBold) }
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
    Section("Altri FRITZ!Box (${cfg.fritzMore.size}/$limit)", SIcons.router,
        hint = "Ripetitori o un secondo FRITZ!Box nella stessa casa («solo Wi-Fi»: i client delle sue reti), " +
            "oppure un FRITZ!Box di un altro posto raggiungibile dal telefono (Internet, traffico, dispositivi).") {
        for (b in cfg.fritzMore) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(b.name.ifEmpty { b.host }, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = pal.ink)
                    Text(b.host + " · " + if (b.role == "wifi") "solo Wi-Fi" else "principale",
                        fontFamily = Mono, fontSize = 13.sp, color = pal.muted)
                }
                IconButton(onClick = { onChange(cfg.fritzMore.filter { it.id != b.id }) }) {
                    Text("×", fontSize = 22.sp, color = pal.muted)
                }
            }
        }
        if (cfg.fritzMore.size < limit) {
            HorizontalDivider(color = pal.line)
            OutlinedTextField(name, { name = it }, label = { Text("Nome (es. Repeater soggiorno)") }, singleLine = true,
                modifier = Modifier.fillMaxWidth())
            OutlinedTextField(host, { host = it.trim() }, label = { Text("Indirizzo") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth())
            OutlinedTextField(user, { user = it.trim() }, label = { Text("Utente (vuoto = ultimo che ha fatto l'accesso)") },
                singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(password, { password = it }, label = { Text("Password") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Solo Wi-Fi (ripetitore)", Modifier.weight(1f), fontSize = 15.sp, color = pal.ink)
                Switch(checked = wifiOnly, onCheckedChange = { wifiOnly = it })
            }
            msg?.let { (t, ok) -> Msg(t, ok) }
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
                }) { Text("Aggiungi", fontWeight = FontWeight.SemiBold) }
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
