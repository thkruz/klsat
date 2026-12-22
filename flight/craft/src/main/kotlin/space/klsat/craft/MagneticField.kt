package space.klsat.craft

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Earth's main magnetic field from IGRF-14, degree and order 13. Valid 2025 to 2030; other dates use the nearest end of
 * that range. Currents in the ionosphere and magnetosphere are not included.
 */
object MagneticField {
    private const val N = 13
    private const val A_KM = 6371.2
    private val g = Array(N + 1) { DoubleArray(N + 1) }; private val h = Array(N + 1) { DoubleArray(N + 1) }
    private val gDot = Array(N + 1) { DoubleArray(N + 1) }; private val hDot = Array(N + 1) { DoubleArray(N + 1) }

    init {
        MagneticField::class.java.getResourceAsStream("igrf14-2025.txt")!!.bufferedReader().useLines { lines ->
            for (l in lines) {
                if (l.startsWith("#")) continue
                val p = l.split(' '); val n = p[1].toInt(); val m = p[2].toInt()
                (if (p[0] == "g") g else h)[n][m] = p[3].toDouble()
                (if (p[0] == "g") gDot else hDot)[n][m] = p[4].toDouble()
            }
        }
    }

    /** Field in nanotesla at a geocentric point: radial (up), south, east. */
    fun spherical(rKm: Double, colat: Double, lon: Double, utcMs: Long): Vec3 {
        val years = ((utcMs - 1_735_689_600_000L) / (365.25 * 86_400_000)).coerceIn(0.0, 5.0)
        val c = cos(colat); val s = sin(colat).coerceAtLeast(1e-10)
        val p = Array(N + 1) { DoubleArray(N + 1) }; val d = Array(N + 1) { DoubleArray(N + 1) }
        p[0][0] = 1.0
        var br = 0.0; var bt = 0.0; var bp = 0.0
        var scale = (A_KM / rKm) * (A_KM / rKm)
        for (n in 1..N) {
            scale *= A_KM / rKm
            for (m in 0..n) {
                if (m == n) {
                    val k = if (n == 1) 1.0 else sqrt((2.0 * n - 1) / (2.0 * n))
                    p[n][n] = k * s * p[n - 1][n - 1]; d[n][n] = k * (s * d[n - 1][n - 1] + c * p[n - 1][n - 1])
                } else {
                    val q = sqrt((n * n - m * m).toDouble()); val e = sqrt(((n - 1) * (n - 1) - m * m).toDouble().coerceAtLeast(0.0))
                    val p2 = if (n > 1) p[n - 2][m] else 0.0; val d2 = if (n > 1) d[n - 2][m] else 0.0
                    p[n][m] = ((2 * n - 1) * c * p[n - 1][m] - e * p2) / q
                    d[n][m] = ((2 * n - 1) * (c * d[n - 1][m] - s * p[n - 1][m]) - e * d2) / q
                }
                val gg = g[n][m] + gDot[n][m] * years; val hh = h[n][m] + hDot[n][m] * years
                val cm = cos(m * lon); val sm = sin(m * lon)
                br += scale * (n + 1) * (gg * cm + hh * sm) * p[n][m]
                bt -= scale * (gg * cm + hh * sm) * d[n][m]
                bp -= scale * m * (hh * cm - gg * sm) * p[n][m] / s
            }
        }
        return Vec3(br, bt, bp)
    }

    /** Field in nanotesla, in the inertial frame, at an inertial position in km. */
    fun inertial(r: Vec3, utcMs: Long): Vec3 {
        val f = Frames.toFixed(r, utcMs)
        val colat = atan2(hypot(f.x, f.y), f.z); val lon = atan2(f.y, f.x)
        val b = spherical(f.norm, colat, lon, utcMs)
        val horizontal = b.x * sin(colat) + b.y * cos(colat)
        val fixed = Vec3(horizontal * cos(lon) - b.z * sin(lon), horizontal * sin(lon) + b.z * cos(lon), b.x * cos(colat) - b.y * sin(colat))
        return Frames.toInertial(fixed, utcMs)
    }
}
