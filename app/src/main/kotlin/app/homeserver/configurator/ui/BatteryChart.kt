package app.homeserver.configurator.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ChartPoint(val time: Long, val value: Float)

data class Threshold(val value: Float, val label: String)

/** Jedna seria, jedna oś. Procent i temperatura mają osobne wykresy zamiast dwóch skal na jednym. */
@Composable
fun HistoryChart(
    title: String,
    unit: String,
    points: List<ChartPoint>,
    range: ClosedFloatingPointRange<Float>,
    window: LongRange,
    color: Color,
    thresholds: List<Threshold>,
) {
    var selected by remember(points.firstOrNull()?.time) { mutableStateOf<ChartPoint?>(null) }
    val measurer = rememberTextMeasurer()
    val ink = MaterialTheme.colorScheme.onSurfaceVariant
    val grid = MaterialTheme.colorScheme.outlineVariant
    val surface = MaterialTheme.colorScheme.surfaceContainer
    val small = MaterialTheme.typography.labelSmall.copy(color = ink)
    val longWindow = window.last - window.first >= 86_400_000L
    val clock = remember(longWindow) {
        SimpleDateFormat(if (longWindow) "d.MM HH:mm" else "HH:mm", Locale.getDefault())
    }
    val shown = selected ?: points.lastOrNull()

    Column {
        Text(title, style = MaterialTheme.typography.labelLarge)
        Text(
            shown?.let { "${format(it.value)}$unit o ${clock.format(Date(it.time))}" } ?: "Brak danych w tym okresie",
            style = MaterialTheme.typography.bodyMedium, color = ink,
        )
        val summary = if (points.isEmpty()) "$title: brak danych" else
            "$title: od ${format(points.minOf { it.value })} do ${format(points.maxOf { it.value })}$unit"
        Canvas(
            Modifier.fillMaxWidth().height(130.dp)
                .semantics { contentDescription = summary }
                .pointerInput(points, window) {
                    detectTapGestures { tap ->
                        val time = window.first + (tap.x / size.width * (window.last - window.first)).toLong()
                        selected = points.minByOrNull { kotlin.math.abs(it.time - time) }
                    }
                },
        ) {
            val bottom = size.height - 16.dp.toPx()
            val top = 6.dp.toPx()
            fun x(t: Long) = (t - window.first).toFloat() / (window.last - window.first) * size.width
            fun y(v: Float) =
                bottom - (v.coerceIn(range) - range.start) / (range.endInclusive - range.start) * (bottom - top)

            drawLine(grid, Offset(0f, bottom), Offset(size.width, bottom), 1.dp.toPx())
            thresholds.forEach { t ->
                drawLine(
                    ink.copy(alpha = 0.7f), Offset(0f, y(t.value)), Offset(size.width, y(t.value)), 1.5.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx())),
                )
                val text = measurer.measure("${t.label} ${format(t.value)}$unit", small)
                drawText(text, topLeft = Offset(0f, (y(t.value) - text.size.height - 1.dp.toPx()).coerceAtLeast(0f)))
            }

            val line = Path()
            points.forEachIndexed { i, p ->
                // Przerwa w pomiarach to przerwa w linii, a nie prosta przez nieznany okres.
                val gap = i == 0 || p.time - points[i - 1].time > maxOf(300_000L, (window.last - window.first) / 60)
                if (gap) line.moveTo(x(p.time), y(p.value)) else line.lineTo(x(p.time), y(p.value))
            }
            drawPath(line, color, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))

            shown?.let { p ->
                val at = Offset(x(p.time), y(p.value))
                if (selected != null) drawLine(ink, Offset(at.x, top), Offset(at.x, bottom), 1.dp.toPx())
                drawCircle(surface, 6.dp.toPx(), at)
                drawCircle(color, 4.dp.toPx(), at)
            }
            val from = measurer.measure(clock.format(Date(window.first)), small)
            val to = measurer.measure(clock.format(Date(window.last)), small)
            drawText(from, topLeft = Offset(0f, bottom + 2.dp.toPx()))
            drawText(to, topLeft = Offset(size.width - to.size.width, bottom + 2.dp.toPx()))
        }
    }
}

private fun format(v: Float): String = if (v % 1f == 0f) v.toInt().toString() else "%.1f".format(v)
