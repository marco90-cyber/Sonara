package com.marco.mlplayer.audio

import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject

/** Un'uscita audio con un suo equalizzatore: [key] la riconosce, [device] è il nome dichiarato. */
data class AudioRoute(val key: String, val kind: String, val device: String = "") {
    val label: String get() = if (device.isBlank()) kind else "$kind · $device"

    companion object {
        const val KEY_CAR = "auto"

        /**
         * L'uscita di cui usare l'equalizzatore. Android Auto vince su tutto; con la USB esclusiva il
         * suono va al DAC anche se Android non lo elenca più tra le uscite ([exclusiveDac]).
         * [usbName] è il nome del DAC visto dal driver USB, lo stesso nei due casi.
         */
        fun of(car: Boolean, exclusiveDac: Boolean, usbName: String, kind: OutKind, device: String): AudioRoute {
            if (car) return AudioRoute(KEY_CAR, "Android Auto")
            if (exclusiveDac || kind == OutKind.Usb) return named("usb", "DAC USB", usbName.ifBlank { device })
            return when (kind) {
                // il nome di altoparlante e jack è quello del telefono: non serve a distinguerli
                OutKind.Speaker -> AudioRoute("speaker", "Altoparlante")
                OutKind.Wired -> AudioRoute("wired", "Cuffie a filo")
                OutKind.Bluetooth -> named("bt", "Bluetooth", device)
                OutKind.Hdmi -> AudioRoute("hdmi", "HDMI")
                else -> named("other", "Altra uscita", device)
            }
        }

        private fun named(prefix: String, kind: String, name: String): AudioRoute {
            val n = name.trim()
            return AudioRoute(if (n.isEmpty()) prefix else "$prefix:$n", kind, n)
        }
    }
}

/** L'equalizzatore salvato per un'uscita. [name] è quello dato dall'utente (vuoto = nessuno). */
data class DeviceEq(val key: String, val label: String, val name: String, val dsp: DspSettings) {
    val title: String get() = name.ifBlank { label }
}

/**
 * Un equalizzatore per ogni uscita audio. L'uscita attiva riceve ogni modifica; passando a un'altra
 * si riprende il suo. Un'uscita mai vista parte dall'equalizzatore in uso.
 */
class DeviceEqProfiles(private val sp: SharedPreferences) {
    var all by mutableStateOf(decode(sp.getString(PREF, null)))
        private set

    /** Chiave dell'uscita attiva (vuota finché non è stata riconosciuta). */
    var activeKey by mutableStateOf("")
        private set

    val active: DeviceEq? get() = all.firstOrNull { it.key == activeKey }

    /** Passa all'uscita [route]; restituisce l'equalizzatore da applicare, o null se resta [current]. */
    fun switchTo(route: AudioRoute, current: DspSettings): DspSettings? {
        if (route.key == activeKey) return null
        activeKey = route.key
        val known = active
        if (known != null) return known.dsp.takeIf { it != current }
        write(all + DeviceEq(route.key, route.label, "", current))
        return null
    }

    /** L'equalizzatore è cambiato: lo ricorda per l'uscita attiva. */
    fun remember(dsp: DspSettings) {
        val a = active ?: return
        if (a.dsp != dsp) write(all.map { if (it.key == a.key) it.copy(dsp = dsp) else it })
    }

    fun rename(key: String, name: String) =
        write(all.map { if (it.key == key) it.copy(name = name.trim().take(40)) else it })

    /** L'uscita attiva non si elimina: verrebbe ricreata subito. */
    fun delete(key: String) {
        if (key != activeKey) write(all.filter { it.key != key })
    }

    private fun write(list: List<DeviceEq>) {
        all = list
        sp.edit().putString(PREF, encode(list)).apply()
    }

    companion object {
        private const val PREF = "eq_devices"

        fun encode(list: List<DeviceEq>): String {
            val o = JSONObject()
            for (p in list) o.put(p.key, JSONObject().put("label", p.label).put("name", p.name).put("dsp", p.dsp.toJson()))
            return o.toString()
        }

        fun decode(s: String?): List<DeviceEq> = runCatching {
            val o = JSONObject(s ?: "{}")
            o.keys().asSequence().map { k ->
                val p = o.getJSONObject(k)
                DeviceEq(k, p.optString("label", k), p.optString("name", ""), DspSettings.fromJson(p.optJSONObject("dsp")?.toString()))
            }.toList()
        }.getOrDefault(emptyList())
    }
}
