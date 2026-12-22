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

    @Test fun badLimitsAreRefused() {
        assertFailsWith<IllegalArgumentException> { LowBatteryRule(40.0, 30.0) }
        assertFailsWith<IllegalArgumentException> { LowBatteryRule(-1.0, 30.0) }
    }
}
