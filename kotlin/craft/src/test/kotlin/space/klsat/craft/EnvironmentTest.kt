package space.klsat.craft

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.test.*

/** Physics against values from other programs: ootk 8.4.0 (orbit, Sun, eclipse) and ppigrf 2.2.0 (magnetic field). */
class EnvironmentTest {
    private val profile = CraftProfile.bundled("klsat-2")!!
    private val t0 = profile.epochUtcMs
    private val hour = 3_600_000L
    private fun orbit() = Orbit(t0, profile.initial)
    private fun near(expected: Double, actual: Double, tol: Double, what: String) =
        assertTrue(abs(expected - actual) <= tol, "$what: expected $expected, got $actual")

    @Test fun orbitMatchesOotkNumericalPropagation() {
        // ootk RungeKutta89Propagator, EGM-96 zonal degree 4, from the same state; it also moves the pole, which this model does not.
        val o = orbit()
        for ((h, r) in listOf(
            1 to Vec3(5790.058748471208, -955.7336307205504, -3606.8856908078264),
            6 to Vec3(5723.832921275464, 3404.734085548957, 1735.8464315084839),
            24 to Vec3(-6711.806624675088, -730.2970900470898, 1339.0449380095306),
            72 to Vec3(5266.152975868714, -2429.762084076075, -3716.713811541862),
        )) assertTrue((o.at(t0 + h * hour).r - r).norm < 0.1, "at $h h off by ${(o.at(t0 + h * hour).r - r).norm} km")
    }

    @Test fun groundPredictionStartsRightAndDrifts() {
        // SGP4 from the demo elements, the ground's view.
        val o = orbit()
        assertTrue((o.at(t0 + hour).r - Vec3(5790.085269693621, -955.6593732070031, -3606.8013763096183)).norm < 0.5)
        val d = (o.at(t0 + 72 * hour).r - Vec3(5275.701093833425, -2421.9511268743668, -3708.115919641079)).norm
        assertTrue(d in 5.0..40.0, "after three days $d km")
    }

    @Test fun orbitDoesNotDependOnTheOrderOfQuestions() {
        val times = listOf(30 * hour + 1234, -5 * hour - 77, 12L, 29 * hour, -5 * hour + 3, 0L, -49 * hour, 30 * hour + 1234)
        val shared = orbit()
        for (t in times) assertEquals(orbit().at(t0 + t), shared.at(t0 + t), "at $t")
    }

    @Test fun orbitRunsBackThroughItsEpoch() {
        val back = Orbit(t0 + 24 * hour, orbit().at(t0 + 24 * hour)).at(t0)
        assertTrue((back.r - profile.initial.r).norm < 1e-3)
    }

    @Test fun geodeticPositionMatchesOotk() {
        // The craft's inertial position at 1 h as SGP4 gives it, and ootk's latitude, longitude and height for it.
        val (lat, lon, alt) = Frames.geodetic(Frames.toFixed(Vec3(5790.085269693621, -955.6593732070031, -3606.8013763096183), t0 + hour))
        near(-31.73440159994728, lat, 0.001, "lat"); near(-112.0220314202134, lon, 0.001, "lon"); near(515.9526948792218, alt, 0.01, "alt")
    }

    @Test fun sunDirectionMatchesOotk() {
        for ((t, v) in listOf(
            1797638400000L to Vec3(-0.05097112864713942, -0.9163006030201936, -0.39723437533686146),
            1805500800000L to Vec3(0.9998905462238237, -0.013583062677981579, -0.005864808650711082),
            1813536000000L to Vec3(0.009886266125864445, 0.9174505395645922, 0.3977270033512023),
            1830000000000L to Vec3(0.1142812556616093, -0.9114892777218704, -0.395129208237595),
        )) {
            val deg = acos((Sun.position(t).unit() dot v.unit()).coerceIn(-1.0, 1.0)) * 180 / PI
            assertTrue(deg < 0.05, "at $t off by $deg degrees")
        }
    }

    @Test fun eclipseTimesMatchOotk() {
        val env = Craft(profile, space.klsat.core.SystemFlightClock(), { t0 }).environment
        val changes = ArrayList<Pair<Int, Int>>(); var last = -1
        for (s in 0..13_000) { val now = env.sun(t0 + s * 1000L); if (now != last) { changes.add(s to now); last = now } }
        val ootk = listOf(0 to 0, 661 to 1, 671 to 2, 4279 to 1, 4289 to 0, 6347 to 1, 6357 to 2, 9966 to 1, 9975 to 0, 12033 to 1, 12043 to 2)
        assertEquals(ootk.map { it.second }, changes.map { it.second })
        for ((a, b) in ootk.zip(changes)) assertTrue(abs(a.first - b.first) <= 5, "expected $a, got $b")
    }

    @Test fun magneticFieldMatchesPpigrf() {
        fun utc(y: Int, m: Int, d: Int) = java.time.LocalDate.of(y, m, d).toEpochDay() * 86_400_000
        class Ref(val lat: Double, val lon: Double, val r: Double, val t: Long, val b: Vec3)
        for (p in listOf(
            Ref(0.0, 0.0, 6871.2, utc(2026, 12, 19), Vec3(10858.496082702368, -21586.445169095197, -1600.8435630872475)),
            Ref(45.0, -63.9, 6881.2, utc(2026, 12, 22), Vec3(-37019.685806085836, -15204.323569771992, -4002.7082659616626)),
            Ref(-51.6, 120.0, 6851.2, utc(2027, 6, 1), Vec3(51073.56498575493, -7134.545741650805, -1891.3842123738982)),
            Ref(80.0, 30.0, 6971.2, utc(2025, 1, 1), Vec3(-43337.08707653971, -4361.269950628452, 1285.1866696070717)),
            Ref(-25.0, -50.0, 6871.2, utc(2026, 12, 19), Vec3(11427.058023259719, -13926.736932078828, -4374.881254638661)),
        )) {
            val b = MagneticField.spherical(p.r, (90 - p.lat) * PI / 180, p.lon * PI / 180, p.t)
            assertTrue((b - p.b).norm < 2.0, "at ${p.lat}, ${p.lon}: $b, expected ${p.b}")
        }
    }

    @Test fun inertialFieldPointsNorthOverTheEquator() {
        // Turning into the inertial frame keeps the strength, and over the equator the field runs roughly along the pole.
        val r = Frames.toInertial(Vec3(6871.2, 0.0, 0.0), t0); val b = MagneticField.inertial(r, t0)
        near(Vec3(10858.5, -21586.4, -1600.8).norm, b.norm, 5.0, "strength"); near(21586.4, b.z, 5.0, "north")
    }
}
