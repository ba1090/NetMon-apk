package net.netmonhome.sonda

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Registro breve di cosa succede alla sonda (avvio, invii falliti e ripresi, rete persa, Doze di
 * Android, riavvii del motore). Resta tra un avvio e l'altro dell'app: serve a capire perché la
 * sonda ha smesso di inviare anche dopo averla riaperta.
 */
object EventLog {
    data class Event(val at: Long, val text: String)

    private const val PREFS = "events"
    private const val MAX = 60
    private val _events = MutableStateFlow<List<Event>>(emptyList())
    val events: StateFlow<List<Event>> = _events
    private var loaded = false

    @Synchronized
    fun load(ctx: Context) {
        if (loaded) return
        loaded = true
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("list", null) ?: return
        _events.value = runCatching {
            val a = JSONArray(raw)
            (0 until a.length()).map { a.getJSONObject(it).let { o -> Event(o.getLong("at"), o.getString("text")) } }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun add(ctx: Context, text: String) {
        load(ctx)
        Log.i("netmon", text)
        val list = (_events.value + Event(System.currentTimeMillis(), text.take(200))).takeLast(MAX)
        _events.value = list
        val a = JSONArray()
        list.forEach { a.put(JSONObject().put("at", it.at).put("text", it.text)) }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("list", a.toString()).apply()
    }
}
