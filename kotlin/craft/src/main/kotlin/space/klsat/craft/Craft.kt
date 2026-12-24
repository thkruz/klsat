package space.klsat.craft

import space.klsat.core.*
import space.klsat.core.link.SpaceLinkConfig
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
    phone: PhoneHardware? = null, pictures: PictureSource? = null,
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

    private val orbit = Orbit(profile.epochUtcMs, profile.initial)

    val environment = object : EnvironmentProvider {
        override fun position(utcMs: Long) = orbit.position(utcMs)
        override fun sun(utcMs: Long): Int {
            val f = Sun.visibleFraction(orbit.at(utcMs).r, Sun.position(utcMs))
            return if (f <= 0.0) 0 else if (f < 1.0) 1 else 2
        }
        override fun simState(utcMs: Long): SimState {
            val s = orbit.at(utcMs); val q = vehicle.attitude
            return SimState(listOf(s.r.x, s.r.y, s.r.z), listOf(s.v.x, s.v.y, s.v.z), listOf(q.x, q.y, q.z, q.w))
        }
    }

    /** Attitude dynamics and power, moved on by the flight core. */
    val vehicle = Vehicle(profile, orbit, if (uses(Component.ATTITUDE, Source.PHONE)) phone!!.attitude else null)

    val attitude: AttitudeProvider? = when (inUse[Component.ATTITUDE]) {
        Source.PHONE -> phone!!.attitude
        Source.SIMULATED -> object : AttitudeProvider {
            override fun sample(): AttitudeSample {
                val q = vehicle.attitude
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

    /**
     * The onboard control. It turns a simulated body, so it runs only while the attitude and every sensor it works from are
     * simulated too: a phone's readings say nothing about that body, and a phone cannot be turned by simulated wheels.
     */
    private fun onboardModel(): OnboardModel {
        val t = vehicle.utcMs; val o = orbit.at(t)
        return OnboardModel(Sun.position(t) - o.r, MagneticField.inertial(o.r, t), o)
    }
    private val controlled = listOf(Component.ATTITUDE, Component.GYRO, Component.MAGNETOMETER, Component.SUN_SENSOR).all { uses(it, Source.SIMULATED) }
    init {
        // A phone has neither a second gyro nor a cover.
        if (CraftProfile.SPARE_GYRO in profile.equipment && uses(Component.GYRO, Source.SIMULATED)) vehicle.fit(Equipment.GYRO)
        if (CraftProfile.CAMERA_COVER in profile.equipment && uses(Component.CAMERA, Source.SIMULATED) && pictures != null) vehicle.fit(Equipment.CAMERA_COVER)
        if (profile.radio?.downlinkLowBps != null) vehicle.fit(Equipment.DOWNLINK_RATE)
        profile.control?.takeIf { controlled }?.let { spec ->
            vehicle.control = AttitudeControl(spec, profile.vehicle, profile.camera?.let { NadirSpec(it.boresight, it.up) }, ::onboardModel) {
                val s = simulatedSensors(); fun vec(a: FloatArray) = Vec3(a[0].toDouble(), a[1].toDouble(), a[2].toDouble())
                val light = vehicle.panelLight.toMutableList()
                // The sun sensor covers the face without cells.
                if (profile.vehicle.panelAreaM2[4] == 0.0) light[4] = s.lightLux!! / SunModel.SUNLIT_LX.toDouble()
                ControlInputs(vec(s.gyro!!), vec(s.mag!!) * 1e-6, light)
            }
        }
    }

    /** What the model's sensors read now, in the body frame and the units of the Sensors packet. */
    fun simulatedSensors(): SensorsSample {
        val t = vehicle.utcMs
        fun vec(v: Vec3, noise: Double, k: Int) = (v + Vec3(noise(t, k), noise(t, k + 1), noise(t, k + 2)) * noise).floats().toFloatArray()
        return SensorsSample(
            vehicle.sunSensorLux.toFloat(), 0f, null,
            vec(Vec3.ZERO, 0.02, 2),         // free fall: noise only
            vec(if (vehicle.has(Fault.GYRO_DRIFT) && vehicle.setting(Equipment.GYRO) != Equipment.GYRO_SPARE) vehicle.rate + Vec3(Fault.GYRO_DRIFT_RAD_S, 0.0, 0.0) else vehicle.rate, 0.0002, 8), vec(vehicle.fieldBodyUt, 0.1, 5), clock.monoMs(),
        )
    }

    /** Source codes in the order of the Sensors packet; no spacecraft component is a proximity sensor. */
    private val sensorSources = listOf(Component.SUN_SENSOR, Component.PRESSURE, null, Component.ACCELEROMETER, Component.GYRO, Component.MAGNETOMETER)
        .map { c -> when (c?.let { inUse[it] }) { Source.PHONE -> 1; Source.SIMULATED -> 2; else -> 0 } }

    val sensors: SensorsProvider? = if (Component.IN_SENSORS_PACKET.none { has(it) }) null else object : SensorsProvider {
        override fun sample(): SensorsSample {
            val real = if (1 in sensorSources) phone!!.sensors!!.sample() else null
            val model = simulatedSensors()
            fun <T> pick(c: Component, get: (SensorsSample) -> T?): T? = when (inUse[c]) {
                Source.PHONE -> real?.let(get); Source.SIMULATED -> get(model); else -> null
            }
            return SensorsSample(
                pick(Component.SUN_SENSOR) { it.lightLux }, pick(Component.PRESSURE) { it.pressureHpa }, null,
                pick(Component.ACCELEROMETER) { it.accel }, pick(Component.GYRO) { it.gyro }, pick(Component.MAGNETOMETER) { it.mag },
                if (real != null) real.oldestMonoMs else model.oldestMonoMs,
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
        Source.PHONE -> phone!!.camera
        // The view is fixed here, on the core's thread: the craft moves on while the picture is made.
        Source.SIMULATED -> pictures?.let { p -> object : CameraProvider { override fun capture(callback: (CaptureResult) -> Unit) {
            if (vehicle.setting(Equipment.CAMERA_COVER) != Equipment.COVER_CLOSED) return p.take(cameraView(), callback)
            val c = profile.camera
            callback(CaptureResult.Success(DarkPicture.jpeg(c?.widthPx ?: 640, c?.heightPx ?: 480)))
        } } }
        else -> null
    }

    /** What the simulated camera sees now, or null when the profile describes none. */
    fun cameraView(): CameraView? = profile.camera?.let { c ->
        val utcMs = missionUtcMs(); val q = vehicle.attitude
        CameraView(utcMs, Frames.toFixed(orbit.at(utcMs).r, utcMs), Frames.toFixed(q.rotate(c.boresight), utcMs), Frames.toFixed(q.rotate(c.up), utcMs), c.fovDeg, c.widthPx, c.heightPx)
    }

    /** Null for the modeled battery, which is part of the flight core. */
    val battery: BatteryProvider? = if (uses(Component.BATTERY, Source.PHONE)) phone!!.battery else null

    /** [base] with the capabilities and source codes of this craft. */
    fun config(base: FlightConfig) = base.copy(
        hasRotation = attitude != null, hasCamera = camera != null, hasGps = gps != null,
        hasBattery = battery != null, hasBatteryCurrent = battery != null && base.hasBatteryCurrent,
        batteryDefaultPolicy = if (uses(Component.BATTERY, Source.SIMULATED)) Policy.SIMULATED else Policy.PHYSICAL,
        attitudeSource = if (uses(Component.ATTITUDE, Source.PHONE)) 1 else 2,
        // One simulated field is enough to stop an older ground from taking the packet for measured.
        sensorsSource = if (1 in sensorSources && 2 !in sensorSources) 1 else 2, sensorSources = sensorSources,
        gpsSource = if (uses(Component.GPS, Source.PHONE)) 1 else 2,
        link = base.link?.withScid(SpaceLinkConfig.scidOf(profile.id)),
        lowBattery = profile.lowBattery, radio = profile.radio, craftId = profile.id, craftName = profile.displayName,
        hasLight = has(Component.SUN_SENSOR), hasPressure = has(Component.PRESSURE), hasProximity = false,
        hasAccel = has(Component.ACCELEROMETER), hasGyro = has(Component.GYRO), hasMag = has(Component.MAGNETOMETER),
    )
}
