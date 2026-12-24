package space.klsat.craft

import space.klsat.core.Pointing
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.atan2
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

/** What the onboard software computes from its clock and the orbit it carries, in inertial axes: directions to the Sun and along the magnetic field, and its own position and velocity. */
class OnboardModel(val toSun: Vec3, val field: Vec3, val orbit: OrbitState)

/** The face to turn to the Earth, and the body direction to hold along the flight direction; at a right angle to each other. */
class NadirSpec(val face: Vec3, val along: Vec3)

/**
 * Onboard attitude control. It works from the sensors alone and never sees the true attitude.
 *
 * Detumbling uses only the magnetorquers. Pointing turns [ControlSpec.sunAxis] to the Sun with the reaction wheels, and
 * the magnetorquers then take momentum out of the wheels. In shadow the last seen direction of the Sun is carried on with the gyro.
 *
 * Pointing at the Earth needs the whole attitude. It comes from the directions of the Sun and the magnetic field, measured
 * and computed, and in shadow from the gyro with the magnetic field to correct it.
 */
class AttitudeControl(
    private val spec: ControlSpec, private val body: VehicleSpec, private val nadir: NadirSpec? = null,
    private val model: (() -> OnboardModel)? = null, private val read: () -> ControlInputs,
) {
    companion object {
        const val OFF = 0
        const val DETUMBLE = 1
        const val SUN_POINTING = 2
        /** Turning is stopped, or the last known direction is held, until there is sunlight. */
        const val NO_SUN = 3
        const val NADIR_POINTING = 4
        /** Commanded off: the craft drifts, and only a fast tumble is stopped. */
        const val DRIFT = 5
        /** Response of the magnetic damping, of the body rate and of the pointing angle, 1/s. */
        private const val DAMP = 0.01
        private const val RATE = 0.1
        private const val ANGLE = 0.02
        private const val UNLOAD = 0.002
        /** Less light than this on the brightest face is darkness. */
        private const val DARK = 0.05
        /** Share of the difference to the measured magnetic field that is corrected per second in shadow. */
        private const val FIELD_GAIN = 0.02
        /** Sine of the smallest angle between the Sun and the field that still gives an attitude. */
        private const val APART = 0.2
        private const val DEG = PI / 180
    }

    var mode = DETUMBLE; private set
    private var sun: Vec3? = null

    /** Angle between the pointing axis and the Sun as the craft knows it, or null before it has seen the Sun. */
    val sunAngleDeg: Double? get() = sun?.let { acos((it dot spec.sunAxis).coerceIn(-1.0, 1.0)) / DEG }

    /** What to point at, one of [Pointing]. It stays through [reset]. */
    var target = Pointing.SUN; private set
    /** False when this craft cannot point there. */
    fun aim(at: Int): Boolean {
        if (at !in Pointing.OFF..Pointing.NADIR || at == Pointing.NADIR && (nadir == null || model == null)) return false
        target = at; return true
    }

    /** Body to inertial as the craft works it out, or null before it has seen the Sun. */
    var attitude: Quat? = null; private set
    /** Angle between the Earth-facing side and the center of the Earth as the craft knows it. */
    var nadirAngleDeg: Double? = null; private set

    /** The craft goes on at another time: what it knew of its attitude and of the Sun ([toSun], body axes) is carried over. */
    fun moved(turn: Quat, toSun: Vec3) { attitude = attitude?.let { (turn * it).unit() }; if (sun != null) sun = toSun }

    fun reset() { mode = DETUMBLE; sun = null; attitude = null; nadirAngleDeg = null }

    /** One control cycle of [dt] seconds. Commands are held by [vehicle] until the next one. */
    fun step(vehicle: Vehicle, dt: Double) {
        val s = read(); val w = s.rate; val f = s.sunFaces
        val lit = f.max() > DARK
        sun = if (lit) Vec3(f[0] - f[1], f[2] - f[3], f[4] - f[5]).unit() else sun?.let { (it - (w cross it) * dt).unit() }

        val m = model?.invoke()
        if (m != null) {
            attitude = estimate(s, m, dt)
            nadirAngleDeg = attitude?.let { q -> nadir?.let { n -> angle(q.rotate(n.face), m.orbit.r * -1.0) / DEG } }
        }

        val degS = w.norm / DEG
        if (degS > spec.detumbleAboveDegS) mode = DETUMBLE
        else if (mode != DETUMBLE || degS < spec.pointBelowDegS) mode = when (target) {
            Pointing.OFF -> DRIFT
            Pointing.NADIR -> if (attitude != null) NADIR_POINTING else NO_SUN
            else -> if (lit) SUN_POINTING else NO_SUN
        }

        if (mode == DETUMBLE) {
            vehicle.wheelTorqueNm = Vec3.ZERO
            vehicle.dipoleAm2 = magnetic(inertia(w) * -DAMP, s.fieldT)
            return
        }
        if (mode == DRIFT) { vehicle.wheelTorqueNm = Vec3.ZERO; vehicle.dipoleAm2 = Vec3.ZERO; return }
        val turn = if (target == Pointing.NADIR) attitude?.let { nadirRate(it, m!!.orbit) } ?: Vec3.ZERO else turnRate()
        val wanted = inertia(turn - w) * RATE
        vehicle.wheelTorqueNm = wanted * -1.0                               // the body feels the opposite of the motor torque
        vehicle.dipoleAm2 = magnetic(vehicle.wheelMomentum * -UNLOAD, s.fieldT)
    }

    private fun angle(a: Vec3, b: Vec3) = acos((a.unit() dot b.unit()).coerceIn(-1.0, 1.0))

    /** The attitude after [dt] more seconds, from the sensors in [s] and the directions in [m]. */
    private fun estimate(s: ControlInputs, m: OnboardModel, dt: Double): Quat? {
        val field = s.fieldT.unit()
        sun?.takeIf { s.sunFaces.max() > DARK && (it cross field).norm > APART }?.let { return Quat.fromPairs(it, field, m.toSun, m.field) }
        val old = attitude ?: return null
        val moved = if (s.rate.norm < 1e-12) old else (old * Quat.about(s.rate, s.rate.norm * dt)).unit()
        // Turn a little toward the attitude in which the computed field lies along the measured one.
        val off = moved.rotate(field) cross m.field.unit()
        return if (off.norm < 1e-9) moved else (Quat.about(off, off.norm * FIELD_GAIN * dt) * moved).unit()
    }

    /** Body rate that turns the craft to the Earth and then keeps up with the orbit. */
    private fun nadirRate(q: Quat, o: OrbitState): Vec3 {
        val n = nadir!!
        val e = q.conjugate() * Quat.fromPairs(n.face, n.along, o.r * -1.0, o.v)
        val sign = if (e.w < 0) -1.0 else 1.0; val v = Vec3(e.x, e.y, e.z) * sign
        val left = 2 * atan2(v.norm, e.w * sign)
        val follow = q.conjugate().rotate((o.r cross o.v) * (1 / (o.r dot o.r)))
        return if (v.norm < 1e-9) follow else v.unit() * min(ANGLE * left, spec.maxSlewDegS * DEG) + follow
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
