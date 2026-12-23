package space.klsat.craft

import space.klsat.core.*
import kotlin.math.*
import kotlin.test.*

/** Onboard autonomy, judged by the true state that the control itself never sees. */
class ControlTest {
    private val base = CraftProfile.bundled("klsat-2")!!
    private val t0 = base.epochUtcMs
    private val orbit = Orbit(t0, base.initial)
    private class Clock(val utc0: Long) : FlightClock { override fun monoMs() = 0L; override fun utcMs() = utc0 }
    private fun craft(p: CraftProfile = base) = Craft(p, Clock(t0), { t0 }).also { it.vehicle.reset(t0) }
    private fun Vehicle.run(s: Int, mode: Int = 1) = advanceTo(utcMs + s * 1000L, mode)
    private fun Vehicle.degS() = rate.norm * 180 / PI
    private fun Vehicle.trueSunAngle(): Double {
        val toSun = (Sun.position(utcMs) - orbit.at(utcMs).r).unit()
        return acos((attitude.rotate(base.control!!.sunAxis) dot toSun).coerceIn(-1.0, 1.0)) * 180 / PI
    }
    private fun Vehicle.lit() = Sun.visibleFraction(orbit.at(utcMs).r, Sun.position(utcMs)) == 1.0

    @Test fun findsAndHoldsTheSun() {
        val v = craft().vehicle; var t = 0
        while (v.control!!.mode != AttitudeControl.SUN_POINTING && t < 10_800) { v.run(10); t += 10 }
        println("sun pointing after $t s")
        assertTrue(t < 10_800, "never started to point"); v.run(1800)
        var worst = 0.0; var fastest = 0.0; var wheel = 0f; var lowest = 100.0
        repeat(1440) {
            v.run(60); if (v.lit()) worst = max(worst, v.trueSunAngle())
            fastest = max(fastest, v.degS()); wheel = max(wheel, v.status().wheelRpm.maxOf { abs(it) }); lowest = min(lowest, v.socPct)
        }
        println("worst sun angle $worst deg, fastest $fastest deg/s, wheel $wheel rpm, lowest $lowest %, end ${v.socPct} %")
        assertTrue(worst < 5, "$worst deg off the Sun"); assertTrue(wheel < 4000, "wheels at $wheel rpm"); assertTrue(lowest > 60)
        assertEquals(v.trueSunAngle(), v.control!!.sunAngleDeg!!, 3.0)
    }

    @Test fun aMoveInTimeKeepsThePointingAndTheCharge() {
        for (target in listOf(Pointing.NADIR, Pointing.SUN)) for (hours in listOf(-30.0, 0.8, 5.0, 24.0)) {
            val v = craft().vehicle; v.run(9000); assertTrue(v.setPointing(target)); v.run(3000)
            fun off() = if (target == Pointing.NADIR) v.trueNadirAngle() else v.trueSunAngle()
            val before = off(); val soc = v.socPct; val to = v.utcMs + (hours * 3_600_000).toLong()
            v.moveTo(to)
            assertEquals(to, v.utcMs); assertEquals(soc, v.socPct); assertEquals(before, off(), 0.1, "target $target, $hours h")
            repeat(20) { v.run(30); if (target == Pointing.NADIR || v.lit()) assertTrue(off() < 5, "target $target, $hours h: ${off()} deg off after the move") }
            assertNotEquals(AttitudeControl.DETUMBLE, v.control!!.mode)
        }
    }

    @Test fun stopsAFastTumbleWithTheTorquersAlone() {
        val v = craft(base.copy(tumbleDegS = 10.0)).vehicle; var t = 0
        while (v.control!!.mode == AttitudeControl.DETUMBLE && t < 86_400) {
            assertEquals(listOf(0f, 0f, 0f), v.status().wheelRpm); v.run(60); t += 60
        }
        println("10 deg/s stopped after $t s")
        assertTrue(t < 43_200, "still ${v.degS()} deg/s"); v.run(3600); assertTrue(v.degS() < 0.5)
    }

    @Test fun startsOverWhenSomethingSpinsItUp() {
        val c = craft(); val v = c.vehicle; v.run(9000); assertNotEquals(AttitudeControl.DETUMBLE, v.control!!.mode)
        val control = v.control!!; v.control = null
        v.wheelTorqueNm = Vec3(0.0002, 0.0, 0.0); v.run(3); v.control = control
        assertTrue(v.degS() > 1.5, "${v.degS()} deg/s"); v.run(2); assertEquals(AttitudeControl.DETUMBLE, control.mode)
        v.run(10_000); assertTrue(control.mode >= AttitudeControl.SUN_POINTING); assertTrue(v.degS() < 0.5)
    }

    @Test fun pointingGivesMorePowerThanTumbling() {
        fun energy(c: Craft): Double { c.vehicle.run(10_000); var e = 0.0; repeat(570) { c.vehicle.run(10); e += c.vehicle.generationW * 10 / 3600 }; return e }
        val pointed = energy(craft()); val tumbling = energy(craft(base.copy(control = null)))
        println("energy per orbit: pointed $pointed Wh, tumbling $tumbling Wh")
        assertTrue(pointed > 1.3 * tumbling)
    }

    @Test fun aPhonePartInTheLoopTurnsControlOff() {
        for (c in listOf(Component.ATTITUDE, Component.GYRO, Component.MAGNETOMETER, Component.SUN_SENSOR)) {
            val v = craft(base.copy(sources = base.sources + (c to Source.NONE))).vehicle
            assertNull(v.control, "without $c"); assertEquals(0, v.status().controlMode); assertTrue(v.status().sunAngleDeg.isNaN())
        }
    }

    @Test fun controlDoesNotDependOnTheTickLength() {
        val a = craft().vehicle; a.run(6000)
        val b = craft().vehicle; repeat(600) { b.run(10) }
        assertEquals(a.attitude, b.attitude); assertEquals(a.wheelMomentum, b.wheelMomentum)
    }

    private fun Vehicle.trueNadirAngle() = acos((attitude.rotate(base.camera!!.boresight) dot orbit.at(utcMs).r.unit() * -1.0).coerceIn(-1.0, 1.0)) * 180 / PI
    /** Angle between the top of the picture and the flight direction. */
    private fun Vehicle.trueTopAngle() = acos((attitude.rotate(base.camera!!.up) dot orbit.at(utcMs).v.unit()).coerceIn(-1.0, 1.0)) * 180 / PI

    @Test fun holdsTheCameraOnTheEarthThroughSunAndShadow() {
        val v = craft().vehicle; v.run(9000); assertTrue(v.setPointing(Pointing.NADIR)); var t = 0
        while (v.trueNadirAngle() > 1 && t < 3600) { v.run(10); t += 10 }
        println("nadir after $t s"); assertTrue(t < 1200, "$t s to turn"); v.run(600)
        var worst = 0.0; var top = 0.0; var wheel = 0f; var shadow = 0; var lowest = 100.0
        repeat(1440) {
            v.run(60); worst = max(worst, v.trueNadirAngle()); top = max(top, v.trueTopAngle()); if (!v.lit()) shadow++
            wheel = max(wheel, v.status().wheelRpm.maxOf { abs(it) }); lowest = min(lowest, v.socPct)
        }
        println("worst nadir angle $worst deg, top $top deg, wheel $wheel rpm, $shadow min of shadow, lowest $lowest %")
        assertTrue(shadow > 100); assertTrue(worst < 2, "$worst deg off nadir"); assertTrue(top < 3, "$top deg off the flight direction"); assertTrue(wheel < 4000)
        assertEquals(AttitudeControl.NADIR_POINTING, v.status().controlMode); assertEquals(Pointing.NADIR, v.status().pointing)
        assertEquals(v.trueNadirAngle(), v.status().nadirAngleDeg.toDouble(), 1.0)
        assertTrue(v.setPointing(Pointing.SUN)); v.run(1200); while (!v.lit()) v.run(60); v.run(900)
        assertTrue(v.trueSunAngle() < 5, "${v.trueSunAngle()} deg off the Sun after turning back")
    }

    /** The magnetorquers cannot slow a turn about the magnetic field, so the wheels have to take a slow one over. */
    @Test fun aimsTheCameraSoonAfterReleaseWhateverTheTumble() {
        for (axis in listOf(Vec3(1.0, 0.0, 0.0), Vec3(0.0, 1.0, 0.0), Vec3(0.0, 0.0, 1.0), Vec3(-0.1, 0.5, -0.86))) {
            val v = craft(base.copy(tumbleAxis = axis.unit(), tumbleDegS = 0.8)).vehicle; assertTrue(v.setPointing(Pointing.NADIR)); var t = 0
            while (v.trueNadirAngle() > 3 && t < 7200) { v.run(10); t += 10 }
            println("tumble about $axis: camera on the Earth after $t s"); assertTrue(t < 1200, "$t s about $axis")
        }
    }

    @Test fun driftsWithIdleActuatorsWhenAimingIsOff() {
        val v = craft().vehicle; v.run(9000); val h = v.wheelMomentum; assertTrue(v.setPointing(Pointing.OFF)); v.run(60)
        assertEquals(AttitudeControl.DRIFT, v.status().controlMode); assertEquals(listOf(0f, 0f, 0f), v.status().dipoleAm2); assertTrue((v.wheelMomentum - h).norm < 1e-6)
        var fastest = 0.0; var away = 0.0; repeat(1440) { v.run(60); fastest = max(fastest, v.degS()); away = max(away, v.trueSunAngle()) }
        println("drift: fastest $fastest deg/s, up to $away deg off the Sun, ${v.socPct} %")
        assertTrue(away > 30, "it still holds the Sun"); assertTrue(fastest < 2, "$fastest deg/s")
    }

    @Test fun nadirWaitsForTheFirstSunlight() {
        val inputs = ControlInputs(Vec3.ZERO, Vec3(2e-5, 0.0, 0.0), List(6) { 0.0 }); val o = orbit.at(t0)
        val c = AttitudeControl(base.control!!, base.vehicle, NadirSpec(base.camera!!.boresight, base.camera!!.up), { OnboardModel(Vec3(1.0, 0.0, 0.0), Vec3(0.0, 1.0, 0.0), o) }) { inputs }
        val v = craft().vehicle; assertTrue(c.aim(Pointing.NADIR)); c.step(v, 1.0)
        assertEquals(AttitudeControl.NO_SUN, c.mode); assertNull(c.nadirAngleDeg); assertEquals(0.0, v.wheelTorqueNm.norm)
    }

    @Test fun onlyPossibleTargetsAreTaken() {
        val v = craft().vehicle; assertFalse(v.setPointing(3)); assertFalse(v.setPointing(-1)); assertEquals(Pointing.SUN, v.control!!.target)
        val blind = craft(base.copy(camera = null)).vehicle; assertFalse(blind.setPointing(Pointing.NADIR)); assertTrue(blind.setPointing(Pointing.OFF))
        val phone = craft(base.copy(sources = base.sources + (Component.GYRO to Source.NONE))).vehicle; assertFalse(phone.canPoint); assertFalse(phone.setPointing(Pointing.SUN))
    }

    @Test fun rotationFromTwoDirections() {
        for (k in 0..40) {
            val q = Quat.about(Vec3(sin(k * 1.3), cos(k * 0.7), sin(k * 2.1 + 1)), k * 0.16); val a = Vec3(0.3, -0.5, 0.8).unit(); val b = Vec3(1.0, 0.2, -0.1)
            val found = Quat.fromPairs(a, b, q.rotate(a), q.rotate(b)); val d = q.conjugate() * found
            assertEquals(1.0, abs(d.w), 1e-9, "turn $k")
        }
    }

    @Test fun badLimitsAreRefused() {
        assertFailsWith<IllegalArgumentException> { LowBatteryRule(40.0, 30.0) }
        assertFailsWith<IllegalArgumentException> { LowBatteryRule(-1.0, 30.0) }
    }
}
