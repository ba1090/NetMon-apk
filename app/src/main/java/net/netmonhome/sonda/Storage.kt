package net.netmonhome.sonda

import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom

/** Configurazione e identità del dispositivo, nei file privati dell'app. */
class Storage(context: Context) {
    private val dir = context.filesDir
    private val resolver = context.contentResolver
    private val configFile = File(dir, "config.json")
    private val instanceFile = File(dir, "instance.txt")

    @Synchronized
    fun loadConfig(): ProbeConfig = try {
        if (configFile.exists()) ProbeConfig.fromJson(JSONObject(configFile.readText())) else ProbeConfig()
    } catch (e: Exception) {
        ProbeConfig()
    }

    @Synchronized
    fun saveConfig(cfg: ProbeConfig) {
        val tmp = File(dir, "config.json.tmp")
        tmp.writeText(cfg.toJson().toString(2))
        if (!tmp.renameTo(configFile)) {
            configFile.writeText(tmp.readText())
            tmp.delete()
        }
    }

    /**
     * Identità del dispositivo (X-Netmon-Instance): il server la usa per accorgersi di due sonde con lo
     * stesso token. Viene da ANDROID_ID, che resta uguale reinstallando l'app (stesso telefono, stesso
     * utente, stessa chiave di firma): reinstallare non deve sembrare un secondo dispositivo, che il server
     * rifiuterebbe. Solo un'impronta, mai ANDROID_ID in chiaro. Senza ANDROID_ID: un numero casuale salvato.
     */
    @Synchronized
    fun instanceId(): String {
        stableId()?.let { id ->
            if (runCatching { instanceFile.readText().trim() }.getOrDefault("") != id) runCatching { instanceFile.writeText(id) }
            return id
        }
        val saved = try { instanceFile.readText().trim() } catch (e: Exception) { "" }
        if (Regex("^[0-9a-f]{32}$").matches(saved)) return saved
        val bytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val id = bytes.joinToString("") { "%02x".format(it) }
        instanceFile.writeText(id)
        return id
    }

    @SuppressLint("HardwareIds")
    private fun stableId(): String? {
        val aid = try { Settings.Secure.getString(resolver, Settings.Secure.ANDROID_ID) } catch (e: Exception) { null }
        if (aid.isNullOrBlank() || aid == "9774d56d682e549c") return null       // valore fisso di vecchi emulatori
        return MessageDigest.getInstance("SHA-256").digest("netmon-instance:$aid".toByteArray())
            .take(16).joinToString("") { "%02x".format(it) }
    }
}
