package space.klsat.craft

import space.klsat.core.*
import kotlin.math.*
import kotlin.test.*

/** What each failure does to a craft that has settled on the Sun, next to a healthy one. */
class FaultTest {
    private val profile = CraftProfile.bundled("klsat-2")!!
    private val t0 = profile.epochUtcMs
    private val orbit = Orbit(t0, profile.initial)
    private class Clock(val utc0: Long) : FlightClock { override fun monoMs() = 0L; override fun utcMs() = utc0 }
    private class Seen(val soc: Double, val minBattC: Double, val maxBattC: Double, val worstSun: Double, val degS: Double, val energy: Double, val rpm: Float, val heater: Double, val v: Vehicle)

    private fun fly(vararg f: Fault, orbits: Int = 5, mode: Int = 1): Seen {
        val v = Craft(profile, Clock(t0), { t0 }).vehicle; v.reset(t0); v.advanceTo(t0 + 10_000_000L, mode)
        f.forEach { assertTrue(v.setFault(it.id, true)) }
        var lo = 99.0; var hi = -99.0; var sun = 0.0; var rate = 0.0; var e = 0.0; var rpm = 0f; var heat = 0; val n = orbits * 570
        repeat(n) {
            v.advanceTo(v.utcMs + 10_000L, mode); lo = min(lo, v.batteryC); hi = max(hi, v.batteryC); rate = max(rate, v.rate.norm * 180 / PI); e += v.generationW / 360
            rpm = max(rpm, v.status().wheelRpm.maxOf { abs(it) }); if (v.thermal.heaterOn) heat++
            val r = orbit.at(v.utcMs).r; val s = Sun.position(v.utcMs)
            if (Sun.visibleFraction(r, s) == 1.0) sun = max(sun, acos((v.attitude.rotate(profile.control!!.sunAxis) dot (s - r).unit()).coerceIn(-1.0, 1.0)) * 180 / PI)
        }
        return Seen(v.socPct, lo, hi, sun, rate, e / orbits, rpm, heat.toDouble() / n, v)
    }

    private val healthy = fly()

    @Test fun healthyCraftKeepsTheBatteryInsideItsLimits() {
        assertTrue(healthy.minBattC > 5 && healthy.maxBattC < 40, "battery ${healthy.minBattC} to ${healthy.maxBattC}")
        val safe = fly(mode = 0); assertTrue(safe.minBattC > 5, "in SAFE ${safe.minBattC}")
        assertTrue(healthy.worstSun < 1.0); assertTrue(healthy.heater in 0.05..0.6, "heater on ${healthy.heater}")
        assertTrue(profile.vehicle.loadNominalW + profile.vehicle.thermal.heaterW < 3.0, "a healthy craft must stay under the ground's load caution")
    }
    @Test fun aDeadWheelLosesTheSun() { for (f in listOf(Fault.WHEEL_X, Fault.WHEEL_Y, Fault.WHEEL_Z)) assertTrue(fly(f).worstSun > 10, "$f") }
    @Test fun withoutTorquersTheWheelsFillUp() { val s = fly(Fault.TORQUERS); assertTrue(s.rpm > 5 * healthy.rpm); assertTrue(s.v.status().dipoleAm2.all { it == 0f }) }
    @Test fun aDeadPanelGivesNothingButStillSeesTheSun() {
        val s = fly(Fault.PANEL_PX); assertEquals(healthy.energy / 2, s.energy, 0.1 * healthy.energy); assertTrue(s.worstSun < 1.0)
        assertTrue(s.v.status().panelW[0] == 0f)
    }
    @Test fun heaterFaults() {
        val off = fly(Fault.HEATER_STUCK_OFF); assertEquals(0.0, off.heater); assertTrue(off.minBattC < Vehicle.CHARGE_ABOVE_C)
        val on = fly(Fault.HEATER_STUCK_ON); assertEquals(1.0, on.heater); assertTrue(on.maxBattC > healthy.maxBattC + 10)
    }
    @Test fun aDriftingGyroSpoilsThePointing() { assertTrue(fly(Fault.GYRO_DRIFT).worstSun > 5) }
    @Test fun aPowerLeakDrainsTheBattery() { assertTrue(fly(Fault.POWER_LEAK).soc < healthy.soc - 5) }

    @Test fun halfTheBatteryKeepsItsPercentageAndHalvesTheEnergy() {
        fun afterShadow(vararg f: Fault): Double {
            val v = Craft(profile, Clock(t0), { t0 }).vehicle; v.reset(t0); f.forEach { v.setFault(it.id, true) }
            assertEquals(profile.vehicle.initialSocPct, v.socPct, 1e-9); var low = 100.0
            repeat(600) { v.advanceTo(v.utcMs + 10_000L, 1); low = min(low, v.socPct) }; return profile.vehicle.initialSocPct - low
        }
        assertEquals(2.0, afterShadow(Fault.BATTERY_HALF) / afterShadow(), 0.1)
    }

    @Test fun faultsStayThroughAResetAndCanBeRepaired() {
        val v = Craft(profile, Clock(t0), { t0 }).vehicle; assertTrue(v.setFault(Fault.PANEL_PX.id, true)); v.reset(t0); assertTrue(v.has(Fault.PANEL_PX))
        assertTrue(v.setFault(Fault.PANEL_PX.id, false)); assertFalse(v.has(Fault.PANEL_PX)); assertFalse(v.setFault(99, true)); assertFalse(v.setFault(0, true))
    }

    @Test fun tickLengthDoesNotChangeTheTemperatures() {
        fun run(tick: Long): Vehicle { val v = Craft(profile, Clock(t0), { t0 }).vehicle; v.reset(t0); v.setFault(Fault.POWER_LEAK.id, true); while (v.utcMs < t0 + 6_000_000) v.advanceTo(v.utcMs + tick, 1); return v }
        val a = run(250); val b = run(60_000); assertEquals(a.batteryC, b.batteryC, 1e-9); assertEquals(a.thermal.facesC, b.thermal.facesC); assertEquals(a.socPct, b.socPct, 1e-9)
    }
}
