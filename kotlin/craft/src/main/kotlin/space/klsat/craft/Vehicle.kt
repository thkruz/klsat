package space.klsat.craft

import space.klsat.core.AttitudeProvider
import space.klsat.core.Equipment
import space.klsat.core.Pointing
import space.klsat.core.SunModel
import space.klsat.core.VehicleModel
import space.klsat.core.VehicleStatus
import kotlin.math.PI
import kotlin.math.abs

/** Body, actuators and power system of a spacecraft. Axes are body axes, and the inertia tensor is diagonal in them. */
data class VehicleSpec(
    val inertiaKgM2: Vec3, val residualDipoleAm2: Vec3,
    /** One wheel per axis: rotor inertia and its limits. */
    val wheelInertiaKgM2: Double, val wheelMaxRpm: Double, val wheelMaxTorqueNm: Double,
    val torquerMaxDipoleAm2: Double,
    /** Cell area on +X, -X, +Y, -Y, +Z and -Z. */
    val panelAreaM2: List<Double>,
    /** From sunlight on the cells to power at the bus. */
    val panelEfficiency: Double,
    val capacityWh: Double, val initialSocPct: Double, val chargeEfficiency: Double,
    val loadSafeW: Double, val loadNominalW: Double,
    val thermal: ThermalSpec,
)

/**
 * Attitude dynamics, power and temperatures, integrated together because the attitude decides what the panels give and
 * which faces are warm.
 *
 * It moves in fixed steps from [reset], so the result does not depend on how often it is asked. Disturbances are the
 * gravity gradient and the residual magnetic dipole; there is no drag or solar pressure. With [phoneAttitude] the phone's
 * orientation is the attitude, and the dynamics and actuators do not turn the body.
 */
class Vehicle(private val profile: CraftProfile, private val orbit: Orbit, private val phoneAttitude: AttitudeProvider? = null) : VehicleModel {
    companion object {
        const val STEP_MS = 250L
        /** Orbit, Sun and field are refreshed once per this many steps. */
        private const val ENV_STEPS = 4
        private const val MU = 398_600.4418
        private const val AU_KM = 149_597_870.7
        /** Sunlight at one astronomical unit, W/m^2. */
        const val SOLAR_W_M2 = 1361.0
        private const val BATTERY_OHM = 0.05
        /** The battery takes no charge below this temperature; charging a frozen lithium cell ruins it. */
        const val CHARGE_ABOVE_C = 0.0

        /** Gravity gradient torque in N m, for the position [rBody] in km from the Earth's center, in body axes. */
        fun gravityGradient(rBody: Vec3, inertia: Vec3): Vec3 {
            val u = rBody.unit(); val d = rBody.norm
            return (u cross Vec3(inertia.x * u.x, inertia.y * u.y, inertia.z * u.z)) * (3 * MU / (d * d * d))
        }

        /** Panel power per face (+X, -X, +Y, -Y, +Z, -Z) for the unit vector to the Sun in body axes and sunlight in W/m^2. */
        fun panelPower(toSunBody: Vec3, sunlightWm2: Double, areaM2: List<Double>, efficiency: Double): List<Double> {
            val s = toSunBody; val facing = listOf(s.x, -s.x, s.y, -s.y, s.z, -s.z)
            return facing.mapIndexed { i, c -> c.coerceAtLeast(0.0) * areaM2[i] * sunlightWm2 * efficiency }
        }
    }

    private val spec = profile.vehicle
    private val maxWheelMomentum = spec.wheelInertiaKgM2 * spec.wheelMaxRpm * 2 * PI / 60

    /** Commanded motor torque on the wheels, N m; the body feels the opposite. Held until changed. */
    var wheelTorqueNm = Vec3.ZERO
        set(v) { field = v.clamp(spec.wheelMaxTorqueNm) }
    /** Commanded magnetorquer dipole, A m^2. Held until changed. */
    var dipoleAm2 = Vec3.ZERO
        set(v) { field = v.clamp(spec.torquerMaxDipoleAm2) }

    /** The onboard control, called once a second of mission time; null leaves the actuators to the caller. */
    var control: AttitudeControl? = null

    val thermal = Thermal(spec.thermal)
    private val faults = java.util.EnumSet.noneOf(Fault::class.java)
    fun has(f: Fault) = f in faults
    /** Faults belong to the hardware, so they stay through [reset]. */
    override fun setFault(id: Int, active: Boolean): Boolean {
        val f = Fault.of(id) ?: return false
        if (f == Fault.BATTERY_HALF && active != has(f)) socWh *= if (active) 0.5 else 2.0
        if (active) faults.add(f) else faults.remove(f)
        return true
    }
    override val canPoint get() = control != null
    override fun setPointing(target: Int) = control?.aim(target) ?: false

    /** Every craft with a thermal model has the heater; [fit] adds the rest. Settings stay through [reset], like the pointing target. */
    private val settings = IntArray(Equipment.COUNT) { if (it + 1 == Equipment.HEATER) Equipment.HEATER_AUTO else Equipment.NOT_FITTED }
    /** Add equipment that this craft carries. */
    fun fit(item: Int) { settings[item - 1] = 0 }
    override val equipment get() = settings.toList()
    fun setting(item: Int) = settings[item - 1]
    override fun setEquipment(item: Int, setting: Int): Boolean {
        if (item !in 1..Equipment.COUNT || settings[item - 1] == Equipment.NOT_FITTED || setting !in 0 until Equipment.SETTINGS[item - 1]) return false
        if (item == Equipment.DOWNLINK_RATE && setting == Equipment.RATE_RELAY && profile.radio?.downlinkRelayBps == null) return false
        settings[item - 1] = setting
        return true
    }
    private val capacityWh get() = if (has(Fault.BATTERY_HALF)) spec.capacityWh / 2 else spec.capacityWh

    private var started = false
    /** Mission time of the state. */
    var utcMs = 0L; private set
    /** Body to inertial. */
    var attitude = Quat.IDENTITY; private set
    /** Body rate in body axes, rad/s. */
    var rate = Vec3.ZERO; private set
    /** Wheel momentum in body axes, N m s. */
    var wheelMomentum = Vec3.ZERO; private set
    private var steps = 0L
    private var socWh = 0.0
    private var batteryW = 0.0
    private var panels = List(6) { 0.0 }
    /** Panel power before faults. */
    private var light = List(6) { 0.0 }
    private var baseLoadW = 0.0
    private var phoneMono = 0L

    private var position = Vec3.ZERO
    private var fieldT = Vec3.ZERO
    private var toSun = Vec3.ZERO
    private var sunFraction = 0.0
    private var sunlightWm2 = 0.0

    override fun reset(utcMs: Long) {
        started = true; this.utcMs = utcMs; steps = 0
        attitude = Quat.IDENTITY; rate = profile.tumbleAxis * (profile.tumbleDegS * PI / 180); wheelMomentum = Vec3.ZERO
        wheelTorqueNm = Vec3.ZERO; dipoleAm2 = Vec3.ZERO
        socWh = spec.initialSocPct / 100 * capacityWh; baseLoadW = spec.loadSafeW; phoneMono = 0; thermal.reset()
        followPhone(); refreshSurroundings(); updatePower(0.0); control?.reset()
    }

    /**
     * Battery, heat, wheels and body rate stay. The attitude stays the same relative to what the craft points at: to the Earth and the
     * flight direction, or to the Sun and the orbit plane. So a craft that was pointing still points.
     */
    override fun moveTo(utcMs: Long) {
        if (!started) return reset(utcMs)
        val before = pointingFrame(this.utcMs)
        this.utcMs = utcMs; refreshSurroundings()
        if (phoneAttitude == null) {
            val turn = pointingFrame(utcMs) * before.conjugate()
            attitude = (turn * attitude).unit(); control?.moved(turn, attitude.conjugate().rotate(toSun))
        }
        followPhone(); updatePower(0.0)
    }

    private fun pointingFrame(utcMs: Long): Quat {
        val o = orbit.at(utcMs); val x = Vec3(1.0, 0.0, 0.0); val y = Vec3(0.0, 1.0, 0.0)
        return if (control?.target == Pointing.NADIR) Quat.fromPairs(x, y, o.r * -1.0, o.v) else Quat.fromPairs(x, y, Sun.position(utcMs) - o.r, o.r cross o.v)
    }

    override fun advanceTo(utcMs: Long, mode: Int) {
        if (!started) reset(utcMs)
        baseLoadW = if (mode == 1) spec.loadNominalW else spec.loadSafeW
        followPhone()
        while (this.utcMs + STEP_MS <= utcMs) {
            val dt = STEP_MS / 1000.0
            if (steps % ENV_STEPS == 0L) { refreshSurroundings(); updatePower(0.0); updateHeat(ENV_STEPS * dt); control?.step(this, ENV_STEPS * dt) }
            if (phoneAttitude == null) turn(dt)
            updatePower(dt)
            steps++; this.utcMs += STEP_MS
        }
        updatePower(0.0)
    }

    private fun refreshSurroundings() {
        position = orbit.at(utcMs).r; fieldT = MagneticField.inertial(position, utcMs) * 1e-9
        val sun = Sun.position(utcMs); val d = sun - position
        toSun = d.unit(); sunFraction = Sun.visibleFraction(position, sun)
        sunlightWm2 = SOLAR_W_M2 * sunFraction * (AU_KM / d.norm) * (AU_KM / d.norm)
    }

    /** Take the phone's orientation, with the body rate from its last two samples. */
    private fun followPhone() {
        val s = phoneAttitude?.sample() ?: return
        val q = Quat(s.qx.toDouble(), s.qy.toDouble(), s.qz.toDouble(), s.qw.toDouble())
        if (q.norm < 0.5 || s.sampleMonoMs == phoneMono) return
        val dt = (s.sampleMonoMs - phoneMono) / 1000.0; val now = q.unit()
        rate = if (phoneMono == 0L || dt <= 0 || dt > 5) Vec3.ZERO else {
            val d = attitude.conjugate() * now; val k = (if (d.w < 0) -2.0 else 2.0) / dt
            Vec3(d.x * k, d.y * k, d.z * k)
        }
        attitude = now; phoneMono = s.sampleMonoMs
    }

    private class State(val q: Quat, val w: Vec3, val h: Vec3)

    private fun turn(dt: Double) {
        val i = spec.inertiaKgM2
        // A wheel at its speed limit takes no more torque in that direction.
        fun motor(torque: Double, h: Double) = if (abs(h) >= maxWheelMomentum && torque * h > 0) 0.0 else torque
        val hDot = Vec3(
            if (has(Fault.WHEEL_X)) 0.0 else motor(wheelTorqueNm.x, wheelMomentum.x),
            if (has(Fault.WHEEL_Y)) 0.0 else motor(wheelTorqueNm.y, wheelMomentum.y),
            if (has(Fault.WHEEL_Z)) 0.0 else motor(wheelTorqueNm.z, wheelMomentum.z),
        )
        val dipole = coilDipole + spec.residualDipoleAm2
        fun rates(s: State): State {
            val toBody = s.q.conjugate()
            val torque = gravityGradient(toBody.rotate(position), i) + (dipole cross toBody.rotate(fieldT)) - hDot -
                (s.w cross (Vec3(i.x * s.w.x, i.y * s.w.y, i.z * s.w.z) + s.h))
            val qd = s.q * Quat(s.w.x / 2, s.w.y / 2, s.w.z / 2, 0.0)
            return State(qd, Vec3(torque.x / i.x, torque.y / i.y, torque.z / i.z), hDot)
        }
        val s = State(attitude, rate, wheelMomentum)
        fun ahead(k: State, f: Double) = State(s.q + k.q * f, s.w + k.w * f, s.h + k.h * f)
        val a = rates(s); val b = rates(ahead(a, dt / 2)); val c = rates(ahead(b, dt / 2)); val d = rates(ahead(c, dt))
        attitude = (s.q + (a.q + b.q * 2.0 + c.q * 2.0 + d.q) * (dt / 6)).unit()
        rate = s.w + (a.w + b.w * 2.0 + c.w * 2.0 + d.w) * (dt / 6)
        wheelMomentum = (s.h + hDot * dt).clamp(maxWheelMomentum)
    }

    /** What the torquers really give. */
    private val coilDipole get() = if (has(Fault.TORQUERS)) Vec3.ZERO else dipoleAm2

    private fun updateHeat(dt: Double) {
        val toBody = attitude.conjugate(); val up = position.unit(); val distance = position.norm / Orbit.RE
        val s = ThermalSurroundings(toBody.rotate(toSun), sunlightWm2, toBody.rotate(up * -1.0), distance,
            Thermal.ALBEDO * SOLAR_W_M2 * (up dot toSun).coerceAtLeast(0.0))
        // Power that nobody takes stays in the panels as heat.
        val used = if (generationW > 0) ((loadW + batteryW) / generationW).coerceIn(0.0, 1.0) else 0.0
        val lost = if (batteryW > 0) batteryW * (1 - spec.chargeEfficiency) else amps * amps * BATTERY_OHM
        thermal.step(dt, s, panels.map { it * used }, loadW - heaterW, lost)
        // A failed switch does not follow the command.
        thermal.switchHeater(when {
            has(Fault.HEATER_STUCK_OFF) -> false
            has(Fault.HEATER_STUCK_ON) -> true
            else -> when (setting(Equipment.HEATER)) { Equipment.HEATER_ON -> true; Equipment.HEATER_OFF -> false; else -> null }
        })
    }
    private val heaterW get() = if (thermal.heaterOn) spec.thermal.heaterW else 0.0

    private fun updatePower(dt: Double) {
        loadW = baseLoadW + heaterW + if (has(Fault.POWER_LEAK)) Fault.POWER_LEAK_W else 0.0
        light = panelPower(attitude.conjugate().rotate(toSun), sunlightWm2, spec.panelAreaM2, spec.panelEfficiency)
        panels = light.mapIndexed { i, w -> if (i == 0 && has(Fault.PANEL_PX) || i == 2 && has(Fault.PANEL_PY)) 0.0 else w }
        generationW = panels.sum()
        val net = generationW - loadW
        // A full or frozen battery takes no charge: the panels then give only what the loads use.
        batteryW = if (net > 0 && (socWh >= capacityWh || thermal.batteryC < CHARGE_ABOVE_C) || net < 0 && socWh <= 0.0) 0.0 else net
        socWh = (socWh + batteryW * (if (batteryW > 0) spec.chargeEfficiency else 1.0) * dt / 3600).coerceIn(0.0, capacityWh)
    }

    override var generationW = 0.0; private set
    override var loadW = 0.0; private set
    override val socPct get() = socWh / capacityWh * 100
    override val batteryC get() = thermal.batteryC
    private val openCircuitV get() = 3.4 + 0.8 * socPct / 100
    override val amps get() = batteryW / openCircuitV
    override val volts get() = openCircuitV + amps * BATTERY_OHM
    /** The sensor looks along +Z. */
    override val sunSensorLux get() = SunModel.SUNLIT_LX * sunFraction * attitude.conjugate().rotate(toSun).z.coerceAtLeast(0.0)

    /** Light sensors beside the cells, relative to a face square to full sunlight: +X, -X, +Y, -Y, +Z, -Z. Zero for a face without cells. */
    val panelLight get() = light.mapIndexed { i, w -> if (spec.panelAreaM2[i] > 0) w / (spec.panelAreaM2[i] * spec.panelEfficiency * SOLAR_W_M2) else 0.0 }

    /** Magnetic field in body axes, microtesla. */
    val fieldBodyUt get() = attitude.conjugate().rotate(fieldT) * 1e6

    override fun status() = VehicleStatus(
        wheelRpm = (wheelMomentum * (60 / (2 * PI) / spec.wheelInertiaKgM2)).floats(), dipoleAm2 = coilDipole.floats(),
        panelW = panels.map { it.toFloat() }, controlMode = control?.mode ?: AttitudeControl.OFF,
        sunAngleDeg = control?.sunAngleDeg?.toFloat() ?: Float.NaN,
        tempC = (thermal.facesC + thermal.insideC).map { it.toFloat() }, heaterOn = thermal.heaterOn,
        pointing = control?.target ?: Pointing.OFF, nadirAngleDeg = control?.nadirAngleDeg?.toFloat() ?: Float.NaN,
    )
}
