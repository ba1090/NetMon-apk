package net.netmonhome.sonda

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom

/** Configurazione e identità del dispositivo, nei file privati dell'app. */
class Storage(context: Context) {
    private val dir = context.filesDir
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
     * stesso token. Un numero casuale creato alla prima partenza; reinstallando l'app ne nasce uno nuovo
     * (allowBackup è spento, così un backup ripristinato su un altro telefono non la copia).
     */
    @Synchronized
    fun instanceId(): String {
        val saved = try { instanceFile.readText().trim() } catch (e: Exception) { "" }
        if (Regex("^[0-9a-f]{32}$").matches(saved)) return saved
        val bytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val id = bytes.joinToString("") { "%02x".format(it) }
        instanceFile.writeText(id)
        return id
    }
}
