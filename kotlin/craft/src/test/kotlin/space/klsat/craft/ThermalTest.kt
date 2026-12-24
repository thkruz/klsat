package space.klsat.craft

import kotlin.math.*
import kotlin.test.*

class ThermalTest {
    private val spec = CraftProfile.bundled("klsat-2")!!.vehicle.thermal

    /** The formula against adding up the visible disk of the Earth directly. */
    @Test fun earthViewMatchesDirectSummation() {
        for (h in listOf(1.05, 1.0785, 1.3, 2.0)) for (deg in 0..180 step 10) {
            val a = deg * PI / 180; val normal = Vec3(sin(a), 0.0, cos(a)); val rim = asin(1 / h); val n = 400; var sum = 0.0
            for (i in 0 until n) { val t = (i + 0.5) * rim / n
                for (j in 0 until n) { val p = (j + 0.5) * 2 * PI / n
                    sum += max(0.0, normal dot Vec3(sin(t) * cos(p), sin(t) * sin(p), cos(t))) * sin(t) * (rim / n) * (2 * PI / n) / PI } }
            assertEquals(sum, Thermal.earthView(cos(a), h), 1e-3, "distance $h, $deg deg")
        }
    }

    /** With faces tied together the body is one temperature, which the balance of sunlight and radiation gives directly. */
    @Test fun settlesWhereRadiationBalancesTheHeat() {
        val s = spec.copy(faceToInsideWPerK = 20.0, insideToBatteryWPerK = 20.0); val t = Thermal(s)
        val dark = ThermalSurroundings(Vec3(1.0, 0.0, 0.0), 1361.0, Vec3(0.0, 0.0, -1.0), 1e6, 0.0)
        repeat(400_000) { t.step(0.5, dark, List(6) { 0.0 }, 2.0, 0.5) }
        val expected = ((s.absorptivity * 1361.0 * s.faceAreaM2[0] + 2.5) / (s.emissivity * 5.670374e-8 * s.faceAreaM2.sum())).pow(0.25) - 273.15
        assertEquals(expected, (t.facesC.mapIndexed { i, c -> c * s.faceAreaM2[i] }.sum() / s.faceAreaM2.sum()), 0.5)
    }

    @Test fun heaterSwitchesBetweenItsLimits() {
        val t = Thermal(spec.copy(initialC = 9.0)); t.switchHeater(null); assertFalse(t.heaterOn)
        val cold = Thermal(spec.copy(initialC = 7.0)); cold.switchHeater(null); assertTrue(cold.heaterOn)
        cold.switchHeater(false); assertFalse(cold.heaterOn); t.switchHeater(true); assertTrue(t.heaterOn)
        t.switchHeater(null); assertTrue(t.heaterOn, "between the limits it stays as it is")
    }
}
