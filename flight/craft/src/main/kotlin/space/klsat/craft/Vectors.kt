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
        fun about(axis: Vec3, angle: Double): Quat { val a = axis.unit() * sin(angle / 2); return Quat(a.x, a.y, a.z, cos(angle / 2)) }
    }
}
