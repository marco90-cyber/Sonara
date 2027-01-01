// SPDX-License-Identifier: GPL-3.0-or-later
// Copiato da LastWave (github.com/Clash-Projects/LastWave-native, commit fcba20c), adattato a Sonara.
package com.marco.mlplayer.automix.engine

import android.os.SystemClock
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.marco.mlplayer.automix.PlayableTrack
import com.marco.mlplayer.automix.analysis.AcousticSignature
import com.marco.mlplayer.automix.analysis.AcousticSignatureExtractor
import com.marco.mlplayer.automix.analysis.AnalysisInput
import com.marco.mlplayer.automix.analysis.BeatGrid
import com.marco.mlplayer.automix.analysis.TrackMap
import com.marco.mlplayer.automix.analysis.WindowAnalysis
import com.marco.mlplayer.automix.api.AutoMixPreferences
import com.marco.mlplayer.automix.api.AutoMixSettings
import com.marco.mlplayer.automix.api.BlendPhase
import com.marco.mlplayer.automix.api.DeckBlendTelemetry
import com.marco.mlplayer.automix.api.MixDeckView
import com.marco.mlplayer.automix.api.MixMove
import com.marco.mlplayer.automix.api.MixPart
import com.marco.mlplayer.automix.api.MixShape
import com.marco.mlplayer.automix.api.MixView
import com.marco.mlplayer.automix.api.TransitionStyle
import com.marco.mlplayer.util.AppLog
import com.marco.mlplayer.yt.YtOverrides
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Sole owner of an AutoMix transition: analysis requests, the plan, the
 * standby's cue, the blend, the hand-over and every way it can end. Main
 * thread only.
 *
 * A running blend holds immutable references to its two decks, so nothing
 * MusicPlayer does to `player` mid-blend can make it fade the wrong deck,
 * and every interruption goes through [endTransition], which commits a blend
 * that has already handed over and reverts one that has not.
 */
class DualDeckTransportCoordinator(
    preferences: AutoMixPreferences,
    private val analyzer: AcousticSignatureExtractor,
) {
    class Tick(
        val primary: ExoPlayer,
        val standby: ExoPlayer?,
        val current: PlayableTrack?,
        val currentItem: MediaItem?,
        val next: PlayableTrack?,
        val nextItem: MediaItem?,
        val positionMs: Long,
        val durationMs: Long,
        /** Il brano dopo il successivo: si analizza in anticipo. */
        val later: PlayableTrack? = null,
        val laterItem: MediaItem? = null,
    )

    private class Session(
        val outgoing: ExoPlayer,
        val incoming: ExoPlayer,
        val plan: MixPlan,
        val userParameters: PlaybackParameters,
        val outgoingTaps: DeckTaps?,
        val incomingTaps: DeckTaps?,
        val startedAtMs: Long,
        /** Andamento del suono visto dall'analisi, per misurare lo spostamento dei due lettori. */
        val outgoingEnvelope: Envelope?,
        val incomingEnvelope: Envelope?,
    ) {
        var handedOver = false
        var job: Job? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _telemetry = MutableStateFlow(DeckBlendTelemetry.IDLE)
    val telemetry: StateFlow<DeckBlendTelemetry> = _telemetry.asStateFlow()

    private var settings = AutoMixSettings()
    val isEnabled: Boolean get() = settings.autoMixEnabled
    private var hardwareBypass = false
    private var transportPaused = false
    var baseVolume = 1f
        private set

    /** Both decks are audible and owned by AutoMix: neither may be re-armed or reused. */
    val isBlending: Boolean get() = session != null

    /** MusicPlayer hooks, installed once at start-up. */
    var onPerformDeckSwap: ((outgoing: ExoPlayer, incoming: ExoPlayer) -> Unit)? = null
    var onTransitionComplete: (() -> Unit)? = null
    var analysisInput: ((MediaItem) -> AnalysisInput?)? = null
    /** Il video aperto davvero dal lettore per un brano (vedi «Cambia sorgente»). */
    var sourceOf: (String) -> String = YtOverrides::target
    /** The deck's AutoMix taps; null when its sink is not on the processed float path. */
    var deckSink: ((ExoPlayer) -> DeckTaps?)? = null

    /** One stream, one analysis: l'analisi segue il video che suona. */
    private fun analysisKey(item: MediaItem): String =
        item.localConfiguration?.customCacheKey ?: sourceOf(item.mediaId.removePrefix("yt_"))

    private var pairKey: String? = null
    private var decision: MixDecision? = null
    private var decisionInputs: String? = null
    private var cuedStandbyFor: String? = null
    private var session: Session? = null
    private var tempoRestore: Job? = null
    private var tempoOwned: Pair<ExoPlayer, PlaybackParameters>? = null
    private var swapping = false
    private var armedTaps: DeckTaps? = null
    /** L'effetto già passato al deck che esce, coi tempi corretti. */
    private var armedFx: FxPlan? = null
    private var lastMove: MixMove? = null
    /** The songs and analysis the current decision was made from, for the mix view. */
    private var planContext: PlanContext? = null

    /** Il passaggio scelto guardando tutto il brano, da riprendere se si torna indietro. */
    private var wholePlan: MixPlan? = null
    private var replans = 0

    private class PlanContext(
        val input: PlanInput,
        val outgoing: PlayableTrack,
        val incoming: PlayableTrack,
        val outgoingDurationMs: Long,
        val outgoingSignature: AcousticSignature?,
        val incomingSignature: AcousticSignature?,
    ) {
        val outgoingParts by lazy { outgoingSignature?.let { Maps.parts(TrackMap.of(it.outro, it.intro, it.vocals, atStart = false)) }.orEmpty() }
        val incomingParts by lazy { incomingSignature?.let { Maps.parts(TrackMap.of(it.intro, it.outro, it.vocals, atStart = true)) }.orEmpty() }
    }

    init {
        scope.launch {
            preferences.settings.collect { latest ->
                val changed = latest != settings
                settings = latest
                if (!latest.autoMixEnabled) endTransition() else if (changed && session == null) resetPlan()
            }
        }
    }

    fun setBaseVolume(volume: Float) {
        baseVolume = volume.coerceIn(0f, 1f)
    }

    /** Pause/resume from the transport: a blend holds still instead of finishing unheard. */
    fun setTransportPaused(paused: Boolean) {
        if (transportPaused == paused) return
        transportPaused = paused
        val active = session ?: return
        runCatching {
            if (paused) {
                active.outgoing.pause()
                active.incoming.pause()
            } else {
                active.outgoing.play()
                active.incoming.play()
            }
        }
    }

    fun updateHardwareBypassState(active: Boolean) {
        hardwareBypass = active
        if (active) endTransition()
    }

    /**
     * The speed and pitch the user chose for [player], while AutoMix is
     * stretching it for a beat match; null when AutoMix does not own its tempo.
     */
    fun userParametersFor(player: Player): PlaybackParameters? =
        session?.takeIf { it.incoming === player && it.plan.beatLocked }?.userParameters
            ?: tempoOwned?.takeIf { it.first === player }?.second

    /**
     * The host ticker only needs its fine cadence from just before the planned
     * blend start until the blend ends; the rest of the song a coarse tick
     * decides and cues just as well.
     */
    fun needsFineTicks(positionMs: Long): Boolean =
        session != null || (decision as? MixPlan)?.let {
            positionMs >= minOf(it.startOutAtMs().toDouble(), it.fx?.atMs ?: Double.MAX_VALUE) - FINE_TICK_LEAD_MS
        } == true

    /** Where the incoming deck starts: a beat-locked plan leads in silently to lock phase. */
    private fun MixPlan.startInMs(): Long =
        (cueInMs - (if (beatLocked) LOCK_LEAD_MS * tempoRatio else 0f).toLong()).coerceAtLeast(0L)

    /** Outgoing position at which [startInMs] must begin playing. */
    private fun MixPlan.startOutAtMs(): Long =
        cueOutMs - ((cueInMs - startInMs()) / tempoRatio).toLong() - (if (shape == MixShape.CUT || startsAtOnce) START_LATENCY_MS else 0L)

    /** Il nuovo parte subito a pieno volume, senza stare prima sotto all'altro. */
    private val MixPlan.startsAtOnce: Boolean get() = (shape == MixShape.CUT || shape == MixShape.UNDER) && pivot < 0.02f

    fun onTick(tick: Tick) {
        if (session != null) return
        if (!isEnabled || hardwareBypass) {
            resetPlan()
            return
        }
        val current = tick.current
        val currentItem = tick.currentItem
        val next = tick.next
        val nextItem = tick.nextItem
        if (current == null || currentItem == null || next == null || nextItem == null || tick.durationMs <= 0L ||
            tick.primary.repeatMode == Player.REPEAT_MODE_ONE || nextItem.mediaId == currentItem.mediaId
        ) {
            resetPlan()
            return
        }
        // le analisi lunghe della modalità DJ si salvano a parte
        val mode = if (settings.djMode) "#djbt" else "#bt"
        val outKey = analysisKey(currentItem) + mode
        val inKey = analysisKey(nextItem) + mode
        val pair = "$outKey>$inKey"
        if (pair != pairKey) {
            resetPlan()
            pairKey = pair
        }
        val remaining = tick.durationMs - tick.positionMs
        // Sonara: l'analisi parte appena il brano suona (pochi secondi per non sprecarla sui salti rapidi).
        if (tick.positionMs >= ANALYSIS_DELAY_MS || remaining <= LOOK_AHEAD_MS) {
            requestAnalysis(outKey, current, currentItem)
            requestAnalysis(inKey, next, nextItem)
        }
        // pronti i due brani del passaggio, si porta avanti quello dopo
        if (tick.later != null && tick.laterItem != null && analyzer.isSettled(outKey) && analyzer.isSettled(inKey)) {
            requestAnalysis(analysisKey(tick.laterItem) + mode, tick.later, tick.laterItem)
        }

        val outSignature = analyzer.signature(outKey)
        val inSignature = analyzer.signature(inKey)
        // Mid-glide after a beatmix the deck runs at the matched tempo, not the user's.
        val userParameters = userParametersFor(tick.primary) ?: tick.primary.playbackParameters.settled()
        val effects = settings.djMode && settings.effects && deckSink?.invoke(tick.primary) != null
        // l'analisi può arrivare a pezzi: ogni volta che cambia si sceglie di nuovo
        val inputs = "${System.identityHashCode(outSignature)}|${System.identityHashCode(inSignature)}|${tick.durationMs / 1_000}|$effects|" +
            "${userParameters.speed}|${userParameters.pitch}"
        val settled = analyzer.isSettled(outKey) && analyzer.isSettled(inKey)
        if (inputs != decisionInputs && (settled || remaining <= DECIDE_BY_REMAINING_MS)) {
            decisionInputs = inputs
            val input = PlanInput(
                outgoing = current,
                incoming = next,
                outgoingDurationMs = tick.durationMs,
                incomingDurationMs = inSignature?.durationMs ?: next.durationMs ?: 0L,
                outgoingSignature = outSignature,
                incomingSignature = inSignature,
                settings = settings,
                userSpeed = userParameters.speed,
                userPitch = userParameters.pitch,
                effects = effects,
                lastMove = lastMove,
            )
            decision = TransitionPlanner.plan(input).also { logDecision(current, next, it) }
            cancelFx()
            wholePlan = decision as? MixPlan
            replans = 0
            planContext = PlanContext(input, current, next, tick.durationMs, outSignature, inSignature)
            cuedStandbyFor = null
        }
        // tornati indietro nel brano: di nuovo il passaggio scelto per tutto il brano
        wholePlan?.let { whole ->
            if (decision !== whole && tick.positionMs + BACK_MARGIN_MS < minOf(whole.startOutAtMs().toDouble(), whole.fx?.atMs ?: Double.MAX_VALUE)) {
                cancelFx()
                decision = whole
                replans = 0
                cuedStandbyFor = null
            }
        }
        (decision as? MixPlan)?.let { if (replanFrom(it, tick)) cuedStandbyFor = null }
        publishPlan()

        val plan = decision as? MixPlan ?: return
        val standby = tick.standby ?: return
        if (standby.currentMediaItem?.mediaId != nextItem.mediaId) return
        val startIn = plan.startInMs()
        // Cue the standby while it is still idle so it is buffered at the cue point, not at 0:00.
        if (cuedStandbyFor != pair && !standby.isPlaying) {
            if (abs(standby.currentPosition - startIn) > CUE_TOLERANCE_MS) standby.seekTo(startIn)
            cuedStandbyFor = pair
            // The outgoing deck's kicks are measured ahead of the mix; the
            // incoming one's during the silent lock-in.
            if (plan.beatLocked || plan.fx != null) {
                armedTaps = deckSink?.invoke(tick.primary)?.also { it.kicks.enabled = true; it.envelope.enabled = true }
            }
        }
        plan.fx?.let { prepareFx(it, plan, tick.positionMs, standby.playbackState == Player.STATE_READY) }
        if (transportPaused || !tick.primary.playWhenReady || standby.playbackState != Player.STATE_READY) return
        if (tick.positionMs < plan.startOutAtMs()) return
        val runPlan = if (tick.positionMs > plan.cueOutMs + LATE_START_TOLERANCE_MS) {
            latePlan(plan, tick.positionMs) ?: return
        } else {
            plan
        }
        // arrivati in ritardo si riparte dalla prossima battuta: bisogna aspettarla, non partire subito
        if (tick.positionMs < runPlan.startOutAtMs()) return
        // A beat-locked deck starts where the outgoing song actually is, not where the tick expected it.
        val from = if (runPlan.beatLocked) runPlan.incomingTimeFor(tick.positionMs).coerceAtLeast(0L) else runPlan.cueInMs
        start(tick.primary, standby, runPlan, from)
    }

    /**
     * Passa l'effetto al deck che esce qualche secondo prima (deve sentire il battito da ripetere), spostato di quanto
     * il suono vero è avanti o indietro rispetto alla posizione dichiarata. Se il brano dopo non è pronto non si fa:
     * finito l'effetto resterebbe il silenzio.
     */
    private fun prepareFx(fx: FxPlan, plan: MixPlan, positionMs: Long, nextReady: Boolean) {
        val taps = armedTaps ?: return
        val left = fx.atMs - positionMs
        if (armedFx != null) {
            if (!nextReady && left < FX_LAST_CALL_MS) {
                AppLog.w(TAG, "${plan.move.label}: il brano dopo non è pronto, niente effetto")
                cancelFx()
                decision = plan.plain()
            }
            return
        }
        if (left > FX_LEAD_MS) return
        if (!nextReady || left < FX_LAST_CALL_MS) {
            if (left < FX_LAST_CALL_MS) decision = plan.plain()
            return
        }
        armFx(taps, fx, plan)
    }

    private fun armFx(taps: DeckTaps, fx: FxPlan, plan: MixPlan) {
        val shift = planContext?.outgoingSignature?.outro?.envelope()?.let { envelope ->
            taps.envelope.latest()?.let { TimeShift.measure(envelope, it) }
        } ?: 0.0
        val real = fx.copy(atMs = fx.atMs + shift)
        armedFx = real
        taps.fx.schedule(real)
        // la rincorsa: i bassi se ne vanno mentre il rullo accelera
        if (fx.isRoll && plan.outFilter != null) {
            taps.eq.schedule(
                bass = null, treble = null,
                sweep = EqAutomation((real.atMs * 1000).toLong(), 1f, 0f, (real.lengthMs * 1000).toLong()), filter = plan.outFilter,
            )
        }
        AppLog.i(TAG, "${plan.move.label}: ${fx.kind} a ${real.atMs.toLong()} ms (suono spostato di ${"%.0f".format(shift)} ms)")
    }

    private fun cancelFx() {
        if (armedFx == null) return
        armedFx = null
        armedTaps?.run { fx.clear(); eq.restore() }
    }

    /** Lo stesso passaggio senza effetti: quello che esce si abbassa col volume. */
    private fun MixPlan.plain(): MixPlan = when (move) {
        MixMove.DROP -> copy(shape = MixShape.BASS_SWAP, fx = null, move = MixMove.BLEND, why = null)
        else -> copy(
            cueOutMs = (endOutMs - PLAIN_FADE_MS).coerceAtLeast(0L), overlapMs = PLAIN_FADE_MS, shape = MixShape.EQUAL_POWER,
            style = TransitionStyle.PERCEPTUAL_FADE, beatLocked = false, tempoRatio = 1f, pivot = 0.5f, bars = null,
            outFilter = null, inFilter = null, fx = null, move = MixMove.FADE, why = null,
        )
    }

    /**
     * Sonara: arrivati in ritardo ma con almeno 4 battute davanti, si resta a
     * tempo partendo dalla prossima battuta invece di ripiegare sulla dissolvenza.
     */
    private fun shorterBeatmix(plan: MixPlan, positionMs: Long): MixPlan? {
        // lo stacco non si accorcia: è già corto
        val grid = plan.outGrid?.takeIf { plan.beatLocked && plan.shape != MixShape.CUT } ?: return null
        val cueOut = grid.downbeatAtOrAfter(positionMs + LATE_LEAD_MS.toDouble())
        val bars = ((plan.endOutMs - cueOut) / grid.barMs + 0.05).toInt()
        if (bars < LATE_MIN_BARS) return null
        val overlap = bars * grid.barMs
        return plan.copy(
            cueOutMs = cueOut.toLong(),
            overlapMs = overlap.toLong(),
            bassSwapAtMs = plan.bassSwapAtMs?.let { (cueOut + bars / 2 * grid.barMs).toLong() },
            bars = bars,
            shape = if (plan.shape == MixShape.TAKEOVER) MixShape.BASS_SWAP else plan.shape,
            pivot = 0.5f,
            fx = null,
            move = MixMove.BLEND,
            why = null,
        )
    }

    /**
     * Ci si è spostati oltre l'inizio del passaggio (o il brano dopo è arrivato tardi): invece di accorciare quello
     * vecchio, che avrebbe le parti sfasate, se ne sceglie uno nuovo con quello che resta del brano.
     */
    private fun replanFrom(plan: MixPlan, tick: Tick): Boolean {
        // rullo e freno cominciano prima del passaggio: se non sono partiti in tempo, il punto è perso
        val missedFx = plan.fx?.let { armedFx == null && it.atMs <= plan.cueOutMs && tick.positionMs > it.atMs - FX_LAST_CALL_MS } == true
        if (replans >= MOST_REPLANS || !missedFx && tick.positionMs <= plan.startOutAtMs() + LATE_START_TOLERANCE_MS) return false
        val input = planContext?.input ?: return false
        replans++
        val from = tick.positionMs + REPLAN_LEAD_MS
        val next = TransitionPlanner.plan(input.copy(fromMs = from)) as? MixPlan ?: return false
        if (!next.beatLocked && next.fx == null && next.move != MixMove.SONG || next.startOutAtMs() < tick.positionMs + LATE_LEAD_MS) return false
        cancelFx()
        decision = next
        logDecision(input.outgoing, input.incoming, next)
        return true
    }

    /** The user landed inside or past the window (seek, late resolve): a short clean fade from here. */
    private fun latePlan(plan: MixPlan, positionMs: Long): MixPlan? {
        val left = plan.endOutMs - positionMs
        if (left < MIN_LATE_FADE_MS && plan.fx == null) return null
        // l'effetto era pensato per un altro punto
        cancelFx()
        shorterBeatmix(plan, positionMs)?.let {
            decision = it
            return it
        }
        val late = MixPlan(
            cueOutMs = positionMs,
            cueInMs = plan.cueInMs,
            overlapMs = minOf(left, LATE_FADE_MS).coerceAtLeast(MIN_LATE_FADE_MS / 2),
            shape = MixShape.EQUAL_POWER,
            style = TransitionStyle.PERCEPTUAL_FADE,
        )
        decision = late
        return late
    }

    private fun start(outgoing: ExoPlayer, incoming: ExoPlayer, plan: MixPlan, startIn: Long) {
        finishTempoGlide()
        val userParameters = outgoing.playbackParameters.settled()
        val outSink = deckSink?.invoke(outgoing)
        val inSink = deckSink?.invoke(incoming)
        // con l'eco il brano nuovo parte subito a pieno volume: partendo da zero si perderebbe il primo colpo
        incoming.volume = if (plan.startsAtOnce) baseVolume else 0f
        if (abs(incoming.currentPosition - startIn) > CUE_TOLERANCE_MS) incoming.seekTo(startIn)
        incoming.playbackParameters = if (plan.beatLocked) PlaybackParameters(plan.tempoRatio, 1f) else userParameters
        val swapAt = plan.bassSwapAtMs
        val rampUs = plan.bassSwapRampMs * 1000
        val swapInUs = swapAt?.let { plan.incomingTimeFor(it) * 1000 }
        // nel rullo il filtro è già partito con l'effetto
        if (plan.shape != MixShape.CUT && (swapAt != null || plan.outFilter != null)) {
            outSink?.eq?.schedule(
                bass = swapAt?.let { EqAutomation(it * 1000, 1f, 0f, rampUs) },
                treble = null,
                sweep = plan.sweepOut(),
                filter = plan.outFilter,
            )
        }
        if (swapInUs != null || plan.inFilter != null) {
            // The incoming song enters on its mids: highs open over the first
            // half, the bass arrives on the swap downbeat.
            val trebleOpens = plan.shape == MixShape.BASS_SWAP || plan.shape == MixShape.TAKEOVER
            inSink?.eq?.schedule(
                bass = swapInUs?.let { EqAutomation(it, 0f, 1f, (rampUs * plan.tempoRatio).toLong()) },
                treble = if (swapInUs != null && trebleOpens) {
                    EqAutomation(plan.cueInMs * 1000, 0f, 1f, (swapInUs - plan.cueInMs * 1000).coerceAtLeast(1L))
                } else {
                    null
                },
                sweep = plan.sweepIn(),
                filter = plan.inFilter,
            )
        }
        if (plan.beatLocked) {
            for (taps in listOfNotNull(outSink, inSink)) {
                taps.kicks.enabled = true
                taps.envelope.enabled = true
            }
        }
        outSink?.level?.enabled = true
        inSink?.level?.enabled = true
        outSink?.limiter?.enabled = true
        inSink?.limiter?.enabled = true
        incoming.play()
        val started = Session(
            outgoing, incoming, plan, userParameters,
            outSink, inSink,
            SystemClock.elapsedRealtime(),
            planContext?.outgoingSignature?.outro?.envelope(),
            planContext?.incomingSignature?.intro?.envelope(),
        )
        session = started
        _telemetry.update {
            it.copy(
                phase = BlendPhase.BLENDING,
                blendProgress = 0f,
                view = mixView(plan),
            )
        }
        Log.i(TAG, "Blend start: ${describe(plan)} incomingAt=${startIn}ms")
        started.job = scope.launch { run(started) }
    }

    private suspend fun run(active: Session) {
        val lock = if (active.plan.beatLocked) PhaseLock(active) else null
        val level = LevelGuide(active.outgoingTaps?.level, active.incomingTaps?.level, active.plan.beatLocked)
        while (scope.isActive) {
            delay(TICK_MS)
            if (transportPaused) {
                lock?.reset()
                continue
            }
            val outgoing = active.outgoing
            val incoming = active.incoming
            val elapsed = SystemClock.elapsedRealtime() - active.startedAtMs
            val outgoingDone = outgoing.playbackState == Player.STATE_ENDED || outgoing.playerError != null
            if (incoming.playerError != null) {
                Log.w(TAG, "Incoming deck failed mid-blend", incoming.playerError)
                endTransition()
                return
            }
            val inPos = incoming.currentPosition
            // Progress follows the incoming deck's own clock: if it stalls
            // buffering, the blend waits instead of fading into silence.
            val progress = ((inPos - active.plan.cueInMs).toFloat() /
                (active.plan.overlapMs * active.plan.tempoRatio)).coerceIn(0f, 1f)
            lock?.update(outgoing, incoming, progress)
            // l'effetto del drop arriva a passaggio cominciato da un pezzo
            val fx = active.plan.fx
            if (fx != null && armedFx == null && active.outgoingTaps != null && fx.atMs - outgoing.currentPosition <= FX_LEAD_MS) {
                armFx(active.outgoingTaps, fx, active.plan)
            }
            val shape = active.plan.shape
            // un giro prima, se no il primo colpo dopo lo stacco comincia tagliato
            val ahead = if (shape == MixShape.CUT) CUT_AHEAD_MS / active.plan.overlapMs else 0f
            val (outCurve, curveIn) = MixCurve.gains(progress + ahead, shape, active.plan.pivot)
            // chi esce lo chiude il suo effetto; se per qualche motivo non c'è, lo chiude il volume
            val outGain = if (fx != null && armedFx == null && progress >= active.plan.pivot) 0f else outCurve
            // allo stacco il brano nuovo deve esserci comunque
            val inGain = curveIn * (if (shape == MixShape.CUT) 1f else lock?.audible() ?: 1f)
            val steady = shape == MixShape.CUT || shape == MixShape.TAKEOVER || shape == MixShape.UNDER
            val trim = if (steady) 1f else level.correction(progress, if (outgoingDone) 0f else outGain, inGain)
            // Due brani moderni a 0 dBFS sommati superano il fondo scala e il mixer di Android taglia i picchi
            // (bassi e batteria distorti): a metà passaggio si lascia spazio, come il margine di un mixer DJ.
            val headroom = if (shape == MixShape.HOLD_OUTGOING || shape == MixShape.CUT) 1f
                else 1f - HEADROOM_DIP * sin(progress * PI.toFloat())
            outgoing.volume = if (outgoingDone) 0f else (outGain * trim * headroom * baseVolume).coerceAtMost(1f)
            incoming.volume = (inGain * trim * headroom * baseVolume).coerceAtMost(1f)
            // il tetto di ogni deck lascia spazio alla somma: tetto x (vol. uscente + vol. entrante) <= 1
            val ceiling = (1f / (outgoing.volume + incoming.volume).coerceAtLeast(1f)).coerceIn(0.4f, 1f)
            active.outgoingTaps?.limiter?.ceiling = ceiling
            active.incomingTaps?.limiter?.ceiling = ceiling
            _telemetry.update { it.copy(blendProgress = progress) }
            if (!active.handedOver && (progress >= MixCurve.handOverPoint(shape, active.plan.pivot) || outgoingDone)) {
                handOver(active)
            }
            // A deck that never starts must not hold the queue forever.
            val overdue = elapsed > active.plan.overlapMs / active.plan.tempoRatio + LOCK_LEAD_MS + WATCHDOG_SLACK_MS
            if (progress >= 1f || overdue) break
        }
        complete(active)
    }

    private fun handOver(active: Session) {
        active.handedOver = true
        AppLog.i(TAG, "Cambio fatto: chi esce a ${active.outgoing.currentPosition} ms (previsto ${(active.plan.cueOutMs + active.plan.pivot * active.plan.overlapMs).toLong()}), chi entra a ${active.incoming.currentPosition} ms")
        lastMove = active.plan.move
        swapping = true
        try {
            onPerformDeckSwap?.invoke(active.outgoing, active.incoming)
        } catch (error: Exception) {
            Log.e(TAG, "Deck hand-over failed", error)
        } finally {
            swapping = false
        }
    }

    private fun complete(active: Session) {
        if (session !== active) return
        if (!active.handedOver) handOver(active)
        session = null
        stopKickTaps(active)
        silence(active.outgoing)
        active.incoming.volume = baseVolume
        active.outgoingTaps?.eq?.clear()
        active.incomingTaps?.eq?.restore()
        if (active.plan.beatLocked) glideTempo(active.incoming, active.userParameters)
        runCatching { onTransitionComplete?.invoke() }
        Log.i(TAG, "Blend complete")
        resetPlan(keepTelemetry = true)
        _telemetry.update { it.copy(phase = BlendPhase.MIX_COMPLETED, blendProgress = 1f) }
        scope.launch {
            delay(COMPLETED_BADGE_MS)
            if (session == null && _telemetry.value.phase == BlendPhase.MIX_COMPLETED) {
                _telemetry.value = DeckBlendTelemetry.IDLE
            }
        }
    }

    /**
     * Ends whatever AutoMix is doing, right now. Called for every
     * interruption (seek, skip, queue edit, speed, Cast, errors, release): a
     * blend past its hand-over is committed to the new song, one before it is
     * reverted to the old song at full level.
     */
    fun endTransition() {
        // The hand-over itself replays MusicPlayer's transition callbacks.
        if (swapping) return
        finishTempoGlide()
        val active = session
        if (active == null) {
            resetPlan()
            return
        }
        session = null
        active.job?.cancel()
        stopKickTaps(active)
        if (active.handedOver) {
            silence(active.outgoing)
            active.incoming.volume = baseVolume
            if (active.plan.beatLocked) runCatching { active.incoming.playbackParameters = active.userParameters }
            active.outgoingTaps?.eq?.clear()
            active.incomingTaps?.eq?.restore()
            runCatching { onTransitionComplete?.invoke() }
            Log.i(TAG, "Blend interrupted after hand-over: committed")
        } else {
            silence(active.incoming)
            runCatching { active.incoming.playbackParameters = active.userParameters }
            active.outgoing.volume = baseVolume
            active.incomingTaps?.eq?.clear()
            active.outgoingTaps?.eq?.restore()
            Log.i(TAG, "Blend interrupted before hand-over: reverted")
        }
        resetPlan()
    }

    private fun stopKickTaps(active: Session) {
        for (taps in listOfNotNull(active.outgoingTaps, active.incomingTaps)) {
            taps.kicks.enabled = false
            taps.envelope.enabled = false
            taps.fx.clear()
            taps.level.enabled = false
            taps.limiter.enabled = false
        }
    }

    private fun silence(deck: ExoPlayer) {
        runCatching {
            deck.volume = 0f
            deck.pause()
        }
    }

    /** Eases the incoming deck from the matched tempo back to the user's speed, too slowly to hear. */
    private fun glideTempo(deck: ExoPlayer, target: PlaybackParameters) {
        val from = deck.playbackParameters.speed
        if (abs(from - target.speed) < 0.001f) {
            runCatching { deck.playbackParameters = target }
            return
        }
        tempoOwned = deck to target
        // Sonara: si torna alla velocità originale piano piano (3 s ogni 1% in modalità DJ, dove gli scarti arrivano
        // al 20%, 2 s altrimenti), solo mentre suona: in 4 secondi fissi un 6% si sentiva.
        val msPerPercent = if (settings.djMode) DJ_GLIDE_MS_PER_PERCENT else GLIDE_MS_PER_PERCENT
        val steps = (abs(from - target.speed) * 100f * msPerPercent / GLIDE_STEP_MS).toInt().coerceAtLeast(GLIDE_STEPS)
        tempoRestore = scope.launch {
            var step = 0
            while (step < steps) {
                delay(GLIDE_STEP_MS)
                if (!deck.isPlaying) continue
                step++
                val speed = from + (target.speed - from) * step / steps
                runCatching { deck.playbackParameters = PlaybackParameters(speed, target.pitch) }
            }
            tempoOwned = null
        }
    }

    private fun finishTempoGlide() {
        val owned = tempoOwned ?: return
        tempoRestore?.cancel()
        tempoOwned = null
        runCatching { owned.first.playbackParameters = owned.second }
    }

    private fun requestAnalysis(key: String, track: PlayableTrack, item: MediaItem) {
        if (analyzer.isSettled(key)) return
        val input = analysisInput?.invoke(item) ?: return
        val window = if (key.endsWith("#djbt")) AcousticSignatureExtractor.djWindowMs(track.title, track.durationMs) else AcousticSignatureExtractor.WINDOW_MS
        analyzer.request(key, track, input, window)
    }

    private fun publishPlan() {
        _telemetry.value = when (val current = decision) {
            null -> DeckBlendTelemetry(phase = BlendPhase.PRE_ANALYZING)
            is MixBypass -> DeckBlendTelemetry.IDLE
            is MixPlan -> DeckBlendTelemetry(phase = BlendPhase.ARMED, view = mixView(current))
        }
    }

    private fun resetPlan(keepTelemetry: Boolean = false) {
        if (session == null) cancelFx()
        armedTaps?.run { kicks.enabled = false; envelope.enabled = false }
        armedTaps = null
        pairKey = null
        decision = null
        decisionInputs = null
        cuedStandbyFor = null
        planContext = null
        wholePlan = null
        replans = 0
        if (!keepTelemetry && _telemetry.value.phase != BlendPhase.MIX_COMPLETED) {
            _telemetry.value = DeckBlendTelemetry.IDLE
        }
    }

    /** The planned mix as the UI draws it; decks without analysis simply have no waveform. */
    private fun mixView(plan: MixPlan): MixView? {
        val context = planContext ?: return null
        val outro = context.outgoingSignature?.outro
        val intro = context.incomingSignature?.intro
        fun deck(track: PlayableTrack, durationMs: Long, window: WindowAnalysis?, parts: List<MixPart>) = MixDeckView(
            title = track.title,
            artist = track.artist,
            artworkUrl = track.artworkUrl,
            durationMs = durationMs,
            bpm = window?.grid?.takeIf { it.confidence >= BPM_DISPLAY_CONFIDENCE }?.bpm,
            camelotKey = window?.camelotKey?.takeIf { window.keyConfidence >= KEY_DISPLAY_CONFIDENCE },
            bandsStartMs = window?.startMs ?: 0L,
            bands = window?.bands.orEmpty(),
            parts = parts,
        )
        return MixView(
            outgoing = deck(context.outgoing, context.outgoingDurationMs, outro, context.outgoingParts),
            incoming = deck(
                context.incoming,
                context.incomingSignature?.durationMs ?: context.incoming.durationMs ?: 0L,
                intro,
                context.incomingParts,
            ),
            cueOutMs = plan.cueOutMs,
            cueInMs = plan.cueInMs,
            overlapMs = plan.overlapMs,
            tempoRatio = plan.tempoRatio,
            shape = plan.shape,
            bassSwapAtMs = plan.bassSwapAtMs,
            bassSwapRampMs = plan.bassSwapRampMs,
            downbeatMs = plan.outGrid?.downbeatMs,
            barMs = plan.outGrid?.barMs,
            bars = plan.bars,
            style = plan.style,
            keyPair = plan.keyPair,
            move = plan.move,
            pivot = plan.pivot,
            note = listOfNotNull(
                plan.why?.replaceFirstChar { it.uppercase() }
                    ?: if (plan.beatLocked) null else noBeatmixReason(context.outgoingSignature, context.incomingSignature),
                plan.outFilter?.let { "Filtro DJ in uscita: ${it.label}" },
                plan.inFilter?.let { "Filtro DJ in entrata: ${it.label}" },
            ).joinToString("\n").ifEmpty { null },
        )
    }

    /** Perché il passaggio non è a tempo, da mostrare nel popup. */
    private fun noBeatmixReason(outSignature: AcousticSignature?, inSignature: AcousticSignature?): String {
        if (outSignature == null || inSignature == null) {
            val which = if (inSignature == null) "in entrata" else "in uscita"
            return "Non a tempo: analisi del brano $which non finita o non riuscita"
        }
        val outro = outSignature.outro
        val intro = inSignature.intro
        val out = (outro?.grid?.confidence ?: 0f) >= BPM_DISPLAY_CONFIDENCE
        val incoming = (intro?.grid?.confidence ?: 0f) >= BPM_DISPLAY_CONFIDENCE
        return when {
            !out && !incoming -> "Non a tempo: BPM non riconosciuti"
            !out -> "Non a tempo: BPM del brano in uscita non riconosciuti"
            !incoming -> "Non a tempo: BPM del brano in entrata non riconosciuti"
            else -> "Non a tempo: BPM troppo diversi o voci sovrapposte"
        }
    }

    private fun logDecision(outgoing: PlayableTrack, incoming: PlayableTrack, decision: MixDecision) {
        val detail = when (decision) {
            is MixBypass -> "bypass (${decision.reason})"
            is MixPlan -> describe(decision)
        }
        AppLog.i(TAG, "Plan '${outgoing.title}' -> '${incoming.title}': $detail")
    }

    private fun describe(plan: MixPlan) =
        "[${plan.move.label}${plan.why?.let { ": $it" } ?: ""}] ${plan.style} ${plan.shape} out=${plan.cueOutMs}ms in=${plan.cueInMs}ms len=${plan.overlapMs}ms " +
            "tempo=${plan.tempoRatio} bpm=${plan.bpm} keys=${plan.keyPair} bassSwap=${plan.bassSwapAtMs} " +
            "vocalSafe=${plan.vocalSafe} bars=${plan.bars} filtro=${plan.outFilter?.label} / ${plan.inFilter?.label}"

    /**
     * Keeps the summed level on a straight line from the outgoing song's own
     * level to the incoming one's, so a quiet intro under a loud outro neither
     * dips nor bumps. Each deck's level is measured live after its EQ and
     * before its volume; the gain curve's prediction (uncorrelated decks) is
     * corrected by at most -3/+2.5 dB, smoothed, and faded out at both ends.
     */
    private class LevelGuide(private val outgoing: LevelMeter?, private val incoming: LevelMeter?, private val beatLocked: Boolean) {
        private var smoothed = 1f

        fun correction(progress: Float, outGain: Float, inGain: Float): Float {
            val outPower = outgoing?.power ?: 0.0
            val inPower = incoming?.power ?: 0.0
            val wanted = if (outPower < MIN_POWER || inPower < MIN_POWER) {
                1f
            } else {
                // Due brani a tempo sommano casse e bassi in fase: l'ampiezza si somma (fino a +6 dB), non la potenza.
                val coherence = if (beatLocked) COHERENCE_LOCKED else COHERENCE_FREE
                val predicted = outGain * outGain * outPower + inGain * inGain * inPower +
                    2 * coherence * outGain * inGain * sqrt(outPower * inPower)
                val target = (1 - progress) * outPower + progress * inPower
                val raw = sqrt(target / predicted.coerceAtLeast(MIN_POWER)).toFloat().coerceIn(MIN_TRIM, MAX_TRIM)
                val edge = (minOf(progress, 1 - progress) / EDGE_PROGRESS).coerceIn(0f, 1f)
                val taper = sin(edge * PI.toFloat() / 2).let { it * it }
                1f + (raw - 1f) * taper
            }
            smoothed += (wanted - smoothed) * SMOOTHING
            return smoothed
        }

        private companion object {
            const val MIN_POWER = 1e-7
            const val MIN_TRIM = 0.5f
            const val COHERENCE_LOCKED = 0.85
            const val COHERENCE_FREE = 0.25
            const val MAX_TRIM = 1.334f
            const val EDGE_PROGRESS = 0.08f
            const val SMOOTHING = 0.15f
        }
    }

    /**
     * Collega [BeatSync] ai due lettori: misura l'errore, applica salti e velocità. Le griglie valgono nel tempo
     * dell'analisi; [TimeShift] misura di quanto il suono di ogni lettore se ne discosta.
     */
    private inner class PhaseLock(private val active: Session) {
        private val plan = active.plan
        private val inTaps = active.incomingTaps
        private val outTaps = active.outgoingTaps
        private val sync = BeatSync(plan.inGrid?.beatMs ?: 500.0, plan.tempoRatio.toDouble(), plan.overlapMs.toDouble(), seekLatencyMs)
        private val inShift = TimeShift.Meter(active.incomingEnvelope)
        private val outShift = TimeShift.Meter(active.outgoingEnvelope)
        private var lastSpeed = plan.tempoRatio
        private var correctionMs = 0.0
        private var measuredAt = 0L
        private var lastLogMs = 0L

        fun reset() = sync.reset()

        /** Volume del brano in entrata finché non è a tempo. */
        fun audible(): Float = sync.audible(SystemClock.elapsedRealtime())

        fun update(outgoing: ExoPlayer, incoming: ExoPlayer, progress: Float) {
            // dopo lo stacco chi usciva tace: non c'è più niente da seguire
            if (progress >= if (plan.shape == MixShape.CUT) plan.pivot else RELEASE_PROGRESS) {
                setSpeed(incoming, plan.tempoRatio)
                return
            }
            val now = SystemClock.elapsedRealtime()
            if (now - measuredAt >= MEASURE_EVERY_MS) {
                measuredAt = now
                inShift.update(inTaps?.envelope?.latest())
                outShift.update(outTaps?.envelope?.latest())
            }
            val inMs = inShift.ms
            val outMs = outShift.ms
            if (inMs != null && outMs != null) correctionMs = inMs - outMs * plan.tempoRatio
            val playing = incoming.isPlaying && outgoing.isPlaying
            val raw = incoming.currentPosition - plan.incomingTimeFor(outgoing.currentPosition) - correctionMs
            val wasOpen = sync.open
            val step = sync.step(now, raw, playing, progress, inMs != null && outMs != null)
            step.seekByMs?.let {
                AppLog.i(TAG, "Sync: salto ${ms(it)} (${sync.seeks}, muto), errore=${ms(sync.errorMs)}")
                inShift.clear()
                incoming.seekTo((incoming.currentPosition + it).toLong().coerceAtLeast(0L))
            }
            if (sync.open && !wasOpen) {
                seekLatencyMs = sync.learnedLatencyMs
                AppLog.i(TAG, "Sync: si sente, errore=${ms(sync.errorMs)} dopo ${sync.seeks} salti, suono spostato in=${ms(inMs)} out=${ms(outMs)}")
            }
            setSpeed(incoming, step.speed.toFloat())
            if (now - lastLogMs > 2_000L) {
                lastLogMs = now
                AppLog.i(
                    TAG,
                    "Sync: errore=${ms(sync.errorMs)} spostamento in=${ms(inMs)} out=${ms(outMs)} velocità=${"%.4f".format(lastSpeed)} " +
                        "avanzamento=${(progress * 100).toInt()}% casse in=${ms(kick(inTaps, plan.inGrid, inMs))} out=${ms(kick(outTaps, plan.outGrid, outMs))}",
                )
            }
        }

        private fun ms(v: Double?): String = if (v == null) "?" else "%.0fms".format(v)

        /** Solo per il log: distanza dalla griglia delle casse che si sentono, tolto lo spostamento del lettore. */
        private fun kick(taps: DeckTaps?, grid: BeatGrid?, shift: Double?): Double? {
            val offset = grid?.let { KickTiming.offsetMs(taps?.kicks?.onsetsSince(0L), it) } ?: return null
            return KickTiming.wrap(offset - (shift ?: 0.0), grid.beatMs)
        }

        private fun setSpeed(incoming: ExoPlayer, speed: Float) {
            if (abs(speed - lastSpeed) < MIN_SPEED_STEP) return
            lastSpeed = speed
            runCatching { incoming.playbackParameters = PlaybackParameters(speed, 1f) }
        }
    }

    /**
     * L'uscita audio può restituire 1,00002 dove si era chiesto 1: non è una velocità scelta da chi ascolta, e
     * trattarla così toglieva il sync al passaggio seguente.
     */
    private fun PlaybackParameters.settled(): PlaybackParameters =
        if (abs(speed - 1f) < 0.01f && abs(pitch - 1f) < 0.01f) PlaybackParameters.DEFAULT else this

    /** Ritardo dei salti misurato nell'ultimo passaggio. */
    private var seekLatencyMs = BeatSync.DEFAULT_SEEK_LATENCY_MS

    companion object {
        private const val TAG = "AutoMix"
        private const val RELEASE_PROGRESS = 0.97f
        private const val MEASURE_EVERY_MS = 500L
        private const val MIN_SPEED_STEP = 0.001f
        private const val TICK_MS = 20L
        /** This close to the end analysis starts at once. */
        private const val LOOK_AHEAD_MS = 90_000L
        /** Pending analysis gives way to a safe plan once the song is this close to its end. */
        private const val DECIDE_BY_REMAINING_MS = 35_000L
        /** Beat-locked mixes start the silent incoming deck early to settle the lock. */
        private const val LOCK_LEAD_MS = 3_000L
        /** Quanto si abbassa la somma dei due brani a metà passaggio (0,35 ≈ -3,7 dB). */
        private const val HEADROOM_DIP = 0.15f
        private const val ANALYSIS_DELAY_MS = 500L
        private const val FINE_TICK_LEAD_MS = 3_000L
        private const val CUE_TOLERANCE_MS = 40L
        private const val LATE_START_TOLERANCE_MS = 1_000L
        private const val MIN_LATE_FADE_MS = 2_000L
        private const val LATE_FADE_MS = 6_000L
        private const val LATE_LEAD_MS = 1_500L
        private const val LATE_MIN_BARS = 4
        /** Tempo per portare il brano dopo nel punto nuovo e caricarlo. */
        private const val REPLAN_LEAD_MS = 4_000L
        private const val BACK_MARGIN_MS = 3_000L
        private const val MOST_REPLANS = 4
        /** Quanto ci mette un deck già pronto a farsi sentire. */
        private const val START_LATENCY_MS = 60L
        private const val CUT_AHEAD_MS = 25f
        /** L'effetto si prepara qualche secondo prima; sotto l'ultimo istante utile l'audio è già nel buffer dell'uscita. */
        private const val FX_LEAD_MS = 9_000.0
        private const val FX_LAST_CALL_MS = 1_500.0
        private const val PLAIN_FADE_MS = 4_000L
        private const val WATCHDOG_SLACK_MS = 20_000L
        private const val COMPLETED_BADGE_MS = 1_500L
        private const val GLIDE_STEPS = 40
        private const val GLIDE_STEP_MS = 100L
        private const val DJ_GLIDE_MS_PER_PERCENT = 3_000f
        private const val GLIDE_MS_PER_PERCENT = 2_000f
        private const val BPM_DISPLAY_CONFIDENCE = 0.6f
        private const val KEY_DISPLAY_CONFIDENCE = 0.5f
    }
}
