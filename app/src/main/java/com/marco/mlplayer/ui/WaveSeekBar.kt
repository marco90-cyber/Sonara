package com.marco.mlplayer.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp

/**
 * Barra di avanzamento con la forma d'onda del brano ([bars] 0..1): si tocca o si trascina per spostarsi.
 * Dove il brano non è ancora stato letto le barre sono puntini.
 */
@Composable
fun WaveSeekBar(
    bars: FloatArray,
    progress: Float,
    onChange: (Float) -> Unit,
    onFinished: () -> Unit,
    description: String,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    val played = cs.primary
    val rest = cs.onSurfaceVariant.copy(alpha = 0.35f)
    val change by rememberUpdatedState(onChange)
    val finished by rememberUpdatedState(onFinished)
    var touching by remember { mutableStateOf(false) }
    val lift by animateFloatAsState(if (touching) 1f else 0f, tween(150), label = "tocco")
    Canvas(
        modifier
            .semantics {
                contentDescription = "Avanzamento del brano"
                stateDescription = description
                progressBarRangeInfo = ProgressBarRangeInfo(progress, 0f..1f)
                setProgress { v -> change(v.coerceIn(0f, 1f)); finished(); true }
            }
            .pointerInput(Unit) {
                detectTapGestures(onTap = { o -> change((o.x / size.width).coerceIn(0f, 1f)); finished() })
            }
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragStart = { o -> touching = true; change((o.x / size.width).coerceIn(0f, 1f)) },
                    onDragEnd = { touching = false; finished() },
                    onDragCancel = { touching = false; finished() },
                ) { c, _ -> c.consume(); change((c.position.x / size.width).coerceIn(0f, 1f)) }
            }
    ) {
        val x = size.width * progress
        drawBars(bars, rest)
        clipRect(right = x) { drawBars(bars, played) }
        // cursore: più spesso mentre lo si trascina
        val w = (2f + 2f * lift).dp.toPx()
        drawRoundRect(played, Offset((x - w / 2f).coerceIn(0f, size.width - w), 0f), Size(w, size.height), CornerRadius(w / 2f))
    }
}

private fun DrawScope.drawBars(bars: FloatArray, color: Color) {
    if (bars.isEmpty()) return
    // sugli schermi stretti si uniscono a gruppi, così ogni barra resta larga almeno 2 dp
    val group = (4.dp.toPx() * bars.size / size.width).toInt().coerceAtLeast(0) + 1
    val n = (bars.size + group - 1) / group
    val step = size.width / n
    val w = step * 0.6f
    val low = w.coerceAtMost(size.height)
    val high = size.height * 0.92f
    for (i in 0 until n) {
        var v = 0f
        for (j in i * group until minOf(bars.size, (i + 1) * group)) if (bars[j] > v) v = bars[j]
        val h = low + (high - low) * v
        drawRoundRect(color, Offset(i * step + (step - w) / 2f, (size.height - h) / 2f), Size(w, h), CornerRadius(w / 2f))
    }
}
