package space.klsat.craft

import space.klsat.core.*
import kotlin.math.PI
import kotlin.math.sin

/** The hardware an Android host offers. Leave out what the phone does not have. */
class PhoneHardware(
    val attitude: AttitudeProvider? = null, val sensors: SensorsProvider? = null,
    /** The components of the Sensors packet that this phone really has. */
    val sensorComponents: Set<Component> = emptySet(),
    val gps: GpsProvider? = null, val netPos: NetPosProvider? = null, val camera: CameraProvider? = null, val battery: BatteryProvider? = null,
)

/**
 * A spacecraft built from a [CraftProfile]: its environment, and for every component an adapter to the model or to the
 * phone. The flight core sees only the ordinary provider interfaces and the source codes in [config].
 *
 * [missionUtcMs] is the mission clock (see [FlightCore.missionUtcMs]). Everything simulated here is a function of it, so
 * the orbit, the attitude and the sensors stay consistent at any schedule rate.
 */
class Craft(
    val profile: CraftProfile, private val clock: FlightClock, private val missionUtcMs: () -> Long,
    phone: PhoneHardware? = null, simulatedCamera: CameraProvider? = null,
) {
    /** The source in use per component after AUTO is settled: SIMULATED, PHONE or NONE. */
    val inUse: Map<Component, Source> = Component.entries.associateWith { c ->
        val onPhone = when (c) {
            Component.ATTITUDE -> phone?.attitude != null
            Component.GPS -> phone?.gps != null
            Component.CAMERA -> phone?.camera != null
            Component.BATTERY -> phone?.battery != null
            else -> phone?.sensors != null && c in phone.sensorComponents
        }
        when (profile.sources.getValue(c)) {
            Source.AUTO -> if (onPhone) Source.PHONE else Source.SIMULATED
            Source.PHONE -> if (onPhone) Source.PHONE else Source.NONE
            else -> profile.sources.getValue(c)
        }
    }
    private fun uses(c: Component, s: Source) = inUse[c] == s
    private fun has(c: Component) = inUse[c] != Source.NONE

    init {
        // Telemetry must not call a modeled value measured, and the packet can name one source only.
        val mixed = Component.IN_SENSORS_PACKET.filter { has(it) }.groupBy { inUse[it] }
        require(mixed.size <= 1) {
            "the Sensors packet has one source field, but " + mixed.entries.joinToString(" and ") { (s, c) -> "${c.map { it.key }} use $s" }
        }
    }

    private val orbit = Orbit(profile.epochUtcMs, profile.initial)

    val environment = object : EnvironmentProvider {
        override fun position(utcMs: Long) = orbit.position(utcMs)
        override fun sun(utcMs: Long): Int {
            val f = Sun.visibleFraction(orbit.at(utcMs).r, Sun.position(utcMs))
            return if (f <= 0.0) 0 else if (f < 1.0) 1 else 2
        }
    }

    /** Body to inertial. */
    fun attitudeAt(utcMs: Long): Quat {
        val turns = (utcMs - profile.epochUtcMs) / 1000.0 * profile.tumbleDegS / 360
        return Quat.about(profile.tumbleAxis, (turns % 1.0) * 2 * PI)
    }

    val attitude: AttitudeProvider? = when (inUse[Component.ATTITUDE]) {
        Source.PHONE -> phone!!.attitude
        Source.SIMULATED -> object : AttitudeProvider {
            override fun sample(): AttitudeSample {
                val q = attitudeAt(missionUtcMs())
                return AttitudeSample(q.x.toFloat(), q.y.toFloat(), q.z.toFloat(), q.w.toFloat(), clock.monoMs())
            }
        }
        else -> null
    }

    /** Repeatable noise between -1 and 1 that changes once per mission second. */
    private fun noise(utcMs: Long, k: Int): Double {
        val x = sin(utcMs / 1000 % 100_000 * 12.9898 + k * 78.233) * 43758.5453
        return (x - Math.floor(x)) * 2 - 1
    }

    /** All sensor readings of the model at one mission time, in the body frame and the units of the Sensors packet. */
    fun sensorsAt(utcMs: Long): SensorsSample {
        val toBody = attitudeAt(utcMs).conjugate(); val r = orbit.at(utcMs).r
        fun vec(c: Component, v: Vec3, noise: Double, k: Int) = if (!has(c)) null else
            floatArrayOf((v.x + noise * noise(utcMs, k)).toFloat(), (v.y + noise * noise(utcMs, k + 1)).toFloat(), (v.z + noise * noise(utcMs, k + 2)).toFloat())
        val sun = Sun.position(utcMs); val toSun = toBody.rotate((sun - r).unit())
        val lux = SunModel.SUNLIT_LX * Sun.visibleFraction(r, sun) * toSun.z.coerceAtLeast(0.0)
        return SensorsSample(
            if (has(Component.SUN_SENSOR)) lux.toFloat() else null, if (has(Component.PRESSURE)) 0f else null, null,
            vec(Component.ACCELEROMETER, Vec3(0.0, 0.0, 0.0), 0.02, 2),         // free fall: noise only
            vec(Component.GYRO, profile.tumbleAxis * (profile.tumbleDegS * PI / 180), 0.0002, 8),
            vec(Component.MAGNETOMETER, toBody.rotate(MagneticField.inertial(r, utcMs)) * 1e-3, 0.1, 5),
            clock.monoMs(),
        )
    }

    private val sensorsSource = if (Component.IN_SENSORS_PACKET.any { uses(it, Source.PHONE) }) Source.PHONE else Source.SIMULATED

    val sensors: SensorsProvider? = if (Component.IN_SENSORS_PACKET.none { has(it) }) null else object : SensorsProvider {
        override fun sample(): SensorsSample? {
            if (sensorsSource == Source.SIMULATED) return sensorsAt(missionUtcMs())
            val s = phone!!.sensors!!.sample() ?: return null
            // Proximity belongs to the phone and to no spacecraft component.
            return SensorsSample(
                s.lightLux.takeIf { has(Component.SUN_SENSOR) }, s.pressureHpa.takeIf { has(Component.PRESSURE) }, null,
                s.accel.takeIf { has(Component.ACCELEROMETER) }, s.gyro.takeIf { has(Component.GYRO) },
                s.mag.takeIf { has(Component.MAGNETOMETER) }, s.oldestMonoMs,
            )
        }
    }

    val gps: GpsProvider? = when (inUse[Component.GPS]) {
        Source.PHONE -> phone!!.gps
        Source.SIMULATED -> object : GpsProvider {
            @Volatile private var active = false
            override fun setActive(active: Boolean) { this.active = active }
            override fun sample(): GpsSample {
                if (!active) return GpsSample(GpsState.OFF, 0, 0, null, null, null, null, null, null)
                val p = orbit.position(missionUtcMs())
                return GpsSample(GpsState.FIX_3D, 12, 9, 40f, 5f, 0L, p.latDeg, p.lonDeg, p.altKm * 1000)
            }
        }
        else -> null
    }
    /** Wi-Fi positioning comes only with the phone's receiver. */
    val netPos: NetPosProvider? = if (uses(Component.GPS, Source.PHONE)) phone!!.netPos else null

    val camera: CameraProvider? = when (inUse[Component.CAMERA]) {
        Source.PHONE -> phone!!.camera; Source.SIMULATED -> simulatedCamera; else -> null
    }

    /** Null for the modeled battery, which is part of the flight core. */
    val battery: BatteryProvider? = if (uses(Component.BATTERY, Source.PHONE)) phone!!.battery else null

    /** [base] with the capabilities and source codes of this craft. */
    fun config(base: FlightConfig) = base.copy(
        hasRotation = attitude != null, hasCamera = camera != null, hasGps = gps != null,
        hasBattery = battery != null, hasBatteryCurrent = battery != null && base.hasBatteryCurrent,
        batteryDefaultPolicy = if (uses(Component.BATTERY, Source.SIMULATED)) Policy.SIMULATED else Policy.PHYSICAL,
        attitudeSource = if (uses(Component.ATTITUDE, Source.PHONE)) 1 else 2,
        sensorsSource = if (sensorsSource == Source.PHONE) 1 else 2,
        hasLight = has(Component.SUN_SENSOR), hasPressure = has(Component.PRESSURE), hasProximity = false,
        hasAccel = has(Component.ACCELEROMETER), hasGyro = has(Component.GYRO), hasMag = has(Component.MAGNETOMETER),
    )
}
