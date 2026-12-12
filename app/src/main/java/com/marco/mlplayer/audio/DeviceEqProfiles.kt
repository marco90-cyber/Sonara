package com.marco.mlplayer.audio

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

/** Un'uscita vista almeno una volta. [dsp] è il suo equalizzatore, [profile] l'id del profilo assegnato (vuoto = il suo). */
data class DeviceEq(val key: String, val label: String, val name: String, val dsp: DspSettings, val profile: String = "") {
    val title: String get() = name.ifBlank { label }
}

/** Un profilo creato a mano, da assegnare a uno o più dispositivi. */
data class EqProfile(val id: String, val name: String, val dsp: DspSettings)

/** Cosa si sta modificando dall'elenco: un profilo creato a mano ([custom]) o l'EQ di un dispositivo. */
data class EqTarget(val custom: Boolean, val id: String)

/**
 * Un equalizzatore per ogni uscita audio, più i profili creati a mano. L'uscita attiva usa il profilo
 * assegnato o, senza, il suo; un'uscita mai vista parte dall'equalizzatore in uso. Si può modificare
 * anche un profilo o un dispositivo non collegato ([edit]): intanto si sente quello.
 *
 * I metodi che restituiscono un [DspSettings] dicono quale applicare adesso (null = non cambia nulla).
 */
class DeviceEqProfiles(read: (String) -> String?, private val save: (String, String) -> Unit) {
    var devices by mutableStateOf(decodeDevices(read(DEVICES)))
        private set
    var customs by mutableStateOf(decodeCustoms(read(CUSTOMS)))
        private set

    /** Chiave dell'uscita attiva (vuota finché non è stata riconosciuta). */
    var activeKey by mutableStateOf("")
        private set

    /** Quello che si sta modificando dall'elenco (null = l'uscita attiva). */
    var editing by mutableStateOf<EqTarget?>(null)
        private set

    val active: DeviceEq? get() = device(activeKey)

    fun device(key: String): DeviceEq? = devices.firstOrNull { it.key == key }
    fun custom(id: String): EqProfile? = customs.firstOrNull { it.id == id }

    /** L'equalizzatore che [d] usa davvero. */
    fun dspOf(d: DeviceEq): DspSettings = custom(d.profile)?.dsp ?: d.dsp

    private fun dspOf(t: EqTarget): DspSettings? =
        if (t.custom) custom(t.id)?.dsp else device(t.id)?.let { dspOf(it) }

    /** Il nome di quello che si sta modificando. */
    val editingTitle: String?
        get() = editing?.let { t -> if (t.custom) custom(t.id)?.name else device(t.id)?.title }

    /** Passa all'uscita [route]. Se cambia uscita mentre si modifica un altro profilo, la modifica finisce. */
    fun switchTo(route: AudioRoute, current: DspSettings): DspSettings? {
        if (route.key == activeKey) return null
        editing = null
        activeKey = route.key
        val known = active
        if (known != null) return dspOf(known).takeIf { it != current }
        writeDevices(devices + DeviceEq(route.key, route.label, "", current))
        return null
    }

    /** L'equalizzatore è cambiato: lo ricorda per quello che si sta modificando. */
    fun remember(dsp: DspSettings) {
        val t = editing
        if (t?.custom == true) { setCustom(t.id, dsp); return }
        val d = device(t?.id ?: activeKey) ?: return
        if (d.profile.isNotEmpty() && custom(d.profile) != null) setCustom(d.profile, dsp)
        else if (d.dsp != dsp) writeDevices(devices.map { if (it.key == d.key) it.copy(dsp = dsp) else it })
    }

    /** Comincia a modificare [target]: restituisce il suo equalizzatore, da far sentire. */
    fun edit(target: EqTarget): DspSettings? {
        // l'uscita attiva si modifica già normalmente
        if (!target.custom && target.id == activeKey) { return stopEditing() }
        val dsp = dspOf(target) ?: return null
        editing = target
        return dsp
    }

    /** Fine della modifica: restituisce l'equalizzatore dell'uscita attiva. */
    fun stopEditing(): DspSettings? {
        if (editing == null) return null
        editing = null
        return active?.let { dspOf(it) }
    }

    /** Crea un profilo e ne restituisce l'id. */
    fun create(name: String, dsp: DspSettings): String {
        var n = customs.size + 1
        while (custom("p$n") != null) n++
        writeCustoms(customs + EqProfile("p$n", name.trim().take(40).ifBlank { "Profilo $n" }, dsp))
        return "p$n"
    }

    /** Assegna al dispositivo il profilo [profile] (vuoto = torna al suo). */
    fun assign(key: String, profile: String): DspSettings? {
        writeDevices(devices.map { if (it.key == key) it.copy(profile = profile) else it })
        return reapply()
    }

    fun rename(key: String, name: String) =
        writeDevices(devices.map { if (it.key == key) it.copy(name = name.trim().take(40)) else it })

    fun renameCustom(id: String, name: String) {
        val n = name.trim().take(40)
        if (n.isNotEmpty()) writeCustoms(customs.map { if (it.id == id) it.copy(name = n) else it })
    }

    /** L'uscita attiva non si elimina: verrebbe ricreata subito. */
    fun delete(key: String): DspSettings? {
        if (key == activeKey) return null
        val wasEditing = editing == EqTarget(false, key)
        writeDevices(devices.filter { it.key != key })
        return if (wasEditing) stopEditing() else null
    }

    /** Elimina un profilo: chi lo usava torna al proprio equalizzatore. */
    fun deleteCustom(id: String): DspSettings? {
        val t = editing
        if (t != null && (if (t.custom) t.id == id else device(t.id)?.profile == id)) editing = null
        writeDevices(devices.map { if (it.profile == id) it.copy(profile = "") else it })
        writeCustoms(customs.filter { it.id != id })
        return reapply()
    }

    /** L'equalizzatore da sentire dopo un cambio di assegnazioni. */
    private fun reapply(): DspSettings? =
        editing?.let { dspOf(it) } ?: active?.let { dspOf(it) }

    private fun setCustom(id: String, dsp: DspSettings) {
        if (custom(id)?.dsp != dsp) writeCustoms(customs.map { if (it.id == id) it.copy(dsp = dsp) else it })
    }

    private fun writeDevices(list: List<DeviceEq>) {
        devices = list
        save(DEVICES, encodeDevices(list))
    }

    private fun writeCustoms(list: List<EqProfile>) {
        customs = list
        save(CUSTOMS, encodeCustoms(list))
    }

    companion object {
        private const val DEVICES = "eq_devices"
        private const val CUSTOMS = "eq_profiles"

        private fun encodeDevices(list: List<DeviceEq>): String {
            val o = JSONObject()
            for (p in list) o.put(p.key, JSONObject().put("label", p.label).put("name", p.name).put("profile", p.profile).put("dsp", p.dsp.toJson()))
            return o.toString()
        }

        private fun decodeDevices(s: String?): List<DeviceEq> = runCatching {
            val o = JSONObject(s ?: "{}")
            o.keys().asSequence().map { k ->
                val p = o.getJSONObject(k)
                DeviceEq(k, p.optString("label", k), p.optString("name", ""), dsp(p), p.optString("profile", ""))
            }.toList()
        }.getOrDefault(emptyList())

        private fun encodeCustoms(list: List<EqProfile>): String {
            val o = JSONObject()
            for (p in list) o.put(p.id, JSONObject().put("name", p.name).put("dsp", p.dsp.toJson()))
            return o.toString()
        }

        private fun decodeCustoms(s: String?): List<EqProfile> = runCatching {
            val o = JSONObject(s ?: "{}")
            o.keys().asSequence().map { k ->
                val p = o.getJSONObject(k)
                EqProfile(k, p.optString("name", k), dsp(p))
            }.toList()
        }.getOrDefault(emptyList())

        private fun dsp(o: JSONObject) = DspSettings.fromJson(o.optJSONObject("dsp")?.toString())
    }
}
