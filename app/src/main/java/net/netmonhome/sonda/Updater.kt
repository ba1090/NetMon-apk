package net.netmonhome.sonda

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Aggiornamento automatico dell'app dall'ultima release di GitHub (la stessa del link fisso).
 *
 * Una volta al giorno legge la release «latest»: se è più nuova scarica l'APK, controlla che sia
 * questa app, firmata con la stessa chiave e con l'impronta SHA-256 che dà GitHub, e lo installa
 * con PackageInstaller. Da Android 12 l'app si aggiorna da sola senza chiedere niente; prima di
 * Android 12 (o se il telefono vuole comunque una conferma) arriva una notifica: un tocco e Android
 * installa. Dopo l'aggiornamento Android riavvia l'app e BootReceiver riaccende la sonda.
 */
object Updater {
    const val REPO = "ba1090/NetMon-apk"
    const val ASSET = "netmon-sonda.apk"
    private const val API = "https://api.github.com/repos/$REPO/releases/latest"
    private const val PREFS = "update"
    private const val CHANNEL = "aggiornamenti"
    private const val NOTIF_ID = 2
    private const val ACTION_STATUS = "net.netmonhome.sonda.UPDATE_STATUS"
    const val CHECK_EVERY_MS = 20L * 3600 * 1000           // controllo automatico: circa una volta al giorno
    private const val INSTALL_RETRY_MS = 6L * 3600 * 1000  // un'installazione non riuscita si riprova dopo
    private const val MAX_APK = 80L * 1024 * 1024

    data class State(val checking: Boolean = false, val lastCheck: Long = 0, val latest: String = "",
                     val message: String = "")

    data class Release(val version: String, val url: String, val size: Long, val sha256: String?)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    /** L'app è in primo piano: la conferma di Android si può aprire subito invece della notifica. */
    @Volatile var visible = false

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun autoEnabled(ctx: Context) = prefs(ctx).getBoolean("auto", true)
    fun setAuto(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean("auto", on).apply()

    fun load(ctx: Context) {
        val p = prefs(ctx)
        if (_state.value.lastCheck == 0L && !_state.value.checking) {
            val latest = p.getString("latest", "") ?: ""
            var msg = p.getString("message", "") ?: ""
            // l'installazione è finita con il riavvio dell'app: ora gira già la versione nuova
            if (msg.startsWith("Installo") && !newer(latest, BuildConfig.VERSION_NAME)) msg = "Versione aggiornata"
            _state.value = State(lastCheck = p.getLong("last_check", 0), latest = latest, message = msg)
        }
    }

    private fun set(ctx: Context, s: State) {
        _state.value = s
        prefs(ctx).edit().putLong("last_check", s.lastCheck).putString("latest", s.latest)
            .putString("message", s.message).apply()
    }

    /** Android permette a questa app di installare APK (Impostazioni › App › Installa app sconosciute). */
    fun canInstall(ctx: Context) = ctx.packageManager.canRequestPackageInstalls()

    /** Controllo automatico dal servizio della sonda: solo se acceso e non fatto da poco. */
    fun maybeCheck(ctx: Context) {
        load(ctx)
        if (!autoEnabled(ctx)) return
        if (System.currentTimeMillis() - _state.value.lastCheck < CHECK_EVERY_MS) return
        check(ctx, manual = false)
    }

    /** Controlla l'ultima versione e, se più nuova, la scarica e la installa. Da chiamare fuori dal thread UI. */
    @Synchronized
    fun check(ctx: Context, manual: Boolean) {
        load(ctx)
        val current = BuildConfig.VERSION_NAME
        _state.value = _state.value.copy(checking = true, message = "Controllo in corso…")
        val now = System.currentTimeMillis()
        try {
            val rel = parseRelease(JSONObject(httpGet(API)))
                ?: throw IOException("nella release manca $ASSET")
            if (!newer(rel.version, current)) {
                set(ctx, State(lastCheck = now, latest = rel.version, message = "Versione aggiornata"))
                return
            }
            val p = prefs(ctx)
            if (!manual && p.getString("tried", "") == rel.version && now - p.getLong("tried_at", 0) < INSTALL_RETRY_MS) {
                set(ctx, State(lastCheck = now, latest = rel.version, message = "Disponibile la ${rel.version}"))
                return
            }
            if (!canInstall(ctx)) {
                set(ctx, State(lastCheck = now, latest = rel.version,
                    message = "Disponibile la ${rel.version}: consenti a NetMon di installare app"))
                if (!manual) notify(ctx, "Aggiornamento della sonda disponibile",
                    "Versione ${rel.version}: apri l'app e consenti l'installazione.", openApp(ctx))
                EventLog.add(ctx, "Aggiornamento ${rel.version} disponibile: manca il permesso di installare app")
                return
            }
            p.edit().putString("tried", rel.version).putLong("tried_at", now).apply()
            _state.value = _state.value.copy(message = "Scarico la ${rel.version}…")
            val apk = download(ctx, rel)
            verify(ctx, apk, rel)
            EventLog.add(ctx, "Aggiornamento a ${rel.version}: installazione")
            set(ctx, State(lastCheck = now, latest = rel.version, message = "Installo la ${rel.version}…"))
            install(ctx, apk)
        } catch (e: Exception) {
            val msg = "Aggiornamento non riuscito: ${e.message ?: e.javaClass.simpleName}"
            EventLog.add(ctx, msg)
            set(ctx, _state.value.copy(checking = false, lastCheck = now, message = msg))
        } finally {
            if (_state.value.checking) _state.value = _state.value.copy(checking = false)
        }
    }

    /** Versione dal nome del tag («v1.2.20261217.150600») e APK della release; null se manca l'APK. */
    fun parseRelease(j: JSONObject): Release? {
        val version = j.optString("tag_name").removePrefix("v").trim()
        if (version.isEmpty()) return null
        val assets = j.optJSONArray("assets") ?: return null
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            if (a.optString("name") != ASSET) continue
            val digest = a.optString("digest", "")
            return Release(version, a.optString("browser_download_url"), a.optLong("size", -1),
                if (digest.startsWith("sha256:")) digest.removePrefix("sha256:").lowercase() else null)
        }
        return null
    }

    /** a più nuova di b, confrontando i numeri separati da punti (1.2.20261217.150600). */
    fun newer(a: String, b: String): Boolean {
        val x = a.split('.', '-').map { it.toLongOrNull() ?: return false }
        val y = b.split('.', '-').map { it.toLongOrNull() ?: 0L }
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0L }.compareTo(y.getOrElse(i) { 0L })
            if (d != 0) return d > 0
        }
        return false
    }

    private fun open(url: String): HttpURLConnection {
        if (!url.startsWith("https://")) throw IOException("indirizzo non sicuro: $url")
        return (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = true                 // il download di GitHub passa per un altro host https
            setRequestProperty("User-Agent", "netmon-sonda")
        }
    }

    private fun httpGet(url: String): String {
        val c = open(url)
        c.setRequestProperty("Accept", "application/vnd.github+json")
        val code = c.responseCode
        if (code != 200) throw IOException("GitHub ha risposto $code")
        return c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
    }

    private fun download(ctx: Context, rel: Release): File {
        if (rel.size > MAX_APK) throw IOException("APK troppo grande")
        val dir = File(ctx.cacheDir, "update").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val out = File(dir, "netmon-sonda-${rel.version}.apk")
        val c = open(rel.url)
        if (c.responseCode != 200) throw IOException("download: HTTP ${c.responseCode}")
        val sha = MessageDigest.getInstance("SHA-256")
        var total = 0L
        c.inputStream.use { input ->
            out.outputStream().use { o ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_APK) throw IOException("APK troppo grande")
                    sha.update(buf, 0, n)
                    o.write(buf, 0, n)
                }
            }
        }
        if (rel.size >= 0 && total != rel.size) throw IOException("download incompleto ($total di ${rel.size} byte)")
        val hex = sha.digest().joinToString("") { "%02x".format(it) }
        if (rel.sha256 != null && hex != rel.sha256) throw IOException("impronta SHA-256 diversa da quella di GitHub")
        return out
    }

    /** Stesso pacchetto, versione più nuova e (da Android 9) stessa chiave di firma dell'app installata. */
    @Suppress("DEPRECATION")
    private fun verify(ctx: Context, apk: File, rel: Release) {
        val pm = ctx.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else 0
        val info = pm.getPackageArchiveInfo(apk.path, flags) ?: throw IOException("APK non leggibile")
        if (info.packageName != ctx.packageName) throw IOException("APK di un'altra app: ${info.packageName}")
        if (info.versionName != rel.version) throw IOException("versione dell'APK ${info.versionName}, attesa ${rel.version}")
        if (Build.VERSION.SDK_INT >= 28) {
            val mine = pm.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo
            val theirs = info.signingInfo
            val a = mine?.apkContentsSigners?.map { it.toCharsString() }?.toSet()
            val b = theirs?.apkContentsSigners?.map { it.toCharsString() }?.toSet()
            if (a == null || b == null || a != b) throw IOException("APK firmato con un'altra chiave")
        }
    }

    private fun install(ctx: Context, apk: File) {
        val installer = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(ctx.packageName)
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { s ->
            apk.inputStream().use { input ->
                s.openWrite("base.apk", 0, apk.length()).use { out ->
                    input.copyTo(out)
                    s.fsync(out)
                }
            }
            val i = Intent(ctx, UpdateReceiver::class.java).setAction(ACTION_STATUS)
            // FLAG_MUTABLE: PackageInstaller aggiunge l'esito all'intent (destinatario esplicito, interno all'app)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            s.commit(PendingIntent.getBroadcast(ctx, id, i, flags).intentSender)
        }
    }

    /** Esito dell'installazione, da UpdateReceiver. */
    fun onStatus(ctx: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                EventLog.add(ctx, "Aggiornamento pronto: Android chiede conferma")
                _state.value = _state.value.copy(message = "Tocca «Aggiorna» nella finestra di Android")
                if (visible && runCatching { ctx.startActivity(confirm) }.isSuccess) return
                val pi = PendingIntent.getActivity(ctx, 1, confirm,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                notify(ctx, "Aggiornamento della sonda pronto", "Tocca per installare la nuova versione.", pi)
            }
            PackageInstaller.STATUS_SUCCESS -> EventLog.add(ctx, "Aggiornamento installato")
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "codice $status"
                EventLog.add(ctx, "Aggiornamento non installato: $msg")
                set(ctx, _state.value.copy(checking = false, message = "Aggiornamento non installato: $msg"))
            }
        }
    }

    private fun openApp(ctx: Context): PendingIntent = PendingIntent.getActivity(ctx, 0,
        Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun notify(ctx: Context, title: String, text: String, pi: PendingIntent) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Aggiornamenti", NotificationManager.IMPORTANCE_DEFAULT))
        val n = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_probe)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify(NOTIF_ID, n) }
    }
}

/** Riceve da PackageInstaller l'esito dell'installazione dell'aggiornamento. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Updater.onStatus(context, intent)
}
