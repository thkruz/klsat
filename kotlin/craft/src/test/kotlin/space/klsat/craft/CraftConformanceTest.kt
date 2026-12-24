package space.klsat.craft

import space.klsat.core.FlightClock
import space.klsat.core.Json
import java.io.File
import kotlin.math.*
import kotlin.test.*

/** The shared physics cases of `conformance/craft`. The format is in `conformance/README.md`. */
class CraftConformanceTest {
    private val json = CraftProfile::class.java.getResourceAsStream("profiles/klsat-2.json")!!.bufferedReader().use { it.readText() }
    private val profile = CraftProfile.parse(json)
    private val t0 = profile.epochUtcMs
    private val orbit = Orbit(t0, profile.initial)
    private val environment by lazy { Conformance.read("craft/environment.json") }
    private val thermal by lazy { Conformance.read("craft/thermal.json") }

    private fun Any?.n() = this as Double
    private fun Any?.list() = (this as List<*>).map { it as Double }
    private fun Any?.vec() = list().let { Vec3(it[0], it[1], it[2]) }
    private fun Vec3.list() = listOf(x, y, z)
    private fun near(want: Double, got: Double, tol: Double, what: String) = assertTrue(abs(want - got) <= tol, "$what: expected $want within $tol, got $got")
    private fun near(want: Vec3, got: Vec3, tol: Double, what: String) = assertTrue((want - got).norm <= tol, "$what: expected $want within $tol, got $got, off by ${(want - got).norm}")
    private fun degrees(a: Vec3, b: Vec3) = acos((a.unit() dot b.unit()).coerceIn(-1.0, 1.0)) * 180 / PI
    private fun group(file: Map<*, *>, name: String, check: (case: Map<*, *>, tolerance: Double) -> Unit) {
        val g = file[name] as Map<*, *>; val cases = g["cases"] as List<*>; assertTrue(cases.isNotEmpty())
        for (c in cases) check(c as Map<*, *>, (g["tolerance"] ?: g["toleranceDeg"] ?: g["toleranceS"]).n())
    }
    private fun merged(change: Any?): CraftProfile {
        fun merge(a: Any?, b: Any?): Any? = if (a is Map<*, *> && b is Map<*, *>) a + b.mapValues { (k, v) -> merge(a[k], v) } else b
        return if (change == null) profile else CraftProfile.parse(Json.write(merge(Json.parse(json), change)))
    }

    @Test fun orbit() {
        val velocity = (environment["orbit"] as Map<*, *>)["velocityTolerance"].n()
        for (name in listOf("orbit", "orbitAgainstOotk")) group(environment, name) { c, tol ->
            val s = orbit.at(t0 + (c["afterS"].n() * 1000).toLong()); near(c["positionKm"].vec(), s.r, tol, "$name after ${c["afterS"]} s")
            c["velocityKmS"]?.let { near(it.vec(), s.v, velocity, "$name, velocity after ${c["afterS"]} s") }
        }
    }
    @Test fun siderealTime() = group(environment, "siderealTime") { c, tol ->
        val off = Frames.gmst(c["utcMs"].n().toLong()) * 180 / PI - c["deg"].n(); near(0.0, off - 360 * (off / 360).roundToInt(), tol, "at ${c["utcMs"]}")
    }
    @Test fun geodetic() = group(environment, "geodetic") { c, tol ->
        val (lat, lon, alt) = Frames.geodetic(c["fixedKm"].vec()); near(c["latDeg"].n(), lat, tol, "latitude"); near(c["lonDeg"].n(), lon, tol, "longitude"); near(c["altKm"].n(), alt, tol, "height")
    }
    @Test fun sun() {
        group(environment, "sunDirection") { c, tol -> near(0.0, degrees(c["direction"].vec(), Sun.position(c["utcMs"].n().toLong())), tol, "direction at ${c["utcMs"]}") }
        group(environment, "sunDistance") { c, tol -> near(c["au"].n(), Sun.position(c["utcMs"].n().toLong()).norm / 149_597_870.7, tol, "distance at ${c["utcMs"]}") }
        group(environment, "sunlight") { c, tol -> near(c["fraction"].n(), Sun.visibleFraction(c["craftKm"].vec(), c["sunKm"].vec()), tol, "at ${c["craftKm"]}") }
    }
    @Test fun eclipse() {
        fun state(s: Int): Int { val t = t0 + s * 1000L; val f = Sun.visibleFraction(orbit.at(t).r, Sun.position(t)); return if (f <= 0) 0 else if (f < 1) 1 else 2 }
        val changes = ArrayList<Pair<Int, Int>>(); for (s in 0..13_000) { val now = state(s); if (changes.lastOrNull()?.second != now) changes.add(s to now) }
        val want = ArrayList<Pair<Int, Int>>(); var tolerance = 0.0
        group(environment, "eclipse") { c, tol -> want.add(c["afterS"].n().toInt() to c["sun"].n().toInt()); tolerance = tol }
        assertEquals(want.map { it.second }, changes.map { it.second }); want.zip(changes).forEach { (a, b) -> near(a.first.toDouble(), b.first.toDouble(), tolerance, "change to ${a.second}") }
    }
    @Test fun magneticField() = group(environment, "magneticField") { c, tol ->
        near(c["fieldNt"].vec(), MagneticField.spherical(c["radiusKm"].n(), (90 - c["latDeg"].n()) * PI / 180, c["lonDeg"].n() * PI / 180, c["utcMs"].n().toLong()), tol, "at ${c["latDeg"]}, ${c["lonDeg"]}")
    }
    @Test fun earthView() = group(thermal, "earthView") { c, tol ->
        near(c["share"].n(), Thermal.earthView(cos(c["angleDeg"].n() * PI / 180), c["distanceEarthRadii"].n()), tol, "${c["distanceEarthRadii"]} radii, ${c["angleDeg"]} deg")
    }
    @Test fun balance() = group(thermal, "balance") { c, tol ->
        val spec = merged(c["change"]).vehicle.thermal; val t = Thermal(spec); val around = ThermalSurroundings(c["toSun"].vec(), c["sunlightWm2"].n(), Vec3(0.0, 0.0, -1.0), 1e6, 0.0)
        repeat(c["steps"].n().toInt()) { t.step(c["stepS"].n(), around, List(6) { 0.0 }, c["insideW"].n(), c["batteryW"].n()) }
        near(c["meanFaceC"].n(), t.facesC.mapIndexed { i, f -> f * spec.faceAreaM2[i] }.sum() / spec.faceAreaM2.sum(), tol, "mean face temperature")
    }

    // ---------------- runs of the vehicle ----------------

    private class Clock(val utc: Long) : FlightClock { override fun monoMs() = 0L; override fun utcMs() = utc }
    private inner class Run(private val p: CraftProfile, controlled: Boolean) {
        val path = Orbit(p.epochUtcMs, p.initial)
        val v = (if (controlled) Craft(p, Clock(p.epochUtcMs), { p.epochUtcMs }).vehicle else Vehicle(p, path)).also { it.reset(p.epochUtcMs) }

        fun move(step: Map<*, *>) {
            (step["faults"] as List<*>?)?.forEach { assertTrue(v.setFault(it.n().toInt(), true)) }
            step["wheelTorqueNm"]?.let { v.wheelTorqueNm = it.vec() }
            step["pointing"]?.let { assertTrue(v.setPointing(it.n().toInt())) }
            v.advanceTo(v.utcMs + (step["runS"].n() * 1000).toLong(), step["mode"].n().toInt())
        }
        fun lit() = Sun.visibleFraction(path.at(v.utcMs).r, Sun.position(v.utcMs)) == 1.0
        /** Angles are of the true attitude, not what the craft believes. */
        fun value(name: String): List<Double> { val r = path.at(v.utcMs).r; return when (name) {
            "attitude" -> v.attitude.let { listOf(it.x, it.y, it.z, it.w) }
            "rateRadS" -> v.rate.list(); "rateDegS" -> listOf(v.rate.norm * 180 / PI)
            "wheelRpm" -> v.wheelMomentum.list().map { it / p.vehicle.wheelInertiaKgM2 * 30 / PI }
            "dipoleAm2" -> v.dipoleAm2.list()
            "socPct" -> listOf(v.socPct); "loadW" -> listOf(v.loadW); "generationW" -> listOf(v.generationW); "batteryC" -> listOf(v.batteryC)
            "panelW" -> v.status().panelW.map { it.toDouble() }; "faceC" -> v.thermal.facesC
            "sunAngleDeg" -> listOf(degrees(v.attitude.rotate(p.control!!.sunAxis), Sun.position(v.utcMs) - r))
            "nadirAngleDeg" -> listOf(degrees(v.attitude.rotate(p.camera!!.boresight), r * -1.0))
            else -> error("unknown value \"$name\"")
        } }
        fun off(name: String, want: List<Double>, got: List<Double>): Double {
            assertEquals(want.size, got.size, name); fun d(sign: Int) = want.zip(got).maxOf { (a, b) -> abs(a - sign * b) }
            return if (name == "attitude") min(d(1), d(-1)) else d(1)              // q and -q are the same attitude
        }
        fun check(step: Map<*, *>, tolerances: Map<*, *>, what: String) {
            for ((k, want) in step["expect"] as Map<*, *>? ?: emptyMap<Any, Any>()) { val name = k as String; val w = if (want is List<*>) want.list() else listOf(want.n()); val got = value(name)
                assertTrue(off(name, w, got) <= tolerances[name].n(), "$what: $name expected $w within ${tolerances[name]}, got $got") }
            val limits = (step["atMost"] as Map<*, *>? ?: emptyMap<Any, Any>()) + (if (lit()) step["whileLit"] as Map<*, *>? ?: emptyMap<Any, Any>() else emptyMap())
            for ((k, most) in limits) { val got = value(k as String).single(); assertTrue(got <= most.n(), "$what: $k is $got, at most $most") }
        }
    }
    private fun fly(group: Map<*, *>, controlled: Boolean) {
        for (c in group["cases"] as List<*>) { c as Map<*, *>
            val run = Run(merged(c["change"]), controlled)
            (c["steps"] as List<*>).forEachIndexed { i, s -> s as Map<*, *>
                repeat((s["repeat"] as Double? ?: 1.0).toInt()) { run.move(s); run.check(s, group["tolerance"] as Map<*, *>? ?: emptyMap<Any, Any>(), "${c["name"]}, step ${i + 1}.${it + 1}") } }
        }
    }
    @Test fun vehicle() = fly(Conformance.read("craft/vehicle.json")["cases"] as Map<*, *>, false)
    @Test fun control() = fly(Conformance.read("craft/vehicle.json")["control"] as Map<*, *>, true)

    /** KLSAT_WRITE_TRACE=1 records the run again after an intended change of the model. */
    @Test fun trace() {
        if (System.getenv("KLSAT_WRITE_TRACE") == "1") record()
        fly(Conformance.read("craft/trace.json"), true)
    }
    private fun record() {
        val names = listOf("attitude", "rateRadS", "wheelRpm", "dipoleAm2", "socPct", "batteryC", "faceC", "panelW")
        val old = Conformance.read("craft/trace.json")
        val cases = (old["cases"] as List<*>).map { c -> c as Map<*, *>; val run = Run(merged(c["change"]), true)
            val steps = (c["steps"] as List<*>).map { s -> s as Map<*, *>; run.move(s); s + ("expect" to names.associateWith { n -> run.value(n).let { if (it.size == 1) it[0] else it } }) }
            c.entries.filter { it.key != "steps" }.joinToString(", ", "  {") { "${Json.write(it.key)}: ${Json.write(it.value)}" } + ", \"steps\": [\n" + steps.joinToString(",\n") { "    " + Json.write(it) } + "\n  ]}" }
        val folder = generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, "conformance/craft") }.first { it.isDirectory }
        File(folder, "trace.json").writeText("{\n" + old.entries.filter { it.key != "cases" }.joinToString("") { " ${Json.write(it.key)}: ${Json.write(it.value)},\n" } + " \"cases\": [\n" + cases.joinToString(",\n") + "\n ]\n}\n")
    }
}
