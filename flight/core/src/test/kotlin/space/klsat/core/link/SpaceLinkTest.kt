package space.klsat.core.link

import space.klsat.core.*
import space.klsat.core.link.security.Crypto
import space.klsat.core.link.security.KeyFile
import space.klsat.core.link.security.bytesOf
import space.klsat.core.link.security.channelId
import space.klsat.core.link.security.pdu
import space.klsat.core.link.security.testKey
import space.klsat.core.link.security.toHex
import space.klsat.core.link.security.u16
import kotlin.test.*

class SpaceLinkTest {
    private val done = listOf(Stage.ACCEPTED, Stage.COMPLETED)
    private fun connected(rig: LinkRig = LinkRig()) = rig.also { it.connect(); it.step(200) }
    private fun safe(r: LinkRig): List<Int> { r.send(r.ground.expedited(r.packet(Opcode.SET_MODE, 0))); r.step(50); return r.stages() }
    private fun secured(r: LinkRig, pdu: ByteArray): ByteArray? {
        val before = r.securityReplies().size
        r.send(r.ground.security(pdu)); r.step(50)
        return r.securityReplies().drop(before).singleOrNull()
    }
    private fun otar(id: Int, key: ByteArray): ByteArray {
        val iv = ByteArray(12) { 3 }
        return pdu(0x01, u16(1) + iv + Crypto.gcmSeal(testKey(1), iv, u16(id) + key))
    }

    @Test
    fun helloOffersTheLinkAndPairedTurnsItOn() {
        val r = LinkRig()
        r.core.linkOpened(this); r.core.sendHello(); r.step(1500)
        assertTrue(""""link":{"version":1,"scid":161}""" in r.texts.first { "hello" in it })
        assertTrue(r.plain.isNotEmpty() && r.ground.frames.isEmpty(), "plain packets until the ground has answered")
        val before = r.plain.size
        r.core.onText("""{"type":"paired","missionId":"m-1","link":1}"""); r.step(2000)
        assertEquals(before, r.plain.size)
        assertTrue(r.ground.packets.any { it.packet is Packet.Housekeeping })
        assertFalse("\"link\"" in LinkRig(link = null).also { it.connect() }.texts.first { "hello" in it })
    }

    @Test
    fun aCommandInACltuIsAnsweredInACadu() {
        val r = connected()
        assertEquals(done, r.command(Opcode.PING))
        assertEquals(0, r.ground.channels[r.ground.packets.indexOfLast { it.packet is Packet.Verification }])
        assertEquals(1, r.ground.reportValue)
        assertEquals(0, r.answers(r.plain).size)
        assertEquals(1, r.ground.fsrSpi)
        assertEquals("0000", r.ground.fsrFlags)
    }

    @Test
    fun oneBitErrorPerCodewordIsCorrected() {
        val r = connected(); val cltu = r.ground.ad(r.packet(Opcode.PING))
        val codewords = (cltu.size - 10) / 8
        r.send(flip(cltu, *IntArray(codewords) { 16 + it * 64 + (it * 11) % 63 })); r.step(50)
        assertEquals(done, r.stages())
        // Two in the first codeword: the frame is gone, and the same frame sent again is taken.
        val next = r.ground.ad(r.packet(Opcode.PING))
        r.send(flip(next, 20, 40)); r.step(50); assertEquals(emptyList(), r.stages())
        r.send(next); r.step(50); assertEquals(done, r.stages())
    }

    @Test
    fun duplicatesAndGaps() {
        val r = connected(); val first = r.ground.ad(r.packet(Opcode.PING)); val id = r.lastId
        r.send(first); r.send(first); r.step(50)
        assertEquals(done, r.stages(id), "FARM-1 drops the repeated frame")
        val second = r.ground.ad(r.packet(Opcode.PING)); val third = r.ground.ad(r.packet(Opcode.PING))
        r.send(third); r.step(50)
        assertTrue(r.ground.retransmit && !r.ground.lockout); assertEquals(1, r.ground.reportValue); assertEquals(emptyList(), r.stages())
        r.send(second); r.send(third); r.step(50)
        assertFalse(r.ground.retransmit); assertEquals(3, r.ground.reportValue); assertEquals(done, r.stages())
        // The operator's resend is a new frame with the old command number.
        r.send(r.ground.ad(r.packet(Opcode.PING, id = id))); r.step(50)
        assertEquals(Reason.DUPLICATE, r.answers(r.ground.packets, id).last().reason)
    }

    @Test
    fun lockoutStopsCommandsButNotSafe() {
        val r = connected()
        r.command(Opcode.PING)
        // A forged frame needs no key for this.
        r.send(CltuEncoder.encode(r.ground.frame(r.packet(Opcode.PING), 1, ns = 100, number = 9, key = testKey(99)))); r.step(50)
        assertTrue(r.ground.lockout)
        assertEquals(emptyList(), r.command(Opcode.PING))
        val b = r.ground.farmB
        assertEquals(done, safe(r)); assertEquals(0, r.core.mode)
        assertTrue(r.ground.lockout); assertEquals(b, r.ground.farmB, "the CLCW is about VC 0 only")
        r.send(r.ground.setVr(50)); r.step(50); assertTrue(r.ground.lockout && r.ground.reportValue != 50)
        r.send(r.ground.unlock()); r.step(50); assertFalse(r.ground.lockout)
        r.send(r.ground.setVr(50)); r.step(50); assertEquals(50, r.ground.reportValue)
        assertEquals(done, r.command(Opcode.PING))
    }

    @Test
    fun forgedReplayedAndUnknownFramesAreRefusedAndReported() {
        val r = connected(); val g = r.ground
        r.command(Opcode.PING)
        fun flagsAfter(frame: ByteArray): String { r.send(CltuEncoder.encode(frame)); r.step(50); assertEquals(emptyList(), r.stages()); return g.fsrFlags }
        assertEquals("1010", flagsAfter(g.frame(r.packet(Opcode.SET_MODE, 0), 1, number = 2, key = testKey(99))))
        assertEquals("1100", flagsAfter(g.frame(r.packet(Opcode.SET_MODE, 0), 1, number = 1)))
        assertEquals("1100", flagsAfter(g.frame(r.packet(Opcode.SET_MODE, 0), 1, number = 5000)))
        assertEquals("1001", flagsAfter(g.frame(r.packet(Opcode.SET_MODE, 0), 77, number = 2))); assertEquals(77, g.fsrSpi)
        assertEquals("1001", flagsAfter(g.frame(r.packet(Opcode.SET_MODE, 0), 4, number = 2)), "the SA of another channel")
        // FARM-1 took them all, because it comes first.
        assertEquals(6, g.reportValue)
        assertEquals(done, r.command(Opcode.PING)); assertEquals("1000", g.fsrFlags, "the alarm stays")
        assertEquals(null, secured(r, pdu(0x37))); assertEquals("0000", g.fsrFlags)
    }

    @Test
    fun proceduresTravelInSpacePackets() {
        val r = connected(); val g = r.ground
        assertEquals("b10000", secured(r, pdu(0x31))!!.toHex())
        val packet = r.ground.packets.last { it.packet is Packet.SecurityReply }
        assertEquals(12, packet.packet.apid)
        val replies = r.securityReplies().size
        fun ignored(what: String, frame: ByteArray) { r.send(CltuEncoder.encode(frame)); r.step(50); assertEquals(replies, r.securityReplies().size, what) }
        ignored("the raw octets", g.frame(pdu(0x31), 2, map = 1))
        ignored("another APID", g.frame(g.securityPacket(pdu(0x31)).also { it[1] = 0x0D }, 2, map = 1))
        ignored("a telemetry packet", g.frame(g.securityPacket(pdu(0x31)).also { it[0] = 0 }, 2, map = 1))
        ignored("the commands' MAP", g.frame(g.securityPacket(pdu(0x31)), 1))
        ignored("a wrong key", g.frame(g.securityPacket(pdu(0x31)), 2, map = 1, number = 90, key = testKey(99)))
        // SA status and ping in one frame.
        r.send(CltuEncoder.encode(g.frame(g.securityPacket(pdu(0x1F, u16(4))) + g.securityPacket(pdu(0x31)), 2, map = 1))); r.step(50)
        assertEquals(listOf("9f0018000403", "b10000"), r.securityReplies().drop(replies).map { it.toHex() })
    }

    @Test
    fun aCommandOverSeveralSegments() {
        val r = connected(); val p = r.packet(Opcode.PING)
        val parts = listOf(p.copyOf(5) to 1, p.copyOfRange(5, 9) to 0, p.copyOfRange(9, p.size) to 2)
        for ((data, flags) in parts) r.send(CltuEncoder.encode(r.ground.frame(data, 1, flags = flags)))
        r.step(50); assertEquals(done, r.stages())
    }

    @Test
    fun keyChangeEndToEnd() {
        val r = connected(); val g = r.ground; val up = testKey(201); val down = testKey(202)
        fun step(p: ByteArray) = secured(r, p).also { assertEquals("0000", g.fsrFlags) }
        for ((id, key) in listOf(140 to up, 141 to down)) {
            step(otar(id, key)); step(pdu(0x02, u16(id)))
            val reply = step(pdu(0x04, u16(id) + ByteArray(16) { 7 }))!!
            assertContentEquals(ByteArray(16) { 7 }, Crypto.gcmOpen(key, reply.copyOfRange(5, 17), reply.copyOfRange(17, 49)))
            g.keys[id] = key
        }
        // Uplink: SPI 11 takes over from SPI 1.
        step(pdu(0x16, u16(11) + u16(140) + ByteArray(12))); step(pdu(0x1B, u16(11) + bytesOf(channelId(g.scid, 0, 0), 4)))
        assertEquals("9f0018000b0b", step(pdu(0x1F, u16(11)))!!.toHex())
        g.sas[11] = 140
        fun over11(): List<Int> { r.send(CltuEncoder.encode(g.frame(r.packet(Opcode.PING), 11))); r.step(50); return r.stages() }
        assertEquals(done, r.command(Opcode.PING), "both work in between"); assertEquals(done, over11())
        step(pdu(0x1E, u16(1))); step(pdu(0x19, u16(1))); step(pdu(0x03, u16(128)))
        assertEquals(done, over11()); assertEquals(emptyList(), r.command(Opcode.PING))
        // Downlink: SPI 27 takes over VC 0 with its start. TestGround checks each frame with the key of its SPI.
        g.sas[27] = 141
        secured(r, pdu(0x26, u16(27) + u16(141) + ByteArray(12))); secured(r, pdu(0x2B, u16(27) + bytesOf(channelId(g.scid, 0), 4)))
        g.sas.remove(17)
        assertEquals("af0018001b0b", secured(r, pdu(0x2F, u16(27)))!!.toHex())
        secured(r, pdu(0x2E, u16(17))); secured(r, pdu(0x29, u16(17))); secured(r, pdu(0x03, u16(131)))
        assertEquals(done, over11())
        // SAFE cannot lose its association.
        secured(r, pdu(0x1E, u16(4))); assertEquals(done, safe(r))
        val said = r.log + r.texts
        for (k in listOf(up, down) + (128..133).map(::testKey)) assertTrue(said.none { k.toHex() in it.lowercase() })
    }

    @Test
    fun aVirtualChannelWithoutAssociationIsSilentAndIdleFramesCarryBothReports() {
        val r = connected(); val g = r.ground
        r.send(g.security(pdu(0x2E, u16(17)))); r.step(50)
        val from = g.frames.size
        r.command(Opcode.PING); r.step(3000)
        val after = g.frames.drop(from)
        assertTrue(after.isNotEmpty() && after.all { it.vc == 7 } && after.any { it.isFsr } && after.any { !it.isFsr })
        assertEquals(1, r.log.count { "virtual channel 0 has no working" in it })
        r.send(g.security(pdu(0x2B, u16(17) + bytesOf(channelId(g.scid, 0), 4)))); r.step(50)
        assertEquals(done, r.command(Opcode.PING))
    }

    // ---------------- restart and connection ----------------

    @Test
    fun aRestartGoesOnWhereItWas() {
        val kv = MemoryKeyValueStore(); val r = connected(LinkRig(kv)); val g = r.ground
        r.command(Opcode.PING); val old = r.ground.ad(r.packet(Opcode.PING)); r.send(old)
        r.send(CltuEncoder.encode(g.frame(r.packet(Opcode.PING), 1, ns = 100, number = 9, key = testKey(99))))
        r.step(50); r.disconnect()
        val iv = g.frames.last { it.vc == 0 }.iv!!; val vs = g.vs
        // The ground stays, and its checks of the frame counts go on. Other first keys do not replace the saved ones.
        val s = connected(LinkRig(kv, link = SpaceLinkConfig(SpaceLinkConfig.KLSAT_1, KeyFile.parse(linkTestKeys(50))), ground = g))
        assertTrue(g.frames.last { it.vc == 0 }.iv!! > iv)
        assertTrue(g.lockout); assertEquals(2, g.reportValue)
        assertEquals(done, safe(s))
        s.send(g.unlock()); s.step(50); assertEquals(vs, g.reportValue)
        s.send(g.setVr(1)); s.send(old); s.step(50); assertEquals("1100", g.fsrFlags, "a replay from before the restart")
        g.vs = 2 // FARM-1 took the number of the replayed frame
        assertEquals(done, s.command(Opcode.PING))
    }

    @Test
    fun aRestartWithoutSavedStateStillTakesSafe() {
        val r = connected(); repeat(3) { r.command(Opcode.PING) }; safe(r)
        val g = r.ground
        val fresh = TestGround(key = ::testKey).also { it.lastTc.putAll(g.lastTc); it.vs = g.vs }
        val s = connected(LinkRig(ground = fresh))
        assertEquals(done, safe(s), "numbers ahead of the craft's, inside the window")
        assertEquals(emptyList(), s.command(Opcode.PING), "V(S) is not V(R)"); assertTrue(fresh.retransmit)
        s.send(fresh.setVr(0)); s.step(50); assertEquals(done, s.command(Opcode.PING))
    }

    @Test
    fun aNewConnectionKeepsCountsAndNeedsItsOwnAnswer() {
        val r = connected(); r.command(Opcode.PING); r.disconnect()
        val frames = r.ground.frames.size
        r.connect(link = null); r.step(1500)
        assertEquals(frames, r.ground.frames.size); assertTrue(r.plain.isNotEmpty())
        r.disconnect(); r.connect(); r.step(1200)
        assertTrue(r.ground.frames.size > frames); assertEquals(1, r.ground.reportValue)
        assertEquals(done, r.command(Opcode.PING))
    }

    @Test
    fun nothingIsSentWithANumberThatIsNotOnDisk() {
        val disk = MemoryKeyValueStore(); var full = false
        val r = connected(LinkRig(object : KeyValueStore {
            override fun getString(key: String) = disk.getString(key)
            override fun putString(key: String, value: String) { if (full) throw java.io.IOException("full") else disk.putString(key, value) }
        }))
        val first = r.ground.frames.last { it.vc == 0 }.iv!!
        full = true; r.step(3_600_000, 500)
        val last = r.ground.frames.last { it.vc == 0 }.iv!!
        assertTrue(last in first + 1900..first + 4097, "$last")
        assertEquals(7, r.ground.frames.last().vc, "idle frames go on")
        assertEquals(1, r.log.count { "not saved" in it })
        full = false; r.step(2000)
        assertEquals(last + 1, r.ground.frames.filter { it.iv != null && it.vc == 0 && it.iv > last }.minOf { it.iv!! })
        assertEquals(done, r.command(Opcode.PING))
    }

    @Test
    fun numbersOfOtherKeysBlockTheLinkUntilTheReset() {
        val kv = MemoryKeyValueStore(); val r = connected(LinkRig(kv)); r.command(Opcode.PING); r.disconnect()
        val name = "link.0a1.sdls.state"
        kv.putString(name, kv.getString(name)!!.replace(testKey(128).toHex(), testKey(90).toHex()))
        val s = connected(LinkRig(kv, ground = r.ground)); s.step(1000)
        val from = s.ground.frames.size; s.step(3000)
        assertTrue(s.ground.frames.drop(from).let { f -> f.isNotEmpty() && f.all { it.vc == 7 } })
        assertEquals(emptyList(), safe(s))
        assertTrue(s.log.any { "until link_reset" in it }); assertTrue(s.log.none { testKey(90).toHex() in it })
        s.core.onText(reset(50)); (listOf(1) + (128..133)).forEach { s.ground.keys[it] = testKey(it + 50) }
        s.ground.lastTc[1] = 1999
        assertEquals(done, safe(s)); assertEquals(done, s.command(Opcode.PING))
    }

    @Test
    fun everyStoredStateIsWholeWhereverTheCraftStops() {
        val kv = MemoryKeyValueStore(); val name = "link.0a1.sdls.state"; val states = ArrayList<String>()
        val r = connected(LinkRig(object : KeyValueStore {
            override fun getString(key: String) = kv.getString(key)
            override fun putString(key: String, value: String) { kv.putString(key, value); if (key == name) states.add(value) }
        }))
        val g = r.ground; val channel = bytesOf(channelId(g.scid, 0), 4)
        for (p in listOf(otar(134, testKey(77)), pdu(0x02, u16(134)), pdu(0x2E, u16(17)), pdu(0x26, u16(27) + u16(134) + ByteArray(12)), pdu(0x2B, u16(27) + channel))) {
            r.send(g.security(p)); if (p[0].toInt() == 0x2B) { g.keys[134] = testKey(77); g.sas[27] = 134 }
            r.step(50)
        }
        assertTrue(r.log.none { "refused" in it }, "${r.log}")
        assertEquals(done, r.command(Opcode.PING))
        r.core.onText(reset(50)); assertEquals(1, acks(r).size)
        assertTrue(states.size >= 7)
        for ((i, state) in states.withIndex()) {
            val disk = MemoryKeyValueStore().also { it.putString(name, state) }
            val log = ArrayList<String>()
            val link = SpaceLink(SpaceLinkConfig(SpaceLinkConfig.KLSAT_1, KeyFile.parse(linkTestKeys())), disk, { 0L }, { log.add(it) }, {})
            link.open(); link.send(0, byteArrayOf(0, 1, 0xC0.toByte(), 0, 0, 0, 0)); link.endOfTick()
            assertTrue(log.none { "other keys" in it }, "write $i: $log")
        }
    }

    /** Which side starts again, and with its state file or without. */
    @Test
    fun safeAfterEveryKindOfRestart() {
        for (craft in listOf("stays", "restarts", "empty")) for (side in listOf("stays", "restarts", "empty")) {
            val case = "craft $craft, ground $side"
            var kv = MemoryKeyValueStore(); val first = connected(LinkRig(kv)); val g = first.ground
            val old = ArrayList<ByteArray>()
            repeat(3) { val f = g.ad(first.packet(Opcode.PING)); old.add(f); first.send(f); first.step(50); assertEquals(done, first.stages(), case) }
            val oldSafe = g.expedited(first.packet(Opcode.SET_MODE, 0)); old.add(oldSafe); first.send(oldSafe); first.step(50)
            // The first half of a command that the connection cuts off, and one that never left the ground.
            first.send(CltuEncoder.encode(g.frame(first.packet(Opcode.PING).copyOf(9), 1, flags = 1)))
            old.add(g.ad(first.packet(Opcode.PING)))
            val oldIds = 100L until g.nextId
            first.step(50); first.disconnect()

            val ground = when (side) {
                "stays" -> g
                "restarts" -> TestGround(key = ::testKey).also { it.lastTc.putAll(g.lastTc); it.vs = g.vs; it.nextId = g.nextId }
                else -> TestGround(key = ::testKey).also { it.nextId = g.nextId }
            }
            if (craft == "empty") { kv = MemoryKeyValueStore(); ground.frames.clear() }
            val r = if (craft == "stays") first.also { it.ground = ground; it.connect(); it.step(200) } else connected(LinkRig(kv, ground = ground))
            if (craft == "empty" || side == "empty") {
                // The ground takes the numbers of the answer when they are higher than its own.
                val from = listOf(1, 2, 4).joinToString(",", "{", "}") { "\"$it\":${(ground.lastTc[it] ?: 0L) + 1}" }
                r.core.onText(reset(50, from)); assertEquals(1, acks(r).size, "$case ${r.log}")
                val next = (Json.parse(acks(r).last()) as Map<*, *>)["tcNumbersFrom"] as Map<*, *>
                for (spi in listOf(1, 2, 4)) ground.lastTc[spi] = (next["$spi"] as Number).toLong() - 1
                (listOf(1) + (128..133)).forEach { ground.keys[it] = testKey(it + 50) }
            }
            val from = ground.packets.size
            assertEquals(done, safe(r), "$case ${r.log.takeLast(5)}")
            r.send(ground.unlock()); r.send(ground.setVr(0)); val number = ground.lastTc[1]
            // The rest of the cut command must find nothing to complete.
            r.send(CltuEncoder.encode(ground.frame(r.packet(Opcode.PING, id = oldIds.last - 1).drop(9).toByteArray(), 1, flags = 2)))
            for (f in old) { r.send(ground.setVr(0)); r.send(f); r.step(50) }
            assertTrue(ground.packets.drop(from).none { p -> (p.packet as? Packet.Verification)?.commandId in oldIds }, case)
            r.send(ground.setVr(0)); assertTrue(ground.lastTc[1]!! > number!!)
            assertEquals(done, r.command(Opcode.PING), "$case ${r.log.takeLast(5)}")
        }
    }

    // ---------------- transmitter ----------------

    private fun recordedOne(p: Packet) = (p as? Packet.Housekeeping)?.playback == true || (p as? Packet.Sensors)?.playback == true

    @Test
    fun anIdleFrameAtLeastOnceASecond() {
        val r = connected()
        r.send(r.ground.security(pdu(0x2E, u16(17)))); r.step(1000) // VC 0 is silent now, so only idle frames remain
        val before = r.ground.frames.size; r.step(10_000)
        assertTrue(r.ground.frames.size - before in 10..12)
        assertTrue(r.ground.frames.drop(before).all { it.vc == 7 })
    }

    @Test
    fun engineeringModeKeepsTheLinkWithoutContact() {
        val r = connected()
        r.core.onText(scheduleJson(mode = "ENGINEERING", events = """{"tS":10,"kind":"LOS"}""")); r.step(12_000)
        val before = r.ground.frames.size; r.step(10_000)
        assertTrue(r.ground.frames.size >= before + 10)
        assertEquals(done, r.command(Opcode.PING))
        assertEquals("b10000", secured(r, pdu(0x31))!!.toHex())
    }

    @Test
    fun missionModeOutOfContactIsSilent() {
        val r = connected()
        r.core.onText(scheduleJson(events = """{"tS":10,"kind":"LOS"},{"tS":40,"kind":"AOS"}""")); r.step(11_000)
        val before = r.ground.frames.size; r.step(20_000)
        assertEquals(before, r.ground.frames.size)
        assertEquals(null, secured(r, pdu(0x31)), "a procedure is not carried out when its reply cannot be sent")
        r.step(12_000)
        assertTrue(r.ground.frames.size > before)
        val recorded = r.ground.packets.indices.filter { recordedOne(r.ground.packets[it].packet) }
        assertTrue(recorded.isNotEmpty() && recorded.all { r.ground.channels[it] == 1 })
        assertTrue(r.ground.packets.indices.filter { it !in recorded }.all { r.ground.channels[it] == 0 })
        assertEquals(done, r.command(Opcode.PING))
    }

    @Test
    fun powerSaveDropsTheConnectionAndComesBack() {
        val r = connected(); var asleep = false; var alarm: Long? = null
        val platform = object : PowerPlatform {
            override val radioControllable = false
            override fun enterSleep() { asleep = true; r.disconnect() }
            override fun armWake(delayMs: Long) { alarm = r.clock.mono + delayMs }
            override fun resume() { asleep = false }
            override fun record(event: String) {}
        }
        val control = PowerSaveController(r.core, r.clock, platform)
        r.core.onText(scheduleJson(valid = 90_000, events = """{"tS":100,"kind":"LOS"},{"tS":1000,"kind":"AOS"}""")); r.step(100)
        assertEquals(done, r.command(Opcode.SET_MODE, 2, 0, 0))
        repeat(3000) { if (!asleep) { r.step(100); control.onTick() } }
        assertTrue(asleep)
        val frames = r.ground.frames.size
        while (asleep) { r.clock.mono = alarm!!; control.onAlarm() }
        r.connect()
        repeat(20) { r.step(100); control.onTick() }
        assertTrue(r.ground.frames.size >= frames)
        while (r.core.onText("{}").let { r.ground.frames.size == frames } && r.clock.mono < 3_000_000) r.step(1000)
        assertEquals(done, r.command(Opcode.PING), "same counts, same numbers")
    }

    // ---------------- images ----------------

    private val radio = RadioSpec(437e6, 1.0, 40_000.0, 6.0, 435e6, 600.0, 9600.0, 11.0, 1.0, listOf(AntennaSpec(listOf(0.0, 0.0, -1.0), 2.0, 90.0, -10.0)))

    @Test
    fun imagesHaveTheirChannelAndTakeTheTimeOfTheirFrames() {
        val r = connected(LinkRig(camera = FakeCamera(size = 50_000), config = FlightConfig(radio = radio)))
        r.core.onText(scheduleJson()); r.step(100)
        r.command(Opcode.SET_MODE, 1); r.command(Opcode.CAPTURE); r.step(500)
        val start = r.clock.mono
        r.send(r.ground.ad(r.packet(Opcode.GET_IMAGE, 0, 1))); val id = r.lastId
        while (Stage.COMPLETED !in r.stages(id) && r.clock.mono < start + 60_000) r.step(50)
        val took = r.clock.mono - start
        val frames = r.ground.frames.count { it.vc == 2 }
        val chunks = r.ground.packets.indices.filter { r.ground.packets[it].packet is Packet.ImageChunk }
        assertEquals(50_000, chunks.sumOf { (r.ground.packets[it].packet as Packet.ImageChunk).data.size })
        assertTrue(chunks.all { r.ground.channels[it] == 2 })
        assertTrue(frames in 47..50, "$frames frames of 1073 octets or so")
        val expected = frames * 1115 * 8 * 1000L / 40_000
        assertTrue(took in expected - 300..expected + 300, "$took ms, expected $expected")
    }

    // ---------------- the simulator beside the link ----------------

    @Test
    fun plainCommandsOnlyForTheSimulator() {
        val r = connected(); val override = Rig().overrideArgs(0, 1f, 5)
        r.send(r.packet(Opcode.SET_OVERRIDE, *override)); r.step(50)
        assertEquals(done, r.answers(r.plain).map { it.stage }); assertEquals(emptyList(), r.stages())
        r.send(r.packet(Opcode.CLEAR_OVERRIDE, 0)); assertEquals(done, r.answers(r.plain).map { it.stage })
        r.send(r.packet(Opcode.SET_MODE, 0)); r.step(50)
        assertEquals(0, r.answers(r.plain).size + r.stages().size)
        assertTrue(r.log.any { "ignored plain command" in it })
        r.command(Opcode.SET_OVERRIDE, *override)
        assertEquals(listOf(Stage.REJECTED to Reason.UNKNOWN_OPCODE), r.answers(r.ground.packets).map { it.stage to it.reason })
    }

    /** [offset] gives the file its own keys. */
    private fun reset(offset: Int, numbers: String = """{"1":2000,"2":3000,"4":1}""") = """{"type":"link_reset","keys":${linkTestKeys(offset)},"tcNumbersFrom":$numbers}"""
    private fun acks(r: LinkRig) = r.texts.filter { "link_reset_ack\",\"ok\":true" in it }
    private fun refusals(r: LinkRig) = r.texts.filter { "link_reset_ack\",\"ok\":false" in it }.map { (Json.parse(it) as Map<*, *>)["reason"] as String }

    @Test
    fun linkResetGivesBothSidesNewKeysAndNumbers() {
        val r = connected(); val g = r.ground
        r.command(Opcode.PING); safe(r); safe(r)
        r.core.onText(reset(50))
        assertEquals("""{"type":"link_reset_ack","ok":true,"tcNumbersFrom":{"1":2000,"2":3000,"4":1,"11":1,"12":1,"14":1}}""", acks(r).single())
        (listOf(1) + (128..133)).forEach { g.keys[it] = testKey(it + 50) }
        assertEquals(emptyList(), r.command(Opcode.PING), "number too low")
        g.lastTc[1] = 1999; assertEquals(done, r.command(Opcode.PING))
        g.lastTc[4] = 0; assertEquals(done, safe(r))
        // The TM keys of any earlier file are refused, and nothing changes.
        r.core.onText(reset(0)); r.core.onText(reset(50))
        assertEquals(1, acks(r).size); assertEquals(List(2) { "TM key 131 is not new" }, refusals(r))
        assertEquals(done, r.command(Opcode.PING))
        for (bad in listOf("""{"type":"link_reset"}""", reset(80, """{"1":5}"""), reset(80, "7"), """{"type":"link_reset","keys":{},"tcNumbersFrom":{"1":1,"2":1,"4":1}}""")) r.core.onText(bad)
        assertEquals(1, acks(r).size); assertEquals(done, r.command(Opcode.PING))
        assertEquals(6, refusals(r).size); assertTrue("no TC number for SPI [2, 4]" in refusals(r), "${refusals(r)}")
        val said = r.log + r.texts
        assertTrue((128..133).none { id -> listOf(0, 50, 80).any { o -> said.any { testKey(id + o).toHex() in it } } })
        assertTrue(r.log.any { "resynchronized" in it })
    }

    @Test
    fun linkResetOnlyWhereAllowed() {
        val r = connected(LinkRig(link = SpaceLinkConfig(SpaceLinkConfig.KLSAT_1, KeyFile.parse(linkTestKeys()))))
        r.core.onText(reset(50)); r.step(50)
        assertEquals(0, acks(r).size); assertEquals(listOf("not allowed on this craft"), refusals(r))
        val without = LinkRig(link = null); without.connect(); without.core.onText(reset(50))
        assertTrue(without.texts.none { "link_reset_ack" in it }); assertTrue("ignored control link_reset" in without.log)
        assertEquals(done, r.command(Opcode.PING))
        // It is no telecommand either.
        val s = connected(); s.send(reset(50).toByteArray()); s.step(50); assertEquals(0, acks(s).size)
    }

    @Test
    fun theBundledKeysAreTheTrainingKeys() {
        val keys = SpaceLinkConfig.trainingKeys(SpaceLinkConfig.KLSAT_1)
        assertTrue(keys.publicTraining)
        assertEquals(listOf(1) + (128..133), keys.keys.map { it.id })
    }
}
