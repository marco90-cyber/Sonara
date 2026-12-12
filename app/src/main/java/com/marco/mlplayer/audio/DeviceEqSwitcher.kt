package com.marco.mlplayer.audio

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.car.app.connection.CarConnection
import com.marco.mlplayer.audio.direct.DirectOutputs
import com.marco.mlplayer.data.Settings
import com.marco.mlplayer.util.AppLog

/** Segue l'uscita audio e Android Auto e carica l'equalizzatore di quella attiva. */
class DeviceEqSwitcher(
    context: Context,
    private val settings: Settings,
    private val monitor: OutputMonitor,
    private val outputs: DirectOutputs,
) {
    private val main = Handler(Looper.getMainLooper())
    private var car = false
    private val apply = Runnable { applyNow() }

    init {
        runCatching {
            CarConnection(context).type.observeForever { type ->
                car = type != CarConnection.CONNECTION_TYPE_NOT_CONNECTED
                check()
            }
        }.onFailure { AppLog.w("EQ", "Rilevamento di Android Auto non disponibile", it) }
        check()
    }

    /**
     * Ricontrolla fra poco (si può chiamare da qualsiasi thread). L'attesa lascia ad Android il tempo
     * di spostare davvero l'audio e raccoglie più avvisi ravvicinati in un solo cambio.
     */
    fun check(delayMs: Long = 600) {
        main.removeCallbacks(apply)
        main.postDelayed(apply, delayMs)
    }

    private fun applyNow() {
        val dac = outputs.usbAudioDevice()
        val route = AudioRoute.of(
            car = car,
            exclusiveDac = dac != null && outputs.usbWanted && outputs.usbDacReady(),
            usbName = dac?.productName.orEmpty(),
            kind = monitor.kind,
            device = monitor.name,
        )
        val profiles = settings.eqProfiles
        if (route.key == profiles.activeKey) return
        AppLog.i("EQ", "Equalizzatore di: ${route.label}")
        profiles.switchTo(route, settings.dsp)?.let { settings.dsp = it }
    }
}
