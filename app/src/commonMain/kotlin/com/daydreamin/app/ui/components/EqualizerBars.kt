package com.daydreamin.app.ui.components

import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp

/** The little bouncing-bars "now playing" indicator, like Spotify/Apple Music song rows use. */
@Composable
fun EqualizerBars(
    playing: Boolean,
    modifier: Modifier = Modifier,
    color: Color,
    barCount: Int = 3,
) {
    // Only while playing: a paused indicator is a still picture, and mustn't keep the screen drawing.
    val beat: androidx.compose.runtime.State<Float>? = if (!playing) null else rememberInfiniteTransition(label = "eq").animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(durationMillis = 2_400, easing = androidx.compose.animation.core.LinearEasing)),
        label = "eqBeat",
    )

    Canvas(modifier = modifier.size(16.dp)) {
        val barWidth = size.width / (barCount * 2 - 1)
        // Read here, in drawing: the bars move without anything being recomposed.
        val t = beat?.value ?: 0f
        repeat(barCount) { index ->
            val heightFraction = 0.6f + 0.4f * kotlin.math.sin(2f * kotlin.math.PI.toFloat() * (t * (3 - index % 3 + 1) + index * 0.31f))
            val x = index * barWidth * 2 + barWidth / 2
            // Paused, the bars rest at uneven heights (a still equalizer) rather than shrinking to
            // three dots — dots next to a row's "⋯" button read as a second menu.
            val resting = floatArrayOf(0.55f, 0.9f, 0.4f, 0.75f)[index % 4]
            val barHeight = size.height * (if (playing) heightFraction.coerceIn(0.15f, 1f) else resting)
            drawLine(
                color = if (playing) color else color.copy(alpha = color.alpha * 0.7f),
                start = Offset(x, size.height),
                end = Offset(x, size.height - barHeight),
                strokeWidth = barWidth,
                cap = StrokeCap.Round,
            )
        }
    }
}
