package space.klsat.core.link

import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.concurrent.thread
import kotlin.test.*
import space.klsat.core.*
import space.klsat.core.link.security.KeyFile
import space.klsat.core.link.security.bytesOf
import space.klsat.core.link.security.pdu
import space.klsat.core.link.security.testKey
import space.klsat.core.link.security.u16

/** Stores that fail or are damaged, images with losses, several threads, and what goes to the disk. */
class SpaceLinkFaultsTest {
    private val done = listOf(Stage.ACCEPTED, Stage.COMPLETED)
    private val refused = listOf(Stage.REJECTED)

    private class Disk : KeyValueStore {
        val map = java.util.concurrent.ConcurrentHashMap<String, String>()
        val writes = ArrayList<String>()
        var full = false
        override fun getString(key: String) = map[key]
        override fun putString(key: String, value: String) { if (full) throw java.io.IOException("full"); writes.add(key); map[key] = value }
        fun linkWrites() = writes.count { it.startsWith("link.") }
    }

    private fun connected(rig: LinkRig = LinkRig()) = rig.also { it.connect(); it.step(200) }
    private fun safe(r: LinkRig): List<Int> { r.send(r.ground.expedited(r.packet(Opcode.SET_MODE, 0))); r.step(50); return r.stages() }
    private fun reset(offset: Int) = """{"type":"link_reset","keys":${linkTestKeys(offset)},"tcNumbersFrom":{"1":1,"2":1,"4":1}}"""
    private fun newKeys(g: TestGround, offset: Int) { (listOf(1) + (128..133)).forEach { g.keys[it] = testKey(it + offset) }; g.lastTc.clear() }
    private fun reasons(r: LinkRig) = r.answers(r.ground.packets).map { it.reason }
    private fun chunks(r: LinkRig) = r.ground.packets.map { it.packet }.filterIsInstance<Packet.ImageChunk>()
    /** Takes a picture and starts its transfer, or that of the given chunks. */
    private fun image(r: LinkRig) { r.command(Opcode.SET_MODE, 1); r.command(Opcode.CAPTURE); r.step(200) }

    // ---------------- stores that fail ----------------

    @Test
    fun commandsAreAnsweredWhenTheStoreFails() {
        for (link in listOf(null, SpaceLinkConfig(SpaceLinkConfig.KLSAT_1))) {
            val disk = Disk(); val r = LinkRig(disk, link = link); r.connect(link = null); r.step(200)
            disk.full = true
            for ((op, args) in listOf(Opcode.PING to byteArrayOf(), Opcode.SET_MODE to byteArrayOf(1), Opcode.SET_GPS to byteArrayOf(1, 1), Opcode.SET_MODE to byteArrayOf(0))) {
                r.send(r.packet(op, *args)); r.step(50)
                assertEquals(done, r.answers(r.plain).map { it.stage }, "opcode $op")
            }
            assertTrue(r.log.any { "not stored" in it })
        }
    }

    @Test
    fun onlySafeWhileTheNumbersCannotBeStored() {
        val disk = Disk(); val r = connected(LinkRig(disk))
        r.command(Opcode.SET_MODE, 1)
        disk.full = true
        assertEquals(refused, r.command(Opcode.PING)); assertEquals(listOf(Reason.HARDWARE_FAILURE), reasons(r))
        assertEquals(refused, r.command(Opcode.SET_MODE, 2))
        r.send(r.ground.expedited(r.packet(Opcode.PING))); r.step(50); assertEquals(refused, r.stages())
        val key = r.securityReplies().size
        r.send(r.ground.security(pdu(0x31))); r.step(50); assertEquals(key, r.securityReplies().size, "no procedure either")
        assertEquals(done, safe(r))
        assertTrue(r.log.any { "only SAFE" in it })
        disk.full = false
        assertEquals(done, r.command(Opcode.PING)); assertEquals(done, safe(r))
    }

    @Test
    fun aResetThatCannotBeStoredSaysSo() {
        val disk = Disk(); val r = connected(LinkRig(disk)); r.command(Opcode.PING)
        disk.full = true; r.core.onText(reset(50))
        val answer = r.texts.last { "link_reset_ack" in it }
        assertEquals("""{"type":"link_reset_ack","ok":false,"reason":"the new state could not be stored"}""", answer)
        disk.full = false
        assertEquals(done, r.command(Opcode.PING), "the old keys go on")
        r.core.onText(reset(50)); assertTrue("\"ok\":true" in r.texts.last { "link_reset_ack" in it })
        newKeys(r.ground, 50); assertEquals(done, r.command(Opcode.PING)); assertEquals(done, safe(r))
    }

    @Test
    fun damagedStateBlocksOnlyTheLink() {
        for (text in listOf("", "{", "{\"version\":2}", "\u0000\u0000")) {
            val disk = Disk().apply { map["link.0a1.sdls.state"] = text }
            val r = LinkRig(disk); r.connect(link = null); r.step(1500)
            assertTrue(r.log.any { "the saved state is damaged" in it })
            assertTrue(offered(r), "the ground can reset it")
            assertTrue(r.plain.any { it.packet is Packet.Housekeeping })
            r.send(r.packet(Opcode.PING)); r.step(50); assertEquals(done, r.answers(r.plain).map { it.stage })
            r.send(r.packet(Opcode.SET_MODE, 1)); assertEquals(done, plainSafe(r))
            r.disconnect(); r.connect(); r.step(1500)
            assertEquals(emptyList(), plainSafe(r), "with frames in use a plain packet is ignored")
            assertTrue(r.ground.frames.isNotEmpty() && r.ground.frames.all { it.vc == 7 })
            assertEquals(emptyList(), safe(r))
            r.core.onText(reset(50)); newKeys(r.ground, 50)
            assertEquals(done, safe(r)); assertEquals(done, r.command(Opcode.PING))
        }
    }

    /** The phone: nobody can reset it over the connection. */
    private fun noReset() = SpaceLinkConfig(SpaceLinkConfig.KLSAT_1, KeyFile.parse(linkTestKeys()))
    private fun offered(r: LinkRig) = "\"link\":{" in r.texts.last { "\"hello\"" in it }
    private fun plainSafe(r: LinkRig): List<Int> { r.send(r.packet(Opcode.SET_MODE, 0)); r.step(50); return r.answers(r.plain).map { it.stage } }

    @Test
    fun aCraftWithoutResetOffersNoDamagedLink() {
        val good = Disk().also { connected(LinkRig(it, link = noReset())) }.map.getValue("link.0a1.sdls.state")
        val stopped = good.replace("OPERATIONAL", "KEYED"); assertNotEquals(good, stopped)
        val other = good.replaceFirst(Regex("\"print\":\"[^\"]*\""), "\"print\":\"0\""); assertNotEquals(good, other)
        for (text in listOf("", "{", "\u0000\u0000", "unreadable", stopped, other)) {
            // Also when the ground asks for frames without an offer.
            for (answer in listOf(null, "1")) {
                val disk = Disk().apply { map["link.0a1.sdls.state"] = text }
                val r = LinkRig(disk, link = noReset()); assertEquals(SpaceLinkUse.DAMAGED, r.core.spaceLinkUse)
                r.connect(link = answer); r.step(1500)
                assertFalse(offered(r)); assertEquals(SpaceLinkUse.DAMAGED, r.core.spaceLinkUse)
                assertTrue(r.ground.frames.isEmpty() && r.plain.any { it.packet is Packet.Housekeeping })
                r.send(r.packet(Opcode.SET_MODE, 1)); r.step(50); assertEquals(1, r.core.mode)
                assertEquals(done, plainSafe(r)); assertEquals(0, r.core.mode)
            }
        }
    }

    @Test
    fun aStoreThatCannotBeReadIsDamagedAndNotNew() {
        val disk = Disk()
        val kv = object : KeyValueStore by disk { override fun getString(key: String) = if (key.startsWith("link.")) throw java.io.IOException("no") else disk.getString(key) }
        val r = LinkRig(kv, link = noReset()); r.connect(); r.step(1500)
        assertFalse(offered(r)); assertEquals(done, plainSafe(r))
        assertNull(disk.map["link.0a1.sdls.state"])
    }

    @Test
    fun afterAFailedWriteTheNextHelloHasNoOffer() {
        val disk = Disk(); val r = connected(LinkRig(disk, link = noReset())); assertTrue(offered(r))
        assertEquals(SpaceLinkUse.IN_USE, r.core.spaceLinkUse)
        disk.full = true; assertEquals(refused, r.command(Opcode.PING)); assertEquals(done, safe(r), "SAFE runs in the link")
        r.disconnect(); r.connect(); r.step(200)
        assertFalse(offered(r)); assertEquals(SpaceLinkUse.NOT_STORED, r.core.spaceLinkUse); assertEquals(done, plainSafe(r))
        disk.full = false
        r.disconnect(); r.connect(); r.step(200)
        assertTrue(offered(r)); assertEquals(done, r.command(Opcode.PING)); assertEquals(done, safe(r))
        r.disconnect(); r.connect(link = null); r.step(200)
        assertEquals(SpaceLinkUse.DECLINED, r.core.spaceLinkUse); assertEquals(done, plainSafe(r))
        assertEquals(SpaceLinkUse.OFF, LinkRig(link = null).core.spaceLinkUse)
        // The simulator still offers it.
        val sim = connected(LinkRig(Disk().also { it.full = true })); assertTrue(offered(sim))
    }

    @Test
    fun aGoodStateOnAFullStoreIsNotOffered() {
        val disk = Disk(); connected(LinkRig(disk, link = noReset())).run { command(Opcode.PING); disconnect() }
        disk.full = true
        val r = LinkRig(disk, link = noReset()).also { it.ground.nextId = 500 }; r.connect(); r.step(1500)
        assertFalse(offered(r)); assertEquals(SpaceLinkUse.NOT_STORED, r.core.spaceLinkUse)
        assertTrue(r.ground.frames.isEmpty() && r.plain.any { it.packet is Packet.Housekeeping })
        r.send(r.packet(Opcode.PING)); r.step(50); assertEquals(done, r.answers(r.plain).map { it.stage })
        assertEquals(done, plainSafe(r))
    }

    /** Fills the store and lets the craft fly until it wants the connection closed. */
    private fun runOut(r: LinkRig, disk: Disk) {
        disk.full = true; r.core.setAttitudePeriodMs(100)
        var ticks = 0
        while (r.core.connectionToClose == null) { r.step(50); assertTrue(++ticks < 20_000, "still open after ${r.ground.frames.size} frames") }
    }

    @Test
    fun aCraftWithoutResetClosesTheConnectionBeforeItsNumbersRunOut() {
        val disk = Disk(); val r = connected(LinkRig(disk, link = noReset())); r.command(Opcode.SET_MODE, 1)
        r.step(5000); assertNull(r.core.connectionToClose)
        runOut(r, disk)
        assertEquals(done, safe(r), "the answer still goes out"); assertEquals(0, r.core.mode)
        val before = r.ground.packets.map { it.packet }.filterIsInstance<Packet.Housekeeping>().size
        r.disconnect(); assertNull(r.core.connectionToClose)
        r.connect(); r.step(3000)
        assertFalse(offered(r)); assertEquals(done, plainSafe(r)); assertNull(r.core.connectionToClose)
        // Nothing was lost on the way: the sequence counts go on without a gap.
        val hk = (r.ground.packets + r.plain).filter { it.packet is Packet.Housekeeping }.map { it.sequence }
        assertTrue(hk.size > before); assertEquals(hk.indices.map { (hk[0] + it) and 0x3FFF }, hk)

        disk.full = false
        r.disconnect(); r.connect(); r.step(1000)
        assertTrue(offered(r)); assertEquals(done, r.command(Opcode.PING))
        // The same after a restart.
        val sent = r.ground.frames.mapNotNull { f -> f.iv?.let { f.vc to it } }
        val again = connected(LinkRig(disk, link = noReset()).also { it.ground.lastTc.putAll(r.ground.lastTc); it.ground.vs = r.ground.vs; it.ground.nextId = 9000 })
        assertTrue(offered(again)); assertEquals(done, again.command(Opcode.PING))
        val all = sent + again.ground.frames.mapNotNull { f -> f.iv?.let { f.vc to it } }
        assertEquals(all.size, all.toSet().size, "no number twice")
    }

    @Test
    fun safeRunsWithoutANumberLeftForItsAnswer() {
        val disk = Disk(); val r = connected(LinkRig(disk, link = noReset())); r.command(Opcode.SET_MODE, 1)
        runOut(r, disk); r.step(60_000) // nobody closes it
        assertEquals(emptyList(), safe(r)); assertEquals(0, r.core.mode)
        assertNotNull(r.core.connectionToClose)
    }

    @Test
    fun picturesWaitForTheNextConnection() {
        val disk = Disk(); val pictures = MemoryImageStore(); val r = connected(LinkRig(disk, link = noReset(), store = pictures))
        val id = pictures.save(ByteArray(6_000_000), 0)
        r.command(Opcode.GET_IMAGE, (id shr 8).toByte(), id.toByte()); val get = r.lastId; disk.full = true
        var ticks = 0
        while (r.core.connectionToClose == null) { r.step(50); assertTrue(++ticks < 5000) }
        r.step(1000)
        assertEquals(listOf(Stage.ACCEPTED), r.stages(get), "no final answer, so the same command can run again")
        assertEquals(done, safe(r), "other channels still have numbers")
        r.disconnect(); r.connect(); r.step(100)
        assertFalse(offered(r))
        r.send(r.packet(Opcode.GET_IMAGE, (id shr 8).toByte(), id.toByte(), id = get)); r.step(100)
        assertEquals(done, r.answers(r.plain).map { it.stage })
    }

    @Test
    fun theSimulatorKeepsTheConnectionWithoutNumbers() {
        val disk = Disk(); val r = connected(LinkRig(disk)); disk.full = true
        r.core.setAttitudePeriodMs(100); r.step(500_000)
        assertNull(r.core.connectionToClose); assertTrue(r.ground.frames.takeLast(5).all { it.vc == 7 })
        disk.full = false; assertEquals(done, r.command(Opcode.PING))
    }

    @Test
    fun reconnectsUseFewNumbers() {
        val disk = Disk(); val r = connected(LinkRig(disk, link = noReset()))
        fun reserved() = Regex("\"iv\":\\{([^}]*)}").find(disk.map.getValue("link.0a1.sdls.state"))!!.groupValues[1].split(',').sumOf { it.substringAfter(':').toDouble().toLong() }
        val first = reserved(); val sent = r.ground.frames.size; disk.writes.clear()
        repeat(100) { r.disconnect(); r.connect(); r.step(200); assertTrue(offered(r)) }
        assertTrue(reserved() - first <= r.ground.frames.size - sent + 100, "${reserved() - first} numbers for ${r.ground.frames.size - sent} frames")
        assertTrue(r.ground.frames.last { it.vc == 0 }.iv!! <= r.ground.frames.size)
        assertTrue(disk.linkWrites() <= 500, "${disk.linkWrites()} writes")
    }

    @Test
    fun countsAreNotStoredWithoutTheLinkState() {
        val disk = Disk(); var refuse = true
        val kv = object : KeyValueStore by disk { override fun putString(key: String, value: String) { if (refuse && key.endsWith("sdls.state")) throw java.io.IOException("full"); disk.putString(key, value) } }
        val r = connected(LinkRig(kv)); r.disconnect()
        assertTrue(disk.map.keys.none { it.startsWith("link.") }, "${disk.map.keys}")
        refuse = false; r.connect(); r.step(3000); r.disconnect()
        assertTrue("link.0a1.sdls.state" in disk.map.keys && "link.0a1.tmCounts" in disk.map.keys)
    }

    @Test
    fun aKeyWhoseLastNumberIsTheEndOfTheHalfIsRefusedInAReset() {
        val end = 0x7FFF_FFFFL
        // The uplink keys of reset(50) again, with new downlink keys.
        val sameUplink = (131..133).fold(linkTestKeys(50)) { t, id -> t.replace("%02x".format(id + 50).repeat(32), "%02x".format(id + 90).repeat(32)) }
        for ((last, ok) in listOf(end - 1 to true, end to false)) {
            val r = connected(); r.ground.lastTc.clear()
            val from = reset(50).replace("\"1\":1,", "\"1\":$last,")
            r.core.onText(from); newKeys(r.ground, 50); r.ground.lastTc[1] = last - 1
            assertEquals(done, r.command(Opcode.PING)) // takes the number `last`
            r.core.onText("""{"type":"link_reset","keys":$sameUplink,"tcNumbersFrom":{"1":1,"2":1,"4":1}}""")
            assertEquals(ok, "\"ok\":true" in r.texts.last { "link_reset_ack" in it }, "last number $last")
        }
    }

    @Test
    fun damagedCountsStartFromZero() {
        for (text in listOf("", "x", "1:2", "1:7:0", "999:0:0", "1:0:0:9:9:9:9", "-1:0:0:0:0:0", "300:0:0:0:0:0")) {
            val disk = Disk(); connected(LinkRig(disk)).run { command(Opcode.PING); disconnect() }
            val good = disk.map.getValue("link.0a1.tmCounts")
            disk.map["link.0a1.farm"] = text; disk.map["link.0a1.tmCounts"] = text
            val r = connected(LinkRig(disk).also { it.ground.lastTc[1] = 1; it.ground.nextId = 500 })
            assertEquals(0, r.ground.frames.first().mc, text); assertEquals(0, r.ground.reportValue, text)
            assertEquals(done, r.command(Opcode.PING), text)
            assertTrue(good.split(':').size == 6 && r.log.any { "tmCounts is damaged" in it }, text)
        }
    }

    // ---------------- what goes to the disk ----------------

    @Test
    fun fewWrites() {
        val disk = Disk(); val r = connected(LinkRig(disk)); r.step(60_000)
        disk.writes.clear(); val sent = r.ground.frames.size; r.step(600_000)
        val frames = r.ground.frames.size - sent
        val rest = disk.linkWrites()
        println("at rest: $rest link writes and ${disk.writes.size - rest} others in 10 minutes, $frames frames")
        assertTrue(rest <= frames / 100 + 1, "$rest writes")
        disk.writes.clear(); repeat(100) { assertEquals(done, r.command(Opcode.PING)) }
        println("100 commands: ${disk.linkWrites()} link writes and ${disk.writes.size - disk.linkWrites()} others")
        assertTrue(disk.linkWrites() in 100..206, "${disk.linkWrites()} writes")
        // Frames that anybody can send cost nothing, whatever they do to FARM-1.
        disk.writes.clear(); val g = r.ground
        repeat(50) { r.send(CltuEncoder.encode(g.frame(r.packet(Opcode.PING), 1, number = 5000L + it, key = testKey(99)))); r.send(g.unlock()); r.send(g.setVr(it)) }
        r.step(50)
        assertTrue(disk.linkWrites() <= 1, "${disk.writes}")
    }

    @Test
    fun aKilledCraftRepeatsNoCount() {
        val disk = Disk(); var r = connected(LinkRig(disk)); r.ground.gaps = true
        for (n in listOf(3L, 40L, 200L)) {
            r.step(n * 1000); val g = r.ground; val last = g.frames.last(); val live = g.frames.last { it.vc == 0 }
            val before = g.frames.size
            r = connected(LinkRig(disk, ground = g)) // without close
            val first = g.frames[before]; val firstLive = g.frames.drop(before).first { it.vc == 0 }
            assertTrue(((first.mc - last.mc) and 0xFF) in 1..129, "${last.mc} to ${first.mc}")
            assertTrue(((firstLive.vcCount - live.vcCount) and 0xFF) in 1..129)
        }
        assertEquals(done, r.command(Opcode.PING))
        // After a clean end the counts just go on, and the ground checks each of them.
        r.disconnect(); r.ground.gaps = false
        assertEquals(done, connected(LinkRig(disk, ground = r.ground)).command(Opcode.PING))
    }

    // ---------------- two craft ----------------

    @Test
    fun aCommandForOneCraftDoesNotRunOnAnother() {
        val rigs = listOf(0x0A1, 0x0A2).associateWith { scid ->
            val keys = SpaceLinkConfig.trainingKeys(scid).keys.associate { it.id to it.bytes }
            connected(LinkRig(link = SpaceLinkConfig(scid), ground = TestGround(scid, keys::getValue)))
        }
        val a1 = rigs.getValue(0x0A1); val a2 = rigs.getValue(0x0A2)
        val frame = a1.ground.frame(a1.packet(Opcode.PING), 1); val id = a1.lastId
        val changed = frame.copyOf(frame.size - 2).also { it[1] = 0xA2.toByte() }
        a2.send(CltuEncoder.encode(changed + bytesOf(Crc16.compute(changed).toLong(), 2))); a2.step(50)
        assertEquals(emptyList(), a2.stages(id)); assertTrue(a2.log.any { "BAD_MAC" in it }, "${a2.log}")
        a1.send(CltuEncoder.encode(frame)); a1.step(50); assertEquals(done, a1.stages(id))
        assertEquals(12 + 2, rigs.values.flatMap { it.ground.keys.values }.map { it.asList() }.toSet().size)
    }

    // ---------------- images and the recorder ----------------

    @Test
    fun withoutAnAssociationAnImageFailsAndTheRecorderWaits() {
        val r = connected(); image(r)
        fun tm(tag: Int, spi: Int, channel: Boolean = false, vc: Int = 0) { r.send(r.ground.security(pdu(tag, u16(spi) + if (channel) bytesOf(space.klsat.core.link.security.channelId(r.ground.scid, vc), 4) else ByteArray(0)))); r.step(50) }
        tm(0x2E, 19)
        assertEquals(listOf(Stage.ACCEPTED, Stage.REJECTED), r.command(Opcode.GET_IMAGE, 0, 1)); assertEquals(Reason.HARDWARE_FAILURE, reasons(r).last())
        assertTrue(chunks(r).isEmpty())
        tm(0x2B, 19, true, 2); assertEquals(done, r.command(Opcode.GET_IMAGE, 0, 1)); assertEquals(3, chunks(r).size)

        tm(0x2E, 18)
        r.core.onText(scheduleJson(mode = "MISSION", events = """{"tS":2,"kind":"LOS"},{"tS":12,"kind":"AOS"}""")); r.step(15_000)
        fun recorded() = r.ground.packets.count { (it.packet as? Packet.Housekeeping)?.playback == true }
        assertEquals(0, recorded()); assertEquals(1, r.log.count { "recorder playback failed" in it })
        tm(0x2B, 18, true, 1); r.step(1000)
        assertTrue(recorded() >= 9, "${recorded()} frames after the wait")
    }

    @Test
    fun aLargeImageGoesInPieces() {
        val r = connected(LinkRig(camera = FakeCamera(size = 600_000))); image(r)
        r.send(r.ground.ad(r.packet(Opcode.GET_IMAGE, 0, 1))); val id = r.lastId
        var before = chunks(r).size
        assertTrue(before <= 16, "$before chunks in the call of the command")
        var ticks = 0; var pinged = false
        while (Stage.COMPLETED !in r.stages(id)) {
            r.step(50); val now = chunks(r).size
            assertTrue(now - before <= 16); before = now; assertTrue(++ticks < 100)
            if (ticks == 3) { assertEquals(done, r.command(Opcode.PING)); pinged = now < 147; before = chunks(r).size }
        }
        assertTrue(pinged, "a command is answered while the image is on its way")
        assertEquals((0 until 147).toList(), chunks(r).map { it.chunkIndex })
        val end = r.ground.packets.indexOfLast { (it.packet as? Packet.Verification)?.let { v -> v.commandId == id && v.stage == Stage.COMPLETED } == true }
        assertTrue(end > r.ground.packets.indexOfLast { it.packet is Packet.ImageChunk })
        assertContentEquals(ByteArray(600_000) { (it * 7).toByte() }, chunks(r).fold(ByteArray(0)) { a, c -> a + c.data })
    }

    @Test
    fun lostFramesOfAnImageComeAgain() {
        val r = connected(LinkRig(camera = FakeCamera(size = 100_000))); image(r); r.ground.gaps = true
        var n = 0; r.lost = { cadu -> isImage(cadu) && ++n % 17 == 0 }
        val parts = HashMap<Int, ByteArray>()
        fun take() = chunks(r).forEach { parts[it.chunkIndex] = it.data }
        r.command(Opcode.GET_IMAGE, 0, 1); r.step(500); take()
        assertTrue(parts.size in 1 until 25, "${parts.size} of 25 chunks came")
        assertTrue(Stage.COMPLETED in r.stages())
        r.lost = { false }
        val missing = (0 until 25).filter { it !in parts }
        val ranges = missing.take(8).flatMap { listOf<Byte>(0, it.toByte(), 0, 1) }.toByteArray()
        assertEquals(done, r.command(Opcode.GET_IMAGE, 0, 1, *ranges)); take()
        assertEquals(25, parts.size)
        assertContentEquals(ByteArray(100_000) { (it * 7).toByte() }, (0 until 25).fold(ByteArray(0)) { a, i -> a + parts.getValue(i) })
    }

    /** VC of a CADU, whose header is randomized. */
    private fun isImage(cadu: ByteArray) = (TmRandomizer.apply(cadu.copyOfRange(4, cadu.size))[1].toInt() ushr 1) and 7 == 2

    @Test
    fun anImageWhoseConnectionDropsStartsAgain() {
        val r = connected(LinkRig(camera = FakeCamera(size = 600_000))); image(r)
        r.send(r.ground.ad(r.packet(Opcode.GET_IMAGE, 0, 1))); r.step(100)
        val some = chunks(r).size; assertTrue(some in 1..100, "$some")
        r.disconnect(); r.step(1000); r.connect(); r.step(500)
        assertEquals(some, chunks(r).size, "nothing goes on by itself"); assertFalse(Stage.COMPLETED in r.stages())
        r.send(r.ground.ad(r.packet(Opcode.GET_IMAGE, 0, 1))); r.step(1000)
        assertEquals(done, r.stages()); assertEquals((0 until 147).toList(), chunks(r).drop(some).map { it.chunkIndex })
    }

    @Test
    fun aResetDropsHalfOfACommand() {
        val r = connected(); val g = r.ground; val p = r.packet(Opcode.PING); val id = r.lastId
        r.send(CltuEncoder.encode(g.frame(p.copyOf(10), 1, flags = 1)))
        r.core.onText(reset(50)); newKeys(g, 50)
        r.send(CltuEncoder.encode(g.frame(p.copyOfRange(10, p.size), 1, flags = 2))); r.step(50)
        assertEquals(emptyList(), r.stages(id))
        assertEquals(done, r.command(Opcode.PING))
    }

    // ---------------- threads ----------------

    @Test
    fun callsFromSeveralThreads() {
        val r = connected(LinkRig(camera = FakeCamera(size = 300_000))); image(r)
        val errors = ConcurrentLinkedQueue<Throwable>(); val ids = ConcurrentLinkedQueue<Long>()
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        fun go(work: () -> Unit) = thread { try { work() } catch (e: Throwable) { errors.add(e) } }
        // The ground numbers its frames in the order in which it sends them; the craft's calls come from all sides.
        fun send(make: () -> ByteArray) = synchronized(ids) { val cltu = make(); ids.add(r.lastId); r.send(cltu) }
        val senders = List(3) { n -> go { repeat(60) { i ->
            send { if (n == 0) r.ground.expedited(r.packet(Opcode.PING)) else if (i % 20 == 5) r.ground.ad(r.packet(Opcode.GET_IMAGE, 0, 1)) else r.ground.ad(r.packet(Opcode.PING)) }
            Thread.sleep(1)
        } } }
        val ticker = go { while (running.get()) { r.step(50); Thread.sleep(1) } }
        val readers = List(2) { go { while (running.get()) { r.core.helloJson(); r.core.busy(); r.core.onText("{}"); Thread.sleep(1) } } }
        senders.forEach { it.join(60_000) }; running.set(false); (readers + ticker).forEach { it.join(60_000) }
        r.step(3000)
        assertEquals(emptyList(), errors.toList())
        assertEquals(180, ids.size)
        for (id in ids) assertTrue(r.stages(id) == done || r.answers(r.ground.packets, id).last().reason == Reason.BUSY, "$id: ${r.stages(id)}")
        for (vc in 0..2) { val ivs = r.ground.frames.filter { it.vc == vc }.map { it.iv!! }; assertEquals(ivs.sorted().distinct(), ivs) }
    }
}
