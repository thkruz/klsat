package space.klsat.craft

import space.klsat.core.OrbitPosition
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.cos
import kotlin.math.sqrt

/** Inertial position (km) and velocity (km/s). */
data class OrbitState(val r: Vec3, val v: Vec3)

/**
 * Frames. "Inertial" is the equator and equinox of date (TEME; the small differences between equinoxes are ignored).
 * Earth-fixed is that frame turned by Greenwich mean sidereal time. Polar motion and UT1-UTC are ignored.
 */
object Frames {
    private const val A_KM = 6378.137
    private const val F = 1 / 298.257223563

    /** Days since J2000.0 (2000-01-01 12:00). */
    fun daysJ2000(utcMs: Long) = (utcMs - 946_728_000_000L) / 86_400_000.0

    /** Greenwich mean sidereal time in radians (IAU 1982). */
    fun gmst(utcMs: Long): Double {
        val d = daysJ2000(utcMs); val t = d / 36525
        val deg = 280.46061837 + 360.98564736629 * d + 0.000387933 * t * t - t * t * t / 38_710_000
        return (deg % 360) * PI / 180
    }
    fun toFixed(v: Vec3, utcMs: Long) = v.rotZ(-gmst(utcMs))
    fun toInertial(v: Vec3, utcMs: Long) = v.rotZ(gmst(utcMs))

    /** WGS 84 latitude and longitude in degrees and height in km of an Earth-fixed position. */
    fun geodetic(p: Vec3): Triple<Double, Double, Double> {
        val e2 = F * (2 - F); val rho = hypot(p.x, p.y)
        var lat = atan2(p.z, rho * (1 - e2)); var n = A_KM
        repeat(8) { n = A_KM / sqrt(1 - e2 * sin(lat) * sin(lat)); lat = atan2(p.z + e2 * n * sin(lat), rho) }
        val h = rho * cos(lat) + p.z * sin(lat) - A_KM * A_KM / n
        return Triple(lat * 180 / PI, atan2(p.y, p.x) * 180 / PI, h)
    }
}

/**
 * The craft's true orbit: numerical integration of Earth gravity with the zonal terms J2, J3 and J4. No drag, Moon, Sun
 * or tesseral terms yet. The ground predicts from its own elements, so its prediction drifts away from this.
 *
 * States lie on a fixed time grid counted from the epoch, so the answer for a time does not depend on which times were
 * asked for before. Works before and after the epoch.
 */
class Orbit(private val epochUtcMs: Long, initial: OrbitState) {
    companion object {
        const val MU = 398600.4415
        const val RE = 6378.1363
        private const val J2 = 1.0826267e-3
        private const val J3 = -2.5326565e-6
        private const val J4 = -1.6196216e-6
        const val STEP_S = 10.0
        private const val KEEP_EVERY = 360L
        /** About two years: a longer span means a wrong epoch or clock. */
        private const val MAX_STEPS = 6_400_000L

        fun acceleration(p: Vec3): Vec3 {
            val r2 = p dot p; val r = sqrt(r2); val s = p.z * p.z / r2
            val g = -MU / (r2 * r)
            val k2 = -1.5 * J2 * MU * RE * RE / (r2 * r2 * r)
            val k3 = -2.5 * J3 * MU * RE * RE * RE / (r2 * r2 * r2 * r)
            val k4 = 1.875 * J4 * MU * RE * RE * RE * RE / (r2 * r2 * r2 * r)
            val xy = g + k2 * (1 - 5 * s) + k3 * p.z * (3 - 7 * s) + k4 * (1 - 14 * s + 21 * s * s)
            val z = p.z * (g + k2 * (3 - 5 * s) + k4 * (5 - 70 * s / 3 + 21 * s * s)) + k3 * (6 * p.z * p.z - 7 * p.z * p.z * s - 0.6 * r2)
            return Vec3(p.x * xy, p.y * xy, z)
        }

        /** One fourth-order Runge-Kutta step of [h] seconds. */
        fun step(s: OrbitState, h: Double): OrbitState {
            val a1 = acceleration(s.r)
            val v2 = s.v + a1 * (h / 2); val a2 = acceleration(s.r + s.v * (h / 2))
            val v3 = s.v + a2 * (h / 2); val a3 = acceleration(s.r + v2 * (h / 2))
            val v4 = s.v + a3 * h; val a4 = acceleration(s.r + v3 * h)
            return OrbitState(s.r + (s.v + v2 * 2.0 + v3 * 2.0 + v4) * (h / 6), s.v + (a1 + a2 * 2.0 + a3 * 2.0 + a4) * (h / 6))
        }
    }

    private val kept = HashMap<Long, OrbitState>().also { it[0] = initial }
    private var lastIndex = 0L
    private var last = initial

    @Synchronized fun at(utcMs: Long): OrbitState {
        val dt = (utcMs - epochUtcMs) / 1000.0
        val index = (dt / STEP_S).toLong()              // toward the epoch, so the remainder has the sign of dt
        require(index in -MAX_STEPS..MAX_STEPS) { "time is more than two years from the orbit epoch" }
        return step(node(index), dt - index * STEP_S)
    }

    private fun node(index: Long): OrbitState {
        val dir = if (index < 0) -1 else 1
        // Continue from the last node when it lies between the epoch and the target; otherwise from the nearest kept one.
        val between = lastIndex * dir in 0..index * dir
        var i = if (between) lastIndex else index - index % KEEP_EVERY
        if (!between) while (i !in kept) i -= dir * KEEP_EVERY
        var s = if (between) last else kept.getValue(i)
        while (i != index) {
            s = step(s, dir * STEP_S); i += dir
            if (i % KEEP_EVERY == 0L) kept[i] = s
        }
        lastIndex = i; last = s
        return s
    }

    fun position(utcMs: Long): OrbitPosition {
        val s = at(utcMs)
        val (lat, lon, alt) = Frames.geodetic(Frames.toFixed(s.r, utcMs))
        return OrbitPosition(lat, lon, alt, s.v.norm)
    }
}
