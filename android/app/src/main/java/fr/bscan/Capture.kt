package fr.bscan

import android.graphics.BitmapFactory
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.floor
import kotlin.math.sqrt

/** Position de la caméra (mètres, repère ARCore, Y vers le haut) et direction de visée. */
data class PoseSample(
    val x: Float, val y: Float, val z: Float,
    val fx: Float, val fy: Float, val fz: Float,
)

/** Résultat d'une prise de vue. [sample] est nul sans ARCore. */
data class Shot(
    val file: File?,
    val sharp: Boolean,
    val sample: PoseSample?,
    val error: String? = null,
) {
    /** Position au format attendu par le serveur : {"t":[x,y,z]} */
    val poseJson: String? get() = sample?.let { """{"t":[${it.x},${it.y},${it.z}]}""" }
}

/** Source de photos : ARCore (avec positions) ou CameraX (sans positions). */
interface Capturer {
    val hasPoses: Boolean
    fun capture(onShot: (Shot) -> Unit)
    fun close() {}
}

/** Contrôle de netteté : variance du laplacien sur une version réduite de l'image. */
object ImageQuality {
    private const val THRESHOLD = 40.0   // à ajuster selon le téléphone

    fun isSharp(file: File): Boolean {
        val opts = BitmapFactory.Options().apply { inSampleSize = 8 }
        val bmp = BitmapFactory.decodeFile(file.path, opts) ?: return true
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        bmp.recycle()
        val g = IntArray(w * h) { (px[it] shr 8) and 0xFF }
        var sum = 0.0
        var sumSq = 0.0
        var n = 0
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val l = 4 * g[y * w + x] - g[y * w + x - 1] - g[y * w + x + 1] -
                g[(y - 1) * w + x] - g[(y + 1) * w + x]
            sum += l
            sumSq += l.toDouble() * l
            n++
        }
        if (n == 0) return true
        val mean = sum / n
        return sumSq / n - mean * mean > THRESHOLD
    }
}

/**
 * Couverture des angles de prise de vue.
 *  - objet : anneau de 12 secteurs x 3 hauteurs (bas, côtés, dessus) autour de l'objet
 *  - pièce : 12 directions de visée + tracé du trajet vu de dessus
 */
class Coverage(val mode: String) {
    val samples = mutableStateListOf<PoseSample>()
    var cells by mutableStateOf(emptySet<Int>())
        private set
    private var center: FloatArray? = null

    companion object {
        const val SECTORS = 12
        const val RINGS = 3          // 0 = bas, 1 = côtés, 2 = dessus (objet)
    }

    /** Part des angles couverts (0 à 1). Pour un objet, l'anneau « bas » est facultatif. */
    val fraction: Float
        get() = if (mode == "piece") cells.size / SECTORS.toFloat()
        else cells.count { it / SECTORS >= 1 } / (SECTORS * 2f)

    fun add(s: PoseSample) {
        samples.add(s)
        val cell = if (mode == "piece") heading(s) else objectCell(s)
        if (cell != null) cells = cells + cell
    }

    fun centerEstimate(): FloatArray? = center

    private fun sector(angleRad: Double): Int {
        val a = (angleRad + PI) / (2 * PI)                  // 0..1
        return floor(a * SECTORS).toInt().coerceIn(0, SECTORS - 1)
    }

    private fun heading(s: PoseSample): Int = sector(atan2(s.fx.toDouble(), s.fz.toDouble()))

    private fun objectCell(s: PoseSample): Int? {
        center = estimateCenter()
        val c = center ?: return null
        val dx = s.x - c[0]
        val dy = s.y - c[1]
        val dz = s.z - c[2]
        val dist = sqrt(dx * dx + dy * dy + dz * dz)
        if (dist < 0.05f) return null
        val elevation = Math.toDegrees(asin((dy / dist).toDouble().coerceIn(-1.0, 1.0)))
        val ring = when {
            elevation < -10 -> 0
            elevation < 35 -> 1
            else -> 2
        }
        return ring * SECTORS + sector(atan2(dx.toDouble(), dz.toDouble()))
    }

    /** Point le plus proche de toutes les lignes de visée (moindres carrés) = centre de l'objet. */
    private fun estimateCenter(): FloatArray? {
        if (samples.isEmpty()) return null
        val first = samples.first()
        val fallback = floatArrayOf(first.x + first.fx * 0.6f, first.y + first.fy * 0.6f, first.z + first.fz * 0.6f)
        if (samples.size < 3) return fallback
        // Somme de (I - d dT) et de (I - d dT) p
        val a = Array(3) { DoubleArray(3) }
        val b = DoubleArray(3)
        for (s in samples) {
            val d = doubleArrayOf(s.fx.toDouble(), s.fy.toDouble(), s.fz.toDouble())
            val p = doubleArrayOf(s.x.toDouble(), s.y.toDouble(), s.z.toDouble())
            for (i in 0..2) {
                for (j in 0..2) {
                    val m = (if (i == j) 1.0 else 0.0) - d[i] * d[j]
                    a[i][j] += m
                    b[i] += m * p[j]
                }
            }
        }
        val sol = solve3(a, b) ?: return fallback
        // Un centre aberrant (derrière la caméra ou très loin) ne vaut pas mieux que l'estimation initiale
        val dist = sqrt((sol[0] - first.x).let { it * it } + (sol[1] - first.y).let { it * it } + (sol[2] - first.z).let { it * it })
        return if (dist in 0.1..5.0) floatArrayOf(sol[0].toFloat(), sol[1].toFloat(), sol[2].toFloat()) else fallback
    }

    private fun solve3(a: Array<DoubleArray>, b: DoubleArray): DoubleArray? {
        fun det(m: Array<DoubleArray>) =
            m[0][0] * (m[1][1] * m[2][2] - m[1][2] * m[2][1]) -
                m[0][1] * (m[1][0] * m[2][2] - m[1][2] * m[2][0]) +
                m[0][2] * (m[1][0] * m[2][1] - m[1][1] * m[2][0])
        val d = det(a)
        if (abs(d) < 1e-6) return null                       // lignes de visée presque parallèles
        return DoubleArray(3) { k ->
            val m = Array(3) { i -> DoubleArray(3) { j -> if (j == k) b[i] else a[i][j] } }
            det(m) / d
        }
    }
}
