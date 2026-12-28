package dev.proxmark.pocket.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/** Up to about ten values, each labelled, in the order they were measured. */
@Composable
fun BarChart(values: List<Int>, modifier: Modifier = Modifier) {
    val max = (values.maxOrNull() ?: return).coerceAtLeast(1)
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Bottom) {
        values.forEachIndexed { index, value ->
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("$value", style = typography.labelLarge)
                Box(Modifier.padding(vertical = 6.dp).widthIn(max = 28.dp).fillMaxWidth()
                    .height((80f * value / max).coerceAtLeast(1f).dp)
                    .background(colorScheme.primary, RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp)))
                Text("${index + 1}", style = typography.labelMedium, color = colorScheme.onSurfaceVariant)
            }
        }
    }
}

/**
 * A continuous curve through [points], ordered by x. The y axis starts at zero.
 * [start] and [end] label the x axis and [description] is what screen readers say.
 */
@Composable
fun LineChart(points: List<Offset>, start: String, end: String, description: String, modifier: Modifier = Modifier) {
    if (points.size < 2) return
    val color = colorScheme.primary
    val grid = colorScheme.outlineVariant
    Column(modifier) {
        Canvas(Modifier.fillMaxWidth().height(150.dp).padding(vertical = 12.dp)
            .semantics { contentDescription = description }) {
            for (i in 0..3) {
                val y = i * size.height / 3
                drawLine(grid, Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
            }
            val left = points.first().x
            val width = (points.last().x - left).takeIf { it > 0f } ?: 1f
            val top = points.maxOf { it.y }.coerceAtLeast(1f)
            val line = Path()
            points.forEachIndexed { index, point ->
                val x = (point.x - left) * size.width / width
                val y = size.height * (1f - point.y / top)
                if (index == 0) line.moveTo(x, y) else line.lineTo(x, y)
            }
            drawPath(line, color, style = Stroke(2.dp.toPx(), join = StrokeJoin.Round))
            line.lineTo(size.width, size.height)
            line.lineTo(0f, size.height)
            line.close()
            drawPath(line, color.copy(alpha = .1f))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(start, style = typography.labelMedium, color = colorScheme.onSurfaceVariant)
            Text(end, style = typography.labelMedium, color = colorScheme.onSurfaceVariant)
        }
    }
}
