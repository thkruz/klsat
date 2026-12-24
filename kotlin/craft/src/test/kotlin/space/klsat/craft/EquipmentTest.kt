package space.klsat.craft

import space.klsat.core.*
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import kotlin.math.*
import kotlin.test.*

/** SET_EQUIPMENT: the heater, the spare gyro and the camera cover. */
class EquipmentTest {
    private val profile = CraftProfile.bundled("klsat-2")!!
    private val t0 = profile.epochUtcMs
    private val ok = Stage.COMPLETED to Reason.NONE
    private val bad = Stage.REJECTED to Reason.BAD_ARGUMENTS
    private val missing = Equipment.NOT_FITTED

    private class FakeClock(var mono: Long = 1000L, val utc0: Long) : FlightClock { override fun monoMs() = mono; override fun utcMs() = utc0 + mono - 1000 }
    private class Sink : FlightSink {
        val packets = ArrayList<Packet>()
        val states = ArrayList<Map<*, *>>()
        override fun sendText(json: String) { (Json.parse(json) as Map<*, *>).let { if (it["type"] == "sim_state") states.add(it) } }
        override fun sendBinary(packet: ByteArray) { packets.add(PacketCodec.decode(packet).packet) }
    }

    private inner class Rig(p: CraftProfile = profile, pictures: PictureSource? = PictureSource { _, done -> done(CaptureResult.Success(byteArrayOf(1, 2))) }, mode: String = "ENGINEERING", contact: Boolean = true) {
        val clock = FakeClock(utc0 = t0); val sink = Sink(); val images = MemoryImageStore()
        lateinit var core: FlightCore
        val craft = Craft(p, clock, { core.missionUtcMs() }, null, pictures)
        private var id = 10L
        init {
            core = FlightCore(craft.config(FlightConfig()), clock, sink, MemoryKeyValueStore(), images, craft.camera, craft.battery,
                craft.attitude, sensors = craft.sensors, gps = craft.gps, netPos = craft.netPos, environment = craft.environment, vehicle = craft.vehicle)
            schedule(mode, contact); run(1100)
        }
        fun schedule(mode: String = "ENGINEERING", contact: Boolean = true) = core.onText("""{"type":"schedule","missionId":"m","linkMode":"$mode","startUtcMs":$t0,"rate":60,"validForS":600000,"initial":{"contact":$contact,"sun":2},"events":[]}""")
        fun run(realMs: Long) { var t = 0L; while (t < realMs) { clock.mono += 100; t += 100; core.tick(clock.mono) } }
        fun send(op: Int, vararg a: Int): Pair<Int, Int> {
            core.onBinary(PacketCodec.encode(Packet.Command(clock.utcMs(), ++id, op, ByteArray(a.size) { a[it].toByte() }), 0))
            return sink.packets.filterIsInstance<Packet.Verification>().last().let { it.stage to it.reason }
        }
        fun set(item: Int, setting: Int) = send(Opcode.SET_EQUIPMENT, item, setting)
        fun status(): Packet.CraftStatus { run(1100); return sink.packets.filterIsInstance<Packet.CraftStatus>().last() }
        fun offered() = (((Json.parse(core.helloJson()) as Map<*, *>)["capabilities"] as Map<*, *>)["equipment"] as List<*>).map { (it as Number).toInt() }
        fun soc(pct: Float) = send(Opcode.SET_OVERRIDE, 0, *java.nio.ByteBuffer.allocate(6).putFloat(pct).putShort(600).array().map { it.toInt() }.toIntArray())
    }

    @Test fun startsWithTheSettingsFromBeforeTheCommand() {
        val r = Rig(); assertEquals(listOf(0, 0, 0, 0), r.status().equipment); assertEquals(listOf(1, 2, 3, 4), r.offered())
    }

    @Test fun reportsWhatWasSetAndKeepsItThroughANewSchedule() {
        val r = Rig()
        for (s in listOf(1, 2, 0, 2)) { assertEquals(ok, r.set(Equipment.HEATER, s)); assertEquals(s, r.status().equipment!![0]) }
        assertEquals(ok, r.set(Equipment.GYRO, 1)); assertEquals(ok, r.set(Equipment.CAMERA_COVER, 1)); r.schedule()
        assertEquals(listOf(2, 1, 0, 1), r.status().equipment)
    }

    @Test fun refusesWhatTheCraftDoesNotHaveOrKnow() {
        val r = Rig()
        for (a in listOf(intArrayOf(), intArrayOf(1), intArrayOf(1, 0, 0), intArrayOf(0, 0), intArrayOf(5, 0), intArrayOf(255, 0), intArrayOf(1, 3), intArrayOf(2, 2), intArrayOf(3, 3), intArrayOf(4, 2), intArrayOf(4, 255)))
            assertEquals(bad, r.send(Opcode.SET_EQUIPMENT, *a), a.toList().toString())
        assertEquals(listOf(0, 0, 0, 0), r.status().equipment)
        val twoRates = Rig(profile.copy(radio = profile.radio!!.copy(downlinkRelayBps = null)))
        assertEquals(listOf(ok, bad), listOf(1, 2).map { twoRates.set(Equipment.DOWNLINK_RATE, it) })
        val plain = Rig(profile.copy(equipment = emptySet(), radio = profile.radio!!.copy(downlinkLowBps = null)))
        assertEquals(listOf(1), plain.offered()); assertEquals(bad, plain.set(Equipment.GYRO, 1)); assertEquals(bad, plain.set(Equipment.DOWNLINK_RATE, 0)); assertEquals(bad, plain.set(Equipment.CAMERA_COVER, 1)); assertEquals(ok, plain.set(Equipment.HEATER, 1))
        assertEquals(listOf(1, 2, 3), Rig(pictures = null).offered(), "no camera, no cover")
    }

    @Test fun needsContactLikeEveryOperatorCommand() {
        assertEquals(Stage.REJECTED to Reason.NO_CONTACT, Rig(mode = "MISSION", contact = false).set(Equipment.HEATER, 1))
    }

    @Test fun aLowBatteryGivesTheHeaterBackToItsThermostat() {
        for (left in listOf(Equipment.HEATER_ON, Equipment.HEATER_OFF)) {
            val r = Rig(); assertEquals(ok, r.send(Opcode.SET_MODE, 1)); assertEquals(ok, r.set(Equipment.HEATER, left)); assertEquals(ok, r.set(Equipment.GYRO, 1))
            r.soc(20f); val s = r.status()
            assertEquals(ModeReason.LOW_BATTERY, s.control!!.modeReason); assertEquals(listOf(Equipment.HEATER_AUTO, 1, 0, 0), s.equipment, "only the heater goes back")
            assertEquals(Stage.REJECTED to Reason.LOW_BATTERY, r.set(Equipment.HEATER, Equipment.HEATER_ON)); assertEquals(ok, r.set(Equipment.HEATER, Equipment.HEATER_OFF))
            r.soc(90f); r.run(200); assertEquals(ok, r.set(Equipment.HEATER, Equipment.HEATER_ON))
        }
    }

    private val low = Stage.REJECTED to Reason.LOW_BATTERY

    @Test fun commandingSafeDoesNotLiftTheBatteryProtection() {
        val r = Rig(); r.send(Opcode.SET_MODE, 1); r.soc(20f); r.run(200); assertEquals(ok, r.send(Opcode.SET_MODE, 0))
        assertEquals(ModeReason.LOW_BATTERY, r.status().control!!.modeReason)
        for (mode in listOf(0, 2)) {
            assertEquals(ok, r.send(Opcode.SET_MODE, mode)); assertEquals(low, r.set(Equipment.HEATER, Equipment.HEATER_ON))
            assertEquals(low, r.send(Opcode.SET_POINTING, Pointing.OFF)); assertEquals(low, r.send(Opcode.SET_POINTING, Pointing.NADIR)); assertEquals(ok, r.send(Opcode.SET_POINTING, Pointing.SUN))
        }
        assertEquals(ModeReason.COMMAND, r.status().control!!.modeReason)
    }

    @Test fun aLowBatteryActsInEveryMode() {
        for (mode in listOf(0, 2)) {
            val r = Rig(); assertEquals(ok, r.send(Opcode.SET_MODE, mode)); assertEquals(ok, r.set(Equipment.HEATER, Equipment.HEATER_ON)); assertEquals(ok, r.send(Opcode.SET_POINTING, Pointing.NADIR))
            r.soc(35f); r.run(200); assertEquals(Equipment.HEATER_ON, r.status().equipment!![0], "between the limits nothing happens"); assertEquals(ok, r.set(Equipment.HEATER, Equipment.HEATER_ON))
            r.soc(20f); val s = r.status()
            assertEquals(Equipment.HEATER_AUTO, s.equipment!![0]); assertEquals(Pointing.SUN, s.pointing!!.target); assertEquals(ModeReason.COMMAND, s.control!!.modeReason, "the mode did not change")
            r.soc(35f); r.run(200); assertEquals(low, r.set(Equipment.HEATER, Equipment.HEATER_ON), "not before the upper limit")
            r.soc(45f); r.run(200); assertEquals(ok, r.set(Equipment.HEATER, Equipment.HEATER_ON)); assertEquals(ok, r.send(Opcode.SET_POINTING, Pointing.NADIR))
        }
    }

    private class Flown(val batteryC: Double, val heater: Double, val loadW: Double, val worstSunDeg: Double)
    /** Two orbits after the craft has settled, with [set] done at their start. */
    private fun fly(vararg faults: Fault, set: (Vehicle) -> Unit = {}): Flown {
        val v = Craft(profile, FakeClock(utc0 = t0), { t0 }).vehicle; v.reset(t0); v.advanceTo(t0 + 10_000_000L, 1)
        faults.forEach { assertTrue(v.setFault(it.id, true)) }; set(v)
        val orbit = Orbit(t0, profile.initial); var heat = 0; var load = 0.0; var sun = 0.0; val n = 1140
        repeat(n) {
            v.advanceTo(v.utcMs + 10_000L, 1); if (v.thermal.heaterOn) heat++; load += v.loadW
            val r = orbit.at(v.utcMs).r; val s = Sun.position(v.utcMs)
            if (Sun.visibleFraction(r, s) == 1.0) sun = max(sun, acos((v.attitude.rotate(profile.control!!.sunAxis) dot (s - r).unit()).coerceIn(-1.0, 1.0)) * 180 / PI)
        }
        return Flown(v.batteryC, heat.toDouble() / n, load / n, sun)
    }
    private fun heater(s: Int): (Vehicle) -> Unit = { assertTrue(it.setEquipment(Equipment.HEATER, s)) }

    @Test fun theHeaterWarmsTheBatteryAndDrawsPower() {
        val auto = fly(); val on = fly(set = heater(1)); val off = fly(set = heater(2))
        assertEquals(1.0, on.heater); assertEquals(0.0, off.heater); assertTrue(auto.heater in 0.01..0.9, "${auto.heater}")
        assertTrue(on.batteryC > auto.batteryC + 5 && off.batteryC < auto.batteryC - 2, "${off.batteryC} ${auto.batteryC} ${on.batteryC}")
        assertEquals(profile.vehicle.thermal.heaterW, on.loadW - off.loadW, 0.01)
    }

    @Test fun aFailedSwitchDoesNotFollowTheCommand() {
        assertEquals(0.0, fly(Fault.HEATER_STUCK_OFF, set = heater(1)).heater); assertEquals(1.0, fly(Fault.HEATER_STUCK_ON, set = heater(2)).heater)
    }

    @Test fun theSpareGyroCuresADriftingMainGyro() {
        fun gyroX(spare: Boolean): Double {
            val c = Craft(profile, FakeClock(utc0 = t0), { t0 }); c.vehicle.reset(t0); c.vehicle.setFault(Fault.GYRO_DRIFT.id, true)
            if (spare) assertTrue(c.vehicle.setEquipment(Equipment.GYRO, Equipment.GYRO_SPARE)); return c.sensors!!.sample()!!.gyro!![0] - c.vehicle.rate.x
        }
        assertEquals(Fault.GYRO_DRIFT_RAD_S, gyroX(false), 0.0003); assertEquals(0.0, gyroX(true), 0.0003)
        assertTrue(fly(Fault.GYRO_DRIFT).worstSunDeg > 5)
        assertTrue(fly(Fault.GYRO_DRIFT, set = { it.setEquipment(Equipment.GYRO, Equipment.GYRO_SPARE) }).worstSunDeg < 1)
    }

    @Test fun aPhoneGyroHasNoSpare() {
        val phone = PhoneHardware(sensors = object : SensorsProvider { override fun sample(): SensorsSample? = null }, sensorComponents = setOf(Component.GYRO))
        assertEquals(missing, Craft(profile, FakeClock(utc0 = t0), { t0 }, phone).vehicle.equipment[Equipment.GYRO - 1])
    }

    @Test fun aClosedCoverMakesDarkPictures() {
        val r = Rig(); assertEquals(ok, r.send(Opcode.SET_MODE, 1))
        fun picture(): ByteArray { r.send(Opcode.CAPTURE); r.run(300); return r.images.load(r.images.list().last().id)!! }
        assertContentEquals(byteArrayOf(1, 2), picture())
        assertEquals(ok, r.set(Equipment.CAMERA_COVER, Equipment.COVER_CLOSED)); assertContentEquals(DarkPicture.jpeg(1280, 720), picture())
        assertEquals(ok, r.set(Equipment.CAMERA_COVER, Equipment.COVER_OPEN)); assertContentEquals(byteArrayOf(1, 2), picture())
    }

    @Test fun darkPicturesAreRealJpegs() {
        for ((w, h) in listOf(1280 to 720, 640 to 480, 1 to 1, 8 to 8, 17 to 33, 4096 to 4096)) {
            val p = ImageIO.read(ByteArrayInputStream(DarkPicture.jpeg(w, h))); assertEquals(w to h, p.width to p.height)
            for (x in listOf(0, w / 2, w - 1)) for (y in listOf(0, h / 2, h - 1)) assertEquals(0, p.getRGB(x, y) and 0xFFFFFF, "$w x $h at $x, $y")
        }
    }

    private fun Rig.chunks() = sink.packets.filterIsInstance<Packet.ImageChunk>()
    private fun Rig.last() = sink.packets.filterIsInstance<Packet.Verification>().last().let { it.stage to it.reason }
    /** 40 chunks: 1.31 s at the high rate and 10.5 s at the low one. */
    private fun Rig.store() = images.save(ByteArray(40 * PacketCodec.MAX_CHUNK) { it.toByte() }, 0)
    private fun Rig.secondsFor(item: Int): Double { val from = clock.mono; send(Opcode.GET_IMAGE, 0, item); while (last().first == Stage.ACCEPTED && clock.mono - from < 60_000) run(100); return (clock.mono - from) / 1000.0 }

    @Test fun picturesTakeAsLongAsTheRadioNeeds() {
        val r = Rig(mode = "MISSION"); val id = r.store()
        assertEquals(1.31, r.secondsFor(id), 0.11); assertEquals(ok, r.last()); assertEquals((0 until 40).toList(), r.chunks().map { it.chunkIndex })
        assertNull(r.sink.states.last()["downlinkBitRateBps"]); assertEquals(ok, r.set(Equipment.DOWNLINK_RATE, Equipment.RATE_LOW))
        assertEquals(125_000.0, (r.sink.states.last()["downlinkBitRateBps"] as Number).toDouble(), "told at once")
        assertEquals(10.49, r.secondsFor(id), 0.11); assertEquals(80, r.chunks().size)
        assertEquals(ok, r.set(Equipment.DOWNLINK_RATE, Equipment.RATE_HIGH)); assertNull(r.sink.states.last()["downlinkBitRateBps"])
    }

    @Test fun overACableEverythingGoesAtOnce() {
        val r = Rig(); val id = r.store(); r.set(Equipment.DOWNLINK_RATE, Equipment.RATE_LOW); assertEquals(ok, r.send(Opcode.GET_IMAGE, 0, id)); assertEquals(40, r.chunks().size)
    }

    @Test fun aRateChangeActsOnAPictureThatIsOnItsWay() {
        val r = Rig(mode = "MISSION"); val id = r.store(); r.set(Equipment.DOWNLINK_RATE, Equipment.RATE_LOW)
        r.send(Opcode.GET_IMAGE, 0, id); r.run(5000); val before = r.chunks().size; assertTrue(before in 18..21, "$before")
        r.set(Equipment.DOWNLINK_RATE, Equipment.RATE_HIGH); r.run(1100); assertEquals(40, r.chunks().size); assertEquals(ok, r.last())
    }

    @Test fun picturesWaitForEachOtherAndTheListHasALimit() {
        val r = Rig(mode = "MISSION"); val a = r.store(); val b = r.store(); val first = r.send(Opcode.GET_IMAGE, 0, a); assertEquals(Stage.ACCEPTED, first.first)
        repeat(FlightCore.MAX_TRANSFERS - 1) { assertEquals(Stage.ACCEPTED, r.send(Opcode.GET_IMAGE, 0, b).first) }
        assertEquals(Stage.REJECTED to Reason.BUSY, r.send(Opcode.GET_IMAGE, 0, b)); r.run(1000L * 2 * FlightCore.MAX_TRANSFERS)
        assertEquals(List(40) { a } + List(40 * (FlightCore.MAX_TRANSFERS - 1)) { b }, r.chunks().map { it.imageId })
    }

    @Test fun losingContactEndsTheTransfer() {
        val r = Rig(mode = "MISSION"); val id = r.store(); r.send(Opcode.GET_IMAGE, 0, id); r.run(400); val sent = r.chunks().size; assertTrue(sent in 1..39)
        r.schedule("MISSION", contact = false); r.run(3000); assertEquals(sent, r.chunks().size); assertEquals(Stage.REJECTED to Reason.NO_CONTACT, r.last())
        r.schedule("MISSION"); r.run(200); assertEquals(sent, r.chunks().size, "nothing goes on by itself")
    }

    @Test fun aClosedConnectionEndsTheTransferAndTheSameCommandCanRunAgain() {
        for (replaced in listOf(false, true)) {
            val r = Rig(mode = "MISSION"); val first = Any(); r.core.linkOpened(first); val id = r.store(); r.set(Equipment.DOWNLINK_RATE, Equipment.RATE_LOW)
            val get = PacketCodec.encode(Packet.Command(r.clock.utcMs(), 500, Opcode.GET_IMAGE, byteArrayOf(0, id.toByte())), 0)
            r.core.onBinary(get); r.run(2000); val sent = r.chunks().size; assertTrue(sent in 1..39)
            if (!replaced) r.core.linkClosed(first)
            r.core.linkOpened(Any()); r.run(12_000)
            assertEquals(sent, r.chunks().size); assertEquals(Stage.ACCEPTED, r.last().first, "no final answer")
            r.core.onBinary(get); assertEquals(Stage.ACCEPTED to Reason.NONE, r.last()); r.run(12_000); assertEquals(sent + 40, r.chunks().size); assertEquals(ok, r.last())
        }
    }

    @Test fun theBlockSurvivesTheCodecAndIsOptional() {
        val p = Rig().status(); assertNotNull(p.equipment); val bytes = PacketCodec.encode(p, 1)
        assertEquals(p, PacketCodec.decode(bytes).packet)
        val old = PacketCodec.encode(p.copy(equipment = null), 1); assertEquals(bytes.size - 4, old.size); assertNull((PacketCodec.decode(old).packet as Packet.CraftStatus).equipment)
    }

    @Test fun refusesUnknownEquipmentInAProfile() {
        val json = CraftProfile::class.java.getResourceAsStream("profiles/klsat-2.json")!!.bufferedReader().use { it.readText() }
        assertFailsWith<IllegalArgumentException> { CraftProfile.parse(json.replace("\"spareGyro\"", "\"spareWheel\"")) }
        assertFailsWith<IllegalArgumentException> { CraftProfile.parse(json.replace("[\"spareGyro\", \"cameraCover\"]", "\"spareGyro\"")) }
        assertFailsWith<IllegalArgumentException> { CraftProfile.parse(json.replace("\"lowBitRateBps\": 125000", "\"lowBitRateBps\": 2000000")) }
        assertFailsWith<IllegalArgumentException> { CraftProfile.parse(json.replace("\"relayBitRateBps\": 8000", "\"relayBitRateBps\": 125000")) }
        assertFailsWith<IllegalArgumentException> { CraftProfile.parse(json.replace("\"lowBitRateBps\": 125000,", "")) }
        assertEquals(emptySet(), CraftProfile.parse(json.replace("\"equipment\"", "\"other\"")).equipment)
    }
}
