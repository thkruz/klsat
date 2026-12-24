package space.klsat.craft

import space.klsat.core.AttitudeProvider
import space.klsat.core.AttitudeSample
import kotlin.math.*
import kotlin.test.*

/** Dynamics and power against closed-form results. */
class VehicleTest {
    private val base = CraftProfile.bundled("klsat-2")!!
    private val t0 = base.epochUtcMs
    private val orbit = Orbit(t0, base.initial)
    private fun vehicle(spec: VehicleSpec = base.vehicle, axis: Vec3 = base.tumbleAxis, degS: Double = base.tumbleDegS) =
        Vehicle(base.copy(vehicle = spec, tumbleAxis = axis.unit(), tumbleDegS = degS), orbit).also { it.reset(t0) }
    private fun Vehicle.run(s: Double, mode: Int = 0) = advanceTo(utcMs + (s * 1000).toLong(), mode)
    private val quiet = base.vehicle.copy(residualDipoleAm2 = Vec3.ZERO)
    /** Equal inertia feels no gravity gradient, so nothing outside acts on this body. */
    private val ball = quiet.copy(inertiaKgM2 = Vec3(0.01, 0.01, 0.01))
    private fun Vec3.times(o: Vec3) = Vec3(x * o.x, y * o.y, z * o.z)

    @Test fun spinningBodyPrecessesAtTheEulerRate() {
        // Fast enough that the gravity gradient does not matter: the transverse rate turns at (Iz - Ix) / Ix * wz in the body.
        val i = quiet.inertiaKgM2; val v = vehicle(quiet, Vec3(0.2, 0.0, 1.0), 20.0)
        val w0 = v.rate; val seconds = 60.0; v.run(seconds)
        val turned = (i.z - i.x) / i.x * w0.z * seconds
        val expected = Vec3(w0.x * cos(turned), w0.x * sin(turned), w0.z)
        assertTrue((v.rate - expected).norm < 0.002 * w0.norm, "${v.rate} against $expected")
    }

    @Test fun undisturbedTumbleTurnsAtItsRate() {
        val v = vehicle(ball); v.run(180.0)                                 // 0.5 deg/s: a quarter turn
        assertEquals(sqrt(0.5), abs(v.attitude.w), 1e-6)
    }

    @Test fun momentumStaysPutInSpace() {
        val v = vehicle(ball.copy(inertiaKgM2 = Vec3(0.01, 0.01, 0.01)), degS = 10.0)
        v.wheelTorqueNm = Vec3(1e-5, -2e-5, 5e-6)
        fun momentum() = v.attitude.rotate(v.rate.times(Vec3(0.01, 0.01, 0.01)) + v.wheelMomentum)
        val before = momentum(); v.run(60.0)
        assertTrue(v.wheelMomentum.norm > 1e-3, "the wheels took ${v.wheelMomentum}")
        assertTrue((momentum() - before).norm < 1e-6 * before.norm, "${momentum()} against $before")
    }

    @Test fun wheelsStopAtTheirSpeedLimit() {
        val v = vehicle(ball); v.wheelTorqueNm = Vec3(1.0, 0.0, 0.0)
        assertEquals(ball.wheelMaxTorqueNm, v.wheelTorqueNm.x)
        v.run(60.0)
        assertEquals(8000f, v.status().wheelRpm[0], 200f); val rate = v.rate.x
        v.run(60.0); assertEquals(rate, v.rate.x, 1e-3 * abs(rate))
    }

    @Test fun gravityGradientMatchesTheFormula() {
        // Long axis tilted from the vertical in the x-z plane: 3/2 n^2 (Ix - Iz) sin(2 tilt), pulling it upright.
        val i = Vec3(0.0111, 0.0111, 0.0044); val r = 6880.0; val n2 = 398600.4418 / (r * r * r)
        for (deg in listOf(0.0, 10.0, 45.0, 80.0, 90.0)) {
            val a = deg * PI / 180; val t = Vehicle.gravityGradient(Vec3(sin(a), 0.0, cos(a)) * r, i)
            assertEquals(1.5 * n2 * (i.x - i.z) * sin(2 * a), t.y, 1e-15, "at $deg degrees"); assertEquals(0.0, t.x, 1e-20)
        }
    }

    @Test fun torquerTurnsTheBodyAcrossTheField() {
        val v = vehicle(ball, degS = 0.0); val b = v.fieldBodyUt * 1e-6
        v.dipoleAm2 = Vec3(0.1, 0.0, 0.0); v.run(1.0)
        val expected = (Vec3(0.1, 0.0, 0.0) cross b) * (1 / 0.01)
        assertTrue((v.rate - expected).norm < 0.01 * expected.norm, "${v.rate} against $expected")
        assertTrue(abs(v.rate dot b.unit()) < 0.01 * v.rate.norm, "no torque along the field")
    }

    @Test fun rateMatchesTheTurningAttitude() {
        val v = vehicle(degS = 2.0); val a = v.attitude; val w = v.rate; v.run(1.0)
        val d = a.conjugate() * v.attitude; val seen = Vec3(d.x, d.y, d.z) * 2.0
        assertTrue((seen - w).norm < 1e-3 * w.norm + 1e-6, "$seen against $w")
    }

    @Test fun panelsGiveTheMeanOfAConvexBody() {
        // Averaged over all directions, a face shows a quarter of its area.
        val a = base.vehicle.panelAreaM2; var sum = 0.0; val n = 20_000
        for (k in 0 until n) {
            val z = 1 - (2 * k + 1.0) / n; val phi = k * PI * (3 - sqrt(5.0)); val s = sqrt(1 - z * z)
            sum += Vehicle.panelPower(Vec3(s * cos(phi), s * sin(phi), z), 1361.0, a, 0.265).sum()
        }
        assertEquals(1361 * 0.265 * a.sum() / 4, sum / n, 0.001)
        assertEquals(listOf(0.0, 1361 * 0.01207 * 0.265, 0.0, 0.0, 0.0, 0.0), Vehicle.panelPower(Vec3(-1.0, 0.0, 0.0), 1361.0, a, 0.265).map { it + 0.0 })
    }

    @Test fun batteryFollowsTheLoadsInTheDark() {
        val v = vehicle(); v.run(600.0, 0)
        assertEquals(0.0, v.generationW); assertEquals(80 - 0.8 * 600 / 3600 / 20 * 100, v.socPct, 1e-3)
        val safe = v.socPct; v.run(60.0, 1); assertEquals(safe - 1.6 * 60 / 3600 / 20 * 100, v.socPct, 1e-3)
        assertTrue(v.amps < 0)
    }

    @Test fun batteryStopsAtFullAndEmpty() {
        val full = vehicle(base.vehicle.copy(initialSocPct = 100.0)); full.run(700.0); full.run(2000.0)
        assertEquals(100.0, full.socPct, 0.1); assertTrue(full.generationW > 0)
        val empty = vehicle(base.vehicle.copy(initialSocPct = 0.0)); empty.run(300.0, 1)
        assertEquals(0.0, empty.socPct); assertEquals(0.0, empty.amps)
    }

    @Test fun tumblingCraftGainsPowerOverAnOrbit() {
        val v = vehicle(); v.run(5686.0, 1)
        assertTrue(v.socPct > 80 && v.socPct < 100, "after an orbit in NOMINAL ${v.socPct} %")
    }

    @Test fun uncontrolledDayStaysBounded() {
        val v = vehicle(); var fastest = 0.0; var lowest = 100.0
        repeat(1440) { v.run(60.0, 1); fastest = maxOf(fastest, v.rate.norm * 180 / PI); lowest = minOf(lowest, v.socPct) }
        assertTrue(fastest < 5, "$fastest deg/s"); assertTrue(lowest > 40, "$lowest %")
        assertEquals(1.0, v.attitude.norm, 1e-9)
    }

    @Test fun stateDoesNotDependOnHowOftenItIsAsked() {
        val a = vehicle(); a.advanceTo(t0 + 900_000, 1)
        val b = vehicle(); var t = t0; while (t < t0 + 900_000) { t = minOf(t + 137, t0 + 900_000); b.advanceTo(t, 1) }
        assertEquals(a.attitude, b.attitude); assertEquals(a.rate, b.rate); assertEquals(a.socPct, b.socPct)
    }

    @Test fun phoneOrientationTurnsThePanels() {
        var sample = AttitudeSample(0f, 0f, 0f, 1f, 1000)
        val v = Vehicle(base, orbit, object : AttitudeProvider { override fun sample() = sample }); v.reset(t0)
        assertEquals(Quat.IDENTITY, v.attitude)
        // A tenth of a radian about x in half a second.
        sample = AttitudeSample(sin(0.05).toFloat(), 0f, 0f, cos(0.05).toFloat(), 1500); v.run(1.0)
        assertEquals(0.2, v.rate.x, 0.001); assertEquals(sin(0.05), v.attitude.x, 1e-6)
        v.run(2000.0); val before = v.status().panelW
        sample = AttitudeSample(1f, 0f, 0f, 0f, 1600); v.run(0.25); val after = v.status().panelW
        // Half a turn about x swaps +Y and -Y.
        assertEquals(before[2], after[3], 0.6f); assertEquals(before[3], after[2], 0.6f)
    }
}
