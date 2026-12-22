package space.klsat.craft

import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Sun direction and Earth's shadow. */
object Sun {
    private const val AU_KM = 149_597_870.7
    private const val RADIUS_KM = 695_700.0
    private const val EARTH_KM = 6378.137
    /** Equatorial over polar radius: stretching z by this turns the ellipsoid into a sphere for the shadow test. */
    private const val STRETCH = 1 / (1 - 1 / 298.257223563)

    /** Sun position in the inertial frame of date, km. Low-precision series of the Astronomical Almanac, about 0.01 degree. */
    fun position(utcMs: Long): Vec3 {
        val d = Frames.daysJ2000(utcMs); val rad = PI / 180
        val g = (357.529 + 0.98560028 * d) * rad
        val lon = (280.459 + 0.98564736 * d + 1.915 * sin(g) + 0.020 * sin(2 * g)) * rad
        val eps = (23.439 - 0.00000036 * d) * rad
        val r = (1.00014 - 0.01671 * cos(g) - 0.00014 * cos(2 * g)) * AU_KM
        return Vec3(r * cos(lon), r * cos(eps) * sin(lon), r * sin(eps) * sin(lon))
    }

    /** Fraction of the solar disc that [craft] (km, inertial) sees past the Earth: 1 sunlit, 0 umbra. No atmosphere. */
    fun visibleFraction(craft: Vec3, sun: Vec3): Double {
        val c = Vec3(craft.x, craft.y, craft.z * STRETCH)
        val toSun = Vec3(sun.x, sun.y, sun.z * STRETCH) - c
        val a = asin(RADIUS_KM / toSun.norm); val b = asin((EARTH_KM / c.norm).coerceAtMost(1.0))
        val sep = acos(((c * -1.0) dot toSun).div(c.norm * toSun.norm).coerceIn(-1.0, 1.0))
        if (sep >= a + b) return 1.0
        if (sep <= b - a) return 0.0
        val x = (sep * sep + a * a - b * b) / (2 * sep); val y = sqrt((a * a - x * x).coerceAtLeast(0.0))
        val hidden = a * a * acos((x / a).coerceIn(-1.0, 1.0)) + b * b * acos(((sep - x) / b).coerceIn(-1.0, 1.0)) - sep * y
        return (1 - hidden / (PI * a * a)).coerceIn(0.0, 1.0)
    }
}
