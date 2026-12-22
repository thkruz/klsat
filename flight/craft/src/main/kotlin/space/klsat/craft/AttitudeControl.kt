package space.klsat.craft

import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.min

/** Settings of the onboard attitude control. */
data class ControlSpec(
    /** Body direction to hold toward the Sun, unit length. */
    val sunAxis: Vec3,
    /** Above this rate the craft goes back to detumbling; below the other one it starts to point. */
    val detumbleAboveDegS: Double, val pointBelowDegS: Double,
    val maxSlewDegS: Double,
)

/** What the onboard software can know: its sensors, in body axes. [sunFaces] is relative sunlight on +X, -X, +Y, -Y, +Z and -Z. */
class ControlInputs(val rate: Vec3, val fieldT: Vec3, val sunFaces: List<Double>)

/**
 * Onboard attitude control. It works from the sensors alone and never sees the true attitude.
 *
 * Detumbling uses only the magnetorquers. Pointing turns [ControlSpec.sunAxis] to the Sun with the reaction wheels, and
 * the magnetorquers then take momentum out of the wheels. In shadow the last seen direction of the Sun is carried on with the gyro.
 */
class AttitudeControl(private val spec: ControlSpec, private val body: VehicleSpec, private val read: () -> ControlInputs) {
    companion object {
        const val OFF = 0
        const val DETUMBLE = 1
        const val SUN_POINTING = 2
        /** Turning is stopped, or the last known direction is held, until there is sunlight. */
        const val NO_SUN = 3
        /** Response of the magnetic damping, of the body rate and of the pointing angle, 1/s. */
        private const val DAMP = 0.01
        private const val RATE = 0.1
        private const val ANGLE = 0.02
        private const val UNLOAD = 0.002
        /** Less light than this on the brightest face is darkness. */
        private const val DARK = 0.05
        private const val DEG = PI / 180
    }

    var mode = DETUMBLE; private set
    private var sun: Vec3? = null

    /** Angle between the pointing axis and the Sun as the craft knows it, or null before it has seen the Sun. */
    val sunAngleDeg: Double? get() = sun?.let { acos((it dot spec.sunAxis).coerceIn(-1.0, 1.0)) / DEG }

    fun reset() { mode = DETUMBLE; sun = null }

    /** One control cycle of [dt] seconds. Commands are held by [vehicle] until the next one. */
    fun step(vehicle: Vehicle, dt: Double) {
        val s = read(); val w = s.rate; val f = s.sunFaces
        val lit = f.max() > DARK
        sun = if (lit) Vec3(f[0] - f[1], f[2] - f[3], f[4] - f[5]).unit() else sun?.let { (it - (w cross it) * dt).unit() }

        val degS = w.norm / DEG
        if (degS > spec.detumbleAboveDegS) mode = DETUMBLE
        else if (mode != DETUMBLE || degS < spec.pointBelowDegS) mode = if (lit) SUN_POINTING else NO_SUN

        if (mode == DETUMBLE) {
            vehicle.wheelTorqueNm = Vec3.ZERO
            vehicle.dipoleAm2 = magnetic(inertia(w) * -DAMP, s.fieldT)
            return
        }
        val wanted = inertia(turnRate() - w) * RATE
        vehicle.wheelTorqueNm = wanted * -1.0                               // the body feels the opposite of the motor torque
        vehicle.dipoleAm2 = magnetic(vehicle.wheelMomentum * -UNLOAD, s.fieldT)
    }

    /** Body rate that brings the pointing axis to the Sun by the shortest way. */
    private fun turnRate(): Vec3 {
        val to = sun ?: return Vec3.ZERO; val p = spec.sunAxis
        val across = p cross to; val angle = acos((p dot to).coerceIn(-1.0, 1.0))
        // Turning the body by +e moves a direction fixed in space by -e in body axes, so the axis follows p x sun.
        val axis = when {
            across.norm > 1e-6 -> across.unit()
            angle < 1 -> return Vec3.ZERO
            else -> (p cross if (kotlin.math.abs(p.x) < 0.9) Vec3(1.0, 0.0, 0.0) else Vec3(0.0, 1.0, 0.0)).unit()
        }
        return axis * min(ANGLE * angle, spec.maxSlewDegS * DEG)
    }

    private fun inertia(w: Vec3) = Vec3(w.x * body.inertiaKgM2.x, w.y * body.inertiaKgM2.y, w.z * body.inertiaKgM2.z)

    /** Dipole whose torque in [field] is the part of [torque] across the field; nothing can turn the body about the field. */
    private fun magnetic(torque: Vec3, field: Vec3): Vec3 {
        val b2 = field dot field
        return if (b2 < 1e-14) Vec3.ZERO else (field cross torque) * (1 / b2)
    }
}
