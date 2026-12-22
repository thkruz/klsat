package space.klsat.craft

import space.klsat.core.*
import kotlin.math.abs
import kotlin.math.acos
import kotlin.test.*

class CameraTest {
    private val profile = CraftProfile.bundled("klsat-2")!!
    private class Clock(val utc: Long) : FlightClock { override fun monoMs() = 0L; override fun utcMs() = utc }
    private fun craft(utcMs: Long, p: CraftProfile = profile, pictures: PictureSource? = null) =
        Craft(p, Clock(utcMs), { utcMs }, pictures = pictures).also { it.vehicle.reset(utcMs) }

    @Test fun theViewIsAtTheOrbitPosition() {
        for (t in listOf(0L, 1_234_000L, 5_000_000L)) {
            val utc = profile.epochUtcMs + t; val c = craft(utc); val v = c.cameraView()!!; val p = c.environment.position(utc)!!
            val (lat, lon, alt) = Frames.geodetic(v.positionKm)
            assertEquals(p.latDeg, lat, 1e-9); assertEquals(p.lonDeg, lon, 1e-9); assertEquals(p.altKm, alt, 1e-6)
            assertEquals(utc, v.utcMs)
        }
    }

    @Test fun theViewTurnsWithTheBodyAndWithTheEarth() {
        val utc = profile.epochUtcMs + 600_000
        val c = craft(utc); val v = c.cameraView()!!; val q = c.vehicle.attitude
        assertEquals(1.0, v.look.norm, 1e-12); assertEquals(1.0, v.up.norm, 1e-12); assertEquals(0.0, v.look dot v.up, 1e-12)
        // Back to inertial and body axes: the mounting of the profile.
        val back = q.conjugate().rotate(Frames.toInertial(v.look, utc))
        assertTrue((back - Vec3(-1.0, -1.0, 0.0).unit()).norm < 1e-12, "$back")
        // The angle to the Earth's center is the same in every frame.
        val inertial = q.rotate(Vec3(-1.0, -1.0, 0.0).unit()); val down = Frames.toInertial(v.positionKm, utc).unit() * -1.0
        assertEquals(acos(inertial dot down), acos(v.look dot (v.positionKm.unit() * -1.0)), 1e-9)
    }

    @Test fun aPictureGetsTheViewOfTheMomentItWasAskedFor() {
        var seen: CameraView? = null
        val c = craft(profile.epochUtcMs, pictures = { v, done -> seen = v; done(CaptureResult.Success(byteArrayOf(1))) })
        var result: CaptureResult? = null
        c.camera!!.capture { result = it }
        assertEquals(c.cameraView(), seen); assertTrue(result is CaptureResult.Success)
        assertEquals(1280, seen!!.widthPx); assertEquals(37.0, seen!!.fovDeg)
    }

    @Test fun aProfileWithoutACameraBlockStillHasACameraButNoView() {
        val c = craft(profile.epochUtcMs, profile.copy(camera = null), pictures = { v, done -> assertNull(v); done(CaptureResult.Failure("x")) })
        assertNull(c.cameraView()); assertNotNull(c.camera)
        assertNull(craft(profile.epochUtcMs, profile.copy(sources = profile.sources + (Component.CAMERA to Source.NONE)), pictures = { _, _ -> }).camera)
    }

    @Test fun refusesAnImpossibleCamera() {
        val json = CraftProfile::class.java.getResourceAsStream("profiles/klsat-2.json")!!.bufferedReader().use { it.readText() }
        fun with(from: String, to: String) { assertTrue(from in json); assertFailsWith<IllegalArgumentException> { CraftProfile.parse(json.replace(from, to)) } }
        with("\"up\": [0, 0, 1]", "\"up\": [1, 0, 1]"); with("\"up\": [0, 0, 1]", "\"up\": [0, 0, 0]")
        with("\"fovDeg\": 37", "\"fovDeg\": 180"); with("\"widthPx\": 1280", "\"widthPx\": 1280.5"); with("\"heightPx\": 720", "\"heightPx\": 9000")
        assertTrue(abs(CraftProfile.parse(json).camera!!.fovDeg - 37) < 1e-12)
    }
}
