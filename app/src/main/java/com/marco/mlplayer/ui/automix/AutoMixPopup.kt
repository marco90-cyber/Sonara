// SPDX-License-Identifier: GPL-3.0-or-later
// Copiato da LastWave (github.com/Clash-Projects/LastWave-native, commit fcba20c), adattato a Sonara.
package com.marco.mlplayer.ui.automix

import android.os.SystemClock
import com.marco.mlplayer.audio.AudioEngine
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.marco.mlplayer.automix.api.BlendPhase
import com.marco.mlplayer.automix.api.DeckBlendTelemetry
import com.marco.mlplayer.automix.api.MixView
import com.marco.mlplayer.automix.api.TransitionStyle
import kotlinx.coroutines.delay

private const val POST_ROLL_MS = 3_000L

/** Posizione del brano, per sapere quando si può aprire il popup. */
internal data class PlayProgress(val positionMs: Long, val durationMs: Long)

internal fun autoMixIdentity(id: String?, title: String, artist: String) = "$id\u0000$title\u0000$artist"

@Stable
internal class AutoMixPopupState {
    var isOpen by mutableStateOf(false)
        private set
    var badgeBounds by mutableStateOf(Rect.Zero)
    var completedTelemetry by mutableStateOf<DeckBlendTelemetry?>(null)
    var completedTrack by mutableStateOf<String?>(null)
    var completedAtMs by mutableLongStateOf(0L)
    var observedCompletion by mutableStateOf<MixView?>(null)

    fun shownTelemetry(live: DeckBlendTelemetry, trackKey: String): DeckBlendTelemetry {
        val completed = completedTelemetry
        return if (completed != null && completedTrack == trackKey &&
            live.phase != BlendPhase.BLENDING &&
            SystemClock.uptimeMillis() - completedAtMs < POST_ROLL_MS
        ) completed else live
    }

    fun canOpen(live: DeckBlendTelemetry, progress: PlayProgress, trackKey: String): Boolean {
        val shown = shownTelemetry(live, trackKey)
        val view = shown.view ?: return false
        return when (shown.phase) {
            BlendPhase.ARMED, BlendPhase.PRE_ANALYZING -> {
                val duration = progress.durationMs.takeIf { it > 0L } ?: view.outgoing.durationMs
                duration > 0L && duration - progress.positionMs in 0L..25_000L
            }
            BlendPhase.BLENDING -> {
                val outgoingPosition = view.cueOutMs + shown.clampedProgress * view.overlapMs.toDouble()
                view.outgoing.durationMs - outgoingPosition.toLong() in 0L..25_000L
            }
            BlendPhase.MIX_COMPLETED -> shown === completedTelemetry ||
                (observedCompletion != view && trackKey.endsWith("\u0000${view.incoming.title}\u0000${view.incoming.artist}"))
            BlendPhase.IDLE -> false
        }
    }

    fun open(live: DeckBlendTelemetry, progress: PlayProgress, trackKey: String): Boolean {
        if (!canOpen(live, progress, trackKey)) return false
        isOpen = true
        return true
    }

    fun dismiss() { isOpen = false }

    fun clearCompleted() {
        completedTelemetry = null
        completedTrack = null
        completedAtMs = 0L
    }
}

@Composable
internal fun AutoMixPopupHost(
    ui: AutoMixPopupState,
    telemetry: DeckBlendTelemetry,
    progress: PlayProgress,
    trackKey: String,
    engine: AudioEngine,
) {
    LaunchedEffect(telemetry.phase, telemetry.view, trackKey) {
        if (telemetry.phase == BlendPhase.BLENDING) {
            ui.observedCompletion = null
            ui.clearCompleted()
        }
        if (ui.completedTrack != null && ui.completedTrack != trackKey) ui.clearCompleted()
        if (telemetry.phase == BlendPhase.MIX_COMPLETED && telemetry.view != null &&
            ui.observedCompletion != telemetry.view &&
            trackKey.endsWith("\u0000${telemetry.view.incoming.title}\u0000${telemetry.view.incoming.artist}")
        ) {
            // Playback discards its completed view after 1.5 s; the UI keeps its own post-roll.
            val view = telemetry.view
            val incomingEnd = view.cueInMs + (view.overlapMs * view.tempoRatio).toLong()
            val elapsed = (progress.positionMs - incomingEnd).coerceIn(0L, POST_ROLL_MS)
            ui.observedCompletion = view
            ui.completedTelemetry = telemetry
            ui.completedTrack = trackKey
            ui.completedAtMs = SystemClock.uptimeMillis() - elapsed
        }
    }
    LaunchedEffect(ui.completedAtMs) {
        if (ui.completedAtMs > 0L) {
            delay((POST_ROLL_MS - (SystemClock.uptimeMillis() - ui.completedAtMs)).coerceAtLeast(0L))
            ui.clearCompleted()
            ui.dismiss()
        }
    }
    val available = ui.canOpen(telemetry, progress, trackKey)
    LaunchedEffect(available) {
        if (!available) ui.dismiss()
    }

    val shown = ui.shownTelemetry(telemetry, trackKey)
    val preview = shown.view?.let { rememberAutoMixWaveforms(it, engine) }
    var lastShown by remember { mutableStateOf<DeckBlendTelemetry?>(null) }
    var lastPreview by remember { mutableStateOf<AutoMixWaveformPreview?>(null) }
    var lastCompletedAtMs by remember { mutableLongStateOf(0L) }
    LaunchedEffect(shown, preview, ui.isOpen, ui.completedAtMs) {
        if (ui.isOpen && shown.view != null) {
            lastShown = shown
            lastPreview = preview
            lastCompletedAtMs = ui.completedAtMs
        }
    }
    val transition = updateTransition(ui.isOpen && available, label = "AutoMixPopup")
    val expansion by transition.animateFloat(
        transitionSpec = {
            if (targetState) spring(0.85f, Spring.StiffnessMediumLow) else spring(0.8f, 650f)
        },
        label = "badgeExpansion",
    ) { if (it) 1f else 0f }
    val opacity by transition.animateFloat(
        transitionSpec = { spring(Spring.DampingRatioNoBouncy, 700f) },
        label = "popupOpacity",
    ) { if (it) 1f else 0f }
    if (!transition.currentState && !transition.targetState && !transition.isRunning) return
    val activeShown = shown.takeIf { it.view != null && available && ui.isOpen }
    val presented = activeShown ?: lastShown ?: return
    val presentedPreview = (if (activeShown != null) preview else lastPreview) ?: return
    val presentedCompletedAtMs = if (activeShown != null) ui.completedAtMs else lastCompletedAtMs

    Popup(
        popupPositionProvider = remember {
            object : PopupPositionProvider {
                override fun calculatePosition(
                    anchorBounds: IntRect,
                    windowSize: IntSize,
                    layoutDirection: LayoutDirection,
                    popupContentSize: IntSize,
                ) = IntOffset.Zero
            }
        },
        onDismissRequest = ui::dismiss,
        properties = PopupProperties(focusable = true, clippingEnabled = false, usePlatformDefaultWidth = false),
    ) {
        Box(
            Modifier.fillMaxSize()
                .background(Color.Black.copy(alpha = 0.64f * opacity.coerceIn(0f, 1f)))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = ui::dismiss,
                ),
            contentAlignment = Alignment.Center,
        ) {
            BoxWithConstraints(
                Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(16.dp),
                contentAlignment = Alignment.Center,
            ) {
                var panelBounds by remember { mutableStateOf(Rect.Zero) }
                Box(
                    Modifier.width(minOf(maxWidth, 560.dp)).height(minOf(maxHeight, 520.dp))
                        .onGloballyPositioned {
                            panelBounds = Rect(it.positionOnScreen(), Size(it.size.width.toFloat(), it.size.height.toFloat()))
                        },
                ) {
                    Surface(
                        modifier = Modifier.fillMaxSize()
                            .graphicsLayer {
                                val origin = ui.badgeBounds.takeUnless { it.isEmpty } ?: panelBounds
                                val scale = 0.86f + 0.14f * expansion
                                scaleX = scale
                                scaleY = scale
                                translationX = (origin.center.x - panelBounds.center.x) * (1f - expansion)
                                translationY = (origin.center.y - panelBounds.center.y) * (1f - expansion)
                                alpha = if (panelBounds.isEmpty) 0f else opacity.coerceIn(0f, 1f)
                            }
                            .drawWithContent {
                                val p = expansion.coerceIn(0f, 1f)
                                val scale = (0.86f + 0.14f * expansion).coerceAtLeast(0.01f)
                                val badge = ui.badgeBounds.takeUnless { it.isEmpty } ?: panelBounds
                                val startWidth = (badge.width / scale).coerceIn(0f, size.width)
                                val startHeight = (badge.height / scale).coerceIn(0f, size.height)
                                val width = startWidth + (size.width - startWidth) * p
                                val height = startHeight + (size.height - startHeight) * p
                                val startCorner = (badge.height / (2f * scale)).coerceAtMost(minOf(startWidth, startHeight) / 2f)
                                val corner = (startCorner + (24.dp.toPx() - startCorner) * p)
                                    .coerceIn(0f, minOf(width, height) / 2f)
                                val rect = Rect((size.width - width) / 2f, (size.height - height) / 2f,
                                    (size.width + width) / 2f, (size.height + height) / 2f)
                                val mask = Path().apply { addRoundRect(RoundRect(rect, CornerRadius(corner, corner))) }
                                clipPath(mask) { this@drawWithContent.drawContent() }
                            }
                            .pointerInput(Unit) { detectTapGestures { } }
                            .semantics { paneTitle = "AutoMix" },
                        shape = RoundedCornerShape(24.dp),
                        color = StudioSurface,
                    ) {
                        Column {
                            Row(
                                Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    "AUTOMIX",
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Black,
                                        letterSpacing = 1.8.sp,
                                        shadow = Shadow(StudioContent.copy(alpha = 0.55f), Offset.Zero, 18f),
                                    ),
                                    color = StudioContent,
                                )
                                Spacer(Modifier.weight(1f))
                                IconButton(onClick = ui::dismiss) {
                                    Icon(
                                        Icons.Rounded.Close,
                                        contentDescription = "Chiudi AutoMix",
                                        tint = StudioContent.copy(alpha = 0.7f),
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                            AutoMixPopupContent(
                                telemetry = presented,
                                preview = presentedPreview,
                                progress = progress,
                                completedAtMs = presentedCompletedAtMs,
                                modifier = Modifier.weight(1f).fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AutoMixPopupContent(
    telemetry: DeckBlendTelemetry,
    preview: AutoMixWaveformPreview,
    progress: PlayProgress,
    completedAtMs: Long,
    modifier: Modifier,
) {
    val view = preview.view
    var nowMs by remember { mutableLongStateOf(SystemClock.uptimeMillis()) }
    LaunchedEffect(completedAtMs) {
        if (telemetry.phase == BlendPhase.MIX_COMPLETED && completedAtMs > 0L) {
            // The head is clamped at POST_ROLL_MS: ticking past it redrew every vsync for nothing.
            while (nowMs - completedAtMs < POST_ROLL_MS) {
                withFrameNanos { nowMs = SystemClock.uptimeMillis() }
            }
        }
    }
    val head = when (telemetry.phase) {
        BlendPhase.BLENDING -> view.cueOutMs + telemetry.clampedProgress * view.overlapMs.toDouble()
        BlendPhase.MIX_COMPLETED -> view.cueOutMs + view.overlapMs +
            (if (completedAtMs > 0L) (nowMs - completedAtMs).coerceIn(0L, POST_ROLL_MS) else 0L).toDouble()
        else -> progress.positionMs.toDouble()
    }
    val kind = when (view.style) {
        TransitionStyle.HARMONIC_BEATMIX -> "A tempo"
        TransitionStyle.SPECTRAL_SWEEP -> "Scambio di bassi"
        TransitionStyle.PERCEPTUAL_FADE -> "Dissolvenza morbida"
    }
    val seconds = ((view.cueOutMs - progress.positionMs) / 1_000L).coerceAtLeast(0L)
    val status = when (telemetry.phase) {
        BlendPhase.BLENDING -> "In diretta \u2022 $kind"
        BlendPhase.MIX_COMPLETED -> "Mix completato"
        else -> "$kind tra ${seconds / 60}:${"%02d".format(seconds % 60)}"
    }
    AutoMixDeckView(
        view = view,
        playheadMs = head,
        modifier = modifier,
        status = status,
        outgoingStatus = preview.outgoingStatus,
        incomingStatus = preview.incomingStatus,
    )
}
