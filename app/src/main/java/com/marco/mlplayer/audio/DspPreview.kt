package com.marco.mlplayer.audio

/**
 * Copia del motore usata solo per il grafico: stessa matematica di quello che suona, a 48 kHz,
 * così la curva mostrata è quella vera (compresa la "curva fedele" del grafico a 15 bande).
 */
class DspPreview {
    private val dsp = NativeDsp().also { it.configure(48000, 2) }
    private var last: String? = null

    /** Frequenze del grafico: 160 punti da 20 Hz a 20 kHz. */
    val freqs = DoubleArray(160) { i -> 20.0 * Math.pow(1000.0, i / 159.0) }

    /** [graphicApplied]: guadagno reale di ogni banda (con la curva fedele è ricalcolato). */
    class Result(val response: DoubleArray, val graphicApplied: DoubleArray)

    @Synchronized
    fun compute(s: DspSettings): Result {
        // il grafico mostra la curva tonale: uscita in cuffia, volume pieno
        val text = s.copy(master = true).toNative()
        if (text != last) {
            dsp.setParams(text)
            last = text
        }
        return Result(dsp.response(freqs), dsp.graphicApplied())
    }

    /** Volume percepito rispetto all'audio intatto (dB), stimato da curva e guadagno d'ingresso; 0 col DSP spento. */
    @Synchronized
    fun loudness(s: DspSettings): Float {
        if (!s.master) return 0f
        val curve = compute(s).response
        return (LoudnessMeter.curveLoudness(freqs, curve) + dsp.meters(false)[2]).toFloat()
    }
}
