package fr.bscan

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import kotlin.math.max

private val Done = Color(0xFF4CC2A0)
private val Todo = Color(0x66FFFFFF)
private val Faint = Color(0x22FFFFFF)

/**
 * Objet : anneau de couverture (centre = dessus, milieu = côtés, extérieur = bas).
 * Pièce : directions de visée sur le pourtour, trajet vu de dessus au centre.
 */
@Composable
fun CoverageView(coverage: Coverage, modifier: Modifier = Modifier) {
    val cells = coverage.cells            // lu ici pour que la vue se redessine quand il change
    val samples = coverage.samples.toList()
    Canvas(modifier.size(120.dp)) {
        val s = Coverage.SECTORS
        val sweep = 360f / s
        val strokeW = size.minDimension * 0.085f
        val gap = 2.5f

        fun ring(radius: Float, ringIndex: Int, optional: Boolean = false) {
            val tl = Offset(center.x - radius, center.y - radius)
            val sz = Size(radius * 2, radius * 2)
            for (i in 0 until s) {
                // Secteur 0 : angle -180 degrés (derrière), même repère que le calcul de Coverage
                val filled = (ringIndex * s + i) in cells
                val color = when {
                    filled -> Done
                    optional -> Faint
                    else -> Todo
                }
                drawArc(color, startAngle = 90f + i * sweep + gap / 2, sweepAngle = sweep - gap,
                    useCenter = false, topLeft = tl, size = sz, style = Stroke(strokeW))
            }
        }

        if (coverage.mode == "piece") {
            // Directions de visée (un seul anneau)
            val r = size.minDimension / 2 - strokeW / 2
            val tl = Offset(center.x - r, center.y - r)
            for (i in 0 until s) {
                drawArc(if (i in cells) Done else Todo, startAngle = 90f + i * sweep + gap / 2,
                    sweepAngle = sweep - gap, useCenter = false, topLeft = tl,
                    size = Size(r * 2, r * 2), style = Stroke(strokeW))
            }
            // Trajet vu de dessus (x horizontal, z vertical)
            if (samples.isNotEmpty()) {
                val xs = samples.map { it.x }
                val zs = samples.map { it.z }
                val span = max(max(xs.max() - xs.min(), zs.max() - zs.min()), 1f)
                val inner = (r - strokeW) * 1.6f
                val scale = inner / span
                val cx = (xs.max() + xs.min()) / 2
                val cz = (zs.max() + zs.min()) / 2
                for (p in samples) {
                    val o = Offset(center.x + (p.x - cx) * scale, center.y + (p.z - cz) * scale)
                    drawCircle(Color.White, radius = 2.5f, center = o)
                    drawLine(Done, o, Offset(o.x + p.fx * 9f, o.y + p.fz * 9f), strokeWidth = 1.5f)
                }
            }
        } else {
            val outer = size.minDimension / 2 - strokeW / 2
            ring(outer, 0, optional = true)                      // bas (facultatif)
            ring(outer - strokeW * 1.2f, 1)                      // côtés
            ring(outer - strokeW * 2.4f, 2)                      // dessus
        }
    }
}
