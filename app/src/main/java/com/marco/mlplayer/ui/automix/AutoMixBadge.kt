// SPDX-License-Identifier: GPL-3.0-or-later
// Copiato da LastWave (github.com/Clash-Projects/LastWave-native, commit fcba20c), adattato a Sonara.
package com.marco.mlplayer.ui.automix

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlin.math.sin

/** Etichetta «AutoMix» del lettore: toccandola si apre il popup col passaggio. */
@Composable
internal fun AutoMixBadge(ui: AutoMixPopupState, ready: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val phase = rememberInfiniteTransition(label = "AutoMixNeon").animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(3600, easing = LinearEasing)),
        label = "AutoMixNeonPhase",
    )
    Row(
        modifier
            .onGloballyPositioned {
                ui.badgeBounds = Rect(it.positionOnScreen(), Size(it.size.width.toFloat(), it.size.height.toFloat()))
            }
            .clip(CircleShape)
            .background(Color.Black.copy(alpha = 0.55f))
            .autoMixNeonBorder(phase, ready) { 1f }
            .clickable(enabled = ready, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(AutoMixGlyph, null, Modifier.size(18.dp), tint = Color.White)
        Spacer(Modifier.width(6.dp))
        Text("AutoMix", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = Color.White)
    }
}

private val AutoMixGlyph: ImageVector by lazy {
    ImageVector.Builder("AutoMix", 24.dp, 24.dp, 24f, 24f).apply {
        path(
            fill = null,
            stroke = SolidColor(Color.White),
            strokeLineWidth = 1.8f,
            strokeLineJoin = StrokeJoin.Round,
        ) { roundRect(2.4f, 5.4f, 21.6f, 18.6f, 3.6f) }
        path(
            fill = null,
            stroke = SolidColor(Color.White),
            strokeLineWidth = 1.6f,
        ) {
            // left ring, centre (9.6, 12)
            moveTo(6.4f, 12f)
            arcTo(3.2f, 3.2f, 0f, true, true, 12.8f, 12f)
            arcTo(3.2f, 3.2f, 0f, true, true, 6.4f, 12f)
            close()
            // right ring, centre (14.4, 12)
            moveTo(11.2f, 12f)
            arcTo(3.2f, 3.2f, 0f, true, true, 17.6f, 12f)
            arcTo(3.2f, 3.2f, 0f, true, true, 11.2f, 12f)
            close()
        }
    }.build()
}

private fun PathBuilder.roundRect(l: Float, t: Float, r: Float, b: Float, rad: Float) {
    moveTo(l + rad, t)
    lineTo(r - rad, t)
    quadTo(r, t, r, t + rad)
    lineTo(r, b - rad)
    quadTo(r, b, r - rad, b)
    lineTo(l + rad, b)
    quadTo(l, b, l, b - rad)
    lineTo(l, t + rad)
    quadTo(l, t, l + rad, t)
    close()
}

// Neon rim for the AutoMix pill: a hue-cycling sweep plus a soft inner glow. The phase is
// read in the draw phase so the animation never recomposes the badge.
private fun Modifier.autoMixNeonBorder(
    phase: State<Float>,
    ready: Boolean,
    visibility: () -> Float,
): Modifier =
    drawWithContent {
        drawContent()
        val show = visibility()
        // In elaborazione: arancione che pulsa; pronto: arcobaleno.
        val pulse = 0.55f + 0.45f * sin(Math.toRadians(phase.value * 4.0)).toFloat()
        val brush = if (ready) Brush.sweepGradient(
            List(7) { Color.hsv((phase.value + it * 60f) % 360f, 0.85f, 1f) },
        ) else SolidColor(Color(0xFFFFA000))
        val stroke = 2.dp.toPx()
        drawRoundRect(
            brush = brush,
            alpha = 0.30f * show * (if (ready) 1f else pulse),
            cornerRadius = CornerRadius(size.height / 2f),
            style = Stroke(stroke * 4f),
        )
        drawRoundRect(
            brush = brush,
            alpha = show * (if (ready) 1f else pulse),
            topLeft = Offset(stroke / 2f, stroke / 2f),
            size = Size(size.width - stroke, size.height - stroke),
            cornerRadius = CornerRadius((size.height - stroke) / 2f),
            style = Stroke(stroke),
        )
    }
