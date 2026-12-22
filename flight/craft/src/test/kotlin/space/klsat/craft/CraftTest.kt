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
                craft.attitude, sensors = craft.sensors, gps = craft.gps, netPos = craft.netPos, environment = craft.environment, vehicle = craft.vehicle)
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

    @Test fun onePacketMixesMeasuredAndModeledByField() {
        val c = craft(with(Component.MAGNETOMETER to Source.SIMULATED), phone(setOf(Component.GYRO)))
        val s = c.sensors!!.sample()!!; val config = c.config(FlightConfig())
        assertContentEquals(floatArrayOf(1f, 2f, 3f), s.gyro); assertNotEquals(20f, s.mag!![0]); assertNull(s.pressureHpa)
        // Light, pressure, proximity, accel, gyro, mag. The phone has only the gyro, so the rest is modeled.
        assertEquals(listOf(2, 0, 0, 2, 1, 2), config.sensorSources)
        assertEquals(2, config.sensorsSource, "an older ground must not take the packet for measured")
    }

    @Test fun theFaultCommandActsOnTheHardwareAndIsNotReported() {
        val r = Rig(); r.core.onText(schedule(600, 600_000)); r.run(3000)
        var id = 50L
        fun send(op: Int, vararg a: Byte): Pair<Int, Int> { r.core.onBinary(PacketCodec.encode(Packet.Command(r.clock.utcMs(), ++id, op, a), 0)); return r.last<Packet.Verification>().let { it.stage to it.reason } }
        assertEquals(Stage.COMPLETED to Reason.NONE, send(Opcode.SET_FAULT, 8, 1)); r.run(3000)
        val s = r.last<Packet.CraftStatus>(); assertTrue(s.thermal!!.heaterOn); assertTrue(s.thermal!!.tempC.all { it in -60f..80f })
        assertEquals(r.craft.vehicle.batteryC.toFloat(), r.last<Packet.Housekeeping>().channels[3].simulated!!, 1f)
        assertEquals(Stage.COMPLETED to Reason.NONE, send(Opcode.SET_FAULT, 8, 0)); assertFalse(r.craft.vehicle.has(Fault.HEATER_STUCK_ON))
        for (bad in listOf(byteArrayOf(0, 1), byteArrayOf(12, 1), byteArrayOf(1, 2), byteArrayOf(1))) assertEquals(Stage.REJECTED to Reason.BAD_ARGUMENTS, send(Opcode.SET_FAULT, *bad))
    }

    @Test fun badProfilesAreRefused() {
        assertNull(CraftProfile.bundled("nope")); assertNull(CraftProfile.bundled("../klsat-2"))
        assertFailsWith<IllegalArgumentException> { CraftProfile.parse("""{"schema":"klsat.craft/1"}""") }
        assertFailsWith<IllegalArgumentException> { CraftProfile.parse("""{"schema":"other"}""") }
    }

    @Test fun simulatedSensorsAreInOrbit() {
        val c = craft(profile.copy(control = null)); val t0 = profile.epochUtcMs; c.vehicle.reset(t0) // left to tumble
        fun norm(a: FloatArray) = sqrt(a.sumOf { (it * it).toDouble() })
        fun read(s: Int): SensorsSample { c.vehicle.advanceTo(t0 + s * 1000L, 0); return c.sensors!!.sample()!! }
        assertEquals(0f, read(100).lightLux, "dark in umbra")
        val lit = (2000..2720 step 10).map { read(it) }
        assertTrue(norm(lit[0].accel!!) < 0.05, "free fall")
        assertTrue(norm(lit[0].mag!!) in 15.0..60.0, "field ${norm(lit[0].mag!!)} uT")
        assertTrue(lit.maxOf { it.lightLux!! } > 30_000f, "the tumble turns the sensor to the Sun")
    }

    @Test fun coreFollowsTheCraftAndNotTheSchedule() {
        val r = Rig(); r.core.onText(schedule(60, 20_000))
        r.run(5_000)                                                        // 300 s: umbra, though the schedule says sunlit
        assertEquals(0, r.last<Packet.Housekeeping>().sun); assertEquals(0f, r.last<Packet.Housekeeping>().channels[4].simulated)
        r.run(10_000)                                                       // 900 s: sunlit
        assertEquals(2, r.last<Packet.Housekeeping>().sun)
        val gen = r.last<Packet.Housekeeping>().channels[4].simulated
        assertTrue(gen > 0.5f && gen < 7f, "generation $gen"); assertEquals(gen, r.last<Packet.CraftStatus>().panelW.sum(), 0.01f)
        val g = r.last<Packet.Gps>(); val p = r.craft.environment.position(profile.epochUtcMs + (g.utcMs - profile.epochUtcMs) * 60)
        assertEquals(p.latDeg, g.simLatDeg.toDouble(), 0.001); assertEquals(p.lonDeg, g.simLonDeg.toDouble(), 0.001)
        assertEquals(GpsState.FIX_3D, g.receiverState); assertNull(g.net); assertTrue(g.receiverSimulated)
        assertTrue("\"attitudeReference\":\"inertial\"" in r.core.helloJson())
    }

    @Test fun attitudeKeepsMissionTime() {
        val r = Rig(); r.core.onText(schedule(60, 20_000)); r.run(3_000)    // 180 mission s at 0.5 deg/s: a quarter turn
        // The packet shows the attitude at its own mission time, whatever the schedule rate.
        val p = r.last<Packet.Attitude>(); val alone = craft().vehicle; alone.reset(profile.epochUtcMs)
        alone.advanceTo(profile.epochUtcMs + (p.utcMs - profile.epochUtcMs) * 60, 0)
        assertEquals(alone.attitude.w.toFloat(), p.qw, 0.002f); assertEquals(alone.attitude.x.toFloat(), p.qx, 0.002f)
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
