package com.dhrishti.app.ui

import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.viewinterop.AndroidView
import com.dhrishti.app.OverlayFrame
import com.dhrishti.app.ble.Zone

private val ZoneColors = mapOf(
    Zone.LEFT to Color(0x332196F3),
    Zone.CENTER to Color(0x33FFC107),
    Zone.RIGHT to Color(0x334CAF50),
)

/**
 * Camera preview with detections, the L/C/R thirds, the forward-sensor coverage band
 * and its three distances (plan §7.7). For sighted developers and demos only.
 */
@Composable
fun DebugOverlay(previewView: PreviewView, overlay: OverlayFrame?, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().aspectRatio(3f / 4f)) {
        AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
        Canvas(Modifier.fillMaxSize()) {
            val o = overlay ?: return@Canvas
            val sx = size.width / o.frame.width
            val sy = size.height / o.frame.height
            val text = android.graphics.Paint().apply {
                color = android.graphics.Color.WHITE
                textSize = 34f
                isAntiAlias = true
                setShadowLayer(4f, 0f, 0f, android.graphics.Color.BLACK)
            }

            // Sensor zones (coverage band) with their distances.
            for (z in Zone.entries) {
                val r = o.geometry.zoneRange(z)
                drawRect(ZoneColors.getValue(z), Offset(r.start * size.width, 0f), Size((r.endInclusive - r.start) * size.width, size.height))
                val mm = o.packet?.zoneMm(z)
                drawContext.canvas.nativeCanvas.drawText(
                    mm?.let { "%.2f m".format(it / 1000f) } ?: "—",
                    r.start * size.width + 8f, size.height - 16f, text,
                )
            }

            // L / C / R thirds used for speech.
            val dash = PathEffect.dashPathEffect(floatArrayOf(16f, 12f))
            for (f in listOf(1f / 3f, 2f / 3f)) {
                drawLine(Color.White, Offset(f * size.width, 0f), Offset(f * size.width, size.height), 2f, pathEffect = dash)
            }

            // Detections: green = stable + spoken class, gray = other.
            val stableKeys = o.stable.map { it.detection }.toSet()
            for (f in o.fused) {
                val b = f.detection.box
                val color = if (f.detection in stableKeys) Color(0xFF00E676) else Color(0xFFBDBDBD)
                drawRect(
                    color, Offset(b.left * sx, b.top * sy), Size(b.width * sx, b.height * sy),
                    style = Stroke(width = 4f),
                )
                // "~" = camera-only estimate, no "~" = forward sensor.
                val dist = f.distanceMm?.let { " ${if (f.distanceFromCamera) "~" else ""}%.1fm".format(it / 1000f) } ?: ""
                drawContext.canvas.nativeCanvas.drawText(
                    "${f.label} ${(f.detection.confidence * 100).toInt()}%$dist",
                    b.left * sx + 6f, (b.top * sy - 8f).coerceAtLeast(30f), text,
                )
            }
        }
    }
}
