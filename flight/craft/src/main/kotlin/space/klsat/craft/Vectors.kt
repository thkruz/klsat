package space.klsat.craft

import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

data class Vec3(val x: Double, val y: Double, val z: Double) {
    operator fun plus(o: Vec3) = Vec3(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: Vec3) = Vec3(x - o.x, y - o.y, z - o.z)
    operator fun times(k: Double) = Vec3(x * k, y * k, z * k)
    infix fun dot(o: Vec3) = x * o.x + y * o.y + z * o.z
    infix fun cross(o: Vec3) = Vec3(y * o.z - z * o.y, z * o.x - x * o.z, x * o.y - y * o.x)
    val norm get() = sqrt(this dot this)
    fun unit() = this * (1.0 / norm)
    /** Limit every axis to plus or minus [limit]. */
    fun clamp(limit: Double) = Vec3(x.coerceIn(-limit, limit), y.coerceIn(-limit, limit), z.coerceIn(-limit, limit))
    fun floats() = listOf(x.toFloat(), y.toFloat(), z.toFloat())
    /** Rotate about the z axis by [angle] radians (the vector turns, not the frame). */
    fun rotZ(angle: Double): Vec3 { val c = cos(angle); val s = sin(angle); return Vec3(c * x - s * y, s * x + c * y, z) }
    companion object { val ZERO = Vec3(0.0, 0.0, 0.0) }
}

/** Unit quaternion that takes body vectors to inertial vectors. */
data class Quat(val x: Double, val y: Double, val z: Double, val w: Double) {
    fun conjugate() = Quat(-x, -y, -z, w)
    operator fun plus(o: Quat) = Quat(x + o.x, y + o.y, z + o.z, w + o.w)
    operator fun times(k: Double) = Quat(x * k, y * k, z * k, w * k)
    operator fun times(o: Quat) = Quat(
        w * o.x + x * o.w + y * o.z - z * o.y, w * o.y - x * o.z + y * o.w + z * o.x,
        w * o.z + x * o.y - y * o.x + z * o.w, w * o.w - x * o.x - y * o.y - z * o.z,
    )
    val norm get() = sqrt(x * x + y * y + z * z + w * w)
    fun unit() = this * (1 / norm)
    fun rotate(v: Vec3): Vec3 {
        val u = Vec3(x, y, z); val c = u cross v
        return v + c * (2 * w) + (u cross c) * 2.0
    }
    companion object {
        val IDENTITY = Quat(0.0, 0.0, 0.0, 1.0)
        /** The rotation that takes [a] to [toA] exactly and [b] as near to [toB] as that allows. */
        fun fromPairs(a: Vec3, b: Vec3, toA: Vec3, toB: Vec3): Quat {
            fun axes(p: Vec3, q: Vec3): List<Vec3> { val x = p.unit(); val z = (p cross q).unit(); return listOf(x, z cross x, z) }
            val f = axes(a, b); val t = axes(toA, toB)
            // Columns of the rotation matrix, then the usual conversion from the largest of the four parts.
            fun col(k: (Vec3) -> Double) = t[0] * k(f[0]) + t[1] * k(f[1]) + t[2] * k(f[2])
            val x = col { it.x }; val y = col { it.y }; val z = col { it.z }; val sum = x.x + y.y + z.z
            return when {
                sum > 0 -> Quat(y.z - z.y, z.x - x.z, x.y - y.x, 1 + sum)
                x.x >= y.y && x.x >= z.z -> Quat(1 + x.x - y.y - z.z, x.y + y.x, x.z + z.x, y.z - z.y)
                y.y >= z.z -> Quat(x.y + y.x, 1 + y.y - x.x - z.z, y.z + z.y, z.x - x.z)
                else -> Quat(x.z + z.x, y.z + z.y, 1 + z.z - x.x - y.y, x.y - y.x)
            }.unit()
        }
        fun about(axis: Vec3, angle: Double): Quat { val a = axis.unit() * sin(angle / 2); return Quat(a.x, a.y, a.z, cos(angle / 2)) }
    }
}
