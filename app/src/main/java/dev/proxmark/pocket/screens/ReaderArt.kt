package dev.proxmark.pocket.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import dev.proxmark.pocket.R

@Composable
fun ReaderArt(modifier: Modifier) {
    Box(modifier) {
        Canvas(Modifier.fillMaxSize()) {
            val shadow = center + Offset(0f, size.height * .22f)
            val radius = minOf(size.width * .44f, size.height * .90f)
            rotate(-9f, shadow) {
                scale(1f, .25f, shadow) {
                    drawCircle(Brush.radialGradient(
                        listOf(Color(0x4D000000), Color.Transparent), shadow, radius),
                        radius, shadow)
                }
            }
        }
        Image(painterResource(R.drawable.rdv4),
            contentDescription = "Inside a Proxmark3 RDV4 with the Blue Shark battery module fitted",
            modifier = Modifier.fillMaxSize().padding(vertical = 14.dp))
    }
}
