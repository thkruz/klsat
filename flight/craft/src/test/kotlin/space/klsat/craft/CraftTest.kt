package space.klsat.craft

import space.klsat.core.*
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.*

class CraftTest {
    private val profile = CraftProfile.bundled("klsat-2")!!
    private class FakeClock(var mono: Long = 0, val utc0: Long) : FlightClock { override fun monoMs() = mono; override fun utcMs() = utc0 + mono }
    private class Sink : FlightSink {
        val packets = ArrayList<Packet>()
        override fun sendText(json: String) {}
        override fun sendBinary(packet: ByteArray) { packets.add(PacketCodec.decode(packet).packet) }
    }
    private val phoneSample = SensorsSample(300f, 1009f, 5f, floatArrayOf(0f, 0f, 9.81f), floatArrayOf(1f, 2f, 3f), floatArrayOf(20f, 0f, -40f), 0)
    private fun phone(components: Set<Component> = Component.IN_SENSORS_PACKET) = PhoneHardware(
        attitude = object : AttitudeProvider { override fun sample() = AttitudeSample(1f, 0f, 0f, 0f, 0) },
        sensors = object : SensorsProvider { override fun sample() = phoneSample }, sensorComponents = components,
    )
    private fun craft(p: CraftProfile = profile, phone: PhoneHardware? = null) = Craft(p, FakeClock(utc0 = p.epochUtcMs), { p.epochUtcMs }, phone)
    private fun with(vararg s: Pair<Component, Source>) = profile.copy(sources = profile.sources + s)

    private inner class Rig(val clock: FakeClock = FakeClock(utc0 = profile.epochUtcMs)) {
        val sink = Sink()
        lateinit var core: FlightCore
        val craft = Craft(profile, clock, { core.missionUtcMs() })
        init {
            core = FlightCore(craft.config(FlightConfig()), clock, sink, MemoryKeyValueStore(), MemoryImageStore(), craft.camera, craft.battery,
                craft.attitude, sensors = craft.sensors, gps = craft.gps, netPos = craft.netPos, environment = craft.environment)
        }
        fun run(realMs: Long, stepMs: Long = 100) { var t = 0L; while (t < realMs) { clock.mono += stepMs; t += stepMs; core.tick(clock.mono) } }
        inline fun <reified T : Packet> last() = sink.packets.filterIsInstance<T>().last()
    }
    /** The schedule claims sunlight throughout and carries no track: both must come from the craft. */
    private fun schedule(rate: Int, valid: Int) = """{"type":"schedule","missionId":"m","linkMode":"ENGINEERING","startUtcMs":${profile.epochUtcMs},"rate":$rate,
        "validForS":$valid,"initial":{"contact":true,"sun":2},"events":[{"tS":5,"kind":"ECLIPSE_EXIT"}]}"""

    @Test fun autoUsesTheModelWithoutAPhoneAndThePhoneWhenPresent() {
        assertEquals(Source.SIMULATED, craft().inUse[Component.GYRO])
        val c = craft(phone = phone())
        assertEquals(Source.PHONE, c.inUse[Component.GYRO]); assertEquals(Source.PHONE, c.inUse[Component.ATTITUDE])
        assertEquals(1, c.config(FlightConfig()).sensorsSource); assertEquals(1, c.config(FlightConfig()).attitudeSource)
        assertContentEquals(floatArrayOf(1f, 2f, 3f), c.sensors!!.sample()!!.gyro)
        assertNull(c.sensors!!.sample()!!.pressureHpa, "the profile carries no pressure sensor")
    }

    @Test fun simulatedStaysSimulatedWithAPhone() {
        val all = Component.IN_SENSORS_PACKET.associateWith { Source.SIMULATED }
        val c = craft(profile.copy(sources = profile.sources + all), phone())
        assertEquals(2, c.config(FlightConfig()).sensorsSource)
        assertTrue(abs(c.sensors!!.sample()!!.gyro!![0]) < 0.01)
    }

    @Test fun phoneSourceWithoutTheHardwareReportsNothing() {
        val c = craft(with(Component.ATTITUDE to Source.PHONE))
        assertEquals(Source.NONE, c.inUse[Component.ATTITUDE]); assertNull(c.attitude)
        assertFalse(c.config(FlightConfig()).hasRotation)
    }

    @Test fun onePacketCannotMixMeasuredAndModeled() {
        val e = assertFailsWith<IllegalArgumentException> { craft(with(Component.MAGNETOMETER to Source.SIMULATED), phone()) }
        assertTrue("magnetometer" in e.message!!, e.message)
    }

    @Test fun badProfilesAreRefused() {
        assertNull(CraftProfile.bundled("nope")); assertNull(CraftProfile.bundled("../klsat-2"))
        assertFailsWith<IllegalArgumentException> { CraftProfile.parse("""{"schema":"klsat.craft/1"}""") }
        assertFailsWith<IllegalArgumentException> { CraftProfile.parse("""{"schema":"other"}""") }
    }

    @Test fun simulatedSensorsAreInOrbit() {
        val c = craft(); val t = profile.epochUtcMs + 2_000_000    // sunlit
        val s = c.sensorsAt(t)
        fun norm(a: FloatArray) = sqrt(a.sumOf { (it * it).toDouble() })
        assertTrue(norm(s.accel!!) < 0.05, "free fall")
        assertTrue(norm(s.mag!!) in 15.0..60.0, "field ${norm(s.mag!!)} uT")
        assertEquals(0f, c.sensorsAt(profile.epochUtcMs + 100_000).lightLux, "dark in umbra")
        assertTrue((0..720).maxOf { c.sensorsAt(t + it * 1000L).lightLux!! } > 30_000f, "the tumble turns the sensor to the Sun")
    }

    @Test fun gyroAgreesWithTheAttitude() {
        val c = craft(); val t = profile.epochUtcMs + 500_000
        val a = c.attitudeAt(t); val b = c.attitudeAt(t + 1000)
        // Small-angle rate from two attitudes, in the body frame.
        val v = Vec3(1.0, 0.0, 0.0); val moved = a.conjugate().rotate(b.rotate(v)) - v
        val g = c.sensorsAt(t).gyro!!; val w = Vec3(g[0].toDouble(), g[1].toDouble(), g[2].toDouble())
        assertTrue((moved - (w cross v)).norm < 0.001, "$moved against ${w cross v}")
    }

    @Test fun coreFollowsTheCraftAndNotTheSchedule() {
        val r = Rig(); r.core.onText(schedule(60, 20_000))
        r.run(5_000)                                                        // 300 s: umbra, though the schedule says sunlit
        assertEquals(0, r.last<Packet.Housekeeping>().sun); assertEquals(0f, r.last<Packet.Housekeeping>().channels[4].simulated)
        r.run(10_000)                                                       // 900 s: sunlit
        assertEquals(2, r.last<Packet.Housekeeping>().sun); assertEquals(2.4f, r.last<Packet.Housekeeping>().channels[4].simulated)
        val g = r.last<Packet.Gps>(); val p = r.craft.environment.position(profile.epochUtcMs + (g.utcMs - profile.epochUtcMs) * 60)
        assertEquals(p.latDeg, g.simLatDeg.toDouble(), 0.001); assertEquals(p.lonDeg, g.simLonDeg.toDouble(), 0.001)
        assertEquals(GpsState.FIX_3D, g.receiverState); assertNull(g.net)
    }

    @Test fun attitudeKeepsMissionTime() {
        val r = Rig(); r.core.onText(schedule(60, 20_000)); r.run(3_000)    // 180 mission s at 0.5 deg/s: a quarter turn
        assertEquals(sqrt(0.5).toFloat(), abs(r.last<Packet.Attitude>().qw), 0.03f)
    }

    @Test fun powerDoesNotDependOnTheTickLength() {
        // One orbit, as steady ticks and as one long sleep.
        val a = Rig(); a.core.onText(schedule(60, 20_000)); a.run(100_000, 50)
        val b = Rig(); b.core.onText(schedule(60, 20_000)); b.run(100_000, 100_000)
        assertEquals(a.core.modeledSocPct, b.core.modeledSocPct, 0.1)
    }

    @Test fun craftStaysInOrbitAfterTheScheduleExpires() {
        val r = Rig(); r.core.onText(schedule(60, 300)); r.run(10_000)
        val hk = r.last<Packet.Housekeeping>()
        assertEquals(2, hk.contact); assertEquals(0, hk.sun)                // expired; 600 s is still umbra
        r.run(3_000); assertEquals(2, r.last<Packet.Housekeeping>().sun)    // 780 s: sunrise
    }

    @Test fun craftOrbitsBeforeAnySchedule() {
        val r = Rig(); r.run(600_000, 1000)
        assertEquals(0, r.last<Packet.Housekeeping>().sun)
        r.run(120_000, 1000)
        assertEquals(2, r.last<Packet.Housekeeping>().sun)
    }
}
