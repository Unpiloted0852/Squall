package dev.squall.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.*
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.squall.Updater
import java.util.Locale

/**
 * A card that slides in at the top of the radar screen while an update downloads: a radar sweep that
 * spins, the size so far, and a bar that fills. It stays up while the installer screen is being opened.
 */
@Composable
fun UpdateProgressCard(modifier: Modifier = Modifier) {
    val p = Updater.progress
    // Keep showing the last state while the card slides away.
    var last by remember { mutableStateOf<Updater.Progress?>(null) }
    if (p != null) last = p

    AnimatedVisibility(
        visible = p != null,
        modifier = modifier,
        enter = slideInVertically { -it } + fadeIn(),
        exit = slideOutVertically { -it } + fadeOut(),
    ) {
        val shown = last ?: return@AnimatedVisibility
        val fraction = (shown as? Updater.Progress.Downloading)?.let { d ->
            if (d.total > 0) (d.done.toFloat() / d.total).coerceIn(0f, 1f) else null
        }
        val animated by animateFloatAsState(fraction ?: 0f, tween(250, easing = LinearEasing), label = "update progress")

        Column(
            Modifier
                .widthIn(max = 420.dp)
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xF010151C))
                .padding(horizontal = 14.dp, vertical = 12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadarSweep(Modifier.size(34.dp))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        when (shown) {
                            is Updater.Progress.Downloading -> "Downloading Squall v${shown.version}"
                            is Updater.Progress.Opening -> "Opening the installer"
                        },
                        color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        when (shown) {
                            is Updater.Progress.Downloading -> buildString {
                                append(mb(shown.done))
                                if (shown.total > 0) append(" of ").append(mb(shown.total))
                                if (fraction != null) append(" · ").append((fraction * 100).toInt()).append('%')
                                if (shown.attempt > 1) append(" · connection dropped, trying again")
                            }
                            is Updater.Progress.Opening -> "Tap Update when Android asks"
                        },
                        color = TextDim, fontSize = 12.sp,
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            if (fraction != null && shown is Updater.Progress.Downloading) {
                LinearProgressIndicator(
                    progress = { animated },
                    modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)),
                    color = Accent, trackColor = Color(0xFF263040), strokeCap = StrokeCap.Round,
                    drawStopIndicator = {},
                )
            } else {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)),
                    color = Accent, trackColor = Color(0xFF263040), strokeCap = StrokeCap.Round,
                )
            }
        }
    }
}

/** A small radar scope with a rotating sweep and a blip that pulses as the beam passes. */
@Composable
private fun RadarSweep(modifier: Modifier) {
    val t = rememberInfiniteTransition(label = "sweep")
    val angle by t.animateFloat(0f, 360f, infiniteRepeatable(tween(1600, easing = LinearEasing)), label = "angle")
    Box(modifier) {
        Canvas(Modifier.fillMaxSize()) {
            val r = size.minDimension / 2
            val c = center
            drawCircle(Color(0xFF0B1A1A), r, c)
            for (k in 1..3) drawCircle(Accent.copy(alpha = 0.25f), r * k / 3, c, style = Stroke(1.dp.toPx()))
            // Blip at 40°, brightest just after the beam passes it.
            val since = ((angle - 40f) % 360f + 360f) % 360f
            val glow = (1f - since / 360f).let { it * it }
            val a = Math.toRadians(40.0 - 90.0)
            drawCircle(Color(0xFFFBBF24).copy(alpha = 0.25f + 0.75f * glow), 2.5.dp.toPx(),
                Offset(c.x + (r * 0.55f * Math.cos(a)).toFloat(), c.y + (r * 0.55f * Math.sin(a)).toFloat()))
        }
        Canvas(Modifier.fillMaxSize().rotate(angle)) {
            val r = size.minDimension / 2
            drawArc(
                Brush.sweepGradient(0.75f to Color.Transparent, 1f to Accent.copy(alpha = 0.7f), center = center),
                startAngle = -90f - 90f, sweepAngle = 90f, useCenter = true,
                topLeft = Offset(center.x - r, center.y - r), size = Size(2 * r, 2 * r),
            )
            drawLine(Accent, center, Offset(center.x, center.y - r), 1.5.dp.toPx(), StrokeCap.Round)
        }
    }
}

private fun mb(bytes: Long) = String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0)
