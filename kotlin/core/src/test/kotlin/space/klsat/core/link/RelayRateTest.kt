package space.klsat.core.link

import space.klsat.core.*
import space.klsat.core.files.TestReceiver
import space.klsat.core.link.security.*
import kotlin.math.abs
import kotlin.test.*

/** KLSAT-2's radio at 8 kbit/s, where one frame takes 8920 / 8000 = 1.115 s. The ground of the rig fails on a gap in the frame counts. */
class RelayRateTest {
    private val frameS = SpaceLink.FRAME_BITS / 8000.0
    private val done = listOf(Stage.ACCEPTED, Stage.COMPLETED)
    private val radio = RadioSpec(2245e6, 1.0, 1e6, 6.0, 2067e6, 500.0, 32_000.0, 11.0, 1.0, listOf(AntennaSpec(listOf(0.0, 0.0, 1.0), 6.0, 90.0, -12.0)), 125_000.0, 8000.0)
    private fun picture(size: Int) = ByteArray(size) { (it * 31 + it / 251).toByte() }

    private object Orbit : EnvironmentProvider {
        override fun position(utcMs: Long) = OrbitPosition(0.0, 0.0, 550.0, 7.6)
        override fun sun(utcMs: Long) = 2
        override fun simState(utcMs: Long) = SimState(listOf(6921.0, 0.0, 0.0), listOf(0.0, 7.6, 0.0), listOf(0.0, 0.0, 0.0, 1.0))
    }
    /** Only the rate can be set. */
    private class Body : VehicleModel {
        private var rate = 0
        override fun reset(utcMs: Long) {}
        override fun advanceTo(utcMs: Long, mode: Int) {}
        override val socPct = 80.0; override val volts = 8.0; override val amps = 0.0
        override val generationW = 2.0; override val loadW = 2.0; override val sunSensorLux = 1000.0
        override val equipment get() = List(4) { if (it == Equipment.DOWNLINK_RATE - 1) rate else Equipment.NOT_FITTED }
        override fun setEquipment(item: Int, setting: Int): Boolean { rate = setting; return item == Equipment.DOWNLINK_RATE }
        override fun status() = VehicleStatus(List(3) { 0f }, List(3) { 0f }, List(6) { 0f }, tempC = List(7) { 20f })
    }

    private fun relay(schedule: String = scheduleJson(), link: String = "1", contact: Boolean = true, setting: Int = Equipment.RATE_RELAY, disk: KeyValueStore? = null): LinkRig {
        lateinit var rig: LinkRig
        rig = LinkRig(
            disk ?: MemoryKeyValueStore(), link = SpaceLinkConfig(SpaceLinkConfig.KLSAT_1, KeyFile.parse(linkTestKeys()), allowReset = disk == null),
            config = FlightConfig(radio = radio), vehicle = Body(), environment = Orbit,
            sensors = object : SensorsProvider { override fun sample() = SensorsSample(1f, 2f, 3f, null, null, null, rig.clock.mono) },
            attitude = object : AttitudeProvider { override fun sample() = AttitudeSample(0f, 0f, 0f, 1f, rig.clock.mono) },
        )
        rig.core.onText(schedule); rig.connect(link); rig.step(200)
        if (contact) { rig.rate(setting); rig.step(3000) }
        return rig
    }
    /** Sends without waiting for the answer. */
    private fun LinkRig.ask(op: Int, vararg args: Int): Long { send(ground.ad(packet(op, *ByteArray(args.size) { args[it].toByte() }))); return lastId }
    private fun LinkRig.rate(setting: Int) = ask(Opcode.SET_EQUIPMENT, Equipment.DOWNLINK_RATE, setting)
    private fun LinkRig.until(limitS: Int = 120, done: () -> Boolean): Double {
        val from = clock.mono
        while (!done()) { step(50); check(clock.mono - from <= limitS * 1000) { "took too long" } }
        return (clock.mono - from) / 1000.0
    }
    private inline fun <reified T : Packet> LinkRig.received() = ground.packets.map { it.packet }.filterIsInstance<T>()
    private fun LinkRig.played() = ground.packets.map { it.packet }.mapNotNull { p ->
        when { p is Packet.Housekeeping && p.playback -> "hk ${p.utcMs}"; p is Packet.Sensors && p.playback -> "sensors ${p.utcMs}"; else -> null }
    }

    private fun LinkRig.stored(size: Int) = store.save(picture(size), 0)

    @Test fun framesGoOneAtATimeAndAllTelemetryFits() {
        val r = relay(); val from = r.ground.packets.size; val frames = ArrayList<Long>(); var seen = r.ground.frames.size
        repeat(2400) {
            r.step(50); val now = r.ground.frames.size
            assertTrue(now - seen <= 1); if (now > seen) frames.add(r.clock.mono); seen = now
        }
        assertEquals(120 / frameS, frames.size.toDouble(), 1.0)
        for ((a, b) in frames.zipWithNext()) assertEquals(frameS * 1000, (b - a).toDouble(), 50.0)
        val packets = r.ground.packets.drop(from).map { it.packet }
        for ((kind, n) in listOf("housekeeping" to packets.count { it is Packet.Housekeeping }, "sensors" to packets.count { it is Packet.Sensors },
            "attitude" to packets.count { it is Packet.Attitude }, "status" to packets.count { it is Packet.CraftStatus })) assertTrue(n in 118..122, "$kind $n")
    }

    @Test fun telemetryStaysFresh() {
        val r = relay(); var seen = r.ground.packets.size
        repeat(1200) {
            r.step(50)
            while (seen < r.ground.packets.size) (r.ground.packets[seen++].packet as? Packet.Housekeeping)?.let { assertTrue(r.clock.utcMs() - it.utcMs < 2 * frameS * 1000 + 100) }
        }
    }

    @Test fun aPictureGoesBesideTelemetryAndAnswers() {
        val r = relay(); val id = r.ask(Opcode.GET_IMAGE, 0, r.stored(3 * PacketCodec.MAX_CHUNK))
        r.until { r.received<Packet.ImageChunk>().size == 1 }
        val from = r.ground.frames.size; val ping = r.ask(Opcode.PING)
        assertTrue(r.until { r.stages(ping).size == 2 } < 2 * frameS + 0.1)
        r.until { r.stages(id).size == 2 }
        assertEquals(done, r.stages(id)); assertEquals(listOf(0, 1, 2), r.received<Packet.ImageChunk>().map { it.chunkIndex })
        // Telemetry alone needs more than a third of the frames.
        val frames = r.ground.frames.drop(from); assertTrue(frames.count { it.vc == 0 }.toDouble() / frames.size in 0.3..0.7)
    }

    @Test fun aFileArrivesAndWhatGetsLostIsRepeated() {
        val r = relay(link = "1,\"files\":1"); val receiver = TestReceiver(); val id = r.ask(Opcode.GET_IMAGE, 0, r.stored(6000)); var seen = 0
        r.until {
            val all = r.received<Packet.FilePdu>()
            while (seen < all.size) { val pdu = all[seen++].pdu; if (seen != 3) receiver.receive(pdu) }
            while (true) r.send(r.ground.ad(PacketCodec.encode(Packet.FilePdu(receiver.nextPdu(r.clock.mono) ?: break, fromGround = true), 0)))
            receiver.complete
        }
        assertEquals(done, r.stages(id)); assertContentEquals(picture(6000), receiver.data)
    }

    private fun outOfContact(link: String = "1") = relay(scheduleJson(contact = false, events = ""), link, contact = false).also { it.rate(Equipment.RATE_RELAY); it.step(3000) }
    private fun LinkRig.down(): Boolean { val n = ground.frames.size; step(3000); return ground.frames.size > n }

    @Test fun outOfContactAWholeFileArrives() {
        val r = outOfContact("1,\"files\":1"); val receiver = TestReceiver(); var seen = 0; var last = 0L
        r.ask(Opcode.GET_IMAGE, 0, r.stored(95_163))
        assertTrue(r.until(400) {
            val all = r.received<Packet.FilePdu>()
            while (seen < all.size) receiver.receive(all[seen++].pdu)
            while (true) { r.send(r.ground.ad(PacketCodec.encode(Packet.FilePdu(receiver.nextPdu(r.clock.mono) ?: break, fromGround = true), 0))); last = r.clock.mono }
            receiver.complete
        } > 120)
        assertContentEquals(picture(95_163), receiver.data)
        r.step(last + 55_000 - r.clock.mono); assertTrue(r.down()); r.step(6000); assertFalse(r.down())
    }

    @Test fun outOfContactAllImageChunksArrive() {
        val r = outOfContact(); val id = r.ask(Opcode.GET_IMAGE, 0, r.stored(95_163))
        assertTrue(r.until(400) { r.stages(id).size == 2 } > 120); assertEquals(done, r.stages(id))
        r.step(50_000); assertTrue(r.down()); r.step(12_000); assertFalse(r.down())
    }

    @Test fun aPictureHoldsTheTransmitterForThirtyMinutesAtMost() {
        val r = outOfContact(); val id = r.ask(Opcode.GET_IMAGE, 0, r.stored(2_000_000))
        r.step(1_795_000); assertTrue(r.down()); r.step(6000); assertFalse(r.down())
        assertEquals(listOf(Stage.ACCEPTED, Stage.REJECTED), r.stages(id)); assertEquals(Reason.NO_CONTACT, r.answers(r.ground.packets, id).last().reason)
    }

    @Test fun theRecorderIsPlayedBackOnce() {
        for (ack in listOf(true, false)) {
            val r = relay(scheduleJson(contact = false, events = """{"tS":60,"kind":"AOS"}"""), "1,\"playbackAck\":$ack", contact = false)
            r.step(59_000); r.rate(Equipment.RATE_RELAY); r.step(1500) // the uplink is always heard, and the transmitter stays on a while for it
            val depth = r.core.recorderDepth; assertTrue(depth > 20, "$depth"); var seen = 0
            r.until {
                while (seen < r.ground.packets.size) {
                    val d = r.ground.packets[seen++]; val p = d.packet
                    if (ack && ((p is Packet.Housekeeping && p.playback) || (p is Packet.Sensors && p.playback))) r.core.onText("""{"type":"playback_ack","apid":${p.apid},"seqs":[${d.sequence}]}""")
                }
                r.core.recorderDepth == 0 && r.played().count { it.startsWith("sensors") } >= depth
            }
            r.step(12_000); assertEquals(r.played().toSet().size, r.played().size, "nothing twice")
        }
    }

    @Test fun theRecorderAndAPictureShareTheLinkAlsoWhenNoConfirmationArrives() {
        val r = relay(scheduleJson(contact = false, events = """{"tS":400,"kind":"AOS"}"""), "1,\"playbackAck\":true", contact = false)
        r.step(399_000); r.rate(Equipment.RATE_RELAY); r.step(1500)
        val from = r.ground.packets.size; val id = r.ask(Opcode.GET_IMAGE, 0, r.stored(3 * PacketCodec.MAX_CHUNK))
        assertTrue(r.until { r.stages(id).size == 2 } < 60); assertTrue(r.played().size > 20)
        assertTrue(r.ground.packets.drop(from).count { (it.packet as? Packet.Housekeeping)?.playback == false } > 30, "live telemetry goes on")
    }

    @Test fun itAnswersTheCommandThatChoosesIt() {
        val r = relay(setting = Equipment.RATE_LOW); r.ask(Opcode.GET_IMAGE, 0, r.stored(200 * PacketCodec.MAX_CHUNK)); r.step(1000)
        val id = r.rate(Equipment.RATE_RELAY); assertTrue(r.until { r.stages(id).size == 2 } < 2 * frameS + 0.1)
    }

    @Test fun aRefusedFrameIsReportedDuringAPictureWithoutAnAssociationForTelemetry() {
        val r = relay(); val g = r.ground; r.ask(Opcode.GET_IMAGE, 0, r.stored(40 * PacketCodec.MAX_CHUNK)); r.step(3000)
        r.send(g.security(pdu(0x2E, u16(17)))); r.step(3000)
        r.send(CltuEncoder.encode(g.frame(r.packet(Opcode.PING), 77, number = 2))); assertTrue(r.until { g.fsrSpi == 77 } < 3 * frameS)
        val from = g.frames.size; r.step(10_000); assertTrue(g.frames.drop(from).count { it.vc == 2 } > 5, "the picture goes on")
    }

    @Test fun itStillAnswersWhenItsNumbersRunOut() {
        val kept = MemoryKeyValueStore(); var full = false
        val disk = object : KeyValueStore by kept { override fun putString(key: String, value: String) { if (full) throw java.io.IOException("full"); kept.putString(key, value) } }
        val r = relay(disk = disk); val asked = ArrayList<Long>(); full = true
        r.core.setAttitudePeriodMs(50); r.core.onText(scheduleJson(mode = "ENGINEERING"))
        fun live() = r.ground.frames.last { it.vc == 0 }.iv!!
        r.until(1000) { live() > 4080 }
        r.core.onText(scheduleJson()); r.step(3000); assertNull(r.core.connectionToClose)
        var ticks = 0 // the craft notices in the tick after a frame, so there has to be a command in each
        while (r.core.connectionToClose == null) { check(++ticks < 6000); if (live() > 4090) asked.add(r.ask(Opcode.PING)); r.step(50) }
        assertTrue(asked.size > 10); assertEquals(asked.map { listOf(Stage.REJECTED) }, asked.map { r.stages(it) }) // the store is full
    }

    @Test fun nothingIsLostWhenTheGroundGoesBackToAFasterRate() {
        val r = relay(); val id = r.ask(Opcode.GET_IMAGE, 0, r.stored(8 * PacketCodec.MAX_CHUNK)); r.step(8000); r.rate(Equipment.RATE_HIGH)
        assertTrue(r.until { r.stages(id).size == 2 } < 1); assertEquals((0..7).toList(), r.received<Packet.ImageChunk>().map { it.chunkIndex })
        val attitude = r.received<Packet.Attitude>().size; r.step(10_000); assertTrue(r.received<Packet.Attitude>().size - attitude in 49..51)
        val counts = r.ground.packets.filter { it.packet is Packet.Housekeeping }.map { it.sequence }
        assertEquals(counts.indices.map { counts[0] + it }, counts)
    }

    @Test fun theTimeAtTheRelayRateGivesNoCredit() {
        val r = relay(); r.step(60_000); r.rate(Equipment.RATE_LOW); val size = 40 * PacketCodec.MAX_CHUNK
        val id = r.ask(Opcode.GET_IMAGE, 0, r.stored(size)); assertTrue(r.until { r.stages(id).size == 2 } > size * 8 / 125_000.0)
    }

    @Test fun whatWaitsIsDroppedWhenContactEnds() {
        val r = relay(scheduleJson(events = """{"tS":15,"kind":"LOS"},{"tS":30,"kind":"AOS"}""")); val id = r.ask(Opcode.GET_IMAGE, 0, r.stored(8 * PacketCodec.MAX_CHUNK))
        r.step(11_000); val frames = r.ground.frames.size; r.step(6000)
        assertTrue(r.ground.frames.size - frames <= 2, "only the answer still goes out")
        r.answers(r.ground.packets, id).last().let { assertEquals(Stage.REJECTED to Reason.NO_CONTACT, it.stage to it.reason) }
        r.step(20_000); r.ask(Opcode.PING); assertEquals(emptyList(), r.stages()); r.step(3000); assertEquals(done, r.stages())
    }

    @Test fun engineeringIsAsFastAsACable() {
        val r = relay(scheduleJson(mode = "ENGINEERING")); val id = r.ask(Opcode.GET_IMAGE, 0, r.stored(8 * PacketCodec.MAX_CHUNK))
        assertTrue(r.until { r.stages(id).size == 2 } < 0.5)
        val attitude = r.received<Packet.Attitude>().size; r.step(10_000); assertTrue(r.received<Packet.Attitude>().size - attitude >= 49)
    }

    @Test fun theGroundIsToldTheRate() {
        val r = relay(); fun rate() = (r.texts.map { Json.parse(it) as Map<*, *> }.last { it["type"] == "sim_state" }["downlinkBitRateBps"] as Number?)?.toDouble()
        assertEquals(8000.0, rate()); r.rate(Equipment.RATE_LOW); assertEquals(125_000.0, rate()); r.rate(Equipment.RATE_HIGH); assertNull(rate())
    }
}
