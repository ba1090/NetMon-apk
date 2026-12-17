package net.netmonhome.sonda

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Riaccende la sonda dopo il riavvio del telefono o un aggiornamento dell'app, se era accesa. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) EventLog.add(context, "App aggiornata a ${BuildConfig.VERSION_NAME}")
        if (ProbeService.isEnabled(context) && Storage(context).loadConfig().ready) {
            runCatching { ProbeService.start(context) }
        }
    }
}
