package space.klsat.craft

import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.sqrt

/** Heat paths and the battery heater. Faces are +X, -X, +Y, -Y, +Z and -Z. */
data class ThermalSpec(
    val faceAreaM2: List<Double>, val faceJPerK: List<Double>, val insideJPerK: Double, val batteryJPerK: Double,
    /** Average over cells and bare surface. */
    val absorptivity: Double, val emissivity: Double,
    val faceToInsideWPerK: Double, val insideToBatteryWPerK: Double,
    val heaterW: Double, val heaterOnC: Double, val heaterOffC: Double, val initialC: Double,
)

/** Sunlight, reflected sunlight and heat of the Earth around the craft. Directions are unit vectors in body axes. */
class ThermalSurroundings(
    val toSun: Vec3, val sunlightWm2: Double, val toEarth: Vec3,
    /** Distance from the center of the Earth in Earth radii. */
    val earthDistance: Double,
    /** Sunlight reflected by the Earth below, W/m^2. */
    val albedoWm2: Double,
)

/**
 * Temperatures of the six faces, the inside and the battery, one value each. Faces take sunlight and the Earth's heat and
 * radiate to space; they exchange heat only through the inside.
 */
class Thermal(private val spec: ThermalSpec) {
    companion object {
        private const val SIGMA = 5.670374e-8
        private const val KELVIN = 273.15
        /** Mean infrared heat that the Earth gives off, and the part of sunlight that it reflects. */
        const val EARTH_IR_W_M2 = 237.0
        const val ALBEDO = 0.3

        /** Share of a flat plate's view that the Earth fills. [cosAngle] is between the plate's normal and the Earth's center. */
        fun earthView(cosAngle: Double, distance: Double): Double {
            val c = cosAngle.coerceIn(-1.0, 1.0); val h = distance; val sin = sqrt(1 - c * c)
            val edge = 1 / h                                                // sine of the Earth's angular radius
            if (c >= edge) return c / (h * h)                               // all of the Earth is in front of the plate
            if (c <= -edge) return 0.0
            val b = sqrt(h * h - 1)
            return 0.5 - asin((b / (h * sin)).coerceAtMost(1.0)) / PI +
                (c * acos((-b * c / sin).coerceIn(-1.0, 1.0)) - b * sqrt((1 - h * h * c * c).coerceAtLeast(0.0))) / (PI * h * h)
        }
    }

    var facesC = List(6) { spec.initialC }; private set
    var insideC = spec.initialC; private set
    var batteryC = spec.initialC; private set
    var heaterOn = false; private set

    fun reset() { facesC = List(6) { spec.initialC }; insideC = spec.initialC; batteryC = spec.initialC; heaterOn = false }

    /** Thermostat of the battery heater. [forced] is a commanded or a failed switch, null leaves it to the thermostat. */
    fun switchHeater(forced: Boolean?) {
        heaterOn = forced ?: (batteryC < spec.heaterOnC || heaterOn && batteryC < spec.heaterOffC)
    }

    /** Move on by [dt] seconds. [electricW] leaves each face as power; [insideW] and [batteryW] are given off as heat, the heater apart. */
    fun step(dt: Double, s: ThermalSurroundings, electricW: List<Double>, insideW: Double, batteryW: Double) {
        val facing = listOf(s.toSun.x, -s.toSun.x, s.toSun.y, -s.toSun.y, s.toSun.z, -s.toSun.z)
        val earth = listOf(s.toEarth.x, -s.toEarth.x, s.toEarth.y, -s.toEarth.y, s.toEarth.z, -s.toEarth.z)
        val inward = facesC.map { (it - insideC) * spec.faceToInsideWPerK }
        val toBattery = (insideC - batteryC) * spec.insideToBatteryWPerK
        facesC = facesC.mapIndexed { i, t ->
            val view = earthView(earth[i], s.earthDistance); val k = t + KELVIN
            val absorbed = spec.absorptivity * (facing[i].coerceAtLeast(0.0) * s.sunlightWm2 + view * s.albedoWm2) + spec.emissivity * view * EARTH_IR_W_M2
            t + dt * (spec.faceAreaM2[i] * (absorbed - spec.emissivity * SIGMA * k * k * k * k) - electricW[i] - inward[i]) / spec.faceJPerK[i]
        }
        insideC += dt * (inward.sum() + insideW - toBattery) / spec.insideJPerK
        batteryC += dt * (toBattery + batteryW + if (heaterOn) spec.heaterW else 0.0) / spec.batteryJPerK
    }
}
