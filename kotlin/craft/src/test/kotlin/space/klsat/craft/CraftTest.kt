package space.klsat.craft

import space.klsat.core.*
import space.klsat.core.link.SpaceLinkConfig
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.*

class CraftTest {
    private val profile = CraftProfile.bundled("klsat-2")!!
    private class FakeClock(var mono: Long = 0, val utc0: Long) : FlightClock { override fun monoMs() = mono; override fun utcMs() = utc0 + mono }
    private class Sink : FlightSink {
        val packets = ArrayList<Packet>()
        val texts = ArrayList<Map<*, *>>()
        override fun sendText(json: String) { texts.add(Json.parse(json) as Map<*, *>) }
        fun states() = texts.filter { it["type"] == "sim_state" }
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

    @Test fun sourcesCanBeChangedAtTheStart() {
        val p = profile.withSources("all=simulated, gyro=phone")
        assertEquals(Source.PHONE, p.sources[Component.GYRO]); assertEquals(Source.SIMULATED, p.sources[Component.ATTITUDE])
        assertEquals(Source.NONE, p.sources[Component.PRESSURE], "the craft carries no pressure sensor")
        assertEquals(Source.PHONE, profile.withSources("pressure=phone").sources[Component.PRESSURE])
        assertEquals(profile, profile.withSources(""))
        for (bad in listOf("gyro", "gyro=real", "engine=phone")) assertFailsWith<IllegalArgumentException> { profile.withSources(bad) }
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

    @Test fun thePointingCommandTurnsTheCraftAndALowBatteryTurnsItBack() {
        val r = Rig(); r.core.onText(schedule(600, 600_000)); r.run(3000); var id = 80L
        fun send(op: Int, vararg a: Byte): Pair<Int, Int> { r.core.onBinary(PacketCodec.encode(Packet.Command(r.clock.utcMs(), ++id, op, a), 0)); return r.last<Packet.Verification>().let { it.stage to it.reason } }
        val ok = Stage.COMPLETED to Reason.NONE
        assertEquals(Pointing.SUN, r.last<Packet.CraftStatus>().pointing!!.target)
        for (t in listOf(0, 1, 2)) { assertEquals(ok, send(Opcode.SET_POINTING, t.toByte())); r.run(1100); assertEquals(t, r.last<Packet.CraftStatus>().pointing!!.target) }
        for (bad in listOf(byteArrayOf(), byteArrayOf(3), byteArrayOf(1, 0))) assertEquals(Stage.REJECTED to Reason.BAD_ARGUMENTS, send(Opcode.SET_POINTING, *bad))
        r.core.onText(schedule(600, 600_000)); r.run(1100); assertEquals(Pointing.NADIR, r.last<Packet.CraftStatus>().pointing!!.target, "a new schedule keeps the target")
        assertEquals(ok, send(Opcode.SET_MODE, 1))
        send(Opcode.SET_OVERRIDE, 0, *java.nio.ByteBuffer.allocate(6).putFloat(20f).putShort(600).array()); r.run(1100)
        val s = r.last<Packet.CraftStatus>(); assertEquals(ModeReason.LOW_BATTERY, s.control!!.modeReason); assertEquals(Pointing.SUN, s.pointing!!.target)
        for (t in listOf(0, 2)) assertEquals(Stage.REJECTED to Reason.LOW_BATTERY, send(Opcode.SET_POINTING, t.toByte())); assertEquals(ok, send(Opcode.SET_POINTING, 1))
        send(Opcode.CLEAR_OVERRIDE, 0); assertEquals(ok, send(Opcode.SET_POINTING, 2))
    }

    @Test fun aScheduleThatKeepsTheStateMovesOnlyTheTime() {
        val r = Rig(); r.core.onText(schedule(600, 600_000)); r.run(20_000); val v = r.craft.vehicle
        val soc = v.socPct; val later = profile.epochUtcMs + 40_000_000L; assertNotEquals(80.0, soc, 0.5)
        r.core.onText(schedule(600, 600_000).replace("\"startUtcMs\":${profile.epochUtcMs}", "\"startUtcMs\":$later,\"keepState\":true"))
        assertEquals(later, v.utcMs); assertEquals(soc, v.socPct); assertNotEquals(AttitudeControl.DETUMBLE, v.control!!.mode)
        r.core.onText(schedule(600, 600_000)); assertEquals(profile.epochUtcMs, v.utcMs); assertEquals(AttitudeControl.DETUMBLE, v.control!!.mode)
    }

    @Test fun onlyACraftThatCanTurnOffersPointing() {
        fun offered(r: FlightCore) = ((Json.parse(r.helloJson()) as Map<*, *>)["capabilities"] as Map<*, *>)["pointing"]
        val r = Rig(); assertEquals(true, offered(r.core))
        val c = craft(profile.copy(control = null)); val clock = FakeClock(utc0 = profile.epochUtcMs); val sink = Sink()
        val core = FlightCore(c.config(FlightConfig()), clock, sink, MemoryKeyValueStore(), MemoryImageStore(), null, null, null, environment = c.environment, vehicle = c.vehicle)
        assertEquals(false, offered(core)); core.onBinary(PacketCodec.encode(Packet.Command(clock.utcMs(), 1, Opcode.SET_POINTING, byteArrayOf(1)), 0))
        assertEquals(Reason.UNKNOWN_OPCODE, sink.packets.filterIsInstance<Packet.Verification>().last().reason)
    }

    @Test fun theHelloCarriesTheRadioOfTheSharedFixture() {
        val file = generateSequence(java.io.File("").absoluteFile) { it.parentFile }.map { java.io.File(it, "protocol/hello-fixtures.json") }.first { it.exists() }
        val shared = (Json.parse(file.readText()) as List<*>).map { it as Map<*, *> }.single { it["name"] == "hello-sim-klsat-2-relay-rate" }.let { Json.parse(it["text"] as String) as Map<*, *> }
        val r = Rig(); r.core.sendHello()
        assertEquals("hello", r.sink.texts[0]["type"]); assertEquals(shared["craft"], r.sink.texts[0]["craft"])
        assertEquals("sim_state", r.sink.texts[1]["type"], "the state follows the hello at once")
        assertNull((Json.parse(FlightCore(craft(profile.copy(radio = null)).config(FlightConfig()), r.clock, r.sink, MemoryKeyValueStore(), MemoryImageStore(), null, null, null).helloJson()) as Map<*, *>)
            .let { (it["craft"] as Map<*, *>)["radio"] })
    }

    @Test fun theHelloOffersTheLinkWithTheIdOfTheCraft() {
        val file = generateSequence(java.io.File("").absoluteFile) { it.parentFile }.map { java.io.File(it, "protocol/hello-fixtures.json") }.first { it.exists() }
        val shared = (Json.parse(file.readText()) as List<*>).map { it as Map<*, *> }.single { it["name"] == "hello-sim-link-listens-always" }
        fun link(config: FlightConfig, key: String = "link"): Any? {
            val hello = Json.parse(FlightCore(config, FakeClock(utc0 = 0), Sink(), MemoryKeyValueStore(), MemoryImageStore(), null, null, null).helloJson()) as Map<*, *>
            return (hello["capabilities"] as Map<*, *>)[key]
        }
        val base = FlightConfig(link = SpaceLinkConfig(SpaceLinkConfig.KLSAT_1))
        assertEquals(shared["link"], link(craft().config(base)))
        assertEquals(((Json.parse(shared["text"] as String) as Map<*, *>)["capabilities"] as Map<*, *>)["link"], link(craft().config(base)))
        assertEquals(0x0A1, (link(base) as Map<*, *>)["scid"].let { (it as Number).toInt() })
        assertEquals(0x0A0, (link(craft(profile.copy(id = "other")).config(base)) as Map<*, *>)["scid"].let { (it as Number).toInt() })
        assertNull(link(craft().config(FlightConfig())))
        assertEquals(shared["files"], link(craft().config(base), "files"))
        assertNull(link(craft().config(FlightConfig()), "files"))
    }

    @Test fun theSimulatorStateIsTheTrueOrbitAndIsSentOutOfContactToo() {
        val r = Rig(); r.core.onText(schedule(12, 600_000).replace("ENGINEERING", "MISSION").replace("ECLIPSE_EXIT", "LOS").replace("\"tS\":5", "\"tS\":36"))
        r.run(2500); assertTrue(r.sink.states().all { it["transmitting"] == true })
        r.sink.texts.clear(); r.run(1000)                                    // LOS after 3 s
        val lost = r.sink.states().first { it["transmitting"] == false }; val packets = r.sink.packets.size
        r.run(5000); assertEquals(packets, r.sink.packets.size, "silent out of contact")
        val later = r.sink.states(); assertTrue(later.size in 11..15, "${later.size} states in 6 s")
        val m = later.last(); assertEquals(12.0, m["rate"]); assertEquals("MISSION", m["linkMode"]); assertTrue((lost["utcMs"] as Double) < (m["utcMs"] as Double))
        val truth = Orbit(profile.epochUtcMs, profile.initial).at((m["utcMs"] as Double).toLong())
        fun list(k: String) = (m[k] as List<*>).map { it as Double }
        assertEquals(truth.r.x, list("rKm")[0], 1e-6); assertEquals(truth.v.z, list("vKmS")[2], 1e-9); assertEquals(1.0, list("q").sumOf { it * it }, 1e-9)
    }

    @Test fun aCraftWithoutARadioSendsNoSimulatorState() {
        val clock = FakeClock(utc0 = profile.epochUtcMs); val sink = Sink(); val c = craft(profile.copy(radio = null))
        val core = FlightCore(c.config(FlightConfig()), clock, sink, MemoryKeyValueStore(), MemoryImageStore(), null, null, null, environment = c.environment, vehicle = c.vehicle)
        core.sendHello(); repeat(20) { clock.mono += 100; core.tick(clock.mono) }
        assertTrue(sink.states().isEmpty())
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
