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
    /** Rotate about the z axis by [angle] radians (the vector turns, not the frame). */
    fun rotZ(angle: Double): Vec3 { val c = cos(angle); val s = sin(angle); return Vec3(c * x - s * y, s * x + c * y, z) }
}

/** Unit quaternion that takes body vectors to inertial vectors. */
data class Quat(val x: Double, val y: Double, val z: Double, val w: Double) {
    fun conjugate() = Quat(-x, -y, -z, w)
    fun rotate(v: Vec3): Vec3 {
        val u = Vec3(x, y, z); val c = u cross v
        return v + c * (2 * w) + (u cross c) * 2.0
    }
    companion object {
        fun about(axis: Vec3, angle: Double): Quat { val a = axis.unit() * sin(angle / 2); return Quat(a.x, a.y, a.z, cos(angle / 2)) }
    }
}
